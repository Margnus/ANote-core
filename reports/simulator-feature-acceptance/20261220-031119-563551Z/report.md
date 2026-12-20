# 模拟器功能验收报告

- 生成时间：2026-12-20T03:11:32.645457+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| ios-pdf-import-reader | ios | PDF 副本校验 / 翻页 / 批注 / 范围导出 | ✅ | 12.837s |

## 命令与日志

- `ios-pdf-import-reader`：`xcodebuild test -project ios-app/NoteCorePreview.xcodeproj -scheme NoteCorePreview -destination id=7F2A0226-A39E-4A86-BB26-B77DB5E3C1B0 -derivedDataPath ios-app/build -parallel-testing-enabled NO CODE_SIGNING_ALLOWED=NO -only-testing:NoteCorePreviewTests/PagedHostTests/testPDFPreviewImportValidationAndReaderPaging`
  - 日志：`reports/simulator-feature-acceptance/20261220-031119-563551Z/ios-pdf-import-reader.log`
