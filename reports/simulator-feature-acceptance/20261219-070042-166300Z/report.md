# 模拟器功能验收报告

- 生成时间：2026-12-19T07:00:45.173861+00:00
- 总功能点：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-minimum-api | android | 最低 API 兼容 | ✅ | 2.696s |

## 命令与日志

- `android-minimum-api`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5586 shell am instrument -w -r -e notecore_case minimum_api dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-070042-166300Z/android-minimum-api.log`
