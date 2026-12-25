# NoteCore Agent 工作入口

适用于所有在本仓库工作的 Agent。代码仓库为 `Margnus/ANote-core`，集成分支为 `main`，需求账本在 `Margnus/AI-Note`。遵循用户本次指令和适用的上级工作区规则。

**收到“自动领取并推进”时，一次会话负责一张独立卡，从选卡持续做到验收、提交、推送及核销。** 普通实现细节自行决定。用户只要求分析、规划或文档时，只做指定工作，不自动领开发卡、构建或触发 CI。本文件不授予启动子 Agent、后台自动化、破坏性操作或对外发布的权限。

## 1. 从最新主线选卡

1. 先执行 `git status -sb`、`git fetch origin main`、`git worktree list`，核对远端、分支差异、已有工作与未提交文件。若本地落后，用 `git show origin/main:AGENTS.md` 等命令读取最新规则，勿重置共享工作区。无法读取远端时不凭本地副本占卡。
2. 阅读[当前状态](docs/当前开发状态.md)最近 2–3 条（约前 80 行）、[上线任务板](docs/上线任务板.md#当前调度)、[推进规则](docs/Agent推进规则.md)、[实时看板](docs/dispatch/BOARD.md)和[领取协议](docs/dispatch/README.md)。按需阅读[执行计划](docs/开发执行计划.md)、[实施规范](docs/AI开发实施规范.md)、相关 ADR 与蓝图验收条目。不要全量加载历史日志。
3. 在最新主线对应的工作树运行 `python3 docs/dispatch/dispatch.py list`，再用 `python3 docs/dispatch/dispatch.py show <卡号>` 核对候选及每个前置。旧分支缺工具时按领取协议从最新远端读取 CLI。
4. **仅选无人占用的 open 卡。** 检查 `history[0].note` 的验收原文、`depends_on` 全为 done、交付已在主线且仍适用、环境和授权具备。CLI 不自动检查依赖或写入冲突。逐一对照 running、review 和仍保留责任的 blocked 卡的 `scope`、远端分支及实际在做的文件。旧记录中逗号合写的路径也要拆开比对。
5. 先处理数据丢失、误报保存和候选阻断，再考虑可用真机窗口、高优先级、中优先级。同级先选能解锁更多下游的卡，再按任务板顺序。已有人负责的卡交原负责人跟进，不能靠另开同义卡、强制释放或改依赖绕过占用。

## 2. 独立工作树与唯一领取

- 每卡从最新 `origin/main` 建唯一任务分支和独立工作树。本机目录为 `StudioProjects/notecore-<任务名>`，禁止放在 build 内。保留主仓库、notecore-phase1 和其他会话现场。不要清理、重置或代提交他人的修改。
- 在任务工作树内自行设置 `CARD` 为所选卡号、`OWNER` 为唯一的 `工具名/会话ID`、`NOTE` 为实际写入文件与验收目标。使用已有卡的依赖及范围，先领取再推送任务分支。

```bash
python3 docs/dispatch/dispatch.py claim "${CARD:?}" --owner "${OWNER:?}" \
  --branch "$(git branch --show-current)" --worktree "$PWD" --note "${NOTE:?}"
```

- 只有输出 `published` 且远端 main 可查到本次 owner 后才动工。领取只更新远端登记，重新 fetch 并合入登记后的主线，再核对依赖和并发写入。若领取冲突，重新选卡并使用对应独立工作树。禁止手改生成的看板或覆盖他人 JSON。
- 同一编辑器入口、Xcode 工程、共享契约、Schema、迁移路径或测试脚本的修改串行推进。范围重叠先明确互斥文件和负责人；确需扩围按协议记录理由并重新核对。重型 Gradle、Xcode 和模拟器任务同机串行，避免同时驱动同一设备。

## 3. 实施和验证

先明确一个可观察的用户或消费者结果、失败时必须保留的内容、回退方式和验证入口。沿现有产品调用链落实，连续完成实现、相关测试、定位修复、反例复验和差异审查。不要停在方案、编译或单测通过。PoC 要给出采用、调整、淘汰或缺证结论以及实际接入位置。

- 开发验证前先读 [verify-notecore](.agents/skills/verify-notecore/SKILL.md)，运行 `python3 .agents/skills/verify-notecore/control_notecore.py doctor`。不得在 `tools/` 新增受校验清单约束的 Python 文件。自动化 Android 操作只用专用 `emulator-*`，不得清数据、卸载、擦除 AVD 或把模拟器脚本指向真机。
- 共享逻辑跑相关公共测试与 `python3 tools/check_architecture.py`。Android App 构建需 `-PenableAndroidTargets=true`。平台功能在对应平台验证，UI 用普通 App 走真实入口。保存与迁移核对确认、失败保留、重试、进程重开、旧件摘要。并发、格式、资源和存储另做失败场景审查。
- 按[平台范围](docs/平台支持与验证范围.md)区分编译、宿主测试、普通 App、跨端旅程和物理指标。复用相同输入的有效证据，只复验受影响部分。CI 失败先分清产品、脚本、依赖和运行环境，未获 runner 或取消均属未验。禁降断言、跳过失败或用单平台结果代签。
- 真实阻塞用同一 owner 执行 `dispatch.py update`，状态设为 `blocked`，写入证据、已完成范围、恢复条件和下一条命令。保留工作树，条件未变不反复重跑。依赖缺失只阻塞相应出口，按规则交接后再选独立任务，不囤卡。需产品取舍、重要架构或格式变更、用户设备操作、额外权限或所有路径受阻时，说明影响和最小决策。

## 4. 集成、核销与交接

1. 审查 `git diff`、`git status`、`git diff --cached` 和 `git diff --check`，仅暂存本卡文件和必要脱敏证据。提交信息包含卡号与结果。回执记录源码及产物摘要、命令、设备与样本、失败反例、实际结论和未验项，不提交密钥、私人笔记或未经筛选的日志。
2. 按授权推送任务分支。通过 `python3 docs/dispatch/dispatch.py update "$CARD" --owner "$OWNER" --status review --commit "$SHA" --evidence "$EVIDENCE"` 登记候选，变量使用实际提交与可复核的报告或链接。评审通过后重新 fetch，合入最新主线及调度记录，逐块保留并发修改，复验受影响部分。未经批准的架构例外或未达门禁的候选保留在隔离分支。
3. 已获 main 集成授权且满足门禁时，核对待推送提交范围，从独立任务分支执行 `git push origin HEAD:refs/heads/main`。非快进则重新同步、审查和验证，绝不强推。若受分支保护或审批限制，保留已验证提交并报告。用户要求暂缓推送时遵从。若蓝图引用新 Core 提交，先核对 Core 远端再同步蓝图。
4. 重新 fetch，用 `git merge-base --is-ancestor "$MERGED_SHA" origin/main` 验证实际集成提交。全部适用验收通过后用同一 update 命令改为 `--status done --commit "$MERGED_SHA" --evidence "$EVIDENCE"`，复查远端记录。合入、验证或推送仍待完成时保持 review 或 blocked。评审卡可记录有依据的负面结论，但必须保留后续阻断，不能据此放行产品。
5. 每张卡收尾按上级工作区规则检查回收状态。仅在证据归档、远端核对完成且无人继续使用时，检查 `git status --short --ignored`，离开临时目录再按本机 recycle 协议交回。等待验证、交接、存在未知文件或未提交改动时保留并说明。不得强制移除。
6. 简报卡号、交付结果、验证与限制、提交 SHA、远端核对、核销及回收状态、下一张建议卡。每个独立任务新会话重新查锁。长卡可压缩上下文，避免跨会话复制历史。集成人在已验里程碑更新当前状态与蓝图；当前状态超过 32 KiB 时在空闲窗口将旧记录原样归档至带日期的历史文件并保留索引。

## 5. 持续生效的工程边界

- 以[ADR-0025](docs/adr/0025-split-c1-gates-and-mvp-convergence.md)、[ADR-0026](docs/adr/0026-unified-storage-schema.md)和后续已批准决策为准。C1-Logic 放行统一存储与混排，[C1-Perf](docs/C1未决事项.md) 仍是 Beta / M3 物理门禁。旧预览打包、内部 alpha 和记账核销都不能代替整项验收。上线、签名分发和商店送审须单独授权。
- 保持唯一规范 Scene 与单文档 authority。区分渲染令牌、内容修订和持久确认。禁止静默丢弃真实输入或已接受命令，失败不得显示已保存。使用统一 SQLite 与不可变资源目录，旧 NCP、alpha v1 和 PDF JSON 只读迁入并保留原件。不得破坏性迁移或删除真实用户资源。
- 保持 `canvas-core/commonMain` 平台无关，禁止 Android、UIKit、数据库、网络、厂商 SDK 或应用业务依赖。旧单页栈保持退役。NoteCore 独立于 jnotesv2cn、jnotesv2、drawpanellibv2，勿修改这些工程。旧源码证据固定原提交，本机重算摘要不证明源码与 AAR 等价。
