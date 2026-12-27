# Tested device

| Item | Value |
|---|---|
| Model | OPPO A5 2020, CPH1943 |
| Build | CPH1943EX_11_C.98 (Android 10, ColorOS 7.1) |
| Kernel | 4.14.117-perf+ (arm64, KCFI, THREAD_INFO_IN_TASK) |
| SoC | Snapdragon 665 (SM6125) |
| Bootloader | locked (`ro.boot.flash.locked=1`), verity enforcing; / is ext4 read-only |
| SELinux | enforcing by default; permissive all-types after the exploit |
| seccomp (app) | app processes have a filter; adb shell does not |
| Root | GhostLock (CVE-2026-43499) + configfs write + permissive_map + Magisk 31.1 |
| Result | `magisk64 -v` → 31.1:MAGISK:R, `su -c id` → uid=0 |

Not tested on: CPH1931 / CPH1933 / CPH1935 / CPH1959 or C.97 and older builds. They use the
same kernel family; offsets in `exploit/targets/oppo-cph1931/target.h` are build specific and
must be re-derived (symbols from the matching vmlinux).

Persistence: state is lost at reboot; re-run `scripts/40-root-magisk.sh` or use the watchdog in
docs/persistence.md.
