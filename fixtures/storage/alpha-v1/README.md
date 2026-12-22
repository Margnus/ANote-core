# alpha SQLite v1 两代记录夹具

全部 ID、标题和 checkpoint 均为合成数据；不含真实笔记、凭据或设备原始数据库。时间为 epoch ms。固定库有 5 条 `note_document`、5 条 `note_backup`，按 ID 合并后为 6 个唯一 ID：4 对、1 个 current-only、1 个 backup-only。

| 场景 | 当前代 `note_document` | 上一代 `note_backup` |
| --- | --- | --- |
| active | revision 7，未删除 | revision 6 |
| trashed | revision 4，`deleted_at=1700000250000`，晚于 `modified_at=1700000200000` | revision 3 |
| restored | revision 1，未删除，`modified_at=1700000600000` | revision 8，较旧的 `modified_at=1700000300000` |
| same-revision | revision 5，checkpoint A | revision 5，checkpoint B |
| legacy | `origin=legacy-ncp`，current-only | 无 |
| orphan | 无 | revision 9，backup-only |

代际只由 ID 和所在表决定，不能用 `MAX(revision)`、修改时间或 backed-up 时间选择。校验器分别查询两表，再在 Python 中取 ID 并集，不使用会丢弃孤儿的 `INNER JOIN`。当前库位和软删除状态只看 `note_document`；restored 样本表示“已恢复后的状态”，没有在只读校验中执行恢复交换。`deleted_at` 可空，`backed_up_at` 按真实 schema 保留整数值；验证器不额外给这两列添加 schema 中不存在的 CHECK 或先后顺序约束。

checkpoint 是带场景名的不透明 UTF-8 字节，**不是合法 NCP，也不是已解码的 canonical notebook**。输出的 SHA256 只用于固定和比较原始字节；`canonical_codec_verified=false`，`migration_executed=false`。本夹具不覆盖完整历史、资源 manifest/GC、操作回执、实际迁移或 Android/设备验收，也不是 DEV-041 生产 schema 的批准。

## 校验

从仓库根目录运行：

```sh
python3 fixtures/storage/alpha-v1/verify_alpha_v1.py
python3 -m unittest discover -s fixtures/storage/alpha-v1 -p 'test_*.py' -v
```

校验器先核对 `manifest.json` 固定的 DB 字节数、DB/schema/seed SHA256，再用 SQLite URI `mode=ro` 和 `PRAGMA query_only=ON` 打开数据库。它不会创建、初始化、修复或迁移数据库，也不会写出 WAL/journal。成功输出确定性 JSON：计数、每个 ID 的 current/backup 状态与精确元数据、每代原始 checkpoint 的字节数和 SHA256，以及 source unchanged 等边界标记；不含时间戳或绝对路径。损坏、版本不符、异常字段类型/ID 和任何已存在或新出现的 `-wal`、`-shm`、`-journal` sidecar 都会明确拒绝；拒绝报告中的二进制值只给类型、长度和 SHA-256，避免结构化 JSON 再次序列化失败。

上述 unittest 直接发现本目录的 `test_*.py`。此外，`ci/test_c05_alpha_v1_fixture.py` 会把这 10 项测试纳入 `ci/test_*.py` 的标准发现，并增加 2 项只读绑定检查：当前 `AlphaNoteDatabase.kt` 的 v1 表、索引和列定义必须与 `schema.sql` 一致，故意改动生产列定义的反例必须被拒绝。该绑定只防止夹具与当前 alpha schema 意外漂移，不会修改生产源码或执行真实迁移。

## 重建

`schema.sql` 是 alpha v1 的精确 DDL 和 `PRAGMA user_version=1`，`seed.json` 按表列顺序列出全部行，checkpoint 以 UTF-8 字符串保存并在插入时编码为原始字节。需要从这两个逻辑源重建到一个**尚不存在**的路径时：

```sh
python3 fixtures/storage/alpha-v1/generate_fixture.py --output /path/that/does/not/exist/alpha-v1-rebuilt.sqlite
```

生成器拒绝覆盖已有 DB，也不读取或改写固定 manifest。不同 SQLite 版本、页分配和工具链可能产生不同的 DB 字节，因此不承诺跨环境二进制 SHA256 重生一致；**入库的 `alpha-v1.sqlite` 字节及 manifest 哈希才是固定源事实**。逻辑重建后必须重新核对 schema、逐行数据，并在确有变更需要固定时人工更新 manifest，不能把新生成文件直接当作原固定字节。

生成器面向受控的离线目录：`exists()` 检查与 SQLite `connect()` 不是原子 no-clobber 发布，中途失败也可能留下部分 DB，因此不要在并发写入或不可信目录中使用；失败后应删除专用临时目录并重新生成。manifest 与 Git 对象哈希用于发现意外改动和固定版本，但 manifest **不是签名**；若需防止有权同时改写 DB、seed 和 manifest 的恶意一致替换，必须依赖受信任的 Git 提交、外部固定哈希或签名。
