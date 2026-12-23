# ADR-0026：统一生产 SQLite Schema v1 与只读迁移契约

2026-12-23；状态：**已冻结（`D01-SCHEMA-FREEZE`，隶属 ADR-0025 Phase A）**。  
上游依据：[ADR-0025](0025-split-c1-gates-and-mvp-convergence.md)、[C05 存储接线差异审计](../C05存储接线差异审计.md)、[资源联合提交恢复边界](../资源联合提交恢复边界.md)、[资源 GC 引用保护规则](../资源GC引用保护规则.md)。

## 1. 背景与目标

本 ADR 冻结统一生产存储 `notecore.sqlite` 的 Schema v1（`PRAGMA user_version = 1`），用于替代并收敛当前四套并存存储：
1. Android 主线 `preview-notes/*.ncp` / `.ncp.bak`
2. iOS 主线 `Data.write(.atomic)` `.ncp`
3. Android 内测 `alpha-library.sqlite` v1（[ADR-0024](0024-android-internal-alpha-sqlite-and-library.md)）
4. 独立 PDF JSON 存储（`PdfLibraryStore` / `PdfAnnotationStore`）

目标：双端共享同一套规范表结构、失败语义、描述符编码、操作幂等绑定、fail-closed 资源 GC 规则和只读迁移映射，由 `shared-core/src/commonMain/appIntegration/kotlin/dev/notecore/storage/` 作为唯一规范契约源。

## 2. 已批准的四项约束（继承 ADR-0025）

1. **输入耐久起点**：异步保存 + 优雅后台 flush；UI 明确区分 `MEMORY_ONLY` 与 `DURABLE_COMMITTED`（仅在 SQLite 事务提交 + 平台同步完成后显示“已保存”）。
2. **PDF 与笔记同库同资源表**：PDF 源件、元数据、批注正文均纳入同一数据库与 `resource` 表（实际接线归 `D04-PDF-RESOURCE-UNIFY`）。
3. **Android `alpha-v1` 只读迁入**：新库就绪后以只读方式迁入 `note_document` 与 `note_backup` 两代记录，保留原库与原 `.ncp` 文件作为回滚窗口，禁止原地破坏性改写。
4. **单进程写者**：Phase A–C 严格维持单进程写同一 SQLite 库（Share Extension 仅写 staging 或触发主 App 导入），写连接启用 `WAL` + `synchronous=FULL` + `foreign_keys=ON` + `busy_timeout=5000`。

## 3. 核心连接配置

```sql
PRAGMA journal_mode = WAL;
PRAGMA synchronous = FULL;
PRAGMA foreign_keys = ON;
PRAGMA busy_timeout = 5000;
```

- 建库 / 升级在写事务内检查 `PRAGMA user_version`：
  - `0` → 创建 v1 全部表与索引并设置 `user_version = 1`；
  - `1` → 正常打开；
  - `> 1` 或损坏 → **拒绝打开并返回 `UNSUPPORTED_SCHEMA` / `REPAIR_REQUIRED`**，禁止自动删表重建。

## 4. Schema v1 表结构（12 张表）

> **2026-12-23 D02 勘误补齐**：`D02-UNIFIED-STORE-CORE` 实施时发现原 11 表方案中 `document_backup` 缺少独立分段正文表（`checkpoint_segment` 以 `(document_id, ordinal)` 为主键且外键指向 `document(id)`，无法同时保存同 ID 的 `current` 与 `backup` 两代字节，也无法保存 `alpha-v1` 的 backup-only orphan）。因尚无任何生产库落地，直接在 Schema v1 补齐 `backup_segment` 表（共 12 张表）。

```sql
CREATE TABLE workspace (
    id TEXT PRIMARY KEY NOT NULL,
    owner_kind TEXT NOT NULL CHECK(owner_kind IN ('local', 'account')),
    account_id TEXT,
    created_at INTEGER NOT NULL CHECK(created_at >= 0)
);

CREATE TABLE folder (
    id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    parent_id TEXT REFERENCES folder(id),
    name TEXT NOT NULL,
    depth INTEGER NOT NULL CHECK(depth BETWEEN 1 AND 5),
    created_at INTEGER NOT NULL CHECK(created_at >= 0),
    modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
    deleted_at INTEGER
);
CREATE INDEX idx_folder_workspace_parent ON folder(workspace_id, deleted_at, parent_id);

CREATE TABLE document (
    id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    folder_id TEXT REFERENCES folder(id),
    kind TEXT NOT NULL CHECK(kind IN ('paged', 'pdf')),
    title TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision >= 0),
    format_version INTEGER NOT NULL CHECK(format_version >= 1),
    head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = 48),
    manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
    origin TEXT NOT NULL CHECK(origin IN ('app', 'legacy_ncp', 'alpha_v1', 'pdf_import', 'backup_import')),
    created_at INTEGER NOT NULL CHECK(created_at >= 0),
    modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
    deleted_at INTEGER,
    favorite INTEGER NOT NULL DEFAULT 0 CHECK(favorite IN (0, 1))
);
CREATE INDEX idx_document_library ON document(workspace_id, deleted_at, modified_at DESC);
CREATE INDEX idx_document_folder ON document(workspace_id, folder_id, deleted_at);

CREATE TABLE checkpoint_segment (
    document_id TEXT NOT NULL REFERENCES document(id),
    ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
    payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= 262144),
    PRIMARY KEY(document_id, ordinal)
);

CREATE TABLE document_backup (
    document_id TEXT NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    title TEXT NOT NULL,
    revision INTEGER NOT NULL CHECK(revision >= 0),
    modified_at INTEGER NOT NULL CHECK(modified_at >= 0),
    head_descriptor BLOB NOT NULL CHECK(length(head_descriptor) = 48),
    manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
    backed_up_at INTEGER NOT NULL CHECK(backed_up_at >= 0),
    origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
    PRIMARY KEY(document_id, origin)
);

CREATE TABLE backup_segment (
    document_id TEXT NOT NULL,
    origin TEXT NOT NULL CHECK(origin IN ('app', 'alpha_v1_backup')),
    ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
    payload BLOB NOT NULL CHECK(typeof(payload) = 'blob' AND length(payload) <= 262144),
    PRIMARY KEY(document_id, origin, ordinal),
    FOREIGN KEY(document_id, origin) REFERENCES document_backup(document_id, origin)
);

CREATE TABLE resource (
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    sha256 TEXT NOT NULL CHECK(length(sha256) = 64),
    size_bytes INTEGER NOT NULL CHECK(size_bytes > 0),
    mime TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('staging', 'promoted', 'retiring', 'delete_pending', 'retired', 'repair_required')),
    promoted_at INTEGER CHECK(promoted_at IS NULL OR promoted_at >= 0),
    updated_at INTEGER NOT NULL CHECK(updated_at >= 0),
    PRIMARY KEY(workspace_id, sha256)
);
CREATE INDEX idx_resource_state ON resource(workspace_id, state, promoted_at);

CREATE TABLE resource_manifest (
    document_id TEXT NOT NULL REFERENCES document(id),
    revision INTEGER NOT NULL CHECK(revision >= 0),
    ordinal INTEGER NOT NULL CHECK(ordinal >= 0),
    workspace_id TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    size_bytes INTEGER NOT NULL CHECK(size_bytes > 0),
    role TEXT NOT NULL CHECK(role IN ('pdf_source', 'image', 'font', 'opaque_attachment')),
    PRIMARY KEY(document_id, revision, ordinal),
    FOREIGN KEY(workspace_id, sha256) REFERENCES resource(workspace_id, sha256)
);
CREATE INDEX idx_manifest_resource ON resource_manifest(workspace_id, sha256);

CREATE TABLE operation (
    op_id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    document_id TEXT NOT NULL,
    expected_revision INTEGER NOT NULL CHECK(expected_revision >= -1),
    target_revision INTEGER NOT NULL CHECK(target_revision >= 0),
    body_digest TEXT NOT NULL CHECK(length(body_digest) = 64),
    manifest_digest TEXT NOT NULL CHECK(length(manifest_digest) = 64),
    kind TEXT NOT NULL CHECK(kind IN ('save', 'import_pdf', 'migrate_legacy', 'restore_backup', 'trash', 'restore_trash')),
    status TEXT NOT NULL CHECK(status IN ('committed', 'conflict', 'repair_required')),
    receipt_json TEXT NOT NULL,
    committed_at INTEGER NOT NULL CHECK(committed_at >= 0)
);
CREATE INDEX idx_operation_doc ON operation(document_id, target_revision DESC);

CREATE TABLE storage_task (
    task_id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    kind TEXT NOT NULL CHECK(kind IN ('import_resource', 'import_pdf', 'migrate_legacy', 'export_backup', 'export_pdf')),
    attempt_id TEXT NOT NULL,
    state TEXT NOT NULL CHECK(state IN ('running', 'cancel_requested', 'cancelled', 'completed')),
    held_resources_json TEXT NOT NULL,
    created_at INTEGER NOT NULL CHECK(created_at >= 0),
    updated_at INTEGER NOT NULL CHECK(updated_at >= 0)
);
CREATE INDEX idx_task_active ON storage_task(workspace_id, state);

CREATE TABLE reader_pin (
    pin_id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL,
    sha256 TEXT NOT NULL,
    owner_kind TEXT NOT NULL CHECK(owner_kind IN ('editor_snapshot', 'pdf_renderer', 'exporter', 'backup_reader', 'sync_outbox', 'unknown_future')),
    owner_id TEXT NOT NULL,
    coord_domain TEXT NOT NULL,
    lock_inode TEXT,
    created_at INTEGER NOT NULL CHECK(created_at >= 0),
    FOREIGN KEY(workspace_id, sha256) REFERENCES resource(workspace_id, sha256)
);
CREATE INDEX idx_reader_pin_resource ON reader_pin(workspace_id, sha256);

CREATE TABLE legacy_source_archive (
    source_id TEXT PRIMARY KEY NOT NULL,
    workspace_id TEXT NOT NULL REFERENCES workspace(id),
    document_id TEXT,
    source_kind TEXT NOT NULL CHECK(source_kind IN ('ncp_v1', 'ncp_v2', 'alpha_v1_current', 'alpha_v1_backup', 'pdf_json')),
    source_sha256 TEXT NOT NULL CHECK(length(source_sha256) = 64),
    size_bytes INTEGER NOT NULL CHECK(size_bytes >= 0),
    status TEXT NOT NULL CHECK(status IN ('migrated', 'skipped_existing', 'rejected', 'repair_required')),
    detail_json TEXT NOT NULL,
    recorded_at INTEGER NOT NULL CHECK(recorded_at >= 0)
);
```

### 4.1 规范描述符（`head_descriptor`）与分段约束

- 固定 **48 字节**，大端序（与现有 [tools/sqlite_s2_segments.py](../../tools/sqlite_s2_segments.py) 完全兼容）：
  - `0..7`：8 字节 magic `S2CHUN1\0`
  - `8..15`：uint64 正文总字节数，范围 `(0, 40 * 1024 * 1024]`（40 MiB）
  - `16..47`：32 字节原始正文 SHA-256
- 单段 `checkpoint_segment.payload` 上限：`262,144` 字节（256 KiB）。
- `manifest_digest`：对有序清单行 `(ordinal, sha256, size_bytes, role)` 的规范编码求 SHA-256（小写 64 位十六进制）；空清单使用固定空串摘要 `e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855`。

## 5. 只读迁移映射表

| 来源 | 目标表 | 映射规则与反例保护 |
|---|---|---|
| `alpha-v1` `note_document` | `document` + `checkpoint_segment` + `legacy_source_archive` | `origin='alpha_v1'`；保留 `id`/`title`/`revision`/`modified_at`/`deleted_at`；BLOB 按 256 KiB 切段并计算 48 字节描述符；仅 `note_document` 存在（current-only）正常迁入。 |
| `alpha-v1` `note_backup` | `document_backup` + `legacy_source_archive` | 即使 `note_document` 不存在（backup-only orphan，见 `fixtures/storage/alpha-v1`），也**必须**取两表 ID 并集迁移至 `document_backup`（`origin='alpha_v1_backup'`），**禁止 `INNER JOIN`**。同 revision 不同 checkpoint 保留两代独立字节。 |
| `preview-notes/*.ncp` / `.ncp.bak` | `document` / `document_backup` + `legacy_source_archive` | 若同 `id` 已从 `alpha-v1` 迁入，记录 `status='skipped_existing'`，**禁止用旧 NCP 反向覆盖数据库行**。原文件保持只读不删不改。 |
| `PdfLibraryStore` JSON + PDF 副本 | `document(kind='pdf')` + `resource(role='pdf_source')` + `resource_manifest` + `legacy_source_archive` | 归属 `D04-PDF-RESOURCE-UNIFY`；未迁移前原 store 继续服务，GC 必须保守跳过。 |
| `PdfAnnotationStore` JSON | `document` / `checkpoint_segment` | 校验 `source_sha256` 与 `page_count` 一致后再转入规范文档对象层。 |

## 6. Fail-Closed 资源 GC 状态机

状态流转：
```text
staging -> promoted -> retiring -> delete_pending -> retired
```
任何校验异常/等长损坏 → `repair_required`（严禁当作孤儿删除）。

进入 `retiring` 的必要条件（必须**全部满足**且在同一 `BEGIN IMMEDIATE` 写事务内复核）：
1. 调用方明确指定 `workspace_id` 且已配置显式保留安全期 `retentionCutoffMillis`（未配置一律拒绝）；
2. `resource.state = 'promoted'` 且 `promoted_at IS NOT NULL` 且 `promoted_at <= retentionCutoffMillis`；
3. 同 `(workspace_id, sha256)` 在以下**所有**引用源计数均为 `0`：
   - `resource_manifest`（含活动文档、回收站文档与历史修订）
   - `storage_task.held_resources_json`（`state IN ('running', 'cancel_requested')`）
   - `reader_pin`（含 `unknown_future`）
   - 外部未完成接入源标志（如 `pdfStoreMigrated == false` 或 `outboxScanned == false` 时，直接拒绝本轮回收）
4. `retiring` 一经提交，拒绝新的 `reader_pin` 与新的 `resource_manifest` 引用；物理文件按 `rename -> dir fsync -> delete_pending -> unlink -> dir fsync -> retired` 推进。

## 7. 契约落地与后续依赖

- 平台无关规范契约：[UnifiedStorageSchema.kt](../../shared-core/src/commonMain/appIntegration/kotlin/dev/notecore/storage/UnifiedStorageSchema.kt)、[UnifiedStorageContracts.kt](../../shared-core/src/commonMain/appIntegration/kotlin/dev/notecore/storage/UnifiedStorageContracts.kt)
- 契约单测：[UnifiedStorageContractsTest.kt](../../shared-core/src/commonTest/kotlin/dev/notecore/storage/UnifiedStorageContractsTest.kt)
- 下一任务：`D02-UNIFIED-STORE-CORE`（基于本契约实现串行 SQLite 协调器与只读迁入器）与 `F03-TEXTBOX-MVP`（可并行推进）。
