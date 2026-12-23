# Viewport Zoom and Precision

## Sub-features

- Zoom buttons (`缩小`, `放大`, `适合页面`) and pinch gesture (`双指缩放`), shared zoom range **25%–400%** (`PAGE-05`).
- Read-only mode (`阅读模式`, `PAGE-06`) finger pan/navigation without committing ink.
- Finger-pan vs stylus-lock arbitration (`手指书写` toggle and multi-pointer handling).
- Double-precision inverse coordinate mapping from screen touch to canonical page space.
- View resize safety (cancel/reject late `UP` events after viewport geometry changes).

## How to get to it (user POV)

1. Open a note in the editor.
2. Tap `放大` / `缩小` / `适合页面` and verify page rendering updates without adding strokes or rewriting `.ncp` bytes.
3. Disable `手指书写` or use two fingers to pan/pinch-zoom without creating stray ink.
4. Draw after zooming at non-integer scale/offset and verify stroke placement matches the displayed ink path.

## Driving it with control_notecore.py

```bash
# Synthetic multi-pointer pinch, inverse mapping, stylus transform lock, and finger pan host tests
python .agents/skills/verify-notecore/control_notecore.py drive --flow viewport-smoke --serial emulator-5580

# Original InkCanvasView Double inverse mapping accuracy, history ordering, and resize-cancel tests
python .agents/skills/verify-notecore/control_notecore.py drive --flow input-host --serial emulator-5580
```

## Gotchas

- **Float inverse mapping loss (`DEV-040D`)**: `InkCanvasView` must capture `PreviewViewport`'s `Double` scale/offset per `onTouchEvent` and invert `DOWN`/`MOVE`/`UP` + history samples in `Double` *before* creating canonical points. Only the derived render `Path` may downcast to `Float`.
- **Resize during active stroke**: If the view resizes mid-stroke, any late `UP` must be rejected cleanly without committing a corrupted stroke.
- **History and terminal coalesced points (`DEV-040B`, `DEV-040H`)**: Both Android `MotionEvent` history and iOS UIKit `coalescedTouches` must be copied in arrival order on `DOWN`/`MOVE`/`UP`; keep distinct points sharing the same timestamp.
- **Host PID != ordinary app PID**: `viewport-smoke` and `input-host` run under instrumentation (`UiAutomation` / `am instrument`). Never cite instrumentation PID events as ordinary-app UI/rendering evidence (`DEV-040K`).
- **Physical touch/stylus gap**: Synthetic `MotionEvent` injection and emulator pinch checks do not verify real stylus latency, palm rejection, hardware refresh cadence, or rotation/multi-touch ergonomics (`M-1` / `C1-Perf`).
