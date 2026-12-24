# Save, Reopen, and Backup

## Sub-features

- Android internal SQLite library (`files/preview-notes/notecore.sqlite`, plus `-wal`/`-journal`): segmented checkpoints and backups, corrupt-DB refusal (never auto-rebuilds), and previous-version recovery (`恢复上一保存版本`).
- Library search (`搜索` / `清除搜索`), trash (`移到回收站`), and internal PDF library (`PDF 笔记（internal）`, including `ACTION_SEND/application/pdf` share import, `LIB-10`).
- Background save via `PreviewSaveLedger` + platform IO (`已保存到本机 · N 笔` / `正在保存… · N 笔`).
- Manual save trigger (`保存`, retries retained writes) and safe exit to library (`返回`).
- Rename note (`未命名笔记` -> dialog `笔记名称` / `完成`).
- Process `am force-stop` and reopen exact document from library.
- System backup export (`导出`) and copy import (`导入备份` -> `已导入为新笔记 · N 笔`).
- Read-only `v1` legacy `.ncp` migration without mutating original format rules.

## How to get to it (user POV)

1. Create a note, draw on multiple pages, and wait for `已保存到本机 · N 笔`.
2. Tap the title (`未命名笔记`), enter a unique synthetic name prefixed with `NoteCoreVerify_` or `NoteCorePaged_`, and tap `完成`.
3. Force-stop and relaunch the app; locate the note by its exact title prefix in the library list and open it.
4. Compare page and stroke counts after reopening. Compare the persisted checkpoint bytes before and after reopening in the unified database.
5. Tap `导出` to save via the system file picker, return to library (`返回`), then tap `导入备份` and pick the exported file. Verify `已导入为新笔记 · N 笔` appears and the original note is unchanged.

## Driving it with control_notecore.py

```bash
# Multi-page save, force-stop reopen, export, and import smoke (checks pre-existing .ncp hashes)
python .agents/skills/verify-notecore/control_notecore.py drive --flow paged-smoke --serial emulator-5580 --clean-after

# Storage failure/retry, AtomicFile rename, and bounded header host tests
python .agents/skills/verify-notecore/control_notecore.py drive --flow viewport-smoke --serial emulator-5580

# Safe cleanup of leftover synthetic notes (dry-run first)
python .agents/skills/verify-notecore/control_notecore.py clean --serial emulator-5580
python .agents/skills/verify-notecore/control_notecore.py clean --serial emulator-5580 --apply
```

## Gotchas

- **`MEMORY_ONLY` vs durable completion**: Canonical authority receipts in `canvas-core` / `shared-core` are `MEMORY_ONLY`. UI must display `已保存到本机` only after actual platform IO completion matches `note.changeVersion` and `!note.hasPendingStroke`.
- **Illegal UTF-16 title rejection (`DEV-040E`)**: `MemoryDocumentAuthority` rejects invalid UTF-16 surrogates with `INVALID_TITLE` without changing root, journal, undo, or redo; the same `opId` can be retried with a legal title.
- **Save backpressure and oversized tasks (`DEV-040L`)**: A single oversized document returning `WORK_CAPACITY` must not starve other documents, and temporary `BACKPRESSURE` must preserve order without prematurely notifying already in-flight documents as failed (`保存任务超出后台容量，更改仍保留，请保留当前笔记`).
- **Import must allocate fresh IDs**: Imported backups must have disjoint `G` page/layer IDs and `S` stroke IDs from the source document while keeping original file bytes untouched.
- **D03 migration retries** — A failed alpha read must keep subsequent reads, legacy NCP imports and saves blocked on the same instance. Run `UnifiedNoteStoreWireTest.failedAlphaMigrationBlocksRetriesUntilSourceIsReady` to verify both generations after recovery. Only the test may remove its synthetic journal. Never remove user sidecars.
- **D03 evidence** — Run `python3 tools/android_paged_smoke.py --serial emulator-5554 --reopen-only` on the dedicated emulator. Check both generation hashes and the post-restore swap across restart. The observer inventories the current and legacy databases. Only an empty regular rollback journal left by TRUNCATE is allowed during migration. Nonempty journals, WAL and SHM must block migration.
- **Internal alpha exception ≠ production C1 approval**: SQLite dual-generation reopen and `am force-stop` reopen validate Android internal alpha persistence only—they do **not** prove power-loss durability, physical disk-full behavior, or production C1 closure.
- **Never clear app data**: Do not use `pm clear`, `adb uninstall`, or wipe AVD state to isolate tests. Always snapshot existing SQLite/`.ncp` hashes and clean only matching synthetic `.ncp` prefixes.
