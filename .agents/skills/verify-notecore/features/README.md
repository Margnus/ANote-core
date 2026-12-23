# Feature Map Index

Read this index before driving any NoteCore flow with `control_notecore.py`.

| Feature | Map | Primary Code Ownership | CLI Entry |
|---|---|---|---|
| Handwriting & Undo/Redo | [handwriting-and-undo.md](handwriting-and-undo.md) | `MainActivity.kt`, `InkCanvasView.kt`, `shared-core` (`PagedPreviewNotebook`, `InputReplaySession`), `canvas-core` | `drive --flow paged-smoke` / `verify --suite jvm` |
| Multi-page Management | [multi-page-management.md](multi-page-management.md) | `MainActivity.kt`, `shared-core` (`PagedPreviewNotebook`, `MemoryDocumentAuthority`), `ios-app/NoteCorePreview` | `drive --flow paged-smoke` |
| Save, Reopen & Backup | [save-and-reopen.md](save-and-reopen.md) | `NoteStore.kt`, `PreviewFileIO.kt`, `shared-core` (`PreviewSaveLedger`, v2 codec, `LegacyPreviewReader`) | `drive --flow paged-smoke` / `verify --suite jvm` |
| Viewport Zoom & Precision | [viewport-zoom-and-precision.md](viewport-zoom-and-precision.md) | `InkCanvasView.kt`, `MainActivity.kt`, `shared-core` (`PreviewViewport`), `ios-app/NoteCorePreview/NativeInkCanvas.swift` | `drive --flow viewport-smoke` / `drive --flow input-host` |

## Maintenance Rule

- Start with the 4 high-frequency preview flows above; do **not** try to map the entire future product upfront.
- Whenever a new P0 flow lands in the ordinary app (e.g., `DEV-041` production SQLite, `PDF-*` annotation, `OBJ-*` mixed text/image objects), add a matching `<feature>.md` here with the fixed 4 sections: `Sub-features`, `How to get to it (user POV)`, `Driving it with control_notecore.py`, and `Gotchas`.
- When an agent regression slips past existing checks, add the catching assertion or pitfall to the corresponding map's `Gotchas` section—fix the code, never relax the expected invariant.
