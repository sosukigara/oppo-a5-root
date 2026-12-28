# Keeping root across reboots

There is no persistent root partition change: the exploit has to run after every boot. Two ways
to trigger it work — the device-side boot app (no PC needed) and the host watchdog (fallback).

## 1. Host watchdog (works, fallback)

`scripts/41-auto-root.sh` polls adb every 3 seconds. When a device finishes booting
(`sys.boot_completed`) and has no `/sbin/su`, it runs `scripts/40-root-magisk.sh` once per boot
(tracked by `/proc/sys/kernel/random/boot_id`).

Run it as a systemd user service:

```bash
mkdir -p ~/.config/systemd/user
cat > ~/.config/systemd/user/oppo-autoroot.service <<'EOF'
[Unit]
Description=OPPO A5 auto root watchdog (GhostLock)
After=network.target

[Service]
Type=simple
ExecStart=$HOME/oppo-a5-root/scripts/41-auto-root.sh
Restart=always
RestartSec=5

[Install]
WantedBy=default.target
EOF
systemctl --user daemon-reload
systemctl --user enable --now oppo-autoroot.service
loginctl enable-linger $USER     # start without an interactive login
```

Measured: after a reboot the phone is rooted again in about 60-70 s without touching anything.
The watchdog needs the host that has adb access; it does not live on the phone.

Log: `~/a5/notes/autoroot.log` (override with `AUTOROOT_LOG`).
Set `ANDROID_SERIAL` if more than one device is attached.

## 2. Device-side boot app (works, no PC needed)

`bootapp/` is a small app (package `dev.ghostroot.boot`) that re-roots the phone after each
boot with no PC attached. It does **not** run the exploit in its own process: an app process
carries a seccomp filter, and the KCFI punch is unstable there (measured: 1 success, 1 fops
verify miss, 2 panics — all on identical boots). Instead the app speaks the adb protocol to the
phone's own adbd over TCP and runs the exploit in a `shell`-domain process — the same context
as the host watchdog path, which has been reliable.

How it works:

1. Once, while rooted: `setprop persist.adb.tcp.port 5555`. adbd then listens on TCP :5555 at
   every boot (the property is persisted by the property service in /data/property).
2. Push the host adb **private** key to the app's external files dir:
   `adb push ~/.android/adbkey /sdcard/Android/data/dev.ghostroot.boot/files/adbkey`.
   No adb_keys edit is needed — that key is already in `/data/misc/adb/adb_keys` (the host is
   authorized). The app copies it into its internal files dir on use.
3. Build and install:
   `cd bootapp && ./build.sh && adb install ghostboot.apk`, then
   `adb shell pm enable --user 0 dev.ghostroot.boot`. Open the app once (it starts
   `HoldService`); a BOOT_COMPLETED delivery happens on every following boot.
4. On boot `BootReceiver` starts `HoldService`, which waits until uptime >= 90 s (ColorOS
   "Athena" kills background apps ~10 s after BOOT_COMPLETED; a killed attempt mid-punch leaves
   the kernel unsafe), then connects to 127.0.0.1:5555, authenticates (AUTH token signed as
   adb's PKCS#1 DigestInfo over the raw token — **not** SHA1(token)), opens `shell:` and runs
   the same `LD_PRELOAD` command as scripts/40-root-magisk.sh.
5. The command backgrounds the exploit inside a subshell (`(setsid env ... id ... &)`), sleeps
   2 s so `setsid()` completes, echoes `LAUNCHED` and lets the shell exit on its own. The app
   gets `CLSE` right away, records `boot_id` and never needs the adb session again. The exploit
   ends up with PPID 1 (own session), so later events cannot reach it.

Measured: root is back ~85 s after boot (BOOT_COMPLETED at ~60 s → wait to 90 s → exploit
~15 s). Verified on cold boots. The detached launch also fixes a crash: if the adb session is
closed while the shell is still alive (e.g. the app is updated with `adb install -r`, which
kills the app), adbd kills the shell's process group; the exploit dies, and closing its
corrupted fds panics the kernel in `__dentry_kill` (captured: `Unable to handle kernel write to
read-only memory at virtual address 00000008`, `do_exit → __fput → dput → __dentry_kill`).
With the shell exiting cleanly first, a reinstall while rooted leaves root up
(tested: `adb install -r` → `Success`, `su -c id` still uid=0, exploit PID alive with PPID 1,
no panic).

- Needs `/data/local/tmp/preload_cph1943.so` and `/data/local/tmp/pkg/` on the phone (the same
  files scripts/40-root-magisk.sh pushes; both survive reboots).
- The app itself still cannot map `/data/local/tmp/preload_cph1943.so` (SELinux
  `untrusted_app_25`); that is why the exploit is executed through adbd's shell.
- adbd's TCP port is reachable on the network, but authentication is required (same key check
  as USB) and the key list is /data/misc/adb/adb_keys.

Why the app-process route was dropped (kept for reference):

- App seccomp (AOSP `SECCOMP_BLOCKLIST_APP.TXT`) blocks `setresgid` (149) and `mount` (40) →
  SIGSYS. Fixed with `KCFI_NO_SETRESGID=1` and the `KCFI_UMH_MOUNT=1` uevent_helper detour.
- After those fixes the app reached the cred patch and setresuid, but the punch itself was
  unreliable (see numbers above) — the seccomp filter / app cgroup changes the timing. The env
  flags remain in the exploit so the app route can still be retried later.

## Reboots after rooting (fixed)

During bring-up the phone rebooted 1-2 minutes after every successful root. A kernel log stream
(`su -c "dmesg -w"`) caught it:

```
Unable to handle kernel paging request at virtual address 746174732d7972   ("ry-stat")
Call trace:
 __arch_copy_to_user+0x68/0x248
 configfs_read_file+0xb0/0xf0
 ...
 SyS_read+0x54/0xb8
 oppo_root_check+0x20/0xf0
```

The process was OppoGuardElfHan (OPPO's guard daemon), not a root check: the exploit had left
the ashmem miscdevice `fops` pointing at its fake fops, so any `read()` of /dev/ashmem by
another process ran `configfs_read_file` on a non-configfs file → oops → panic.

The exploit now restores the original `ashmem_fops` pointer at the end of the chain
(`cfi wr: misc fops restore cur=... orig=... after=...`). After that the phone stays up;
verified with polling for 5+ minutes after root and across two reboot cycles (auto-root 65 s
and 60 s after boot, followed by 100 s of stability checks).
