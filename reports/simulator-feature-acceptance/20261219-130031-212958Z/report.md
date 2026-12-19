# 模拟器功能验收报告

- 生成时间：2026-12-19T13:00:51.542425+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-pdf-import-reader | android | PDF 副本校验 / 失败映射 / 翻页 | ✅ | 2.102s |

## 命令与日志

- `android-pdf-import-reader`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case pdf_import_reader dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-130031-212958Z/android-pdf-import-reader.log`
