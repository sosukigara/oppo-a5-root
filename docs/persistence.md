# Keeping root across reboots

There is no persistent root partition change: the exploit has to run after every boot. Two ways
to trigger it were tried.

## 1. Host watchdog (works, used)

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

## 2. Device-side boot app (blocked)

An app with a BOOT_COMPLETED receiver ran the exploit inside the app process
(targetSdk 25 → SELinux domain `untrusted_app_25`, which may open /dev/ashmem and /dev/kgsl-3d0).
It got through the leak, the punch and the cred patch, then died on:

```
CRASH sig=31 (SIGSYS) syscall=149   # setresgid
```

Two OPPO/Android facts stop this route:

- App processes carry a seccomp filter. `setresgid` (149) and `mount` (40) are not in its
  whitelist, so they kill the process with SIGSYS.
- Every syscall of a filtered process goes through `oppo_root_check()` (the slow path), which
  panics the device (reboot) when uid/euid/fsuid change inside a syscall that is not one of
  setregid/setgid/setreuid/setuid/setresuid/setresgid. Shell (adb) has no filter, so the host
  route never trips it.

Clearing the filter from kernel memory (zero `task->seccomp`, drop TIF_SECCOMP on all threads
of the process) is implemented in `exploit/src/fops.c` but did not take effect: the runtime log
showed `threads=1` and the SIGSYS still happened. The app was removed to avoid boot loops; the
code for the attempt is not part of this repository.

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
