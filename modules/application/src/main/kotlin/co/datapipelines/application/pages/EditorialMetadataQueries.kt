package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignAdmission
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExposedReaderRequirement
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.PublicRecordGrant
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

/** Short metadata-database reads shared by [EditorShapeMappingService] and [EditorialRecordService]. */
internal class EditorialMetadataQueries(
    private val jdbc: JdbcOperations,
    private val presentation: PagesPresentation,
) {
    data class SiteInfo(
        val id: UUID,
        val workspaceId: UUID,
        val enabled: Boolean,
        val revision: Long,
        val bindingId: UUID?,
    )

    fun readSite(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): SiteInfo? {
        if (!DesignInventory.active(db, workspaceId)) return null
        val sql = "SELECT id, workspace_id, enabled, revision, binding_id FROM sites WHERE workspace_id = ? AND id = ?"
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) return null
                SiteInfo(
                    id = rs.getObject("id", UUID::class.java),
                    workspaceId = rs.getObject("workspace_id", UUID::class.java),
                    enabled = rs.getBoolean("enabled"),
                    revision = rs.getLong("revision"),
                    bindingId = rs.getObject("binding_id", UUID::class.java),
                )
            }
        }
    }

    fun readSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): Long =
        readSite(db, workspaceId, siteId)?.revision
            ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")

    fun lockSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): Long =
        db.prepareStatement("SELECT revision FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                rs.getLong("revision")
            }
        }

    fun readEditorShapePin(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): Pair<UUID, Int>? {
        val sql = "SELECT shape_id, shape_version FROM site_editor_shapes WHERE workspace_id = ? AND site_id = ? AND editor_type = ?"
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setObject(i++, siteId)
            st.setString(i, recordType)
            st.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getObject("shape_id", UUID::class.java) to rs.getInt("shape_version")
            }
        }
    }

    fun loadActiveEditorShape(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): EditorialShape? {
        val (shapeId, version) = readEditorShapePin(db, workspaceId, siteId, recordType) ?: return null
        return loadShape(db, workspaceId, shapeId, version)
    }

    fun loadShape(
        db: Connection,
        workspaceId: UUID,
        shapeId: UUID,
        shapeVersion: Int,
    ): EditorialShape {
        val repo = PostgresDesignRepository(db, NoOpAdmission, authoring = true)
        val stored =
            repo.find(DesignAddress(workspaceId, DesignKind.SHAPE, shapeId), shapeVersion)
                ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Shape $shapeId@$shapeVersion not found")
        val pin = RecordShapePin(shapeId, stored.version, stored.head.name, stored.digest)
        return EditorialValidation.decodeShape(pin, stored.canonical, presentation)
    }

    /** Loads all stored shape versions of [workspaceId] in one short metadata read before any content call. */
    fun loadWorkspaceShapes(
        db: Connection,
        workspaceId: UUID,
    ): Map<Pair<UUID, Int>, EditorialShape> {
        val sql =
            """
            SELECT h.id, h.name, v.version, v.body_hash, v.body_json
              FROM shapes h
              JOIN shape_versions v ON h.workspace_id = v.workspace_id AND h.id = v.object_id
             WHERE h.workspace_id = ?
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.executeQuery().use { rs ->
                buildMap {
                    while (rs.next()) {
                        val id = rs.getObject("id", UUID::class.java)
                        val version = rs.getInt("version")
                        val pin = RecordShapePin(id, version, rs.getString("name"), rs.getString("body_hash"))
                        put(id to version, EditorialValidation.decodeShape(pin, rs.getBytes("body_json"), presentation))
                    }
                }
            }
        }
    }

    fun loadReleasedShape(
        db: Connection,
        workspaceId: UUID,
        shapeId: UUID,
        shapeVersion: Int,
    ): EditorialShape {
        val repo = PostgresDesignRepository(db, NoOpAdmission, authoring = true)
        val stored =
            repo.find(DesignAddress(workspaceId, DesignKind.SHAPE, shapeId), shapeVersion)
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, "Shape $shapeId@$shapeVersion not found")
        if (stored.status != DesignStatus.RELEASED) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, "Shape $shapeId@$shapeVersion is not released")
        }
        val pin = RecordShapePin(shapeId, stored.version, stored.head.name, stored.digest)
        return EditorialValidation.decodeShape(pin, stored.canonical, presentation)
    }

    /**
     * Resolves the authoritative [DesignStatus.RELEASED] shape for [pin], verifying exact `shapeId`,
     * `shapeVersion`, `shapeName`, and canonical `digest` before any binding read or preview.
     */
    fun loadReleasedShapeByPin(
        db: Connection,
        workspaceId: UUID,
        pin: RecordShapePin,
    ): EditorialShape {
        val authoritative = loadReleasedShape(db, workspaceId, pin.shapeId, pin.shapeVersion)
        if (authoritative.pin.shapeName != pin.shapeName || authoritative.pin.digest != pin.digest) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_BINDING_INVALID, "Submitted shape descriptor disagrees with released shape")
        }
        return authoritative
    }

    /** Resolves a wire `shape_version` string (`Name@version`) in [workspaceId] to its [RecordShapePin]. */
    fun resolveShapePinByRef(
        db: Connection,
        workspaceId: UUID,
        shapeRef: String,
    ): RecordShapePin {
        val match = shapeRefPattern.matchEntire(shapeRef)
        val version =
            match
                ?.groupValues
                ?.get(2)
                ?.toIntOrNull()
                ?.takeIf { it > 0 }
        if (match == null || version == null) {
            throw co.datapipelines.pages.EditorialValidationException(
                listOf(
                    co.datapipelines.pages.RecordIssue(
                        "shape_version",
                        PagesErrorCodes.CONTENT_INVALID_RECORD,
                        "shape_version must match Name@version",
                    ),
                ),
            )
        }
        val name = match.groupValues[1]
        val sql =
            """
            SELECT h.id, v.version, v.body_hash
              FROM shapes h
              JOIN shape_versions v ON h.workspace_id = v.workspace_id AND h.id = v.object_id
             WHERE h.workspace_id = ? AND h.name = ? AND v.version = ?
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setString(i++, name)
            st.setInt(i, version)
            st.executeQuery().use { rs ->
                if (!rs.next()) {
                    RecordShapePin(UUID(0L, 0L), version, name, "")
                } else {
                    RecordShapePin(rs.getObject("id", UUID::class.java), rs.getInt("version"), name, rs.getString("body_hash"))
                }
            }
        }
    }

    /** Loads all enabled record exposure grants for `(siteId, recordType)` as [ExposedReaderRequirement]s. */
    fun loadExposedReaders(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): List<ExposedReaderRequirement> =
        loadRecordGrants(db, workspaceId, siteId, recordType)
            .filter { it.enabled && it.predicate == PublicRecordGrant.PUBLISHED_PREDICATE }
            .map { grant -> ExposedReaderRequirement(grant.grantId, grant.shape, grant.fields) }

    /** Loads all record grants from `site_exposure_grants` matching `(workspaceId, siteId, recordType)`. */
    fun loadRecordGrants(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        recordType: String,
    ): List<PublicRecordGrant> {
        val sql =
            """
            SELECT grant_id, binding_id, shape_id, shape_version, fields_json::text,
                   sources_json::text, predicate_json::text, audience, enabled
              FROM site_exposure_grants
             WHERE workspace_id = ? AND site_id = ? AND binding_id IS NOT NULL
             ORDER BY grant_id
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val source = parseSourceType(rs.getString("sources_json"))
                        if (source != recordType) continue
                        val shapeId = rs.getObject("shape_id", UUID::class.java)
                        val shapeVersion = rs.getInt("shape_version")
                        val shape = loadShape(db, workspaceId, shapeId, shapeVersion)
                        add(
                            PublicRecordGrant(
                                grantId = rs.getObject("grant_id", UUID::class.java),
                                bindingId = rs.getObject("binding_id", UUID::class.java),
                                siteId = siteId,
                                recordType = recordType,
                                shape = shape,
                                fields = parseStringList(rs.getString("fields_json")),
                                predicate = parsePredicate(rs.getString("predicate_json")),
                                audience = rs.getString("audience"),
                                enabled = rs.getBoolean("enabled"),
                            ),
                        )
                    }
                }
            }
        }
    }

    fun isWorkspaceActive(
        db: Connection,
        workspaceId: UUID,
    ): Boolean = DesignInventory.active(db, workspaceId)

    /** Ensures the Spring JdbcOperations reference is reachable for direct read helpers. */
    fun jdbcOperations(): JdbcOperations = jdbc

    private fun parseStringList(json: String): List<String> = mapper.readValue(json, object : TypeReference<List<String>>() {})

    private fun parseSourceType(json: String): String? {
        val node = mapper.readTree(json)
        return when {
            node.isTextual -> node.asText()
            node.isObject && node.has("type") -> node.get("type").asText()
            node.isObject && node.has("source") -> node.get("source").asText()
            else -> null
        }
    }

    private fun parsePredicate(json: String): String {
        val node = mapper.readTree(json)
        return when {
            node.isTextual -> node.asText()
            node.isObject && node.has("predicate") -> node.get("predicate").asText()
            else -> ""
        }
    }

    private object NoOpAdmission : DesignAdmission {
        override fun save(
            address: DesignAddress,
            candidate: co.datapipelines.pages.CompileResult.Compiled,
        ) {
            // Read-only metadata lookup never mutates designs.
        }

        override fun change(
            version: co.datapipelines.pages.DesignVersion,
            operation: co.datapipelines.pages.DesignTransition,
            currentAfter: Int?,
        ) {
            // Read-only metadata lookup never mutates designs.
        }
    }

    private companion object {
        val mapper = ObjectMapper()
        val shapeRefPattern = Regex("^([A-Za-z][A-Za-z0-9_-]*)@([1-9][0-9]*)$")
    }
}
