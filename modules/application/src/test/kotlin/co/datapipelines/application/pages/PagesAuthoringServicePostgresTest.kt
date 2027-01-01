package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignStatus
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.LivePreviewModeAuthorizationPort
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PreviewConsumeResult
import co.datapipelines.pages.PreviewCookieResult
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionImpact
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.nio.file.Path
import java.util.UUID

/**
 * Enrolled PostgreSQL tests for [PagesAuthoringService], [PagesAuthoringQueries], and [LivePreviewCommand]
 * working-mode/continuity seams (#1354).
 */
class PagesAuthoringServicePostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val tx = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspaceId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private lateinit var rig: EnrolledWriterRig

    @BeforeEach
    fun setUp() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Authoring')", workspaceId, "pa-$workspaceId")
        rig = EnrolledWriterRig(root, jdbc, tx)
        rig.change(workspaceId)
    }

    @Test
    fun `catalog, validate, create, replace, list pagination, lens filtering, and detail reads work end to end`() {
        val svc = authoringService()
        val catalog = svc.catalog(workspaceId) {}
        catalog.formatVersion shouldBe 1
        catalog.layouts.isNotEmpty() shouldBe true
        catalog.components.isNotEmpty() shouldBe true

        val valid = svc.validateDesign(workspaceId, DesignKind.SHAPE, shapeBody("Faq").toByteArray()) {}
        valid.valid shouldBe true

        val invalid = svc.validateDesign(workspaceId, DesignKind.SHAPE, """{"name":"Bad"}""".toByteArray()) {}
        invalid.valid shouldBe false
        invalid.issues.isNotEmpty() shouldBe true

        shouldThrow<DatapipelinesException> {
            svc.validateDesign(workspaceId, DesignKind.SHAPE, ByteArray(1_048_577) { ' '.code.toByte() }) {}
        }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED

        val s1 = svc.createDesign(workspaceId, DesignKind.SHAPE, actorId, shapeBody("ShapeA").toByteArray()) {}
        val s2 = svc.createDesign(workspaceId, DesignKind.SHAPE, actorId, shapeBody("ShapeB").toByteArray()) {}
        val replaced = svc.replaceDesign(workspaceId, DesignKind.SHAPE, s1.id, actorId, shapeBody("ShapeA").toByteArray(), s1.hash) {}
        replaced.version shouldBe s1.version

        val page1 = svc.listDesigns(workspaceId, DesignKind.SHAPE, actorId, { ReadLens.Everything }, limit = 1)
        page1.items.size shouldBe 1
        page1.nextCursor shouldNotBe null
        val page2 = svc.listDesigns(workspaceId, DesignKind.SHAPE, actorId, { ReadLens.Everything }, limit = 1, cursor = page1.nextCursor)
        page2.items.size shouldBe 1
        page2.nextCursor shouldBe null

        shouldThrow<DatapipelinesException> {
            svc.listDesigns(workspaceId, DesignKind.SHAPE, actorId, { ReadLens.Everything }, limit = 0)
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> {
            svc.getDesign(workspaceId, DesignKind.SHAPE, s1.id, requestedVersion = 0, resolveLens = { ReadLens.Everything })
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST

        // Release s1 so promoter lens sees only released ShapeA and hides draft ShapeB.
        svc.lifecycleTransition(
            workspaceId,
            DesignKind.SHAPE,
            s1.id,
            DesignTransition.RELEASE,
            1,
            replaced.hash,
            replaced.revision,
            null,
            false,
            null,
            actorId,
        ) {}
        val promoterList = svc.listDesigns(workspaceId, DesignKind.SHAPE, actorId, { ReadLens.Only(setOf("ShapeA")) }, limit = 10)
        promoterList.items.map { it.name } shouldBe listOf("ShapeA")
        shouldThrow<DatapipelinesException> {
            svc.getDesign(workspaceId, DesignKind.SHAPE, s2.id, null, { ReadLens.Only(setOf("ShapeA")) })
        }.code shouldBe PagesErrorCodes.SHAPE_NOT_FOUND
        svc.getDesign(workspaceId, DesignKind.SHAPE, s1.id, 1, { ReadLens.Only(setOf("ShapeA")) }).status shouldBe DesignStatus.RELEASED
    }

    @Test
    fun `mid-flight authority revocation before write effect or disclosure blocks mutation and private reads`() {
        val svc = authoringService()
        val created = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("MidRevoke1354", "/mid-rev").toByteArray()) {}

        var calls = 0
        shouldThrow<DatapipelinesException> {
            svc.replaceDesign(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = created.id,
                actorId = actorId,
                rawBodyBytes = pageBody("MidRevoke1354", "/mid-rev-v2").toByteArray(),
                expectedHash = created.hash,
                authorizeWrite = {
                    calls++
                    if (calls >= 2) throw DatapipelinesException("auth.role_required", "Demoted mid-flight")
                },
            )
        }.code shouldBe "auth.role_required"
        (calls >= 2) shouldBe true
        jdbc.queryForObject(
            "SELECT count(*) FROM page_versions WHERE workspace_id = ? AND object_id = ?",
            Int::class.java,
            workspaceId,
            created.id,
        ) shouldBe 1

        shouldThrow<DatapipelinesException> {
            svc.getDesign(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = created.id,
                requestedVersion = 1,
                resolveLens = {
                    throw DatapipelinesException("auth.role_required", "Demoted before disclosure")
                },
            )
        }.code shouldBe "auth.role_required"
    }

    @Test
    fun `first exposure honors local-money currency requirements and policy approval`() {
        createSite("community")
        val noCurrencySvc = authoringService(presentation = PagesPresentations.productionDefault(null), policyApproved = true)
        val moneyShape = noCurrencySvc.createDesign(workspaceId, DesignKind.SHAPE, actorId, moneyShapeBody("Price").toByteArray()) {}
        transition(noCurrencySvc, DesignKind.SHAPE, moneyShape.id, DesignTransition.RELEASE, 1, moneyShape.hash, moneyShape.revision)

        val moneyPage =
            noCurrencySvc.createDesign(
                workspaceId,
                DesignKind.PAGE,
                actorId,
                moneyPageBody("Prices", "/prices").toByteArray(),
            ) {}
        val unexposed =
            transition(
                noCurrencySvc,
                DesignKind.PAGE,
                moneyPage.id,
                DesignTransition.RELEASE,
                1,
                moneyPage.hash,
                moneyPage.revision,
                1L,
                true,
            )
        unexposed.exposedVersion shouldBe null
        unexposed.unmetRequirements shouldContain "datapipelines.org.currency.code"
        noCurrencySvc.getDesign(workspaceId, DesignKind.PAGE, moneyPage.id, null, { ReadLens.Everything }).unmetRequirements shouldContain
            "datapipelines.org.currency.code"

        val deniedPolicySvc = authoringService(policyApproved = false)
        val p1 = deniedPolicySvc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("Home", "/home").toByteArray()) {}
        val relDenied =
            transition(deniedPolicySvc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, 1, p1.hash, p1.revision, 1L, true)
        relDenied.exposedVersion shouldBe null
        relDenied.unmetRequirements shouldBe listOf("policy")
    }

    @Test
    fun `approved first exposure and exposed page switch advance site revision and require expected site revision`() {
        val siteId = createSite("community")
        val approvedSvc = authoringService(policyApproved = true)
        val p2 = approvedSvc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("About", "/about").toByteArray()) {}
        shouldThrow<DatapipelinesException> {
            transition(approvedSvc, DesignKind.PAGE, p2.id, DesignTransition.RELEASE, 1, p2.hash, p2.revision, 99L, true)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        val exposed = transition(approvedSvc, DesignKind.PAGE, p2.id, DesignTransition.RELEASE, 1, p2.hash, p2.revision, 1L, true)
        exposed.exposedVersion shouldBe 1
        exposed.siteRevision shouldBe 2L
        approvedSvc.getDesign(workspaceId, DesignKind.PAGE, p2.id, null, { ReadLens.Everything }).siteId shouldBe siteId

        val v2 =
            approvedSvc.replaceDesign(
                workspaceId,
                DesignKind.PAGE,
                p2.id,
                actorId,
                pageBody("About", "/about-v2").toByteArray(),
                null,
            ) {}
        val relV2 = transition(approvedSvc, DesignKind.PAGE, p2.id, DesignTransition.RELEASE, v2.version, v2.hash, v2.revision)
        // Later private RELEASE leaves prior site_routes exposure untouched.
        relV2.exposedVersion shouldBe 1
        relV2.siteRevision shouldBe 2L

        // Omitted expected_site_revision on exposed SWITCH -> 400 page.invalid_request.
        shouldThrow<DatapipelinesException> {
            transition(approvedSvc, DesignKind.PAGE, p2.id, DesignTransition.SWITCH, 1, p2.hash, relV2.designRevision)
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST

        val switched = transition(approvedSvc, DesignKind.PAGE, p2.id, DesignTransition.SWITCH, 1, p2.hash, relV2.designRevision, 2L)
        switched.exposedVersion shouldBe 1
        switched.siteRevision shouldBe 3L
    }

    @Test
    @Suppress("LongMethod")
    fun `atomic coupled release and switch roll back both design and site pointers on conflict and revocation`() {
        val siteId = createSite("community")
        val svc = authoringService(policyApproved = true)
        val p1 = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("AtomOne", "/atom-one").toByteArray()) {}

        // 1. Omitted expected_site_revision on RELEASE + expose_first=true -> 400 before any commit.
        shouldThrow<DatapipelinesException> {
            svc.lifecycleTransition(
                workspaceId,
                DesignKind.PAGE,
                p1.id,
                DesignTransition.RELEASE,
                1,
                p1.hash,
                p1.revision,
                null,
                true,
                null,
                actorId,
            ) {
            }
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, p1.id) shouldBe null
        jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId) shouldBe 1L

        // 2. Late stale expected_site_revision injected before commit rolls back BOTH design release & site revision!
        shouldThrow<DatapipelinesException> {
            svc.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = p1.id,
                verb = DesignTransition.RELEASE,
                version = 1,
                expectedHash = p1.hash,
                expectedRevision = p1.revision,
                expectedSiteRevision = 1L,
                exposeFirst = true,
                probeInputs = null,
                actorId = actorId,
                beforeTransitionCommit = {
                    jdbc.update("UPDATE sites SET revision = 2 WHERE id = ?", siteId)
                },
            ) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, p1.id) shouldBe null
        jdbc.queryForObject("SELECT status FROM page_versions WHERE object_id = ? AND version = 1", String::class.java, p1.id) shouldBe
            "DRAFT"
        jdbc.queryForObject("SELECT count(*) FROM site_routes WHERE page_id = ?", Int::class.java, p1.id) shouldBe 0

        // 3. Valid coupled RELEASE + expose_first at rev 2 succeeds atomically (rev -> 3).
        val exposed =
            svc.lifecycleTransition(
                workspaceId,
                DesignKind.PAGE,
                p1.id,
                DesignTransition.RELEASE,
                1,
                p1.hash,
                p1.revision,
                2L,
                true,
                null,
                actorId,
            ) {
            }
        exposed.exposedVersion shouldBe 1
        exposed.siteRevision shouldBe 3L

        // 4. Late route skeleton conflict on RELEASE + expose_first of a second page targeting same route rolls back BOTH!
        val p2 = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("AtomTwo", "/atom-one").toByteArray()) {}
        shouldThrow<DatapipelinesException> {
            svc.lifecycleTransition(
                workspaceId,
                DesignKind.PAGE,
                p2.id,
                DesignTransition.RELEASE,
                1,
                p2.hash,
                p2.revision,
                3L,
                true,
                null,
                actorId,
            ) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, p2.id) shouldBe null
        jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId) shouldBe 3L

        // 5. Exposed SWITCH with mid-flight lost authority rolls back BOTH pages.current_version and site_routes.exposed_version!
        val v2 = svc.replaceDesign(workspaceId, DesignKind.PAGE, p1.id, actorId, pageBody("AtomOne", "/atom-one-v2").toByteArray(), null) {}
        val rel2 = transition(svc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, v2.version, v2.hash, v2.revision)
        var switchAuthCalls = 0
        shouldThrow<DatapipelinesException> {
            svc.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = p1.id,
                verb = DesignTransition.SWITCH,
                version = 2,
                expectedHash = v2.hash,
                expectedRevision = rel2.designRevision,
                expectedSiteRevision = 3L,
                exposeFirst = false,
                probeInputs = null,
                actorId = actorId,
            ) {
                switchAuthCalls++
                if (switchAuthCalls >= 3) throw DatapipelinesException("auth.role_required", "Revoked before commit")
            }
        }.code shouldBe "auth.role_required"
        jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, p1.id) shouldBe 2
        jdbc.queryForObject("SELECT exposed_version FROM site_routes WHERE page_id = ?", Int::class.java, p1.id) shouldBe 1
        jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId) shouldBe 3L

        // 6. Concurrent exposure racing a design-only SWITCH (expectedSiteRevision == null) rolls back design SWITCH!
        val p3 = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("AtomThree", "/atom-three").toByteArray()) {}
        transition(svc, DesignKind.PAGE, p3.id, DesignTransition.RELEASE, 1, p3.hash, p3.revision)
        val p3v2 =
            svc.replaceDesign(
                workspaceId,
                DesignKind.PAGE,
                p3.id,
                actorId,
                pageBody("AtomThree", "/atom-three-2").toByteArray(),
                null,
            ) {}
        val p3r2 = transition(svc, DesignKind.PAGE, p3.id, DesignTransition.RELEASE, p3v2.version, p3v2.hash, p3v2.revision)
        shouldThrow<DatapipelinesException> {
            svc.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = p3.id,
                verb = DesignTransition.SWITCH,
                version = 1,
                expectedHash = p3.hash,
                expectedRevision = p3r2.designRevision,
                expectedSiteRevision = null,
                exposeFirst = false,
                probeInputs = null,
                actorId = actorId,
                beforeTransitionCommit = {
                    jdbc.update(
                        "INSERT INTO site_routes(workspace_id, site_id, page_id, exposed_version, route, skeleton, active) " +
                            "VALUES (?, ?, ?, 2, '/atom-three-2', '/atom-three-2', true)",
                        workspaceId,
                        siteId,
                        p3.id,
                    )
                },
            ) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        jdbc.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, p3.id) shouldBe 2
        jdbc.queryForObject("SELECT revision FROM pages WHERE id = ?", Long::class.java, p3.id) shouldBe p3r2.designRevision
    }

    @Test
    fun `shared preview selector matches authoringEnabled and canReadDrafts rules and restore target isolates discarded versions`() {
        val svc = authoringService(authoringEnabled = true)
        val p1 = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("SelPg", "/sel-pg").toByteArray()) {}
        val r1 = transition(svc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, 1, p1.hash, p1.revision)
        val v2 = svc.replaceDesign(workspaceId, DesignKind.PAGE, p1.id, actorId, pageBody("SelPg", "/sel-pg-2").toByteArray(), null) {}

        // With authoringEnabled + canReadDrafts -> omitted version selects DRAFT v2.
        svc.getPreviewTarget(workspaceId, p1.id, null) { PreviewTargetAccess(canReadDrafts = true) }.version shouldBe 2
        // Without canReadDrafts -> omitted version selects current v1; explicit DRAFT v2 -> 404.
        svc.getPreviewTarget(workspaceId, p1.id, null) { PreviewTargetAccess(canReadDrafts = false) }.version shouldBe 1
        shouldThrow<DatapipelinesException> {
            svc.getPreviewTarget(workspaceId, p1.id, 2) { PreviewTargetAccess(canReadDrafts = false) }
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND

        // With authoringEnabled = false -> omitted version selects current v1; explicit DRAFT v2 -> 403 authoring_disabled.
        val offSvc = authoringService(authoringEnabled = false)
        offSvc.getPreviewTarget(workspaceId, p1.id, null) { PreviewTargetAccess(canReadDrafts = true) }.version shouldBe 1
        shouldThrow<DatapipelinesException> {
            offSvc.getPreviewTarget(workspaceId, p1.id, 2) { PreviewTargetAccess(canReadDrafts = true) }
        }.code shouldBe PagesErrorCodes.PAGE_AUTHORING_DISABLED

        // Restore target refuses active RELEASED v1 (404), admits only DISCARDED v1 after release v2 + discard v1.
        shouldThrow<DatapipelinesException> {
            svc.getRestoreTarget(workspaceId, DesignKind.PAGE, p1.id, 1) {}
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        val r2 = transition(svc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, v2.version, v2.hash, v2.revision)
        transition(svc, DesignKind.PAGE, p1.id, DesignTransition.DISCARD, 1, p1.hash, r2.designRevision)
        val restoredTarget = svc.getRestoreTarget(workspaceId, DesignKind.PAGE, p1.id, 1) {}
        restoredTarget.version shouldBe 1
        restoredTarget.hash shouldBe p1.hash
        restoredTarget.revision shouldBe (r2.designRevision + 1L)
        r1.currentVersion shouldBe 1
    }

    @Test
    fun `a preview without a site resolves the site of its page and a foreign page resolves exactly as an absent one`() {
        val svc = authoringService()
        val site = createSite("community")
        val page = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("SitePg", "/site-pg").toByteArray()) {}
        val otherWorkspace = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Other')", otherWorkspace, "ot-$otherWorkspace")
        val author = PreviewTargetAccess(canReadDrafts = true)
        val unresolved = UUID(0L, 0L)

        svc.resolvePreviewSiteId(workspaceId, page.id, null, author) shouldBe site
        svc.resolvePreviewSiteId(workspaceId, page.id, page.version, author) shouldBe site
        for (version in listOf(null, page.version)) {
            svc.resolvePreviewSiteId(otherWorkspace, page.id, version, author) shouldBe unresolved
            svc.resolvePreviewSiteId(workspaceId, UUID.randomUUID(), version, author) shouldBe unresolved
        }
        // The draft is no candidate for a caller who may not read drafts.
        svc.resolvePreviewSiteId(workspaceId, page.id, null, PreviewTargetAccess(canReadDrafts = false)) shouldBe unresolved
    }

    @Test
    fun `protected selection refusals map conflict, unavailable, and unresolved requirement on exposed switch`() {
        createSite("community")
        val approved = authoringService(policyApproved = true)
        val p = approved.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("News", "/news").toByteArray()) {}
        val rel1 = transition(approved, DesignKind.PAGE, p.id, DesignTransition.RELEASE, 1, p.hash, p.revision, 1L, true)
        val v2 = approved.replaceDesign(workspaceId, DesignKind.PAGE, p.id, actorId, pageBody("News", "/news-2").toByteArray(), null) {}
        val rel2 = transition(approved, DesignKind.PAGE, p.id, DesignTransition.RELEASE, v2.version, v2.hash, v2.revision)

        val conflictSvc = authoringService(selectionDecision = SelectionDecision.ActivationConflict(mockk<SelectionImpact>(relaxed = true)))
        shouldThrow<DatapipelinesException> {
            transition(conflictSvc, DesignKind.PAGE, p.id, DesignTransition.SWITCH, 1, p.hash, rel2.designRevision, rel1.siteRevision)
        }.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT

        val unavailSvc = authoringService(selectionDecision = SelectionDecision.ProviderUnavailable)
        shouldThrow<DatapipelinesException> {
            transition(unavailSvc, DesignKind.PAGE, p.id, DesignTransition.SWITCH, 1, p.hash, rel2.designRevision, rel1.siteRevision)
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE

        val unresolvedSvc = authoringService(selectionDecision = SelectionDecision.UnresolvedRequirement("policy"))
        shouldThrow<DatapipelinesException> {
            transition(unresolvedSvc, DesignKind.PAGE, p.id, DesignTransition.SWITCH, 1, p.hash, rel2.designRevision, rel1.siteRevision)
        }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
    }

    @Test
    fun `live preview working-mode enforces mode authorization and pre-write recheck under continuity`() {
        val siteId = createSite("community")
        val approved = authoringService(policyApproved = true)
        val p = approved.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("PreviewPage", "/preview-p").toByteArray()) {}
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                mockk(relaxed = true),
                ClosedDesignReader(),
                DesignLimits(),
                PagesPresentations.productionDefault("USD"),
            )
        var revocations = 0
        val modeAuth =
            object : LivePreviewModeAuthorizationPort {
                override fun authorize(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                ): LivePreviewAuthResult = LivePreviewAuthResult.RoleDenied

                override fun authorizeForMode(
                    workspaceId: UUID,
                    siteId: UUID,
                    pageId: UUID,
                    sessionId: String?,
                    actorId: UUID?,
                    recordsMode: PreviewRecordsMode,
                    requiredTypes: Set<String>,
                    requiredSources: Set<String>,
                ): LivePreviewAuthResult =
                    if (revocations > 0) {
                        LivePreviewAuthResult.RoleDenied
                    } else {
                        LivePreviewAuthResult.Admitted(actorId ?: UUID.randomUUID(), "sess", PagesChannel.UI, true, null)
                    }
            }
        val cmd =
            LivePreviewCommand(
                jdbc = jdbc,
                compilation = compilation,
                compatibility = rig.rules,
                presentation = PagesPresentations.productionDefault("USD"),
                authoringEnabled = true,
                installationId = rig.continuity.installation,
                previewOrigin = NormalizedOrigin.parse("https://preview.example.test"),
                handoffPort = stubHandoff(),
                authPort = modeAuth,
                continuity = rig.continuity,
            )
        val ok = cmd.mint(LivePreviewMintRequest(workspaceId, siteId, p.id, recordsMode = PreviewRecordsMode.WORKING))
        (ok is LivePreviewMintOutcome.Minted) shouldBe true
        val revoked =
            cmd.mint(
                LivePreviewMintRequest(
                    workspaceId,
                    siteId,
                    p.id,
                    recordsMode = PreviewRecordsMode.WORKING,
                    beforeFinalAuthorityCheck = { revocations++ },
                ),
            ) as LivePreviewMintOutcome.Refused
        revoked.status shouldBe 403
    }

    @Test
    fun `listDesigns and getDesign re-read on narrowed lens and unexposed switch succeeds without site revision`() {
        val svc = authoringService(policyApproved = true)
        val p1 = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, pageBody("LensPage", "/lens-page").toByteArray()) {}
        val r1 = transition(svc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, 1, p1.hash, p1.revision)
        val p2 =
            svc.replaceDesign(workspaceId, DesignKind.PAGE, p1.id, actorId, pageBody("LensPage", "/lens-page-2").toByteArray(), null) {}
        val r2 = transition(svc, DesignKind.PAGE, p1.id, DesignTransition.RELEASE, p2.version, p2.hash, p2.revision)

        // Lens narrows between initial read and disclosure -> re-read drops page from list and throws 404 on detail!
        var listCalls = 0
        val narrowedList =
            svc.listDesigns(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                actorId = actorId,
                resolveLens = { if (listCalls++ == 0) ReadLens.Everything else ReadLens.NOTHING },
                limit = 20,
                cursor = null,
            )
        narrowedList.items shouldBe emptyList()

        var detailCalls = 0
        shouldThrow<DatapipelinesException> {
            svc.getDesign(workspaceId, DesignKind.PAGE, p1.id, 1, resolveLens = {
                if (detailCalls++ == 0) ReadLens.Everything else ReadLens.NOTHING
            })
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND

        // Unexposed SWITCH (no site_routes row) succeeds cleanly with expectedSiteRevision == null.
        val switched =
            svc.lifecycleTransition(
                workspaceId = workspaceId,
                kind = DesignKind.PAGE,
                id = p1.id,
                verb = DesignTransition.SWITCH,
                version = 1,
                expectedHash = p1.hash,
                expectedRevision = r2.designRevision,
                expectedSiteRevision = null,
                exposeFirst = false,
                probeInputs = null,
                actorId = actorId,
                authorizeWrite = {},
            )
        switched.currentVersion shouldBe 1
        r1.currentVersion shouldBe 1
    }

    @Test
    fun `validateDesign refusal outcomes map conflict, incompatible, limit, and unavailable`() {
        val mockComp = mockk<DesignCompilation>()
        val limits = DesignLimits()
        val pres = PagesPresentations.productionDefault("USD")
        val selPort = ProtectedSelectionPort { SelectionDecision.Allowed }
        val cmds = DesignCommands(rig.writer, mockComp, rig.rules, true, selPort)
        val svc =
            PagesAuthoringService(
                jdbc,
                cmds,
                SelectionService(cmds, PageReleaseService(cmds), ShapeReleaseService(cmds)),
                mockComp,
                rig.rules,
                rig.writer,
                PolicyPort { PolicyDecision.Approved },
                selPort,
                limits,
                pres,
                true,
            )
        every { mockComp.compile(any(), any(), any(), any(), any()) } returns CompileResult.Conflict(emptyList())
        svc.validateDesign(workspaceId, DesignKind.PAGE, "{}".toByteArray()) {}.valid shouldBe false
        every { mockComp.compile(any(), any(), any(), any(), any()) } returns CompileResult.Incompatible(emptyList())
        svc.validateDesign(workspaceId, DesignKind.PAGE, "{}".toByteArray()) {}.valid shouldBe false
        every { mockComp.compile(any(), any(), any(), any(), any()) } returns
            CompileResult.LimitRefused(LimitSetting.MAX_DESIGN_BYTES, 1L)
        shouldThrow<DatapipelinesException> { svc.validateDesign(workspaceId, DesignKind.PAGE, "{}".toByteArray()) {} }.code shouldBe
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        every { mockComp.compile(any(), any(), any(), any(), any()) } returns CompileResult.ProviderUnavailable
        shouldThrow<DatapipelinesException> { svc.validateDesign(workspaceId, DesignKind.PAGE, "{}".toByteArray()) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
    }

    @Test
    fun `plain preview authorization port in working mode enforces active editorial mappings`() {
        val siteId = createSite("community")
        val realSvc = authoringService(policyApproved = true)
        val sh = realSvc.createDesign(workspaceId, DesignKind.SHAPE, actorId, moneyShapeBody("Price").toByteArray()) {}
        transition(realSvc, DesignKind.SHAPE, sh.id, DesignTransition.RELEASE, 1, sh.hash, sh.revision)
        val pg = realSvc.createDesign(workspaceId, DesignKind.PAGE, actorId, moneyPageBody("MapPage", "/map-page").toByteArray()) {}
        val plainPort =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(actorId, "s", PagesChannel.UI, true, null)
            }
        val pres = PagesPresentations.productionDefault("USD")
        val comp = DesignCompilation(Pages.compiler(), mockk(relaxed = true), ClosedDesignReader(), DesignLimits(), pres)
        val cmd =
            LivePreviewCommand(
                jdbc,
                comp,
                rig.rules,
                pres,
                true,
                rig.continuity.installation,
                NormalizedOrigin.parse("https://preview.example.test"),
                stubHandoff(),
                plainPort,
                continuity = rig.continuity,
            )
        val missingMap = cmd.mint(LivePreviewMintRequest(workspaceId, siteId, pg.id, recordsMode = PreviewRecordsMode.WORKING))
        (missingMap as LivePreviewMintOutcome.Refused).status shouldBe 404
    }

    @Suppress("LongParameterList")
    private fun transition(
        svc: PagesAuthoringService,
        kind: DesignKind,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        hash: String,
        revision: Long,
        siteRevision: Long? = null,
        exposeFirst: Boolean = false,
    ): DesignLifecycleReceiptView =
        svc.lifecycleTransition(workspaceId, kind, id, verb, version, hash, revision, siteRevision, exposeFirst, null, actorId) {}

    private fun createSite(name: String): UUID {
        val cmds = SiteCommands(rig.writer, PagesWriterInventory.empty())
        return cmds.createDisabled(workspaceId, name).id
    }

    private fun authoringService(
        presentation: PagesPresentation = PagesPresentations.productionDefault("USD"),
        policyApproved: Boolean = false,
        selectionDecision: SelectionDecision = SelectionDecision.Allowed,
        authoringEnabled: Boolean = true,
    ): PagesAuthoringService {
        val limits = DesignLimits()
        val compilation = DesignCompilation(Pages.compiler(), mockk(relaxed = true), ClosedDesignReader(), limits, presentation)
        val selectionPort = ProtectedSelectionPort { selectionDecision }
        val designCommands = DesignCommands(rig.writer, compilation, rig.rules, authoringEnabled, selectionPort)
        val selection = SelectionService(designCommands, PageReleaseService(designCommands), ShapeReleaseService(designCommands))
        val policy = PolicyPort { if (policyApproved) PolicyDecision.Approved else PolicyDecision.Unresolved("policy") }
        return PagesAuthoringService(
            jdbc = jdbc,
            designCommands = designCommands,
            selectionService = selection,
            compilation = compilation,
            compatibility = rig.rules,
            writer = rig.writer,
            policyPort = policy,
            protectedSelection = selectionPort,
            limits = limits,
            presentation = presentation,
            authoringEnabled = authoringEnabled,
        )
    }

    private fun stubHandoff(): PreviewHandoffPort =
        object : PreviewHandoffPort {
            override fun currentGeneration(): Long = 1L

            override fun mint(
                snapshot: PreviewSnapshot,
                ttlSeconds: Long,
            ): PreviewMintResult = PreviewMintResult.Minted("tok", snapshot.expiresAtEpochSeconds, 1L)

            override fun consume(
                token: String,
                nowEpochSeconds: Long,
                cookieTtlSeconds: Long,
            ): PreviewConsumeResult = PreviewConsumeResult.InvalidOrExpired

            override fun lookupCookie(
                cookieToken: String,
                nowEpochSeconds: Long,
            ): PreviewCookieResult = PreviewCookieResult.InvalidOrExpired

            override fun isHealthy(): Boolean = true
        }

    private fun shapeBody(name: String): String =
        """{"name":"$name","fields":[{"id":"q","label":"Q","type":"STRING","nullable":false}],""" +
            """"projections":{"public":["q"],"editor":["q"]}}"""

    private fun moneyShapeBody(name: String): String =
        """{"name":"$name","fields":[{"id":"amount","label":"Amount","type":"DECIMAL","precision":10,"scale":2,"nullable":false,""" +
            """"display":{"money":"local"}}],"projections":{"public":["amount"],"editor":["amount"]}}"""

    private fun pageBody(
        name: String,
        route: String,
    ): String =
        """{"name":"$name","site":"community","route":"$route","title":"$name","metadata":{"description":"Synthetic","index":true},""" +
            """"layout":"single-column@1","theme":{"preset":"light"},"access_policy":"public-directory",""" +
            """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Hi"}}]},"parameters":{},"bindings":{}}"""

    private fun moneyPageBody(
        name: String,
        route: String,
    ): String =
        """{"name":"$name","site":"community","route":"$route","title":"$name","metadata":{"description":"Synthetic","index":true},""" +
            """"layout":"single-column@1","theme":{"preset":"light"},"access_policy":"public-directory",""" +
            """"slots":{"main":[{"id":"t1","component":"table@1","binding":"prices",""" +
            """"props":{"caption":"P","columns":[{"field":"amount","label":"A"}]}}]},""" +
            """"parameters":{},"bindings":{"prices":{"type":"prices","records":"Price@1/public","cardinality":"many","required":true}},""" +
            """"demo":{"inputs":{},"rows":{"prices":[{"amount":10.50}]}}}"""
}
