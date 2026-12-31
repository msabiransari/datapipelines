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
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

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

/**
 * Shared Application orchestration for System JSON and UI design authoring, validation, catalog reads,
 * and lifecycle verbs (`release`, `switch`, `discard`, `restore`, `purge`) (#1354 A1/A2).
 */
@Suppress("LongParameterList", "TooManyFunctions")
class PagesAuthoringService(
    private val jdbc: JdbcOperations,
    private val designCommands: DesignCommands,
    private val selectionService: SelectionService,
    private val compilation: DesignCompilation,
    private val compatibility: DesignCompatibility,
    private val writer: DesignWriter,
    private val policyPort: PolicyPort,
    private val protectedSelection: ProtectedSelectionPort,
    private val limits: DesignLimits,
    private val presentation: PagesPresentation,
    private val authoringEnabled: Boolean,
) {
    /**
     * Continuity-fenced catalog read (B 231, 439, 486-488).
     * Never consults promotion targets; pins ready before reading and rechecks immediately before disclosure.
     */
    fun catalog(
        workspaceId: UUID,
        beforeDisclosure: () -> Unit = {},
    ): PagesCatalogView {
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
        return result
    }

    /** Continuity-fenced paginated list of pages or shapes ordered by ID with caller/lens-bound cursor. */
    @Suppress("LongParameterList")
    fun listDesigns(
        workspaceId: UUID,
        kind: DesignKind,
        actorId: UUID,
        lens: ReadLens,
        limit: Int = DEFAULT_LIMIT,
        cursor: String? = null,
        beforeDisclosure: () -> Unit = {},
    ): DesignListPage {
        if (limit !in 1..MAX_LIMIT) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Limit must be between 1 and $MAX_LIMIT")
        }
        val pin = compatibility.continuity?.pin(workspaceId)
        val page =
            checkNotNull(
                jdbc.execute(
                    ConnectionCallback { db ->
                        PagesAuthoringQueries.queryDesignPage(db, workspaceId, kind, actorId, lens, limit, cursor, authoringEnabled)
                    },
                ),
            )
        beforeDisclosure()
        if (pin != null) compatibility.continuity.revalidate(pin)
        return page
    }

    /** Continuity-fenced versioned detail read with lens enforcement and current deployment requirements. */
    @Suppress("LongParameterList")
    fun getDesign(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        requestedVersion: Int?,
        lens: ReadLens,
        beforeDisclosure: () -> Unit = {},
    ): DesignDetailView {
        if (requestedVersion != null && requestedVersion <= 0) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Version must be a positive integer")
        }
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
                            lens = lens,
                            compilation = compilation,
                            compatibility = compatibility,
                            presentation = presentation,
                            authoringEnabled = authoringEnabled,
                        )
                    },
                ),
            )
        beforeDisclosure()
        if (pin != null) compatibility.continuity.revalidate(pin)
        return detail
    }

    /** Read-only continuity-fenced validation (`POST /{family}/validate`). Zero writes, zero reservations, zero probes. */
    fun validateDesign(
        workspaceId: UUID,
        kind: DesignKind,
        rawBodyBytes: ByteArray,
        beforeDisclosure: () -> Unit = {},
    ): DesignValidationView {
        checkDesignByteLimit(rawBodyBytes)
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
        return view
    }

    /** Creates a new page or shape draft (`POST /{family}`). */
    fun createDesign(
        workspaceId: UUID,
        kind: DesignKind,
        actorId: UUID,
        rawBodyBytes: ByteArray,
    ): DesignMutationReceiptView {
        checkDesignByteLimit(rawBodyBytes)
        val id = UUID.randomUUID()
        val address = DesignAddress(workspaceId, kind, id)
        val head = designCommands.save(DesignEdit(address, actorId, expectedDigest = null), rawBodyBytes)
        return PagesAuthoringQueries.buildSaveReceipt(jdbc, workspaceId, kind, head)
    }

    /** Replaces an existing page or shape draft, or opens a new draft on a released design (`PUT /{family}/{id}`). */
    fun replaceDesign(
        workspaceId: UUID,
        kind: DesignKind,
        id: UUID,
        actorId: UUID,
        rawBodyBytes: ByteArray,
        expectedHash: String?,
    ): DesignMutationReceiptView {
        checkDesignByteLimit(rawBodyBytes)
        val address = DesignAddress(workspaceId, kind, id)
        val head = designCommands.save(DesignEdit(address, actorId, expectedDigest = expectedHash), rawBodyBytes)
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
    ): DesignLifecycleReceiptView {
        val address = DesignAddress(workspaceId, kind, id)
        val expected = ExpectedDesign(version, expectedHash, expectedRevision)
        if (kind == DesignKind.SHAPE) {
            val receipt = selectionService.commit(SelectionCommand(address, verb, expected, actorId))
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
        )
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
    ): DesignLifecycleReceiptView {
        val siteState = readPageSiteState(address.workspaceId, address.id)
        validatePreTransitionSiteRevision(verb, exposeFirst, siteState, expectedSiteRevision)
        if (verb == DesignTransition.SWITCH && siteState?.exposedVersion != null) {
            val requiredRev =
                expectedSiteRevision
                    ?: throw DatapipelinesException(
                        PagesErrorCodes.PAGE_CONFLICT,
                        "Expected site revision required for exposed page switch",
                    )
            return switchExposedPage(address, expected, siteState, requiredRev, probeInputs, actorId)
        }
        val approvedSources = siteState?.let { loadApprovedSourcesForSite(address.workspaceId, it.siteId) }
        val receipt =
            selectionService.commit(
                SelectionCommand(
                    address = address,
                    operation = verb,
                    expected = expected,
                    actor = actorId,
                    probeInputs = probeInputs,
                    approvedSources = approvedSources,
                ),
            )
        if (shouldAttemptFirstExposure(verb, exposeFirst, siteState)) {
            return attemptFirstExposure(address, receipt, checkNotNull(siteState), expectedSiteRevision, probeInputs)
        }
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
        val stale =
            verb == DesignTransition.RELEASE &&
                exposeFirst &&
                siteState != null &&
                expectedSiteRevision != null &&
                expectedSiteRevision != siteState.revision
        if (stale) throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Stale site revision")
    }

    private fun shouldAttemptFirstExposure(
        verb: DesignTransition,
        exposeFirst: Boolean,
        siteState: PageSiteState?,
    ): Boolean = verb == DesignTransition.RELEASE && exposeFirst && siteState?.exposedVersion == null && siteState != null

    @Suppress("LongParameterList", "ReturnCount")
    private fun switchExposedPage(
        address: DesignAddress,
        expected: ExpectedDesign,
        siteState: PageSiteState,
        expectedSiteRevision: Long,
        probeInputs: Map<String, String>?,
        actorId: UUID,
    ): DesignLifecycleReceiptView {
        val candidate = loadAndCompileStoredPage(address, expected.version, expected.digest)
        val plan = requireNotNull(candidate.plan)
        val unmet = presentation.unmetRequirements(plan).map { it.setting }.distinct()
        if (unmet.isNotEmpty()) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_REQUIREMENT_MISSING,
                "Missing local deployment requirements: ${unmet.joinToString()}",
                mapOf("requirements" to unmet),
            )
        }
        checkProtectedSelection(address, expected.version, expected.digest)
        val approvedSources = loadApprovedSourcesForSite(address.workspaceId, siteState.siteId)
        return compilation
            .runReleaseProbe(
                address = address,
                compiled = candidate,
                probeInputs = probeInputs,
                approvedSources = approvedSources,
            ).use { session ->
                val designReceipt = selectionService.commit(SelectionCommand(address, DesignTransition.SWITCH, expected, actorId))
                val newSiteRev =
                    commitSiteRouteVersion(
                        workspaceId = address.workspaceId,
                        siteId = siteState.siteId,
                        pageId = address.id,
                        version = expected.version,
                        route = requireNotNull(candidate.design.pageSummary).route,
                        expectedSiteRevision = expectedSiteRevision,
                        verifyFinal = { compilation.verifyFinalReleaseAuthority(address, candidate, session) },
                    )
                DesignLifecycleReceiptView(
                    id = designReceipt.id,
                    currentVersion = designReceipt.currentVersion,
                    designRevision = designReceipt.designRevision,
                    exposedVersion = expected.version,
                    siteRevision = newSiteRev,
                )
            }
    }

    @Suppress("ReturnCount")
    private fun attemptFirstExposure(
        address: DesignAddress,
        receipt: DesignReceipt,
        siteState: PageSiteState,
        expectedSiteRevision: Long?,
        probeInputs: Map<String, String>?,
    ): DesignLifecycleReceiptView {
        val releasedVersion = receipt.currentVersion ?: return DesignLifecycleReceiptView(receipt.id, null, receipt.designRevision)
        val compiled = loadAndCompileStoredPage(address, releasedVersion, expectedDigest = null)
        val unmet = presentation.unmetRequirements(requireNotNull(compiled.plan)).map { it.setting }.distinct()
        if (unmet.isNotEmpty()) {
            return unexposedReceipt(receipt, releasedVersion, siteState.revision, unmet)
        }
        if (!isFirstExposurePolicyApproved(address, siteState.siteId, releasedVersion, compiled.design.digest)) {
            return unexposedReceipt(receipt, releasedVersion, siteState.revision, listOf("policy"))
        }
        val targetRev = expectedSiteRevision ?: siteState.revision
        val approvedSources = loadApprovedSourcesForSite(address.workspaceId, siteState.siteId)
        val newSiteRev =
            compilation.runReleaseProbe(address, compiled, probeInputs, approvedSources).use { session ->
                commitSiteRouteVersion(
                    workspaceId = address.workspaceId,
                    siteId = siteState.siteId,
                    pageId = address.id,
                    version = releasedVersion,
                    route = requireNotNull(compiled.design.pageSummary).route,
                    expectedSiteRevision = targetRev,
                    verifyFinal = { compilation.verifyFinalReleaseAuthority(address, compiled, session) },
                )
            }
        return DesignLifecycleReceiptView(
            id = receipt.id,
            currentVersion = releasedVersion,
            designRevision = receipt.designRevision,
            exposedVersion = releasedVersion,
            siteRevision = newSiteRev,
        )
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

    private fun unexposedReceipt(
        receipt: DesignReceipt,
        releasedVersion: Int,
        siteRevision: Long,
        unmet: List<String>,
    ): DesignLifecycleReceiptView =
        DesignLifecycleReceiptView(
            id = receipt.id,
            currentVersion = releasedVersion,
            designRevision = receipt.designRevision,
            exposedVersion = null,
            siteRevision = siteRevision,
            unmetRequirements = unmet,
        )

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

    private fun loadAndCompileStoredPage(
        address: DesignAddress,
        version: Int,
        expectedDigest: String?,
    ): CompileResult.Compiled =
        checkNotNull(
            jdbc.execute(
                ConnectionCallback { db ->
                    val repo = PostgresDesignRepository(db, compatibility, authoringEnabled)
                    val saved =
                        repo.find(address, version)
                            ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Page version not found")
                    if (expectedDigest != null && saved.digest != expectedDigest) {
                        throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Page digest changed")
                    }
                    when (val res = compilation.compile(db, address, DesignOperation.RELEASE, BodyOrigin.STORED, saved.canonical)) {
                        is CompileResult.Compiled -> {
                            res
                        }

                        is CompileResult.LimitRefused -> {
                            throw DatapipelinesException(
                                PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                                "Page exceeds ${res.setting.key}",
                                mapOf("setting" to res.setting.key),
                            )
                        }

                        is CompileResult.Invalid -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        is CompileResult.Conflict -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        is CompileResult.Incompatible -> {
                            throw DesignRefusal(res.code, res.issues)
                        }

                        CompileResult.ProviderUnavailable -> {
                            throw DatapipelinesException(PagesErrorCodes.PAGE_UNAVAILABLE, "Source metadata unavailable")
                        }
                    }
                },
            ),
        )

    @Suppress("LongParameterList")
    private fun commitSiteRouteVersion(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        version: Int,
        route: String,
        expectedSiteRevision: Long,
        verifyFinal: () -> Unit,
    ): Long {
        val skeleton = routeSkeleton(route)
        return writer.site(
            workspaceId,
            preview = { db ->
                verifyFinal()
                requireSiteRevision(db, workspaceId, siteId, expectedSiteRevision)
                checkRouteSkeletonFree(db, siteId, pageId, skeleton)
            },
        ) { db ->
            verifyFinal()
            requireSiteRevision(db, workspaceId, siteId, expectedSiteRevision)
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
            nextRev
        }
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
