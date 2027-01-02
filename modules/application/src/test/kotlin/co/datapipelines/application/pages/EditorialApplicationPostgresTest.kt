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
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialLimits
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.EditorialValidationException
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
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * The time limit every post-deadline case gives its operation. The steps that run before the case's hook must end inside it
 * on a loaded machine, so it is several times what they take on a quiet one.
 */
private const val POST_DEADLINE_BUDGET_MS = 5_000L

/**
 * Slept inside the hook of a post-deadline case. The operation's limit began before the hook was entered, so a sleep longer
 * than the limit always ends after it, however long the earlier steps took.
 */
private const val POST_DEADLINE_HOOK_SLEEP_MS = POST_DEADLINE_BUDGET_MS + 50L

/** The pools' own limit for a step that names none (the settle steps inside the hooks): the product default, its ceiling. */
private const val HARNESS_POOL_DEADLINE_MS = 3_000L

/**
 * Application-layer PostgreSQL verification of P5 editorial orchestration (`EditorialSessionAuthority`,
 * `EditorShapeMappingService`, `EditorialRecordService`, `EditorialReadCoordinator`, `PagesWriterInventory`,
 * `SiteCommands` enablement, `SiteContentStoreService` detach unsettled-work/pending checks, bound
 * `DesignCommands` retained-pin refusal, and `PagesRecoverySweep` owning-marker-lock routing).
 */
@Suppress("LargeClass")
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
        auth.authorizeSiteManage(wsAdmin, env.workspace) shouldBe wsAdmin
        auth.authorizeSiteManage(superAdmin, env.workspace) shouldBe superAdmin
        shouldThrow<DatapipelinesException> {
            auth.authorizeSiteManage(author, env.workspace)
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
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
        }.code shouldBe EditorialSessionAuthority.AUTH_MFA_REQUIRED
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
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = HARNESS_POOL_DEADLINE_MS)
        pools.use {
            val h = buildHarness(env, peer, store, pools)
            val site1 = h.siteCommands.createDisabled(env.workspace, "site-one")
            val site2 = h.siteCommands.createDisabled(env.workspace, "site-two")
            val rev1 = attachSite(h, env, store, site1)
            val rev2 = attachSite(h, env, store, site2)
            verifyWriterInventoryAndEnablement(env, h, site1.id, rev1)

            val (shapeV1, shapeV2, unpinnedV1) = releaseShapes(h, env.workspace, author.userId)
            val revAfterMap = h.mapping.setMapping(env.workspace, site1.id, "faq", rev1 + 2L, shapeV1, principal = h.mappingAdmin)
            // Idempotent repeat is a no-op returning same revision.
            h.mapping.setMapping(env.workspace, site1.id, "faq", revAfterMap, shapeV1, principal = h.mappingAdmin) shouldBe revAfterMap

            val recordId = verifyRecordsPreviewAndPublicReads(env, h, store, author, site1.id, shapeV1, shapeV2)
            bindingRowFollowsContent(env) shouldBeGreaterThan 1L
            verifyMappingSwitchAndRetainedPinRefusal(env, h, author, site1.id, revAfterMap, recordId, shapeV1, shapeV2, unpinnedV1)
            verifyDetachUnsettledAndPending(env, h, site1.id, site2.id, rev2)
            verifySweepOwningMarkerLocks(env, h, store)
        }
    }

    @Test
    fun `effect-boundary revocation, trusted projections, approved widening, visibility-before-mapping, wire bounds and lock timeouts`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peer = env.Peer("a").also { it.start() }
        val author = seedUser(env, WorkspaceRole.AUTHOR, superAdmin = false)
        val freshAuthor = seedUser(env, WorkspaceRole.AUTHOR, superAdmin = false)
        val store = provisionAndRegisterStore(env, peer, "r5app")
        val peerB = env.Peer("b").also { it.start() }
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = HARNESS_POOL_DEADLINE_MS)
        pools.use {
            val clockNanos = AtomicLong(1_000_000L)
            val h = buildHarness(env, peer, store, pools, maxRequestBytes = 1024L, authClock = { clockNanos.get() })
            val site1 = h.siteCommands.createDisabled(env.workspace, "site-r5a")
            val site2 = h.siteCommands.createDisabled(env.workspace, "site-r5b")
            val rev1 = attachSite(h, env, store, site1)
            val rev2 = attachSite(h, env, store, site2)
            val (shapeV1, shapeV2, _) = releaseShapes(h, env.workspace, author.userId)
            val revMap1 = h.mapping.setMapping(env.workspace, site1.id, "faq", rev1, shapeV1, principal = h.mappingAdmin)
            h.mapping.setMapping(env.workspace, site2.id, "faq", rev2, shapeV1, principal = h.mappingAdmin)

            verifyTrustedProjectionsAndApprovedWidening(env, h, store, author, site1.id, revMap1, shapeV1, shapeV2)
            verifyVisibilityBeforeMappingAndBoundedWire(env, h, store, author, site1.id, site2.id, shapeV1, shapeV2)
            verifyDisclosureRevocation(env, h, author, site1.id, shapeV2, clockNanos)
            verifyConcurrentDisclosure(env, h, store, author, site1.id, shapeV2)
            verifyWaitAndReservationRevocation(env, h, store, author, freshAuthor, site1.id, shapeV2, clockNanos)
            verifyDelayedReadAndOwningLockTimeouts(env, h, store, freshAuthor, site1.id, shapeV2)
            PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = HARNESS_POOL_DEADLINE_MS).use { peerPools ->
                val second = buildHarness(env, peerB, store, peerPools, authClock = { clockNanos.get() })
                second.contentStores.verifyStartupBindings(env.fleet)
                verifyPostDeadlineLostAckPublishedRevision(env, h, second, store, freshAuthor, site1.id, shapeV2, clockNanos)
            }
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyTrustedProjectionsAndApprovedWidening(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        revMap1: Long,
        shapeV1: RecordShapePin,
        shapeV2: RecordShapePin,
    ) {
        val canary = "CANARY-SECRET-9911"
        val rec =
            h.editorial.executeSession(
                author,
                env.workspace,
                siteId,
                "faq",
                RecordCommand.Create("canary-rec", shapeV1, mapOf("question" to "Q1", "answer" to "A1", "editor_note" to canary), "kc-1"),
            )
        h.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Publish(rec.id, 1L))
        insertPublicGrant(env, siteId, store.tuple.bindingId, "faq", shapeV1, listOf("question", "answer"))

        // 1. Tampered caller-constructed EditorialShape adding editor_note to publicIds is refused before disclosure.
        val realV1 = EditorialValidation.decodeShape(shapeV1, faqShapeV1Json(), presentation)
        val allowed = WorkingPreviewScope(env.workspace, siteId, "faq", realV1.pin, listOf("question"))

        fun preview(
            fields: List<String>,
            grant: WorkingPreviewScope,
        ) = h.editorial.readWorkingPreview(
            author,
            env.workspace,
            RecordBindingQuery(siteId, "faq", realV1, fields, many = true, required = true),
            previewAuthorized = { it == allowed },
            previewGrantApproved = { it == grant },
        )
        preview(allowed.fields, allowed)
            .rows
            .single()
            .values.keys shouldBe setOf("question")
        shouldThrow<DatapipelinesException> {
            preview(listOf("question", "answer"), allowed)
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        listOf(
            allowed.copy(workspaceId = UUID.randomUUID()),
            allowed.copy(siteId = UUID.randomUUID()),
            allowed.copy(recordType = "other"),
            allowed.copy(shapePin = shapeV2),
            allowed.copy(fields = listOf("answer")),
        ).forEach { wrong ->
            shouldThrow<DatapipelinesException> { preview(allowed.fields, wrong) }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        }
        val tamperedV1 = realV1.copy(publicIds = listOf("question", "answer", "editor_note"))
        val tamperedQ = RecordBindingQuery(siteId, "faq", tamperedV1, listOf("question", "editor_note"), many = true, required = true)
        val prevErr =
            shouldThrow<DatapipelinesException> {
                h.editorial.readWorkingPreview(author, env.workspace, tamperedQ, { true }, { true })
            }
        prevErr.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        prevErr.message.orEmpty() shouldNotContain canary
        shouldThrow<DatapipelinesException> {
            h.editorial.readPublicBinding(env.workspace, tamperedQ, requireSiteEnabled = false)
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID

        // 2. Unrelated released OtherFaq@1 with editor_note in publicIds is refused on working preview before disclosure.
        val otherAddr = DesignAddress(env.workspace, DesignKind.SHAPE, UUID.randomUUID())
        val otherJson =
            """{"name":"OtherFaq","fields":[{"id":"question","label":"Q","type":"STRING","nullable":false},""" +
                """{"id":"editor_note","label":"Note","type":"STRING","nullable":true}],""" +
                """"projections":{"public":["question","editor_note"],"editor":["question","editor_note"]}}"""
        h.designCommands.save(DesignEdit(otherAddr, author.userId, null), otherJson.toByteArray())
        val otherExp = expectedDesign(h, otherAddr, 1)
        h.selection.commit(SelectionCommand(otherAddr, DesignTransition.RELEASE, otherExp, author.userId))
        val otherPin = RecordShapePin(otherAddr.id, 1, "OtherFaq", otherExp.digest)
        val otherShape = EditorialValidation.decodeShape(otherPin, otherJson.toByteArray(), presentation)
        val otherErr =
            shouldThrow<DatapipelinesException> {
                h.editorial.readWorkingPreview(
                    author,
                    env.workspace,
                    RecordBindingQuery(siteId, "faq", otherShape, listOf("question", "editor_note"), many = true, required = true),
                    { true },
                    { true },
                )
            }
        otherErr.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        otherErr.message.orEmpty() shouldNotContain canary

        // 3. Invalid non-public field on EMPTY type fails descriptor validation on readPublicBinding & readPublicSitemap.
        insertPublicGrant(env, siteId, store.tuple.bindingId, "empty-type", shapeV1, listOf("question", "editor_note"))
        shouldThrow<DatapipelinesException> {
            h.editorial.readPublicBinding(
                env.workspace,
                RecordBindingQuery(siteId, "empty-type", tamperedV1, listOf("editor_note"), many = true, required = true),
                requireSiteEnabled = false,
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        shouldThrow<DatapipelinesException> {
            h.editorial.readPublicSitemap(
                env.workspace,
                siteId,
                "empty-type",
                shapeV1.shapeId,
                1,
                listOf("editor_note"),
                "/empty/",
                requireSiteEnabled = false,
            )
        }.code shouldBe PagesErrorCodes.PAGE_BINDING_INVALID
        // Empty type mapping removal is refused while dependent reader grant exists, then succeeds once grant is removed.
        env.jdbc.update("DELETE FROM site_exposure_grants WHERE site_id = ? AND sources_json->>'type' = 'empty-type'", siteId)
        insertPublicGrant(env, siteId, store.tuple.bindingId, "empty-type", shapeV1, listOf("question", "answer"))
        val emptyRev = h.mapping.setMapping(env.workspace, siteId, "empty-type", revMap1, shapeV1, principal = h.mappingAdmin)
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "empty-type", emptyRev, null, principal = h.mappingAdmin)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        env.jdbc.update("DELETE FROM site_exposure_grants WHERE site_id = ? AND sources_json->>'type' = 'empty-type'", siteId)
        val revAfterEmptyRemove = h.mapping.setMapping(env.workspace, siteId, "empty-type", emptyRev, null, principal = h.mappingAdmin)

        verifyMappingAuthority(env, h, store, siteId, revAfterEmptyRemove, shapeV2, author)
        // 4. Unapproved public widening (both promoting editor_note & adding summary) refuses 409 page.conflict;
        // non-human actor refuses; approved widening succeeds while preserving old [question, answer] grant.
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "faq", revAfterEmptyRemove, shapeV2, principal = null)
        }.code shouldBe EditorialSessionAuthority.AUTH_SESSION_REQUIRED
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "faq", revAfterEmptyRemove, shapeV2, principal = h.mappingAdmin)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        val promotedPin = releasePromotedNoteShape(h, env.workspace, author.userId, shapeV1.shapeId)
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "faq", revAfterEmptyRemove, promotedPin, principal = h.mappingAdmin)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        // Approved widening to shapeV2 (summary added) succeeds while keeping prior [question, answer] grant intact.
        val revV2 =
            h.mapping.setMapping(
                env.workspace,
                siteId,
                "faq",
                revAfterEmptyRemove,
                shapeV2,
                principal = h.mappingAdmin,
                approval = PublicWideningApproval(env.workspace, siteId, "faq", shapeV2, setOf("summary")),
            )
        revV2 shouldBe revAfterEmptyRemove + 1L
        val grantFields =
            env.jdbc.queryForObject(
                "SELECT fields_json::text FROM site_exposure_grants WHERE site_id = ? AND sources_json->>'type' = 'faq'",
                String::class.java,
                siteId,
            )!!
        grantFields.contains("summary") shouldBe false
        // Public narrowing (switching from shapeV2 back to shapeV1 which drops 'summary') refuses 409 page.conflict.
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(env.workspace, siteId, "faq", revV2, shapeV1, principal = h.mappingAdmin)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        // Add a @2 reader grant including optional 'summary' and verify existing @1-pinned published row reads summary = null.
        insertPublicGrant(env, siteId, store.tuple.bindingId, "faq", shapeV2, listOf("question", "answer", "summary"))
        val v2Shape = EditorialValidation.decodeShape(shapeV2, faqShapeV2Json(), presentation)
        val v2Public =
            h.editorial.readPublicBinding(
                env.workspace,
                RecordBindingQuery(siteId, "faq", v2Shape, listOf("question", "answer", "summary"), many = true, required = true),
                requireSiteEnabled = false,
            )
        val v1RowUnderV2 = v2Public.rows.single { it.values["question"] == PagesValue.Text("Q1") }
        v1RowUnderV2.values.containsKey("summary") shouldBe true
        v1RowUnderV2.values["summary"].shouldBeNull()
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyMappingAuthority(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        siteId: UUID,
        revision: Long,
        pin: RecordShapePin,
        author: AuthenticatedPrincipal,
    ) {
        val before = countOps(env, store)
        val metadataBefore = editorialMetadataState(env)
        val contentBefore = persistedRecords(h, store)
        val siteBefore = mappingSiteState(env, siteId)

        fun unchanged() {
            mappingSiteState(env, siteId) shouldBe siteBefore
            editorialMetadataState(env) shouldBe metadataBefore
            persistedRecords(h, store) shouldBe contentBefore
        }

        val approval = PublicWideningApproval(env.workspace, siteId, "faq", pin, setOf("summary"))

        fun change(
            actor: AuthenticatedPrincipal?,
            grant: PublicWideningApproval?,
            operationId: UUID = UUID.randomUUID(),
        ) = h.mapping.setMapping(
            env.workspace,
            siteId,
            "faq",
            revision,
            pin,
            operationId = operationId,
            principal = actor,
            approval = grant,
        )
        val blocked = listOf(author, seedUser(env, WorkspaceRole.VIEWER, false), seedUser(env, WorkspaceRole.PROMOTER, false))
        for (actor in blocked) {
            shouldThrow<DatapipelinesException> { change(actor, approval) }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
            unchanged()
        }
        shouldThrow<DatapipelinesException> { change(null, approval) }.code shouldBe EditorialSessionAuthority.AUTH_SESSION_REQUIRED
        unchanged()
        for (method in listOf(AuthMethod.API_KEY, AuthMethod.PROMOTION, AuthMethod.SYSTEM)) {
            shouldThrow<DatapipelinesException> {
                change(h.mappingAdmin.copy(authMethod = method), approval)
            }.code shouldBe EditorialSessionAuthority.AUTH_SESSION_REQUIRED
            unchanged()
        }
        listOf(
            approval.copy(workspaceId = UUID.randomUUID()),
            approval.copy(siteId = UUID.randomUUID()),
            approval.copy(recordType = "other"),
            approval.copy(shapePin = pin.copy(shapeVersion = 1)),
        ).forEach { wrong ->
            shouldThrow<DatapipelinesException> { change(h.mappingAdmin, wrong) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
            unchanged()
        }
        val incorrectApprovals = listOf(null, approval.copy(addedPublicFields = setOf("editor_note")))
        incorrectApprovals.forEachIndexed { index, grant ->
            val operationId = UUID.randomUUID()
            shouldThrow<DatapipelinesException> { change(h.mappingAdmin, grant, operationId) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
            mappingSiteState(env, siteId) shouldBe siteBefore
            persistedRecords(h, store).take(3) shouldBe contentBefore.take(3)
            countOps(env, store) shouldBe (before.first + index + 1 to before.second + index + 1)
            verifyEditorialJournalOutcome(env, h, store, operationId, OperationOutcome.CANCELLED)
            env.prefix().state shouldBe WorkspacePrefix.State.READY
        }

        fun status(value: String) {
            val discarded = if (value == "DISCARDED") java.sql.Timestamp.from(java.time.Instant.now()) else null
            env.jdbc.update(
                "UPDATE shape_versions SET status = ?, discarded_at = ? WHERE object_id = ? AND version = ?",
                value,
                discarded,
                pin.shapeId,
                pin.shapeVersion,
            )
        }
        var cancelled: UUID? = null
        try {
            shouldThrow<DatapipelinesException> {
                h.mapping.setMapping(
                    env.workspace,
                    siteId,
                    "faq",
                    revision,
                    pin,
                    principal = h.mappingAdmin,
                    approval = approval,
                    hooks =
                        EditorMappingHooks(beforeMetadataLock = {
                            cancelled = it.operationId
                            status("DISCARDED")
                        }),
                )
            }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        } finally {
            status("RELEASED")
        }
        mappingSiteState(env, siteId) shouldBe siteBefore
        countOps(env, store) shouldBe (before.first + incorrectApprovals.size + 1 to before.second + incorrectApprovals.size + 1)
        verifyEditorialJournalOutcome(env, h, store, cancelled.shouldNotBeNull(), OperationOutcome.CANCELLED)
    }

    private fun mappingSiteState(
        env: EnrolledPeerRig,
        siteId: UUID,
    ): List<String?> =
        listOf(
            "SELECT revision::text FROM sites WHERE id = ?",
            "SELECT jsonb_agg(to_jsonb(m) ORDER BY m.editor_type)::text FROM site_editor_shapes m WHERE m.site_id = ?",
            "SELECT jsonb_agg(to_jsonb(g) ORDER BY g.grant_id)::text FROM site_exposure_grants g WHERE g.site_id = ?",
        ).map { env.owner.queryForObject(it, String::class.java, siteId) }

    private fun releasePromotedNoteShape(
        h: AppHarness,
        workspaceId: UUID,
        actorId: UUID,
        shapeId: UUID,
    ): RecordShapePin {
        val addr = DesignAddress(workspaceId, DesignKind.SHAPE, shapeId)
        val json =
            """{"name":"FaqEntry","fields":[""" +
                """{"id":"question","label":"Q","type":"STRING","nullable":false},""" +
                """{"id":"answer","label":"A","type":"STRING","nullable":false},""" +
                """{"id":"editor_note","label":"Note","type":"STRING","nullable":true}],""" +
                """"projections":{"public":["question","answer","editor_note"],"editor":["question","answer","editor_note"]}}"""
        h.designCommands.save(DesignEdit(addr, actorId, null), json.toByteArray())
        val exp = expectedDesign(h, addr, 3)
        h.selection.commit(SelectionCommand(addr, DesignTransition.RELEASE, exp, actorId))
        return RecordShapePin(shapeId, 3, "FaqEntry", exp.digest)
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyVisibilityBeforeMappingAndBoundedWire(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        site1Id: UUID,
        site2Id: UUID,
        stalePin: RecordShapePin,
        activePin: RecordShapePin,
    ) {
        val siblingRec =
            h.editorial.executeSession(
                author,
                env.workspace,
                site2Id,
                "faq",
                RecordCommand.Create("sib-rec", stalePin, mapOf("question" to "SQ", "answer" to "SA"), "ksib"),
            )
        val opsBefore = countOps(env, store)
        val unseenId = UUID.randomUUID()
        // Nonexistent ID, sibling-site ID, and unmapped other-type ID all return 404 content.not_found BEFORE 409 conflict with 0 ops.
        for ((targetType, targetId) in listOf("faq" to unseenId, "faq" to siblingRec.id, "unmapped" to siblingRec.id)) {
            shouldThrow<DatapipelinesException> {
                h.editorial.executeSession(
                    author,
                    env.workspace,
                    site1Id,
                    targetType,
                    RecordCommand.Replace(targetId, 1L, "s", stalePin, mapOf("question" to "Q", "answer" to "A")),
                )
            }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                h.editorial.executeSession(author, env.workspace, site1Id, targetType, RecordCommand.Publish(targetId, 1L))
            }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                h.editorial.executeSession(author, env.workspace, site1Id, targetType, RecordCommand.Withdraw(targetId, 1L))
            }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
            shouldThrow<DatapipelinesException> {
                h.editorial.executeSession(author, env.workspace, site1Id, targetType, RecordCommand.Archive(targetId, 1L))
            }.code shouldBe PagesErrorCodes.CONTENT_NOT_FOUND
        }
        countOps(env, store) shouldBe opsBefore

        // Visible record with stale shape pin returns 409 content.conflict pre-reservation with 0 ops.
        val visibleRec =
            h.editorial.executeSession(
                author,
                env.workspace,
                site1Id,
                "faq",
                RecordCommand.Create("vis-rec", activePin, mapOf("question" to "VQ", "answer" to "VA"), "kvis"),
            )
        val opsAfterVis = countOps(env, store)
        shouldThrow<DatapipelinesException> {
            h.editorial.executeSession(
                author,
                env.workspace,
                site1Id,
                "faq",
                RecordCommand.Replace(visibleRec.id, 1L, "vis-rec", stalePin, mapOf("question" to "VQ2", "answer" to "VA2")),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        countOps(env, store) shouldBe opsAfterVis

        // Bounded wire Create exact-fit 1024 bytes (201) + replay (200) + Replace (200) vs 1025 bytes (413) + depths 64/65/100/101 (400).
        val baseWire = """{"slug":"wire-fit","shape_version":"FaqEntry@2","values":{"question":"","answer":"A"}}"""
        val padLen = 1024 - baseWire.toByteArray(Charsets.UTF_8).size
        val exact1024 = """{"slug":"wire-fit","shape_version":"FaqEntry@2","values":{"question":"${"q".repeat(padLen)}","answer":"A"}}"""
        exact1024.toByteArray(Charsets.UTF_8).size shouldBe 1024
        val wCreated = h.editorial.executeSessionCreateWire(author, env.workspace, site1Id, "faq", "kw-1024", exact1024.toByteArray())
        wCreated.created shouldBe true
        val wReplayed = h.editorial.executeSessionCreateWire(author, env.workspace, site1Id, "faq", "kw-1024", exact1024.toByteArray())
        wReplayed.replayed shouldBe true
        wReplayed.id shouldBe wCreated.id

        val repBase = """{"expected_revision":1,"slug":"wire-fit","shape_version":"FaqEntry@2","values":{"question":"","answer":"B"}}"""
        val repPad = 1024 - repBase.toByteArray(Charsets.UTF_8).size
        val repExact =
            """{"expected_revision":1,"slug":"wire-fit","shape_version":"FaqEntry@2",""" +
                """"values":{"question":"${"r".repeat(repPad)}","answer":"B"}}"""
        repExact.toByteArray(Charsets.UTF_8).size shouldBe 1024
        h.editorial
            .executeSessionReplaceWire(author, env.workspace, site1Id, "faq", wCreated.id, repExact.toByteArray())
            .editRevision shouldBe 2L

        val state = persistedRecords(h, store) to editorialMetadataState(env)
        val unchanged: () -> Unit = { (persistedRecords(h, store) to editorialMetadataState(env)) shouldBe state }

        fun create(
            body: String,
            key: String,
        ) = h.editorial.executeSessionCreateWire(author, env.workspace, site1Id, "faq", key, body.toByteArray())

        fun replace(body: String) =
            h.editorial.executeSessionReplaceWire(author, env.workspace, site1Id, "faq", wCreated.id, body.toByteArray())

        fun submit(command: RecordCommand) = h.editorial.executeSession(author, env.workspace, site1Id, "faq", command)
        verifyOversizedCommands(exact1024, repExact, activePin, wCreated.id, ::create, ::replace, ::submit, unchanged)
        verifyInvalidWire(baseWire, repBase, ::create, ::replace, unchanged)
        verifyProgrammaticDepth(activePin, wCreated.id, ::submit, unchanged)
        verifyMalformedEnvelopes(
            baseWire,
            repBase,
            { bytes, key -> h.editorial.executeSessionCreateWire(author, env.workspace, site1Id, "faq", key, bytes) },
            { bytes -> h.editorial.executeSessionReplaceWire(author, env.workspace, site1Id, "faq", wCreated.id, bytes) },
            unchanged,
        )
    }

    @Suppress("LongParameterList")
    private fun verifyOversizedCommands(
        exact1024: String,
        repExact: String,
        activePin: RecordShapePin,
        recordId: UUID,
        create: (String, String) -> Any,
        replace: (String) -> Any,
        submit: (RecordCommand) -> Any,
        unchanged: () -> Unit,
    ) {
        val padLen = exact1024.substringAfter("\"question\":\"").substringBefore('"').length
        val repPad = repExact.substringAfter("\"question\":\"").substringBefore('"').length
        val over = exact1024.replace("wire-fit", "wire-fits")
        val overReplace = repExact.replace("wire-fit", "wire-fits")
        val big = mapOf("question" to "q".repeat(padLen + 1), "answer" to "A")
        val bigReplace = mapOf("question" to "r".repeat(repPad + 1), "answer" to "B")
        val oversized =
            listOf<() -> Any>(
                { create(over, "kw-1025") },
                { create(over, "kw-1024") },
                { replace(overReplace) },
                { submit(RecordCommand.Create("wire-fit", activePin, big, "kw-1025")) },
                { submit(RecordCommand.Create("wire-fit", activePin, big, "kw-1024")) },
                { submit(RecordCommand.Replace(recordId, 2L, "wire-fit", activePin, bigReplace)) },
            )
        oversized.forEach { call ->
            shouldThrow<DatapipelinesException> { call() }.code shouldBe PagesErrorCodes.PAGE_LIMIT_EXCEEDED
            unchanged()
        }
    }

    private fun verifyProgrammaticDepth(
        shape: RecordShapePin,
        recordId: UUID,
        submit: (RecordCommand) -> Any,
        unchanged: () -> Unit,
    ) {
        for (depth in listOf(64, 65, 100, 101, 5_000)) {
            var nested: Any = 1
            repeat(depth - 2) { nested = mapOf("a" to nested) }
            val values = mapOf("question" to nested, "answer" to "A")
            val variants =
                listOf<() -> RecordCommand>(
                    { RecordCommand.Create("wire-fit", shape, values, "new") },
                    { RecordCommand.Create("wire-fit", shape, values, "kw-1024") },
                    { RecordCommand.Replace(recordId, 2L, "wire-fit", shape, values) },
                )
            variants.forEach { command ->
                val refusal = shouldThrow<EditorialValidationException> { submit(command()) }
                refusal.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
                if (depth == 64) {
                    refusal.issues.any { it.path == "/values/question" } shouldBe true
                } else {
                    refusal.issues.single().code shouldBe "too_deep"
                }
                unchanged()
            }
        }
    }

    private fun verifyMalformedEnvelopes(
        createBody: String,
        replaceBody: String,
        create: (ByteArray, String) -> Any,
        replace: (ByteArray) -> Any,
        unchanged: () -> Unit,
    ) {
        val malformedUtf8Byte = 0xC0.toByte()

        fun invalid(body: String) =
            listOf(
                body.replaceFirst("{", "{\"slug\":\"duplicate\",").toByteArray(),
                body.replaceFirst("{", "{\"unexpected\":0,").toByteArray(),
                body.replace("\"question\":", "\"unlisted\":null,\"question\":").toByteArray(),
                (body + " true").toByteArray(),
                body
                    .replace("\"question\":\"\"", "\"question\":\"~\"")
                    .toByteArray()
                    .map {
                        if (it == '~'.code.toByte()) malformedUtf8Byte else it
                    }.toByteArray(),
            )
        val invalidCreate = invalid(createBody)
        val invalidReplace = invalid(replaceBody)
        for ((wire, replacement) in invalidCreate.zip(invalidReplace)) {
            listOf<() -> Any>({ create(wire, "new") }, { create(wire, "kw-1024") }, { replace(replacement) }).forEach { call ->
                shouldThrow<EditorialValidationException> { call() }.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
                unchanged()
            }
        }
    }

    private fun editorialMetadataState(env: EnrolledPeerRig): String? =
        env.owner.queryForObject(
            "SELECT jsonb_agg(to_jsonb(op) ORDER BY operation_id)::text FROM site_operations op WHERE workspace_id = ?",
            String::class.java,
            env.workspace,
        )

    private fun verifyInvalidWire(
        baseWire: String,
        repBase: String,
        create: (String, String) -> Any,
        replace: (String) -> Any,
        unchanged: () -> Unit,
    ) {
        val overflow = baseWire.replace("@2", "@2147483648")
        val replaceOverflow = repBase.replace("@2", "@2147483648")
        val badVersions = listOf<() -> Any>({ create(overflow, "new") }, { create(overflow, "kw-1024") }, { replace(replaceOverflow) })
        badVersions.forEach { call ->
            shouldThrow<EditorialValidationException> { call() }.issues.single().path shouldBe "shape_version"
            unchanged()
        }
        for (depth in listOf(64, 65, 100, 101)) {
            val nested = "{\"a\":".repeat(depth - 2) + "1" + "}".repeat(depth - 2)
            val wire = baseWire.replace("\"question\":\"\"", "\"question\":$nested")
            val rep = repBase.replace("\"question\":\"\"", "\"question\":$nested")
            listOf<() -> Any>({ create(wire, "new") }, { create(wire, "kw-1024") }, { replace(rep) }).forEach { call ->
                val err = shouldThrow<EditorialValidationException> { call() }
                err.code shouldBe PagesErrorCodes.CONTENT_INVALID_RECORD
                if (depth == 64) {
                    err.issues.any { it.path == "/values/question" } shouldBe true
                } else {
                    err.issues.single().code shouldBe "too_deep"
                }
                unchanged()
            }
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyDisclosureRevocation(
        env: EnrolledPeerRig,
        h: AppHarness,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
        clockNanos: AtomicLong,
    ) {
        val values = mapOf("question" to "disclose", "answer" to "only when authorized")
        val create = RecordCommand.Create("disclose", activePin, values, "disclose")

        fun replay(
            command: RecordCommand.Create,
            hooks: EditorialHooks,
        ) = h.editorial.executeSession(author, env.workspace, siteId, "faq", command, hooks = hooks)
        val record = replay(create, EditorialHooks.NONE)
        val mismatch = RecordCommand.Create("changed", activePin, values, "disclose")
        val revoke =
            EditorialHooks(
                beforeReplayDisclosure = {
                    env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", author.userId)
                },
            )
        for (command in listOf(create, mismatch)) {
            try {
                shouldThrow<DatapipelinesException> { replay(command, revoke) }.code shouldBe EditorialSessionAuthority.AUTH_MFA_REQUIRED
            } finally {
                env.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", author.userId)
            }
        }
        replay(create, EditorialHooks.NONE).id shouldBe record.id
        shouldThrow<DatapipelinesException> { replay(mismatch, EditorialHooks.NONE) }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        val shape = EditorialValidation.decodeShape(activePin, faqShapeV2Json(), presentation)
        val query = RecordBindingQuery(siteId, "faq", shape, listOf("question"), many = true, required = true)
        var issued = true
        var grantChecks = 0
        shouldThrow<DatapipelinesException> {
            h.editorial.readWorkingPreview(
                author,
                env.workspace,
                query,
                { true },
                {
                    grantChecks++
                    issued
                },
                hooks = EditorialHooks(beforeOperatorDisclosure = { issued = false }),
            )
        }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        grantChecks shouldBe 2
        val reads =
            listOf<(EditorialHooks) -> Any>(
                { h.editorial.listOperator(author, env.workspace, siteId, "faq", hooks = it) },
                { h.editorial.getOperator(author, env.workspace, siteId, "faq", record.id, hooks = it) },
                { h.editorial.readWorkingPreview(author, env.workspace, query, { true }, { true }, hooks = it) },
            )

        fun role(value: String) {
            env.jdbc.update("UPDATE workspace_members SET role = ? WHERE user_id = ?", value, author.userId)
            clockNanos.addAndGet(Duration.ofSeconds(120).toNanos())
        }
        for (read in reads) {
            read(EditorialHooks.NONE)
            try {
                shouldThrow<DatapipelinesException> {
                    read(EditorialHooks(beforeOperatorDisclosure = { role("viewer") }))
                }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
            } finally {
                role("author")
            }
        }
    }

    @Suppress("LongParameterList")
    private fun verifyConcurrentDisclosure(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        pin: RecordShapePin,
    ) {
        val values = mapOf("question" to "safe", "answer" to "retained")
        for (mismatch in listOf(false, true)) {
            val name = "compete-$mismatch"
            val winner = RecordCommand.Create(name, pin, values, name)
            val delayed = if (mismatch) RecordCommand.Create("changed-body", pin, values, name) else winner
            val cancelledId = UUID.randomUUID()
            val acceptedId = h.editorial.executeSession(author, env.workspace, siteId, "faq", winner).id
            val counts = countOps(env, store)
            val before = persistedRecords(h, store)
            // Delay visibility of the real receipt until the lock boundary. Both stores contain the original committed operation.
            val receipts = ContentStoreContract.qualified(store.tuple.target.server.schema, "content_create_requests")

            fun key(
                from: String,
                to: String,
            ) {
                val sql = "UPDATE $receipts SET idempotency_key = ? WHERE record_id = ? AND idempotency_key = ?"
                SharedPostgres.ownerJdbc.update(sql, to, acceptedId, from) shouldBe 1
            }
            key(name, "paused-$name")
            val hooks =
                EditorialHooks(
                    afterReservationBeforeContentLock = { key("paused-$name", name) },
                    beforeReplayDisclosure = {
                        env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", author.userId)
                    },
                )
            try {
                shouldThrow<DatapipelinesException> {
                    h.editorial.executeSession(author, env.workspace, siteId, "faq", delayed, hooks = hooks, operationId = cancelledId)
                }.code shouldBe EditorialSessionAuthority.AUTH_MFA_REQUIRED
            } finally {
                env.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", author.userId)
            }
            countOps(env, store) shouldBe (counts.first + 1 to counts.second + 1)
            persistedRecords(h, store).take(3) shouldBe before.take(3)
            h.pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                val log = ContentStoreJournal(db, store.tuple.target.server.schema)
                log.readOperation(cancelledId).shouldNotBeNull().outcome shouldBe OperationOutcome.CANCELLED
            }
            val record = h.editorial.getOperator(author, env.workspace, siteId, "faq", acceptedId)
            record.editRevision shouldBe 1L
            record.working.slug shouldBe name
            env.prefix().state shouldBe WorkspacePrefix.State.READY
            h.editorial.executeSession(author, env.workspace, siteId, "faq", winner).id shouldBe acceptedId
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyWaitAndReservationRevocation(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        freshAuthor: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
        clockNanos: AtomicLong,
    ) {
        // Warm cache on same peer with a successful read.
        h.editorial
            .listOperator(author, env.workspace, siteId, "faq")
            .items
            .isNotEmpty() shouldBe true

        fun mfa(epoch: Int) {
            env.jdbc.update("UPDATE member_authenticators SET epoch = ? WHERE member_id = ?", epoch, author.userId)
        }

        fun member(role: String) {
            env.jdbc.update("UPDATE workspace_members SET role = ? WHERE user_id = ?", role, author.userId)
            clockNanos.addAndGet(Duration.ofSeconds(120).toNanos())
        }

        val variants =
            listOf(
                Triple(EditorialSessionAuthority.AUTH_MFA_REQUIRED, { mfa(2) }, { mfa(1) }),
                Triple(EditorialSessionAuthority.AUTH_FORBIDDEN, { member("viewer") }, { member("author") }),
            )
        for ((expected, revoke, restore) in variants) {
            try {
                verifyReservationRevocation(env, h, store, author, siteId, activePin, revoke, expected)
            } finally {
                restore()
            }
            try {
                verifyPendingWaitRevocation(env, h, store, author, freshAuthor, siteId, activePin, revoke, expected)
            } finally {
                restore()
            }
        }

        // Matched unknown workspace (principal.workspace.id == unknownId) returns opaque 404 workspace.not_found.
        val unknownWs = UUID.randomUUID()
        val matchedUnknown = freshAuthor.copy(workspace = WorkspaceContext(unknownWs, "ghost", WorkspaceRole.AUTHOR, false))
        shouldThrow<DatapipelinesException> {
            h.editorial.listOperator(matchedUnknown, unknownWs, siteId, "faq")
        }.code shouldBe EditorialSessionAuthority.WORKSPACE_NOT_FOUND
    }

    @Suppress("LongParameterList")
    private fun verifyReservationRevocation(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        pin: RecordShapePin,
        revoke: () -> Unit,
        expected: String,
    ) {
        val before = countOps(env, store)
        val beforeRows = persistedRecords(h, store).take(3)
        val operationId = UUID.randomUUID()
        val command = RecordCommand.Create("rev-after-res", pin, mapOf("question" to "Q", "answer" to "A"), "kr-res")
        shouldThrow<DatapipelinesException> {
            h.editorial.executeSession(
                author,
                env.workspace,
                siteId,
                "faq",
                command,
                hooks = EditorialHooks(afterReservationBeforeContentLock = { revoke() }),
                operationId = operationId,
            )
        }.code shouldBe expected
        env.prefix().state shouldBe WorkspacePrefix.State.READY
        persistedRecords(h, store).take(3) shouldBe beforeRows
        countOps(env, store) shouldBe (before.first + 1 to before.second + 1)
        verifyEditorialJournalOutcome(env, h, store, operationId, OperationOutcome.CANCELLED)
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyPendingWaitRevocation(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        freshAuthor: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
        revoke: () -> Unit,
        expected: String,
    ) {
        val before = countOps(env, store)
        val ownerId = UUID.randomUUID()
        val contenderId = UUID.randomUUID()
        val ownerPaused = CountDownLatch(1)
        val releaseOwner = CountDownLatch(1)
        val waiterPaused = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fOwner =
                pool.submit<UUID> {
                    h.editorial
                        .executeSession(
                            freshAuthor,
                            env.workspace,
                            siteId,
                            "faq",
                            RecordCommand.Create(
                                "wait-owner",
                                activePin,
                                mapOf("question" to "OQ", "answer" to "OA"),
                                "kw-own-$expected",
                            ),
                            deadlineMs = 4000L,
                            operationId = ownerId,
                            hooks =
                                EditorialHooks(
                                    afterReservationBeforeContentLock = {
                                        ownerPaused.countDown()
                                        check(releaseOwner.await(5, TimeUnit.SECONDS))
                                    },
                                ),
                        ).id
                }
            check(ownerPaused.await(5, TimeUnit.SECONDS))
            val fContender =
                pool.submit<Result<Any>> {
                    runCatching {
                        h.editorial.executeSession(
                            author,
                            env.workspace,
                            siteId,
                            "faq",
                            RecordCommand.Create("wait-contender", activePin, mapOf("question" to "WQ", "answer" to "WA"), "kw-cnt"),
                            deadlineMs = 4000L,
                            operationId = contenderId,
                            hooks = EditorialHooks(onPendingWait = { waiterPaused.countDown() }),
                        )
                    }
                }
            check(waiterPaused.await(5, TimeUnit.SECONDS))
            revoke()
            releaseOwner.countDown()
            val acceptedId = fOwner.get(10, TimeUnit.SECONDS)
            (fContender.get(10, TimeUnit.SECONDS).exceptionOrNull() as DatapipelinesException).code shouldBe expected
            env.prefix().state shouldBe WorkspacePrefix.State.READY
            countOps(env, store) shouldBe (before.first + 1 to before.second + 1)
            verifyEditorialJournalOutcome(env, h, store, ownerId, OperationOutcome.COMMITTED)
            verifyEditorialJournalOutcome(env, h, store, contenderId, null)
            h.editorial
                .getOperator(freshAuthor, env.workspace, siteId, "faq", acceptedId)
                .working.slug shouldBe "wait-owner"
            val added = persistedRecords(h, store)
            added[2].contains("kw-cnt") shouldBe false
            added[0].contains("wait-contender") shouldBe false
        } finally {
            releaseOwner.countDown()
            pool.shutdownNow()
        }
    }

    private fun verifyEditorialJournalOutcome(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        operationId: UUID,
        expected: OperationOutcome?,
    ) {
        h.pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
            val receipt = ContentStoreJournal(db, store.tuple.target.server.schema).readOperation(operationId)
            receipt?.outcome shouldBe expected
        }
        env.owner
            .query(
                "SELECT status FROM site_operations WHERE workspace_id = ? AND operation_id = ?",
                { rs, _ -> rs.getString("status") },
                env.workspace,
                operationId,
            ).singleOrNull() shouldBe expected?.name
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyDelayedReadAndOwningLockTimeouts(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
    ) {
        // Hold content_store_state FOR UPDATE on an external connection beyond request & sweep budget.
        val stateTbl = ContentStoreContract.qualified(store.tuple.target.server.schema, "content_store_state")
        val seqBefore =
            checkNotNull(
                env
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence,
            )
        DriverManager
            .getConnection(
                SharedPostgres.postgres.jdbcUrl,
                SharedPostgres.postgres.username,
                SharedPostgres.postgres.password,
            ).use { ext ->
                ext.autoCommit = false
                ext.createStatement().use { it.execute("SELECT 1 FROM $stateTbl WHERE singleton FOR UPDATE") }
                try {
                    var reachedLockBoundary = false
                    val timeoutEx =
                        shouldThrow<DatapipelinesException> {
                            h.editorial.executeSession(
                                author,
                                env.workspace,
                                siteId,
                                "faq",
                                RecordCommand.Create("lock-to", activePin, mapOf("question" to "LT", "answer" to "LT"), "klt"),
                                deadlineMs = 400L,
                                hooks = EditorialHooks(afterReservationBeforeContentLock = { reachedLockBoundary = true }),
                            )
                        }
                    reachedLockBoundary shouldBe true
                    timeoutEx.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                    env.prefix().state shouldBe WorkspacePrefix.State.PENDING
                    env
                        .prefix()
                        .pending
                        .shouldNotBeNull()
                        .predecessor.markers.metadata.committedSequence shouldBe seqBefore
                    env.jdbc.queryForObject(
                        "SELECT committed_sequence FROM site_continuity WHERE workspace_id = ?",
                        Long::class.java,
                        env.workspace,
                    ) shouldBe seqBefore

                    var clock = 0L
                    val sweep =
                        PagesRecoverySweep(
                            h.compat,
                            env.transactions,
                            env.jdbc,
                            Duration.ofSeconds(1),
                            clock = { clock },
                            boundRecovery = { res, deadline -> h.contentStores.recoverBoundAt(res, deadline) },
                            recoveryDeadlineMs = 100L,
                        )
                    sweep.tick().awaiting shouldBe 1
                    clock += Duration.ofSeconds(2).toNanos()
                    sweep.tick().deferred shouldBe 1
                    env.prefix().state shouldBe WorkspacePrefix.State.PENDING
                } finally {
                    ext.rollback()
                }
            }
        // Release external lock -> sweep recovers cleanly!
        h.contentStores.recoverBound(checkNotNull(env.prefix().pending))
        env.prefix().state shouldBe WorkspacePrefix.State.READY

        // Hold site_continuity FOR UPDATE on external connection during metadata-owned mapping write -> bounded 503 + preserved PENDING!
        val siteRev = env.jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId)!!
        checkNotNull(env.jdbc.dataSource).connection.use { ext ->
            ext.autoCommit = false
            ext.prepareStatement("SELECT 1 FROM site_continuity WHERE workspace_id = ? FOR UPDATE").use { st ->
                st.setObject(1, env.workspace)
                st.executeQuery().use { it.next() shouldBe true }
            }
            try {
                shouldThrow<DatapipelinesException> {
                    h.mapping.setMapping(
                        env.workspace,
                        siteId,
                        "other-mapped",
                        siteRev,
                        activePin,
                        principal = h.mappingAdmin,
                        deadlineMs = 120L,
                    )
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                env.prefix().state shouldBe WorkspacePrefix.State.PENDING
                shouldThrow<DatapipelinesException> {
                    PagesRecoverySweep(h.compat, env.transactions, env.jdbc, Duration.ZERO, recoveryDeadlineMs = 100L)
                        .recoverReservation(checkNotNull(env.prefix().pending))
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                env.prefix().state shouldBe WorkspacePrefix.State.PENDING
            } finally {
                ext.rollback()
            }
        }
        PagesRecoverySweep(h.compat, env.transactions, env.jdbc, Duration.ZERO, recoveryDeadlineMs = 1000L)
            .recoverReservation(checkNotNull(env.prefix().pending))
        env.prefix().state shouldBe WorkspacePrefix.State.READY
        verifyFiveReadPathsDelayedSqlTimeout(env, h, store, author, siteId, activePin)
    }

    private fun whileLocked(
        owner: JdbcTemplate,
        relation: String,
        checkRead: () -> Unit,
    ) {
        checkNotNull(owner.dataSource).connection.use { db ->
            db.autoCommit = false
            db.createStatement().use { st ->
                st.execute("SET LOCAL lock_timeout = '1500ms'")
                st.execute("LOCK TABLE $relation IN ACCESS EXCLUSIVE MODE")
            }
            try {
                checkRead()
            } finally {
                db.rollback()
            }
        }
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyFiveReadPathsDelayedSqlTimeout(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
    ) {
        val pubRec =
            h.editorial.executeSession(
                author,
                env.workspace,
                siteId,
                "faq",
                RecordCommand.Create("read-to-pub", activePin, mapOf("question" to "RT", "answer" to "RT"), "k-rto"),
            )
        h.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Publish(pubRec.id, 1L))
        val v2Shape = EditorialValidation.decodeShape(activePin, faqShapeV2Json(), presentation)
        val q = RecordBindingQuery(siteId, "faq", v2Shape, listOf("question", "answer"), many = true, required = true)
        val schema = store.tuple.target.server.schema
        val recTbl = ContentStoreContract.qualified(schema, "content_records")
        val pubTbl = ContentStoreContract.qualified(schema, "published_content_records")
        for (lock in listOf("$recTbl, $pubTbl", "sites", "shape_versions")) {
            val owner = if (lock == "sites" || lock == "shape_versions") env.owner else SharedPostgres.ownerJdbc
            whileLocked(owner, lock) {
                if (lock != "shape_versions") {
                    shouldThrow<DatapipelinesException> {
                        h.editorial.listOperator(author, env.workspace, siteId, "faq", deadlineMs = 100L)
                    }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                }
                shouldThrow<DatapipelinesException> {
                    h.editorial.getOperator(author, env.workspace, siteId, "faq", pubRec.id, deadlineMs = 100L)
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                shouldThrow<DatapipelinesException> {
                    h.editorial.readWorkingPreview(author, env.workspace, q, { true }, { true }, deadlineMs = 100L)
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                shouldThrow<DatapipelinesException> {
                    h.editorial.readPublicBinding(env.workspace, q, requireSiteEnabled = false, deadlineMs = 100L)
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                shouldThrow<DatapipelinesException> {
                    h.editorial.readPublicSitemap(
                        env.workspace,
                        siteId,
                        "faq",
                        activePin.shapeId,
                        activePin.shapeVersion,
                        listOf("question", "answer"),
                        "/faq/",
                        requireSiteEnabled = false,
                        deadlineMs = 100L,
                    )
                }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
            }
        }
        verifyDisclosureDeadlineLocks(env, h, author, q, pubRec.id)
        // After releasing external table locks, all 5 read paths succeed cleanly.
        h.editorial
            .listOperator(author, env.workspace, siteId, "faq")
            .items
            .isNotEmpty() shouldBe true
        h.editorial.getOperator(author, env.workspace, siteId, "faq", pubRec.id).id shouldBe pubRec.id
        h.editorial
            .readWorkingPreview(author, env.workspace, q, { true }, { true })
            .rows
            .isNotEmpty() shouldBe true
        h.editorial
            .readPublicBinding(env.workspace, q, requireSiteEnabled = false)
            .rows
            .isNotEmpty() shouldBe true
        h.editorial
            .readPublicSitemap(
                env.workspace,
                siteId,
                "faq",
                activePin.shapeId,
                activePin.shapeVersion,
                listOf("question", "answer"),
                "/faq/",
                requireSiteEnabled = false,
            ).complete shouldBe true
    }

    private fun verifyDisclosureDeadlineLocks(
        env: EnrolledPeerRig,
        h: AppHarness,
        author: AuthenticatedPrincipal,
        query: RecordBindingQuery,
        recordId: UUID,
    ) {
        val site = query.siteId
        val type = query.recordType
        val pin = query.shape.pin
        val budgetMs = POST_DEADLINE_BUDGET_MS
        val readers =
            listOf<Pair<String, (EditorialHooks) -> Any>>(
                "listOperator" to { h.editorial.listOperator(author, env.workspace, site, type, deadlineMs = budgetMs, hooks = it) },
                "getOperator" to {
                    h.editorial.getOperator(
                        author,
                        env.workspace,
                        site,
                        type,
                        recordId,
                        deadlineMs = budgetMs,
                        hooks = it,
                    )
                },
                "readWorkingPreview" to
                    { h.editorial.readWorkingPreview(author, env.workspace, query, { true }, { true }, deadlineMs = budgetMs, hooks = it) },
                "readPublicBinding" to
                    { h.editorial.readPublicBinding(env.workspace, query, requireSiteEnabled = false, deadlineMs = budgetMs, hooks = it) },
                "readPublicSitemap" to {
                    h.editorial.readPublicSitemap(
                        env.workspace,
                        site,
                        type,
                        pin.shapeId,
                        pin.shapeVersion,
                        query.fields,
                        "/faq/",
                        requireSiteEnabled = false,
                        deadlineMs = budgetMs,
                        hooks = it,
                    )
                },
            )
        readers.forEach { (name, read) ->
            val source = checkNotNull(env.owner.dataSource)
            source.connection.use { lock ->
                source.connection.use { observer ->
                    observeDisclosure(name, budgetMs, lock, observer, read)
                }
            }
        }
    }

    private fun observeDisclosure(
        name: String,
        budgetMs: Long,
        lock: java.sql.Connection,
        observer: java.sql.Connection,
        read: (EditorialHooks) -> Any,
    ) {
        lock.autoCommit = false
        val idleMs = POST_DEADLINE_BUDGET_MS * 2
        val holder =
            lock.createStatement().use { st ->
                st.executeQuery("SELECT pg_backend_pid()").use { rs ->
                    check(rs.next()) { "$name: missing lock backend" }
                    rs.getInt(1)
                }
            }
        val hookMs = AtomicLong(-1)
        val answerMs = AtomicLong(-1)
        val start = System.nanoTime()

        fun elapsed() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
        val blockDisclosure = {
            lock.createStatement().use { st ->
                st.execute("SET LOCAL lock_timeout = '500ms'")
                st.execute("SET LOCAL idle_in_transaction_session_timeout = '${idleMs}ms'")
                st.execute("LOCK TABLE sites IN ACCESS EXCLUSIVE MODE")
            }
            hookMs.set(elapsed())
        }
        val hooks = EditorialHooks(beforeOperatorDisclosure = blockDisclosure, beforePublicDisclosure = blockDisclosure)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val task =
                pool.submit<DatapipelinesException?> {
                    try {
                        read(hooks)
                        null
                    } catch (refusal: DatapipelinesException) {
                        refusal
                    } finally {
                        answerMs.set(elapsed())
                    }
                }
            val backend = disclosureWaiter(observer, holder) { !task.isDone && elapsed() < idleMs }
            val seenMs = elapsed()
            val refusal = task.get((idleMs - elapsed()).coerceAtLeast(0L), TimeUnit.MILLISECONDS)
            val took = answerMs.get()
            checkNotNull(refusal) { "$name: no exception after $took ms" }
            val timing = "after $took ms of $budgetMs ms"
            val reason = "$name: refused ${refusal.code}"
            check(hookMs.get() >= 0) { "$reason before the disclosure hook $timing" }
            checkNotNull(backend) { "$reason after the disclosure hook (${hookMs.get()} ms) without a lock wait, $timing" }
            check(refusal.code == PagesErrorCodes.PAGE_UNAVAILABLE) { "$reason $timing" }
            check(!lock.autoCommit) { "$name: lock transaction lost $timing" }
            lock.createStatement().use { st ->
                st.executeQuery("SELECT 1").use { check(it.next() && it.getInt(1) == 1) { "$name: lock probe failed $timing" } }
            }
            println("$name: backend=$backend hook=${hookMs.get()}ms wait=${seenMs}ms refusal=${took}ms code=${refusal.code}")
        } catch (timeout: java.util.concurrent.TimeoutException) {
            throw AssertionError("$name: no answer after ${elapsed()} ms", timeout)
        } finally {
            pool.shutdownNow()
            lock.rollback()
        }
    }

    private fun disclosureWaiter(
        observer: java.sql.Connection,
        holder: Int,
        running: () -> Boolean,
    ): Int? {
        val sql = "SELECT pid FROM pg_stat_activity WHERE ? = ANY(pg_blocking_pids(pid)) AND wait_event_type = 'Lock'"
        observer.prepareStatement(sql).use { query ->
            query.setInt(1, holder)
            while (running()) {
                val pid = waitingBackend(query)
                if (pid != null) return pid
                Thread.sleep(5)
            }
        }
        return null
    }

    private fun waitingBackend(query: java.sql.PreparedStatement): Int? =
        query.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }

    @Suppress("LongParameterList", "LongMethod")
    private fun verifyPostDeadlineLostAckPublishedRevision(
        env: EnrolledPeerRig,
        h: AppHarness,
        peerB: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
        clockNanos: AtomicLong,
    ) {
        fun createDraft(slug: String) =
            h.editorial.executeSession(
                author,
                env.workspace,
                siteId,
                "faq",
                RecordCommand.Create(slug, activePin, mapOf("question" to "LA", "answer" to "LA"), slug),
            )
        val draft = createDraft("lost-ack-pub")
        // 1. Post-deadline proven CANCELLED across witness + metadata + content -> 409 content.conflict.
        var cancelHookRan = false
        shouldThrow<DatapipelinesException> {
            h.editorial.executeSession(
                author,
                env.workspace,
                siteId,
                "faq",
                RecordCommand.Publish(draft.id, 1L),
                deadlineMs = POST_DEADLINE_BUDGET_MS,
                hooks =
                    EditorialHooks(
                        afterReservationBeforeContentLock = { res ->
                            cancelHookRan = true
                            h.contentStores.recoverBound(res)
                            Thread.sleep(POST_DEADLINE_HOOK_SLEEP_MS)
                        },
                    ),
            )
        }.code shouldBe PagesErrorCodes.CONTENT_CONFLICT
        cancelHookRan shouldBe true

        // 2. Post-deadline lost-ack proven COMMITTED across witness + metadata + content -> returns true publishedRevision=1L!
        val v2Shape = EditorialValidation.decodeShape(activePin, faqShapeV2Json(), presentation)
        val actor =
            ScopedActor(
                env.workspace,
                siteId,
                "faq",
                author.userId.toString(),
                EditorialLimits.SESSION_CHANNEL_ACTOR_REVISION,
                setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                true,
            )
        var commitHookRan = false

        fun delayedPublish(
            id: UUID,
            expectedRevision: Long = 1L,
            afterSettlement: () -> Unit = {},
        ) = h.editorial.executeSession(
            author,
            env.workspace,
            siteId,
            "faq",
            RecordCommand.Publish(id, expectedRevision),
            deadlineMs = POST_DEADLINE_BUDGET_MS,
            hooks =
                EditorialHooks(
                    afterReservationBeforeContentLock = { res ->
                        commitHookRan = true
                        peerB.contentStores.activeBinding(env.workspace).shouldNotBeNull()
                        peerB.pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                            db.autoCommit = false
                            val journal = ContentStoreJournal(db, store.tuple.target.server.schema)
                            journal.write(res, auditActor = actor.stableActor) { lockedDb ->
                                val ctx =
                                    RecordService.WriteContext(
                                        db = lockedDb,
                                        schema = store.tuple.target.server.schema,
                                        bindingId = store.tuple.bindingId,
                                        activeShape = v2Shape,
                                        shapeLoader = { _, _ -> v2Shape },
                                        exposedReaders = emptyList(),
                                        presentation = presentation,
                                    )
                                val exec = RecordService().execute(actor, RecordCommand.Publish(id, expectedRevision), ctx)
                                val applied = exec as RecordService.ExecutionOutcome.Applied
                                applied.receipt.id to applied.receipt.editRevision
                            }
                            db.commit()
                        }
                        peerB.contentStores.recoverBound(res)
                        verifyEditorialJournalOutcome(env, peerB, store, res.operationId, OperationOutcome.COMMITTED)
                        afterSettlement()
                        Thread.sleep(POST_DEADLINE_HOOK_SLEEP_MS)
                    },
                ),
        )
        try {
            val failure =
                shouldThrow<DatapipelinesException> {
                    delayedPublish(draft.id) {
                        env.jdbc.update("UPDATE member_authenticators SET epoch = 2 WHERE member_id = ?", author.userId)
                    }
                }
            io.kotest.assertions.withClue(failure.stackTraceToString()) {
                failure.code shouldBe EditorialSessionAuthority.AUTH_MFA_REQUIRED
            }
        } finally {
            env.jdbc.update("UPDATE member_authenticators SET epoch = 1 WHERE member_id = ?", author.userId)
        }
        val demoted = createDraft("lost-ack-demoted")
        try {
            shouldThrow<DatapipelinesException> {
                delayedPublish(demoted.id) {
                    env.jdbc.update("UPDATE workspace_members SET role = 'viewer' WHERE user_id = ?", author.userId)
                    clockNanos.addAndGet(Duration.ofSeconds(120).toNanos())
                }
            }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        } finally {
            env.jdbc.update("UPDATE workspace_members SET role = 'author' WHERE user_id = ?", author.userId)
            clockNanos.addAndGet(Duration.ofSeconds(120).toNanos())
        }
        val demotedResult = peerB.editorial.getOperator(author, env.workspace, siteId, "faq", demoted.id)
        demotedResult.editRevision shouldBe 2L
        demotedResult.published?.revision shouldBe 1L
        val detail = h.editorial.getOperator(author, env.workspace, siteId, "faq", draft.id)
        detail.published.shouldNotBeNull()
        val control = createDraft("lost-ack-control")
        val receipt = delayedPublish(control.id)
        commitHookRan shouldBe true
        receipt.id shouldBe control.id
        receipt.editRevision shouldBe 2L
        receipt.publishedRevision shouldBe 1L
        val moved = createDraft("lost-ack-moved")
        val historical =
            delayedPublish(moved.id) {
                peerB.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Withdraw(moved.id, 2L))
            }
        historical.editRevision shouldBe 2L
        historical.publishedRevision shouldBe 1L
        val withdrawn = h.editorial.getOperator(author, env.workspace, siteId, "faq", moved.id)
        withdrawn.editRevision shouldBe 3L
        withdrawn.published shouldBe null
        val changed = createDraft("lost-ack-multi-revision")
        val changedValues = mapOf("question" to "changed", "answer" to "retained")
        h.editorial.executeSession(
            author,
            env.workspace,
            siteId,
            "faq",
            RecordCommand.Replace(changed.id, 1L, "lost-ack-multi-revision", activePin, changedValues),
        )
        shouldThrow<DatapipelinesException> {
            delayedPublish(changed.id, expectedRevision = 2L) {
                peerB.editorial.executeSession(author, env.workspace, siteId, "faq", RecordCommand.Withdraw(changed.id, 3L))
            }
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        val updated = h.editorial.getOperator(author, env.workspace, siteId, "faq", changed.id)
        updated.editRevision shouldBe 4L
        updated.working.revision shouldBe 2L
        updated.published shouldBe null
        verifyCorruptSettlementProofs(env, h, store, author, siteId, activePin)
        verifyDirectWireAndMappingPostDeadline(env, h, author, siteId, activePin)
    }

    @Suppress("LongParameterList")
    private fun verifyCorruptSettlementProofs(
        env: EnrolledPeerRig,
        h: AppHarness,
        store: StoreFixture,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        pin: RecordShapePin,
    ) {
        val siteRev = env.jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId)!!
        val sweep = PagesRecoverySweep(h.compat, env.transactions, env.jdbc, Duration.ZERO)
        for (alteration in SettlementAlteration.entries) {
            for (mapping in listOf(false, true)) {
                var cleanup: (() -> Unit)? = null
                val settleAndAlter: (WorkspaceReservation) -> Unit = { reservation ->
                    if (mapping) sweep.recoverReservation(reservation) else h.contentStores.recoverBound(reservation)
                    verifyEditorialJournalOutcome(env, h, store, reservation.operationId, OperationOutcome.CANCELLED)
                    cleanup = alterSettlementProof(env, store, reservation.operationId, alteration)
                    Thread.sleep(POST_DEADLINE_HOOK_SLEEP_MS)
                }
                try {
                    shouldThrow<DatapipelinesException> {
                        if (mapping) {
                            h.mapping.setMapping(
                                env.workspace,
                                siteId,
                                "corrupt-proof",
                                siteRev,
                                pin,
                                POST_DEADLINE_BUDGET_MS,
                                EditorMappingHooks(beforeMetadataLock = settleAndAlter),
                                principal = h.mappingAdmin,
                            )
                        } else {
                            val cmd = RecordCommand.Create("corrupt-proof", pin, mapOf("question" to "Q", "answer" to "A"), "k-proof")
                            h.editorial.executeSession(
                                author,
                                env.workspace,
                                siteId,
                                "faq",
                                cmd,
                                deadlineMs = POST_DEADLINE_BUDGET_MS,
                                hooks = EditorialHooks(afterReservationBeforeContentLock = settleAndAlter),
                            )
                        }
                    }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
                    cleanup.shouldNotBeNull()
                } finally {
                    cleanup?.invoke()
                }
                env.prefix().state shouldBe WorkspacePrefix.State.READY
            }
        }
    }

    private enum class SettlementAlteration { MISSING_CONTENT, CONTENT_EPOCH, METADATA_EPOCH }

    private fun alterSettlementProof(
        env: EnrolledPeerRig,
        store: StoreFixture,
        operationId: UUID,
        alteration: SettlementAlteration,
    ): () -> Unit {
        val table = ContentStoreContract.qualified(store.tuple.target.server.schema, "content_operations")
        val owner = SharedPostgres.ownerJdbc
        return when (alteration) {
            SettlementAlteration.MISSING_CONTENT -> {
                val temporary = UUID.randomUUID()
                val sql = "UPDATE $table SET operation_id = ?, receipt_ref = ? WHERE operation_id = ?"
                owner.update(sql, temporary, temporary, operationId) shouldBe 1
                val restore: () -> Unit = { owner.update(sql, operationId, operationId, temporary) shouldBe 1 }
                restore
            }

            SettlementAlteration.CONTENT_EPOCH -> {
                val sql = "UPDATE $table SET committed_epoch = committed_epoch + ? WHERE operation_id = ?"
                owner.update(sql, 1L, operationId) shouldBe 1
                val restore: () -> Unit = { owner.update(sql, -1L, operationId) shouldBe 1 }
                restore
            }

            SettlementAlteration.METADATA_EPOCH -> {
                val sql =
                    "UPDATE site_operations SET receipt_json = jsonb_set(receipt_json, '{metadata_epoch}', " +
                        "to_jsonb((receipt_json->>'metadata_epoch')::bigint + ?::bigint)) WHERE operation_id = ?"
                env.owner.update(sql, 1L, operationId) shouldBe 1
                val restore: () -> Unit = { env.owner.update(sql, -1L, operationId) shouldBe 1 }
                restore
            }
        }
    }

    private fun verifyDirectWireAndMappingPostDeadline(
        env: EnrolledPeerRig,
        h: AppHarness,
        author: AuthenticatedPrincipal,
        siteId: UUID,
        activePin: RecordShapePin,
    ) {
        val raw = """{"slug":"dir-wire","shape_version":"FaqEntry@2","values":{"question":"DW","answer":"DW"}}"""
        val uid = author.userId.toString()
        val readOnly = ScopedActor(env.workspace, siteId, "faq", uid, "consent:c2:1", setOf(EditorialCapability.READ), false)
        shouldThrow<DatapipelinesException> {
            h.editorial.executeDirectCreateWire(readOnly, "k-dw-no", raw.byteInputStream())
        }.code shouldBe EditorialSessionAuthority.AUTH_FORBIDDEN
        val editActor = readOnly.copy(capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT))
        h.editorial.executeDirectCreateWire(editActor, "k-dw-ok", raw.byteInputStream()).created shouldBe true

        val siteRev = env.jdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteId)!!
        val sweep = PagesRecoverySweep(h.compat, env.transactions, env.jdbc, Duration.ZERO)
        val cancelHooks =
            EditorMappingHooks(
                beforeMetadataLock = { res ->
                    sweep.recoverReservation(res)
                    Thread.sleep(POST_DEADLINE_HOOK_SLEEP_MS)
                },
            )
        shouldThrow<DatapipelinesException> {
            h.mapping.setMapping(
                env.workspace,
                siteId,
                "post-dl-cancel",
                siteRev,
                activePin,
                POST_DEADLINE_BUDGET_MS,
                cancelHooks,
                principal = h.mappingAdmin,
            )
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        val commitHooks =
            EditorMappingHooks(
                beforeMetadataLock = { res ->
                    env.transactions.execute {
                        env.jdbc.execute(
                            org.springframework.jdbc.core.ConnectionCallback { db ->
                                co.datapipelines.pages
                                    .WorkspaceJournal(db)
                                    .write(res) { siteRev + 1L }
                            },
                        )
                    }
                    sweep.recoverReservation(res)
                    Thread.sleep(POST_DEADLINE_HOOK_SLEEP_MS)
                },
            )
        h.mapping.setMapping(
            env.workspace,
            siteId,
            "post-dl-commit",
            siteRev,
            activePin,
            POST_DEADLINE_BUDGET_MS,
            commitHooks,
            principal = h.mappingAdmin,
        ) shouldBe
            siteRev + 1L
    }

    private fun persistedRecords(
        h: AppHarness,
        store: StoreFixture,
    ): List<String> =
        h.pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
            listOf("content_records", "content_record_revisions", "content_create_requests", "content_operations").map { table ->
                val relation = ContentStoreContract.qualified(store.tuple.target.server.schema, table)
                db.createStatement().use { statement ->
                    statement.executeQuery("SELECT COALESCE(jsonb_agg(to_jsonb(t) ORDER BY to_jsonb(t)), '[]') FROM $relation t").use {
                        check(it.next())
                        it.getString(1)
                    }
                }
            }
        }

    private fun countOps(
        env: EnrolledPeerRig,
        store: StoreFixture,
    ): Pair<Int, Int> {
        val metaOps =
            env.jdbc.queryForObject(
                "SELECT count(*) FROM site_operations WHERE workspace_id = ?",
                Int::class.java,
                env.workspace,
            )!!
        val contentOps =
            DriverManager
                .getConnection(SharedPostgres.postgres.jdbcUrl, SharedPostgres.postgres.username, SharedPostgres.postgres.password)
                .use { db ->
                    val tbl = ContentStoreContract.qualified(store.tuple.target.server.schema, "content_operations")
                    db.createStatement().use { st ->
                        st.executeQuery("SELECT count(*) FROM $tbl").use { rs ->
                            check(rs.next())
                            rs.getInt(1)
                        }
                    }
                }
        return metaOps to contentOps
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
        // Missing editorial writer adapter (omitted from actual installed adapters) refuses before any sites.enabled write.
        val missingEditorial =
            SiteCommands(
                h.designWriter,
                PagesWriterInventory.fromAdapters(
                    h.liveAdapters.filterNot { it.adapterId == PagesWriterInventory.EDITORIAL_RECORD_WRITER },
                ),
                PolicyPort { PolicyDecision.Approved },
            )
        shouldThrow<DatapipelinesException> {
            missingEditorial.enableSite(env.workspace, siteId, expectedRev)
        }.code shouldBe PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        // Complete live adapter inventory + approved policy enables and disables cleanly.
        val eligibleCommands =
            SiteCommands(
                h.designWriter,
                PagesWriterInventory.fromAdapters(h.liveAdapters, env.fleet),
                PolicyPort { PolicyDecision.Approved },
            )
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

    private fun selectionServices(commands: DesignCommands) =
        SelectionService(commands, PageReleaseService(commands), ShapeReleaseService(commands))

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
            h.mapping.setMapping(env.workspace, siteId, "faq", revAfterMap, null, principal = h.mappingAdmin)
        }.code shouldBe PagesErrorCodes.PAGE_CONFLICT

        // Compatible switch to shapeV2 (explicitly approving summary public widening) succeeds,
        // then replace on V2 + withdraw leaves V1 pinned only by immutable rev 1!
        val revV2 =
            h.mapping.setMapping(
                env.workspace,
                siteId,
                "faq",
                revAfterMap,
                shapeV2,
                principal = h.mappingAdmin,
                approval = PublicWideningApproval(env.workspace, siteId, "faq", shapeV2, setOf("summary")),
            )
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
        bindingRowFollowsContent(env) shouldBe mc.epoch
        h.contentStores.detach(env.workspace, site2Id, rev2) shouldBe rev2 + 1L
        bindingRowFollowsContent(env)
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
                boundRecovery = { res, deadline -> h.contentStores.recoverBoundAt(res, deadline) },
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
        bindingRowFollowsContent(env) shouldBe mc.epoch
    }

    /** The active binding row holds the epoch of the witnessed content marker, which a reconciliation requires; answers it. */
    private fun bindingRowFollowsContent(env: EnrolledPeerRig): Long {
        val witnessed =
            env
                .prefix()
                .markers
                ?.content
                .shouldNotBeNull()
                .epoch
        val sql = "SELECT epoch FROM site_content_stores WHERE workspace_id = ? AND retired_at IS NULL"
        env.jdbc.queryForObject(sql, Long::class.java, env.workspace) shouldBe witnessed
        return witnessed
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
        val mappingAdmin: AuthenticatedPrincipal,
        val editorial: EditorialRecordService,
        val liveAdapters: List<PagesWriterAdapter>,
    )

    private fun buildHarness(
        env: EnrolledPeerRig,
        peer: EnrolledPeerRig.Peer,
        store: StoreFixture,
        pools: PagesContentStorePools,
        maxRequestBytes: Long = co.datapipelines.pipeline.RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
        authClock: () -> Long = System::nanoTime,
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
        val selection = selectionServices(designCommands)
        val mapping =
            EditorShapeMappingService(
                continuity,
                env.authority,
                env.transactions,
                env.jdbc,
                contentStores,
                presentation,
                createSessionAuthority(env, authClock),
            )
        val editorial =
            EditorialRecordService(
                continuity,
                env.authority,
                env.transactions,
                env.jdbc,
                contentStores,
                createSessionAuthority(env, authClock),
                presentation,
                maxRequestBytes = maxRequestBytes,
            )
        val adapters = harnessAdapters(env, designWriter, selection, contentStores, mapping, editorial)
        val siteCommands = SiteCommands(designWriter, PagesWriterInventory.fromAdapters(adapters, env.fleet))
        return AppHarness(
            pools,
            compat,
            designWriter,
            designCommands,
            selection,
            siteCommands,
            contentStores,
            mapping,
            seedUser(env, WorkspaceRole.WORKSPACE_ADMIN, false),
            editorial,
            adapters,
        )
    }

    private fun harnessAdapters(
        env: EnrolledPeerRig,
        designWriter: DesignWriter,
        selection: SelectionService,
        contentStores: SiteContentStoreService,
        mapping: EditorShapeMappingService,
        editorial: EditorialRecordService,
    ): List<PagesWriterAdapter> =
        listOf(
            PagesWorkspaceLifecycleFence(designWriter),
            PagesDatasourceGrantFence(designWriter),
            DesignPinLookup(env.jdbc, true) { ReadLens.NOTHING },
            selection,
            contentStores,
            mapping,
            editorial,
        )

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

    private fun createSessionAuthority(
        env: EnrolledPeerRig,
        authClock: () -> Long = System::nanoTime,
    ): EditorialSessionAuthority {
        val named = NamedParameterJdbcTemplate(env.jdbc)
        return EditorialSessionAuthority(
            UserRepository(named),
            WorkspaceRepository(named),
            MfaRepository(named),
            AuthCache(AuthProperties(), authClock),
        )
    }

    private fun seedUser(
        env: EnrolledPeerRig,
        role: WorkspaceRole?,
        superAdmin: Boolean,
    ): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        val email = "u-${id.toString().take(8)}@example.invalid"
        SharedPostgres.insertHumanUser(
            jdbc = env.jdbc,
            id = id,
            email = email,
            displayName = "User",
            provider = "oidc",
            providerSubject = id.toString(),
            isActive = true,
            isAdmin = superAdmin,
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
            ceremonyId = SharedPostgres.openSignIn(env.jdbc, id),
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
        RecordCommand.Create(newSlug, shapeVersion, values, idempotencyKey)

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
