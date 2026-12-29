# Bootloader unlock — status and next steps (2026-12-29, updated 22:30)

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
- EDL: **entry works** with `adb reboot edl` (verified 2026-12-29 evening) and with
  the hardware key combo. The loader is VIP-gated; a device walk ACKed slots [0]-[5]
  and the pointer now sits at [6] (see below).
- Unlock: not reachable. Every route tried so far ends at an OPPO-signed RSA token or
  at the TEE secure state (details below).

## EDL pipeline (2026-12-29 evening)

### Entry and Sahara

- `adb reboot edl` from root gives `05c6:9008`; the hardware key combo (power off,
  hold Volume Up + Volume Down, plug USB) also works.
- Sahara v2: HWID `0x0010a0e100510000`, MSM_ID `0x0010a0e1` (trinket), OEM_ID
  `0x0051`, PK_HASH `6e91b529aad0307f…d8dbb87b8` (device serial omitted).
- Firehose loader: `prog_firehose_ddr.elf` from the A10 OFP (raw sha256
  `b85da3d1…447626`, ELF sha256 `5c385377…e8e300`). One loader upload per entry.

### VIP digest gate

- After the loader starts, the signed table
  (`DigestsToSign_19328_all_ufs.bin.mbn`, 54 entries = 53 command/data slots plus the
  SHA-256 of chained block 0) is loaded, and from then on every packet the host sends
  must hash to the next slot. A mismatch is NAKed and resets the VIP state.
- Command digest = SHA-256 of the exact bytes sent, wrapped as
  `<?xml version="1.0" encoding="UTF-8" ?>\n<data>\n{CMD}\n</data>` (LF, no trailing
  newline). Data chunks hash the payload bytes.
- The chained table (`ChainedTableOfDigests_19328_all_ufs.bin`, 13,522 entries) is 53
  blocks of 256 slots; the last slot of each block is the SHA-256 of the next block's
  8,192 bytes (`chained[k*256-1] == sha256(block k)`, all 52 links verified).
- Classification of all 13,522 slots: 417 commands (nop/ping 260, patch DISK 65,
  program 67, writever 5, …), 935 zero chunks (1 MiB × 920, …), 394 data chunks that
  match small OFP files, 52 block links, 11,724 data chunks of the sparse-expanded
  system/vendor/userdata/cache/metadata images.
- Device walk: slots [0]-[5] ACKed (nop, configure, getsigndata, verify ping, verify
  data 0x200B, getstorageinfo ppn=65210). The pointer is now at [6], which is
  `<erase … physical_partition_number="0" />`; [6]-[11] erase LUN0-5, so the walk
  stops there on purpose.
- Full flash: 13,576 slots, ~12.85 GiB of payload, 8-13 minutes. The smallest partial
  variant is 7,239 slots.
- What can be written: only the 107 files of the A10 OFP. The digest table is signed
  by OPPO, so any image that is not in the table is rejected before it reaches the
  flash. A modified boot/vbmeta/ABL cannot be flashed through this gate.

## Tried and ruled out

### 1. ABL fastboot gate and XBL verification (C.98 = A.10)

- The gate is `0x33b54` in C.98 (only caller `0x1a58`, "Launching fastboot"); the A.10
  ABL has the same code.
- It reads a token from `opporeserve1`, 4 KiB block `0x45a` (offset `0x45a000`;
  `0x2206` is the eMMC branch — this device is UFS, so `0x45a` is used; the block is
  all-zero on stock).
- Token layout (0x20c = 524 bytes): `+0x04` data_len, `+0x08` data (serial, tag,
  permission, model), `+0x108` sig_len, `+0x10c` sig.
- The gate calls the XBL VerifiedBootDxe protocol `VB_Fastboot_Unlock_Verify`
  (function `0x27c8`, vtable `+0x58`). That function hashes the data with SHA-256 and
  verifies it with RSA-2048 (modulus at `0xd8b1`, 256 B; exponent at `0xd9b1` =
  `0x010001`; key material comes from the TZ MDTP service via SCM fnid `0x02801202`).
  On failure: `fastboot_unlock_verify error and reboot.` → `ResetSystem(0x3e)`.
- ABL also pre-checks the serial (8-byte compare), the model name against the RPMB
  model name, and `IsAllowUnlock`.
- The legacy token layout (byte `0x108` not `"00"`) signs only the 8-byte serial, but
  the same RSA verify is still required.
- XBL does not compare ABL versions: the ABL hash segment has no version/rollback
  field (the first 0xa8 bytes are identical between the device `abl.img` and the A.10
  `abl.elf`; XBL has no "rollback" strings). Only the AVB rollback indices exist, on
  the ABL side (vbmeta/boot).
- Consequence: swapping in another ABL does not help. All OPPO SM6125 ABLs we checked
  (C.98, A.10, CPH1931 A.27, PCHM30 F.14, CPH2061 C.44) chain to the same OPPO ROOT CA
  (SPKI sha256 `0b3424ac…`) and the same Attestation CA as the XBL itself, so XBL
  would accept them, but every one of them keeps the same RSA-token unlock gate.

### 2. devinfo route — disproven on device (2026-12-29)

- Writing `devinfo` `+0xd` / `+0xe` to 1 or to 0 leaves the device locked/green in
  both cases.
- ABL, on every boot, memsets the buffer, rewrites the magic, calls the TEE
  `Is_Device_Secure` (SCM SIP `0x02000604`), overwrites `+0xd`/`+0xe` from that
  result and writes the buffer back. The partition values are not read.

### 3. VB TEE write path (RPMB)

- The unlock/device-state blob lives in RPMB and is accessed through Qseecom →
  keymaster TA (km4) commands `0x202` (read) and `0x203` (write) ("Succeed using rpmb").
- On this device the gate `km_check_is_sw_fuse_blown` (TZ API
  `qsee_is_sw_fuse_blown`) returns `-15`: measured `0x202` → `resp[2]=0xfffffff1`.
- There is no SMC write path for the VB device state; SCM SIP `0x02000604` is a read
  of the security state only.
- Remaining unexplored: the OPPO `cryptoeng` HIDL
  (`vendor.oplus.hardware.cryptoeng@1.0`, `invoke_command` with a command id in
  `buffer[0]`) exposes RPMB read/write helpers; the ids are unknown and would need
  the on-device client libraries.

### 4. AVB (verified boot)

- `vbmeta.img`: algorithm SHA256_RSA2048, `flags=0`, `rollback_index=0`, release
  `avbtool 1.1.0`. Chain descriptors: `system`, `vendor`, `odm` (key sha256
  `462f5774…`) and `boot`, `dtbo`, `recovery` (key sha256 `8d96bdad…`, the same key
  as the top-level vbmeta). `boot`, `dtbo` and `recovery` carry AVB footers.
- The header/aux data is what the RSA-2048 signature covers, so changing `flags`
  breaks the signature; in locked state AVB fails
  (`Error verifying vbmeta image` → `ERROR_VERIFICATION`) and the device does not
  boot.
- In locked state unsigned images are rejected, including via `fastboot boot`.
- Partitions not covered by AVB: `persist`, `misc`, `keystore`, `frp`, `cache`,
  `metadata`, `userdata`, `devinfo`, `modemst1/2`, `fsg`, `opporeserve1-3`, etc.
  (`xbl`, `abl`, … are covered by the secure boot chain instead.) With SELinux
  enforcing there is no generic code-execution path through them.

### 5. OPPO DeepTest unlock code (2026-12-28)

Reached the DeepTest API with a real account (login session + business token) and
called `unlock-condition-match` / `apply-unlock`.

- For CPH1943 every condition is false and `supportDeepTestModel=false` — the model is
  not in the DeepTest programme.
- With a spoofed eligible model the model/version checks pass, but the account checks
  fail (phone bound + real name, register days, continuous login days, quota) and
  `apply-unlock` returns `-1020` (condition not met). With the carrier operator
  value it returns `-1017`.
- External checks: OPPO's official DeepTest list does not include CPH1943; third-party
  unlock services only handle FRP; "9008 unlock" services do not support SM6125; the
  Realme 5 (same SoC) had an official unlock but its server is down; no CPH1943
  success report was found.
- Conclusion: closed without an aged, real-name CN account, and CPH1943 is not a
  DeepTest model anyway.

### 6. ocdt whitelist bypass (public `oplus-ocdt-unlock` method)

Not applicable: the method patches the ocdt project number so a newer ABL's
whitelist accepts the device. This device has no `ocdt` partition and its ABL gate
has no project-number comparison.

### 7. Recovery fastbootd

The recovery ramdisk contains AOSP fastbootd and the ABL understands the
`boot-fastboot` misc command, so fastbootd should be reachable without the fastboot
gate. But the recovery binary has no `flashing unlock` implementation, and the path
has not been exercised yet (needs a reboot test). **Decision 2026-12-29: deferred** —
low expected value for unlock; revisit only if a concrete use appears.

### 8. OPPO engineer service `fastbootUnlock` (2026-12-29)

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

### 9. Automatic EDL entry — superseded

Earlier attempts from the Android side (kernel `reboot edl` when the DT lacked the
IMEM dload nodes, panic with full dump, diag command `0x3A`, direct IMEM write
without `CONFIG_DEVMEM`) all rebooted back to Android without showing `05c6:9008`.
**Since 2026-12-29 evening `adb reboot edl` works** — that is the entry the current
EDL automation uses. The old conclusion ("software-only EDL entry is blocked") is
superseded. See the EDL pipeline section above.

### 10. Community claim: OPPO A11 / A11x unlocked (unverified)

The XDA thread for CPH1943 (topic 4589623) has no procedure. One post
(2025-08-25, user BaldGrid, Chinese) says the bootloader of the OPPO A11 / A11x
(domestic A5/A9 2020, PCHM10 family, same SM6125 platform) was unlocked, then
APatch was used for root, TWRP was ported and LineageOS flashed — and that the
Firehose and abl images cannot be shared.

No procedure, file or corroborating post was found: the user's GitHub only has the
SM6125 kernel tree (its README assumes an already-unlocked bootloader); Coolapk,
OPPO community and Zhihu mirrors gave nothing (the Zhihu guide page could not be
fetched). Treated as an unverified claim.

### 11. fastboot `flashing unlock` handler and the in-memory devinfo write — unreachable (2026-12-29 late)

- The fastboot `flashing unlock` handler (`0x3b294`) does no token check itself: with
  FRP `IsAllowUnlock=1` it shows the on-screen Unlock/Lock menu; physical-key
  confirmation runs `0x2bd38` → `0x275f8`, which writes `devinfo[0xd]=1` in memory
  first and only then calls the TEE write (fails -15, not reverted), so that boot
  would run with `verifiedbootstate=orange`.
- The only way into the ABL fastboot app is `0x33b54` ("Launching fastboot", reached
  only when `OppoBootMode==2`). It requires serial match → model match (RPMB) →
  `VB_Fastboot_Unlock_Verify` (RSA-2048); failure reboots (`0x114b0(0x3e)`). It has
  no reference to devinfo or IsAllowUnlock, so neither can bypass it.
- Tested on device: `adb reboot bootloader` → no fastboot device appears; the phone
  reboots straight back to Android.
- fastbootd (recovery userspace) does not touch the ABL devinfo buffer; an unlock
  request is delegated via BCB to the next boot and hits the same `0x33b54` gate.
- Conclusion: this route is unreachable.

## Reachability summary

Every unlock candidate needs either an **OPPO-signed RSA token**, a **TEE write
primitive**, or a **signed image we do not have**. EDL works, but the VIP gate only
accepts the 107 files of the A10 OFP, so it cannot carry a modified image.

| route | precondition | status |
|---|---|---|
| EDL (`adb reboot edl` / key combo) + A10 VIP loader | USB, signed digest tables | **works**; walk ACKed [0]-[5], pointer at [6]; full flash 13,576 slots / ~12.85 GiB; only the 107 A10 OFP files can be written |
| ABL token / legacy token | root write to `opporeserve1` 0x45a + reboot | rejected: XBL VB verify requires an OPPO RSA-2048 signature over the token |
| devinfo `+0xd`/`+0xe` | root write | disproven on device (ABL overwrites from the TEE state) |
| TEE write via keymaster TA 0x202/0x203 | `/dev/qseecom` + TA | blocked: sw-fuse gate returns -15 |
| AVB bypass (modified vbmeta/boot) | flashing | signature breaks → no boot in locked state |
| DeepTest unlock code | aged CN real-name account, model support | closed for CPH1943 |
| Third-party / 9008 unlock services | — | none support SM6125 / CPH1943 |
| Leaked unlocked ABL / firehose | public files | none (8-gen Snapdragon files only) |
| fastbootd reboot test | BCB `boot-fastboot` | deferred; no `flashing unlock` in recovery |
| fastboot `flashing unlock` (FRP IsAllowUnlock, in-memory devinfo write) | entering fastboot | unreachable: `0x33b54` token gate at "Launching fastboot" (tested: `adb reboot bootloader` never shows a fastboot device) |
| F.98 upgrade | OTA install | not pursued; its gate is stricter |

**Conclusion**: without a TEE 0-day (or an OPPO-signed unlock token) the bootloader
cannot be unlocked. Root via GhostLock + Magisk 31.1 re-apply is the highest level
reachable on this device.

## Next steps (ordered)

1. **Unlock: no open route.** The only unexplored lead is the `cryptoeng` TA RPMB
   command ids (`vendor.oplus.hardware.cryptoeng@1.0`); everything else has been
   closed above.
2. **Keep the root path**: GhostLock + Magisk 31.1 re-applied by the device-side boot
   app (docs/persistence.md).
3. **Optional EDL drill**: the loader and the walk are verified up to [5]; [6]-[11] are
   LUN0-5 erases, so any walk past [5] wipes the device. A backup/restore rehearsal
   would need the full flash (13,576 slots).
4. **F.98 upgrade**: not pursued (2026-12-29); its ABL gate is stricter (new-struct
   token requires byte `0x10c == '1'`, permission is also copied to global `0x79020`,
   plus an RSA-verify counter and secureboot/RPMB conditions).

## Reference facts

- Fastboot gate: `0x33b54` (C.98, same in A.10); caller `0x1a58`; token block
  `opporeserve1` 4 KiB block `0x45a` (offset `0x45a000`, all-zero stock); failure
  `ResetSystem(0x3e)`.
- XBL `VB_Fastboot_Unlock_Verify`: VerifiedBootDxe function `0x27c8`, VB protocol
  vtable `+0x58`; SHA-256 + RSA-2048 (modulus `0xd8b1`, exponent `0xd9b1` =
  `0x010001`); ABL call site `0x34334`; TZ key material via SCM fnid `0x02801202`.
- TEE secure-state read: SCM SIP `0x02000604` (`Is_Device_Secure`), masks `0x67`/
  `0x47` vs `0x40`.
- Keymaster TA (km4): cmd `0x202` read / `0x203` write (RPMB), `0x208` boot-state
  setter; gate `km_check_is_sw_fuse_blown` → `-15`.
- Unlock ability: `gUnlockAbility` = bit 0 of last byte of the last FRP block;
  `flashing unlock` handler at `0x3b294`, checks at `0x3b324`.
- ABL parsed boot commands: `boot-recovery`, `boot-fastboot`, `ffbm-00`, `ffbm-02`
  — `--fastboot` is a fastbootd/recovery argument and is not an ABL string.
- ABL boot-reason `0x3e`/`0x3f` reaches a firmware-upgrade path at `0x1a98` (not the
  unlock gate). The boot-mode value (w20) comes from an XBL protocol
  (`oppoprojectversion`, GUID 0x58d4c, cached at 0x6ce04; normal boot 0x27), not
  from the kernel restart reason.
- Engineer service write target: `opporeserve1` `0x45A000` (same as the gate token
  block), length ≤ 0x1000, no signature check.
- Partitions with editable state: `misc`, `opporeserve1`, `frp`, `devinfo`,
  `cdt`, `persist`, `opporeserve2/3`.
- AVB: vbmeta alg SHA256_RSA2048, flags 0, rollback_index 0; chain keys
  `462f5774…` (system/vendor/odm) and `8d96bdad…` (boot/dtbo/recovery).
- EDL: HWID `0x0010a0e100510000`, PK_HASH `6e91b529aad0307f…d8dbb87b8`; loader `prog_firehose_ddr.elf` raw sha256 `b85da3d1…447626`; VIP signed
  table 54 entries + chained 13,522 (53 blocks × 256, last 210; block link =
  sha256 of the next block).
- Reboot timings (measured during the earlier failed entry attempts): `reboot edl` →
  Android ~60–70 s; panic+full → ~57 s.
