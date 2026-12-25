# 任务领取看板

> 本文件由 `docs/dispatch/dispatch.py` 基于一卡一 JSON 自动生成，请勿手改。
> 领取、进展、阻塞、释放和核销以 `docs/dispatch/claims/` 为准；只有已推送到远端 main 的记录生效。
> 卡定义和验收边界仍见 `docs/上线任务板.md`。

## 可领取与进行中

| 卡号 | 状态 | 负责人 | 分支 | 更新时间 UTC | 标题 | 最近证据 |
|---|---|---|---|---|---|---|
| A06 | 阻塞 | opencode | fix/a06-xcresult-diagnostics | 2026-12-22T12:31:00Z | A06 父卡：Apple 选择器与导出旅程收口（勿重复接管） | reports/a06-apple-journey-20261222/final-main-runs.json<br>https://github.com/Margnus/ANote-core/actions/runs/51054058904<br>https://github.com/Margnus/ANote-core/actions/runs/51054058273 |
| K01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 引用审计接入候选筛选（前置 D04-REFERENCE-AUDIT、D04-STORE-STRESS、LIB-TRASH-PURGE-CORE） | — |
| K02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 隔离库回收竞态与恢复（前置 K01、N04） | — |
| K03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 回收安全评审（前置 K02、N07） | — |
| L01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 万条资料库分页契约（前置 LIB-UNIFIED-ORG-CORE） | — |
| L02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Android 分页与异步封面（前置 L01） | — |
| L03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] iOS 分页与异步封面（前置 L01） | — |
| L04 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 最近打开的持久化决策（前置 PAGE04-SCHEMA-V2） | — |
| L05 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Android 最近打开（前置 L08） | — |
| L06 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] iOS 最近打开（前置 L08） | — |
| L07 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 双端清空回收站验收（前置 LIB-IOS-TRASH-PURGE-UI、LIB-ANDROID-TRASH-PURGE-UI） | — |
| L08 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 最近打开元数据落地（前置 L04） | — |
| M1-ELISH-CRASH-AND-BASELINE | 阻塞 | opencode/ses_d6301b296ffeu7il402qU3UUwF | m1/elish-crash-baseline | 2026-12-23T08:13:33Z | 定位 Xiaomi elish S2 崩溃并采首份真机基线 | reports/m1-elish-crash-20261223/verification.json |
| N01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 冻结离线交换最小契约（前置 D04-PDF-CONTRACT、D04-REFERENCE-AUDIT） | — |
| N02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 导出一致快照（前置 N01） | — |
| N03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 导入前完整校验（前置 N01） | — |
| N04 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 原子还原和重试（前置 N02、N03） | — |
| N05 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] Android 备份与还原入口（前置 N08、T06） | — |
| N06 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] iOS 备份与还原入口（前置 N08、T07） | — |
| N07 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 双向离线交换（前置 N05、N06、T08） | — |
| N08 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 长任务中断恢复（前置 N04） | — |
| P01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] Android 大 PDF 基线（前置 D04-PDF-ANDROID） | — |
| P02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] Apple 大 PDF 基线（前置 D04-PDF-IOS） | — |
| P03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 4 GB Android 真机采集（前置 A01-FOLLOWUP-2） | — |
| P04 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] Pencil iPad 签名与采集（前置 A01-FOLLOWUP-2） | — |
| P05 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 主动笔 Android 平板采集（前置 A01-FOLLOWUP-2） | — |
| S01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 正文增量索引（前置 T08） | — |
| S02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Android 正文搜索定位（前置 S01） | — |
| S03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] iOS 正文搜索定位（前置 S01） | — |
| T06 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] Android 混排普通 App 验收（前置 F03-TEXTBOX-MVP、F03-IMAGE-ZORDER-MVP、D03-ANDROID-E2E） | — |
| T07 | 执行中 | antigravity/a6c2a4f8 | feat/t07-apple-mixed-acceptance | 2026-12-25T14:27:19Z | [高] Apple 混排普通 App 验收（前置 T03、T05、D03-IOS-STORE-WIRE） | — |
| T08 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 双端混排结果复核（前置 T06、T07） | — |
| U01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Android 深浅色与纸面（前置 T06） | — |
| U02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] iOS 深浅色与纸面（前置 T07） | — |
| U03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Android 书签导航（前置 PAGE04-ANDROID-POSITION-WIRE） | — |
| U04 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] iOS 书签导航（前置 PAGE04-IOS-POSITION-WIRE） | — |
| V01 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] 双端日用手写回归（前置 T08） | — |
| V02 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 双端资料库综合验收（前置 L02、L03、L05、L06、L07、S02、S03、U03、U04） | — |
| V03 | 可领取 | — | — | 2026-12-25T11:45:35Z | [高] C1-Perf 候选复核（前置 P01、P02、P03、P04、P05、M1-ELISH-CRASH-AND-BASELINE） | — |
| V04 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] 离线候选两周试用（前置 V01、V02、N07、N08、K03、U01、U02、P01、P02） | — |
| V05 | 可领取 | — | — | 2026-12-25T11:45:35Z | [中] Beta 与 M3 分别评审（前置 V03、V04、A06） | — |

## 已完成或释放

| 卡号 | 状态 | 负责人 | 分支 | 更新时间 UTC | 标题 | 最近证据 |
|---|---|---|---|---|---|---|
| A01-FOLLOWUP-1 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | verify/android-api32-current | 2026-12-22T12:00:20Z | 当前 alpha main 的 API32 最低版本契约复跑 | reports/simulator-feature-acceptance/20261222-115418-491668Z/report.json<br>reports/a01-api32-current-20261222/verification.json<br>reports/simulator-feature-acceptance/20261222-115418-491668Z/report.json |
| A01-FOLLOWUP-2 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | verify/android-matrix-current | 2026-12-22T12:15:36Z | 当前 alpha main 的同 APK Android 功能矩阵复跑 | reports/simulator-feature-acceptance/20261222-121034-340950Z/report.json<br>reports/android-matrix-current-20261222/verification.json<br>reports/simulator-feature-acceptance/20261222-121034-340950Z/report.json |
| A02-ELISH-PRECHECK | 已释放 | — | — | 2026-12-23T08:14:03Z | Xiaomi elish 真机 S2 与 M-1 工具预检 | — |
| A06-APPLE-SEARCH | 已释放 | — | — | 2026-12-22T14:59:31Z | Apple Recents 仅 Search 按钮的选择器入口适配 | — |
| A06-IOS17-OVERSIZE-TIMEOUT | 已核销 | opencode/ses_d7334b35dffd3A09JyWhfkv2tE | fix/a06-ios17-oversize-timeout | 2026-12-22T12:19:54Z | iOS17 storage-sdk oversize 步骤超时首因审计 | reports/a06-ios17-oversize-audit-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/50819701038/job/156838759735<br>https://github.com/Margnus/ANote-core/actions/runs/50821348117/job/156844443513 |
| A06-IOS17-SAVE | 已核销 | opencode | fix/a06-ios17-save-panel | 2026-12-22T14:59:18Z | iOS17 PDF 导出位置面板等待与识别 | https://github.com/Margnus/ANote-core/actions/runs/50819701038/job/156838760683<br>reports/a06-ios17-independent-verification-20261222/verification.json |
| A06-PICKER-NAV | 已核销 | opencode | fix/a06-picker-navigation | 2026-12-22T12:11:27Z | iOS 从本地位置选择 PDF fixture 的导航修复 | reports/a06-ios17-independent-verification-20261222/verification.json<br>reports/a06-ipad185-independent-verification-20261222/verification.json<br>reports/a06-ios17-storage-control-20261222/verification.json |
| A06-S2-TIMEOUT-DIAGNOSTICS | 已核销 | ses_d7334b35dffd3A09JyWhfkv2tE | fix/a06-s2-timeout-diagnostics | 2026-12-22T14:44:10Z | iOS S2 探针超时阶段与进程现场诊断 | reports/a06-s2-timeout-diagnostics-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/51084474337<br>https://github.com/Margnus/ANote-core/actions/runs/51084474352 |
| A08-APPLE-REOPEN | 已核销 | opencode/ses_d7334b35dffd3A09JyWhfkv2tE | docs/a08-apple-reopen-evidence | 2026-12-22T12:05:33Z | A08 Apple 普通 App 后台保存与进程重开证据核验 | reports/a08-apple-reopen-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/51044888131/job/157616737829<br>https://github.com/Margnus/ANote-core/actions/runs/51044893955 |
| A08-CHECKPOINT-ANDROID | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/a08-generations | 2026-12-22T14:55:45Z | API36 进程重启前后核对 SQLite 当前及上一代 | reports/a08-android-generations-20261222/verification.json |
| A08-CHECKPOINT-APPLE | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/a08-apple-snapshot | 2026-12-22T15:09:07Z | Apple 普通 App 保存后终止前采集并逐字节核对重启后 NCP | docs/当前开发状态.md<br>ci/verify_apple_candidate.py |
| ADR-0025-APPLY | 已核销 | antigravity/38613911 | docs/adr-0025-gate-split | 2026-12-23T07:35:32Z | 落盘 ADR-0025 C1 门禁拆分与下阶段执行计划 | https://github.com/Margnus/ANote-core/commit/d77d7cd<br>https://github.com/Margnus/AI-Note/commit/9b07062 |
| ANDROID-PAGE-LIB-REVIEW | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/android-page-review | 2026-12-24T00:52:11Z | 六项 Android 页面与 PDF 分享集成复核、返工及 D03 设备证据归档 | docs/当前开发状态.md |
| B01-CORRUPT-OPEN | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/b01-corrupt-open | 2026-12-22T15:17:26Z | SQLite 损坏打开时保留原库，禁止默认处理器删除后空库成功 | reports/b01-corrupt-open-20261222/verification.json |
| B01-FOLLOWUP-2 | 已核销 | opencode | fix/paged-smoke-sqlite | 2026-12-21T14:03:45Z | 旧 paged smoke 的新建笔记存储假设 | reports/b01-paged-smoke-sqlite-20261221/verification.json |
| B01-FOLLOWUP-3 | 已核销 | opencode | fix/rename-error-classification | 2026-12-21T14:03:56Z | rename 写入前异常分类 | reports/b01-rename-error-classification-20261221/verification.json |
| B01-FOLLOWUP-4 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | fix/rename-resource-diagnostics | 2026-12-22T11:27:43Z | rename 异常路径的确定性资源收尾与隐私安全诊断 | reports/b01-rename-exception-followup-20261221/verification.json<br>reports/b01-rename-exception-followup-20261221/verification.json |
| B01-FOLLOWUP-5 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | fix/restore-previous-classification | 2026-12-21T14:21:17Z | restore-previous 交换前失败分类 | reports/b01-restore-previous-classification-20261221/verification.json |
| B01-FOLLOWUP-6 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | verify/android-storage-retention-current | 2026-12-22T12:07:50Z | 当前 alpha main 的 API36 存储保留契约复跑 | reports/simulator-feature-acceptance/20261222-120248-497851Z/report.json<br>reports/storage-retention-current-20261222/verification.json<br>reports/simulator-feature-acceptance/20261222-120248-497851Z/report.json |
| B01-LARGE-HEAP | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/b01-large-heap | 2026-12-22T15:19:10Z | API26 48 MiB 堆完整验证 17 MiB SQLite 双代 | reports/b01-large-heap-20261222/verification.json |
| B01-RESTORE-ABA | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/restore-aba | 2026-12-22T14:52:41Z | 阻止恢复再编辑后同修订号旧列表交换正文 | docs/当前开发状态.md |
| B03-CORRUPTION-CI | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/b03-storage-ci | 2026-12-23T14:31:45Z | 将损坏拒绝和 17 MiB 双代重开加入 API26 持续回归 | https://github.com/Margnus/ANote-core/actions/runs/51094150875/job/157776157123 |
| B03-FOLLOWUP-1 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | verify/android-api26-arm64-current | 2026-12-22T12:27:07Z | 当前 main 的 API26 ARM64 最低版本、存储保留与 SQLITE_FULL 复跑 | reports/b03-api26-arm64-current-20261222/verification.json<br>reports/b03-api26-arm64-current-20261222/verification.json |
| B03-FOLLOWUP-2 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | verify/b03-api26-x86-current | 2026-12-22T12:41:37Z | 当前 main 的 API26 x86_64 完整 B03 资料库旅程复跑 | https://github.com/Margnus/ANote-core/actions/runs/51057844383<br>reports/b03-api26-x86-current-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/51057844383 |
| B03-FOLLOWUP-3 | 已核销 | opencode/ses_d7334b35dffd3A09JyWhfkv2tE | verify/b03-legacy-ncp | 2026-12-22T13:22:12Z | API26 预置旧 NCP 打开与惰性迁入 Android SQLite 的实际运行时验证 | reports/b03-legacy-ncp-api26-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/51064964656 |
| C05-FOLLOWUP-1 | 已核销 | opencode/ses_d7334b35dffd3A09JyWhfkv2tE | fix/c05-alpha-v1-fixture | 2026-12-22T11:39:03Z | alpha SQLite v1 两代记录的合成迁移夹具与只读校验 | reports/c05-alpha-v1-fixture-20261221/verification.json<br>reports/c05-alpha-v1-fixture-20261221/verification.json<br>reports/c05-alpha-v1-fixture-20261221/verification.json |
| C05-FOLLOWUP-2 | 已核销 | ses_d7334b35dffd3A09JyWhfkv2tE | test/c05-alpha-v1-ci | 2026-12-22T12:33:42Z | alpha-v1 固定迁移夹具接入标准 CI 测试发现 | reports/c05-alpha-v1-ci-20261222/verification.json |
| C05-FOLLOWUP-3 | 已核销 | ses_d7334b35dffd3A09JyWhfkv2tE | test/c05-alpha-v1-jvm | 2026-12-22T12:43:41Z | alpha-v1 DDL 防漂移检查接入 JVM 主验证触发面 | reports/c05-alpha-v1-jvm-20261222/verification.json |
| C05-FOLLOWUP-4 | 已核销 | opencode/ses_d7334b35dffd3A09JyWhfkv2tE | fix/c05-fixture-bytecode | 2026-12-22T14:15:35Z | 阻止 C05 固定夹具测试字节码污染 SDK 干净工作树 | reports/c05-fixture-bytecode-20261222/verification.json<br>https://github.com/Margnus/ANote-core/actions/runs/51070361155<br>https://github.com/Margnus/ANote-core/actions/runs/51070360864 |
| C1-3-DECISION-1 | 已核销 | opencode/ses_d6dacae33ffe2SdzQlykISXLqv | docs/c1-3-candidate-only-decision | 2026-12-22T14:41:59Z | 记录 C1-3 仅当前候选可复现的 owner 决定 | docs/C1未决事项.md<br>docs/SDK公开面与兼容边界.md<br>docs/C1未决事项.md |
| D01-SCHEMA-FREEZE | 已核销 | antigravity/38613911 | feat/d01-unified-schema | 2026-12-23T07:53:59Z | 冻结统一生产 SQLite schema v1 与迁移映射 | https://github.com/Margnus/ANote-core/commit/e582ccd<br>https://github.com/Margnus/ANote-core/commit/e4262e1 |
| D02-UNIFIED-STORE-CORE | 已核销 | antigravity/5616d7e1 | feat/d02-unified-store-core | 2026-12-23T08:25:54Z | 实现统一 SQLite 协调器与只读迁入核心 | https://github.com/Margnus/ANote-core/commit/4331707<br>https://github.com/Margnus/ANote-core/commit/389aa5f |
| D03-ANDROID-E2E | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/d03-e2e | 2026-12-24T00:45:34Z | 统一库分段正文和双代 API26 重开验收 | docs/当前开发状态.md |
| D03-ANDROID-MIGRATION-RETRY | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/d03-migration-retry | 2026-12-23T14:37:45Z | Android 迁移失败重试保护及统一库 JVM 验证兼容 | android-app/src/test/java/dev/notecore/app/storage/UnifiedNoteStoreWireTest.kt<br>docs/当前开发状态.md |
| D03-ANDROID-STORE-WIRE | 已核销 | antigravity/5616d7e1 | feat/d03-android-store-wire-v2 | 2026-12-23T09:48:58Z | Android NoteStore 接入统一 SQLite | reports/d03-android-store-wire-20261223/verification.json<br>https://github.com/Margnus/ANote-core/commit/95853cd |
| D03-IOS-STORE-WIRE | 已核销 | codex/01a2a5f8-dae3-7560-89d5-b4f932c233eb | codex/d03-ios-sqlite | 2026-12-24T03:08:59Z | iOS PreviewModel 接入统一 SQLite | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-PDF-ANDROID | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-pdf-android | 2026-12-24T06:33:44Z | Android PDF 迁入与批注重开 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-PDF-CONTRACT | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-pdf-android | 2026-12-24T06:33:56Z | PDF 来源与批注原子提交契约 | docs/当前开发状态.md<br>docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-PDF-EVIDENCE | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-pdf-evidence | 2026-12-24T06:43:18Z | Apple 普通 UI 导出取证读取统一库并校验清单 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-PDF-IOS | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-pdf-ios | 2026-12-24T06:43:03Z | iOS PDF 统一事务与重开导出 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-PDF-RESOURCE-UNIFY | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-pdf-unify | 2026-12-24T06:43:30Z | PDF 资料库与批注并入统一资源事务 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-REFERENCE-AUDIT | 已核销 | codex/01a2a5f8-dae3-7560-89d5-b4f932c233eb | codex/d04-reference-audit | 2026-12-24T03:13:17Z | D04 共享层资源引用完整性只读审计 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| D04-STORE-STRESS | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/d04-store-stress | 2026-12-24T06:45:10Z | 统一库多文档共享 PDF 与历史引用压力回归 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| DISPATCH-001 | 已核销 | ses_d672c81d3ffdNLA4CW42Tsz4ef | chore/task-claims-d672 | 2026-12-21T14:13:19Z | 多会话任务领取、心跳与核销防重机制 | docs/当前开发状态.md<br>docs/dispatch/test_dispatch.py |
| F03-IMAGE-ZORDER-MVP | 已核销 | antigravity/5616d7e1 | feat/f03-image-zorder-mvp | 2026-12-23T09:39:59Z | 双端图片插入、EXIF 与对象层级首通 | https://github.com/Margnus/ANote-core/commit/4e50b73 |
| F03-TEXTBOX-MVP | 已核销 | antigravity/5616d7e1 | feat/f03-textbox-mvp | 2026-12-23T09:17:17Z | 双端基础文本框与 IME 混排首通 | https://github.com/Margnus/ANote-core/commit/766872f<br>https://github.com/Margnus/ANote-core/commit/98756dc |
| IOS-PARITY-PAGE-PDF | 已核销 | antigravity/75255c1e | feat/ios-parity-page-pdf | 2026-12-24T12:09:14Z | iOS 拉齐 Android 6 项页面与 PDF 分享导入 | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/62b02d6dcab557c011a7eb81e44fc61fd3028e80 |
| LIB-ANDROID-FOLDER-TRASH-UI | 已核销 | antigravity/34a607ac | feat/lib-android-folder-trash-ui | 2026-12-24T14:30:24Z | Android 普通应用接入非空目录整树移入回收站与整体恢复 UI | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/4f7735899ef2d1f11ca8b97a0b8e1da76cf5b6aa |
| LIB-ANDROID-ORG-UI | 已核销 | antigravity/235d06ab | main | 2026-12-24T09:35:21Z | Android 普通应用资料库组织 UI 与串行存储接线（文件夹/移动/收藏/排序） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/d7fb252a3d2bcac27319ba3e5f52bf2cee35fd25 |
| LIB-ANDROID-TRASH-PURGE-UI | 已核销 | antigravity/456fa0f6 | feat/lib-android-trash-purge-ui | 2026-12-25T11:31:58Z | Android 普通应用回收站接入两步范围预览与安全清空 UI（LIB-08） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/ff196aa36a55e150222521686982ab06c49703f1 |
| LIB-ANDROID-VIEW-MODE-PREF | 已核销 | antigravity/34a607ac | feat/lib-android-view-mode-pref | 2026-12-24T14:45:10Z | Android 资料库列表/网格视图切换与偏好持久化（LIB-05） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/f420e01bc4ccded536d28f70dde11cef14361629 |
| LIB-FOLDER-TRASH-CORE | 已核销 | antigravity/34a607ac | feat/lib-folder-trash-core | 2026-12-24T14:25:37Z | 统一库非空目录整树移入回收站与整体恢复（零 Schema 变更） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/1fd0d3b2790cfefe32d77ab67a7db100159922ec |
| LIB-IOS-FOLDER-TRASH-UI | 已核销 | antigravity/34a607ac | feat/lib-ios-folder-trash-ui | 2026-12-24T14:33:39Z | iOS 普通应用接入非空目录整树移入回收站与整体恢复 UI | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/dac14ce1b7fc4889f8c24a750a69ef53b247d7c9 |
| LIB-IOS-ORG-UI | 已核销 | antigravity/aa16a788 | feat/lib-ios-org-ui | 2026-12-24T14:08:53Z | iOS 普通应用资料库组织 UI 与串行存储接线（文件夹/移动/收藏/排序） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/5b4976c6c4799f90ce8663e02892127e2c4ca5c7 |
| LIB-IOS-TRASH-PURGE-UI | 已核销 | antigravity/456fa0f6 | feat/lib-ios-trash-purge-ui | 2026-12-25T11:42:32Z | iOS 普通应用回收站接入两步范围预览与安全清空 UI（LIB-08） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/a23affffdf67e4f2709c066fa5dc6ba73b8e1a2a |
| LIB-IOS-VIEW-MODE-PREF | 已核销 | antigravity/34a607ac | feat/lib-ios-view-mode-pref | 2026-12-24T14:41:51Z | iOS 资料库列表/网格视图切换与偏好持久化（LIB-05） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/872311c85f7dbbbbe97102920031cb5d0e2cc070 |
| LIB-TRASH-PURGE-CORE | 已核销 | antigravity/456fa0f6 | feat/lib-trash-purge-core | 2026-12-25T11:25:30Z | 统一库手动清空回收站两步范围预览与安全清空（零 Schema 变更） | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/1337340d093691f964d14407fb73b6133a27a8cf |
| LIB-UNIFIED-ORG-CORE | 已核销 | antigravity/bd1aa8e0 | main | 2026-12-24T08:56:28Z | 统一库资料库组织契约与协调器（文件夹/移动/收藏/排序） | docs/当前开发状态.md |
| LIB10-ANDROID-PDF-SHARE | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/lib10-android-pdf-share | 2026-12-24T00:53:02Z | Android PDF 系统分享导入闭环 | https://github.com/Margnus/AI-Note/commit/657d158ba33e35edf8b0fc07a5099525e3e9e4f9<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PAGE01-ANDROID-SCREEN-RATIO | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/page01-screen-ratio | 2026-12-24T00:52:37Z | Android A4 方向与屏幕比例纸张尺寸 | https://github.com/Margnus/AI-Note/commit/052c57d0ca65a144132afeff17ee3f94dd345d94<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PAGE03-ANDROID-THUMBNAILS | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/page03-android-thumbnails | 2026-12-24T00:52:42Z | Android 页面缩略图与拖动排序 | https://github.com/Margnus/AI-Note/commit/debab68a219c9fd7aa9f0559d48f04c833d78e89<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PAGE04-ANDROID-PAGE-JUMP | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/page04-page-jump | 2026-12-24T00:52:47Z | Android 页码输入直接跳页 | https://github.com/Margnus/AI-Note/commit/c2eef12a219c9fd7aa9f0559d48f04c833d78e89<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PAGE04-ANDROID-POSITION-WIRE | 已核销 | antigravity/7767bbea | main | 2026-12-24T07:50:22Z | Android 普通应用阅读位置接线与生命周期回归 | docs/当前开发状态.md |
| PAGE04-IOS-POSITION-WIRE | 已核销 | antigravity/75255c1e | feat/page04-ios-position-wire | 2026-12-24T13:17:06Z | iOS 普通应用阅读位置接线与 Swift Schema v2 宿主复验 | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/5c06c5ab3ef36dfa24a1e32ba7eaba984067d32e |
| PAGE04-POSITION-CONTRACT | 已核销 | codex/01a2a623-0949-7c32-ac16-6a39eead7569 | codex/page04-position-contract | 2026-12-24T06:48:41Z | 跨端阅读位置序列化、单调写回与恢复契约 | docs/当前开发状态.md<br>docs/当前开发状态.md |
| PAGE04-SCHEMA-V2 | 已核销 | antigravity/7c1e6b83 | main | 2026-12-24T07:18:08Z | ADR-0026 Schema v2 本机阅读位置元数据表、原子升级与事务持久化 | docs/当前开发状态.md |
| PAGE05-ZOOM-RANGE | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/page05-zoom-range | 2026-12-24T00:52:52Z | 视口 25%–400% 缩放边界 | https://github.com/Margnus/AI-Note/commit/03d043c958e4b52ce4cacee1745944b3eaaf7ed4<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PAGE06-ANDROID-READING-MODE | 已核销 | opencode/ses_d6301b296ffeu7il402qU3UUwF | feat/page06-reading-mode | 2026-12-24T00:52:57Z | Android 只读阅读模式与手指导航 | https://github.com/Margnus/AI-Note/commit/a22c89eb7b0a9a7a8136a1302029e7d6a162ea64<br>docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/acc00aa3b8ac7de9354505b60918050f3a61f883 |
| PHASE1-PLAN | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/phase1-reliability | 2026-12-22T14:48:37Z | 首阶段收敛计划和派工规则，核对 A06–A08 | docs/开发执行计划.md |
| PLAN-LEDGER | 已核销 | codex/01a29e31-0846-78e2-9cb3-778977a5b4ba | codex/plan-ledger | 2026-12-22T14:58:04Z | 同步蓝图与 Core 入口及项目负责人交接 | https://github.com/Margnus/AI-Note/commit/9a5afe1bef0b441aeac7d0f4c780090d1112db02 |
| SEARCH-01-ANDROID-FOLDER-SEARCH | 已核销 | antigravity/34a607ac | feat/search01-android-folder-search | 2026-12-24T14:39:02Z | Android 资料库搜索支持文件夹名称命中与点击打开目录导航 | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/e85aead27dd17b72dc2d8b2c5ce464df638fae7c |
| SEARCH-01-IOS-FOLDER-SEARCH | 已核销 | antigravity/34a607ac | feat/search01-ios-folder-search | 2026-12-24T14:36:12Z | iOS 资料库搜索支持文件夹名称命中与点击打开目录导航 | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/10bb3079f40c1a53165bb9d0f218c43cc861ea67 |
| SEARCH-01-IOS-TITLE-SEARCH | 已核销 | antigravity/34a607ac | feat/search01-ios-title-search | 2026-12-24T14:18:01Z | iOS 普通应用资料库标题搜索与目录/收藏/排序筛选联动 | docs/当前开发状态.md<br>https://github.com/Margnus/ANote-core/commit/8d880a69bacf6454dd548fe7bc2752de642229d8 |
| T01 | 已核销 | antigravity/0d0a1ead | feat/t01-ios-mixed-compile | 2026-12-25T12:01:18Z | [高] iOS 混排编译接线（前置 F03-TEXTBOX-MVP、F03-IMAGE-ZORDER-MVP） | reports/beta-t01/verification.json<br>reports/beta-t01/verification.json<br>https://github.com/Margnus/ANote-core/commit/a9202f4c9b3de83596c85999073df7e6328adab2 |
| T02 | 已核销 | antigravity/0d0a1ead | feat/t02-ios-chinese-textbox | 2026-12-25T12:10:45Z | [高] iOS 中文输入与编辑（前置 T01） | reports/beta-t02/verification.json<br>reports/beta-t02/verification.json<br>https://github.com/Margnus/ANote-core/commit/e12081b8a060276385eeae3c4ce8caa2823a7009 |
| T03 | 已核销 | antigravity/0d0a1ead | feat/t03-ios-font-fallback-overflow | 2026-12-25T14:05:09Z | [高] iOS 字体替代与溢出（前置 T02） | reports/beta-t03/verification.json<br>reports/beta-t03/verification.json<br>https://github.com/Margnus/ANote-core/commit/4ac79decf427fd515791e622d63a393cfb953498 |
| T04 | 已核销 | antigravity/a6c2a4f8 | feat/t04-ios-image-import | 2026-12-25T14:21:20Z | [高] iOS 原图导入与重开（前置 T01） | reports/beta-t04/verification.json<br>reports/beta-t04/verification.json<br>https://github.com/Margnus/ANote-core/commit/c34047a0c96f2c39719d9b71ab0ce5f19f828b2d |
| T05 | 已核销 | antigravity/a6c2a4f8 | feat/t05-ios-image-transform-zorder | 2026-12-25T14:26:47Z | [高] iOS 图片变换与层级（前置 T04、T02） | reports/beta-t05/verification.json<br>reports/beta-t05/verification.json<br>https://github.com/Margnus/ANote-core/commit/5a704525d85df19b99fbfd9871abd4387acc96c0 |

常用命令（在任意 NoteCore worktree 中执行）：

```bash
python3 docs/dispatch/dispatch.py list
python3 docs/dispatch/dispatch.py claim <卡号> --title <标题> --scope '<写入路径>'
python3 docs/dispatch/dispatch.py update <卡号> --status done --evidence '<报告或运行链接>'
```
