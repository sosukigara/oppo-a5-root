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
- It reads a token block from `opporeserve1`: 4 KiB block `0x45a` (offset `0x45a000`;
  the `0x2206` alternative is the eMMC branch — this device is UFS, so `0x45a` is
  used; the block is all-zero on stock). It parses serial / tag / permission / model
  from it and calls the XBL VB protocol `VBVerifyFastbootUnlockVerify`. On failure:
  `fastboot_unlock_verify error and reboot.` → `ResetSystem(0x3e)`.
- The gate does **not** consult the unlocked state (no devinfo read inside `0x33b54`).
  The gate code only compares the serial, compares the model against the RPMB model
  name (`get_model_name_from_rpmb`) and calls VB: no project-number whitelist in ABL
  (whether the XBL VB verify adds one is unknown — its code is not in any image we
  can inspect).
- The parser copies fixed-size fields only (no length/layout overflow found). The
  legacy format (bytes at `0x108` not `"00"`) skips the permission/model fields and
  passes a zeroed struct to the same VB verify; whether XBL accepts it is untested.
- `flashing unlock` needs more than the FRP "unlock ability" bit (`gUnlockAbility`):
  the devinfo unlocked byte, the display state and the VB state-write (`0x275f8`)
  also matter. Root can write `frp`/`devinfo` as block devices, but fastboot cannot be
  entered without a valid token — the gate runs before USB init.

### 3. ocdt whitelist bypass (public `oplus-ocdt-unlock` method)

Not applicable: the method patches the ocdt project number so a newer ABL's
whitelist accepts the device. This device has no `ocdt` partition and its ABL gate
has no project-number comparison.

### 4. Recovery fastbootd

The recovery ramdisk contains AOSP fastbootd and the ABL understands the
`boot-fastboot` misc command, so fastbootd should be reachable without the fastboot
gate. But the recovery binary has no `flashing unlock` implementation, and the path
has not been exercised yet (needs a reboot test). **Decision 2026-12-29: deferred** —
low expected value for unlock; revisit only if a concrete use appears.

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
- `diag` command `0x3A` (`RESTART_DLOAD`): `/dev/diag` does not exist by default but
  can be created (`mknod /dev/diag c 236 0`) and opened/written from `su` with no
  SELinux denials. With `dload_mode=full`, an 8-byte diag packet whose payload starts
  with `0x3A` makes the diag driver set `RESTART_DLOAD` and call
  `kernel_restart(NULL)`. Device rebooted normally (no 9008).
- Direct IMEM write: `CONFIG_DEVMEM` is not set (`/dev/mem` open fails with ENXIO
  even after `mknod`), `CONFIG_MODULE_SIG_FORCE=y` blocks unsigned modules,
  `CONFIG_OF_OVERLAY=n`, `CONFIG_KEXEC=n`, `CONFIG_KPROBES=n`, `CONFIG_PROC_KCORE=n`;
  no known debugfs interface gives a physical-memory write.
- Implication: software-only EDL entry is blocked on this build unless a kernel
  arbitrary-write primitive (or a TEE/SCM bypass) is found. Whether SCM dload is
  even available was not determined: the kernel has an alternative TCSR write
  (`0x03d3000`, `tcsr-boot-misc-detect`) when `scm_dload_supported` is false, and
  which branch ran is unknown (shutdown-time dmesg was not captured).

### 6. OPPO engineer service `fastbootUnlock` (2026-12-29)

`services.jar` exposes `OppoEngineerService$BinderService.fastbootUnlock(byte[], int)`,
which calls `nativeSaveEngineerData(0xF4277, data, len)` in the vendor HAL
`vendor.oppo.engnative.engineer@1.0-service`. The framework-side permission check
allows only callers with appId 1000/1001 (root could `setuid(1000)` to pass it).

Static analysis of the HAL (aarch64):
- type `0xF4277` (ACTION_FASTBOOT_UNLOCK) ends in `write_file_at`: `data` is written
  verbatim to the same block the ABL gate reads — `opporeserve1` offset `0x45A000`
  (length ≤ 0x1000, length check only). eMMC boards would use `0x440C00`.
- There is **no signature or field validation** in this path; the bytes and the
  destination are exactly what root already does with `dd` on `opporeserve1` (the
  synthetic-token test wrote the same block directly).
- The only other unlock-adjacent action is a write-protect flag: an 8-byte value
  (magic `0x29041CE`) at `opporeserve1` `0x42D000` — no effect on the unlock state.

Conclusion: not a bypass. The service is just another way to put bytes into the
token block; `VBVerifyFastbootUnlockVerify` still rejects them.

### 7. Community claim: OPPO A11 / A11x unlocked (unverified)

The XDA thread for CPH1943 (topic 4589623) has no procedure. One post
(2025-08-25, user BaldGrid, Chinese) says the bootloader of the OPPO A11 / A11x
(domestic A5/A9 2020, PCHM10 family, same SM6125 platform) was unlocked, then
APatch was used for root, TWRP was ported and LineageOS flashed — and that the
Firehose and abl images cannot be shared.

No procedure, file or corroborating post was found: the user's GitHub only has the
SM6125 kernel tree (its README assumes an already-unlocked bootloader); Coolapk,
OPPO community and Zhihu mirrors gave nothing (the Zhihu guide page could not be
fetched). Treated as an unverified claim. If true, the route would rely on
non-public signed images (Firehose or unlocked abl) and would again start from EDL.

## What still works for EDL

Hardware key combo (the standard Qualcomm/OPPO combination; **not verified on this
device yet**): power the phone off, hold Volume Up + Volume Down, plug USB →
Qualcomm HS-USB QDLoader 9008.

Then, with the SM6125 firehose loader from the F.98 package for this product
(`prog_firehose_ddr.elf` / `prog_firehose_ddr_ufs.elf`, sha256 `d77fd8d5…`; another
loader we hold with sha256 `eb10ff65…` is a different file — do not mix them up):

1. read the GPT and back up every partition (at minimum `abl`, `xbl`, `vbmeta`,
   `cdt`, `frp`, `devinfo`, `opporeserve1`, `misc`, `persist`),
2. verify a read-back / restore path,
3. only then make experiments that can brick (ABL / XBL / vbmeta / misc / CDT).

## Reachability summary

Every remaining unlock candidate depends on one of two things: an **EDL (9008)
session** or a **new kernel/TEE primitive**. Everything reachable purely from the
Android side has been tried (above) and does not change the unlock gate.

| route | precondition | status |
|---|---|---|
| Hardware EDL key combo + F.98 firehose → backup → experiments | physical key combo | not verified yet; the only route that can produce a full backup |
| Kernel arbitrary write → IMEM cookie → warm reset | kernel R/W from root on 4.14.117 | research in progress (KGSL / CVE-2023-33107 path); no success yet |
| TEE / QSEECom → SCM / RPMB state | `/dev/qseecom` O_RDWR (denied from our context today) + a QSEE exploit | research |
| Engineer service `fastbootUnlock` | root | no effect (same as `dd` to `opporeserve1` 0x45A000) |
| ABL token / legacy token / boot-reason `0x3e`/`0x3f` | root write + reboot | token rejected by XBL VB; legacy untested (deferred); 0x3e/0x3f unreachable from root |
| DeepTest unlock code | aged CN real-name account, model support | closed for CPH1943 |
| Leaked unlocked ABL / firehose | public files for SM6125 / CPH1943 | none public (8-gen Snapdragon files only; unverified A11/A11x claim) |
| fastbootd reboot test | BCB `boot-fastboot` | deferred; no `flashing unlock` in recovery |
| F.98 upgrade | OTA install | not pursued; its gate is stricter |

## Next steps (ordered)

1. **EDL safety net** (needs the key combo): full partition backup, confirm restore.
2. **Kernel arbitrary write → IMEM cookie** (no hardware needed, research):
   the kernel would have written the emergency-download cookie at IMEM base
   (`0xc125000` from DT) + `0xfe0` = `0xc125fe0`:
   `0x322A4F99, 0xC67E4350, 0x77777777` (3 × u32), then a warm reset. (The normal
   download-mode cookie is at IMEM + 0: `0xE47B337D, 0xCE14091A`.)
   Needs a working 4.14.117 (Jan 2022) kernel write primitive usable from root.
3. **TEE / SCM**: the unlock state is thought to live in RPMB (Keymaster
   `VBRwDevice`; ABL strings `get_model_name_from_rpmb`, `set_boot_info_to_rpmb`,
   `KeyMasterSetRotAndBootState`) — inference from strings, not proven. The SCM
   dload command (`SCM_SVC_BOOT/SCM_DLOAD_CMD`, `SCM_EDLOAD_MODE=0x01`) did not
   produce EDL. Public QSEE research (e.g. CVE-2021-1961) is a long shot.
4. **ABL token parser**: block `0x45a` of `opporeserve1` is attacker-controlled from
   root, but the gate runs before USB init and every failure just resets. Parse
   review: fixed-size copies only. A synthetic token (serial/tag/permission/model)
   plus `adb reboot bootloader` still stayed out of fastboot (no direct log evidence
   of how far the parse got — the ABL log area was overwritten by the next boot).
   Remaining ideas: legacy-format token (XBL acceptance unknown; deferred 2026-12-29,
   low expectation). The boot-reason `0x3e`/`0x3f` firmware-upgrade path is closed:
   the boot-mode value comes from an XBL protocol (`oppoprojectversion`), not from
   kernel restart reasons, so it is not reachable from root.
5. **Leaked unlock assets**: no OPPO-signed unlocked ABL for SM6125 / CPH1943 found
   publicly (the files circulating are for 8-gen Snapdragon models). One unverified
   community claim says A11/A11x were unlocked with non-public Firehose/abl (§7).
6. **DeepTest** only if an aged, real-name CN account becomes available; whether the
   resulting code is bound to the device serial is untested.
7. **fastbootd reboot test** — deferred (2026-12-29): recovery has no
   `flashing unlock`; low expected value.
8. **F.98 upgrade** — not pursued at this time (2026-12-29); revisit only if the C.98
   analysis is exhausted. F.98's ABL gate is stricter (new-struct token requires
   byte `0x10c == '1'`, permission is also copied to global `0x79020`, plus an
   RSA-verify counter and secureboot/RPMB conditions); its token read still uses the
   same `0x45a`/`0x2206` block selector.

## Reference facts

- Fastboot gate: `0x33b54`; caller `0x1a58`; token block `opporeserve1` 4 KiB block
  `0x45a` (offset `0x45a000`, all-zero stock); failure `ResetSystem(0x3e)`.
- Unlock ability: `gUnlockAbility` = bit 0 of last byte of the last FRP block;
  `flashing unlock` handler at `0x3b294`, checks at `0x3b324` (the "not allowed"
  branch when the bit is 0).
- ABL parsed boot commands: `boot-recovery`, `boot-fastboot`, `ffbm-00`, `ffbm-02`
  — `--fastboot` is a fastbootd/recovery argument and is not an ABL string.
- F.98 (ColorOS 11) gate: `0x46e60`; token read wrapper `0x473a0` still selects
  `0x45a`/`0x2206`.
- ABL boot-reason `0x3e`/`0x3f` reaches a firmware-upgrade path at `0x1a98` (not the
  unlock gate). The boot-mode value (w20) comes from an XBL protocol
  (`oppoprojectversion`, GUID 0x58d4c, cached at 0x6ce04; normal boot 0x27), not
  from the kernel restart reason, so root cannot select it.
- Engineer service write target: `opporeserve1` `0x45A000` (same as the gate token
  block), length ≤ 0x1000, no signature check.
- Partitions with editable state: `misc`, `opporeserve1`, `frp`, `devinfo`,
  `cdt`, `persist`, `opporeserve2/3`.
- Reboot timings measured: `reboot edl` → Android ~60–70 s; panic+full → ~57 s.
