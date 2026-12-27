#!/bin/bash
# 41-auto-root.sh — keep the phone rooted across reboots (host-side watchdog)
#
# Polls adb. When the device is booted, connected and has no /sbin/su, runs
# 40-root-magisk.sh once per boot (tracked by boot_id).
# Intended to run as a systemd --user service; see docs/persistence.md.
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
LOGDIR=${AUTOROOT_LOG:-$HOME/a5/notes}
LOG=$LOGDIR/autoroot.log
mkdir -p "$LOGDIR"
log() { printf '%s %s\n' "$(date '+%F %T')" "$*" >> "$LOG"; }

pick_serial() {
  if [ -n "${ANDROID_SERIAL:-}" ]; then
    printf '%s\n' "$ANDROID_SERIAL"
    return 0
  fi
  local devs
  devs=$(adb devices 2>/dev/null | awk 'NR>1 && $2=="device" {print $1}')
  [ -n "$devs" ] && [ "$(printf '%s\n' "$devs" | wc -l)" -eq 1 ] || return 1
  printf '%s\n' "$devs"
}

log "watchdog start"
LAST_BOOT=""
while :; do
  SER=$(pick_serial) || { sleep 3; continue; }
  if adb devices 2>/dev/null | awk '{print $1}' | grep -qx "$SER"; then
    bc=$(timeout 8 adb -s "$SER" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')
    if [ "$bc" = "1" ]; then
      if timeout 10 adb -s "$SER" shell '[ -x /sbin/su ] || [ -d /sbin/.magisk ]' 2>/dev/null; then
        : # already rooted
      else
        bid=$(timeout 8 adb -s "$SER" shell cat /proc/sys/kernel/random/boot_id 2>/dev/null | tr -d '\r')
        if [ -n "$bid" ] && [ "$bid" = "$LAST_BOOT" ]; then
          : # one punch per boot: this boot already had its attempt
        else
          log "device $SER booted without root; running 40-root-magisk.sh (boot_id=$bid)"
          out=$(ANDROID_SERIAL="$SER" TAG=autoroot timeout 240 "$HERE/40-root-magisk.sh" 2>&1)
          rc=$?
          log "40-root-magisk rc=$rc"
          printf '%s\n' "$out" >> "$LOG"
          LAST_BOOT="$bid"
          sleep 5
        fi
      fi
    fi
  fi
  sleep 3
done
