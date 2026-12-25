# 多会话任务领取协议

本目录是任务状态的唯一领取锁。**卡号是全局唯一键，远端 `main` 上的记录才生效。** `docs/上线任务板.md` 继续维护卡定义、依赖和验收边界，其历史调度长表不再作为新会话的领取锁。

- 人读看板：[BOARD.md](BOARD.md)
- 机读记录：`claims/<卡号>.json`，一卡一文件。
- 标准库 CLI：`dispatch.py`；测试：`test_dispatch.py`。
- 不引入服务、数据库或新依赖，也不修改产品构建输入。

## 离线 Beta 预登记卡

本期卡的标题列明优先级和前置 ID，详细验收见[上线任务板](../上线任务板.md#当前调度)与每卡首条历史事件。生成看板中的“可领取”仅表示 `open`，CLI 负责占卡和分支冲突检查。必须另外按[推进规则](../Agent推进规则.md#判断能否领取)逐一核 `depends_on` 已完成、写入范围互斥、当前输入和外部条件有效。不得把等待中的卡改成无依赖卡。

## 领取流程

1. `git fetch origin main`，阅读任务板、当前开发状态和 `list`，并核对相关远端分支、worktree 与运行中的任务。分支数不等于活跃会话数，不能仅凭旧 worktree 判断有人。
2. 选择依赖已满足且没有活跃 owner 的卡。已有卡号直接领取；新卡可先 `open`，也可在 `claim` 时同时给标题和写入范围。
3. `--owner` 使用 `<agent>/<session-id>`，例如 `opencode/ses_...`。OpenCode 会自动读取 `OPENCODE_SESSION_ID`；其他 Agent 必须显式传入。`opencode` 这种旧记录只是历史兼容值，新领取不得使用笼统名称。
4. `--scope` 列出本卡允许修改的文件或目录。发现需要跨模块、改公共契约、构建配置或 schema 时，先按项目规则升级确认，不能靠扩大 scope 绕过审批。
5. 领取成功后再推送任务分支。每个实现会话使用独立 worktree；不要在同一工作区共享未提交改动，也不要清理别人的 worktree。

```bash
# 查看未完成记录；--all 包含已核销和已释放
python3 docs/dispatch/dispatch.py list

# 查看某卡完整历史、依赖、scope 和证据
python3 docs/dispatch/dispatch.py show B01-FOLLOWUP-4

# 负责人预先登记一张可领取卡
python3 docs/dispatch/dispatch.py open C05-FOLLOWUP-2 \
  --title '某项独立缺口' --parent C05 --depends-on C05-FOLLOWUP-1 \
  --scope 'fixtures/example/**' --scope 'reports/example-*/**' \
  --note '验收条件与禁止事项'

# 领取已开放的卡；标题和 scope 可沿用 open 记录
python3 docs/dispatch/dispatch.py claim B01-FOLLOWUP-4 \
  --branch fix/rename-exception-followup \
  --worktree /absolute/path/to/worktree \
  --note '先复现并确认所有权，再决定是否改代码'

# 直接领取任务板上尚未建 JSON 的卡
python3 docs/dispatch/dispatch.py claim A08-APPLE-REOPEN \
  --title 'A08 Apple 普通 App 关闭重建与保存重开' \
  --scope 'ios-app/NoteCorePreviewTests/**' \
  --scope 'reports/a08-apple-*/**' \
  --branch fix/a08-apple-reopen
```

如果任务分支已经推送到远端，`claim` 会拒绝登记，防止把既有工作误当新卡。核对分支归属和差异后，确属同一工作时加 `--adopt-existing` 补登记；不得用该选项抢占别人的分支。

## 进展、复核与核销

状态流：`open → running → review → done`；任一步可转为 `blocked`，恢复后回到 `running`。`released` 是释放旧占用，不是完成；之后允许其他会话重新领取。

```bash
# 有意义的阶段进展或心跳；不要为每次 token/工具调用刷提交
python3 docs/dispatch/dispatch.py update DISPATCH-001 \
  --status running --commit <sha> \
  --note '测试已通过，正在更新协议文档'

# 阻塞必须写清外部条件、已做准备和恢复命令
python3 docs/dispatch/dispatch.py update A02 \
  --status blocked \
  --note '等待 4 GB Android 真机；恢复后先执行 adb devices -l，再按 M1 文档重跑 S2'

# 候选和证据齐全，进入待复核
python3 docs/dispatch/dispatch.py update B01-FOLLOWUP-4 \
  --status review --commit <candidate-sha> \
  --evidence 'reports/example/verification.json' \
  --note '目标测试通过，等待差异和失败语义复核'

# 复核、集成和远端核对完成后才核销；done 不等于“代码已写完”
python3 docs/dispatch/dispatch.py update B01-FOLLOWUP-4 \
  --status done --commit <merged-sha> \
  --evidence 'reports/example/verification.json' \
  --evidence 'https://github.com/Margnus/ANote-core/actions/runs/<id>'

# 复核人代更新时保留原 owner，并记录实际操作人和 forced=true
python3 docs/dispatch/dispatch.py update B01-FOLLOWUP-4 \
  --status done --owner opencode/<review-session> --force \
  --evidence 'reports/example/verification.json'

# 反例成立时重开已核销卡，必须填写原因
python3 docs/dispatch/dispatch.py reopen B01-FOLLOWUP-4 \
  --reason '新反例证明写入后异常被错误分类'

# 正常释放
python3 docs/dispatch/dispatch.py release B01-FOLLOWUP-4 \
  --reason '当前环境无法继续，已推送分支并保留现场'
```

`--evidence` 可重复，至少给一个可复现报告、运行链接或提交。不要提交私人笔记、原始设备日志、签名材料、令牌或绝对路径中的隐私内容。`--scope` 可在 `update` 时整体替换，但必须同时用 `--note` 写明扩大或缩小范围的原因。

## 并发、冲突与过期占用

- 每次变更先重新 fetch 并读取最新 `main`。提交使用临时 Git index 和 `commit-tree`，不会修改当前 worktree 的已跟踪或未跟踪文件，也不会替当前分支做 rebase。
- 推送是普通 fast-forward，绝不使用 force。若另一个会话先推送，命令自动重查并重试，最多四轮；同卡已被领取、状态已变化或 owner 不匹配时立即停止。
- 不同卡的 JSON 彼此独立，推送冲突重试会保留远端新增记录。`BOARD.md` 由工具根据全部 JSON 重新生成，不要手工编辑。
- 只有命令输出 `published <commit>` 且远端包含该提交后，领取才生效。本地改 JSON、未推送的文档或口头声明都不能占卡。
- 本机制没有自动过期锁，也不按时间杀死长时间 CI。`updated_at` 只是最后一次有意义进展的时间。疑似过期时先查会话、远端分支、GitHub Actions、进程和 worktree；确认无活跃工作且没有未推送成果后，集成负责人才能：

```bash
python3 docs/dispatch/dispatch.py release <卡号> \
  --owner opencode/<integration-session> --force \
  --reason '已核对会话/进程/远端分支和未推送改动，确认可接管；现场保存在 <path>'
```

`--force` 不是身份认证，只是写入审计。Git 远端写权限才是实际权限边界。

## 旧分支上没有 CLI 时

已有任务分支若尚未合入本工具，不必为领取而重写工作区。先 fetch，再直接执行 `origin/main` 中的版本：

```bash
git fetch origin main
git show FETCH_HEAD:docs/dispatch/dispatch.py | python3 - \
  --repo "$PWD" list
```

把 `list` 换成 `claim`、`update` 等完整参数即可。命令的 `--repo` 指向当前任务 worktree；发布动作只改远端调度提交。之后合并最新 `main` 即可获得本文件和直接入口。

## 校验

```bash
python3 -m unittest discover -s docs/dispatch -p 'test_*.py' -v
python3 docs/dispatch/dispatch.py validate
git diff --check
```

测试覆盖同卡竞争、不同卡推送冲突、owner 校验、强制释放、已存在远端分支、非法卡号、核销证据和脏工作区不变。它们只验证调度工具，不验证 Android、Apple、设备、性能或生产存储。
