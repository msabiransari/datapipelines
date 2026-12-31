package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.ExpectedDatasourceIncarnation
import co.datapipelines.datasources.ScopedCertificationBatchResult
import co.datapipelines.datasources.ScopedCertificationStatus
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.SelectionImpact
import co.datapipelines.pipeline.PipelineErrorCodes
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
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

/**
 * Enrolled PostgreSQL tests for [SiteManagementService], [SiteManagementSupport], and [SiteStatusReader] (#1354).
 */
class SiteManagementAndStatusPostgresTest {
    @TempDir
    lateinit var root: Path

    private val source = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(source)
    private val tx = TransactionTemplate(DataSourceTransactionManager(source))
    private val workspaceId = UUID.randomUUID()
    private val actorId = UUID.randomUUID()
    private val dsIncarnation = UUID.randomUUID()
    private lateinit var rig: EnrolledWriterRig

    @BeforeEach
    fun setUp() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Sites')", workspaceId, "sm-$workspaceId")
        rig = EnrolledWriterRig(root, jdbc, tx)
        rig.change(workspaceId)
    }

    @Test
    fun `origin, enabled, branding, policy, store, and editor-shape mutations enforce revisions and idempotency`() {
        val (svc, _) = siteServices(policyApproved = true)
        val site = svc.createSite(workspaceId, "community") {}
        val other = svc.createSite(workspaceId, "partners") {}

        // Origin set, idempotent no-op, conflict on other site, invalid syntax
        val r2 = svc.setOrigin(workspaceId, site.id, 1L, "https://community.example.test") {}
        r2 shouldBe 2L
        svc.setOrigin(workspaceId, site.id, 2L, "https://community.example.test") {} shouldBe 2L
        shouldThrow<DatapipelinesException> {
            svc.setOrigin(workspaceId, other.id, 1L, "https://community.example.test") {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        shouldThrow<DatapipelinesException> {
            svc.setOrigin(workspaceId, site.id, 2L, "not a url") {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST

        // Enable, refuse origin remove while enabled, disable, then remove origin
        val r3 = svc.setEnabled(workspaceId, site.id, 2L, true) {}
        shouldThrow<DatapipelinesException> {
            svc.setOrigin(workspaceId, site.id, r3, null) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        val r4 = svc.setEnabled(workspaceId, site.id, r3, false) {}
        val r5 = svc.setOrigin(workspaceId, site.id, r4, null) {}
        r5 shouldBe r4 + 1

        // Branding set, idempotent, invalid half-pair, remove
        val png = tinyPngBase64()
        val r6 = svc.setBranding(workspaceId, site.id, r5, "Logo", png) {}
        r6 shouldBe r5 + 1
        svc.setBranding(workspaceId, site.id, r6, "Logo", png) {} shouldBe r6
        shouldThrow<DatapipelinesException> {
            svc.setBranding(workspaceId, site.id, r6, "Logo", null) {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        val r7 = svc.setBranding(workspaceId, site.id, r6, null, null) {}
        r7 shouldBe r6 + 1

        // Policy set, idempotent, invalid name/mode, remove
        val r8 = svc.setPolicy(workspaceId, site.id, "public-directory", r7, "public") {}
        r8 shouldBe r7 + 1
        svc.setPolicy(workspaceId, site.id, "public-directory", r8, "public") {} shouldBe r8
        shouldThrow<DatapipelinesException> { svc.setPolicy(workspaceId, site.id, "BAD NAME", r8, "public") {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> { svc.setPolicy(workspaceId, site.id, "public-directory", r8, "private") {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        svc.setPolicy(workspaceId, site.id, "public-directory", r8, null) {} shouldBe r8 + 1

        // Store & editor-shape enrollment refusals when null
        shouldThrow<DatapipelinesException> { svc.setStore(workspaceId, site.id, 99L, null) {} }.code shouldBe
            PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED
        val principal =
            AuthenticatedPrincipal(
                userId = actorId,
                email = "a@test.local",
                displayName = "Admin",
                authMethod = AuthMethod.OIDC,
                workspaceName = "sm",
                workspace = WorkspaceContext(workspaceId, "sm", WorkspaceRole.WORKSPACE_ADMIN),
            )
        shouldThrow<DatapipelinesException> { svc.setEditorShape(principal, workspaceId, site.id, "article", 99L, null) }.code shouldBe
            PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED
    }

    @Test
    fun `pipeline and record exposure grants validate shapes, duplicates, expired incarnations, and removal`() {
        val graphAdmission = mockk<PagesGraphAdmission>()
        val dsRegistry = mockk<DatasourceRegistry>()
        val (svc, _) = siteServices(graphAdmission = graphAdmission, dsRegistry = dsRegistry)
        val site = svc.createSite(workspaceId, "grants-site") {}
        val shapeRef = seedReleasedPublicShape("GrantShape", listOf("title", "body"))

        // Pipeline grant admission mock
        val admittedGraph = mockk<AdmittedPagesGraph>()
        every { admittedGraph.transitiveSources() } returns setOf(ExpectedDatasourceIncarnation("crm", dsIncarnation))
        every { graphAdmission.resolveGraph(workspaceId, any(), true) } returns GraphAdmissionResult.Admitted(admittedGraph)
        every { dsRegistry.checkCertifiedSources(workspaceId, any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(ExpectedDatasourceIncarnation("crm", dsIncarnation) to ScopedCertificationStatus.CERTIFIED),
            )

        val g1 = UUID.randomUUID()
        val pipeInput = SiteGrantInput("sales/feed@1", listOf("crm"), null, shapeRef, listOf("title"), "all", "public", true)
        val r2 = svc.setGrant(workspaceId, site.id, g1, 1L, pipeInput) {}
        r2 shouldBe 2L
        svc.setGrant(workspaceId, site.id, g1, 2L, pipeInput) {} shouldBe 2L

        // Duplicate grant refused
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, UUID.randomUUID(), 2L, pipeInput) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        // Expired source refuses replacement until removed
        every { dsRegistry.checkCertifiedSources(workspaceId, any()) } returns
            ScopedCertificationBatchResult.Resolved(
                mapOf(ExpectedDatasourceIncarnation("crm", dsIncarnation) to ScopedCertificationStatus.SOURCE_STALE),
            )
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g1, 2L, pipeInput.copy(fields = listOf("title", "body"))) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        // Remove pipeline grant, then exercise validation refusals
        val r3 = svc.setGrant(workspaceId, site.id, g1, 2L, null) {}
        r3 shouldBe 3L
        svc.setGrant(workspaceId, site.id, g1, 3L, null) {} shouldBe 3L

        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g1, 3L, pipeInput.copy(audience = "private")) {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g1, 3L, pipeInput.copy(fields = listOf("nonexistent"))) {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g1, 3L, pipeInput.copy(datasources = listOf("wrong"))) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        // Record grant with verified site binding_id
        val bindingId = seedContentStoreBinding(site.id)
        val recInput = SiteGrantInput("article", null, bindingId, shapeRef, listOf("title"), "published_records", "public", true)
        val r4 = svc.setGrant(workspaceId, site.id, UUID.randomUUID(), 3L, recInput) {}
        r4 shouldBe 4L
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, UUID.randomUUID(), 4L, recInput.copy(storeBindingId = UUID.randomUUID())) {}
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
    }

    @Test
    fun `grant edge cases refuse invalid pins, unsorted datasources, unavailable graph, and record syntax errors`() {
        val graphAdmission = mockk<PagesGraphAdmission>()
        val (svc, _) = siteServices(graphAdmission = graphAdmission)
        val site = svc.createSite(workspaceId, "edge-site") {}
        val shapeRef = seedReleasedPublicShape("EdgeShape", listOf("title"))
        val g = UUID.randomUUID()
        val base = SiteGrantInput("sales/feed@1", listOf("crm"), null, shapeRef, listOf("title"), "all", "public", true)

        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base.copy(shape = "NoVersion")) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base.copy(shape = "EdgeShape@0")) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base.copy(shape = "Missing@1")) {} }.code shouldBe
            PagesErrorCodes.PAGE_CONFLICT
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base.copy(datasources = null)) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g, 1L, base.copy(datasources = listOf("b", "a"))) {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base.copy(predicate = "other")) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST

        every { graphAdmission.resolveGraph(workspaceId, any(), true) } returns GraphAdmissionResult.ProviderUnavailable
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE

        every { graphAdmission.resolveGraph(workspaceId, any(), true) } returns
            GraphAdmissionResult.Rejected(
                co.datapipelines.pages.DescribeRejection.entries
                    .first(),
                "nope",
            )
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, base) {} }.code shouldBe
            PagesErrorCodes.PAGE_CONFLICT

        val badRec = SiteGrantInput("BAD NAME", null, UUID.randomUUID(), shapeRef, listOf("title"), "published_records", "public", true)
        shouldThrow<DatapipelinesException> { svc.setGrant(workspaceId, site.id, g, 1L, badRec) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST
        shouldThrow<DatapipelinesException> {
            svc.setGrant(workspaceId, site.id, g, 1L, badRec.copy(source = "article", datasources = listOf("crm"))) {}
        }.code shouldBe PagesErrorCodes.PAGE_INVALID_REQUEST
    }

    @Test
    fun `status reader surfaces grants, editor shapes, static overflows, certification flags, and 503 outages`() {
        val dsRegistry = mockk<DatasourceRegistry>()
        val (svc, reader) = siteServices(policyApproved = true, dsRegistry = dsRegistry)
        val site = svc.createSite(workspaceId, "rich-status") {}
        val bindingId = seedContentStoreBinding(site.id)
        val shapeRef = seedReleasedPublicShape("RichShape", listOf("title"))
        val shapeId =
            jdbc.queryForObject(
                "SELECT id FROM shapes WHERE workspace_id = ? AND name = 'RichShape'",
                UUID::class.java,
                workspaceId,
            )!!
        val pageId = seedReleasedPage("RichPage", "/rich")
        svc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {}
        seedRichStatusRows(site.id, pageId, shapeId)
        svc.setGrant(
            workspaceId,
            site.id,
            UUID.randomUUID(),
            2L,
            SiteGrantInput("article", null, bindingId, shapeRef, listOf("title"), "published_records", "public", true),
        ) {}

        val expected = ExpectedDatasourceIncarnation("crm", dsIncarnation)
        every { dsRegistry.checkCertifiedSources(workspaceId, any(), any(), any()) } returns
            ScopedCertificationBatchResult.Resolved(mapOf(expected to ScopedCertificationStatus.CERTIFICATION_MISSING))
        val ready = reader.readSiteStatus(workspaceId, site.id) {} as SiteStatusOutcome.Ready
        (ready.settings["editor_shapes"] as Map<*, *>)["article"] shouldBe "RichShape@1"
        (ready.diagnostics["static_overflows"] as List<*>).size shouldBe 1
        (ready.pages.single()["missing_requirements"] as List<*>) shouldContain "source_certification"

        every { dsRegistry.checkCertifiedSources(workspaceId, any(), any(), any()) } returns
            ScopedCertificationBatchResult.RegisterUnavailable
        shouldThrow<DatapipelinesException> { reader.readSiteStatus(workspaceId, site.id) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
    }

    private fun seedRichStatusRows(
        siteId: UUID,
        pageId: UUID,
        shapeId: UUID,
    ) {
        jdbc.update(
            "UPDATE page_versions SET pins_json = ?::jsonb WHERE workspace_id = ? AND object_id = ? AND version = 1",
            """[{"family":"pipeline","name":"sales/feed","version":1}]""",
            workspaceId,
            pageId,
        )
        jdbc.update(
            "INSERT INTO site_editor_shapes(workspace_id, site_id, editor_type, shape_id, shape_version) VALUES (?, ?, 'article', ?, 1)",
            workspaceId,
            siteId,
            shapeId,
        )
        jdbc.update(
            "INSERT INTO site_static_sizes(site_id, page_id, exposed_version, input_digest, byte_count, overflow) " +
                "VALUES (?, ?, 1, ?, NULL, true)",
            siteId,
            pageId,
            "c".repeat(64),
        )
        jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '[\"title\"]'::jsonb, ?::jsonb, '\"all\"'::jsonb, 'public', true, 2)",
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """{"crm":"$dsIncarnation"}""",
            shapeId,
            """{"family":"pipeline","name":"sales/feed","version":1}""",
        )
    }

    @Test
    fun `activate, deactivate, status reader, certification lookup, held recovery, and compact receipts work`() {
        val dsRegistry = mockk<DatasourceRegistry>()
        every { dsRegistry.checkCertifiedSources(workspaceId, any()) } returns ScopedCertificationBatchResult.Resolved(emptyMap())
        var reconcileDecision = ReconcileAuthority.Decision.ADMINISTRATOR
        val (svc, reader) = siteServices(policyApproved = true, dsRegistry = dsRegistry, reconcileDecision = { reconcileDecision })
        val site = svc.createSite(workspaceId, "status-site") {}
        val pageId = seedReleasedPage("StatusPage", "/status")

        val activated = svc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {}
        activated.exposedVersion shouldBe 1
        activated.siteRevision shouldBe 2L

        // List sites with cursor pagination
        val site2 = svc.createSite(workspaceId, "status-site-2") {}
        val list1 = reader.listSites(workspaceId, actorId, limit = 1) {}
        list1.items.size shouldBe 1
        list1.nextCursor shouldNotBe null
        reader.listSites(workspaceId, actorId, limit = 1, cursor = list1.nextCursor) {}.items.size shouldBe 1
        shouldThrow<DatapipelinesException> { reader.listSites(workspaceId, actorId, limit = 0) {} }.code shouldBe
            PagesErrorCodes.PAGE_INVALID_REQUEST

        // Ready status & compact receipt fallback
        val ready = reader.readSiteStatus(workspaceId, site.id) {} as SiteStatusOutcome.Ready
        ready.pages.size shouldBe 1
        ready.toJsonMap()["name"] shouldBe "status-site"
        (reader.statusOrCompactReceipt(workspaceId, site.id, 2L) {} is SiteStatusOutcome.Ready) shouldBe true
        val compact = reader.statusOrCompactReceipt(workspaceId, site.id, 1L) {} as SiteStatusOutcome.CompactPending
        compact.toJsonMap()["diagnostics_pending"] shouldBe true

        // Deactivate & unknown version refusal
        val deact = svc.deactivatePage(workspaceId, site.id, pageId, 1, 2L) {}
        deact.exposedVersion shouldBe null
        shouldThrow<DatapipelinesException> { svc.deactivatePage(workspaceId, site.id, pageId, 99, deact.siteRevision) {} }.code shouldBe
            PagesErrorCodes.PAGE_NOT_FOUND

        // Held recovery status enforces ReconcileAuthority without calling P6
        rig.hold(workspaceId)
        val held = reader.readSiteStatus(workspaceId, site.id) {} as SiteStatusOutcome.HeldRecovery
        held.toJsonMap()["held"] shouldBe true
        reconcileDecision = ReconcileAuthority.Decision.NOT_ADMINISTRATOR
        shouldThrow<DatapipelinesException> { reader.readSiteStatus(workspaceId, site.id) {} }.code shouldBe AuthErrorCodes.ROLE_REQUIRED
        reconcileDecision = ReconcileAuthority.Decision.UNAVAILABLE
        shouldThrow<DatapipelinesException> { reader.readSiteStatus(workspaceId, site.id) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
        site2.id shouldNotBe null

        // Reconcile unavailable when null
        shouldThrow<DatapipelinesException> { svc.reconcile(workspaceId, site.id, 1L, UUID.randomUUID()) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
    }

    @Test
    fun `an exposure form admits a page of its workspace and refuses a foreign page exactly as an absent one`() {
        val (_, reader) = siteServices()
        val pageId = seedReleasedPage("FormPage", "/form-page")
        val otherWorkspace = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Other')", otherWorkspace, "ot-$otherWorkspace")

        reader.requireWorkspacePage(workspaceId, pageId)
        val foreign = shouldThrow<DatapipelinesException> { reader.requireWorkspacePage(otherWorkspace, pageId) }
        val absent = shouldThrow<DatapipelinesException> { reader.requireWorkspacePage(workspaceId, UUID.randomUUID()) }
        foreign.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        absent.code shouldBe foreign.code
        absent.message shouldBe foreign.message
    }

    @Test
    fun `the first activation choices of a site name its own unexposed released pages and never those of another workspace`() {
        val (_, reader) = siteServices()
        val first = seedReleasedPage("ChoiceA", "/choice-a")
        val second = seedReleasedPage("ChoiceB", "/choice-b")
        val otherWorkspace = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Other')", otherWorkspace, "ot-$otherWorkspace")

        reader.listUnexposedReleasedPages(workspaceId, "status-site", emptySet()) shouldBe
            listOf(UnexposedPageOption(first, "ChoiceA", 1), UnexposedPageOption(second, "ChoiceB", 1))
        reader.listUnexposedReleasedPages(workspaceId, "status-site", setOf(first)).map { it.pageId } shouldBe listOf(second)
        reader.listUnexposedReleasedPages(workspaceId, "other-site", emptySet()) shouldBe emptyList()
        reader.listUnexposedReleasedPages(otherWorkspace, "status-site", emptySet()) shouldBe emptyList()
    }

    @Test
    @Suppress("LongMethod")
    fun `activation guards, array-format grants, missing site, and confined foreign reconcile refusals hold`() {
        val dsRegistry = mockk<DatasourceRegistry>()
        every { dsRegistry.checkCertifiedSources(workspaceId, any(), any(), any()) } returns
            ScopedCertificationBatchResult.Resolved(emptyMap())
        val (svc, reader) = siteServices(policyApproved = true, dsRegistry = dsRegistry)
        val site = svc.createSite(workspaceId, "guard-site") {}
        val shapeId =
            seedReleasedPublicShape("ArrShape", listOf("title")).let {
                jdbc.queryForObject("SELECT id FROM shapes WHERE workspace_id = ? AND name = 'ArrShape'", UUID::class.java, workspaceId)!!
            }
        jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, shape_id, shape_version, " +
                "fields_json, pipeline_pin_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '[\"title\"]'::jsonb, '\"sales/feed@1\"'::jsonb, " +
                "'\"all\"'::jsonb, 'public', true, 1)",
            workspaceId,
            site.id,
            UUID.randomUUID(),
            """[{"name":"crm","incarnation_id":"$dsIncarnation"}]""",
            shapeId,
        )
        (reader.readSiteStatus(workspaceId, site.id) {} is SiteStatusOutcome.Ready) shouldBe true
        shouldThrow<DatapipelinesException> { reader.readSiteStatus(workspaceId, UUID.randomUUID()) {} }.code shouldBe
            PagesErrorCodes.PAGE_NOT_FOUND
        shouldThrow<DatapipelinesException> { reader.readHeldRecoveryStatus(workspaceId, site.id) {} }.code shouldBe
            PagesErrorCodes.PAGE_RECOVERY_HOLD

        // Mid-flight authority revocation before write effect & before status disclosure (#1354-r2.3).
        var writeAuthCalls = 0
        shouldThrow<DatapipelinesException> {
            svc.setEnabled(workspaceId, site.id, site.revision, false) {
                writeAuthCalls++
                if (writeAuthCalls >= 2) throw DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Demoted mid-write")
            }
        }.code shouldBe AuthErrorCodes.ROLE_REQUIRED
        (writeAuthCalls >= 2) shouldBe true
        shouldThrow<DatapipelinesException> {
            reader.readSiteStatus(workspaceId, site.id) {
                throw DatapipelinesException(AuthErrorCodes.ROLE_REQUIRED, "Demoted before disclosure")
            }
        }.code shouldBe AuthErrorCodes.ROLE_REQUIRED

        // Foreign site confinement before ReconcileAuthority in real SiteReconciliation (#1354-r2.4).
        val foreignWs = UUID.randomUUID()
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Foreign')", foreignWs, "for-$foreignWs")
        rig.change(foreignWs)
        val foreignSite = svc.createSite(foreignWs, "foreign-held") {}
        rig.hold(foreignWs)
        var authorityCalls = 0
        val countingAuthority =
            ReconcileAuthority {
                authorityCalls++
                ReconcileAuthority.Decision.ADMINISTRATOR
            }
        val realReconcile =
            SiteReconciliation(
                continuity = rig.continuity,
                witness = rig.peer,
                transaction = tx,
                jdbc = jdbc,
                authority = countingAuthority,
                evidence = mockk(relaxed = true),
            )
        val (confinedSvc, confinedReader) =
            siteServices(reconciliation = realReconcile, reconcileDecision = { countingAuthority.decide(workspaceId) })
        shouldThrow<DatapipelinesException> {
            confinedSvc.reconcile(workspaceId, foreignSite.id, 1L, UUID.randomUUID()) {}
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        shouldThrow<DatapipelinesException> {
            confinedSvc.reconcile(workspaceId, UUID.randomUUID(), 1L, UUID.randomUUID()) {}
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        shouldThrow<DatapipelinesException> {
            confinedReader.readHeldRecoveryStatus(workspaceId, foreignSite.id) {}
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        authorityCalls shouldBe 0

        val (unresSvc, _) = siteServices(selectionDecision = SelectionDecision.UnresolvedRequirement("policy"))
        val (unavailSelSvc, _) = siteServices(selectionDecision = SelectionDecision.ProviderUnavailable)
        val pageId = seedReleasedPage("GuardPage", "/guard-page")
        shouldThrow<DatapipelinesException> { unresSvc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {} }.code shouldBe
            PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        shouldThrow<DatapipelinesException> { unavailSelSvc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
    }

    @Test
    fun `activation authority refusals and delegated store, editor-shape, and reconcile seams work`() {
        val pageId = seedReleasedPage("AuthPage", "/auth-page")
        val (unavailSvc, _) = siteServices(policyDecision = PolicyDecision.ProviderUnavailable)
        val site = unavailSvc.createSite(workspaceId, "auth-site") {}
        shouldThrow<DatapipelinesException> { unavailSvc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {} }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE

        val (unresolvedSvc, _) = siteServices(policyDecision = PolicyDecision.Unresolved("policy"))
        shouldThrow<DatapipelinesException> { unresolvedSvc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {} }.code shouldBe
            PagesErrorCodes.PAGE_REQUIREMENT_MISSING

        val (conflictSvc, _) =
            siteServices(
                selectionDecision = SelectionDecision.ActivationConflict(mockk<SelectionImpact>(relaxed = true)),
            )
        shouldThrow<DatapipelinesException> { conflictSvc.activatePage(workspaceId, site.id, pageId, 1, 1L, null) {} }.code shouldBe
            PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT

        // Delegated editor-shape + reconcile mock
        val shapeRef = seedReleasedPublicShape("EditorShape", listOf("title"))
        val editorSvc = mockk<EditorShapeMappingService>()
        every {
            editorSvc.setMapping(
                workspaceId = workspaceId,
                siteId = site.id,
                recordType = "article",
                expectedSiteRevision = 1L,
                shapePin = any(),
                deadlineMs = any(),
                hooks = any(),
                operationId = any(),
                principal = any(),
                approval = any(),
            )
        } returns 2L
        val reconcileSvc = mockk<SiteReconciliation>()
        every { reconcileSvc.reconcile(workspaceId, site.id, 1L, any(), any()) } returns
            SiteReconciliation.Result(site.id, workspaceId, 2L, UUID.randomUUID())
        val (wiredSvc, _) = siteServices(editorShapeMapping = editorSvc, reconciliation = reconcileSvc)
        val principal =
            AuthenticatedPrincipal(
                userId = actorId,
                email = "a@test.local",
                displayName = "Admin",
                authMethod = AuthMethod.OIDC,
                workspaceName = "sm",
                workspace = WorkspaceContext(workspaceId, "sm", WorkspaceRole.WORKSPACE_ADMIN),
            )
        wiredSvc.setEditorShape(principal, workspaceId, site.id, "article", 1L, shapeRef, setOf("title")) shouldBe 2L
        val recOutcome = wiredSvc.reconcile(workspaceId, site.id, 1L, UUID.randomUUID()) {}
        (recOutcome is SiteStatusOutcome.CompactPending || recOutcome is SiteStatusOutcome.Ready) shouldBe true
    }

    private fun siteServices(
        policyApproved: Boolean = false,
        policyDecision: PolicyDecision = if (policyApproved) PolicyDecision.Approved else PolicyDecision.Unresolved("policy"),
        selectionDecision: SelectionDecision = SelectionDecision.Allowed,
        graphAdmission: PagesGraphAdmission = mockk(relaxed = true),
        dsRegistry: DatasourceRegistry = mockk(relaxed = true),
        reconcileDecision: () -> ReconcileAuthority.Decision = { ReconcileAuthority.Decision.UNAVAILABLE },
        editorShapeMapping: EditorShapeMappingService? = null,
        reconciliation: SiteReconciliation? = null,
        presentation: PagesPresentation = PagesPresentations.productionDefault("USD"),
    ): Pair<SiteManagementService, SiteStatusReader> {
        val limits = DesignLimits()
        val compilation = DesignCompilation(Pages.compiler(), mockk(relaxed = true), ClosedDesignReader(), limits, presentation)
        val policy = PolicyPort { policyDecision }
        val selection = ProtectedSelectionPort { selectionDecision }
        val inventory =
            PagesWriterInventory(
                PagesWriterInventory.REQUIRED.mapValues { (id, _) -> BoundWriterAdapter(id, 1) },
            )
        val siteCommands = SiteCommands(rig.writer, inventory, policy) { _, _, _ -> OriginVerificationResult.Verified }
        val certLookup = PagesCertificationLookupService(dsRegistry)
        val reader = SiteStatusReader(jdbc, rig.rules, certLookup, ReconcileAuthority { reconcileDecision() }, limits, presentation)
        val svc =
            SiteManagementService(
                jdbc = jdbc,
                writer = rig.writer,
                siteCommands = siteCommands,
                compilation = compilation,
                compatibility = rig.rules,
                graphAdmission = graphAdmission,
                datasourceRegistry = dsRegistry,
                policyPort = policy,
                protectedSelection = selection,
                presentation = presentation,
                statusReader = reader,
                editorShapeMapping = editorShapeMapping,
                reconciliation = reconciliation,
            )
        return svc to reader
    }

    private fun seedReleasedPublicShape(
        name: String,
        fields: List<String>,
    ): String {
        val shapeId = UUID.randomUUID()
        val fieldsJson =
            fields.joinToString(
                ",",
            ) { """{"id":"$it","label":"$it","type":"STRING","nullable":false,"visibility":"public"}""" }
        val body = """{"name":"$name","fields":[$fieldsJson],"projections":{"public":[${fields.joinToString(
            ",",
        ) { "\"$it\"" }}],"editor":[]}}"""
        jdbc.update("INSERT INTO shapes(id, workspace_id, name, revision) VALUES (?, ?, ?, 1)", shapeId, workspaceId, name)
        jdbc.update(
            "INSERT INTO shape_versions(workspace_id, object_id, version, status, schema_format, body_json, body_hash, " +
                "pins_json, requirements_json, created_by, released_at, released_by) " +
                "VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), ?)",
            workspaceId,
            shapeId,
            body,
            "b".repeat(64),
            actorId,
            actorId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE id = ?", shapeId)
        return "$name@1"
    }

    private fun seedReleasedPage(
        name: String,
        route: String,
    ): UUID {
        val limits = DesignLimits()
        val compilation =
            DesignCompilation(
                Pages.compiler(),
                mockk(relaxed = true),
                ClosedDesignReader(),
                limits,
                PagesPresentations.productionDefault("USD"),
            )
        val cmds = DesignCommands(rig.writer, compilation, rig.rules, true, ProtectedSelectionPort { SelectionDecision.Allowed })
        val sel = SelectionService(cmds, PageReleaseService(cmds), ShapeReleaseService(cmds))
        val svc =
            PagesAuthoringService(
                jdbc,
                cmds,
                sel,
                compilation,
                rig.rules,
                rig.writer,
                PolicyPort { PolicyDecision.Approved },
                ProtectedSelectionPort { SelectionDecision.Allowed },
                limits,
                PagesPresentations.productionDefault("USD"),
                true,
            )
        val body =
            """{"name":"$name","site":"status-site","route":"$route","title":"$name","metadata":{"description":"S","index":true},""" +
                """"layout":"single-column@1","theme":{"preset":"light"},"access_policy":"public-directory",""" +
                """"slots":{"main":[{"id":"h1","component":"heading@1","props":{"text":"Hi"}}]},"parameters":{},"bindings":{}}"""
        val created = svc.createDesign(workspaceId, DesignKind.PAGE, actorId, body.toByteArray()) {}
        svc.lifecycleTransition(
            workspaceId,
            DesignKind.PAGE,
            created.id,
            DesignTransition.RELEASE,
            1,
            created.hash,
            created.revision,
            null,
            false,
            null,
            actorId,
        ) {}
        return created.id
    }

    private fun seedContentStoreBinding(siteId: UUID): UUID {
        val bindingId = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO site_content_stores(workspace_id, binding_id, database_identity, schema_name, schema_level, " +
                "reader_envelope, writer_envelope, credential_generation, epoch) " +
                "VALUES (?, ?, ?, 'public', 1, E'\\\\x01', E'\\\\x02', 1, 1)",
            workspaceId,
            bindingId,
            "db-$bindingId",
        )
        jdbc.update("UPDATE sites SET binding_id = ? WHERE id = ?", bindingId, siteId)
        return bindingId
    }

    private fun tinyPngBase64(): String {
        val img = BufferedImage(4, 4, BufferedImage.TYPE_INT_ARGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }
}
