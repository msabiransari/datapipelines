package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.PagesCursorCodec
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Summary row in `GET /sites`. */
data class SiteSummaryItem(
    val id: UUID,
    val name: String,
    val revision: Long,
    val enabled: Boolean,
    val origin: String?,
)

/** Paginated list result for `GET /sites`. */
data class SiteListPage(
    val items: List<SiteSummaryItem>,
    val nextCursor: String?,
)

/** Released workspace page eligible for first activation on a matching logical site (#1354-r2.8). */
data class UnexposedPageOption(
    val pageId: UUID,
    val name: String,
    val currentVersion: Int,
)

/** Outcome of reading `GET /sites/{site}` (ordinary ready status vs held recovery status vs compact receipt). */
sealed interface SiteStatusOutcome {
    data class Ready(
        val id: UUID,
        val name: String,
        val revision: Long,
        val enabled: Boolean,
        val origin: String?,
        val settings: Map<String, Any?>,
        val pages: List<Map<String, Any?>>,
        val diagnostics: Map<String, Any?>,
        val witnessRevision: Long?,
    ) : SiteStatusOutcome {
        fun toJsonMap(): Map<String, Any?> =
            mapOf(
                "id" to id.toString(),
                "name" to name,
                "revision" to revision,
                "enabled" to enabled,
                "origin" to origin,
                "settings" to settings,
                "pages" to pages,
                "diagnostics" to diagnostics,
                "witness_revision" to witnessRevision,
            )
    }

    data class HeldRecovery(
        val id: UUID,
        val name: String,
        val revision: Long,
        val holdGeneration: UUID?,
        val witnessRevision: Long?,
    ) : SiteStatusOutcome {
        fun toJsonMap(): Map<String, Any?> =
            mapOf(
                "id" to id.toString(),
                "name" to name,
                "revision" to revision,
                "held" to true,
                "hold_generation" to holdGeneration?.toString(),
                "witness_revision" to witnessRevision,
            )
    }

    data class CompactPending(
        val id: UUID,
        val revision: Long,
    ) : SiteStatusOutcome {
        fun toJsonMap(): Map<String, Any?> =
            mapOf(
                "id" to id.toString(),
                "revision" to revision,
                "diagnostics_pending" to true,
            )
    }
}

/**
 * Continuity-fenced site list, redacted ordinary status with batched P6 certification lookup,
 * independently authorized held-recovery status (without consulting P6), and B 274/530 compact receipt
 * fallback (#1354 A2).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class SiteStatusReader
    @JvmOverloads
    constructor(
        private val jdbc: JdbcOperations,
        private val compatibility: DesignCompatibility,
        private val certificationLookup: PagesCertificationLookupService,
        private val reconcileAuthority: ReconcileAuthority,
        private val limits: DesignLimits,
        private val presentation: PagesPresentation,
        private val nanoClock: () -> Long = System::nanoTime,
        private val authorityTimeoutMs: Long = ReconcileAuthority.DEFAULT_TIMEOUT_MS,
    ) {
        /** Lists released workspace pages targeting [siteName] that are not currently exposed in [exposedPageIds] (#1354-r2.8). */
        fun listUnexposedReleasedPages(
            workspaceId: UUID,
            siteName: String,
            exposedPageIds: Set<UUID>,
        ): List<UnexposedPageOption> {
            val sql =
                """
                SELECT p.id, p.name, p.current_version
                  FROM pages p
                  JOIN page_versions pv
                    ON pv.workspace_id = p.workspace_id AND pv.object_id = p.id AND pv.version = p.current_version
                 WHERE p.workspace_id = ? AND p.current_version IS NOT NULL AND pv.status = 'RELEASED'
                   AND pv.body_json->>'site' = ?
                 ORDER BY p.name ASC, p.id ASC
                """.trimIndent()
            return jdbc
                .query(sql, { rs, _ ->
                    UnexposedPageOption(
                        pageId = rs.getObject("id", UUID::class.java),
                        name = rs.getString("name"),
                        currentVersion = rs.getInt("current_version"),
                    )
                }, workspaceId, siteName)
                .filter { it.pageId !in exposedPageIds }
        }

        /** Refuses a page the workspace does not hold, so an exposure form never names another workspace's page (`1354-r2.3`). */
        fun requireWorkspacePage(
            workspaceId: UUID,
            pageId: UUID,
        ) {
            val found =
                jdbc.query("SELECT 1 FROM pages WHERE workspace_id = ? AND id = ?", { _, _ -> true }, workspaceId, pageId)
            if (found.isEmpty()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Page not found")
        }

        /** Ordinary continuity-fenced `GET /sites` list with mandatory fresh-authority disclosure recheck. */
        @Suppress("LongParameterList")
        fun listSites(
            workspaceId: UUID,
            actorId: UUID,
            limit: Int = PagesAuthoringService.DEFAULT_LIMIT,
            cursor: String? = null,
            deadlineMs: Long = PagesCertificationLookupService.DEFAULT_DEADLINE_MS,
            beforeDisclosure: () -> Unit,
        ): SiteListPage {
            if (limit !in 1..PagesAuthoringService.MAX_LIMIT) {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_INVALID_REQUEST,
                    "Limit must be between 1 and ${PagesAuthoringService.MAX_LIMIT}",
                )
            }
            val deadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
            return withContinuityRetry(deadlineNanos) {
                beforeDisclosure()
                val pin = compatibility.continuity?.pin(workspaceId)
                val rows =
                    checkNotNull(
                        jdbc.execute(
                            ConnectionCallback { db -> loadSites(db, workspaceId) },
                        ),
                    )
                val binding =
                    PagesCursorCodec.Binding(
                        workspaceId = workspaceId,
                        actorId = actorId,
                        scope = "sites",
                        filterFingerprint = "limit=$limit",
                        revisionFingerprint = rows.joinToString(",") { "${it.id}:${it.revision}" },
                        visibilityFingerprint = "site.manage",
                    )
                val afterId = cursor?.let { PagesCursorCodec.decode(it, binding) }
                val filtered = if (afterId == null) rows else rows.filter { it.id.toString() > afterId.toString() }
                val items = filtered.take(limit)
                val next = if (filtered.size > limit && items.isNotEmpty()) PagesCursorCodec.encode(binding, items.last().id) else null
                beforeDisclosure()
                if (pin != null) compatibility.continuity.revalidate(pin)
                SiteListPage(items, next)
            }
        }

        /**
         * Authorized `GET /sites/{site}`:
         * - Under confirmed hold -> confined site check + independent [reconcileAuthority] check
         *   (403/503/redacted recovery, ZERO P6 calls).
         * - Under pending/unavailable continuity -> 503 `page.unavailable`.
         * - Under ready -> full redacted status with batched P6 certification lookup (503 on register outage/timeout).
         */
        @Suppress("ReturnCount")
        fun readSiteStatus(
            workspaceId: UUID,
            siteId: UUID,
            deadlineMs: Long = PagesCertificationLookupService.DEFAULT_DEADLINE_MS,
            beforeDisclosure: () -> Unit,
        ): SiteStatusOutcome {
            val deadlineNanos = nanoClock() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
            val continuity = compatibility.continuity
            return withContinuityRetry(deadlineNanos) {
                beforeDisclosure()
                val pin =
                    if (continuity != null) {
                        try {
                            continuity.pin(workspaceId)
                        } catch (ex: DatapipelinesException) {
                            if (ex.code == PagesErrorCodes.PAGE_RECOVERY_HOLD) {
                                return@withContinuityRetry readHeldRecoveryStatus(workspaceId, siteId, beforeDisclosure)
                            }
                            throw ex
                        }
                    } else {
                        null
                    }
                val status =
                    buildReadyStatus(
                        workspaceId,
                        siteId,
                        pin
                            ?.ready
                            ?.markers
                            ?.metadata
                            ?.committedSequence,
                        deadlineNanos,
                    )
                beforeDisclosure()
                if (pin != null) continuity?.revalidate(pin)
                status
            }
        }

        /** Independently authorized redacted recovery view for held `GET /sites/{site}/reconcile` form (confined before authority). */
        fun readHeldRecoveryStatus(
            workspaceId: UUID,
            siteId: UUID,
            beforeDisclosure: () -> Unit,
        ): SiteStatusOutcome.HeldRecovery {
            beforeDisclosure()
            // Confine (workspaceId, siteId) BEFORE consulting ReconcileAuthority or hold state (#1354-r2.4).
            val site =
                jdbc.execute(ConnectionCallback { db -> loadBasicSite(db, workspaceId, siteId) })
                    ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
            val continuity =
                compatibility.continuity
                    ?: throw DatapipelinesException(PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED, "Enrollment required")
            val observed = continuity.observe(ContinuityScope(continuity.installation, workspaceId))
            requireHeldAndAuthorized(workspaceId, observed.state)
            beforeDisclosure()
            return SiteStatusOutcome.HeldRecovery(
                id = site.id,
                name = site.name,
                revision = site.revision,
                holdGeneration = observed.holdGeneration,
                witnessRevision = observed.markers?.metadata?.committedSequence,
            )
        }

        private inline fun <T> withContinuityRetry(
            deadlineNanos: Long,
            attempt: () -> T,
        ): T {
            while (true) {
                try {
                    return attempt()
                } catch (_: WitnessHeadChangedException) {
                    if (nanoClock() >= deadlineNanos) {
                        throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Continuity moving at request deadline")
                    }
                }
            }
        }

        private fun requireHeldAndAuthorized(
            workspaceId: UUID,
            state: WorkspacePrefix.State,
        ) {
            if (state != WorkspacePrefix.State.HELD) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Workspace is not under recovery hold")
            }
            val decision =
                with(ReconcileAuthority) {
                    reconcileAuthority.decideBounded(workspaceId, authorityTimeoutMs)
                }
            val refusal =
                when (decision) {
                    ReconcileAuthority.Decision.ADMINISTRATOR -> {
                        null
                    }

                    ReconcileAuthority.Decision.NOT_ADMINISTRATOR -> {
                        DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Workspace-wide administrator authority required")
                    }

                    ReconcileAuthority.Decision.UNAVAILABLE -> {
                        DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Recovery authority is unavailable")
                    }
                }
            if (refusal != null) throw refusal
        }

        /**
         * B 274 / B 530 response for settled PUT or reconcile POST:
         * returns full redacted status for [settledRevision] when available within [deadlineNanos],
         * or `CompactPending(siteId, settledRevision)` (`diagnostics_pending: true`) if diagnostics fail/time out
         * or the site snapshot has already advanced past [settledRevision].
         */
        @Suppress("ReturnCount")
        fun statusOrCompactReceipt(
            workspaceId: UUID,
            siteId: UUID,
            settledRevision: Long,
            deadlineNanos: Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(PagesCertificationLookupService.DEFAULT_DEADLINE_MS),
            beforeDisclosure: () -> Unit,
        ): SiteStatusOutcome {
            beforeDisclosure()
            return try {
                val pin = compatibility.continuity?.pin(workspaceId)
                val status =
                    buildReadyStatus(
                        workspaceId,
                        siteId,
                        pin
                            ?.ready
                            ?.markers
                            ?.metadata
                            ?.committedSequence,
                        deadlineNanos,
                    )
                beforeDisclosure()
                if (pin != null) compatibility.continuity.revalidate(pin)
                if (status.revision != settledRevision) {
                    SiteStatusOutcome.CompactPending(siteId, settledRevision)
                } else {
                    status
                }
            } catch (ex: DatapipelinesException) {
                if (ex.code in AUTH_RETHROW_CODES) throw ex
                SiteStatusOutcome.CompactPending(siteId, settledRevision)
            }
        }

        private fun buildReadyStatus(
            workspaceId: UUID,
            siteId: UUID,
            witnessRevision: Long?,
            deadlineNanos: Long,
        ): SiteStatusOutcome.Ready {
            val snapshot =
                jdbc.execute(ConnectionCallback { db -> loadSiteSnapshot(db, workspaceId, siteId) })
                    ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
            val pageCerts =
                resolveCertificationMap(
                    workspaceId,
                    snapshot.pages.associate { it.pageId.toString() to it.approvedSources },
                    deadlineNanos,
                )
            val grantSourcesMap = snapshot.grants.associate { it.grantId.toString() to it.internalSources }
            val grantCerts =
                if (grantSourcesMap.values.all { it.isEmpty() }) {
                    emptyMap()
                } else {
                    resolveCertificationMap(workspaceId, grantSourcesMap, deadlineNanos)
                }
            val grantsByKey =
                snapshot.grants.associate { g ->
                    val current = g.internalSources.isEmpty() || grantCerts[g.grantId.toString()]?.sourceCurrent == true
                    g.grantId.toString() to g.toRedactedMap(current)
                }
            val settings =
                mapOf(
                    "policies" to snapshot.policies,
                    "grants" to grantsByKey,
                    "editor_shapes" to snapshot.editorShapes,
                    "branding" to snapshot.branding,
                    "store_binding_id" to snapshot.bindingId?.toString(),
                )
            return SiteStatusOutcome.Ready(
                id = snapshot.id,
                name = snapshot.name,
                revision = snapshot.revision,
                enabled = snapshot.enabled,
                origin = snapshot.origin,
                settings = settings,
                pages = buildPageStatusList(snapshot.pages, pageCerts),
                diagnostics = buildDiagnostics(snapshot.staticOverflows),
                witnessRevision = witnessRevision,
            )
        }

        private fun resolveCertificationMap(
            workspaceId: UUID,
            sourceMap: Map<String, Map<String, UUID>>,
            deadlineNanos: Long,
        ): Map<String, ScopedPageCertificationOutcome> =
            when (val res = certificationLookup.checkPagesByMap(workspaceId, sourceMap, deadlineNanos)) {
                is ScopedPagesCertificationResult.Resolved -> {
                    res.pages
                }

                ScopedPagesCertificationResult.Unavailable -> {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Source certification lookup unavailable")
                }
            }

        private fun buildPageStatusList(
            pages: List<RawPageEntry>,
            certOutcome: Map<String, ScopedPageCertificationOutcome>,
        ): List<Map<String, Any?>> =
            pages.map { p ->
                val cert = certOutcome[p.pageId.toString()]
                val missing =
                    buildList {
                        addAll(p.missingRequirements)
                        if (cert?.certificationRequired == true) add("source_certification")
                        if (cert?.sourceCurrent == false) add("source_current")
                    }.distinct()
                mapOf(
                    "page_id" to p.pageId.toString(),
                    "exposed_version" to p.exposedVersion,
                    "active" to p.active,
                    "route" to p.route,
                    "missing_requirements" to missing,
                )
            }

        private fun buildDiagnostics(staticOverflows: List<Map<String, Any?>>): Map<String, Any?> =
            mapOf(
                "limits" to
                    mapOf(
                        "max_components" to limits.maxComponents,
                        "max_bindings" to limits.maxBindings,
                        "max_rows" to limits.maxRows,
                        "max_design_bytes" to limits.maxDesignBytes,
                        "max_projected_bytes" to limits.maxProjectedBytes,
                    ),
                "static_overflows" to staticOverflows,
                "currency_configured" to (presentation.settings.domesticCurrency != null),
            )

        private data class RawGrant(
            val grantId: UUID,
            val bindingId: UUID?,
            val source: String,
            val datasources: List<String>,
            val internalSources: Map<String, UUID>,
            val shape: String,
            val fields: List<String>,
            val predicate: String,
            val audience: String,
            val enabled: Boolean,
        ) {
            fun toRedactedMap(sourceCurrent: Boolean): Map<String, Any?> =
                buildMap {
                    put("source", source)
                    if (bindingId != null) {
                        put("store_binding_id", bindingId.toString())
                    } else {
                        put("datasources", datasources)
                    }
                    put("shape", shape)
                    put("fields", fields)
                    put("predicate", predicate)
                    put("audience", audience)
                    put("enabled", enabled)
                    put("source_current", sourceCurrent)
                }
        }

        private data class RawPageEntry(
            val pageId: UUID,
            val exposedVersion: Int,
            val active: Boolean,
            val route: String,
            val approvedSources: Map<String, UUID>,
            val missingRequirements: List<String>,
        )

        private data class RawSiteSnapshot(
            val id: UUID,
            val name: String,
            val revision: Long,
            val enabled: Boolean,
            val origin: String?,
            val bindingId: UUID?,
            val policies: Map<String, Any?>,
            val branding: Map<String, Any?>,
            val grants: List<RawGrant>,
            val editorShapes: Map<String, String>,
            val pages: List<RawPageEntry>,
            val staticOverflows: List<Map<String, Any?>>,
        )

        private fun loadSites(
            db: Connection,
            workspaceId: UUID,
        ): List<SiteSummaryItem> {
            val sql =
                """
                SELECT s.id, s.name, s.revision, s.enabled,
                       (SELECT o.authority FROM site_origins o WHERE o.workspace_id = s.workspace_id AND o.site_id = s.id ORDER BY o.authority LIMIT 1) AS origin
                  FROM sites s
                 WHERE s.workspace_id = ?
                 ORDER BY s.id
                """.trimIndent()
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                SiteSummaryItem(
                                    id = rs.getObject("id", UUID::class.java),
                                    name = rs.getString("name"),
                                    revision = rs.getLong("revision"),
                                    enabled = rs.getBoolean("enabled"),
                                    origin = rs.getString("origin"),
                                ),
                            )
                        }
                    }
                }
            }
        }

        private fun loadBasicSite(
            db: Connection,
            workspaceId: UUID,
            siteId: UUID,
        ): SiteSummaryItem? {
            val sql = "SELECT id, name, revision, enabled FROM sites WHERE workspace_id = ? AND id = ?"
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { rs ->
                    if (!rs.next()) {
                        null
                    } else {
                        SiteSummaryItem(
                            rs.getObject("id", UUID::class.java),
                            rs.getString("name"),
                            rs.getLong("revision"),
                            rs.getBoolean("enabled"),
                            null,
                        )
                    }
                }
            }
        }

        private fun loadSiteSnapshot(
            db: Connection,
            workspaceId: UUID,
            siteId: UUID,
        ): RawSiteSnapshot? {
            val siteRow =
                db
                    .prepareStatement(
                        """
                        SELECT s.id, s.name, s.revision, s.enabled,
                               s.policies_json::text AS policies_text,
                               s.branding_json::text AS branding_text,
                               s.binding_id,
                               (SELECT o.authority FROM site_origins o WHERE o.workspace_id = s.workspace_id AND o.site_id = s.id ORDER BY o.authority LIMIT 1) AS origin
                          FROM sites s
                         WHERE s.workspace_id = ? AND s.id = ?
                        """.trimIndent(),
                    ).use { st ->
                        st.setObject(1, workspaceId)
                        st.setObject(2, siteId)
                        st.executeQuery().use { rs ->
                            if (!rs.next()) return null
                            SiteRow(
                                id = rs.getObject("id", UUID::class.java),
                                name = rs.getString("name"),
                                revision = rs.getLong("revision"),
                                enabled = rs.getBoolean("enabled"),
                                policiesJson = rs.getString("policies_text"),
                                brandingJson = rs.getString("branding_text"),
                                bindingId = rs.getObject("binding_id", UUID::class.java),
                                origin = rs.getString("origin"),
                            )
                        }
                    }
            val grants = loadRawGrants(db, workspaceId, siteId)
            val editorShapes = loadEditorShapes(db, workspaceId, siteId)
            val grantsByPipeline = grants.filter { it.enabled && it.bindingId == null }.associate { it.source to it.internalSources }
            val pages = loadSitePages(db, workspaceId, siteId, grantsByPipeline)
            val overflows = loadStaticOverflows(db, siteId)
            return RawSiteSnapshot(
                id = siteRow.id,
                name = siteRow.name,
                revision = siteRow.revision,
                enabled = siteRow.enabled,
                origin = siteRow.origin,
                bindingId = siteRow.bindingId,
                policies = parseJsonObject(siteRow.policiesJson),
                branding = parseJsonObject(siteRow.brandingJson),
                grants = grants,
                editorShapes = editorShapes,
                pages = pages,
                staticOverflows = overflows,
            )
        }

        private data class SiteRow(
            val id: UUID,
            val name: String,
            val revision: Long,
            val enabled: Boolean,
            val policiesJson: String?,
            val brandingJson: String?,
            val bindingId: UUID?,
            val origin: String?,
        )

        private fun loadRawGrants(
            db: Connection,
            workspaceId: UUID,
            siteId: UUID,
        ): List<RawGrant> {
            val sql =
                """
                SELECT g.grant_id, g.binding_id, g.sources_json::text AS sources_text, s.name AS shape_name, g.shape_version,
                       g.fields_json::text AS fields_text, g.pipeline_pin_json::text AS pin_text,
                       g.predicate_json::text AS predicate_text, g.audience, g.enabled
                  FROM site_exposure_grants g
                  JOIN shapes s ON s.workspace_id = g.workspace_id AND s.id = g.shape_id
                 WHERE g.workspace_id = ? AND g.site_id = ?
                 ORDER BY g.grant_id
                """.trimIndent()
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val bindingId = rs.getObject("binding_id", UUID::class.java)
                            val sourcesText = rs.getString("sources_text")
                            val internalSources = parseInternalSources(sourcesText)
                            val shapeRef = "${rs.getString("shape_name")}@${rs.getInt("shape_version")}"
                            val fields = parseStringList(rs.getString("fields_text"))
                            val pinText = rs.getString("pin_text")
                            val predicateText = rs.getString("predicate_text")
                            val source = parseGrantSource(bindingId, pinText, predicateText, sourcesText)
                            val predicate = parseGrantPredicate(bindingId, predicateText)
                            add(
                                RawGrant(
                                    grantId = rs.getObject("grant_id", UUID::class.java),
                                    bindingId = bindingId,
                                    source = source,
                                    datasources = internalSources.keys.sorted(),
                                    internalSources = internalSources,
                                    shape = shapeRef,
                                    fields = fields,
                                    predicate = predicate,
                                    audience = rs.getString("audience"),
                                    enabled = rs.getBoolean("enabled"),
                                ),
                            )
                        }
                    }
                }
            }
        }

        private fun loadEditorShapes(
            db: Connection,
            workspaceId: UUID,
            siteId: UUID,
        ): Map<String, String> {
            val sql =
                """
                SELECT e.editor_type, s.name AS shape_name, e.shape_version
                  FROM site_editor_shapes e
                  JOIN shapes s ON s.workspace_id = e.workspace_id AND s.id = e.shape_id
                 WHERE e.workspace_id = ? AND e.site_id = ?
                 ORDER BY e.editor_type
                """.trimIndent()
            val result = linkedMapOf<String, String>()
            db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { rs ->
                    while (rs.next()) {
                        result[rs.getString("editor_type")] = "${rs.getString("shape_name")}@${rs.getInt("shape_version")}"
                    }
                }
            }
            return result
        }

        private fun loadSitePages(
            db: Connection,
            workspaceId: UUID,
            siteId: UUID,
            grantsByPipeline: Map<String, Map<String, UUID>>,
        ): List<RawPageEntry> {
            val sql =
                """
                SELECT r.page_id, r.exposed_version, r.active, r.route,
                       pv.pins_json::text AS pins_text, pv.requirements_json::text AS reqs_text
                  FROM site_routes r
                  JOIN page_versions pv ON pv.workspace_id = r.workspace_id AND pv.object_id = r.page_id AND pv.version = r.exposed_version
                 WHERE r.workspace_id = ? AND r.site_id = ?
                 ORDER BY r.page_id
                """.trimIndent()
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            val pageId = rs.getObject("page_id", UUID::class.java)
                            val pins = parsePipelinePins(rs.getString("pins_text"))
                            val approved = linkedMapOf<String, UUID>()
                            for (pin in pins) {
                                grantsByPipeline[pin]?.let { approved.putAll(it) }
                            }
                            val reqs = parseStringList(rs.getString("reqs_text"))
                            add(
                                RawPageEntry(
                                    pageId,
                                    rs.getInt("exposed_version"),
                                    rs.getBoolean("active"),
                                    rs.getString("route"),
                                    approved,
                                    reqs,
                                ),
                            )
                        }
                    }
                }
            }
        }

        private fun loadStaticOverflows(
            db: Connection,
            siteId: UUID,
        ): List<Map<String, Any?>> {
            val sql = "SELECT page_id, exposed_version, input_digest FROM site_static_sizes WHERE site_id = ? AND overflow ORDER BY page_id"
            return db.prepareStatement(sql).use { st ->
                st.setObject(1, siteId)
                st.executeQuery().use { rs ->
                    buildList {
                        while (rs.next()) {
                            add(
                                mapOf(
                                    "page_id" to rs.getObject("page_id", UUID::class.java).toString(),
                                    "exposed_version" to rs.getInt("exposed_version"),
                                    "input_digest" to rs.getString("input_digest"),
                                ),
                            )
                        }
                    }
                }
            }
        }

        private fun parseJsonObject(raw: String?): Map<String, Any?> = SiteStatusParsers.parseJsonObject(raw)

        private fun parseStringList(raw: String?): List<String> = SiteStatusParsers.parseStringList(raw)

        private fun parseInternalSources(raw: String?): Map<String, UUID> = SiteStatusParsers.parseInternalSources(raw)

        private fun parseGrantSource(
            bindingId: UUID?,
            pinText: String?,
            predicateText: String?,
            sourcesText: String? = null,
        ): String = SiteStatusParsers.parseGrantSource(bindingId, pinText, predicateText, sourcesText)

        private fun parseGrantPredicate(
            bindingId: UUID?,
            predicateText: String?,
        ): String = SiteStatusParsers.parseGrantPredicate(bindingId, predicateText)

        private fun parsePipelinePins(raw: String?): List<String> = SiteStatusParsers.parsePipelinePins(raw)

        private companion object {
            val AUTH_RETHROW_CODES =
                setOf(
                    AuthErrorCodes.ROLE_REQUIRED,
                    EditorialSessionAuthority.AUTH_SESSION_REQUIRED,
                    EditorialSessionAuthority.AUTH_MFA_REQUIRED,
                    EditorialSessionAuthority.WORKSPACE_NOT_FOUND,
                )
        }
    }

private object SiteStatusParsers {
    private val JSON = ObjectMapper()

    @Suppress("UNCHECKED_CAST")
    fun parseJsonObject(raw: String?): Map<String, Any?> {
        if (raw.isNullOrBlank()) return emptyMap()
        return runCatching { JSON.readValue(raw, Map::class.java) as? Map<String, Any?> }.getOrNull().orEmpty()
    }

    fun parseStringList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val node = runCatching { JSON.readTree(raw) }.getOrNull() ?: return emptyList()
        return if (node.isArray) node.mapNotNull { if (it.isTextual) it.asText() else null } else emptyList()
    }

    fun parseInternalSources(raw: String?): Map<String, UUID> {
        if (raw.isNullOrBlank()) return emptyMap()
        val node = runCatching { JSON.readTree(raw) }.getOrNull() ?: return emptyMap()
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
                if (name != null && inc != null) out[name] = inc
            }
        }
        return out
    }

    fun parseGrantSource(
        bindingId: UUID?,
        pinText: String?,
        predicateText: String?,
        sourcesText: String? = null,
    ): String {
        if (bindingId != null) {
            val predNode = predicateText?.let { runCatching { JSON.readTree(it) }.getOrNull() }
            val fromPred = predNode?.get("record_type")?.takeIf { it.isTextual }?.asText()
            if (!fromPred.isNullOrBlank()) return fromPred
            val srcNode = sourcesText?.let { runCatching { JSON.readTree(it) }.getOrNull() }
            return (srcNode?.get("type") ?: srcNode?.get("source"))?.takeIf { it.isTextual }?.asText().orEmpty()
        }
        val pinNode = pinText?.let { runCatching { JSON.readTree(it) }.getOrNull() }
        return when {
            pinNode == null -> {
                ""
            }

            pinNode.isTextual -> {
                pinNode.asText()
            }

            else -> {
                val name = pinNode.get("name")?.takeIf { it.isTextual }?.asText()
                val ver = pinNode.get("version")?.takeIf { it.isInt }?.asInt()
                when {
                    name == null -> ""
                    ver != null -> "$name@$ver"
                    else -> name
                }
            }
        }
    }

    fun parseGrantPredicate(
        bindingId: UUID?,
        predicateText: String?,
    ): String {
        val node = predicateText?.let { runCatching { JSON.readTree(it) }.getOrNull() }
        if (node?.isTextual == true) return node.asText()
        return node?.get("predicate")?.takeIf { it.isTextual }?.asText()
            ?: if (bindingId != null) "published_records" else "all"
    }

    fun parsePipelinePins(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        val node = runCatching { JSON.readTree(raw) }.getOrNull() ?: return emptyList()
        if (!node.isArray) return emptyList()
        return node.mapNotNull { item ->
            if (item.get("family")?.asText() != "pipeline") return@mapNotNull null
            val name = item.get("name")?.asText() ?: return@mapNotNull null
            val ver = item.get("version")?.asInt() ?: return@mapNotNull null
            "$name@$ver"
        }
    }
}
