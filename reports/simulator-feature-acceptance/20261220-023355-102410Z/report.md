# 模拟器功能验收报告

- 生成时间：2026-12-20T02:39:32.176029+00:00
- 状态：passed
- 总功能点：15
- 已完成：15
- 通过：15
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| ios-pen-slot-attributes | ios | 笔槽属性持久化 | ✅ | 65.76s |
| ios-two-page-ink-history | ios | 双页书写 / 撤销重做 / 后台保存 / 进程重开 | ✅ | 93.933s |
| ios-highlighter-reopen | ios | 荧光笔保存重开 | ✅ | 2.724s |
| ios-eraser-batch | ios | 橡皮超限批次 | ✅ | 2.441s |
| ios-lasso-move | ios | 套索移动 / 撤销重做 / 重开 | ✅ | 2.606s |
| ios-tool-gestures-up | ios | 工具抬手合并触点 | ✅ | 2.579s |
| ios-coalesced-input | ios | 合并输入采样 | ✅ | 2.694s |
| ios-producer-batch | ios | 最大 producer 批次 | ✅ | 2.667s |
| ios-paged-save-close | ios | 分页保存与新 owner 读取 | ✅ | 2.437s |
| ios-pdf-import-reader | ios | PDF 副本校验 / 翻页 / 批注 / 范围导出 | ✅ | 2.874s |
| ios-pdf-system-picker | ios | iOS 系统文件选择器 / 批注 / 范围导出 / 进程重开 | ✅ | 145.66s |
| ios-android-file-import-export | ios | Android 文件导入 / 导出 | ✅ | 2.82s |
| ios-import-departed-window | ios | 离开窗口后的导入 | ✅ | 2.63s |
| ios-late-import-open | ios | 迟到导入不能替换活动 owner | ✅ | 2.565s |
| ios-late-open | ios | 迟到打开不能替换活动 owner | ✅ | 2.394s |

## 命令与日志

- `ios-pen-slot-attributes`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testPenSlotAttributesPersistAcrossProcessRestart`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-pen-slot-attributes.log`
- `ios-two-page-ink-history`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testTwoPageInkHistoryBackgroundSaveAndProcessReopen`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-two-page-ink-history.log`
- `ios-highlighter-reopen`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testHighlighterOriginalModelSavesAndFreshModelReopensCanonicalInk`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-highlighter-reopen.log`
- `ios-eraser-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testEraserRejectsOversizedTouchBatchesAndRetriesAtExactLimit`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-eraser-batch.log`
- `ios-lasso-move`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLassoMoveCanUndoRedoAndSurvivesModelReopen`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-lasso-move.log`
- `ios-tool-gestures-up`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testToolGesturesConsumeUpWithoutMove`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-tool-gestures-up.log`
- `ios-coalesced-input`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testCoalescedDownMoveUpRetainsEveryRealSampleAndNoPredictions`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-coalesced-input.log`
- `ios-producer-batch`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testMaximumProducerBatchPreservesAllScalarsAndRejectsOversizeBeforeRecovery`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-producer-batch.log`
- `ios-paged-save-close`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testPagedSaveCloseAndNewOwnerReadAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-paged-save-close.log`
- `ios-pdf-import-reader`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testPDFPreviewImportValidationAndReaderPaging`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-pdf-import-reader.log`
- `ios-pdf-system-picker`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testPDFSystemPickerImportAndReopen`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-pdf-system-picker.log`
- `ios-android-file-import-export`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testActualAndroidFileImportsFreshIdsAndExportsAllPages`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-android-file-import-export.log`
- `ios-import-departed-window`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testImportFromDepartedWindowSavesCopyForLibraryReopen`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-import-departed-window.log`
- `ios-late-import-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateImportCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-late-import-open.log`
- `ios-late-open`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testLateOpenCannotReplaceNewActiveOwner`
  - 日志：`reports/simulator-feature-acceptance/20261220-023355-102410Z/ios-late-open.log`
