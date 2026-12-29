package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RecordBindingQuery
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordListFilter
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Duration
import java.util.HexFormat
import java.util.UUID

/**
 * Application-layer PostgreSQL verification of P5 editorial orchestration (`EditorialSessionAuthority`,
 * `EditorShapeMappingService`, `EditorialRecordService`, `EditorialReadCoordinator`, `PagesWriterInventory`,
 * `SiteCommands` enablement, `SiteContentStoreService` detach unsettled-work/pending checks, bound
 * `DesignCommands` retained-pin refusal, and `PagesRecoverySweep` owning-marker-lock routing).
 */
class EditorialApplicationPostgresTest {
    @TempDir
    lateinit var tempDir: Path

    private val presentation = PagesPresentations.productionDefault(null)
    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private var rig: EnrolledPeerRig? = null

    @AfterEach
    fun cleanup() {
        rig?.drop()
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$it" CASCADE""") } }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
        createdSchemas.clear()
        createdRoles.clear()
    }

    @Test
    fun `EditorialSessionAuthority enforces roles, channels, opaque workspace isolation, active user and live MFA`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val auth = createSessionAuthority(env)
        val siteId = UUID.randomUUID()
        val otherWs = UUID.randomUUID()

        val author = seedUser(env, WorkspaceRole.AUTHOR, superAdmin = false)
        val wsAdmin = seedUser(env, WorkspaceRole.WORKSPACE_ADMIN, superAdmin = false)
        val superAdmin = seedUser(env, role = null, superAdmin = true)
        val viewer = seedUser(env, WorkspaceRole.VIEWER, superAdmin = false)
        val promoter = seedUser(env, WorkspaceRole.PROMOTER, superAdmin = false)

        // Allowed interactive session roles succeed across READ, EDIT, PUBLISH.
        listOf(author, wsAdmin, superAdmin).forEach { p ->
            EditorialCapability.entries.forEach { cap ->
                auth.authorize(p, env.workspace, siteId, "faq", cap).channelActorRevision shouldBe
                    EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION
            }
        }
        // Viewer and promoter are denied every editorial capability.
        listOf(viewer, promoter).forEach { p ->
            EditorialCapability.entries.forEach { cap ->
                shouldThrow<DatapipelinesException> { auth.authorize(p, env.workspace, siteId, "faq", cap) }.code shouldBe
                    EditorialSessionAuthority.AUTH_FORBIDDEN
            }
        }
        // Non-session channels (API_KEY with every KeyRole, SYSTEM) are denied.
        KeyRole.entries.forEach { role ->
            val keyPrincipal = author.copy(authMethod = AuthMethod.API_KEY, keyKind = ApiKeyKind.ENDPOINT, keyRole = role)
            shouldThrow<DatapipelinesException> {
                auth.authorize(keyPrincipal, env.workspace, siteId, "faq", EditorialCapability.READ)
            }.code shouldBe EditorialSessionAuthority.AUTH_SESSION_REQUIRED
        }
        // Wrong or missing workspace returns opaque 404 workspace.not_found even for super admin.
        shouldThrow<DatapipelinesException> {
            auth.authorize(superAdmin.copy(workspace = null), env.workspace, siteId, "faq", EditorialCapability.READ)
        }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
        shouldThrow<DatapipelinesException> {
            auth.authorize(superAdmin, otherWs, siteId, "faq", EditorialCapability.READ)
        }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND

        // Revoked MFA refuses EDIT/PUBLISH; inactive user refuses all; deactivated workspace gives opaque 404.
        env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", author.userId)
        shouldThrow<DatapipelinesException> {
            auth.authorize(author, env.workspace, siteId, "faq", EditorialCapability.EDIT)
        }.code shouldBe "auth.mfa.required"
        env.jdbc.update("UPDATE users SET is_active = FALSE WHERE id = ?", wsAdmin.userId)
        val freshAuth = createSessionAuthority(env)
        shouldThrow<DatapipelinesException> {
            freshAuth.authorize(wsAdmin, env.workspace, siteId, "faq", EditorialCapability.READ)
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        env.jdbc.update("UPDATE workspaces SET deactivated_at = NOW() WHERE id = ?", env.workspace)
        val postDeactivate = createSessionAuthority(env)
        shouldThrow<DatapipelinesException> {
            postDeactivate.authorize(author, env.workspace, siteId, "faq", EditorialCapability.READ)
        }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
    }

    @Test
    fun `full editorial flow, mappings, previews, public reads, writer inventory, retained pins, detach and sweep`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peer = env.Peer("a").also { it.start() }
        val author = seedUser(env, WorkspaceRole.AUTHOR, superAdmin = false)
        val store = provisionAndRegisterStore(env, peer, "edapp")
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 1500)
        pools.use {
            val h = buildHarness(env, peer, store, pools)
            val site1 = h.siteCommands.createDisabled(env.workspace, "site-one")
            val site2 = h.siteCommands.createDisabled(env.workspace, "site-two")
            val rev1 = attachSite(h, env, store, site1)
            val rev2 = attachSite(h, env, store, site2)
            verifyWriterInventoryAndEnablement(env, h, site1.id, rev1)

            val (shapeV1, shapeV2, unpinnedV1) = releaseShapes(h, env.workspace, author.userId)
            val revAfterMap = h.mapping.setMapping(env.workspace, site1.id, "faq", rev1 + 2L, shapeV1)
            // Idempotent repeat is a no-op returning same revision.
            h.mapping.setMapping(env.workspace, site1.id, "faq", revAfterMap, shapeV1) shouldBe revAfterMap

            val recordId = verifyRecordsPreviewAndPublicReads(env, h, store, author, site1.id, shapeV1, shapeV2)
            verifyMappingSwitchAndRetainedPinRefusal(env, h, author, site1.id, revAfterMap, recordId, shapeV1, shapeV2, unpinnedV1)
            verifyDetachUnsettledAndPending(env, h, site1.id, site2.id, rev2)
            verifySweepOwningMarkerLocks(env, h, store)
        }
    }

    private fun verifyWriterInventoryAndEnablement(
        env: EnrolledPeerRig,
        h: AppHarness,
        siteId: UUID,
        expectedRev: Long,
    ) {
        // Stock RefusingPolicyPort refuses activation.
        shouldThrow<DatapipelinesException> {
            h.siteCommands.enableSite(env.workspace, siteId, expectedRev)
        }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        // Missing editorial writer adapter refuses before any sites.enabled write.
        val missingEditorial =
            SiteCommands(
                h.designWriter,
                PagesWriterInventory.complete().without(PagesWriterInventory.EDITORIAL_RECORD_WRITER),
                PolicyPort { PolicyDecision.Approved },
            )
        shouldThrow<DatapipelinesException> {
            missingEditorial.enableSite(env.workspace, siteId, expectedRev)
        }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        // Complete inventory + approved policy enables and disables cleanly.
        val eligibleCommands = SiteCommands(h.designWriter, PagesWriterInventory.complete(), PolicyPort { PolicyDecision.Approved })
        val enabledRev = eligibleCommands.enableSite(env.workspace, siteId, expectedRev)
        enabledRev shouldBe expectedRev + 1L
        val disabledRev = eligibleCommands.disableSite(env.workspace, siteId, enabledRev)
        disabledRev shouldBe expectedRev + 2L
        eligibleCommands.disableSite(env.workspace, siteId, disabledRev) shouldBe disabledRev
    }

    @Suppress("LongParameterList")
    private fun verifyRecordsPreviewAndPublicReads(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        shapeV1: RecordShapePin,
        shapeV2: RecordShapePin,
    ): UUID {
        val vals1 = mapOf("question" to "Hello?", "answer" to "World", "editor_note" to "canary")
        val createCmd = RecordCommand.Create("hello", shapeV1, vals1, "k-1")
        val created = h.editorial.executeSession(author, env.workspace, siteId, "faq", createCmd)
        created.created shouldBe true
        val seqAfterCreate =
            checkNotNull(
                env
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )
        val replayed = h.editorial.executeSession(author, env.workspace, siteId, "faq", createCmd)
        replayed.replayed shouldBe true
        replayed.id shouldBe created.id
        env
            .prefix()
            .markers
            ?.metadata
            ?.committedSequence shouldBe seqAfterCreate
        val caps = setOf(EditorialCapability.READ, EditorialCapability.EDIT)
        val directActor = ScopedActor(env.workspace, siteId, "faq", author.userId.toString(), "consent:c1:1", caps, false)
        val directCreated = h.editorial.executeDirect(directActor, createCmd.copySlug("hello-direct"))
        (directCreated.id != created.id) shouldBe true
        val published = h.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Publish(created.id, 1L))
        published.publishedRevision shouldBe 1L
        insertPublicGrant(env, siteId, store.tuple.bindingId, "faq", shapeV1, listOf("question", "answer"))
        val draftVals = mapOf("question" to "Draft Q?", "answer" to "Draft A", "editor_note" to "secret-canary")
        val replaceCmd = RecordCommand.Replace(created.id, 2L, "hello", shapeV1, draftVals)
        h.editorial.executeSession(author, env.workspace, siteId, "faq", replaceCmd).editRevision shouldBe 3L
        val faqV1Shape = EditorialValidation.decodeShape(shapeV1, faqShapeV1Json(), presentation)
        verifyPreviewPublicAndOperatorReads(env, h, author, siteId, created.id, directCreated.id, shapeV1, faqV1Shape)
        shapeV2.shapeVersion shouldBe 2
        return created.id
    }

    @Suppress("LongParameterList")
    private fun verifyPreviewPublicAndOperatorReads(
        env: EnrolledPeerRig,
        h: AppHarness,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        recordId: UUID,
        directId: UUID,
        shapeV1: RecordShapePin,
        faqV1Shape: co.datapipelines.pages.EditorialShape,
    ) {
        val preview =
            h.editorial.readWorkingPreview(
                author,
                env.workspace,
                RecordBindingQuery(siteId, "faq", faqV1Shape, listOf("question", "answer"), many = true, required = true),
                previewAuthorized = { true },
                previewGrantApproved = { true },
            )
        preview.rows.any { it.recordId == recordId && it.values["question"] == PagesValue.Text("Draft Q?") } shouldBe true
        preview.rows.forEach { it.values.containsKey("editor_note") shouldBe false }

        val publicRead =
            h.editorial.readPublicBinding(
                env.workspace,
                RecordBindingQuery(siteId, "faq", faqV1Shape, listOf("question", "answer"), many = true, required = true),
                requireSiteEnabled = false,
            )
        publicRead.rows shouldHaveSize 1
        publicRead.rows.single().values["question"] shouldBe PagesValue.Text("Hello?")
        val sitemap =
            h.editorial.readPublicSitemap(
                env.workspace,
                siteId,
                "faq",
                shapeV1.shapeId,
                shapeV1.shapeVersion,
                listOf("question", "answer"),
                "/faq/",
                literalPaths = emptySet(),
                requireSiteEnabled = false,
            )
        sitemap.entries.map { it.path } shouldBe listOf("/faq/hello")
        h.editorial.listOperator(author, env.workspace, siteId, "faq", RecordListFilter.ALL).items shouldHaveSize 2
        val detail = h.editorial.getOperator(author, env.workspace, siteId, "faq", recordId)
        detail.working.values["question"] shouldBe PagesValue.Text("Draft Q?")
        detail.published.shouldNotBeNull().values["question"] shouldBe PagesValue.Text("Hello?")
        h.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Archive(directId, 1L))
    }

    @Suppress("LongParameterList")
    private fun verifyMappingSwitchAndRetainedPinRefusal(
        env: EnrolledPeerRig,
        h: AppHarness,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        revAfterMap: Long,
        recordId: UUID,
        shapeV1: RecordShapePin,
        shapeV2: RecordShapePin,
        unpinnedV1: RecordShapePin,
    ) {
        // Removing mapping while live records exist refuses with 409 page.conflict.
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "faq", revAfterMap, null)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        // Compatible switch to shapeV2 succeeds, then replace on V2 + withdraw leaves V1 pinned only by immutable rev 1!
        val revV2 = h.mapping.setMapping(env.workspace, siteId, "faq", revAfterMap, shapeV2)
        revV2 shouldBe revAfterMap + 1L
        h.editorial.executeSession(
            author,
            env.workspace,
            siteId,
            "faq",
            RecordCommand.Replace(recordId, 3L, "hello", shapeV2, mapOf("question" to "V2 Q", "answer" to "V2 A")),
        )
        h.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Withdraw(recordId, 4L))
        env.jdbc.update("DELETE FROM site_exposure_grants WHERE site_id = ?", siteId)

        // Bound shape discard refuses V1 (retained only in immutable rev 1) with 409 shape.conflict,
        // while unpinned shape discards cleanly!
        val v1Addr = DesignAddress(env.workspace, DesignKind.SHAPE, shapeV1.shapeId)
        val v1Exp = expectedDesign(h, v1Addr, 1)
        shouldThrow<DatapipelinesException> {
            h.selection.commit(SelectionCommand(v1Addr, DesignTransition.DISCARD, v1Exp, author.userId))
        }.code shouldBe PagesErrorCodes.SHAPE_CONFLICT

        val unpinnedAddr = DesignAddress(env.workspace, DesignKind.SHAPE, unpinnedV1.shapeId)
        val unpinnedExp = expectedDesign(h, unpinnedAddr, 1)
        h.selection
            .commit(
                SelectionCommand(unpinnedAddr, DesignTransition.DISCARD, unpinnedExp, author.userId),
            ).currentVersion
            .shouldBeNull()
    }

    private fun verifyDetachUnsettledAndPending(
        env: EnrolledPeerRig,
        h: AppHarness,
        site1Id: UUID,
        site2Id: UUID,
        rev2: Long,
    ) {
        // Plant an unsettled write_admissions row for site2 (empty content_records) -> detach refuses 409 page.conflict.
        val admId = UUID.randomUUID()
        val bindingId = checkNotNull(h.contentStores.activeBinding(env.workspace)).bindingId
        val cmdBytes = ByteArray(32) { 1 }
        env.jdbc.update(
            "INSERT INTO public.write_admissions(decision_id, command_id, command_digest, deadline_at, state, " +
                "caller_kind, caller_id, client_id, subject_id, subject_kind, channel, audience, scope, " +
                "workspace_id, resource_workspace_id, datasource_id, operation_id, resource_id, policy_id, " +
                "role_id, action, version, resource_version, policy_version, grant_revision) " +
                "VALUES (?, ?, ?, NOW() + INTERVAL '5 minutes', 'admitted', 'service', 'svc-1', 'c1', 'svc-1', " +
                "'service', 'rest', 'pages', 'workspace', ?, ?, ?, 'op-1', ?, 'pol-1', 'author', 'edit', 1, 1, 1, 1)",
            admId,
            cmdBytes,
            cmdBytes,
            env.workspace.toString(),
            env.workspace.toString(),
            bindingId.toString(),
            site2Id.toString(),
        )
        shouldThrow<DatapipelinesException> {
            h.contentStores.detach(env.workspace, site2Id, rev2)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        env.prefix().state shouldBe WorkspacePrefix.State.READY
        env.jdbc.update("DELETE FROM public.write_admissions WHERE decision_id = ?", admId)

        // Pending workspace reservation at detach deadline returns 503 page.unavailable.
        val before = env.prefix()
        val m = checkNotNull(before.markers)
        val mc = checkNotNull(m.content)
        val pendingOp = UUID.randomUUID()
        val pendingTarget =
            ParticipantMarkers(
                m.metadata.copy(committedSequence = m.metadata.committedSequence + 1L),
                mc.copy(committedSequence = mc.committedSequence + 1L, epoch = mc.epoch + 1L),
            )
        val res = env.authority.reserve(before, pendingOp, pendingTarget)
        shouldThrow<DatapipelinesException> {
            h.contentStores.detach(env.workspace, site2Id, rev2, deadlineMs = 30L)
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        // Recover that pending reservation via content-owned sweep, then detach empty sibling site2 cleanly!
        h.contentStores.recoverBound(res)
        h.contentStores.detach(env.workspace, site2Id, rev2) shouldBe rev2 + 1L
        site1Id.shouldNotBeNull()
    }

    private fun verifySweepOwningMarkerLocks(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
    ) {
        var clock = 0L
        val sweep =
            PagesRecoverySweep(
                h.compat,
                env.transactions,
                env.jdbc,
                Duration.ofSeconds(10),
                clock = { clock },
                boundRecovery = { res -> h.contentStores.recoverBound(res) },
            )
        // Metadata-owned bound reservation (content epoch unchanged, metadata epoch incremented) -> metadata lock first!
        val before = env.prefix()
        val m = checkNotNull(before.markers)
        val mc = checkNotNull(m.content)
        val metaOp = UUID.randomUUID()
        val metaTarget =
            ParticipantMarkers(
                m.metadata.copy(committedSequence = m.metadata.committedSequence + 1L, epoch = m.metadata.epoch + 1L),
                mc.copy(committedSequence = mc.committedSequence + 1L),
            )
        env.authority.reserve(before, metaOp, metaTarget)
        sweep.tick().awaiting shouldBe 1
        clock += Duration.ofSeconds(15).toNanos()
        sweep.tick().recovered shouldBe 1
        env.prefix().state shouldBe WorkspacePrefix.State.READY
        val contentReceipt =
            h.pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                ContentStoreJournal(db, store.tuple.target.server.schema).readOperation(metaOp)
            }
        contentReceipt.shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
    }

    private data class AppHarness(
        val pools: PagesContentStorePools,
        val compat: DesignCompatibility,
        val designWriter: DesignWriter,
        val designCommands: DesignCommands,
        val selection: SelectionService,
        val siteCommands: SiteCommands,
        val contentStores: SiteContentStoreService,
        val mapping: EditorShapeMappingService,
        val editorial: EditorialRecordService,
    )

    private fun buildHarness(
        env: EnrolledPeerRig,
        peer: EnrolledPeerRig.Peer,
        store: StoreFixture,
        pools: PagesContentStorePools,
    ): AppHarness {
        val mountDir = Files.createDirectory(tempDir.resolve("secrets-${UUID.randomUUID().toString().take(6)}")).toRealPath()
        writeSecret(mountDir, "r1", store.reader)
        writeSecret(mountDir, "w1", store.writer)
        val creds = ContentStoreCredentialAdapter(testEncryptor(), mountDir)
        val startup = EnrolledStartup(env.identity.installation, WitnessTarget(env.location, null), peer.registry)
        val continuity = startup.continuity(env.fleet, env.jdbc, pools.asMarkerProbe())
        val contentStores =
            SiteContentStoreService(continuity, env.authority, env.transactions, env.jdbc, creds, pools, startup::verifiedRegistry)
        val compat = DesignCompatibility(env.fleet, continuity, env.authority, contentStores = contentStores)
        val designWriter = DesignWriter(MetadataWriterGuard.NONE, env.transactions, env.jdbc, DesignFleetFence(env.jdbc, 4), compat)
        val compilation =
            DesignCompilation(Pages.compiler(), mockk<PipelineRepository>(), ClosedDesignReader(), DesignLimits(), presentation)
        val designCommands = DesignCommands(designWriter, compilation, compat, true, RefusingProtectedSelectionPort(), contentStores)
        val selection = SelectionService(designCommands, PageReleaseService(designCommands), ShapeReleaseService(designCommands))
        val siteCommands = SiteCommands(designWriter)
        val mapping = EditorShapeMappingService(continuity, env.authority, env.transactions, env.jdbc, contentStores, presentation)
        val editorial =
            EditorialRecordService(
                continuity,
                env.authority,
                env.transactions,
                env.jdbc,
                contentStores,
                createSessionAuthority(env),
                presentation,
            )
        return AppHarness(pools, compat, designWriter, designCommands, selection, siteCommands, contentStores, mapping, editorial)
    }

    private fun expectedDesign(
        h: AppHarness,
        address: DesignAddress,
        version: Int,
    ): ExpectedDesign =
        h.designWriter.locked(address) { db ->
            val found = requireNotNull(PostgresDesignRepository(db, h.compat, true).find(address, version))
            ExpectedDesign(found.version, found.digest, found.head.revision)
        }

    private fun releaseShapes(
        h: AppHarness,
        workspaceId: UUID,
        actorId: UUID,
    ): Triple<RecordShapePin, RecordShapePin, RecordShapePin> {
        val faqAddr = DesignAddress(workspaceId, DesignKind.SHAPE, UUID.randomUUID())
        h.designCommands.save(DesignEdit(faqAddr, actorId, null), faqShapeV1Json())
        val v1Exp = expectedDesign(h, faqAddr, 1)
        h.selection.commit(SelectionCommand(faqAddr, DesignTransition.RELEASE, v1Exp, actorId))

        h.designCommands.save(DesignEdit(faqAddr, actorId, null), faqShapeV2Json())
        val v2Exp = expectedDesign(h, faqAddr, 2)
        h.selection.commit(SelectionCommand(faqAddr, DesignTransition.RELEASE, v2Exp, actorId))

        val unpinnedAddr = DesignAddress(workspaceId, DesignKind.SHAPE, UUID.randomUUID())
        h.designCommands.save(DesignEdit(unpinnedAddr, actorId, null), faqShapeV1Json("UnusedShape"))
        val uExp = expectedDesign(h, unpinnedAddr, 1)
        h.selection.commit(SelectionCommand(unpinnedAddr, DesignTransition.RELEASE, uExp, actorId))

        return Triple(
            RecordShapePin(faqAddr.id, 1, "FaqEntry", v1Exp.digest),
            RecordShapePin(faqAddr.id, 2, "FaqEntry", v2Exp.digest),
            RecordShapePin(unpinnedAddr.id, 1, "UnusedShape", uExp.digest),
        )
    }

    private fun attachSite(
        h: AppHarness,
        env: EnrolledPeerRig,
        store: StoreFixture,
        site: SiteHead,
    ): Long =
        h.contentStores.attach(
            ContentStoreAttachRequest(
                env.workspace,
                site.id,
                site.revision,
                store.tuple.bindingId,
                store.tuple.target.server.host,
                store.tuple.target.server.port,
                store.tuple.target.server.database,
                store.tuple.target.server.schema,
                "r1",
                "w1",
            ),
            env.fleet,
        )

    private fun insertPublicGrant(
        env: EnrolledPeerRig,
        siteId: UUID,
        bindingId: UUID,
        recordType: String,
        pin: RecordShapePin,
        fields: List<String>,
    ) {
        val fieldsJson = fields.joinToString(",") { "\"$it\"" }
        env.jdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, " +
                "shape_id, shape_version, fields_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, '\"published_records\"'::jsonb, 'public', TRUE, 1)",
            env.workspace,
            siteId,
            UUID.randomUUID(),
            """{"type":"$recordType"}""",
            bindingId,
            pin.shapeId,
            pin.shapeVersion,
            "[$fieldsJson]",
        )
    }

    private fun createSessionAuthority(env: EnrolledPeerRig): EditorialSessionAuthority {
        val named = NamedParameterJdbcTemplate(env.jdbc)
        return EditorialSessionAuthority(
            UserRepository(named),
            WorkspaceRepository(named),
            MfaRepository(named),
            AuthCache(AuthProperties()),
        )
    }

    private fun seedUser(
        env: EnrolledPeerRig,
        role: WorkspaceRole?,
        superAdmin: Boolean,
    ): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        val email = "u-${id.toString().take(8)}@example.invalid"
        env.jdbc.update(
            "INSERT INTO users(id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                "VALUES (?, ?, 'User', 'oidc', ?, TRUE, ?)",
            id,
            email,
            id.toString(),
            superAdmin,
        )
        env.jdbc.update(
            "INSERT INTO member_authenticators(member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step) " +
                "VALUES (?, 'ACTIVE', 1, 'sealed', 1, 0)",
            id,
        )
        if (role != null) {
            env.jdbc.update(
                "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, ?)",
                env.workspace,
                id,
                role.wire,
            )
        }
        return AuthenticatedPrincipal(
            userId = id,
            email = email,
            displayName = "User",
            authMethod = AuthMethod.OIDC,
            workspaceName = "peers",
            workspace = WorkspaceContext(env.workspace, "peers", role ?: WorkspaceRole.VIEWER, superAdmin),
            superAdmin = superAdmin,
            mfaEpoch = 1,
        )
    }

    private fun faqShapeV1Json(name: String = "FaqEntry"): ByteArray =
        """
        {
          "name":"$name",
          "fields":[
            {"id":"question","label":"Question","type":"STRING","nullable":false},
            {"id":"answer","label":"Answer","type":"STRING","nullable":false},
            {"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer"],"editor":["question","answer","editor_note"]}
        }
        """.trimIndent().toByteArray()

    private fun faqShapeV2Json(): ByteArray =
        """
        {
          "name":"FaqEntry",
          "fields":[
            {"id":"question","label":"Question Text","type":"STRING","nullable":false},
            {"id":"answer","label":"Answer Text","type":"STRING","nullable":false},
            {"id":"summary","label":"Summary","type":"STRING","nullable":true},
            {"id":"editor_note","label":"Editor Note","type":"STRING","nullable":true}
          ],
          "projections":{"public":["question","answer","summary"],"editor":["question","answer","summary","editor_note"]}
        }
        """.trimIndent().toByteArray()

    private fun RecordCommand.Create.copySlug(newSlug: String): RecordCommand.Create =
        RecordCommand.Create(newSlug, shapeVersion, values, idempotencyKey, rawBodyBytes)

    private data class StoreFixture(
        val tuple: BindingTuple,
        val reader: StoreLogin,
        val writer: StoreLogin,
    )

    private fun provisionAndRegisterStore(
        env: EnrolledPeerRig,
        peer: EnrolledPeerRig.Peer,
        tag: String,
    ): StoreFixture {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val bindingId = UUID.randomUUID()
        createdSchemas += schema
        createdRoles += listOf(reader, writer, migrator)
        val admin = SharedPostgres.ownerJdbc
        val dbName = SharedPostgres.postgres.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD 'p'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")
        val rawSql = TestRepoFiles.read("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray()))
        val sql =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", env.workspace.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, migrator, "p").use { c -> c.createStatement().use { it.execute(sql) } }
        val sysId =
            checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        val store =
            StoreFixture(
                BindingTuple(env.identity.installation, env.workspace, bindingId, PhysicalTarget(server, sysId)),
                StoreLogin(reader, "p".toCharArray()),
                StoreLogin(writer, "p".toCharArray()),
            )
        val nextPin =
            env.custodian.update(env.published) { cur ->
                EnrollmentRecord(
                    cur.generation + 1,
                    cur.installation,
                    cur.phase,
                    cur.mixedRouting,
                    cur.witness,
                    cur.bindings + (store.tuple to SettlementPackage.ORDINARY),
                    cur.history,
                )
            }
        env.published = nextPin
        peer.mount(Files.readAllBytes(env.operator), nextPin)
        return store
    }

    private fun testEncryptor(): CredentialEncryptor =
        CredentialEncryptor(
            object : KeyProvider {
                override val name: String = "test"
                private val key = DataKey(1, ByteArray(32) { (it + 19).toByte() })

                override fun current(): DataKey = key

                override fun byVersion(version: Int): DataKey? = if (version == 1) key else null
            },
        )

    private fun writeSecret(
        dir: Path,
        name: String,
        login: StoreLogin,
    ) {
        login.useSecret { u, p -> Files.write(dir.resolve(name), WitnessCoordinates.encode(mapOf("username" to u, "password" to p))) }
    }
}
