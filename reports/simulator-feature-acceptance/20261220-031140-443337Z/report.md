# 模拟器功能验收报告

- 生成时间：2026-12-20T03:14:09.458572+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| ios-pdf-system-picker | ios | iOS 系统文件选择器 / 批注 / 范围导出 / 进程重开 | ✅ | 148.925s |

## 命令与日志

- `ios-pdf-system-picker`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewUITests/PreviewJourneyUITests/testPDFSystemPickerImportAndReopen`
  - 日志：`reports/simulator-feature-acceptance/20261220-031140-443337Z/ios-pdf-system-picker.log`
