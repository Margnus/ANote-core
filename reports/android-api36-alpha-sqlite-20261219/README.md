# Android API 36 内部 alpha SQLite 资料库验收

日期：2026-12-19。依据 [ADR-0024](../../docs/adr/0024-android-internal-alpha-sqlite-and-library.md)。这是 Android 内部 alpha 纵切，不是公开发布或完整 DEV-041/DATA-01/DATA-04/DEV-042/C1 验收。

## 候选与验证命令

- 实现起点：`c682e952ebc76eb8733209a43f312642dfa9d52e`；提交前已 fast-forward 整合 `origin/main` 的 `005defd64c77ffbbe5a7e2065e18dedbb97d8024`，该远端增量只涉及 SDK CI、审计和文档，未改变 Android App/shared-core 产品源码。分支 `feat/internal-alpha-storage`。
- JDK 17；Gradle 参数 `-PenableAndroidTargets=true`。
- `:android-app:testDebugUnitTest`：13 个测试类、60 项，零失败/错误/跳过；新增大检查点、同 ID 碰撞、回收站失败保留、ACK/重启后 pending 恢复拒绝、陈旧未保存标记、目录总项数和超大 BLOB 预分配回归。目标交错回归在修复前实际失败于旧标记断言，修复后通过；原始失败日志与最终日志均归档。
- `:shared-core:jvmTest`：74 个测试套件、562 项，零失败/错误/跳过；本次未修改 shared-core 产品代码，最终复跑为 up-to-date。
- `:android-app:assembleDebug` 与 `:android-app:assembleDebugAndroidTest`：成功；复审后同步两处既有仪器断言并再次构建、安装测试 APK。
- `python3 tools/check_architecture.py`：整合远端后复跑通过；检查 79 个 commonMain 文件、94 个 import 及直接项目依赖方向。该检查不是传递字节码审计。
- `python3 -m unittest discover -s ci -p 'test_*.py'`：整合远端后 60 项 CI Python 测试通过；仅用于确认并发 SDK 脚本/审计改动在本工作树中可运行，不替代其云端或设备证据。
- App APK：`android-app/build/outputs/apk/debug/android-app-debug.apk`，1,712,152 字节，SHA-256 `d7f60b9d03f2ef7bc9f76a78ef3de327978628ad5091874ab775fc0890a19b75`。
- 测试 APK：`android-app/build/outputs/apk/androidTest/debug/android-app-debug-androidTest.apk`，939,635 字节，SHA-256 `17087e5ac51bc334e22c455df09ef55534cd90fefe620ae95da8b9ca38454fda`。
- 独立复审最终通过，无剩余必须修正项；容量/拒绝分支和 `OutcomeUnknown` 文案的专用异常注入测试属于非阻塞后续覆盖。

精确计数与实现文件摘要见 [verification.json](verification.json)、[junit-summary.json](junit-summary.json) 和 `junit/android-app/`。

## 设备流程

最终脚本从已启动的 API 36 模拟器完整执行并通过，未在失败后跳过 UI 步骤；最后一轮产品修复后再次干净复跑通过。设备为 `emulator-5554`、`google/sdk_gphone64_arm64/emu64a:16/BE2A.250530.026.D1/13818094:user/release-keys`、arm64-v8a；包名 `dev.notecore.preview`。安装后直接读取设备 `base.apk`，其 SHA-256 与上述本地 APK 一致。

已验证：

1. 新建笔记，标题与 0 笔保存收到 ACK；写入两笔后分别显示 1 笔、2 笔“已保存到本机”。
2. 返回列表、重新打开并核对 2 笔；确认恢复上一保存版本后重开为 1 笔。
3. 资料库内重命名后自动刷新，旧标题消失；标题筛选只返回目标笔记，清除搜索恢复列表。
4. 移到回收站并确认，活跃列表隐藏；回收站中打开并恢复，返回活跃列表可见。
5. 强制停止并新进程启动，笔记仍在；再次打开为 1 笔。最终重启后无后台队列容量错误。
6. 旧 `58911053-0056-4ead-8d38-618b8be3b88e.ncp` 可见、可打开且为 1 笔；迁移后数据库只有一个 `legacy-ncp` 行，检查点长度 414，摘要与源文件一致。
7. 旧 NCP 迁移前后 SHA-256 均为 `5c7c6cbb2a43830e7693ed948e32d8757166a03af086985a5d179ae644c04d6e`，证明原件字节未被改写。
8. 数据库位于 `files/preview-notes/alpha-library.sqlite`，`PRAGMA user_version=1`；测试笔记存在当前 `app` 行及一代 `note_backup`。
9. 过滤 logcat 未见 `FATAL EXCEPTION` 或 `SQLiteException`。
10. 数据库字节级设备检查覆盖 17,825,792 字节 BLOB 的首次保存、分段重开、第二次保存/重开、相同快照幂等重试、上一版读取及恢复。修复前同一 API 36 设备在首次重开的 `moveToFirst()` 抛出 `SQLiteBlobTooBigException`，原始输出保存在 `large-blob-baseline.txt`。最终候选通过输出保存在 `large-blob-final-no-backup.txt`，各阶段仅记录耗时，不作为性能基准。这不是 17 MiB 合法笔记的完整 UI/解码验收，也不是存储性能基准。
11. 最终测试 APK 完整运行 `storage_retention` 并返回 `storage_status=passed`；目录容量用例验证 2000 条持久行加 8 条 retained 行，保存失败用例验证原始 `title` 与 `unsavedRecovery` 分离。该入口中的目录/保存检查使用隔离文件后端，只证明共享 owner 列表与既有恢复链未回归，不另算 SQLite 专项验收。原始输出为 `storage-retention-final.txt`。

最终设备检查曾在 `restorePrevious()` 遇到 `SQLITE_READONLY_DBMOVED`。当时 `/data` 已用 95%、仅剩约 346 MiB，系统正在清理缓存并实际解除了测试数据库的打开 inode；失败原件保留为 `large-blob-cache-purge-failure.txt`。夹具随后从可清理的 `cacheDir` 移至 `noBackupFilesDir`，只重建并重装测试 APK，App APK 未改变，复跑全部通过。该失败不归因于正式 `files/preview-notes` 数据库，也不计为产品恢复失败。

原始 UI hierarchy 在 `ui/`，机器可读结果在 [flow-result.json](flow-result.json)，过滤日志在 `device-logcat-filtered.txt`。`device_flow.py` 是绑定本次既有旧 NCP fixture 的取证/冒烟脚本，不是通用设备测试框架。

脚本开发期间，首轮合成滑动未落入画布，第二轮在全部 UI 步骤通过后出现取证字段下标错误；两者均未指向产品存储失败。修正手势等待和取证后，最终完整干净复跑通过。此前原始目录归档在本机临时目录，不计入最终通过次数。

## 明确未覆盖

- 真实 4 GB Android 真机、主动笔平板、Apple Pencil iPad、iOS SQLite 对齐和签名安装。
- API 26 及其他 OEM 系统的 `CursorWindow`/SQLite 行为；本机只有 API 36 AVD。大 BLOB 读写耗时和内存峰值未形成性能或连续内存结论。
- 物理帧时间、连续内存、存储尾延迟、断电/文件系统耐久、多进程并发和数据库损坏恢复。
- 单范围超过 2000 条后的 UI 恢复出口；当前会容量拒绝并保留旧列表，尚无分页、永久清空或批量恢复。
- 完整 DEV-041 操作 manifest、资源表/资源 GC、跨端交换、数据库文件导出、加密、云同步。
- 永久清空回收站、文件夹层级、全文搜索、万条分页/封面性能。
- 图片/文本/PDF 对象、PDF 导入批注导出及公开发布。

Robolectric/JVM 通过不等于 ART 真机、Apple 或物理性能验收；本报告不改变 requirements.csv 的整项实现或验收状态。
