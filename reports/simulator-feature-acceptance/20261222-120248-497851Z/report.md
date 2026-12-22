# 模拟器功能验收报告

- 生成时间：2026-12-22T12:03:19.029726+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-storage-retention | android | 存储保留 | ✅ | 10.46s |

## 命令与日志

- `android-storage-retention`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case storage_retention dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261222-120248-497851Z/android-storage-retention.log`
