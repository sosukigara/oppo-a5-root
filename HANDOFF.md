# Handoff — CPH1943 complete root / bootloader unlock (2026-12-30)

## Goal and definitions

- Goal: **complete root** = bootloader unlock + permanent root.
- Current state: root is already working via Magisk 31.1 + GhostLock (re-applied by
  the device boot app ~1.5 min after every boot; see `README.md`, `docs/persistence.md`).
  The bootloader is still **locked** (`ro.boot.flash.locked=1`,
  `verifiedbootstate=green`). This handoff is about the unlock; details are in
  `docs/unlock-status.md`.
- Device: OPPO A5 2020 (CPH1943, C.98, Android 10 / ColorOS 7.1, trinket / SM6125,
  A-only, UFS). Data wipe is user-approved, but backups are still mandatory before
  any partition write (see Safety).

## Walls found — routes ruled out

- **ABL token gate / XBL verification:** ABL reads an unlock token from `opporeserve1`
  (UFS block `0x45a`) and calls XBL `VB_Fastboot_Unlock_Verify`, which is a strict
  RSA-2048 PKCS#1 v1.5 signature check (SHA-256 of the token data) with a TZ/MDTP key.
  No valid OPPO-signed token, no unlock. Swapping in another stock ABL does not help:
  all checked SM6125 ABLs chain to the same OPPO ROOT CA and keep the same gate.
- **devinfo `+0xd` / `+0xe`:** disproven on-device. ABL memsets the buffer every boot,
  calls TEE `Is_Device_Secure` (SCM SIP `0x02000604`) and overwrites `+0xd`/`+0xe` from
  that result, then writes it back. Partition values are never read.
- **VB TEE write path (RPMB):** the device-state blob is behind Qseecom keymaster TA
  commands `0x202`/`0x203`, gated by `km_check_is_sw_fuse_blown` returning `-15`
  (software fuse not blown). No SMC write route found; SCM is read-only for our purposes.
- **AVB / EDL VIP signature binding:** AVB `flags` etc. are covered by the RSA-2048
  signature, and the EDL VIP digest tables are OPPO-signed (see below), so modified
  boot/vbmeta/ABL images cannot be flashed in locked state.
- **Official DeepTest / third-party unlock tools / "9008 second" unlocks:** none support
  SM6125 — ruled out.

## EDL / VIP — what is known

- `adb reboot edl` (root) enters 9008 (`05c6:9008`); the hardware key combo also works.
- A10 loader (`prog_firehose_ddr.elf` from the A10 OFP) + signed table of 54 slots
  (53 command/data slots + chained-block-0 hash) + chained table of 13,522 slots
  (53 blocks x 256; each block's last slot hashes the next block).
- Device walk ACKed slots [0]-[5]; the pointer then sits at [6] (erase LUN0), where the
  walk intentionally stops.
- A full flash is 13,576 slots / ~12.85 GiB. Only the 107 OPPO-signed A10 OFP files can
  be written through the VIP gate; anything else is rejected before flashing.
- Through stock EDL VIP, therefore, neither a modified ABL nor a modified vbmeta/boot
  can be flashed. This is why the route below bypasses the signed loader entirely.

## Current main route: SM6125 PBL exploit + engineering ABL

- **PBL exploit (Baiye Pan / public kit, success conditions confirmed for SM6125):**
  over Sahara, send `13 9A 9A 9A` 95 times, then load a no-auth loader
  (`umi_elf_1.elf`, i.e. `ginkgo_willow_noauth_ddr.elf`) and use Firehose.
  Local implementation: `~/a5/notes/edl-automation/pbl_exploit_665.py`
  (outside this repo).
- **Engineering ABL:** `abl_engineering_A5A9.img` carries a genuine OPPO signature, so
  XBL verification passes, but the token gate is removed. ABL `IsAllowUnlock` reads the
  `frp` tail bit: `frp[0x7FFFF]` bit0 = 1 means unlock allowed.
- **Unlock prep procedure** (backups + single-byte `frp` edit) is documented in
  `~/a5/notes/edl-automation/UNLOCK_PREP.md` (outside this repo): back up `frp` (full
  524288 B, with sha256) and `abl` (full, with sha256) first; write the engineering ABL;
  set `frp[0x7FFFF] = 0x01` with a targeted 1-byte write (`bs=1 seek=524287 count=1`),
  verify only that byte changed vs the backup, and never touch the first 4 KiB of `frp`;
  after reboot confirm `IsAllowUnlock is 1` in the ABL log; only then run
  `fastboot flashing unlock`.

## Blockers (as of 2026-12-30 20:16 JST)

1. **PBL exploit code — fixed and re-verified (host-side).** The first version
   (`pbl_exploit_665.py`) got a NO-GO from the verifier over READ64 lengths, the
   Firehose probe/ping/configure order and ACK handling, drain/buffer handling, and the
   venv-python assumption. Those fixes are now complete and re-verified OK; the old
   watcher has been stopped and the new watcher is guarded to run only the fixed version.
   Do not resurrect or auto-run the old code. It is still **unverified on a real device**
   because of blocker 2.
2. **Device not present on USB/adb** (as of 2026-12-30 20:16 JST). Physical recovery
   needed: connect USB, hold the power button 10-15 s, let Android boot, then
   `adb reboot edl`.

## Next steps (in order)

1. Re-verify the fixed PBL exploit host-side (synthetic packets / log cross-check) if
   any change is made after this handoff — it was OK as of 2026-12-30 (#542).
2. On a **fresh** 9008 entry, run the PBL exploit exactly once; confirm
   `END_TRANSFER status=0`.
3. Enter Firehose with the no-auth loader (`umi_elf_1.elf`).
4. Back up `abl` and `frp` first (full partitions + sha256) — see `UNLOCK_PREP.md` above.
5. Write `abl_engineering_A5A9.img` to `abl`.
6. Set `frp[0x7FFFF] = 0x01` (1-byte targeted write); never touch the first 4 KiB of `frp`.
7. Reboot and run `fastboot flashing unlock`.
8. Confirm `ro.boot.flash.locked=0` and `ro.boot.verifiedbootstate=orange`.
9. Make root permanent: flash a Magisk-patched boot image.
10. On any problem, restore the backed-up `abl`/`frp`; if needed, recover with a full
    EDL VIP flash of the A10 OFP.

## Safety notes

- Run the PBL exploit only on a fresh 9008 entry, and only once per entry.
- Do not pre-read 8 bytes of `HELLO_REQ`: receive 4096 B, keep the first 48 B.
- Always back up `abl` and `frp` before writing the engineering ABL or editing `frp`.
- Data wipe is user-approved, but that does not remove the backup requirement above.
- Execution still needs coordinator GO plus verified backups; no device writes are
  authorized by this document itself.

## Key files

In this repo:

- `README.md` — root status and build/run instructions (GhostLock + Magisk 31.1).
- `docs/unlock-status.md` — full unlock investigation: ABL gate, XBL verify, devinfo,
  TEE, AVB, EDL/VIP pipeline and ruled-out routes.
- `docs/persistence.md` — device-side boot app that re-roots after every boot.
- `docs/root-guide.md`, `docs/device.md`, `docs/device-persistence-plan.md`,
  `docs/technical-notes.md` — root guide and device notes.
- `exploit/` — GhostLock exploit + Magisk su daemon; `bootapp/` — on-device re-root app;
  `scripts/` — host-side root fallbacks.

Local workspace (not in this repo), under `~/a5/notes/`:

- `COMPLETE_ROOT_PLAN.md` — overall complete-root plan.
- `edl-automation/VIP_MASTER_PLAN.md` — EDL/VIP digest-table analysis and full-flash plan.
- `edl-automation/pbl_exploit_665.py` — SM6125 PBL exploit (fixed version, see Blockers).
- `edl-automation/UNLOCK_PREP.md` — `abl`/`frp` backup and `frp[0x7FFFF]=0x01` procedure.
