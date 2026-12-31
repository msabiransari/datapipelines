package co.datapipelines.application.pages

import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.pages.BindingValues
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.LiveQueryValidationResult
import co.datapipelines.pages.LiveQueryValidator
import co.datapipelines.pages.MeasureResult
import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.PageRenderer
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.PreviewCompiledScope
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.RefusingLivePreviewAuthorizationPort
import co.datapipelines.pages.RenderAssets
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.RenderVariant
import co.datapipelines.pages.RuntimeAsset
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizeKey
import co.datapipelines.pages.StaticSizes
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReadPin
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Delivery outcome for customer or preview full-page / fragment requests (P7 A1/A2/A3). */
sealed interface PagesDeliveryOutcome {
    data class Html(
        val body: ByteArray,
        val contentType: String,
        val cacheControl: String,
        val status: Int = 200,
    ) : PagesDeliveryOutcome

    /** Stale fragment fingerprint: caller emits 200/204 with `HX-Redirect` to [location] without running bindings. */
    data class StaleFragmentRedirect(
        val location: String,
    ) : PagesDeliveryOutcome

    data class Refused(
        val status: Int,
        val code: String,
        val retryAfterSeconds: Int? = null,
        val setting: String? = null,
        val correlationId: UUID? = null,
    ) : PagesDeliveryOutcome
}

/** Verified immutable site asset bytes served under `/_pages/...` or `/preview/.../assets/...`. */
data class VerifiedSiteAsset(
    val mediaType: String,
    val bytes: ByteArray,
    val sha256Hex: String,
)

/** Bounded sitemap output (zero renders on discovery, B 178). */
data class SitemapDocument(
    val xml: ByteArray,
    val urlCount: Int,
    val truncated: Boolean,
)

/** Request parameters for sitemap generation. */
data class SitemapLimits(
    val maxUrls: Int = DEFAULT_MAX_URLS,
    val maxBytes: Long = DEFAULT_MAX_BYTES,
    val deadlineMs: Long = DEFAULT_DEADLINE_MS,
) {
    companion object {
        const val DEFAULT_MAX_URLS = 10_000
        const val DEFAULT_MAX_BYTES = 1_048_576L
        const val DEFAULT_DEADLINE_MS = 3_000L
    }
}

/**
 * Coordinates customer & preview rendering, immutable asset authorization, and bounded zero-render
 * `sitemap.xml` generation over P1–P6 seams (#1353).
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class PagesDeliveryService(
    private val jdbc: JdbcOperations,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    private val coordinator: PagesReadCoordinator,
    private val renderer: PageRenderer,
    private val presentation: PagesPresentation,
    private val fingerprint: PagesPresentationFingerprint,
    private val runtimeAsset: RuntimeAsset,
    private val maxResponseBytes: Long,
    private val readLimits: PagesReadLimits,
    private val continuity: WorkspaceContinuity? = compatibility.continuity,
    private val nanoClock: () -> Long = System::nanoTime,
    private val editorialRecords: EditorialRecordService? = null,
    private val workingPrincipalResolver: (UUID, UUID, String?) -> AuthenticatedPrincipal? = { _, _, _ -> null },
    private val previewAuth: LivePreviewAuthorizationPort = RefusingLivePreviewAuthorizationPort,
    private val authoringEnabled: Boolean = true,
) {
    /** Current opaque deployment fragment fingerprint (`PagesPresentationFingerprint`). */
    val currentFingerprint: String get() = fingerprint.fingerprint(presentation)

    /** Resolves and renders an active customer route (full document or single-component fragment). */
    @Suppress("ReturnCount")
    fun renderCustomer(
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        requestPath: String,
        rawQuery: Map<String, List<String>>,
        fragmentInstance: String? = null,
        fragmentFingerprint: String? = null,
        fragmentPageId: UUID? = null,
        fragmentVersion: Int? = null,
    ): PagesDeliveryOutcome {
        return withinDeadline { deadline ->
            val pinState = pinWorkspace(workspaceId)
            if (pinState is PinState.Failed) return unavailable()
            val pin = (pinState as? PinState.Pinned)?.pin
            val routeMatch =
                resolveCustomerRoute(deadline, workspaceId, siteId, requestPath, fragmentPageId, fragmentVersion)
                    ?: return notFound()
            renderResolvedCustomer(
                workspaceId,
                siteId,
                origin,
                requestPath,
                rawQuery,
                routeMatch,
                fragmentInstance,
                fragmentFingerprint,
                deadline,
                pin,
            )
        }
    }

    /** Starts a fresh delivery deadline for sharing across preview authorization and rendering. */
    fun newRenderDeadline(): Long = nanoClock() + TimeUnit.MILLISECONDS.toNanos(readLimits.deadlineMs)

    /**
     * Re-verifies live session authority, saved version/status/hash, draft-read eligibility, logical site match,
     * and exact compiled source/record grants for [snapshot] on exchange and every disclosure (#1354-r2.1, #1354-r2.2).
     */
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun verifyPreviewSnapshot(
        snapshot: PreviewSnapshot,
        authPort: LivePreviewAuthorizationPort = previewAuth,
        nowEpochSeconds: Long = System.currentTimeMillis() / MILLIS_PER_SECOND,
        deadline: Long? = null,
    ): LivePreviewAuthResult {
        val effectiveDeadline = deadline ?: newRenderDeadline()
        return try {
            val (saved, compiledScope) =
                loadSavedPreviewDesign(snapshot, effectiveDeadline) ?: return LivePreviewAuthResult.NotVisible
            if (saved.status == DesignStatus.DISCARDED) return LivePreviewAuthResult.NotVisible
            val auth = authorizePreviewSnapshot(authPort, snapshot, compiledScope)
            evaluatePreviewAdmission(auth, saved, nowEpochSeconds)
        } catch (failure: Exception) {
            if (!EditorialSqlDeadlines.isPgTimeout(failure)) throw failure
            LivePreviewAuthResult.Unavailable
        }
    }

    private fun authorizePreviewSnapshot(
        authPort: LivePreviewAuthorizationPort,
        snapshot: PreviewSnapshot,
        compiledScope: PreviewCompiledScope,
    ): LivePreviewAuthResult =
        if (authPort is LivePreviewModeAuthorizationPort) {
            authPort.authorizeForCompiledScope(
                workspaceId = snapshot.workspaceId,
                siteId = snapshot.siteId,
                pageId = snapshot.pageId,
                pageVersion = snapshot.pageVersion,
                bodyHash = snapshot.bodyHash,
                sessionId = snapshot.sessionId,
                actorId = snapshot.actorId,
                recordsMode = snapshot.recordsMode,
                scope = compiledScope,
            )
        } else {
            authPort.authorize(snapshot.workspaceId, snapshot.siteId, snapshot.pageId, snapshot.sessionId, snapshot.actorId)
        }

    @Suppress("ReturnCount")
    private fun evaluatePreviewAdmission(
        auth: LivePreviewAuthResult,
        saved: co.datapipelines.pages.DesignVersion,
        nowEpochSeconds: Long,
    ): LivePreviewAuthResult {
        if (auth !is LivePreviewAuthResult.Admitted) return auth
        val sessionExp = auth.sessionExpiresAtEpochSeconds
        if (sessionExp != null && nowEpochSeconds >= sessionExp) return LivePreviewAuthResult.Unauthenticated
        val visible = auth.visiblePageNames
        if (visible != null && saved.head.name !in visible) return LivePreviewAuthResult.NotVisible
        if (saved.status == DesignStatus.DRAFT && (!authoringEnabled || !auth.canReadDrafts)) {
            return LivePreviewAuthResult.NotVisible
        }
        return auth
    }

    private fun loadSavedPreviewDesign(
        snapshot: PreviewSnapshot,
        deadline: Long,
    ): Pair<co.datapipelines.pages.DesignVersion, PreviewCompiledScope>? =
        PagesMetadataRead(deadline, nanoClock).execute(
            jdbc,
            ConnectionCallback { db ->
                val addr = DesignAddress(snapshot.workspaceId, DesignKind.PAGE, snapshot.pageId)
                val saved =
                    PostgresDesignRepository(db, compatibility, false).find(addr, snapshot.pageVersion)
                        ?: return@ConnectionCallback null
                if (saved.digest != snapshot.bodyHash || saved.status == DesignStatus.DISCARDED) {
                    return@ConnectionCallback null
                }
                val compiled =
                    compilation.compile(db, addr, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
                        as? CompileResult.Compiled ?: return@ConnectionCallback null
                if (compiled.pins != saved.pins) return@ConnectionCallback null
                val summary = compiled.design.pageSummary ?: return@ConnectionCallback null
                val catalog = PagesSourceDescriptors.from(compiled)
                val scope =
                    PreviewCompiledScope(
                        logicalSiteName = summary.site,
                        pipelineBindings = catalog?.pipelineBindings.orEmpty(),
                        recordBindings = catalog?.recordBindings.orEmpty(),
                    )
                saved to scope
            },
        )

    /** Renders an authorized preview full page or fragment under `/preview/{pageId}/{bodyHash}`. */
    @Suppress("ReturnCount")
    fun renderPreview(
        snapshot: PreviewSnapshot,
        rawQuery: Map<String, List<String>>,
        fragmentInstance: String? = null,
        fragmentFingerprint: String? = null,
        deadlineOverride: Long? = null,
    ): PagesDeliveryOutcome {
        return withinDeadline(deadlineOverride) { deadline ->
            if (!isWorkspaceActive(deadline, snapshot.workspaceId)) return notFound()
            val pinState = pinWorkspace(snapshot.workspaceId)
            if (pinState is PinState.Failed) return unavailable()
            val pin = (pinState as? PinState.Pinned)?.pin
            val compiled =
                compileRouteVersion(deadline, snapshot.workspaceId, snapshot.pageId, snapshot.pageVersion, snapshot.bodyHash)
                    ?: return refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_CONFLICT)
            if (compiled is CompileResult.LimitRefused) {
                return refused(HTTP_CONTENT_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED, setting = compiled.setting.key)
            }
            val ready = compiled as CompileResult.Compiled
            if (fragmentInstance != null && fragmentFingerprint != currentFingerprint) {
                return PagesDeliveryOutcome.StaleFragmentRedirect(
                    PagesDeliveryServiceSupport.buildCanonicalPath(snapshot.scopePath, rawQuery),
                )
            }
            renderCompiledPreview(snapshot, ready, rawQuery, fragmentInstance, deadline, pin)
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun renderResolvedCustomer(
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        requestPath: String,
        rawQuery: Map<String, List<String>>,
        routeMatch: ResolvedRoute,
        fragmentInstance: String?,
        fragmentFingerprint: String?,
        deadline: Long,
        pin: WorkspaceReadPin?,
    ): PagesDeliveryOutcome {
        val compiled =
            compileRouteVersion(deadline, workspaceId, routeMatch.pageId, routeMatch.version, null)
                ?: return refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_CONFLICT)
        if (compiled is CompileResult.LimitRefused) {
            return refused(HTTP_CONTENT_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED, setting = compiled.setting.key)
        }
        val ready = compiled as CompileResult.Compiled
        val plan = requireNotNull(ready.plan)
        if (presentation.unmetRequirements(plan).isNotEmpty()) {
            return notFound()
        }
        if (fragmentInstance != null && fragmentFingerprint != currentFingerprint) {
            return PagesDeliveryOutcome.StaleFragmentRedirect(PagesDeliveryServiceSupport.buildCanonicalPath(requestPath, rawQuery))
        }
        val fragmentTarget = PagesDeliveryServiceSupport.resolveFragmentTarget(ready, fragmentInstance)
        if (fragmentTarget is PagesDeliveryServiceSupport.FragmentTarget.UnknownComponent) return notFound()
        val queryCheck = LiveQueryValidator.validate(ready, rawQuery)
        if (queryCheck is LiveQueryValidationResult.Invalid) {
            return refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST)
        }
        val validQuery = queryCheck as LiveQueryValidationResult.Valid
        val bindingValues =
            loadBindingValues(
                workspaceId,
                siteId,
                ready,
                validQuery,
                ReadPurpose.SITE_READ,
                fragmentTarget,
                deadline,
            )
        if (bindingValues is BindingLoad.Failed) return bindingValues.refusal
        if (nanoClock() >= deadline) return unavailable()
        val nav = PagesDeliveryRouteSupport.customerNavigation(origin, routeMatch, rawQuery, validQuery)
        val rendered =
            renderer.render(
                RenderRequest(
                    plan = plan,
                    values = (bindingValues as BindingLoad.Loaded).values,
                    assets = RenderAssets(null, null, runtimeAsset.path()),
                    presentation = presentation,
                    navigation = nav,
                    variant = RenderVariant.CUSTOMER,
                    instance = fragmentInstance,
                    fingerprint = currentFingerprint,
                    limit = maxResponseBytes,
                ),
            )
        if (nanoClock() >= deadline) return unavailable()
        if (!revalidateCustomerDisclosure(deadline, workspaceId, siteId, routeMatch, pin)) return notFound()
        return PagesDeliveryServiceSupport.mapRenderResult(rendered)
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun renderCompiledPreview(
        snapshot: PreviewSnapshot,
        ready: CompileResult.Compiled,
        rawQuery: Map<String, List<String>>,
        fragmentInstance: String?,
        deadline: Long,
        pin: WorkspaceReadPin?,
    ): PagesDeliveryOutcome {
        val plan = requireNotNull(ready.plan)
        if (presentation.unmetRequirements(plan).isNotEmpty()) {
            return refused(HTTP_CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING)
        }
        val fragmentTarget = PagesDeliveryServiceSupport.resolveFragmentTarget(ready, fragmentInstance)
        if (fragmentTarget is PagesDeliveryServiceSupport.FragmentTarget.UnknownComponent) return notFound()
        val queryCheck = LiveQueryValidator.validate(ready, rawQuery)
        if (queryCheck is LiveQueryValidationResult.Invalid) {
            return refused(HTTP_BAD_REQUEST, PagesErrorCodes.PAGE_INVALID_REQUEST)
        }
        val validQuery = queryCheck as LiveQueryValidationResult.Valid
        val workingPrincipal =
            if (snapshot.recordsMode == PreviewRecordsMode.WORKING) {
                workingPrincipalResolver(snapshot.workspaceId, snapshot.actorId, snapshot.sessionId)
            } else {
                null
            }
        val (workingPreviewAuthorized, workingPreviewGrantApproved) = buildWorkingPreviewCallbacks(snapshot, deadline)
        val bindingValues =
            loadBindingValues(
                snapshot.workspaceId,
                snapshot.siteId,
                ready,
                validQuery,
                ReadPurpose.PREVIEW,
                fragmentTarget,
                deadline,
                snapshot.recordsMode,
                workingPrincipal,
                workingPreviewAuthorized,
                workingPreviewGrantApproved,
            )
        if (bindingValues is BindingLoad.Failed) return bindingValues.refusal
        if (nanoClock() >= deadline) return unavailable()
        val nav = PagesDeliveryServiceSupport.previewNavigation(snapshot, rawQuery, validQuery)
        val assets = RenderAssets(null, null, runtimeAsset.previewPath(snapshot.scopePath))
        val rendered =
            renderer.render(
                RenderRequest(
                    plan = plan,
                    values = (bindingValues as BindingLoad.Loaded).values,
                    assets = assets,
                    presentation = presentation,
                    navigation = nav,
                    variant = RenderVariant.PREVIEW,
                    instance = fragmentInstance,
                    fingerprint = currentFingerprint,
                    limit = maxResponseBytes,
                ),
            )
        if (nanoClock() >= deadline) return unavailable()
        if (!revalidatePin(pin) || !isWorkspaceActive(deadline, snapshot.workspaceId)) return notFound()
        return PagesDeliveryServiceSupport.mapRenderResult(rendered)
    }

    private fun buildWorkingPreviewCallbacks(
        snapshot: PreviewSnapshot,
        deadline: Long,
    ): Pair<(WorkingPreviewScope) -> Boolean, (WorkingPreviewScope) -> Boolean> {
        val authorized: (WorkingPreviewScope) -> Boolean = { _ ->
            verifyPreviewSnapshot(snapshot, previewAuth, deadline = deadline) is LivePreviewAuthResult.Admitted
        }
        val grantApproved: (WorkingPreviewScope) -> Boolean = { scope ->
            val port = previewAuth
            if (port is SessionLivePreviewAuthorizationPort) {
                port.checkWorkingPreviewGrantAndMapping(snapshot.workspaceId, snapshot.siteId, scope)
            } else {
                SessionPreviewGrantVerifier.verifyWorkingPreviewScope(
                    jdbc,
                    JdbcWorkingEditorMappingLookup(jdbc),
                    snapshot.workspaceId,
                    snapshot.siteId,
                    scope,
                )
            }
        }
        return authorized to grantApproved
    }

    @Suppress("TooGenericExceptionCaught") // Spring wraps timeouts and the JDBC driver may report them directly.
    private inline fun withinDeadline(
        deadlineOverride: Long? = null,
        render: (Long) -> PagesDeliveryOutcome,
    ): PagesDeliveryOutcome =
        try {
            render(deadlineOverride ?: newRenderDeadline())
        } catch (failure: Exception) {
            if (!EditorialSqlDeadlines.isPgTimeout(failure)) throw failure
            unavailable()
        }

    private fun isWorkspaceActive(
        deadline: Long,
        workspaceId: UUID,
    ): Boolean =
        PagesMetadataRead(deadline, nanoClock).execute(
            jdbc,
            ConnectionCallback { db ->
                db.prepareStatement("SELECT NOT is_deleted AND deactivated_at IS NULL FROM workspaces WHERE id = ?").use { st ->
                    st.setObject(1, workspaceId)
                    st.executeQuery().use { rs -> rs.next() && rs.getBoolean(1) }
                }
            },
        ) == true

    /** Loads a live-referenced immutable site asset (`/_pages/css|logo|runtime/...`) or the bundled default logo. */
    fun loadSiteAsset(
        siteId: UUID,
        assetHash: String,
    ): VerifiedSiteAsset? =
        jdbc.execute(
            ConnectionCallback { db ->
                val sql =
                    """
                    SELECT a.media_type, a.bytes, a.asset_hash
                      FROM site_assets a
                      JOIN sites s ON s.id = a.site_id
                      JOIN workspaces w ON w.id = s.workspace_id
                     WHERE a.site_id = ? AND a.asset_hash = ? AND s.enabled AND NOT w.is_deleted AND w.deactivated_at IS NULL
                       AND EXISTS (
                           SELECT 1 FROM site_release_assets ra
                            WHERE ra.site_id = a.site_id AND ra.asset_hash = a.asset_hash
                       )
                    """.trimIndent()
                db.prepareStatement(sql).use { st ->
                    st.setObject(1, siteId)
                    st.setString(2, assetHash)
                    st.executeQuery().use { rs ->
                        if (rs.next()) {
                            return@ConnectionCallback VerifiedSiteAsset(
                                rs.getString(COL_FIRST),
                                rs.getBytes(COL_SECOND),
                                rs.getString(COL_THIRD),
                            )
                        }
                    }
                }
                PagesDeliveryServiceSupport.loadBundledLogoIfActive(db, siteId, assetHash)
            },
        )

    /**
     * Generates a bounded `sitemap.xml` for an enabled customer site with ZERO live renders on discovery (B 178):
     * static literal routes first (admitted only when pre-measured in `site_static_sizes` and fitting),
     * bounded by `maxUrls`, `maxBytes`, and `deadlineMs`.
     */
    @Suppress("ReturnCount")
    fun buildSitemap(
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        limits: SitemapLimits = SitemapLimits(),
    ): SitemapDocument? {
        val deadline = nanoClock() + TimeUnit.MILLISECONDS.toNanos(limits.deadlineMs)
        val pinState = pinWorkspace(workspaceId)
        if (pinState is PinState.Failed) return null
        val pin = (pinState as? PinState.Pinned)?.pin
        val deployment = MeasurementDeployment(fingerprint.buildDigest, maxResponseBytes, fingerprint)
        val collected =
            PagesDeliveryRouteSupport.collectSitemapUrls(
                jdbc = jdbc,
                compilation = compilation,
                compatibility = compatibility,
                runtimeAsset = runtimeAsset,
                presentation = presentation,
                workspaceId = workspaceId,
                siteId = siteId,
                origin = origin,
                deployment = deployment,
                limits = limits,
                deadline = deadline,
                nanoClock = nanoClock,
            ) ?: return null
        if (!revalidatePin(pin) || nanoClock() >= deadline) return null
        val xml = PagesDeliveryServiceSupport.renderSitemapXml(collected.first, limits.maxBytes)
        return if (xml != null) {
            SitemapDocument(xml, collected.first.size, collected.second)
        } else {
            val emptyXml = checkNotNull(PagesDeliveryServiceSupport.renderSitemapXml(emptyList(), limits.maxBytes))
            SitemapDocument(emptyXml, 0, true)
        }
    }

    internal data class ResolvedRoute(
        val pageId: UUID,
        val version: Int,
        val routeTemplate: String,
        val resolvedPath: String,
        val detailSlug: String?,
    )

    private fun resolveCustomerRoute(
        deadline: Long,
        workspaceId: UUID,
        siteId: UUID,
        requestPath: String,
        fragmentPageId: UUID?,
        fragmentVersion: Int?,
    ): ResolvedRoute? =
        PagesMetadataRead(deadline, nanoClock).execute(
            jdbc,
            ConnectionCallback { db ->
                val sql =
                    """
                    SELECT r.page_id, r.exposed_version, r.route
                      FROM site_routes r
                      JOIN sites s ON s.id = r.site_id AND s.workspace_id = r.workspace_id
                      JOIN workspaces w ON w.id = s.workspace_id
                     WHERE r.workspace_id = ? AND r.site_id = ? AND r.active AND s.enabled AND NOT w.is_deleted AND w.deactivated_at IS NULL
                     ORDER BY r.route COLLATE "C"
                    """.trimIndent()
                db.prepareStatement(sql).use { st ->
                    st.setObject(1, workspaceId)
                    st.setObject(2, siteId)
                    st.executeQuery().use { rs ->
                        val candidates = mutableListOf<ResolvedRoute>()
                        while (rs.next()) {
                            val pageId = rs.getObject(COL_FIRST, UUID::class.java)
                            val ver = rs.getInt(COL_SECOND)
                            val route = rs.getString(COL_THIRD)
                            if (fragmentPageId == null || (pageId == fragmentPageId && ver == fragmentVersion)) {
                                PagesDeliveryRouteSupport.matchRoute(pageId, ver, route, requestPath)?.let { candidates += it }
                            }
                        }
                        candidates.firstOrNull { it.detailSlug == null } ?: candidates.firstOrNull()
                    }
                }
            },
        )

    private fun compileRouteVersion(
        deadline: Long,
        workspaceId: UUID,
        pageId: UUID,
        version: Int,
        expectedDigest: String?,
    ): CompileResult? =
        PagesMetadataRead(deadline, nanoClock).execute(
            jdbc,
            ConnectionCallback { db ->
                val addr = DesignAddress(workspaceId, DesignKind.PAGE, pageId)
                val saved = PostgresDesignRepository(db, compatibility, false).find(addr, version) ?: return@ConnectionCallback null
                if (expectedDigest != null && saved.digest != expectedDigest) return@ConnectionCallback null
                val res = compilation.compile(db, addr, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
                if (res is CompileResult.Compiled && res.pins != saved.pins) return@ConnectionCallback null
                res
            },
        )

    private sealed interface BindingLoad {
        data class Loaded(
            val values: Map<String, BindingValues>,
        ) : BindingLoad

        data class Failed(
            val refusal: PagesDeliveryOutcome.Refused,
        ) : BindingLoad
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun loadBindingValues(
        workspaceId: UUID,
        siteId: UUID,
        compiled: CompileResult.Compiled,
        validQuery: LiveQueryValidationResult.Valid,
        purpose: ReadPurpose,
        fragmentTarget: PagesDeliveryServiceSupport.FragmentTarget,
        deadline: Long,
        recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        workingPrincipal: AuthenticatedPrincipal? = null,
        workingPreviewAuthorized: (WorkingPreviewScope) -> Boolean = { false },
        workingPreviewGrantApproved: (WorkingPreviewScope) -> Boolean = { false },
    ): BindingLoad {
        if (fragmentTarget is PagesDeliveryServiceSupport.FragmentTarget.StaticComponent) return BindingLoad.Loaded(emptyMap())
        if (nanoClock() >= deadline) return BindingLoad.Failed(unavailable())
        val fragmentBindingId = (fragmentTarget as? PagesDeliveryServiceSupport.FragmentTarget.BoundComponent)?.bindingId
        val remainingProjectedBytes = AtomicLong(readLimits.maxProjectedBytes)
        val batches = PagesDeliveryServiceSupport.planBindingBatches(PagesSourceDescriptors.from(compiled), fragmentBindingId)
        val merged = linkedMapOf<String, BindingValues>()
        val metadata = PagesMetadataRead(deadline, nanoClock)
        if (batches.isEmpty()) {
            val emptyCheck =
                PagesDeliveryServiceSupport.readPipelineBatch(
                    coordinator,
                    presentation,
                    readLimits,
                    workspaceId,
                    siteId,
                    compiled,
                    validQuery,
                    purpose,
                    fragmentBindingId,
                    null,
                    deadline,
                    remainingProjectedBytes,
                    merged,
                    PagesDeliveryServiceSupport.loadApprovedPipelineSources(jdbc, workspaceId, siteId, metadata),
                )
            return if (emptyCheck != null) BindingLoad.Failed(emptyCheck) else BindingLoad.Loaded(merged)
        }
        val approvedSources by lazy { PagesDeliveryServiceSupport.loadApprovedPipelineSources(jdbc, workspaceId, siteId, metadata) }
        for (batch in batches) {
            if (nanoClock() >= deadline) return BindingLoad.Failed(unavailable())
            if (remainingProjectedBytes.get() < 0L) {
                return BindingLoad.Failed(
                    refused(HTTP_CONTENT_TOO_LARGE, PagesErrorCodes.PAGE_LIMIT_EXCEEDED, setting = LimitSetting.MAX_PROJECTED_BYTES.key),
                )
            }
            val failure =
                executeBindingBatch(
                    batch,
                    workspaceId,
                    siteId,
                    compiled,
                    validQuery,
                    purpose,
                    fragmentBindingId,
                    deadline,
                    remainingProjectedBytes,
                    merged,
                    approvedSources,
                    recordsMode,
                    workingPrincipal,
                    workingPreviewAuthorized,
                    workingPreviewGrantApproved,
                )
            if (failure != null) return BindingLoad.Failed(failure)
        }
        return BindingLoad.Loaded(merged)
    }

    @Suppress("LongParameterList")
    private fun executeBindingBatch(
        batch: PagesDeliveryServiceSupport.BindingBatch,
        workspaceId: UUID,
        siteId: UUID,
        compiled: CompileResult.Compiled,
        validQuery: LiveQueryValidationResult.Valid,
        purpose: ReadPurpose,
        fragmentBindingId: String?,
        deadline: Long,
        remainingProjectedBytes: AtomicLong,
        merged: MutableMap<String, BindingValues>,
        approvedSources: Map<String, UUID>,
        recordsMode: PreviewRecordsMode = PreviewRecordsMode.PUBLISHED,
        workingPrincipal: AuthenticatedPrincipal? = null,
        workingPreviewAuthorized: (WorkingPreviewScope) -> Boolean = { false },
        workingPreviewGrantApproved: (WorkingPreviewScope) -> Boolean = { false },
    ): PagesDeliveryOutcome.Refused? =
        when (batch) {
            is PagesDeliveryServiceSupport.BindingBatch.Pipelines -> {
                PagesDeliveryServiceSupport.readPipelineBatch(
                    coordinator,
                    presentation,
                    readLimits,
                    workspaceId,
                    siteId,
                    compiled,
                    validQuery,
                    purpose,
                    fragmentBindingId,
                    batch.ids,
                    deadline,
                    remainingProjectedBytes,
                    merged,
                    approvedSources,
                )
            }

            is PagesDeliveryServiceSupport.BindingBatch.Records -> {
                PagesDeliveryServiceSupport.loadRecordBindingValues(
                    jdbc = jdbc,
                    editorialRecords = editorialRecords,
                    readLimits = readLimits,
                    workspaceId = workspaceId,
                    siteId = siteId,
                    compiled = compiled,
                    validQuery = validQuery,
                    purpose = purpose,
                    fragmentBindingId = fragmentBindingId,
                    out = merged,
                    deadlineNanos = deadline,
                    remainingProjectedBytes = remainingProjectedBytes,
                    nanoClock = nanoClock,
                    selectedTargets = batch.descriptors,
                    recordsMode = recordsMode,
                    workingPrincipal = workingPrincipal,
                    workingPreviewAuthorized = workingPreviewAuthorized,
                    workingPreviewGrantApproved = workingPreviewGrantApproved,
                )
            }
        }

    private fun revalidateCustomerDisclosure(
        deadline: Long,
        workspaceId: UUID,
        siteId: UUID,
        route: ResolvedRoute,
        pin: WorkspaceReadPin?,
    ): Boolean =
        PagesDeliveryServiceSupport.isCustomerRouteDisclosureActive(
            jdbc,
            workspaceId,
            siteId,
            route.pageId,
            route.version,
            PagesMetadataRead(deadline, nanoClock),
        ) && revalidatePin(pin)

    private sealed interface PinState {
        data object Unpinned : PinState

        data class Pinned(
            val pin: WorkspaceReadPin,
        ) : PinState

        data object Failed : PinState
    }

    private fun pinWorkspace(workspaceId: UUID): PinState {
        val c = continuity ?: return PinState.Unpinned
        val pinned = runCatching { c.pin(workspaceId) }.getOrNull() ?: return PinState.Failed
        return PinState.Pinned(pinned)
    }

    private fun revalidatePin(pin: WorkspaceReadPin?): Boolean {
        if (pin == null) return true
        val c = continuity ?: return true
        return runCatching { c.revalidate(pin) }.isSuccess
    }

    private fun notFound() = refused(HTTP_NOT_FOUND, PagesErrorCodes.PAGE_NOT_FOUND)

    private fun unavailable() = refused(HTTP_SERVICE_UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)

    private fun refused(
        status: Int,
        code: String,
        setting: String? = null,
    ) = PagesDeliveryOutcome.Refused(status, code, setting = setting)

    private companion object {
        const val COL_FIRST = 1
        const val COL_SECOND = 2
        const val COL_THIRD = 3
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
        const val HTTP_CONTENT_TOO_LARGE = 413
        const val HTTP_SERVICE_UNAVAILABLE = 503
        const val MILLIS_PER_SECOND = 1_000L
    }
}

private object PagesDeliveryRouteSupport {
    private val SLUG_PATTERN = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun customerNavigation(
        origin: NormalizedOrigin,
        routeMatch: PagesDeliveryService.ResolvedRoute,
        rawQuery: Map<String, List<String>>,
        validQuery: LiveQueryValidationResult.Valid,
    ): PageNavigation =
        PageNavigation(
            pageId = routeMatch.pageId.toString(),
            version = routeMatch.version,
            path = routeMatch.resolvedPath,
            query =
                rawQuery
                    .filterKeys { !it.startsWith("p_") }
                    .entries
                    .associate { (k, v) -> k to v.firstOrNull().orEmpty() },
            positions = validQuery.pages,
            assetBase = PageNavigation.DEFAULT_ASSET_BASE,
            canonicalUrl = origin.url + routeMatch.resolvedPath,
            detail = routeMatch.detailSlug,
        )

    fun matchRoute(
        pageId: UUID,
        version: Int,
        template: String,
        requestPath: String,
    ): PagesDeliveryService.ResolvedRoute? {
        if (!template.contains('{')) {
            return if (template == requestPath) {
                PagesDeliveryService.ResolvedRoute(pageId, version, template, requestPath, null)
            } else {
                null
            }
        }
        val prefix = template.substringBefore('{')
        val suffix = template.substringAfter('}')
        if (!requestPath.startsWith(prefix) || !requestPath.endsWith(suffix)) return null
        val slug = requestPath.removePrefix(prefix).removeSuffix(suffix)
        if (!SLUG_PATTERN.matches(slug)) return null
        return PagesDeliveryService.ResolvedRoute(pageId, version, template, requestPath, slug)
    }

    @Suppress("LongParameterList")
    fun collectSitemapUrls(
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        runtimeAsset: RuntimeAsset,
        presentation: PagesPresentation,
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        deployment: MeasurementDeployment,
        limits: SitemapLimits,
        deadline: Long,
        nanoClock: () -> Long,
    ): Pair<List<String>, Boolean>? {
        val staticCandidates =
            loadActiveStaticRoutes(jdbc, compilation, compatibility, runtimeAsset, presentation, workspaceId, siteId, origin, deployment)
        val measured =
            checkNotNull(
                jdbc.execute(ConnectionCallback { db -> StaticSizes(db).lookup(staticCandidates.map { it.first }) }),
            )
        val urls = mutableListOf<String>()
        var truncated = false
        for ((key, routePath) in staticCandidates) {
            if (nanoClock() >= deadline) return null
            if (measured[key] is MeasureResult.Fits) {
                if (urls.size >= limits.maxUrls) {
                    truncated = true
                    break
                }
                urls += origin.url + routePath
            }
        }
        return urls to truncated
    }

    @Suppress("LongParameterList")
    private fun loadActiveStaticRoutes(
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        compatibility: DesignCompatibility,
        runtimeAsset: RuntimeAsset,
        presentation: PagesPresentation,
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        deployment: MeasurementDeployment,
    ): List<Pair<StaticSizeKey, String>> =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val sql =
                        """
                        SELECT r.page_id, r.exposed_version, r.route
                          FROM site_routes r
                          JOIN sites s ON s.id = r.site_id AND s.workspace_id = r.workspace_id
                          JOIN workspaces w ON w.id = s.workspace_id
                         WHERE r.workspace_id = ? AND r.site_id = ? AND r.active AND s.enabled AND NOT w.is_deleted AND w.deactivated_at IS NULL
                           AND r.route NOT LIKE '%{%'
                         ORDER BY r.route COLLATE "C"
                        """.trimIndent()
                    val repo = PostgresDesignRepository(db, compatibility, false)
                    val assets = RenderAssets(null, null, runtimeAsset.path())
                    db.prepareStatement(sql).use { st ->
                        st.setObject(1, workspaceId)
                        st.setObject(2, siteId)
                        st.executeQuery().use { rs ->
                            buildList {
                                while (rs.next()) {
                                    toStaticCandidate(
                                        db,
                                        compilation,
                                        presentation,
                                        repo,
                                        workspaceId,
                                        siteId,
                                        origin,
                                        deployment,
                                        assets,
                                        rs,
                                    )?.let(::add)
                                }
                            }
                        }
                    }
                },
            ),
        )

    @Suppress("LongParameterList")
    private fun toStaticCandidate(
        db: Connection,
        compilation: DesignCompilation,
        presentation: PagesPresentation,
        repo: PostgresDesignRepository,
        workspaceId: UUID,
        siteId: UUID,
        origin: NormalizedOrigin,
        deployment: MeasurementDeployment,
        assets: RenderAssets,
        rs: java.sql.ResultSet,
    ): Pair<StaticSizeKey, String>? {
        val pageId = rs.getObject("page_id", UUID::class.java)
        val version = rs.getInt("exposed_version")
        val route = rs.getString("route")
        val saved = repo.find(DesignAddress(workspaceId, DesignKind.PAGE, pageId), version) ?: return null
        val compiled =
            compilation.compile(db, saved.head.address, DesignOperation.VALIDATE, BodyOrigin.STORED, saved.canonical)
                as? CompileResult.Compiled ?: return null
        val plan = compiled.plan?.takeIf { it.bindings.isEmpty() } ?: return null
        val sel =
            StaticSelection(
                siteId,
                pageId,
                version,
                origin.url,
                route,
                saved.digest,
                emptySet(),
                assets,
                presentation,
                plan,
            )
        return sel.key(deployment) to route
    }
}
