# 模拟器功能验收报告

- 生成时间：2026-12-19T06:09:12.440755+00:00
- 总功能点：26
- 通过：13
- 失败：13

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-title-contract | android | 笔记标题契约 | ❌ | 0.0s |
| android-preview-edit | android | 预览编辑 | ❌ | 0.0s |
| android-input-batches | android | 输入批次 | ❌ | 0.0s |
| android-tool-terminal | android | 工具抬手终点 | ❌ | 0.0s |
| android-recovery-open-budget | android | 恢复打开预算 | ❌ | 0.0s |
| android-catalog-retry | android | 资料库重试 | ❌ | 0.0s |
| android-storage-retention | android | 存储保留 | ❌ | 0.0s |
| android-owner-retirement | android | Owner 退休 | ❌ | 0.0s |
| android-mixed-tile-dependencies | android | 混排瓦片依赖 | ❌ | 0.0s |
| android-image-ownership | android | 图片所有权 | ❌ | 0.0s |
| android-font-fallback | android | 字体回退 | ❌ | 0.0s |
| android-pdf-geometry | android | PDF 几何 | ❌ | 0.0s |
| android-mixed-s2-surface | android | 混排 S2 表面 | ❌ | 0.0s |
| ios-pen-slot-attributes | ios | 笔槽属性持久化 | ✅ | 153.222s |
| ios-two-page-ink-history | ios | 双页书写 / 撤销重做 / 后台保存 / 进程重开 | ✅ | 146.402s |
| ios-highlighter-reopen | ios | 荧光笔保存重开 | ✅ | 42.304s |
| ios-eraser-batch | ios | 橡皮超限批次 | ✅ | 37.906s |
| ios-lasso-move | ios | 套索移动 / 撤销重做 / 重开 | ✅ | 34.859s |
| ios-tool-gestures-up | ios | 工具抬手合并触点 | ✅ | 43.44s |
| ios-coalesced-input | ios | 合并输入采样 | ✅ | 46.456s |
| ios-producer-batch | ios | 最大 producer 批次 | ✅ | 48.953s |
| ios-paged-save-close | ios | 分页保存与新 owner 读取 | ✅ | 48.223s |
| ios-android-file-import-export | ios | Android 文件导入 / 导出 | ✅ | 38.751s |
| ios-import-departed-window | ios | 离开窗口后的导入 | ✅ | 45.183s |
| ios-late-import-open | ios | 迟到导入不能替换活动 owner | ✅ | 41.234s |
| ios-late-open | ios | 迟到打开不能替换活动 owner | ✅ | 48.841s |

## 命令与日志

- `android-title-contract`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-title-contract.log`
- `android-preview-edit`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-preview-edit.log`
- `android-input-batches`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-input-batches.log`
- `android-tool-terminal`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-tool-terminal.log`
- `android-recovery-open-budget`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-recovery-open-budget.log`
- `android-catalog-retry`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-catalog-retry.log`
- `android-storage-retention`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-storage-retention.log`
- `android-owner-retirement`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-owner-retirement.log`
- `android-mixed-tile-dependencies`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-mixed-tile-dependencies.log`
- `android-image-ownership`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-image-ownership.log`
- `android-font-fallback`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-font-fallback.log`
- `android-pdf-geometry`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-pdf-geometry.log`
- `android-mixed-s2-surface`：``
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/android-mixed-s2-surface.log`
- `ios-pen-slot-attributes`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testPenSlotAttributesPersistAcrossProcessRestart`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-pen-slot-attributes.log`
- `ios-two-page-ink-history`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testTwoPageInkHistoryBackgroundSaveAndProcessReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-two-page-ink-history.log`
- `ios-highlighter-reopen`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-highlighter-reopen.log`
- `ios-eraser-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-eraser-batch.log`
- `ios-lasso-move`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLassoMoveCanUndoRedoAndSurvivesModelReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-lasso-move.log`
- `ios-tool-gestures-up`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testToolGesturesConsumeUpWithoutMove`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-tool-gestures-up.log`
- `ios-coalesced-input`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-coalesced-input.log`
- `ios-producer-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-producer-batch.log`
- `ios-paged-save-close`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testPagedSaveCloseAndNewOwnerReadAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-paged-save-close.log`
- `ios-android-file-import-export`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testActualAndroidFileImportsFreshIdsAndExportsAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-android-file-import-export.log`
- `ios-import-departed-window`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testImportFromDepartedWindowSavesCopyForLibraryReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-import-departed-window.log`
- `ios-late-import-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateImportCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-late-import-open.log`
- `ios-late-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateOpenCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261219-055542-111939Z/ios-late-open.log`
