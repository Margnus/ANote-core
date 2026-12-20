# B01 隔离合并回执 · 2026-12-20

## 候选与边界

- 分支：`fix/b01-alpha-merge`
- 第一父起点：`76f4bdf0`；合入：`ceb44389`
- 代码合并提交：`4600f09a`
- 随后两次合入最新 `origin/main`，最终核对到 `5f429b8a`
- 验证时 HEAD：`de55c653d51b4c9bc62fccd6e335eabc4dba2458`
- `android-app` tree：`9c63d99ccc1e5278483b5efea1b47dbb738de116`，与独立对照合并 `bf68add1` 完全一致。

本卡只交付隔离合并差异、冲突解决和 JVM/构建验证，不直接覆盖 main。B02/B03 与内部 alpha 集成门禁保持独立；本分支不改变 C1、DEV-041 生产资源事务或 requirements.csv 状态。

## 冲突解决

`MainActivity.kt` 同时保留普通笔记资料库/编辑器、备份导入导出、笔槽与页面工具，以及 `PDF 笔记（internal）` 入口和独立 PDF 文件选择结果处理。`docs/当前开发状态.md` 保留 main 的 A08 等记录与 alpha 有限纵切说明，并明确 SQLite 目前只在隔离合并候选中，尚未进入 main。

`NoteStore`、`PreviewFileIO`、`AlphaNoteDatabase` 和仪器夹具随 alpha 分支合入；未改 `canvas-core/commonMain`、`shared-core/commonMain`、Gradle 版本或依赖版本。

## 实际验证

JDK 17，`-PenableAndroidTargets=true`，Android SDK 为本机 `~/Library/Android/sdk`。

```text
./gradlew -PenableAndroidTargets=true \
  :android-app:testDebugUnitTest \
  :android-app:compileDebugAndroidTestKotlin \
  :shared-core:jvmTest :canvas-core:jvmTest

./gradlew -PenableAndroidTargets=true \
  :android-app:assembleDebug :android-app:assembleDebugAndroidTest

python3 tools/check_architecture.py
python3 -m unittest discover -s ci -p 'test_*.py'
python3 -m compileall -q tools ci
git diff --check origin/main..HEAD
```

结果：

- Android App：14 个测试类、62 项，0 failure/error/skipped；其中 `SqliteLibraryStorageTest` 7 项、`SqliteNoteStoreTest` 5 项。
- shared-core：74 个套件、562 项，0 failure/error/skipped。
- canvas-core：43 个套件、292 项，0 failure/error/skipped。
- `compileDebugAndroidTestKotlin`、两个 APK 打包、架构检查和差异空白检查通过。
- 完整 `ci` Python 77/77、`tools` 与 `ci` 的 `compileall` 通过。
- 架构检查覆盖 79 个 commonMain 文件、94 个 import 及直接依赖方向，不是传递字节码审计。

证据：[机器回执](verification.json)、[JUnit 汇总](junit-summary.json)、[App/common 测试日志](logs/app-common-tests.log)、[APK 构建日志](logs/assemble.log)、[CI Python 日志](logs/ci-python.log)、[架构检查](architecture-check.log)。

## APK 与 B02 复用

- App APK：1,623,261 字节，SHA-256 `3a1a3927bee571ff15f3a1f8b6cb8d7b8a843085c94472b49ec4922e29908cd6`
- 测试 APK：525,100 字节，SHA-256 `dca5c2fad426631391e4e1391959020b400cabd6bedef9797aa9492b4935f5f9`

[B02 API36 回执](../b02-android-alpha-20261220/verification.json)记录的 App tree、APK SHA-256 和 `tools/android_paged_smoke.py` SHA-256 与本候选完全一致，因此其双笔记、ACK、进程重启、切换、回收站恢复、PDF 入口及旧 NCP 摘要不变结果可直接绑定到本 APK。该设备运行仍属于 B02，不是 B01 新跑的设备证据，也不覆盖 B03。

## 独立审查

`android-reviewer` 对合并差异、单 owner/ACK/ledger、旧 NCP 只读迁移、同 ID 数据库优先、PDF 入口和 `ViewportInstrumentation` 完成只读审查：**通过，无阻断项**。审查采信本回执中的测试记录，未复跑 Gradle 或设备测试。

以下三项为非阻塞后续建议，均来自 `ceb44389` 既有 alpha 列表交互，不是本次冲突解决引入，未在 B01 扩大修改：

1. 重命名、删除、恢复的部分回调及恢复成功 Toast 未统一受 `viewGeneration` 约束，旧请求可能向新页面发送提示。
2. “恢复上一版本”缺少按笔记的 in-flight/预期版本防护，ACK 前重复触发可能连续交换两代备份；建议补操作禁用或版本防护及回归测试。
3. 回收站 scope 中导入备份后仍返回回收站，新导入的活跃笔记不可见；后续应切换到活跃范围或明确提示。

## 未覆盖

API26、空间不足与重试、全新安装、额外数据库行级比较、真机/OEM、真实触笔、连续性能/内存、断电耐久、多进程与数据库损坏恢复均未由本卡验证。完整 DEV-041 manifest/资源表/GC、iOS 对齐、跨端交换和正式 API 冻结仍未完成。B03 通过前不得把本分支当作已批准的生产持久化或公开发布候选。
