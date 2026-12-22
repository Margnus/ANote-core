# iOS17 `oversize` 超时审计（2026-12-22）

结论限定为：**旧失败是一次未分类、未复现的 60 秒执行超时；具体阻塞层没有证据确认。** 本轮没有修改产品、工作流、SQLite 探针或夹具。

## 证据链

- 失败：run `50819701038` / job `156838759735`，候选 `a8a54722`。`oversize` 是第一条没有任何部分输出的超时命令；此前写入、崩溃恢复、重放、冲突拒绝及最终 `verify(2)` 均已完成。artifact `17447802139` 的 ZIP SHA-256 为 `7a34bc5d…b26c`。
- 对照：run `50821348117` / job `156844443513`，候选 `71399b1e`，在另一 hosted runner 上完整通过。artifact `17450826246` 的 ZIP SHA-256 为 `ce8e9835…50f1`，其中 `ios17-sqlite-s2/verification.json` 明确记录 3 MiB  oversized row 被拒绝于 segment 1。
- 失败、成功对照和审计时 main 的 5 个 S2 跟踪输入逐项哈希相同；两份固定检查点在失败轮也已走到 revision 2 校验。因此不能把旧超时归因于已确定的夹具断言错误。
- `c1f77d70` 两次 storage job 都是未分配 runner 后取消，步骤数为 0；它们不是新的 `oversize` 超时，也不是测试通过。

完整 run、job、artifact、文件哈希、时间和边界见 [verification.json](verification.json)。GitHub artifact 下载需要仓库读权限；固定 ZIP 与内部文件哈希用于复核下载内容。

## 不应推出的结论

- 不能说已确认是 SQL 锁、磁盘满、模拟器故障或某一产品代码缺陷。
- 不能说最终 main SHA 的 iOS17 storage-sdk 已通过。
- 不能据此关闭 A06、C1-5、生产 SQLite 事务/GC、真机、Pencil、性能或发布验收。

若同一超时再次出现，应先保留 runner 注释，记录每个探针阶段的开始/结束时间，并在终止前采集 `simctl`、探针及 Simulator 相关进程样本；新增 workflow 诊断需另行限定范围和审查。
