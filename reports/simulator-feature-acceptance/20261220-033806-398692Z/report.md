# 模拟器功能验收报告

- 生成时间：2026-12-20T03:38:18.742608+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-pdf-import-reader | android | PDF 副本校验 / 翻页 / 批注 / 范围导出 | ✅ | 3.368s |

## 命令与日志

- `android-pdf-import-reader`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case pdf_import_reader dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261220-033806-398692Z/android-pdf-import-reader.log`
