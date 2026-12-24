# Multi-page Management

## Sub-features

- Add page (`加页`) and keep independent per-page ink.
- Navigate pages (`上一页`, `下一页`), inspect/tap page indicator (`content-desc="当前页码，点击输入跳转"` → `跳转到页码`, `PAGE-04`).
- Toggle collapsible thumbnail strip (`缩略图`, `PAGE-03`) and long-press drag to reorder via `beforePageId`.
- Copy page (`复制页`) with fresh page, layer, and stroke identities.
- Delete page (`删页` -> confirm dialog `删除`) with undo recovery (`撤销`).
- Reorder pages (`前移`, `后移`) while preserving stable page IDs.
- Change page size (`尺寸` -> `A4 纵向`, `A4 横向`, `当前屏幕比例`, `PAGE-01`) and paper background (`纸张` -> `空白`, `横线`, `方格`, `点阵`).

## How to get to it (user POV)

1. Open or create a note in the editor.
2. Tap `加页`; verify page label moves to `2/2` and canvas shows `手写画布，0笔`.
3. Draw on page 2, then tap `上一页` -> `1/2` (page 1 ink intact) and `下一页` -> `2/2`.
4. Tap `复制页` -> `3/3`; tap `撤销` -> `2/2`; tap `重做` -> `2/3`.
5. Tap `删页` -> `删除` -> `2/2`; tap `撤销` -> `2/3`.
6. Tap `当前页码，点击输入跳转` to open `跳转到页码` and jump directly to `1..pageCount`; toggle `缩略图` to inspect/long-press reorder pages.
7. Scroll the page toolbar row horizontally to expose `前移`, `后移`, `尺寸`, and `纸张`. Test reorder, size presets, and paper selection.

## Driving it with control_notecore.py

```bash
# End-to-end Android multi-page UI smoke (add, draw, nav, copy, delete, undo/redo, move, reopen, export/import)
python .agents/skills/verify-notecore/control_notecore.py drive --flow paged-smoke --serial emulator-5580 --clean-after

# Inspect current page label / UI tree on emulator without mutating state
python .agents/skills/verify-notecore/control_notecore.py observe --serial emulator-5580
```

## Gotchas

- On the dedicated API 26 phone profile (1080 × 1920, 420 dpi), run `python3 -B ci/android_editor_review.py --serial emulator-5554`. Drag page 2 before the active page 1. The original page must remain active as 2/2, with both original IDs in reversed order. Only the page toolbar and tool row should scroll horizontally. The reading mode button is at the end of the tool row.

- **Horizontal scrolling page toolbar**: In `MainActivity.kt`, the page controls sit inside a `HorizontalScrollView`. On phone-width viewports, `前移`, `后移`, and `纸张` can be offscreen—scroll *only* the page toolbar row (at the Y bounds of `当前页码`), never the canvas area.
- **Navigation must NOT trigger content saves**: `上一页` / `下一页` change presentation selection only. The current unified checkpoint bytes MUST remain identical after switching pages (asserted in `tools/android_paged_smoke.py`).
- **Fresh IDs on copy**: `复制页` must allocate new page ID (`G` col 1), layer ID (`G` col 2), and stroke ID (`S` col 1) values while preserving copied stroke geometry.
- **Deleting the last page**: The confirmation dialog title switches to `清空最后一页？` when `pageCount == 1`. Undo recovers it while the editor remains open; closing the note drops undo history.
- **iOS historical regression (`UI-001`)**: On iOS, page navigation previously scrolled off-screen with the action area and had to be pinned separately. Keep checking navigation visibility on both platforms whenever changing editor layout.
