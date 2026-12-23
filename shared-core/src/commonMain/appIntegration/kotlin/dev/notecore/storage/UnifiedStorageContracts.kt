package dev.notecore.storage

/**
 * Pure Kotlin validation and mapping contracts for the unified SQLite schema v1 (ADR-0026).
 */
data class StorageDescriptor(
    val bodySizeBytes: Long,
    val sha256Hex: String
) {
    init {
        require(bodySizeBytes in 1L..UnifiedStorageSchema.MAX_BODY_BYTES) {
            "bodySizeBytes out of range: $bodySizeBytes"
        }
        require(isValidSha256Hex(sha256Hex)) {
            "sha256Hex must be 64 lowercase hex characters"
        }
    }

    fun segmentCount(): Int =
        ((bodySizeBytes + UnifiedStorageSchema.CHUNK_BYTES - 1L) / UnifiedStorageSchema.CHUNK_BYTES).toInt()

    fun encode(): ByteArray {
        val out = ByteArray(UnifiedStorageSchema.DESCRIPTOR_BYTES)
        UnifiedStorageSchema.DESCRIPTOR_MAGIC.copyInto(out, destinationOffset = 0)
        var size = bodySizeBytes
        for (i in 15 downTo 8) {
            out[i] = (size and 0xFFL).toByte()
            size = size ushr 8
        }
        val digest = hexToBytes(sha256Hex)
        digest.copyInto(out, destinationOffset = 16)
        return out
    }

    companion object {
        fun decode(bytes: ByteArray): Result<StorageDescriptor> {
            if (bytes.size != UnifiedStorageSchema.DESCRIPTOR_BYTES) {
                return Result.failure(IllegalArgumentException(StorageFailure.INVALID_DESCRIPTOR.name))
            }
            for (i in 0 until 8) {
                if (bytes[i] != UnifiedStorageSchema.DESCRIPTOR_MAGIC[i]) {
                    return Result.failure(IllegalArgumentException(StorageFailure.INVALID_DESCRIPTOR.name))
                }
            }
            var size = 0L
            for (i in 8..15) {
                size = (size shl 8) or (bytes[i].toLong() and 0xFFL)
            }
            if (size <= 0L || size > UnifiedStorageSchema.MAX_BODY_BYTES) {
                return Result.failure(IllegalArgumentException(StorageFailure.SEGMENT_CAPACITY.name))
            }
            val hex = bytesToHex(bytes, start = 16, end = 48)
            return Result.success(StorageDescriptor(size, hex))
        }
    }
}

data class ManifestEntry(
    val ordinal: Int,
    val workspaceId: String,
    val sha256Hex: String,
    val sizeBytes: Long,
    val role: ResourceRole
) {
    init {
        require(ordinal >= 0) { "ordinal must be >= 0" }
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(isValidSha256Hex(sha256Hex)) { "invalid sha256Hex" }
        require(sizeBytes > 0L) { "sizeBytes must be > 0" }
    }
}

object ManifestEncoding {
    /**
     * Canonical deterministic encoding fed into SHA-256 to compute `manifest_digest`.
     * Preserves explicit ordinal order and rejects duplicate/non-contiguous ordinals
     * or mixed workspaces.
     */
    fun canonicalPayload(workspaceId: String, entries: List<ManifestEntry>): String {
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        if (entries.isEmpty()) return ""
        val sorted = entries.sortedBy { it.ordinal }
        val builder = StringBuilder()
        for ((expectedOrdinal, entry) in sorted.withIndex()) {
            require(entry.ordinal == expectedOrdinal) {
                "manifest ordinals must be contiguous starting at 0; expected $expectedOrdinal got ${entry.ordinal}"
            }
            require(entry.workspaceId == workspaceId) {
                "manifest entry workspace mismatch: ${entry.workspaceId} != $workspaceId"
            }
            builder.append(entry.ordinal)
                .append('|')
                .append(entry.role.sqlValue)
                .append('|')
                .append(entry.sizeBytes)
                .append('|')
                .append(entry.sha256Hex)
                .append('\n')
        }
        return builder.toString()
    }
}

data class OperationBinding(
    val opId: String,
    val workspaceId: String,
    val documentId: String,
    val expectedRevision: Long,
    val targetRevision: Long,
    val bodyDigestHex: String,
    val manifestDigestHex: String,
    val kind: OperationKind
) {
    init {
        require(opId.isNotBlank()) { "opId must not be blank" }
        require(workspaceId.isNotBlank()) { "workspaceId must not be blank" }
        require(documentId.isNotBlank()) { "documentId must not be blank" }
        require(expectedRevision >= -1L) { "expectedRevision must be >= -1" }
        require(targetRevision >= 0L) { "targetRevision must be >= 0" }
        require(isValidSha256Hex(bodyDigestHex)) { "invalid bodyDigestHex" }
        require(isValidSha256Hex(manifestDigestHex)) { "invalid manifestDigestHex" }
    }
}

enum class ReplayDecision {
    REPLAY_ORIGINAL_RECEIPT,
    CONFLICT
}

object OperationReplayRules {
    fun evaluate(existing: OperationBinding, incoming: OperationBinding): ReplayDecision =
        if (existing == incoming) ReplayDecision.REPLAY_ORIGINAL_RECEIPT else ReplayDecision.CONFLICT
}

data class ResourceGcInput(
    val targetWorkspaceId: String,
    val resourceWorkspaceId: String,
    val state: ResourceState,
    val promotedAtMillis: Long?,
    val retentionCutoffMillis: Long?,
    val catalogVersionSupported: Boolean,
    val enumerationComplete: Boolean,
    val manifestRefCount: Int,
    val activeTaskRefCount: Int,
    val readerPinCount: Int
)

enum class ResourceGcDecision {
    ELIGIBLE_FOR_RETIRING,
    REJECT_UNSUPPORTED_CATALOG,
    REJECT_INCOMPLETE_ENUMERATION,
    REJECT_MISSING_RETENTION_POLICY,
    REJECT_WORKSPACE_MISMATCH,
    REJECT_INVALID_STATE,
    REJECT_TOO_RECENT,
    REJECT_STILL_REFERENCED
}

object ResourceGcRules {
    /** Fail-closed eligibility evaluation matching ADR-0026 §6. */
    fun evaluate(input: ResourceGcInput): ResourceGcDecision {
        if (!input.catalogVersionSupported) return ResourceGcDecision.REJECT_UNSUPPORTED_CATALOG
        if (!input.enumerationComplete) return ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION
        val cutoff = input.retentionCutoffMillis ?: return ResourceGcDecision.REJECT_MISSING_RETENTION_POLICY
        if (input.targetWorkspaceId.isBlank() || input.targetWorkspaceId != input.resourceWorkspaceId) {
            return ResourceGcDecision.REJECT_WORKSPACE_MISMATCH
        }
        val promotedAt = input.promotedAtMillis
        if (input.state != ResourceState.PROMOTED || promotedAt == null || promotedAt < 0L) {
            return ResourceGcDecision.REJECT_INVALID_STATE
        }
        if (promotedAt > cutoff) return ResourceGcDecision.REJECT_TOO_RECENT
        if (input.manifestRefCount > 0 || input.activeTaskRefCount > 0 || input.readerPinCount > 0) {
            return ResourceGcDecision.REJECT_STILL_REFERENCED
        }
        return ResourceGcDecision.ELIGIBLE_FOR_RETIRING
    }
}

data class AlphaV1GenerationRow(
    val id: String,
    val title: String,
    val revision: Long,
    val modifiedAt: Long,
    val checkpointSha256: String,
    val deletedAt: Long? = null,
    val backedUpAt: Long? = null
)

data class AlphaV1MigrationPlan(
    val documentId: String,
    val current: AlphaV1GenerationRow?,
    val backup: AlphaV1GenerationRow?,
    val sourceKinds: Set<LegacySourceKind>
)

object AlphaV1MigrationRules {
    /**
     * Builds migration plans using the UNION of IDs across `note_document` and `note_backup`
     * so backup-only orphan rows are never dropped by an INNER JOIN.
     */
    fun plan(
        currents: List<AlphaV1GenerationRow>,
        backups: List<AlphaV1GenerationRow>
    ): List<AlphaV1MigrationPlan> {
        val currentById = currents.associateBy { it.id }
        val backupById = backups.associateBy { it.id }
        val allIds = (currentById.keys + backupById.keys).sorted()
        return allIds.map { id ->
            val current = currentById[id]
            val backup = backupById[id]
            val kinds = buildSet {
                if (current != null) add(LegacySourceKind.ALPHA_V1_CURRENT)
                if (backup != null) add(LegacySourceKind.ALPHA_V1_BACKUP)
            }
            AlphaV1MigrationPlan(
                documentId = id,
                current = current,
                backup = backup,
                sourceKinds = kinds
            )
        }
    }
}

fun isValidSha256Hex(value: String): Boolean {
    if (value.length != UnifiedStorageSchema.SHA256_HEX_LENGTH) return false
    for (c in value) {
        val ok = (c in '0'..'9') || (c in 'a'..'f')
        if (!ok) return false
    }
    return true
}

private fun hexToBytes(hex: String): ByteArray {
    val out = ByteArray(hex.length / 2)
    for (i in out.indices) {
        val hi = hex[i * 2].digitToInt(16)
        val lo = hex[i * 2 + 1].digitToInt(16)
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

private const val HEX_CHARS = "0123456789abcdef"

private fun bytesToHex(bytes: ByteArray, start: Int, end: Int): String {
    val out = CharArray((end - start) * 2)
    var pos = 0
    for (i in start until end) {
        val v = bytes[i].toInt() and 0xFF
        out[pos++] = HEX_CHARS[v ushr 4]
        out[pos++] = HEX_CHARS[v and 0x0F]
    }
    return out.concatToString()
}
