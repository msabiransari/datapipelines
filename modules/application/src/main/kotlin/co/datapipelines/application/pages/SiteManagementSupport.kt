package co.datapipelines.application.pages

import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.SiteNames
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

internal data class ValidatedGrant(
    val bindingId: UUID?,
    val sourcesJson: String,
    val internalSources: Map<String, UUID>,
    val shapeId: UUID,
    val shapeVersion: Int,
    val fieldsJson: String,
    val pipelinePinJson: String?,
    val predicateJson: String,
    val audience: String,
    val enabled: Boolean,
)

internal data class ExistingGrant(
    val bindingId: UUID?,
    val internalSources: Map<String, UUID>,
    val shapeId: UUID,
    val shapeVersion: Int,
    val fieldsJson: String,
    val pipelinePinJson: String?,
    val predicateJson: String,
    val audience: String,
    val enabled: Boolean,
) {
    fun matches(other: ValidatedGrant): Boolean =
        bindingId == other.bindingId &&
            internalSources == other.internalSources &&
            shapeId == other.shapeId &&
            shapeVersion == other.shapeVersion &&
            SiteManagementSupport.jsonEquals(fieldsJson, other.fieldsJson) &&
            SiteManagementSupport.jsonEquals(pipelinePinJson, other.pipelinePinJson) &&
            SiteManagementSupport.jsonEquals(predicateJson, other.predicateJson) &&
            audience == other.audience &&
            enabled == other.enabled
}

internal data class LockedSiteState(
    val revision: Long,
    val enabled: Boolean,
    val policiesJson: String,
    val brandingJson: String,
)

@Suppress("TooManyFunctions")
internal object SiteManagementSupport {
    private val JSON = ObjectMapper()
    private val DATASOURCE_NAME = Regex("^[a-z0-9_-]{1,63}$")

    fun jsonEquals(
        a: String?,
        b: String?,
    ): Boolean = runCatching { a?.let(JSON::readTree) == b?.let(JSON::readTree) }.getOrElse { a == b }

    fun writeJson(value: Any): String = JSON.writeValueAsString(value)

    @Suppress("LongParameterList")
    fun validateGrantInput(
        db: Connection,
        graphAdmission: PagesGraphAdmission,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        input: SiteGrantInput,
    ): ValidatedGrant {
        val distinctFields = validateCommonGrantFields(input)
        val (shapeId, shapeVersion, publicFields) = loadReleasedShapePublicFields(db, workspaceId, input.shape)
        if (!distinctFields.all { it in publicFields }) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_INVALID_REQUEST,
                "Grant fields must be declared public fields on the pinned shape",
            )
        }
        val isRecord = input.storeBindingId != null || input.predicate == "published_records"
        return if (isRecord) {
            validateRecordGrant(db, workspaceId, siteId, grantId, input, shapeId, shapeVersion, distinctFields)
        } else {
            validatePipelineGrant(db, graphAdmission, workspaceId, siteId, grantId, input, shapeId, shapeVersion, distinctFields)
        }
    }

    private fun validateCommonGrantFields(input: SiteGrantInput): List<String> {
        if (input.audience != "public") {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Grant audience must be 'public'")
        }
        val distinctFields = input.fields.distinct()
        if (distinctFields.size != input.fields.size || distinctFields.isEmpty()) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Grant fields must be non-empty distinct public field IDs")
        }
        return distinctFields
    }

    @Suppress("LongParameterList")
    private fun validateRecordGrant(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        input: SiteGrantInput,
        shapeId: UUID,
        shapeVersion: Int,
        fields: List<String>,
    ): ValidatedGrant {
        val syntaxError =
            when {
                input.predicate != "published_records" || input.datasources != null -> {
                    "Record grant requires predicate 'published_records'"
                }

                !SiteNames.valid(input.source) -> {
                    "Invalid record type '${input.source}'"
                }

                else -> {
                    null
                }
            }
        if (syntaxError != null) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, syntaxError)
        }
        val siteBindingId =
            db.prepareStatement("SELECT binding_id FROM sites WHERE workspace_id = ? AND id = ?").use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { rs -> if (rs.next()) rs.getObject("binding_id", UUID::class.java) else null }
            }
        val submittedBinding = input.storeBindingId
        if (submittedBinding == null || siteBindingId == null || submittedBinding != siteBindingId) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Record grant requires the site's verified store binding")
        }
        val predicateJson = JSON.writeValueAsString(mapOf("predicate" to "published_records", "record_type" to input.source))
        checkNoDuplicateGrant(db, workspaceId, siteId, grantId, null, submittedBinding, shapeId, shapeVersion, predicateJson)
        return ValidatedGrant(
            bindingId = submittedBinding,
            sourcesJson = JSON.writeValueAsString(mapOf("type" to input.source)),
            internalSources = emptyMap(),
            shapeId = shapeId,
            shapeVersion = shapeVersion,
            fieldsJson = JSON.writeValueAsString(fields),
            pipelinePinJson = null,
            predicateJson = predicateJson,
            audience = input.audience,
            enabled = input.enabled,
        )
    }

    @Suppress("LongParameterList")
    private fun validatePipelineGrant(
        db: Connection,
        graphAdmission: PagesGraphAdmission,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        input: SiteGrantInput,
        shapeId: UUID,
        shapeVersion: Int,
        fields: List<String>,
    ): ValidatedGrant {
        val dsNames = validatePipelineGrantShape(input)
        val (pipeName, pipeVer) = parsePinRef(input.source)
        val admitted = resolveAdmissiblePipelineGraph(db, graphAdmission, workspaceId, pipeName, pipeVer)
        val actualSources = admitted.transitiveSources()
        if (actualSources.map { it.name }.sorted() != dsNames) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_CONFLICT,
                "Submitted datasources do not match the pipeline graph's persistent sources",
            )
        }
        val internalMap = actualSources.sortedBy { it.name }.associate { it.name to it.incarnationId }
        val pinJson = JSON.writeValueAsString(mapOf("family" to "pipeline", "name" to pipeName, "version" to pipeVer))
        val predicateJson = JSON.writeValueAsString("all")
        checkNoDuplicateGrant(db, workspaceId, siteId, grantId, pinJson, null, shapeId, shapeVersion, predicateJson)
        return ValidatedGrant(
            bindingId = null,
            sourcesJson = JSON.writeValueAsString(internalMap.mapValues { it.value.toString() }),
            internalSources = internalMap,
            shapeId = shapeId,
            shapeVersion = shapeVersion,
            fieldsJson = JSON.writeValueAsString(fields),
            pipelinePinJson = pinJson,
            predicateJson = predicateJson,
            audience = input.audience,
            enabled = input.enabled,
        )
    }

    private fun validatePipelineGrantShape(input: SiteGrantInput): List<String> {
        val dsNames = input.datasources
        val reason =
            when {
                input.predicate != "all" || input.storeBindingId != null -> {
                    "Pipeline grant requires predicate 'all'"
                }

                dsNames == null -> {
                    "Pipeline grant requires datasources"
                }

                dsNames != dsNames.distinct().sorted() || dsNames.any { !DATASOURCE_NAME.matches(it) } -> {
                    "datasources must be sorted unique datasource names"
                }

                else -> {
                    null
                }
            }
        if (reason != null) throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, reason)
        return checkNotNull(dsNames)
    }

    private fun resolveAdmissiblePipelineGraph(
        db: Connection,
        graphAdmission: PagesGraphAdmission,
        workspaceId: UUID,
        pipeName: String,
        pipeVer: Int,
    ): AdmittedPagesGraph {
        val digest =
            db
                .prepareStatement(
                    """
                    SELECT pv.body_hash
                      FROM pipelines p
                      JOIN pipeline_versions pv ON pv.pipeline_id = p.id AND pv.version = ?
                     WHERE p.workspace_id = ? AND p.name = ? AND pv.status = 'RELEASED'
                    """.trimIndent(),
                ).use { st ->
                    st.setInt(1, pipeVer)
                    st.setObject(2, workspaceId)
                    st.setString(PARAM_PIPE_NAME, pipeName)
                    st.executeQuery().use { rs -> if (rs.next()) rs.getString("body_hash").orEmpty() else "" }
                }
        return when (
            val res =
                graphAdmission.resolveGraph(
                    workspaceId,
                    DesignPin("pipeline", pipeName, pipeVer, released = true, digest = digest),
                    requireReleased = true,
                )
        ) {
            is GraphAdmissionResult.Admitted -> {
                res.graph
            }

            GraphAdmissionResult.ProviderUnavailable -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Pipeline source metadata unavailable")
            }

            is GraphAdmissionResult.AuthorityLost, is GraphAdmissionResult.Rejected -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Pipeline graph is not admissible for exposure grant")
            }
        }
    }

    @Suppress("LongParameterList")
    private fun checkNoDuplicateGrant(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        pipelinePinJson: String?,
        bindingId: UUID?,
        shapeId: UUID,
        shapeVersion: Int,
        predicateJson: String,
    ) {
        val sql =
            """
            SELECT 1 FROM site_exposure_grants
             WHERE workspace_id = ? AND site_id = ? AND grant_id <> ?
               AND shape_id = ? AND shape_version = ?
               AND predicate_json = ?::jsonb
               AND binding_id IS NOT DISTINCT FROM ?
               AND pipeline_pin_json IS NOT DISTINCT FROM ?::jsonb
             LIMIT 1
            """.trimIndent()
        val duplicate =
            db.prepareStatement(sql).use { st ->
                var i = 1
                st.setObject(i++, workspaceId)
                st.setObject(i++, siteId)
                st.setObject(i++, grantId)
                st.setObject(i++, shapeId)
                st.setInt(i++, shapeVersion)
                st.setString(i++, predicateJson)
                st.setObject(i++, bindingId)
                st.setString(i, pipelinePinJson)
                st.executeQuery().use { it.next() }
            }
        if (duplicate) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Duplicate exposure grant for this binding already exists")
        }
    }

    @Suppress("LongParameterList")
    fun upsertGrant(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
        grant: ValidatedGrant,
        revision: Long,
    ) {
        val sql =
            """
            INSERT INTO site_exposure_grants(
                workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version,
                fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision
            )
            VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?)
            ON CONFLICT (site_id, grant_id) DO UPDATE SET
                sources_json = EXCLUDED.sources_json,
                binding_id = EXCLUDED.binding_id,
                shape_id = EXCLUDED.shape_id,
                shape_version = EXCLUDED.shape_version,
                fields_json = EXCLUDED.fields_json,
                pipeline_pin_json = EXCLUDED.pipeline_pin_json,
                predicate_json = EXCLUDED.predicate_json,
                audience = EXCLUDED.audience,
                enabled = EXCLUDED.enabled,
                revision = EXCLUDED.revision
            """.trimIndent()
        db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setObject(i++, siteId)
            st.setObject(i++, grantId)
            st.setString(i++, grant.sourcesJson)
            st.setObject(i++, grant.bindingId)
            st.setObject(i++, grant.shapeId)
            st.setInt(i++, grant.shapeVersion)
            st.setString(i++, grant.fieldsJson)
            st.setString(i++, grant.pipelinePinJson)
            st.setString(i++, grant.predicateJson)
            st.setString(i++, grant.audience)
            st.setBoolean(i++, grant.enabled)
            st.setLong(i, revision)
            st.executeUpdate()
        }
    }

    fun readExistingGrant(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        grantId: UUID,
    ): ExistingGrant? {
        val sql =
            """
            SELECT binding_id, sources_json::text AS sources_text, shape_id, shape_version,
                   fields_json::text AS fields_text, pipeline_pin_json::text AS pin_text,
                   predicate_json::text AS predicate_text, audience, enabled
              FROM site_exposure_grants
             WHERE workspace_id = ? AND site_id = ? AND grant_id = ?
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setObject(i++, workspaceId)
            st.setObject(i++, siteId)
            st.setObject(i, grantId)
            st.executeQuery().use { rs ->
                if (!rs.next()) {
                    null
                } else {
                    ExistingGrant(
                        bindingId = rs.getObject("binding_id", UUID::class.java),
                        internalSources = parseSourcesMap(rs.getString("sources_text")),
                        shapeId = rs.getObject("shape_id", UUID::class.java),
                        shapeVersion = rs.getInt("shape_version"),
                        fieldsJson = rs.getString("fields_text"),
                        pipelinePinJson = rs.getString("pin_text"),
                        predicateJson = rs.getString("predicate_text"),
                        audience = rs.getString("audience"),
                        enabled = rs.getBoolean("enabled"),
                    )
                }
            }
        }
    }

    fun sourcesStillCurrent(
        datasourceRegistry: DatasourceRegistry,
        workspaceId: UUID,
        sources: Map<String, UUID>,
    ): Boolean {
        val expected = sources.entries.mapTo(linkedSetOf()) { ExpectedDatasourceIncarnation(it.key, it.value) }
        return when (val res = datasourceRegistry.checkCertifiedSources(workspaceId, expected)) {
            ScopedCertificationBatchResult.RegisterUnavailable -> {
                false
            }

            is ScopedCertificationBatchResult.Resolved -> {
                expected.all { res.statuses[it] != ScopedCertificationStatus.SOURCE_STALE }
            }
        }
    }

    private fun loadReleasedShapePublicFields(
        db: Connection,
        workspaceId: UUID,
        shapeRef: String,
    ): Triple<UUID, Int, Set<String>> {
        val (name, version) = parsePinRef(shapeRef)
        val sql =
            """
            SELECT s.id, v.body_json::text AS body_text
              FROM shapes s
              JOIN shape_versions v ON v.workspace_id = s.workspace_id AND v.object_id = s.id AND v.version = ?
             WHERE s.workspace_id = ? AND s.name = ? AND v.status = 'RELEASED'
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            var i = 1
            st.setInt(i++, version)
            st.setObject(i++, workspaceId)
            st.setString(i, name)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Released shape '$shapeRef' not found")
                val id = rs.getObject("id", UUID::class.java)
                val body = JSON.readTree(rs.getString("body_text"))
                val projPublic =
                    body
                        .path("projections")
                        .path("public")
                        .takeIf { it.isArray }
                        ?.mapNotNull { it.takeIf { n -> n.isTextual }?.asText() }
                        ?.toSet()
                        .orEmpty()
                val legacyFields =
                    body
                        .get("fields")
                        ?.filter { it.get("visibility")?.asText() == "public" }
                        ?.mapNotNull { it.get("id")?.asText() }
                        ?.toSet()
                        .orEmpty()
                val fields = if (projPublic.isNotEmpty()) projPublic else legacyFields
                Triple(id, version, fields)
            }
        }
    }

    fun resolveReleasedShapePin(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        shapeRef: String,
    ): RecordShapePin {
        val (name, version) = parsePinRef(shapeRef)
        return checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val sql =
                        """
                        SELECT s.id, v.body_hash
                          FROM shapes s
                          JOIN shape_versions v ON v.workspace_id = s.workspace_id AND v.object_id = s.id AND v.version = ?
                         WHERE s.workspace_id = ? AND s.name = ? AND v.status = 'RELEASED'
                        """.trimIndent()
                    db.prepareStatement(sql).use { st ->
                        var i = 1
                        st.setInt(i++, version)
                        st.setObject(i++, workspaceId)
                        st.setString(i, name)
                        st.executeQuery().use { rs ->
                            if (!rs.next()) {
                                throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Released shape '$shapeRef' not found")
                            }
                            RecordShapePin(rs.getObject("id", UUID::class.java), version, name, rs.getString("body_hash"))
                        }
                    }
                },
            ),
        )
    }

    fun parsePinRef(ref: String): Pair<String, Int> {
        val at = ref.lastIndexOf('@')
        if (at <= 0 || at >= ref.lastIndex) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid versioned pin '$ref'")
        }
        val name = ref.substring(0, at)
        val ver =
            ref.substring(at + 1).toIntOrNull()?.takeIf { it > 0 }
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid version in pin '$ref'")
        return name to ver
    }

    fun requireSiteForUpdate(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ): LockedSiteState {
        val sql =
            """
            SELECT revision, enabled,
                   policies_json::text AS policies_text,
                   branding_json::text AS branding_text
              FROM sites
             WHERE workspace_id = ? AND id = ?
             FOR UPDATE
            """.trimIndent()
        return db.prepareStatement(sql).use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                val rev = rs.getLong("revision")
                if (rev != expectedRevision) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
                LockedSiteState(rev, rs.getBoolean("enabled"), rs.getString("policies_text"), rs.getString("branding_text"))
            }
        }
    }

    fun bumpSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ): Long {
        val next = expectedRevision + 1L
        db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            var i = 1
            st.setLong(i++, next)
            st.setObject(i++, workspaceId)
            st.setObject(i, siteId)
            check(st.executeUpdate() == 1)
        }
        return next
    }

    fun readSiteOrigin(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
    ): String? =
        db.prepareStatement("SELECT authority FROM site_origins WHERE workspace_id = ? AND site_id = ? LIMIT 1").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs -> if (rs.next()) rs.getString("authority") else null }
        }

    fun checkOriginNotOwnedElsewhere(
        db: Connection,
        siteId: UUID,
        authority: String,
    ) {
        val conflict =
            db.prepareStatement("SELECT 1 FROM site_origins WHERE authority = ? AND site_id <> ?").use { st ->
                st.setString(1, authority)
                st.setObject(2, siteId)
                st.executeQuery().use { it.next() }
            }
        if (conflict) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Origin is already bound to another site")
    }

    fun checkSkeletonAvailable(
        db: Connection,
        siteId: UUID,
        pageId: UUID,
        skeleton: String,
    ) {
        val taken =
            db.prepareStatement("SELECT 1 FROM site_routes WHERE site_id = ? AND skeleton = ? AND active AND page_id <> ?").use { st ->
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, skeleton)
                st.setObject(i, pageId)
                st.executeQuery().use { it.next() }
            }
        if (taken) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Route skeleton already active on site")
    }

    fun requireExposedVersionMatch(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
    ) {
        val exists =
            db
                .prepareStatement(
                    "SELECT 1 FROM site_routes WHERE workspace_id = ? AND site_id = ? AND page_id = ? AND exposed_version = ?",
                ).use { st ->
                    var i = 1
                    st.setObject(i++, workspaceId)
                    st.setObject(i++, siteId)
                    st.setObject(i++, pageId)
                    st.setInt(i, version)
                    st.executeQuery().use { it.next() }
                }
        if (!exists) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Exposed page route not found")
    }

    fun normalizeOriginAuthority(raw: String): String {
        val parsed =
            try {
                NormalizedOrigin.parse(raw.trim())
            } catch (_: IllegalArgumentException) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid site origin")
            }
        return parsed.authority
    }

    @Suppress("UNCHECKED_CAST")
    fun parseMutableMap(raw: String): Map<String, Any?> =
        runCatching { JSON.readValue(raw, Map::class.java) as? Map<String, Any?> }.getOrNull().orEmpty()

    private const val PARAM_PIPE_NAME = 3

    private fun parseSourcesMap(raw: String?): Map<String, UUID> {
        if (raw.isNullOrBlank()) return emptyMap()
        val node = runCatching { JSON.readTree(raw) }.getOrNull() ?: return emptyMap()
        val out = linkedMapOf<String, UUID>()
        if (node.isObject) {
            for ((k, v) in node.properties()) {
                val uuid = v.takeIf { it.isTextual }?.asText()?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                if (uuid != null) out[k] = uuid
            }
        }
        return out
    }
}
