# Device-side persistence plan (done)

Goal: after every reboot the phone re-roots itself with no PC attached.
Result (2026-12-28): works — see docs/persistence.md section 2. The app does not
run the exploit in its own process (app-context punch was unreliable); it connects
to the phone's own adbd on 127.0.0.1:5555 (persist.adb.tcp.port=5555) and runs the
exploit in shell context. 4 consecutive cold boots rooted ~2.5 min after boot.
The host watchdog stays as a fallback.

Superseded notes on the app-process attempt follow.

## What we know (2026-12-27)

- The exploit itself works in the app process up to the cred patch:
  `cfi wr: enf set=0 ...` is reached, then the process dies.
- The app seccomp filter (AOSP `SECCOMP_BLOCKLIST_APP.TXT`) blocks
  `setresgid` (149) → SIGSYS. It also blocks `mount` / `umount2` and a few
  other syscalls. `setresuid` is explicitly allowed (zygote needs it before
  the filter is installed), and `setns`, `execve`, `fork` are not blocked.
- `oppo_root_check` (the slow-path uid check) is NOT a problem for the app
  route: uid changes only inside `setresuid` (in the whitelist) and after
  that the snapshot uid is 0, which skips the check.
- Kernel: `CONFIG_UEVENT_HELPER=y`, `CONFIG_STATIC_USERMODEHELPER` is not
  set, `/sys/kernel/uevent_helper` exists (empty), `/proc/sys/kernel/modprobe`
  exists, `core_pattern` = `/data/core/%E.%p.%e`. Root (uid 0 + full caps +
  permissive) can set those and have the kernel run a program outside the
  app's seccomp filter.
- Other routes ruled out: / is read-only with verity, bootloader locked, no
  init trigger that executes from /data. EDL 9008 needs a signed firehose for this
  product (the F.98 package ships `prog_firehose_ddr*.elf`; the route also needs the
  hardware key combo, not yet verified on this device), so it is a dead end for
  now — see docs/unlock-status.md.

## Fixes to try

1. **Skip setresgid in the app context** (uid 0 comes from `setresuid`, which
   is allowed). Add an env flag (e.g. `KCFI_NO_SETRESGID=1`) or skip when
   `getuid()==0`; print the result. Expected: the chain gets past the crash.
2. **Do the one blocked operation (bind mount /sbin) outside the filter.**
   Use a kernel usermodehelper:
   - write `/sys/kernel/uevent_helper` (root + CAP_SYS_ADMIN, both available
     after the cred patch) to a helper script in /data/local/tmp
   - trigger a uevent (write "add" to some /sys/.../uevent)
   - the helper runs as root with no seccomp: `mount --bind /data/local/tmp/sbsu /sbin`
   - then the app process continues (exec magisk, sqlite policy, symlink su)
   Fall back to modprobe (`/proc/sys/kernel/modprobe`) or core_pattern pipe
   if uevent_helper is refused. The existing "clear TIF_SECCOMP + task->seccomp
   on all threads" code in fops.c stays as an alternative once the walk is fixed.
3. **Check the seccomp-clear walk while we are at it.** The runtime log said
   `threads=1`, which suggests the task walk or the tgid match is wrong (the
   crashing thread tid 8056 != pid 7986). Add a debug pass in shell context that
   prints pid/tgid/comm for the first ~20 tasks and compare with /proc.

## Work packages

- WP1 — dump the task list through the exploit in shell context (host script),
  compare `pid/tgid/comm/flags/seccomp` with /proc, confirm TASK_* offsets.
- WP2 — patch exploit for app context: skip setresgid; usermodehelper mount
  helper; keep seccomp-clear as a backup.
- WP3 — rebuild the BOOT_COMPLETED app harness (receiver + foreground service
  + System.loadLibrary("preload"), targetSdk 25, KCFI_HOLD_FOREVER=1).
- WP4 — reliability on ColorOS: battery whitelist / deviceidle whitelist,
  verify BOOT_COMPLETED on cold boot, keep the process alive (the KGSL page
  must stay held), 3 consecutive reboot tests, bootloop guard (app gives up
  after N failed attempts; adb can still disable it).
- WP5 — end-to-end: reboot with the host unplugged, `su -c id` comes back
  within ~60 s, no host watchdog involved.
- WP6 (parked) — EDL / ocdt bootloader unlock route; status and next steps in
  [docs/unlock-status.md](unlock-status.md).

## Test order

1. app install (host) → launch once → reboot → adb logcat / app log → check
   where the chain stops with fix 1 only.
2. add the usermodehelper mount → repeat → expect magisk64/su from the app run.
3. repeat 3 cold boots; measure time to su and process lifetime (>= 15 min).
4. remove/disable the host watchdog for the final test.
