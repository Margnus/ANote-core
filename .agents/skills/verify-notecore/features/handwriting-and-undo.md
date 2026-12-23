# Handwriting and Undo/Redo

## Sub-features

- Create a blank note from the library and enter the editor.
- Draw strokes with selectable pen slots (`笔槽1..N`, `重置笔槽`), highlighter (`荧光笔`), and finger-drawing toggle (`手指书写` switch).
- Delete active selection (`删除选区`) and toggle read-only navigation (`阅读模式`).
- Undo (`撤销`) and redo (`重做`) committed strokes with exact identity/epoch restoration.
- Reject strokes cleanly when document capacity (`maxObjects`) is full, preserving undo/redo to free capacity and resume drawing.
- Reject invalid edit requests without canceling an active in-progress stroke.

## How to get to it (user POV)

1. Launch `dev.notecore.preview`.
2. Tap `新建笔记` to open a new document (`已保存到本机 · 0 笔`, page `1/1`).
3. Confirm the canvas node exposes `content-desc="手写画布，0笔"`.
4. Optionally switch pen slots (`笔槽1..N`), toggle `荧光笔`, `手指书写`, or `阅读模式`.
5. Drag across the canvas to commit a stroke; verify `content-desc` advances to `手写画布，1笔` and status shows `已保存到本机 · 1 笔`.
6. Tap `撤销` (stroke count decrements) and `重做` (stroke count restores). Test `删除选区` / `重置笔槽` when modifying tools or selections.

## Driving it with control_notecore.py

```bash
# Full JVM contract suite (includes InputReplaySession chunked arena, capacity & typed edit contracts)
python .agents/skills/verify-notecore/control_notecore.py verify --suite jvm

# Dedicated Android emulator UI flow (creates synthetic note, draws, undoes, redoes, cleans up)
python .agents/skills/verify-notecore/control_notecore.py drive --flow paged-smoke --serial emulator-5580 --clean-after

# Android View synthetic MotionEvent batch & capacity callbacks
python .agents/skills/verify-notecore/control_notecore.py drive --flow input-host --serial emulator-5580
```

## Gotchas

- **Document full capacity (`DEV-040J`)**: When `maxObjects` is reached, `PagedPreviewNotebook` must reject the batch *before* `DOWN` allocates identity or consumes points—leaving `active`, `pending`, `root`, and `revision` unchanged. Undoing frees capacity so subsequent drawing succeeds.
- **Invalid edits must NOT cancel active strokes (`DEV-040G`)**: Calling `edit(...)` with invalid parameters (e.g., bad title/paper/pageId) must return a typed refusal *before* canceling an in-progress stroke; only accepted edits apply the original cancel rules.
- **Predicted points stay out of canonical samples**: Only real historical + main samples enter `InputReplaySession`. Never mix prediction points into canonical `StrokeSamples`.
- **Hard batch and stroke caps (`DEV-040H`, `DEV-040M`)**: Callback batch admission caps at 1,024 real points per callback; single stroke caps at 20,000 points (document preview cap 200,000 points). Over-limit batches must be rejected atomically without truncation or partial submission.
- **Preview brush scope**: The ordinary app currently supports `MONOLINE` only; do not assume internal three-brush PoCs are enabled in ordinary UI.
- **Test-count illusion**: Passing JVM tests or `input-host` synthetic `MotionEvent` callbacks does not verify physical stylus feel or latency (`M-1` / `C1-Perf`).
