package co.datapipelines.application.pages

import co.datapipelines.pages.AuthorityOperation
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignIssue
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PolicyRequest
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.ReadPurpose
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionMode
import co.datapipelines.pages.SelectionRequest
import co.datapipelines.pages.witness.WitnessHeadChangedException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Shipped component and layout catalog returned by `GET /pages/catalog` (B 231, 291). */
data class PagesCatalogView(
    val formatVersion: Int,
    val layouts: List<Map<String, Any?>>,
    val components: List<Map<String, Any?>>,
    val types: List<String>,
)

/** Summary row in `GET /pages` or `GET /shapes` list responses. */
data class DesignSummaryItem(
    val id: UUID,
    val name: String,
    val revision: Long,
    val currentVersion: Int?,
    val draftVersion: Int?,
)

/** Paginated list result for `GET /pages` or `GET /shapes`. */
data class DesignListPage(
    val items: List<DesignSummaryItem>,
    val nextCursor: String?,
)

/** Full authorized detail of one saved design version (`GET /{family}/{id}`). */
data class DesignDetailView(
    val id: UUID,
    val name: String,
    val version: Int,
    val status: DesignStatus,
    val revision: Long,
    val hash: String,
    val body: JsonNode,
    val rawBody: String,
    val versions: List<DesignVersionSummary>,
    val unmetRequirements: List<String>,
    val siteId: UUID? = null,
    val siteName: String? = null,
    val siteRevision: Long? = null,
    val exposedVersion: Int? = null,
)

/** Lightweight version picker row for UI and detail views. */
data class DesignVersionSummary(
    val version: Int,
    val status: DesignStatus,
    val hash: String,
    val current: Boolean,
)

/** Result of `POST /{family}/validate` (B 234). */
data class DesignValidationView(
    val valid: Boolean,
    val issues: List<Map<String, Any?>>,
    val requirements: List<String>,
)

/** Result of `POST /{family}` or `PUT /{family}/{id}` (B 233, 247). */
data class DesignMutationReceiptView(
    val id: UUID,
    val version: Int,
    val revision: Long,
    val hash: String,
    val issues: List<Map<String, Any?>>,
    val requirements: List<String>,
    val reviewUrl: String,
)

/** Result of `POST /{family}/{id}/{verb}` (B 236, 249-250). */
data class DesignLifecycleReceiptView(
    val id: UUID,
    val currentVersion: Int?,
    val designRevision: Long,
    val exposedVersion: Int? = null,
    val siteRevision: Long? = null,
    val unmetRequirements: List<String> = emptyList(),
)

/** Addressed `DISCARDED` version metadata used strictly by authorized `restore` confirmation forms (#1354-r2.6). */
data class RestoreTargetView(
    val id: UUID,
    val name: String,
    val version: Int,
    val hash: String,
    val revision: Long,
    val siteRevision: Long? = null,
)

/** Selected visible preview version metadata shared with `LivePreviewCommand` (#1354-r2.7). */
data class PreviewTargetView(
    val id: UUID,
    val name: String,
    val version: Int,
    val hash: String,
)

/** Caller access snapshot for live-preview target resolution (#1354-r2.7). */
data class PreviewTargetAccess(
    val canReadDrafts: Boolean,
    val visiblePageNames: Set<String>? = null,
)

/**
 * Shared Application orchestration for System JSON and UI design authoring, validation, catalog reads,
 * and lifecycle verbs (`release`, `switch`, `discard`, `restore`, `purge`) (#1354 A1/A2).
 */
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class PagesAuthoringService(
    private val jdbc: JdbcOperations,
    private val designCommands: DesignCommands,
    private val selectionService: SelectionService,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    @Suppress("UnusedPrivateProperty")
    private val writer: DesignWriter,
    private val policyPort: PolicyPort,
    private val protectedSelection: ProtectedSelectionPort,
    private val limits: DesignLimits,
    private val presentation: PagesPresentation,
    private val authoringEnabled: Boolean,
) {
    /**
     * Continuity-fenced catalog read (B 231, 439, 486-488).
     * Never consults promotion targets; pins ready before reading and rechecks authority + continuity
     * immediately before disclosure, retrying within deadline on superseded head.
     */
    fun catalog(
        workspaceId: UUID,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
        beforeDisclosure: () -> Unit,
    ): PagesCatalogView =
        withContinuityRetry(deadlineMs) {
            beforeDisclosure()
            val pin = compatibility.continuity?.pin(workspaceId)
            val result =
                PagesCatalogView(
                    formatVersion = 1,
                    layouts = Pages.catalogLayouts(),
                    components = Pages.catalogComponents(),
                    types = PagesType.entries.map { it.name },
                )
            beforeDisclosure()
            if (pin != null) compatibility.continuity.revalidate(pin)
            result
        }

    /** Continuity-fenced paginated list of pages or shapes ordered by ID with fresh-authority lens evaluation. */
    @Suppress("LongParameterList")
    fun listDesigns(
        workspaceId: UUID,
        kind: DesignKind,
        actorId: UUID,
        resolveLens: () -> ReadLens,
        limit: Int = DEFAULT_LIMIT,
        cursor: String? = null,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
    ): DesignListPage {
        if (limit !in 1..MAX_LIMIT) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Limit must be between 1 and $MAX_LIMIT")
        }
        return withContinuityRetry(deadlineMs) {
            val initialLens = resolveLens()
            val pin = compatibility.continuity?.pin(workspaceId)
            val page =
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            PagesAuthoringQueries.queryDesignPage(
                                db,
                                workspaceId,
                                kind,
                                actorId,
                                initialLens,
                                limit,
                                cursor,
                                authoringEnabled,
                            )
                        },
                    ),
                )
            val finalLens = resolveLens()
            if (finalLens != initialLens) {
                // Re-read under narrowed/changed lens before disclosure so stale projection is never leaked.
                val reread =
                    checkNotNull(
                        jdbc.execute(
                            ConnectionCallback { db ->
                                PagesAuthoringQueries.queryDesignPage(
                                    db,
                                    workspaceId,
                                    kind,
                                    actorId,
                                    finalLens,
                                    limit,
                                    cursor,
                                    authoringEnabled,
                                )
                            },
                        ),
                    )
                if (pin != null) compatibility.continuity.revalidate(pin)
                return@withContinuityRetry reread
            }
            if (pin != null) compatibility.continuity.revalidate(pin)
            page
        }
    }

    /** Continuity-fenced versioned detail read with fresh-authority lens enforcement and current deployment requirements. */
    @Suppress("LongParameterList")
    fun getDesign(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        requestedVersion: Int?,
        resolveLens: () -> ReadLens,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
    ): DesignDetailView {
        if (requestedVersion != null && requestedVersion <= 0) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Version must be a positive integer")
        }
        return withContinuityRetry(deadlineMs) {
            val initialLens = resolveLens()
            val pin = compatibility.continuity?.pin(workspaceId)
            val detail =
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            PagesAuthoringQueries.loadDesignDetail(
                                db = db,
                                workspaceId = workspaceId,
                                kind = kind,
                                id = id,
                                requestedVersion = requestedVersion,
                                lens = initialLens,
                                compilation = compilation,
                                compatibility = compatibility,
                                presentation = presentation,
                                authoringEnabled = authoringEnabled,
                            )
                        },
                    ),
                )
            val finalLens = resolveLens()
            if (finalLens != initialLens) {
                val reread =
                    checkNotNull(
                        jdbc.execute(
                            ConnectionCallback { db ->
                                PagesAuthoringQueries.loadDesignDetail(
                                    db = db,
                                    workspaceId = workspaceId,
                                    kind = kind,
                                    id = id,
                                    requestedVersion = requestedVersion,
                                    lens = finalLens,
                                    compilation = compilation,
                                    compatibility = compatibility,
                                    presentation = presentation,
                                    authoringEnabled = authoringEnabled,
                                )
                            },
                        ),
                    )
                if (pin != null) compatibility.continuity.revalidate(pin)
                return@withContinuityRetry reread
            }
            if (pin != null) compatibility.continuity.revalidate(pin)
            detail
        }
    }

    /**
     * Continuity-fenced lookup of an addressed `DISCARDED` version strictly for `GET .../restore?version={v}` (#1354-r2.6).
     * Ordinary `getDesign`, list, sample, and Promoter views remain opaque 404 on `DISCARDED` versions.
     */
    @Suppress("LongParameterList")
    fun getRestoreTarget(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        version: Int,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
        authorize: () -> Unit,
    ): RestoreTargetView {
        if (version <= 0) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Version must be a positive integer")
        }
        return withContinuityRetry(deadlineMs) {
            authorize()
            val pin = compatibility.continuity?.pin(workspaceId)
            val target =
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            PagesAuthoringQueries.loadRestoreTarget(db, workspaceId, kind, id, version)
                        },
                    ),
                )
            authorize()
            if (pin != null) compatibility.continuity.revalidate(pin)
            target
        }
    }

    /**
     * Continuity-fenced visible-version selection for `GET /pages-admin/{ws}/pages/{id}/preview`,
     * using the exact same selector as [LivePreviewCommand] (#1354-r2.7).
     */
    @Suppress("LongParameterList")
    fun getPreviewTarget(
        workspaceId: UUID,
        id: UUID,
        requestedVersion: Int?,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
        resolveAccess: () -> PreviewTargetAccess,
    ): PreviewTargetView {
        if (requestedVersion != null && requestedVersion <= 0) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Version must be a positive integer")
        }
        return withContinuityRetry(deadlineMs) {
            val initialAccess = resolveAccess()
            val pin = compatibility.continuity?.pin(workspaceId)
            val chosen = queryPreviewTarget(workspaceId, id, requestedVersion, initialAccess)
            val finalAccess = resolveAccess()
            val result =
                if (finalAccess != initialAccess) {
                    queryPreviewTarget(workspaceId, id, requestedVersion, finalAccess)
                } else {
                    chosen
                }
            if (pin != null) compatibility.continuity.revalidate(pin)
            result
        }
    }

    /**
     * Resolves an omitted `site_id` for live-preview minting from the selected visible version (#1354-r2.2).
     */
    fun resolvePreviewSiteId(
        workspaceId: UUID,
        id: UUID,
        requestedVersion: Int?,
        access: PreviewTargetAccess,
    ): UUID =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val address = DesignAddress(workspaceId, DesignKind.PAGE, id)
                    val repo = PostgresDesignRepository(db, compatibility, false)
                    PagesAuthoringQueries.resolvePreviewSiteId(
                        db = db,
                        repo = repo,
                        address = address,
                        requestedVersion = requestedVersion,
                        canReadDrafts = access.canReadDrafts,
                        authoringEnabled = authoringEnabled,
                        visiblePageNames = access.visiblePageNames,
                    )
                },
            ),
        )

    private fun queryPreviewTarget(
        workspaceId: UUID,
        id: UUID,
        requestedVersion: Int?,
        access: PreviewTargetAccess,
    ): PreviewTargetView =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val address = DesignAddress(workspaceId, DesignKind.PAGE, id)
                    val repo = PostgresDesignRepository(db, compatibility, false)
                    when (
                        val sel =
                            PagesAuthoringQueries.selectVisiblePreviewVersion(
                                db = db,
                                repo = repo,
                                address = address,
                                requestedVersion = requestedVersion,
                                canReadDrafts = access.canReadDrafts,
                                authoringEnabled = authoringEnabled,
                                visiblePageNames = access.visiblePageNames,
                            )
                    ) {
                        is PagesAuthoringQueries.PreviewVersionSelection.Selected -> {
                            PreviewTargetView(id, sel.version.head.name, sel.version.version, sel.version.digest)
                        }

                        PagesAuthoringQueries.PreviewVersionSelection.AuthoringDisabled -> {
                            throw DatapipelinesException(PagesErrorCodes.PAGE_AUTHORING_DISABLED, "Authoring disabled")
                        }

                        PagesAuthoringQueries.PreviewVersionSelection.NotFound -> {
                            throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Page not found")
                        }
                    }
                },
            ),
        )

    /** Read-only continuity-fenced validation (`POST /{family}/validate`). Zero writes, zero reservations, zero probes. */
    fun validateDesign(
        workspaceId: UUID,
        kind: DesignKind,
        rawBodyBytes: ByteArray,
        deadlineMs: Long = DEFAULT_READ_DEADLINE_MS,
        beforeDisclosure: () -> Unit,
    ): DesignValidationView {
        checkDesignByteLimit(rawBodyBytes)
        return withContinuityRetry(deadlineMs) {
            beforeDisclosure()
            val pin = compatibility.continuity?.pin(workspaceId)
            val address = DesignAddress(workspaceId, kind, UUID.randomUUID())
            val result =
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            compilation.compile(db, address, DesignOperation.VALIDATE, BodyOrigin.SUBMITTED, rawBodyBytes)
                        },
                    ),
                )
            val view = toValidationView(result)
            beforeDisclosure()
            if (pin != null) compatibility.continuity.revalidate(pin)
            view
        }
    }

    /** Creates a new page or shape draft (`POST /{family}`). */
    fun createDesign(
        workspaceId: UUID,
        kind: DesignKind,
        actorId: UUID,
        rawBodyBytes: ByteArray,
        authorizeWrite: () -> Unit,
    ): DesignMutationReceiptView {
        authorizeWrite()
        checkDesignByteLimit(rawBodyBytes)
        val id = UUID.randomUUID()
        val address = DesignAddress(workspaceId, kind, id)
        val head = designCommands.save(DesignEdit(address, actorId, expectedDigest = null), rawBodyBytes, authorizeWrite)
        return PagesAuthoringQueries.buildSaveReceipt(jdbc, workspaceId, kind, head)
    }

    /** Replaces an existing page or shape draft, or opens a new draft on a released design (`PUT /{family}/{id}`). */
    @Suppress("LongParameterList")
    fun replaceDesign(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        actorId: UUID,
        rawBodyBytes: ByteArray,
        expectedHash: String?,
        authorizeWrite: () -> Unit,
    ): DesignMutationReceiptView {
        authorizeWrite()
        checkDesignByteLimit(rawBodyBytes)
        val address = DesignAddress(workspaceId, kind, id)
        val edit = DesignEdit(address, actorId, expectedDigest = expectedHash, existing = true)
        val head = designCommands.save(edit, rawBodyBytes, authorizeWrite)
        return PagesAuthoringQueries.buildSaveReceipt(jdbc, workspaceId, kind, head)
    }

    /** Executes one of the five lifecycle verbs for a page or shape version (B 236, 249-250, 532, 540-542, 554). */
    @Suppress("LongParameterList", "ReturnCount")
    fun lifecycleTransition(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        expectedHash: String,
        expectedRevision: Long,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        probeInputs: Map<String, String>?,
        actorId: UUID,
        beforeTransitionCommit: (() -> Unit)? = null,
        authorizeWrite: () -> Unit,
    ): DesignLifecycleReceiptView {
        authorizeWrite()
        val address = DesignAddress(workspaceId, kind, id)
        val expected = ExpectedDesign(version, expectedHash, expectedRevision)
        if (kind == DesignKind.SHAPE) {
            val receipt = selectionService.commit(SelectionCommand(address, verb, expected, actorId, beforeWrite = authorizeWrite))
            return DesignLifecycleReceiptView(receipt.id, receipt.currentVersion, receipt.designRevision)
        }
        return pageLifecycleTransition(
            address = address,
            verb = verb,
            expected = expected,
            expectedSiteRevision = expectedSiteRevision,
            exposeFirst = exposeFirst,
            probeInputs = probeInputs,
            actorId = actorId,
            beforeTransitionCommit = beforeTransitionCommit,
            authorizeWrite = authorizeWrite,
        )
    }

    private inline fun <T> withContinuityRetry(
        deadlineMs: Long,
        attempt: () -> T,
    ): T {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(deadlineMs.coerceAtLeast(1L))
        while (true) {
            try {
                return attempt()
            } catch (_: WitnessHeadChangedException) {
                if (System.nanoTime() >= deadlineNanos) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Continuity moving at request deadline")
                }
            }
        }
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun pageLifecycleTransition(
        address: DesignAddress,
        verb: DesignTransition,
        expected: ExpectedDesign,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        probeInputs: Map<String, String>?,
        actorId: UUID,
        beforeTransitionCommit: (() -> Unit)?,
        authorizeWrite: () -> Unit,
    ): DesignLifecycleReceiptView {
        val siteState = readPageSiteState(address.workspaceId, address.id)
        validatePreTransitionSiteRevision(verb, exposeFirst, siteState, expectedSiteRevision)
        authorizeWrite()
        if (verb == DesignTransition.RELEASE) {
            return releasePageAtomic(
                address,
                expected,
                siteState,
                expectedSiteRevision,
                exposeFirst,
                probeInputs,
                actorId,
                beforeTransitionCommit,
                authorizeWrite,
            )
        }
        if (verb == DesignTransition.SWITCH) {
            return switchPageAtomic(
                address,
                expected,
                siteState,
                expectedSiteRevision,
                probeInputs,
                actorId,
                beforeTransitionCommit,
                authorizeWrite,
            )
        }
        val receipt =
            selectionService.commit(
                SelectionCommand(
                    address = address,
                    operation = verb,
                    expected = expected,
                    actor = actorId,
                    probeInputs = probeInputs,
                    beforeWrite = authorizeWrite,
                ),
            )
        val afterSite = readPageSiteState(address.workspaceId, address.id)
        return DesignLifecycleReceiptView(
            id = receipt.id,
            currentVersion = receipt.currentVersion,
            designRevision = receipt.designRevision,
            exposedVersion = afterSite?.exposedVersion,
            siteRevision = afterSite?.revision,
            unmetRequirements =
                PagesAuthoringQueries.computeUnmetRequirements(
                    jdbc,
                    compilation,
                    compatibility,
                    presentation,
                    authoringEnabled,
                    address,
                    receipt.currentVersion,
                ),
        )
    }

    private fun validatePreTransitionSiteRevision(
        verb: DesignTransition,
        exposeFirst: Boolean,
        siteState: PageSiteState?,
        expectedSiteRevision: Long?,
    ) {
        val requiresSiteRevision =
            (verb == DesignTransition.RELEASE && exposeFirst && siteState != null) ||
                (verb == DesignTransition.SWITCH && siteState?.exposedVersion != null)
        if (requiresSiteRevision && expectedSiteRevision == null) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_INVALID_REQUEST,
                "Field 'expected_site_revision' is required for coupled site transition",
                mapOf("field" to "expected_site_revision"),
            )
        }
        if (requiresSiteRevision && expectedSiteRevision != siteState.revision) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
        }
    }

    @Suppress("LongParameterList")
    private fun releasePageAtomic(
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState?,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        probeInputs: Map<String, String>?,
        actorId: UUID,
        beforeTransitionCommit: (() -> Unit)?,
        authorizeWrite: () -> Unit,
    ): DesignLifecycleReceiptView {
        val approvedSources = siteState?.let { loadApprovedSourcesForSite(address.workspaceId, it.siteId) }
        val command =
            SelectionCommand(
                address = address,
                operation = DesignTransition.RELEASE,
                expected = expected,
                actor = actorId,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
                beforeTransitionCommit = beforeTransitionCommit,
                beforeWrite = authorizeWrite,
            )
        val coupled =
            selectionService.commitCoupledPage(command) { candidate ->
                buildReleaseSitePlan(address, expected, siteState, expectedSiteRevision, exposeFirst, candidate)
            }
        return DesignLifecycleReceiptView(
            id = coupled.head.address.id,
            currentVersion = coupled.head.currentVersion,
            designRevision = coupled.head.revision,
            exposedVersion = coupled.exposedVersion,
            siteRevision = coupled.siteRevision,
            unmetRequirements = coupled.unmetRequirements,
        )
    }

    @Suppress("LongParameterList")
    private fun buildReleaseSitePlan(
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState?,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        candidate: CompileResult.Compiled,
    ): CoupledSiteTransitionPlan {
        val unmet =
            candidate.plan
                ?.let(presentation::unmetRequirements)
                .orEmpty()
                .map { it.setting }
                .distinct()
        val coupleFirstExposure = exposeFirst && siteState != null && siteState.exposedVersion == null
        return CoupledSiteTransitionPlan(
            preProbeCheck = { db ->
                if (coupleFirstExposure && expectedSiteRevision != null) {
                    requireSiteRevision(db, address.workspaceId, siteState.siteId, expectedSiteRevision)
                }
            },
            previewCheck = { db, compiled ->
                if (coupleFirstExposure && expectedSiteRevision != null) {
                    requireSiteRevision(db, address.workspaceId, siteState.siteId, expectedSiteRevision)
                    if (unmet.isEmpty() &&
                        isFirstExposurePolicyApproved(address, siteState.siteId, expected.version, compiled.design.digest)
                    ) {
                        val route = requireNotNull(compiled.design.pageSummary).route
                        checkRouteSkeletonFree(db, siteState.siteId, address.id, routeSkeleton(route))
                    }
                }
            },
            applyInTransaction = { db, finalCompiled, head ->
                applyReleaseSiteInTx(db, address, expected, siteState, expectedSiteRevision, exposeFirst, finalCompiled, head)
            },
        )
    }

    @Suppress("LongParameterList", "ReturnCount")
    private fun applyReleaseSiteInTx(
        db: Connection,
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState?,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        finalCompiled: CompileResult.Compiled,
        head: co.datapipelines.pages.DesignHead,
    ): CoupledPageTransition {
        val finalUnmet =
            finalCompiled.plan
                ?.let(presentation::unmetRequirements)
                .orEmpty()
                .map { it.setting }
                .distinct()
        val currentSite = PagesAuthoringQueries.readPageSiteStateInTx(db, address.workspaceId, address.id)
        val canExpose = exposeFirst && siteState != null && currentSite != null && currentSite.exposedVersion == null
        if (!canExpose) {
            return CoupledPageTransition(head, currentSite?.exposedVersion, currentSite?.revision, null, finalUnmet)
        }
        val targetRev =
            expectedSiteRevision
                ?: throw DatapipelinesException(
                    PagesErrorCodes.PAGE_INVALID_REQUEST,
                    "Field 'expected_site_revision' is required when expose_first is true",
                    mapOf("field" to "expected_site_revision"),
                )
        requireSiteRevision(db, address.workspaceId, siteState.siteId, targetRev)
        if (finalUnmet.isNotEmpty()) {
            return CoupledPageTransition(head, null, targetRev, null, finalUnmet)
        }
        if (!isFirstExposurePolicyApproved(address, siteState.siteId, expected.version, finalCompiled.design.digest)) {
            return CoupledPageTransition(head, null, targetRev, null, listOf("policy"))
        }
        val route = requireNotNull(finalCompiled.design.pageSummary).route
        val nextRev =
            upsertSiteRouteAndAdvanceRevision(db, address.workspaceId, siteState.siteId, address.id, expected.version, route, targetRev)
        return CoupledPageTransition(head, expected.version, nextRev, nextRev, emptyList())
    }

    @Suppress("LongParameterList")
    private fun switchPageAtomic(
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState?,
        expectedSiteRevision: Long?,
        probeInputs: Map<String, String>?,
        actorId: UUID,
        beforeTransitionCommit: (() -> Unit)?,
        authorizeWrite: () -> Unit,
    ): DesignLifecycleReceiptView {
        val isExposed = siteState?.exposedVersion != null
        val approvedSources = if (isExposed) loadApprovedSourcesForSite(address.workspaceId, siteState.siteId) else null
        val command =
            SelectionCommand(
                address = address,
                operation = DesignTransition.SWITCH,
                expected = expected,
                actor = actorId,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
                beforeTransitionCommit = beforeTransitionCommit,
                beforeWrite = authorizeWrite,
            )
        val coupled =
            selectionService.commitCoupledPage(command, runProbeOnSwitch = isExposed) { candidate ->
                if (isExposed) {
                    val reqRev = checkNotNull(expectedSiteRevision)
                    buildExposedSwitchSitePlan(address, expected, siteState, reqRev, candidate)
                } else {
                    buildUnexposedSwitchPlan(address)
                }
            }
        return DesignLifecycleReceiptView(
            id = coupled.head.address.id,
            currentVersion = coupled.head.currentVersion,
            designRevision = coupled.head.revision,
            exposedVersion = coupled.exposedVersion,
            siteRevision = coupled.siteRevision,
            unmetRequirements = coupled.unmetRequirements,
        )
    }

    private fun buildExposedSwitchSitePlan(
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState,
        expectedSiteRevision: Long,
        candidate: CompileResult.Compiled,
    ): CoupledSiteTransitionPlan {
        val unmet =
            candidate.plan
                ?.let(presentation::unmetRequirements)
                .orEmpty()
                .map { it.setting }
                .distinct()
        return CoupledSiteTransitionPlan(
            preProbeCheck = { db ->
                if (unmet.isNotEmpty()) {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                        "Missing local deployment requirements: ${unmet.joinToString()}",
                        mapOf("requirements" to unmet),
                    )
                }
                checkProtectedSelection(address, expected.version, expected.digest)
                requireSiteRevision(db, address.workspaceId, siteState.siteId, expectedSiteRevision)
                val route = requireNotNull(candidate.design.pageSummary).route
                checkRouteSkeletonFree(db, siteState.siteId, address.id, routeSkeleton(route))
            },
            previewCheck = { db, compiled ->
                requireSiteRevision(db, address.workspaceId, siteState.siteId, expectedSiteRevision)
                val route = requireNotNull(compiled.design.pageSummary).route
                checkRouteSkeletonFree(db, siteState.siteId, address.id, routeSkeleton(route))
            },
            applyInTransaction = { db, finalCompiled, head ->
                val finalUnmet =
                    finalCompiled.plan
                        ?.let(presentation::unmetRequirements)
                        .orEmpty()
                        .map { it.setting }
                        .distinct()
                if (finalUnmet.isNotEmpty()) {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                        "Missing local deployment requirements: ${finalUnmet.joinToString()}",
                        mapOf("requirements" to finalUnmet),
                    )
                }
                checkProtectedSelection(address, expected.version, finalCompiled.design.digest)
                requireSiteRevision(db, address.workspaceId, siteState.siteId, expectedSiteRevision)
                val route = requireNotNull(finalCompiled.design.pageSummary).route
                val nextRev =
                    upsertSiteRouteAndAdvanceRevision(
                        db,
                        address.workspaceId,
                        siteState.siteId,
                        address.id,
                        expected.version,
                        route,
                        expectedSiteRevision,
                    )
                CoupledPageTransition(head, expected.version, nextRev, nextRev, emptyList())
            },
        )
    }

    private fun buildUnexposedSwitchPlan(address: DesignAddress): CoupledSiteTransitionPlan =
        CoupledSiteTransitionPlan(
            previewCheck = { db, _ ->
                if (hasActiveSiteRoute(db, address.workspaceId, address.id)) {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_CONFLICT,
                        "Page became exposed concurrently; expected_site_revision is required",
                    )
                }
            },
            applyInTransaction = { db, finalCompiled, head ->
                if (hasActiveSiteRoute(db, address.workspaceId, address.id)) {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_CONFLICT,
                        "Page became exposed concurrently; expected_site_revision is required",
                    )
                }
                val afterSite = PagesAuthoringQueries.readPageSiteStateInTx(db, address.workspaceId, address.id)
                val finalUnmet =
                    finalCompiled.plan
                        ?.let(presentation::unmetRequirements)
                        .orEmpty()
                        .map { it.setting }
                        .distinct()
                CoupledPageTransition(head, afterSite?.exposedVersion, afterSite?.revision, null, finalUnmet)
            },
        )

    private fun hasActiveSiteRoute(
        db: Connection,
        workspaceId: UUID,
        pageId: UUID,
    ): Boolean =
        db.prepareStatement("SELECT 1 FROM site_routes WHERE workspace_id = ? AND page_id = ? AND active").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, pageId)
            st.executeQuery().use { it.next() }
        }

    @Suppress("LongParameterList")
    private fun upsertSiteRouteAndAdvanceRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        route: String,
        expectedSiteRevision: Long,
    ): Long {
        val skeleton = routeSkeleton(route)
        checkRouteSkeletonFree(db, siteId, pageId, skeleton)
        db
            .prepareStatement(
                """
                INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
                VALUES (?, ?, ?, ?, ?, ?, true)
                ON CONFLICT (site_id, page_id)
                DO UPDATE SET exposed_version = EXCLUDED.exposed_version,
                              route = EXCLUDED.route,
                              skeleton = EXCLUDED.skeleton,
                              active = true
                """.trimIndent(),
            ).use { st ->
                var i = 1
                st.setObject(i++, workspaceId)
                st.setObject(i++, siteId)
                st.setObject(i++, pageId)
                st.setInt(i++, version)
                st.setString(i++, route)
                st.setString(i, skeleton)
                st.executeUpdate()
            }
        val nextRev = expectedSiteRevision + 1L
        db.prepareStatement("UPDATE sites SET revision = ? WHERE workspace_id = ? AND id = ?").use { st ->
            var i = 1
            st.setLong(i++, nextRev)
            st.setObject(i++, workspaceId)
            st.setObject(i, siteId)
            check(st.executeUpdate() == 1)
        }
        return nextRev
    }

    private fun isFirstExposurePolicyApproved(
        address: DesignAddress,
        siteId: UUID,
        releasedVersion: Int,
        digest: String,
    ): Boolean =
        policyPort.check(
            PolicyRequest(
                workspaceId = address.workspaceId.toString(),
                scope = siteId.toString(),
                operation = AuthorityOperation.ACTIVATE,
                channel = PagesChannel.REST,
                purpose = ReadPurpose.SITE_READ,
                resource = DesignPin("page", address.id.toString(), releasedVersion, released = true, digest = digest),
                policyPins = emptyList(),
            ),
        ) is PolicyDecision.Approved

    private fun checkProtectedSelection(
        address: DesignAddress,
        version: Int,
        digest: String,
    ) {
        val pin = DesignPin(address.kind.name.lowercase(), address.id.toString(), version, released = true, digest = digest)
        val decision =
            protectedSelection.classify(
                SelectionRequest(
                    workspaceId = address.workspaceId.toString(),
                    mode = SelectionMode.DIRECT,
                    channel = PagesChannel.REST,
                    candidate = pin,
                    resultingGraph = listOf(pin),
                    retainedSelections = emptyList(),
                    preparedGrants = emptyList(),
                    observedRevisions = emptyMap(),
                ),
            )
        val failure =
            when (decision) {
                SelectionDecision.Allowed -> {
                    null
                }

                is SelectionDecision.ActivationConflict -> {
                    DatapipelinesException(
                        PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT,
                        "Direct selection refused by protected selection guard",
                    )
                }

                is SelectionDecision.UnresolvedRequirement -> {
                    DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, decision.requirement)
                }

                SelectionDecision.ProviderUnavailable -> {
                    DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Protected selection provider unavailable")
                }
            }
        if (failure != null) throw failure
    }

    private fun checkRouteSkeletonFree(
        db: Connection,
        siteId: UUID,
        pageId: UUID,
        skeleton: String,
    ) {
        val sql = "SELECT 1 FROM site_routes WHERE site_id = ? AND skeleton = ? AND active AND page_id <> ?"
        val taken =
            db.prepareStatement(sql).use { st ->
                var i = 1
                st.setObject(i++, siteId)
                st.setString(i++, skeleton)
                st.setObject(i, pageId)
                st.executeQuery().use { it.next() }
            }
        if (taken) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Route skeleton already active on site")
    }

    private fun requireSiteRevision(
        db: Connection,
        workspaceId: UUID,
        siteId: UUID,
        expectedRevision: Long,
    ) {
        db.prepareStatement("SELECT revision FROM sites WHERE workspace_id = ? AND id = ? FOR UPDATE").use { st ->
            st.setObject(1, workspaceId)
            st.setObject(2, siteId)
            st.executeQuery().use { rs ->
                if (!rs.next()) throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Site not found")
                if (rs.getLong("revision") != expectedRevision) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
                }
            }
        }
    }

    private fun checkDesignByteLimit(bytes: ByteArray) {
        if (bytes.size.toLong() > limits.maxDesignBytes) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                "Design exceeds ${LimitSetting.MAX_DESIGN_BYTES.key}",
                mapOf("setting" to LimitSetting.MAX_DESIGN_BYTES.key, "limit_bytes" to limits.maxDesignBytes),
            )
        }
    }

    private fun toValidationView(result: CompileResult): DesignValidationView =
        when (result) {
            is CompileResult.Compiled -> {
                val declared = result.requirements.map { it.setting }
                val unmet =
                    result.plan
                        ?.let(presentation::unmetRequirements)
                        .orEmpty()
                        .map { it.setting }
                val reqs = (declared + unmet).distinct().sorted()
                DesignValidationView(valid = true, issues = emptyList(), requirements = reqs)
            }

            is CompileResult.Invalid -> {
                DesignValidationView(valid = false, issues = result.issues.map(::issueToMap), requirements = emptyList())
            }

            is CompileResult.Conflict -> {
                DesignValidationView(valid = false, issues = result.issues.map(::issueToMap), requirements = emptyList())
            }

            is CompileResult.Incompatible -> {
                DesignValidationView(valid = false, issues = result.issues.map(::issueToMap), requirements = emptyList())
            }

            is CompileResult.LimitRefused -> {
                throw DatapipelinesException(
                    PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                    "Design exceeds ${result.setting.key}",
                    mapOf("setting" to result.setting.key),
                )
            }

            CompileResult.ProviderUnavailable -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Source metadata unavailable")
            }
        }

    private fun readPageSiteState(
        workspaceId: UUID,
        pageId: UUID,
    ): PageSiteState? = jdbc.execute(ConnectionCallback { db -> PagesAuthoringQueries.readPageSiteStateInTx(db, workspaceId, pageId) })

    private fun loadApprovedSourcesForSite(
        workspaceId: UUID,
        siteId: UUID,
    ): Map<String, UUID> = PagesDeliveryServiceSupport.loadApprovedPipelineSources(jdbc, workspaceId, siteId)

    companion object {
        const val DEFAULT_LIMIT = 20
        const val MAX_LIMIT = 100
        const val DEFAULT_READ_DEADLINE_MS = 3_000L

        fun issueToMap(issue: DesignIssue): Map<String, Any?> =
            buildMap {
                put("code", issue.code)
                put("path", issue.path)
                put("message", issue.message)
                issue.instance?.let { put("component_id", it) }
            }

        fun routeSkeleton(route: String): String = route.replace(Regex("\\{[^/]+\\}"), "{}")
    }
}
