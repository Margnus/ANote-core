# 模拟器功能验收报告

- 生成时间：2026-12-19T05:43:37.202649+00:00
- 总功能点：13
- 通过：13
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| ios-pen-slot-attributes | ios | 笔槽属性持久化 | ✅ | 135.798s |
| ios-two-page-ink-history | ios | 双页书写 / 撤销重做 / 后台保存 / 进程重开 | ✅ | 150.608s |
| ios-highlighter-reopen | ios | 荧光笔保存重开 | ✅ | 5.877s |
| ios-eraser-batch | ios | 橡皮超限批次 | ✅ | 3.288s |
| ios-lasso-move | ios | 套索移动 / 撤销重做 / 重开 | ✅ | 3.038s |
| ios-tool-gestures-up | ios | 工具抬手合并触点 | ✅ | 3.047s |
| ios-coalesced-input | ios | 合并输入采样 | ✅ | 3.098s |
| ios-producer-batch | ios | 最大 producer 批次 | ✅ | 2.845s |
| ios-paged-save-close | ios | 分页保存与新 owner 读取 | ✅ | 2.958s |
| ios-android-file-import-export | ios | Android 文件导入 / 导出 | ✅ | 2.887s |
| ios-import-departed-window | ios | 离开窗口后的导入 | ✅ | 3.01s |
| ios-late-import-open | ios | 迟到导入不能替换活动 owner | ✅ | 2.943s |
| ios-late-open | ios | 迟到打开不能替换活动 owner | ✅ | 2.961s |

## 命令与日志

- `ios-pen-slot-attributes`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testPenSlotAttributesPersistAcrossProcessRestart`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-pen-slot-attributes.log`
- `ios-two-page-ink-history`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testTwoPageInkHistoryBackgroundSaveAndProcessReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-two-page-ink-history.log`
- `ios-highlighter-reopen`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-highlighter-reopen.log`
- `ios-eraser-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-eraser-batch.log`
- `ios-lasso-move`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLassoMoveCanUndoRedoAndSurvivesModelReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-lasso-move.log`
- `ios-tool-gestures-up`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testToolGesturesConsumeUpWithoutMove`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-tool-gestures-up.log`
- `ios-coalesced-input`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-coalesced-input.log`
- `ios-producer-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-producer-batch.log`
- `ios-paged-save-close`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testPagedSaveCloseAndNewOwnerReadAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-paged-save-close.log`
- `ios-android-file-import-export`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testActualAndroidFileImportsFreshIdsAndExportsAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-android-file-import-export.log`
- `ios-import-departed-window`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testImportFromDepartedWindowSavesCopyForLibraryReopen`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-import-departed-window.log`
- `ios-late-import-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateImportCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-late-import-open.log`
- `ios-late-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateOpenCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261219-053814-676329Z/ios-late-open.log`
