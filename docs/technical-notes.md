# Technical notes — CPH1943 / C.98

Collected details from the port and from the debugging sessions. Kernel: Android 10,
4.14.117-perf+ (C.98), arm64, THREAD_INFO_IN_TASK, KCFI, OPPO root check enabled.

## Exploit shape

Source: `exploit/` (derived from GhostLock-OPPO-PCKM00, Apache-2.0).

| Stage | Mechanism |
|---|---|
| KASLR + fake page | KGSL stale fence path: kernel base and a controlled 4 KB page (later used for fake objects) |
| Trigger | futex PI UAF + pselect fd_set: rewrite configfs file ops to a fake fops table in the controlled page |
| Read | configfs read with fake dentry/attribute → arbitrary kernel read |
| Write | fake configfs attribute with `store = memcpy` (write buffer stays in the controlled page); `attr->store(NULL, page, n)` copies `n` bytes to the target address |
| uid 0 | securebits (SECBIT_NO_SETUID_FIXUP) + caps patch through the memcpy store, then `setresuid(0,0,0)` / `setresgid(0,0,0)` (whitelisted syscalls, see below) |
| SELinux | fake `policydb.permissive_map` ebitmap: 8 nodes at page offset 0xb00, high bit 3072, covering types 0..3071; write 1s into each node |
| init domain | change own cred SID to 1 (init SID), setns into `/proc/<adbd pid>/ns/mnt` |
| Magisk | bind mount `/data/local/tmp/sbsu` → `/sbin`; run `/sbin/magisk64 --daemon`; insert policy row for uid 2000 via `magisk64 --sqlite`; make `/sbin/su` a symlink to magisk64 |
| Cleanup | restore `ashmem_misc->fops` (see docs/persistence.md "Reboots after rooting") |

Relevant knobs (env, see `exploit/src` for the full list):

```
KCFI_UNLOCK_CHAIN=early      chain variant (early unlock) that works on C.98
KCFI_MAX_ATTEMPTS=1
KCFI_FOPS_RW=file            configfs file-based read/write
KCFI_WRITE_ROOT=1            enable the write-root stage
KCFI_HOLD=1                  keep the process alive 600 s (holds the KGSL page)
KCFI_HOLD_FOREVER=1          keep it alive forever (used when the page must stay mapped)
KCFI_G29=1                   Magisk bootstrap stage
KCFI_SID_PID=<adbd pid>      process whose mount namespace to join; auto-detected from /proc when unset
KCFI_LOG_DIR=<dir>           where preload.c puts its disk log (default /sdcard/Download or /data/local/tmp)
```

## oppo_root_check

OPPO adds a check around syscalls in the slow path (seccomp/ptrace/audit active — this means
every app; plain adb shell has no seccomp so it takes the fast path):

- snapshot uid/euid/fsuid at syscall entry
- if uid == 0 at entry → skip
- if any of uid/euid/fsuid changed during the syscall and the syscall number is not
  setregid/setgid/setreuid/setuid/setresuid/setresgid (143..147, 149) → `oppo_root_reboot()`:
  printk + panic, the device reboots.

Consequences for the exploit:

- `KCFI_WRITE_ROOT` must never change uid/euid/fsuid through the memcpy store; patch
  securebits/caps, then let the whitelisted `setresuid`/`setresgid` do the uid change.
- Never change uid while running under a seccomp filter (e.g. inside an app). A device-side
  BOOT_COMPLETED app also hits SIGSYS on `setresgid` because it is not whitelisted in the
  app seccomp policy (see docs/persistence.md).

## Kernel offsets and memory layout (C.98)

- `target.h` holds all offsets used: task_struct (ti flags 0x0, seccomp 0x8c8, tgid 0x66c,
  pid 0x670, tasks 0x568, files 0x850, cred 0x6f0, comm 0x6a8 ...), cred, file, dentry.
- The KGSL page layout reserves 0x000..0x900 for fake task, and 0xd00..0xf80 for the configfs
  workspace (FDEN, FSD, FPAR, FSD2, FATTR, SCR). Do not place ebitmap nodes in those ranges —
  0xb00..0xd00 is free and used for the permissive map (8 × 384 bits).
- The fake SID switch needs `file->f_security->sid` updated for fds the exploit keeps using;
  otherwise file_has_perm denies "old_sid:fd use" first.
- `/debug_ramdisk` does not exist as a mount on this device, so MAGISKTMP is `/sbin`
  (bind mount of a writable directory).
- magiskd's `is_client()` compares the inode of `/proc/<pid>/exe` with its own binary, so
  `su` and `magisk` must be symlinks to the same file (magisk64).
- The su child shell stays in `u:r:oppo_shell:s0`; with per-type permissive it was denied, so
  all types must be permissive (the 8-node permissive_map above).

## Debugging signals

- The exploit writes a disk log (`preload.c`) and traces to kernel log (`pr_info`):
  look for `cfi wr: DONE`, `cfi wr: misc fops restore`, `cfi wr: seccomp cleared`,
  `cfi wr: resuid2 ...`, `cfi g29: ...`.
- `su -c "dmesg -w"` on a rooted session is the quickest way to see a panic that happens a
  minute or two after root.
- Failure modes seen: "1 punch per boot" (re-running the exploit on the same boot fails),
  overlap of the ebitmap with the workspace (crashes 1-2 min after root), ashmem fops left
  hijacked (oops in OppoGuardElfHan).
