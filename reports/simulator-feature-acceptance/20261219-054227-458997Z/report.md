# 模拟器功能验收报告

- 生成时间：2026-12-19T05:42:55.798404+00:00
- 总功能点：1
- 通过：1
- 失败：0

| 编号 | 平台 | 功能点 | 结果 | 耗时 |
|---|---|---|---|---|
| android-mixed-s2-surface | android | 混排 S2 表面 | ✅ | 26.821s |

## 命令与日志

- `android-mixed-s2-surface`：`/Users/lixiaofan/Library/Android/sdk/platform-tools/adb -s emulator-5554 shell am instrument -w -r -e notecore_case mixed_s2_surface dev.notecore.preview.test/dev.notecore.app.ViewportInstrumentation`
  - 日志：`reports/simulator-feature-acceptance/20261219-054227-458997Z/android-mixed-s2-surface.log`
