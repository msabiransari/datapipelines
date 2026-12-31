package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PipelineBindingDescriptor
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.RecordBindingDescriptor
import co.datapipelines.pages.WorkingEditorMappingLookup
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.sql.Timestamp
import java.time.Instant
import java.util.UUID

/**
 * Primary-PostgreSQL verification helpers for [SessionLivePreviewAuthorizationPort]:
 * keyless actor `auth.logout` cutoff, logical site match, current pipeline/record `site_exposure_grants`
 * identity and datasource incarnations, and active `(site, type)` `site_editor_shapes` projection checks
 * (#1354-r2.1, #1354-r2.2).
 */
@Suppress("TooManyFunctions")
internal object SessionPreviewGrantVerifier {
    private val MAPPER = ObjectMapper()
    private val DEFAULT_PRESENTATION = PagesPresentations.productionDefault(null)

    /**
     * Returns `true` iff any keyless actor `auth.logout` row exists at or after `Instant.ofEpochSecond(sessionAuthAtSec)`.
     * Never clears on a subsequent `auth.login.success` (#1354-r2.1, B 464, 476–484, 533).
     */
    fun hasKeylessLogoutAtOrAfter(
        jdbc: JdbcOperations,
        actorId: UUID,
        sessionAuthAtSec: Long,
    ): Boolean =
        jdbc.execute(
            ConnectionCallback { db ->
                val sql =
                    """
                    SELECT 1 FROM audit_log
                     WHERE user_id = ? AND key_id IS NULL AND event = 'auth.logout' AND timestamp >= ?
                     LIMIT 1
                    """.trimIndent()
                db.prepareStatement(sql).use { st ->
                    st.setObject(1, actorId)
                    st.setTimestamp(2, Timestamp.from(Instant.ofEpochSecond(sessionAuthAtSec)))
                    st.executeQuery().use { it.next() }
                }
            },
        ) == true

    fun siteMatchesLogicalName(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        logicalSiteName: String,
    ): Boolean =
        jdbc.execute(
            ConnectionCallback { db ->
                val sql =
                    """
                    SELECT 1 FROM sites s
                      JOIN workspaces w ON w.id = s.workspace_id
                     WHERE s.workspace_id = ? AND s.id = ? AND s.name = ?
                       AND NOT w.is_deleted AND w.deactivated_at IS NULL
                    """.trimIndent()
                db.prepareStatement(sql).use { st ->
                    var i = 1
                    st.setObject(i++, workspaceId)
                    st.setObject(i++, siteId)
                    st.setString(i, logicalSiteName)
                    st.executeQuery().use { it.next() }
                }
            },
        ) == true

    @Suppress("LongParameterList")
    fun verifyCompiledScopeGrants(
        jdbc: JdbcOperations,
        datasourceRegistry: DatasourceRegistry?,
        graphAdmission: PagesGraphAdmission?,
        editorMappingLookup: WorkingEditorMappingLookup,
        workspaceId: UUID,
        siteId: UUID,
        recordsMode: PreviewRecordsMode,
        scope: PreviewCompiledScope,
    ): Boolean {
        if (!siteMatchesLogicalName(jdbc, workspaceId, siteId, scope.logicalSiteName)) return false
        if (scope.pipelineBindings.isNotEmpty() &&
            !verifyPipelineBindings(jdbc, datasourceRegistry, graphAdmission, workspaceId, siteId, scope.pipelineBindings)
        ) {
            return false
        }
        if (scope.recordBindings.isNotEmpty() &&
            !verifyRecordBindings(jdbc, editorMappingLookup, workspaceId, siteId, recordsMode, scope.recordBindings)
        ) {
            return false
        }
        return true
    }

    fun verifyNamedPipelineGrants(
        jdbc: JdbcOperations,
        datasourceRegistry: DatasourceRegistry?,
        workspaceId: UUID,
        siteId: UUID,
        requiredSources: Set<String>,
    ): Boolean {
        if (requiredSources.isEmpty()) return true
        val grants = loadPipelineGrants(jdbc, workspaceId, siteId)
        return requiredSources.all { ref ->
            val matching = grants.filter { it.matchesRef(ref) }
            matching.any { grant -> sourcesAreCurrent(datasourceRegistry, workspaceId, grant.sources) }
        }
    }

    @Suppress("LongParameterList")
    fun verifyWorkingPreviewScope(
        jdbc: JdbcOperations,
        editorMappingLookup: WorkingEditorMappingLookup,
        workspaceId: UUID,
        siteId: UUID,
        scope: WorkingPreviewScope,
    ): Boolean {
        if (!editorMappingLookup.hasActiveMapping(workspaceId, siteId, scope.recordType)) return false
        return jdbc.execute(
            ConnectionCallback { db ->
                val siteBindingId = loadSiteBindingId(db, workspaceId, siteId) ?: return@ConnectionCallback false
                val grants = loadRecordGrants(db, workspaceId, siteId)
                grants.any { g ->
                    g.bindingId == siteBindingId &&
                        g.recordType == scope.recordType &&
                        g.shapeId == scope.shapePin.shapeId &&
                        g.shapeVersion == scope.shapePin.shapeVersion &&
                        g.audience == "public" &&
                        g.predicate == "published_records" &&
                        scope.fields.all { it in g.fields }
                }
            },
        ) == true
    }

    @Suppress("LongParameterList")
    private fun verifyPipelineBindings(
        jdbc: JdbcOperations,
        datasourceRegistry: DatasourceRegistry?,
        graphAdmission: PagesGraphAdmission?,
        workspaceId: UUID,
        siteId: UUID,
        bindings: List<PipelineBindingDescriptor>,
    ): Boolean {
        val grants = loadPipelineGrants(jdbc, workspaceId, siteId)
        return bindings.all { binding ->
            val ref = "${binding.pipelinePin.name}@${binding.pipelinePin.version}"
            val requiredFields = binding.publicFields.map { it.id }
            val matching =
                grants.filter { g ->
                    g.matchesRef(ref) &&
                        g.audience == "public" &&
                        g.shapeName == binding.shapePin.name &&
                        g.shapeVersion == binding.shapePin.version &&
                        requiredFields.all { it in g.fields }
                }
            matching.any { grant ->
                pipelineGrantCurrent(datasourceRegistry, graphAdmission, workspaceId, binding.pipelinePin, grant.sources)
            }
        }
    }

    private fun pipelineGrantCurrent(
        datasourceRegistry: DatasourceRegistry?,
        graphAdmission: PagesGraphAdmission?,
        workspaceId: UUID,
        pipelinePin: DesignPin,
        grantSources: Map<String, UUID>,
    ): Boolean {
        if (!sourcesAreCurrent(datasourceRegistry, workspaceId, grantSources)) return false
        if (graphAdmission == null) return true
        val resolved =
            graphAdmission.resolveGraph(workspaceId, pipelinePin, requireReleased = false)
                as? GraphAdmissionResult.Admitted ?: return false
        val actual = resolved.graph.transitiveSources().associate { it.name to it.incarnationId }
        return actual == grantSources
    }

    private fun sourcesAreCurrent(
        datasourceRegistry: DatasourceRegistry?,
        workspaceId: UUID,
        sources: Map<String, UUID>,
    ): Boolean {
        if (sources.isEmpty() || datasourceRegistry == null) return true
        return SiteManagementSupport.sourcesStillCurrent(datasourceRegistry, workspaceId, sources)
    }

    @Suppress("LongParameterList")
    private fun verifyRecordBindings(
        jdbc: JdbcOperations,
        editorMappingLookup: WorkingEditorMappingLookup,
        workspaceId: UUID,
        siteId: UUID,
        recordsMode: PreviewRecordsMode,
        bindings: List<RecordBindingDescriptor>,
    ): Boolean {
        if (recordsMode == PreviewRecordsMode.WORKING &&
            bindings.any { !editorMappingLookup.hasActiveMapping(workspaceId, siteId, it.recordType) }
        ) {
            return false
        }
        return jdbc.execute(
            ConnectionCallback { db ->
                val siteBindingId = loadSiteBindingId(db, workspaceId, siteId) ?: return@ConnectionCallback false
                val grants = loadRecordGrants(db, workspaceId, siteId)
                val meta = EditorialMetadataQueries(jdbc, DEFAULT_PRESENTATION)
                bindings.all { binding ->
                    val requiredFields = binding.publicFields.map { it.id }
                    val grantOk =
                        grants.any { g ->
                            g.bindingId == siteBindingId &&
                                g.recordType == binding.recordType &&
                                g.shapeName == binding.shapePin.name &&
                                g.shapeVersion == binding.shapePin.version &&
                                g.audience == "public" &&
                                g.predicate == "published_records" &&
                                requiredFields.all { it in g.fields }
                        }
                    if (!grantOk) return@all false
                    if (recordsMode != PreviewRecordsMode.WORKING) return@all true
                    verifyWorkingShapeCompatibility(db, meta, workspaceId, siteId, binding, requiredFields)
                }
            },
        ) == true
    }

    @Suppress("LongParameterList")
    private fun verifyWorkingShapeCompatibility(
        db: Connection,
        meta: EditorialMetadataQueries,
        workspaceId: UUID,
        siteId: UUID,
        binding: RecordBindingDescriptor,
        requiredFields: List<String>,
    ): Boolean {
        val activeShape = meta.loadActiveEditorShape(db, workspaceId, siteId, binding.recordType) ?: return true
        val targetShape =
            runCatching {
                val shapeId = loadShapeId(db, workspaceId, binding.shapePin.name) ?: return false
                meta.loadShape(db, workspaceId, shapeId, binding.shapePin.version)
            }.getOrNull() ?: return false
        return EditorialValidation.isWorkingPreviewCompatible(activeShape, targetShape, requiredFields)
    }

    private data class PipelineGrantRow(
        val pinRef: String?,
        val shapeName: String,
        val shapeVersion: Int,
        val fields: Set<String>,
        val sources: Map<String, UUID>,
        val audience: String,
    ) {
        fun matchesRef(ref: String): Boolean = pinRef != null && pinRef == ref
    }

    private data class RecordGrantRow(
        val bindingId: UUID,
        val recordType: String?,
        val shapeId: UUID,
        val shapeName: String,
        val shapeVersion: Int,
        val fields: Set<String>,
        val predicate: String?,
        val audience: String,
    )

    private fun loadPipelineGrants(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
    ): List<PipelineGrantRow> =
        jdbc
            .execute(
                ConnectionCallback { db ->
                    val sql =
                        """
                        SELECT g.pipeline_pin_json::text AS pin_text, s.name AS shape_name, g.shape_version,
                               g.fields_json::text AS fields_text, g.sources_json::text AS sources_text, g.audience
                          FROM site_exposure_grants g
                          JOIN shapes s ON s.workspace_id = g.workspace_id AND s.id = g.shape_id
                         WHERE g.workspace_id = ? AND g.site_id = ? AND g.enabled = true AND g.binding_id IS NULL
                        """.trimIndent()
                    db.prepareStatement(sql).use { st ->
                        st.setObject(1, workspaceId)
                        st.setObject(2, siteId)
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    add(
                                        PipelineGrantRow(
                                            pinRef = parsePipelinePinRef(rs.getString("pin_text")),
                                            shapeName = rs.getString("shape_name"),
                                            shapeVersion = rs.getInt("shape_version"),
                                            fields = parseStringSet(rs.getString("fields_text")),
                                            sources = parseSourcesMap(rs.getString("sources_text")),
                                            audience = rs.getString("audience"),
                                        ),
                                    )
                                }
                            }
                        }
                    }
                },
            ).orEmpty()

    private fun loadRecordGrants(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): List<RecordGrantRow> {
        val sql =
            """
            SELECT g.binding_id, g.sources_json::text AS sources_text, g.predicate_json::text AS predicate_text,
                   g.shape_id, s.name AS shape_name, g.shape_version, g.fields_json::text AS fields_text, g.audience
              FROM site_exposure_grants g
              JOIN shapes s ON s.workspace_id = g.workspace_id AND s.id = g.shape_id
             WHERE g.workspace_id = ? AND g.site_id = ? AND g.enabled = true AND g.binding_id IS NOT NULL
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) {
                        val sourcesText = rs.getString("sources_text")
                        val predicateText = rs.getString("predicate_text")
                        add(
                            RecordGrantRow(
                                bindingId = rs.getObject("binding_id", UUID::class.java),
                                recordType = parseRecordType(sourcesText, predicateText),
                                shapeId = rs.getObject("shape_id", UUID::class.java),
                                shapeName = rs.getString("shape_name"),
                                shapeVersion = rs.getInt("shape_version"),
                                fields = parseStringSet(rs.getString("fields_text")),
                                predicate = parsePredicate(predicateText),
                                audience = rs.getString("audience"),
                            ),
                        )
                    }
                }
            }
        }
    }

    private fun loadSiteBindingId(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): UUID? =
        db.prepareStatement("SELECT binding_id FROM sites WHERE workspace_id = ? AND id = ?").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getObject("binding_id", UUID::class.java) else null }
        }

    private fun loadShapeId(
        db: Connection,
        workspaceId: UUID,
        shapeName: String,
    ): UUID? =
        db.prepareStatement("SELECT id FROM shapes WHERE workspace_id = ? AND name = ?").use { st ->
            st.setObject(1, workspaceId)
            st.setString(2, shapeName)
            st.executeQuery().use { rs -> if (rs.next()) rs.getObject(1, UUID::class.java) else null }
        }

    private fun parsePipelinePinRef(raw: String?): String? {
        val node = parseJson(raw) ?: return null
        return when {
            node.isTextual -> {
                node.asText().takeIf { it.isNotBlank() }
            }

            else -> {
                val name = node.get("name")?.takeIf { it.isTextual }?.asText() ?: return null
                val ver = node.get("version")?.takeIf { it.isInt }?.asInt()
                if (ver != null) "$name@$ver" else name
            }
        }
    }

    private fun parseRecordType(
        sourcesRaw: String?,
        predicateRaw: String?,
    ): String? {
        val src = parseJson(sourcesRaw)
        val fromSources =
            when {
                src == null -> null
                src.isTextual -> src.asText().takeIf { it.isNotBlank() }
                src.isObject -> (src.get("type") ?: src.get("source"))?.takeIf { it.isTextual }?.asText()
                else -> null
            }
        if (!fromSources.isNullOrBlank()) return fromSources
        val pred = parseJson(predicateRaw)
        return pred?.get("record_type")?.takeIf { it.isTextual }?.asText()
    }

    private fun parsePredicate(raw: String?): String? {
        val node = parseJson(raw) ?: return null
        return when {
            node.isTextual -> node.asText()
            node.isObject -> node.get("predicate")?.takeIf { it.isTextual }?.asText()
            else -> null
        }
    }

    private fun parseStringSet(raw: String?): Set<String> {
        val node = parseJson(raw) ?: return emptySet()
        return if (node.isArray) node.mapNotNull { if (it.isTextual) it.asText() else null }.toSet() else emptySet()
    }

    private fun parseSourcesMap(raw: String?): Map<String, UUID> {
        val node = parseJson(raw) ?: return emptyMap()
        val out = linkedMapOf<String, UUID>()
        if (node.isObject) {
            for ((k, v) in node.properties()) {
                val uuid = v.takeIf { it.isTextual }?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (uuid != null) out[k] = uuid
            }
        } else if (node.isArray) {
            for (item in node) {
                val name = (item.get("name") ?: item.get("datasource"))?.takeIf { it.isTextual }?.asText()
                val inc =
                    item
                        .get("incarnation_id")
                        ?.takeIf { it.isTextual }
                        ?.asText()
                        ?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (!name.isNullOrBlank() && inc != null) out[name] = inc
            }
        }
        return out
    }

    private fun parseJson(raw: String?): JsonNode? =
        raw?.takeIf { it.isNotBlank() }?.let { runCatching { MAPPER.readTree(it) }.getOrNull() }
}
