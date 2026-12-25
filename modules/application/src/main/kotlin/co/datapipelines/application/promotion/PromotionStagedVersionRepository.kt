package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ScopedObjectKey
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.Instant
import java.util.UUID

/** One inert staged release row (`promotion_staged_version`, V76 #1291 A2/A4). */
data class StagedVersionRecord(
    val workspaceId: UUID,
    val family: FamilyKey,
    val canonicalIdentity: LogicalObjectKey,
    val logicalName: String,
    val displayName: String,
    val version: Int,
    val portableBytes: ByteArray,
    val bodyHash: String,
    val formatVersion: Int,
    val pinsJson: String,
    val localRequirementsJson: String,
    val impactFactsJson: String,
    val sourceOperationId: UUID,
    val sourceStepId: Int,
    val stagedAt: Instant,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            (
                other is StagedVersionRecord &&
                    workspaceId == other.workspaceId &&
                    family == other.family &&
                    canonicalIdentity == other.canonicalIdentity &&
                    version == other.version &&
                    bodyHash == other.bodyHash &&
                    portableBytes.contentEquals(other.portableBytes)
            )

    override fun hashCode(): Int {
        var result = workspaceId.hashCode()
        result = 31 * result + family.hashCode()
        result = 31 * result + canonicalIdentity.hashCode()
        result = 31 * result + version
        return result
    }
}

/**
 * Parameterized JDBC repository for `promotion_staged_version` (#1291 A2/A4).
 *
 * Keeps staged definitions completely outside ordinary runtime version tables, while exposing them ONLY to promotion
 * inventory, onward transfer (`A -> B -> C`), promotion-only pin/semantic verification, and cross-writer reservation
 * checks under `MetadataWriterGuard`.
 */
class PromotionStagedVersionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    fun listByWorkspace(workspaceId: UUID): List<StagedVersionRecord> =
        jdbc.query(
            "$SELECT_COLUMNS FROM promotion_staged_version WHERE workspace_id = :workspaceId ORDER BY family, canonical_identity, version",
            mapOf("workspaceId" to workspaceId),
            ::mapRow,
        )

    /** Delete admission needs identities only. Do not load transferred bodies or expose names to the refusal. */
    fun stagedKeys(
        workspaceId: UUID,
        family: FamilyKey,
    ): Set<String> =
        jdbc
            .query(
                "SELECT DISTINCT canonical_identity FROM promotion_staged_version WHERE workspace_id = :workspaceId AND family = :family",
                mapOf("workspaceId" to workspaceId, "family" to family.wire),
            ) { row, _ -> checkNotNull(row.getString(1)) }
            .toSet()

    fun listByFamily(
        workspaceId: UUID,
        family: FamilyKey,
    ): List<StagedVersionRecord> =
        jdbc.query(
            """
            $SELECT_COLUMNS
            FROM promotion_staged_version
            WHERE workspace_id = :workspaceId AND family = :family
            ORDER BY canonical_identity, version
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "family" to family.wire),
            ::mapRow,
        )

    /** Lists staged rows for [family] across all workspaces (used for global `api_endpoint` route overlap checks). */
    fun listAllForFamily(family: FamilyKey): List<StagedVersionRecord> =
        jdbc.query(
            """
            $SELECT_COLUMNS
            FROM promotion_staged_version
            WHERE family = :family
            ORDER BY workspace_id, canonical_identity, version
            """.trimIndent(),
            mapOf("family" to family.wire),
            ::mapRow,
        )

    fun findByIdentity(
        workspaceId: UUID,
        family: FamilyKey,
        identity: LogicalObjectKey,
    ): List<StagedVersionRecord> =
        jdbc.query(
            """
            $SELECT_COLUMNS
            FROM promotion_staged_version
            WHERE workspace_id = :workspaceId AND family = :family AND canonical_identity = :identity
            ORDER BY version ASC
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "family" to family.wire, "identity" to identity.encode()),
            ::mapRow,
        )

    fun findExact(
        workspaceId: UUID,
        family: FamilyKey,
        identity: LogicalObjectKey,
        version: Int,
    ): StagedVersionRecord? =
        jdbc
            .query(
                """
                $SELECT_COLUMNS
                FROM promotion_staged_version
                WHERE workspace_id = :workspaceId AND family = :family AND canonical_identity = :identity AND version = :version
                """.trimIndent(),
                mapOf(
                    "workspaceId" to workspaceId,
                    "family" to family.wire,
                    "identity" to identity.encode(),
                    "version" to version,
                ),
                ::mapRow,
            ).firstOrNull()

    fun findByName(
        workspaceId: UUID,
        family: FamilyKey,
        logicalName: String,
    ): List<StagedVersionRecord> =
        jdbc.query(
            """
            $SELECT_COLUMNS
            FROM promotion_staged_version
            WHERE workspace_id = :workspaceId AND family = :family AND logical_name = :logicalName
            ORDER BY version ASC
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "family" to family.wire, "logicalName" to logicalName),
            ::mapRow,
        )

    fun existsAnyIdentity(
        workspaceId: UUID,
        family: FamilyKey,
        identity: LogicalObjectKey,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS(
                SELECT 1 FROM promotion_staged_version
                WHERE workspace_id = :workspaceId AND family = :family AND canonical_identity = :identity
            )
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "family" to family.wire, "identity" to identity.encode()),
            Boolean::class.java,
        ) == true

    fun existsNameOwnedByOther(
        workspaceId: UUID,
        family: FamilyKey,
        logicalName: String,
        expectedIdentity: LogicalObjectKey,
    ): LogicalObjectKey? =
        jdbc
            .query(
                """
                SELECT DISTINCT canonical_identity
                FROM promotion_staged_version
                WHERE workspace_id = :workspaceId AND family = :family AND logical_name = :logicalName AND canonical_identity <> :identity
                LIMIT 1
                """.trimIndent(),
                mapOf(
                    "workspaceId" to workspaceId,
                    "family" to family.wire,
                    "logicalName" to logicalName,
                    "identity" to expectedIdentity.encode(),
                ),
            ) { rs, _ -> LogicalObjectKey.decode(rs.getString("canonical_identity")) }
            .firstOrNull()

    fun insertStaged(record: StagedVersionRecord) {
        val params =
            MapSqlParameterSource()
                .addValue("workspaceId", record.workspaceId)
                .addValue("family", record.family.wire)
                .addValue("canonicalIdentity", record.canonicalIdentity.encode())
                .addValue("logicalName", record.logicalName)
                .addValue("displayName", record.displayName)
                .addValue("version", record.version)
                .addValue("portableBytes", record.portableBytes)
                .addValue("bodyHash", record.bodyHash)
                .addValue("formatVersion", record.formatVersion)
                .addValue("pinsJson", record.pinsJson)
                .addValue("localRequirementsJson", record.localRequirementsJson)
                .addValue("impactFactsJson", record.impactFactsJson)
                .addValue("sourceOperationId", record.sourceOperationId)
                .addValue("sourceStepId", record.sourceStepId)
        jdbc.update(
            """
            INSERT INTO promotion_staged_version (
                workspace_id, family, canonical_identity, logical_name, display_name, version,
                portable_bytes, body_hash, format_version,
                pins_json, local_requirements_json, impact_facts_json,
                source_operation_id, source_step_id, staged_at
            ) VALUES (
                :workspaceId, :family, :canonicalIdentity, :logicalName, :displayName, :version,
                :portableBytes, :bodyHash, :formatVersion,
                CAST(:pinsJson AS jsonb), CAST(:localRequirementsJson AS jsonb), CAST(:impactFactsJson AS jsonb),
                :sourceOperationId, :sourceStepId, NOW()
            )
            """.trimIndent(),
            params,
        )
    }

    /** Projects all staged versions in [workspaceId] into [OverlayPinEntry] records for [LayeredPromotionPinView]. */
    fun toOverlayPinEntries(workspaceId: UUID): List<OverlayPinEntry> {
        val scope = OwnerScope.Workspace(workspaceId)
        return listByWorkspace(workspaceId).map { row ->
            OverlayPinEntry(
                family = row.family,
                key = ScopedObjectKey(scope, row.canonicalIdentity),
                lookupKey = row.logicalName,
                version = row.version,
                bodyHash = row.bodyHash,
                visibility = ReleaseVisibility.STAGED,
            )
        }
    }

    private fun mapRow(
        rs: ResultSet,
        @Suppress("UNUSED_PARAMETER") rowNum: Int,
    ): StagedVersionRecord =
        StagedVersionRecord(
            workspaceId = rs.getObject("workspace_id", UUID::class.java),
            family = FamilyKey(rs.getString("family")),
            canonicalIdentity = LogicalObjectKey.decode(rs.getString("canonical_identity")),
            logicalName = rs.getString("logical_name"),
            displayName = rs.getString("display_name"),
            version = rs.getInt("version"),
            portableBytes = rs.getBytes("portable_bytes"),
            bodyHash = rs.getString("body_hash"),
            formatVersion = rs.getInt("format_version"),
            pinsJson = rs.getString("pins_json"),
            localRequirementsJson = rs.getString("local_requirements_json"),
            impactFactsJson = rs.getString("impact_facts_json"),
            sourceOperationId = rs.getObject("source_operation_id", UUID::class.java),
            sourceStepId = rs.getInt("source_step_id"),
            stagedAt = rs.getTimestamp("staged_at").toInstant(),
        )

    private companion object {
        const val SELECT_COLUMNS =
            "SELECT workspace_id, family, canonical_identity, logical_name, display_name, version, " +
                "portable_bytes, body_hash, format_version, " +
                "pins_json::text AS pins_json, local_requirements_json::text AS local_requirements_json, " +
                "impact_facts_json::text AS impact_facts_json, source_operation_id, source_step_id, staged_at"
    }
}
