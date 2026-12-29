# Bootloader unlock — status and next steps (2026-12-29)

Goal: unlock the bootloader of the OPPO A5 2020 (CPH1943, C.98) so it can be used as a
regular rooted phone (custom images, AVB off). Root itself is already working without
an unlocked bootloader (GhostLock + Magisk 31.1, re-applied after every boot); this
document is only about the unlock.

## Current state

- Bootloader: **locked**. `ro.boot.verifiedbootstate=green`, `ro.boot.flash.locked=1`,
  `ro.boot.vbmeta.device_state=locked`, SELinux enforcing.
- Root: working, uid 0 via Magisk 31.1; device-side boot app re-roots ~1.5 min after
  every boot (see docs/persistence.md).
- Device: A-only (no slots), non-dynamic partitions (no super), no `ocdt` partition
  (only Qualcomm `cdt`), OPPO project number 19328.

## Tried and ruled out

### 1. OPPO DeepTest unlock code (2026-12-28)

Reached the DeepTest API with a real account (login session + business token) and
called `unlock-condition-match` / `apply-unlock`.

- For CPH1943 every condition is false and `supportDeepTestModel=false` — the model is
  not in the DeepTest programme.
- With a spoofed eligible model the model/version checks pass, but the account checks
  fail (phone bound + real name, register days, continuous login days, quota) and
  `apply-unlock` returns `-1020` (condition not met). With the carrier operator
  value it returns `-1017`.
- Conclusion: closed without an aged, real-name CN account, and CPH1943 is not a
  DeepTest model anyway.

### 2. ABL fastboot gate (C.98 abl partition)

- The token gate is `0x33b54` (only caller: `0x1a58`, "Launching fastboot").
- It reads a token block from `opporeserve1` (LBA `0x45a`; alt `0x2206`), parses
  serial / tag / permission / model from it, and calls the XBL VB protocol
  `VBVerifyFastbootUnlockVerify`. On failure: `fastboot_unlock_verify error and
  reboot.` → `ResetSystem(0x3e)`.
- The gate does **not** consult the unlocked state (no devinfo read inside `0x33b54`),
  and it has **no project-number whitelist** (searched for the known whitelist values
  used by newer ABLs: absent; no `ocdt` partition to patch).
- `flashing unlock` itself only needs the FRP "unlock ability" bit
  (`gUnlockAbility`), which is writable from root — but fastboot cannot be entered
  without a valid token, and the gate runs before USB init.

### 3. ocdt whitelist bypass (public `oplus-ocdt-unlock` method)

Not applicable: the method patches the ocdt project number so a newer ABL's
whitelist accepts the device. This device has no `ocdt` partition and its ABL has no
whitelist check.

### 4. Recovery fastbootd

The recovery ramdisk contains AOSP fastbootd and the ABL understands the
`boot-fastboot` misc command, so fastbootd is reachable without the fastboot gate.
But the recovery binary has no `flashing unlock` implementation.

### 5. Automatic EDL (9008) entry (2026-12-29)

All attempts rebooted back to Android; `05c6:9008` never appeared on USB.

- `adb reboot edl`: init (Android 10) passes `edl` to `LINUX_REBOOT_CMD_RESTART2`,
  and the kernel's `msm_restart_prepare("edl")` calls `enable_emergency_dload_mode()`.
  However the device tree has **no** `qcom,msm-imem-download_mode` /
  `qcom,msm-imem-emergency_download_mode` nodes (dmesg: "unable to find DT imem
  DLOAD mode node" / "EDLOAD mode node"), so the kernel cannot write the IMEM cookie.
  The SCM flag alone did not make the boot ROM enter EDL.
- Panic with full dump: `/sys/kernel/dload/dload_mode` → `full`, sysrq enabled,
  `echo c > /proc/sysrq-trigger`. Device rebooted normally (no 9008).
- Direct IMEM write: `CONFIG_DEVMEM` is not set (`/dev/mem` open fails with ENXIO
  even after `mknod`), `CONFIG_MODULE_SIG_FORCE=y` blocks unsigned modules,
  `CONFIG_OF_OVERLAY=n`, `CONFIG_KEXEC=n`, `CONFIG_KPROBES=n`; no debugfs surface
  gives a physical-memory write.
- Implication: software-only EDL entry is blocked on this build unless a kernel
  arbitrary-write primitive (or a TEE/SCM bypass) is found.

## What still works for EDL

Hardware key combo (requires one physical action): power the phone off, hold
Volume Up + Volume Down, plug USB → Qualcomm HS-USB QDLoader 9008.

Then, with the SM6125 firehose loader (a signed `prog_firehose_ddr` ELF for this
platform is already known to us):

1. read the GPT and back up every partition (at minimum `abl`, `xbl`, `vbmeta`,
   `cdt`, `frp`, `devinfo`, `opporeserve1`, `misc`, `persist`),
2. verify a read-back / restore path,
3. only then make experiments that can brick (ABL / XBL / vbmeta / misc / CDT).

## Next steps (ordered)

1. **EDL safety net** (needs the key combo): full partition backup, confirm restore.
2. **Kernel arbitrary write → IMEM cookie** (no hardware needed, research):
   the kernel would have written the emergency-download cookie at IMEM base
   (`0xc125000` from DT) + `0xfe0` = `0xc125fe0`:
   `0x322A4F99, 0xC67E4350, 0x77777777` (3 × u32), then a warm reset. (The normal
   download-mode cookie is at IMEM + 0: `0xE47B337D, 0xCE14091A`.)
   Needs a working 4.14.117 (Jan 2022) kernel write primitive usable from root.
3. **TEE / SCM**: the unlock state lives in RPMB (Keymaster `VBRwDevice`); the SCM
   dload command (`SCM_SVC_BOOT/SCM_DLOAD_CMD`, `SCM_EDLOAD_MODE=0x01`) did not
   produce EDL. Public QSEE research (e.g. CVE-2021-1961) is a long shot.
4. **ABL token parser**: the `opporeserve1` token block is attacker-controlled from
   root, but the gate runs before USB init and every failure just resets; a
   memory-corruption in ABL would have to give code execution before the reset.
5. **Leaked unlock assets**: no OPPO-signed unlocked ABL for SM6125 / CPH1943 found
   publicly (the files circulating are for 8-gen Snapdragon models).
6. **DeepTest** only if an aged, real-name CN account becomes available; whether the
   resulting code is bound to the device serial is untested.

## Reference facts

- Fastboot gate: `0x33b54`; caller `0x1a58`; failure `ResetSystem(0x3e)`.
- Unlock ability: `gUnlockAbility` = bit 0 of last byte of the last FRP block;
  `flashing unlock` handler at `0x3b294`, checks at `0x3b324`.
- ABL parsed boot commands: `boot-recovery`, `boot-fastboot`, `--fastboot`,
  `ffbm-00`, `ffbm-02`.
- Partitions with editable state: `misc`, `opporeserve1`, `frp`, `devinfo`,
  `cdt`, `persist`, `opporeserve2/3`.
- Reboot timings measured: `reboot edl` → Android ~60–70 s; panic+full → ~57 s.
