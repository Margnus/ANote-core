# 模拟器功能验收报告

- 生成时间：2026-12-19T07:33:52.408828+00:00
- 状态：passed
- 总功能点：13
- 已完成：13
- 通过：13
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-title-contract | android | 笔记标题契约 | ✅ | 9.294s |
| android-preview-edit | android | 预览编辑 | ✅ | 4.321s |
| android-input-batches | android | 输入批次 | ✅ | 7.408s |
| android-tool-terminal | android | 工具抬手终点 | ✅ | 4.444s |
| android-recovery-open-budget | android | 恢复打开预算 | ✅ | 3.774s |
| android-catalog-retry | android | 资料库重试 | ✅ | 4.685s |
| android-storage-retention | android | 存储保留 | ✅ | 7.506s |
| android-owner-retirement | android | Owner 退休 | ✅ | 7.592s |
| android-mixed-tile-dependencies | android | 混排瓦片依赖 | ✅ | 1.321s |
| android-image-ownership | android | 图片所有权 | ✅ | 0.501s |
| android-font-fallback | android | 字体回退 | ✅ | 0.548s |
| android-pdf-geometry | android | PDF 几何 | ✅ | 0.665s |
| android-mixed-s2-surface | android | 混排 S2 表面 | ✅ | 18.696s |

## 命令与日志

- `android-title-contract`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case title_contract dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-title-contract.log`
- `android-preview-edit`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case preview_edit dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-preview-edit.log`
- `android-input-batches`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case input_batches dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-input-batches.log`
- `android-tool-terminal`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case tool_terminal dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-tool-terminal.log`
- `android-recovery-open-budget`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case recovery_open_budget -e recovery_open_base64 TkNSRUNPVkVSWQkxCkQJcHJvY2Vzcy1yZWNvdmVyeQlwcm9jZXNzIGNoZWNrcG9pbnQJMQkwCTEKOTMJMjY0CTAwNzAwMDcyMDA2ZjAwNjMwMDY1MDA3MzAwNzMwMDJkMDA3MzAwNjUwMDY1MDA2NDAwMmQwMDZmMDA3MDAwMmQwMDMyCk5DUFJFVklFVwkyCkQJcHJvY2Vzcy1yZWNvdmVyeQlwcm9jZXNzIGNoZWNrcG9pbnQJMQkwCTEKRwlwYWdlCWxheWVyCTU5NS4wCTg0Mi4wCUJMQU5LCTAKRU5ECk5DUFJFVklFVwkyCkQJcHJvY2Vzcy1yZWNvdmVyeQkJMQkxCTAKRwlwYWdlCWxheWVyCTU5NS4wCTg0Mi4wCUJMQU5LCTAKUwlwcm9jZXNzLXNlZWQtaW5rLTMJbGF5ZXIJMQlNT05PTElORQkxCS0xNDMzOTUxMwkyLjUJNAkxLjAJMC4wCTAuMAkxLjAJMC4wCTAuMApQCTEwMC4wCTIwMC4wCTAuMTI1CTEwMDAwMDAKUAkxMTAuMAkyMDUuMAkwLjI1CTEwMDEwMDAKUAkxMjAuMAkyMTAuMAkwLjM3NQkxMDAyMDAwClAJMTMwLjAJMjE1LjAJMC41CTEwMDMwMDAKRU5EClJFQ09WRVJZLUVORAo= dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-recovery-open-budget.log`
- `android-catalog-retry`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case catalog_retry dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-catalog-retry.log`
- `android-storage-retention`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case storage_retention dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-storage-retention.log`
- `android-owner-retirement`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case owner_retirement dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-owner-retirement.log`
- `android-mixed-tile-dependencies`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case mixed_tile_dependencies dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-mixed-tile-dependencies.log`
- `android-image-ownership`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case image_ownership dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-image-ownership.log`
- `android-font-fallback`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case font_fallback dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-font-fallback.log`
- `android-pdf-geometry`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case pdf_geometry dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-pdf-geometry.log`
- `android-mixed-s2-surface`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case mixed_s2_surface dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-073217-305847Z/android-mixed-s2-surface.log`
