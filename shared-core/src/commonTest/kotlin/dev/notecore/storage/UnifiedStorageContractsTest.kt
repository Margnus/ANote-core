package dev.notecore.storage

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class UnifiedStorageContractsTest {
    private val shaA = "a".repeat(64)
    private val shaB = "b".repeat(64)

    @Test
    fun descriptorRoundTripAndSegmentCount() {
        val descriptor = StorageDescriptor(bodySizeBytes = 262_145L, sha256Hex = shaA)
        assertEquals(2, descriptor.segmentCount())
        val encoded = descriptor.encode()
        assertEquals(UnifiedStorageSchema.DESCRIPTOR_BYTES, encoded.size)
        val decoded = StorageDescriptor.decode(encoded).getOrThrow()
        assertEquals(descriptor, decoded)
    }

    @Test
    fun descriptorRejectsBadMagicLengthAndCapacity() {
        val badLength = ByteArray(10)
        assertTrue(StorageDescriptor.decode(badLength).isFailure)

        val badMagic = StorageDescriptor(1L, shaA).encode()
        badMagic[0] = 'X'.code.toByte()
        assertEquals(
            StorageFailure.INVALID_DESCRIPTOR.name,
            StorageDescriptor.decode(badMagic).exceptionOrNull()?.message
        )

        val tooLarge = StorageDescriptor(1L, shaA).encode()
        val over = UnifiedStorageSchema.MAX_BODY_BYTES + 1L
        var tmp = over
        for (i in 15 downTo 8) {
            tooLarge[i] = (tmp and 0xFFL).toByte()
            tmp = tmp ushr 8
        }
        assertEquals(
            StorageFailure.SEGMENT_CAPACITY.name,
            StorageDescriptor.decode(tooLarge).exceptionOrNull()?.message
        )
    }

    @Test
    fun manifestCanonicalPayloadIsDeterministicAndRejectsGaps() {
        val entries = listOf(
            ManifestEntry(1, "local", shaB, 20L, ResourceRole.IMAGE),
            ManifestEntry(0, "local", shaA, 10L, ResourceRole.PDF_SOURCE)
        )
        assertEquals(
            "0|pdf_source|10|$shaA\n1|image|20|$shaB\n",
            ManifestEncoding.canonicalPayload("local", entries)
        )
        assertFailsWith<IllegalArgumentException> {
            ManifestEncoding.canonicalPayload("local", listOf(entries[0]))
        }
        assertFailsWith<IllegalArgumentException> {
            ManifestEncoding.canonicalPayload("other", entries)
        }
    }

    @Test
    fun operationReplayRequiresExactBinding() {
        val base = OperationBinding(
            opId = "op-1",
            workspaceId = "local",
            documentId = "doc-1",
            expectedRevision = 0L,
            targetRevision = 1L,
            bodyDigestHex = shaA,
            manifestDigestHex = shaB,
            kind = OperationKind.SAVE
        )
        assertEquals(ReplayDecision.REPLAY_ORIGINAL_RECEIPT, OperationReplayRules.evaluate(base, base))
        assertEquals(
            ReplayDecision.CONFLICT,
            OperationReplayRules.evaluate(base, base.copy(manifestDigestHex = shaA))
        )
        assertEquals(
            ReplayDecision.CONFLICT,
            OperationReplayRules.evaluate(base, base.copy(expectedRevision = 1L))
        )
    }

    @Test
    fun gcRulesFailClosedAcrossAllGuards() {
        val eligible = ResourceGcInput(
            targetWorkspaceId = "local",
            resourceWorkspaceId = "local",
            state = ResourceState.PROMOTED,
            promotedAtMillis = 100L,
            retentionCutoffMillis = 200L,
            catalogVersionSupported = true,
            enumerationComplete = true,
            manifestRefCount = 0,
            activeTaskRefCount = 0,
            readerPinCount = 0
        )
        assertEquals(ResourceGcDecision.ELIGIBLE_FOR_RETIRING, ResourceGcRules.evaluate(eligible))
        assertEquals(
            ResourceGcDecision.REJECT_UNSUPPORTED_CATALOG,
            ResourceGcRules.evaluate(eligible.copy(catalogVersionSupported = false))
        )
        assertEquals(
            ResourceGcDecision.REJECT_INCOMPLETE_ENUMERATION,
            ResourceGcRules.evaluate(eligible.copy(enumerationComplete = false))
        )
        assertEquals(
            ResourceGcDecision.REJECT_MISSING_RETENTION_POLICY,
            ResourceGcRules.evaluate(eligible.copy(retentionCutoffMillis = null))
        )
        assertEquals(
            ResourceGcDecision.REJECT_WORKSPACE_MISMATCH,
            ResourceGcRules.evaluate(eligible.copy(resourceWorkspaceId = "account-2"))
        )
        assertEquals(
            ResourceGcDecision.REJECT_INVALID_STATE,
            ResourceGcRules.evaluate(eligible.copy(state = ResourceState.REPAIR_REQUIRED))
        )
        assertEquals(
            ResourceGcDecision.REJECT_TOO_RECENT,
            ResourceGcRules.evaluate(eligible.copy(promotedAtMillis = 201L))
        )
        assertEquals(
            ResourceGcDecision.REJECT_STILL_REFERENCED,
            ResourceGcRules.evaluate(eligible.copy(readerPinCount = 1))
        )
    }

    @Test
    fun alphaV1MigrationTakesUnionIncludingBackupOnlyOrphan() {
        val currentOnly = AlphaV1GenerationRow("doc-c", "Current", 2L, 100L, shaA)
        val backupOnly = AlphaV1GenerationRow("doc-b", "Backup", 1L, 90L, shaB, backedUpAt = 95L)
        val bothCurr = AlphaV1GenerationRow("doc-x", "SameRev", 3L, 120L, shaA)
        val bothBack = AlphaV1GenerationRow("doc-x", "SameRevOld", 3L, 110L, shaB, backedUpAt = 115L)

        val plans = AlphaV1MigrationRules.plan(listOf(currentOnly, bothCurr), listOf(backupOnly, bothBack))
            .associateBy { it.documentId }

        assertEquals(setOf("doc-b", "doc-c", "doc-x"), plans.keys)
        assertEquals(setOf(LegacySourceKind.ALPHA_V1_BACKUP), plans.getValue("doc-b").sourceKinds)
        assertEquals(setOf(LegacySourceKind.ALPHA_V1_CURRENT), plans.getValue("doc-c").sourceKinds)
        assertEquals(
            setOf(LegacySourceKind.ALPHA_V1_CURRENT, LegacySourceKind.ALPHA_V1_BACKUP),
            plans.getValue("doc-x").sourceKinds
        )
        assertEquals(shaA, plans.getValue("doc-x").current?.checkpointSha256)
        assertEquals(shaB, plans.getValue("doc-x").backup?.checkpointSha256)
    }

    @Test
    fun schemaDdlCoversAllCanonicalTables() {
        assertEquals(1, UnifiedStorageSchema.SCHEMA_VERSION_V1)
        assertEquals(2, UnifiedStorageSchema.SCHEMA_VERSION)
        assertEquals(12, UnifiedStorageSchema.Tables.V1.size)
        assertEquals(13, UnifiedStorageSchema.Tables.ALL.size)
        assertTrue(UnifiedStorageSchema.Tables.READING_POSITION in UnifiedStorageSchema.Tables.ALL)

        val v1Sql = UnifiedStorageSchema.V1_DDL_STATEMENTS.joinToString("\n")
        for (table in UnifiedStorageSchema.Tables.V1) {
            assertTrue(v1Sql.contains("CREATE TABLE $table ("), "Missing v1 table DDL: $table")
        }
        assertTrue(!v1Sql.contains("CREATE TABLE ${UnifiedStorageSchema.Tables.READING_POSITION} ("))

        val v2UpgradeSql = UnifiedStorageSchema.V2_UPGRADE_DDL_STATEMENTS.joinToString("\n")
        assertTrue(v2UpgradeSql.contains("CREATE TABLE ${UnifiedStorageSchema.Tables.READING_POSITION} ("))
        assertTrue(!v2UpgradeSql.contains("IF NOT EXISTS"))

        val sql = UnifiedStorageSchema.DDL_STATEMENTS.joinToString("\n")
        for (table in UnifiedStorageSchema.Tables.ALL) {
            assertTrue(sql.contains("CREATE TABLE $table ("), "Missing table DDL: $table")
        }
    }
}
