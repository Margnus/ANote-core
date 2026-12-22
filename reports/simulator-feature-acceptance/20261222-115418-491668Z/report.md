# 模拟器功能验收报告

- 生成时间：2026-12-22T11:54:41.054797+00:00
- 状态：passed
- 总功能点：1
- 已完成：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-minimum-api | android | 最低 API 兼容 | ✅ | 2.139s |

## 命令与日志

- `android-minimum-api`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5586 shell am instrument -w -r -e notecore_case minimum_api dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261222-115418-491668Z/android-minimum-api.log`
