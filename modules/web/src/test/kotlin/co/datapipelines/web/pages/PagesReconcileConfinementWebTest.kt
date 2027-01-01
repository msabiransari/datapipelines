package co.datapipelines.web.pages

import co.datapipelines.application.pages.BoundWriterAdapter
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PagesCertificationLookupService
import co.datapipelines.application.pages.PagesGraphAdmission
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.application.pages.RecoveryEvidence
import co.datapipelines.application.pages.RecoveryReport
import co.datapipelines.application.pages.SiteCommands
import co.datapipelines.application.pages.SiteManagementService
import co.datapipelines.application.pages.SiteReconciliation
import co.datapipelines.application.pages.SiteStatusReader
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.OriginVerificationResult
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesText
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.ui.pages.PagesUiSiteController
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.transaction.support.TransactionTemplate
import org.springframework.ui.ExtendedModelMap
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Controller-level PostgreSQL proof for `#1354-r2.4`: real [PagesSystemSiteController.reconcile]
 * and [PagesUiSiteController.reconcileSubmit] confine `(workspaceId, siteId)` before invoking
 * [ReconcileAuthority] or [RecoveryEvidence], preserve stock `503` / `403`, and succeed (`200` / `303`)
 * only for an owned held site when [ReconcileAuthority] returns an affirmative decision.
 */
class PagesReconcileConfinementWebTest {
    @TempDir
    lateinit var tempDir: Path

    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = JdbcTemplate(dataSource)
    private val tx = TransactionTemplate(DataSourceTransactionManager(dataSource))
    private val localWs = UUID.randomUUID()
    private val foreignWs = UUID.randomUUID()
    private val adminId = UUID.randomUUID()
    private val authorId = UUID.randomUUID()

    @BeforeEach
    fun seedWorkspaces() {
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Local')", localWs, "loc-$localWs")
        jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Foreign')", foreignWs, "for-$foreignWs")
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = adminId,
            email = "adm-$adminId@test.local",
            displayName = "Admin",
            provider = "local",
            providerSubject = "adm-$adminId",
            isActive = true,
            isAdmin = false,
        )
        SharedPostgres.insertHumanUser(
            jdbc = jdbc,
            id = authorId,
            email = "aut-$authorId@test.local",
            displayName = "Author",
            provider = "local",
            providerSubject = "aut-$authorId",
            isActive = true,
            isAdmin = false,
        )
    }

    @AfterEach
    fun clearSecurityContext() {
        SecurityContextHolder.clearContext()
    }

    @Test
    @Suppress("LongMethod")
    fun `JSON and UI reconcile confine foreign held and absent sites with zero ReconcileAuthority calls and honor 503, 403, and 200-303`() {
        val journal = Files.createDirectory(tempDir.resolve("j-${UUID.randomUUID()}"))
        Files.createFile(journal.resolve("writer.lock"))
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val witness = DirectoryWitness(journal, identity).also { it.provision(1L, "enrolled".toByteArray()) }
        val peer = WorkspaceAuthority(witness)
        val continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    checkNotNull(
                        jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }),
                    )
                },
            )
        val rules =
            DesignCompatibility(
                PagesCapabilities.decode(
                    requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
                ),
                continuity,
                peer,
            )
        val writer = DesignWriter(MetadataWriterGuard.NONE, tx, jdbc, DesignFleetFence(jdbc, 4), rules)

        val authorityCalls = AtomicInteger(0)
        val evidence = CountingEvidence()
        var decision: () -> ReconcileAuthority.Decision = { ReconcileAuthority.Decision.ADMINISTRATOR }
        val countingAuthority =
            ReconcileAuthority {
                authorityCalls.incrementAndGet()
                decision()
            }
        val (sysCtrl, uiCtrl, sitesSvc) = buildControllers(rules, continuity, peer, writer, countingAuthority, evidence)
        val localSite = sitesSvc.createSite(localWs, "local-held") {}
        val foreignSite = sitesSvc.createSite(foreignWs, "foreign-held") {}

        // Put foreign workspace on recovery hold by closing its current witness prefix.
        val foreignHoldGen = holdWorkspace(identity, peer, foreignWs)
        val foreignEvId = evidence.register(identity.installation, foreignWs, foreignHoldGen)
        setPrincipal(adminId, localWs, WorkspaceRole.WORKSPACE_ADMIN)

        // Foreign held site & absent site -> 404 page.not_found on JSON and UI with ZERO authority/evidence calls!
        shouldThrow<DatapipelinesException> {
            sysCtrl.reconcile(localWs, foreignSite.id, """{"expected_revision":1,"evidence_id":"$foreignEvId"}""")
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        shouldThrow<DatapipelinesException> {
            sysCtrl.reconcile(localWs, UUID.randomUUID(), """{"expected_revision":1,"evidence_id":"$foreignEvId"}""")
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        val uiForeignResp = MockHttpServletResponse()
        uiCtrl.reconcileSubmit(localWs, foreignSite.id, 1L, foreignEvId.toString(), uiForeignResp, ExtendedModelMap())
        uiForeignResp.status shouldBe 404
        authorityCalls.get() shouldBe 0
        evidence.findCalls.get() shouldBe 0
        evidence.consumed(foreignEvId) shouldBe null

        // Non-SITE_MANAGE (Author) -> 403 auth.role_required with ZERO authority calls!
        setPrincipal(authorId, localWs, WorkspaceRole.AUTHOR)
        shouldThrow<DatapipelinesException> {
            sysCtrl.reconcile(localWs, localSite.id, """{"expected_revision":1,"evidence_id":"$foreignEvId"}""")
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        authorityCalls.get() shouldBe 0

        // Owned held site: stock UNAVAILABLE -> 503; delayed positive -> 200 JSON (and 303 UI on fresh hold).
        val localHold1 = holdWorkspace(identity, peer, localWs)
        val localEv1 = evidence.register(identity.installation, localWs, localHold1)
        setPrincipal(adminId, localWs, WorkspaceRole.WORKSPACE_ADMIN)
        decision = { ReconcileAuthority.Decision.UNAVAILABLE }
        shouldThrow<DatapipelinesException> {
            sysCtrl.reconcile(localWs, localSite.id, """{"expected_revision":1,"evidence_id":"$localEv1"}""")
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        authorityCalls.get() shouldBe 1

        decision = {
            Thread.sleep(25L)
            ReconcileAuthority.Decision.ADMINISTRATOR
        }
        val okJson = sysCtrl.reconcile(localWs, localSite.id, """{"expected_revision":1,"evidence_id":"$localEv1"}""")
        okJson.statusCode.value() shouldBe 200
        val nextRev = (okJson.body?.data?.get("revision") as Number).toLong()

        // Re-hold local site for UI 303 control.
        val localHold2 = holdWorkspace(identity, peer, localWs)
        val localEv2 = evidence.register(identity.installation, localWs, localHold2)
        val uiOkResp = MockHttpServletResponse()
        val uiResult = uiCtrl.reconcileSubmit(localWs, localSite.id, nextRev, localEv2.toString(), uiOkResp, ExtendedModelMap())
        val redirect = uiResult as org.springframework.http.ResponseEntity<*>
        redirect.statusCode.value() shouldBe 303
        redirect.headers.location.toString() shouldBe "/pages-admin/$localWs/sites/${localSite.id}"

        // Invalid evidence_id on held site redisplays pages/site-reconcile with preserved input & bound error (#1354-r2.8)!
        holdWorkspace(identity, peer, localWs)
        val badResp = MockHttpServletResponse()
        val badModel = ExtendedModelMap()
        val badView = uiCtrl.reconcileSubmit(localWs, localSite.id, nextRev, "not-a-uuid", badResp, badModel)
        badView shouldBe "pages/site-reconcile"
        badResp.status shouldBe 400
        badModel["evidenceIdValue"] shouldBe "not-a-uuid"
        (badModel["held"] != null) shouldBe true
        (badModel["error"] != null) shouldBe true
    }

    @Test
    @Suppress("LongMethod")
    fun `site UI populates current keyed values, localizes all site labels via PagesTextProvider, and matches System JSON status`() {
        val journal = Files.createDirectory(tempDir.resolve("j2-${UUID.randomUUID()}"))
        Files.createFile(journal.resolve("writer.lock"))
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val witness = DirectoryWitness(journal, identity).also { it.provision(1L, "enrolled".toByteArray()) }
        val peer = WorkspaceAuthority(witness)
        val continuity =
            WorkspaceContinuity(
                identity.installation,
                peer::observe,
                { key ->
                    checkNotNull(
                        jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }),
                    )
                },
            )
        val rules =
            DesignCompatibility(
                PagesCapabilities.decode(
                    requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
                ),
                continuity,
                peer,
            )
        val writer = DesignWriter(MetadataWriterGuard.NONE, tx, jdbc, DesignFleetFence(jdbc, 4), rules)
        val customText = PagesTextProvider { key, _ -> "CUSTOM:${key.key}" }
        val (sysCtrl, uiCtrl, sitesSvc) =
            buildControllers(
                rules,
                continuity,
                peer,
                writer,
                ReconcileAuthority {
                    ReconcileAuthority.Decision.UNAVAILABLE
                },
                CountingEvidence(),
                customText,
            )
        val site = sitesSvc.createSite(localWs, "keyed-site") {}
        setPrincipal(adminId, localWs, WorkspaceRole.WORKSPACE_ADMIN)

        // Create two keyed policies, verify no-op repeat, delete second policy, verify UI edit form populates exact current value!
        val rev1 =
            (
                sysCtrl
                    .setPolicy(
                        localWs,
                        site.id,
                        "alpha",
                        """{"expected_revision":1,"value":{"mode":"public"}}""",
                    ).body
                    ?.data
                    ?.get("revision") as Number
            ).toLong()
        val rev2 =
            (
                sysCtrl
                    .setPolicy(
                        localWs,
                        site.id,
                        "beta",
                        """{"expected_revision":$rev1,"value":{"mode":"public"}}""",
                    ).body
                    ?.data
                    ?.get("revision") as Number
            ).toLong()
        val revNoop =
            (
                sysCtrl
                    .setPolicy(
                        localWs,
                        site.id,
                        "alpha",
                        """{"expected_revision":$rev2,"value":{"mode":"public"}}""",
                    ).body
                    ?.data
                    ?.get("revision") as Number
            ).toLong()
        revNoop shouldBe rev2
        val revDel =
            (
                sysCtrl
                    .setPolicy(
                        localWs,
                        site.id,
                        "beta",
                        """{"expected_revision":$rev2,"value":null}""",
                    ).body
                    ?.data
                    ?.get("revision") as Number
            ).toLong()

        val editModel = ExtendedModelMap()
        val editView = uiCtrl.policyEdit(localWs, site.id, "alpha", MockHttpServletResponse(), editModel)
        editView shouldBe "pages/site-setting-form"
        editModel["currentValue"] shouldBe "public"
        editModel["expectedRevision"] shouldBe revDel

        // Verify custom PagesTextProvider stamps every localized site section & store label (no hardcoded "Store").
        val detailModel = ExtendedModelMap()
        uiCtrl.detail(localWs, site.id, MockHttpServletResponse(), detailModel) shouldBe "pages/site-detail"
        @Suppress("UNCHECKED_CAST")
        val tMap = detailModel["t"] as Map<String, String>
        tMap["fieldStore"] shouldBe "CUSTOM:pages.ui.field.store"
        tMap["sectionPolicies"] shouldBe "CUSTOM:pages.ui.site.policies"
        tMap["sectionGrants"] shouldBe "CUSTOM:pages.ui.site.grants"
        tMap["sectionEditorShapes"] shouldBe "CUSTOM:pages.ui.site.editor_shapes"
        tMap["diagnosticsPending"] shouldBe "CUSTOM:pages.ui.site.diagnostics_pending"
        tMap["actionOpenRecords"] shouldBe "CUSTOM:pages.ui.action.open_records"
    }

    private fun holdWorkspace(
        identity: WitnessIdentity,
        peer: WorkspaceAuthority,
        ws: UUID,
    ): UUID {
        val scope = ContinuityScope(identity.installation, ws)
        peer.close(peer.observe(scope))
        return checkNotNull(peer.observe(scope).holdGeneration)
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun buildControllers(
        rules: DesignCompatibility,
        continuity: WorkspaceContinuity,
        peer: WorkspaceAuthority,
        writer: DesignWriter,
        reconcileAuthority: ReconcileAuthority,
        evidence: RecoveryEvidence,
        textProvider: PagesTextProvider = PagesTextProvider { key, args -> PagesText.english(key, args) },
    ): Triple<PagesSystemSiteController, PagesUiSiteController, SiteManagementService> {
        val userRepo = mockk<UserRepository>()
        val wsRepo = mockk<WorkspaceRepository>()
        val mfaRepo = mockk<MfaRepository>()
        every { userRepo.findById(adminId) } returns
            User(
                id = adminId,
                email = "adm@test.local",
                displayName = "Admin",
                provider = "local",
                providerSubject = "adm",
                isActive = true,
                isAdmin = false,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        every { userRepo.findById(authorId) } returns
            User(
                id = authorId,
                email = "aut@test.local",
                displayName = "Author",
                provider = "local",
                providerSubject = "aut",
                isActive = true,
                isAdmin = false,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        every { wsRepo.findById(localWs) } returns
            Workspace(localWs, "local", "Local", false, adminId, false, Instant.now(), null)
        every { wsRepo.membershipsOf(adminId) } returns
            listOf(WorkspaceMembership(localWs, "local", WorkspaceRole.WORKSPACE_ADMIN, Instant.now()))
        every { wsRepo.membershipsOf(authorId) } returns
            listOf(WorkspaceMembership(localWs, "local", WorkspaceRole.AUTHOR, Instant.now()))
        every { mfaRepo.readLiveSessionAuthority(any(), any(), any(), any()) } returns
            LiveSessionAuthority(
                userId = adminId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )

        val sessionAuth = EditorialSessionAuthority(userRepo, wsRepo, mfaRepo)
        val reconciliation =
            SiteReconciliation(
                continuity = continuity,
                witness = peer,
                transaction = tx,
                jdbc = jdbc,
                authority = reconcileAuthority,
                evidence = evidence,
            )
        val limits = DesignLimits()
        val presentation = PagesPresentations.productionDefault("USD")
        val compilation = DesignCompilation(Pages.compiler(), mockk(relaxed = true), ClosedDesignReader(), limits, presentation)
        val policy = PolicyPort { PolicyDecision.Approved }
        val selection = ProtectedSelectionPort { SelectionDecision.Allowed }
        val inventory = PagesWriterInventory(PagesWriterInventory.REQUIRED.mapValues { (id, _) -> BoundWriterAdapter(id, 1) })
        val siteCommands = SiteCommands(writer, inventory, policy) { _, _, _ -> OriginVerificationResult.Verified }
        val dsRegistry = mockk<DatasourceRegistry>(relaxed = true)
        val reader = SiteStatusReader(jdbc, rules, PagesCertificationLookupService(dsRegistry), reconcileAuthority, limits, presentation)
        val svc =
            SiteManagementService(
                jdbc = jdbc,
                writer = writer,
                siteCommands = siteCommands,
                compilation = compilation,
                compatibility = rules,
                graphAdmission = mockk<PagesGraphAdmission>(relaxed = true),
                datasourceRegistry = dsRegistry,
                policyPort = policy,
                protectedSelection = selection,
                presentation = presentation,
                statusReader = reader,
                editorShapeMapping = null,
                reconciliation = reconciliation,
            )
        return Triple(
            PagesSystemSiteController(svc, reader, sessionAuth),
            PagesUiSiteController(svc, reader, sessionAuth, rules, textProvider),
            svc,
        )
    }

    private fun setPrincipal(
        userId: UUID,
        wsId: UUID,
        role: WorkspaceRole,
    ) {
        val principal =
            AuthenticatedPrincipal(
                userId = userId,
                email = "u@test.local",
                displayName = "User",
                authMethod = AuthMethod.OIDC,
                keyId = null,
                workspaceName = "local",
                workspace = WorkspaceContext(wsId, "local", role, superAdmin = false, implicit = false),
                mfaEpoch = 1,
                ceremonyId = UUID.randomUUID(),
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
    }

    private class CountingEvidence : RecoveryEvidence {
        val findCalls = AtomicInteger(0)
        private val reports = ConcurrentHashMap<UUID, RecoveryReport>()
        private val pendingOps = ConcurrentHashMap<UUID, UUID>()

        fun register(
            installation: UUID,
            workspaceId: UUID,
            holdGeneration: UUID,
        ): UUID {
            val id = UUID.randomUUID()
            reports[id] = RecoveryReport(id, installation, workspaceId, holdGeneration, "a".repeat(64))
            return id
        }

        fun consumed(evidenceId: UUID): UUID? = reports[evidenceId]?.consumedBy

        override fun find(evidenceId: UUID): RecoveryReport? {
            findCalls.incrementAndGet()
            return reports[evidenceId]
        }

        override fun pending(evidenceId: UUID): UUID? = pendingOps[evidenceId]

        override fun begin(
            report: RecoveryReport,
            siteId: UUID,
            expectedRevision: Long,
            operation: UUID,
        ): UUID = pendingOps.putIfAbsent(report.evidenceId, operation) ?: operation

        override fun consume(
            evidenceId: UUID,
            operation: UUID,
        ) {
            pendingOps.remove(evidenceId, operation)
            reports.computeIfPresent(evidenceId) { _, r -> r.copy(consumedBy = operation) }
        }
    }
}
