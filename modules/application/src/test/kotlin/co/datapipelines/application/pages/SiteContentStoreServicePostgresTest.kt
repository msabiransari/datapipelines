package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreContract
import co.datapipelines.pages.ContentStoreJournal
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * End-to-end PostgreSQL verification of `SiteContentStoreService` (B 519/531: first attach, sibling attach,
 * rotation, detach blockers, last-detach retirement, bound session settlement, bound `PagesRecoverySweep`),
 * and Section H.2.2 drain-first compatibility boundaries (`d1`, `d2`, `d4`, `d5`, `d6`).
 */
class SiteContentStoreServicePostgresTest {
    @TempDir
    lateinit var tempDir: Path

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
    fun `B519 B531 attach two sites, session write, detach blockers, sibling detach, last detach, and bound sweep recovery`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peerA = env.Peer("a").also { it.start() }
        val peerB = env.Peer("b").also { it.start() }
        val siteCommands = createSiteCommands(env, peerA)
        val site1 = siteCommands.createDisabled(env.workspace, "site-one")
        val site2 = siteCommands.createDisabled(env.workspace, "site-two")

        val store = provisionAndRegisterStore(env, peerA, peerB, "b519")
        val mountDir = Files.createDirectory(tempDir.resolve("runtime-store-secrets")).toRealPath()
        writeSecret(mountDir, "r1", store.reader)
        writeSecret(mountDir, "w1", store.writer)
        val creds = ContentStoreCredentialAdapter(testEncryptor(), mountDir)
        val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 1000)

        pools.use {
            val startup =
                EnrolledStartup(
                    env.identity.installation,
                    co.datapipelines.pages.witness
                        .WitnessTarget(env.location, null),
                    peerA.registry,
                )
            val continuity = startup.continuity(env.fleet, env.jdbc, pools.asMarkerProbe())
            val service =
                SiteContentStoreService(continuity, env.authority, env.transactions, env.jdbc, creds, pools, startup::verifiedRegistry)
            val (rev1, rev2) = verifyAttachAndSessionWrite(env, store, service, pools, site1, site2)
            verifyDetachBlockersAndSiblingDetach(env, service, pools, store, site1.id, rev1, site2.id, rev2)
            verifyBoundRecoverySweep(env, continuity, service, pools, store)
            verifyLastDetachRetiresStore(env, service, pools, store, site1.id, rev1)
        }
    }

    private fun createSiteCommands(
        env: EnrolledPeerRig,
        peer: EnrolledPeerRig.Peer,
    ): SiteCommands =
        SiteCommands(
            DesignWriter(
                MetadataWriterGuard.NONE,
                env.transactions,
                env.jdbc,
                DesignFleetFence(env.jdbc, 4),
                DesignCompatibility(env.fleet, peer.continuity(), env.authority),
            ),
        )

    private fun provisionAndRegisterStore(
        env: EnrolledPeerRig,
        peerA: EnrolledPeerRig.Peer,
        peerB: EnrolledPeerRig.Peer,
        tag: String,
    ): StoreFixture {
        val store = provisionContentStore(env.identity.installation, env.workspace, tag)
        val nextPin =
            env.custodian.update(env.published) { current ->
                EnrollmentRecord(
                    current.generation + 1,
                    current.installation,
                    current.phase,
                    current.mixedRouting,
                    current.witness,
                    current.bindings + (store.tuple to SettlementPackage.ORDINARY),
                    current.history,
                )
            }
        env.published = nextPin
        peerA.mount(Files.readAllBytes(env.operator), nextPin)
        peerB.mount(Files.readAllBytes(env.operator), nextPin)
        return store
    }

    @Suppress("LongParameterList")
    private fun verifyAttachAndSessionWrite(
        env: EnrolledPeerRig,
        store: StoreFixture,
        service: SiteContentStoreService,
        pools: PagesContentStorePools,
        site1: SiteHead,
        site2: SiteHead,
    ): Pair<Long, Long> {
        val req1 =
            ContentStoreAttachRequest(
                env.workspace,
                site1.id,
                site1.revision,
                store.tuple.bindingId,
                store.tuple.target.server.host,
                store.tuple.target.server.port,
                store.tuple.target.server.database,
                store.tuple.target.server.schema,
                "r1",
                "w1",
            )
        val rev1 = service.attach(req1, env.fleet)
        rev1 shouldBe 2L
        pools.reservedCapacity() shouldBe 6

        val attachedPrefix = env.prefix()
        attachedPrefix.state shouldBe WorkspacePrefix.State.READY
        attachedPrefix.markers?.content?.committedSequence shouldBe attachedPrefix.markers?.metadata?.committedSequence
        attachedPrefix.markers?.content?.epoch shouldBe 1L

        val rev2 = service.attach(req1.copy(siteId = site2.id, expectedRevision = site2.revision), env.fleet)
        rev2 shouldBe 2L
        pools.reservedCapacity() shouldBe 6

        val recordId = UUID.randomUUID()
        val sessionReceipt =
            service.writeSession(env.workspace, UUID.randomUUID(), auditActor = "author-1") { db ->
                insertRecord(db, store.tuple.target.server.schema, recordId, site1.id)
                recordId to 1L
            }
        sessionReceipt.outcome shouldBe OperationOutcome.COMMITTED
        sessionReceipt.recordId shouldBe recordId
        pools.withConnection(store.tuple.bindingId, StoreRole.READER) { db ->
            ContentStoreJournal(db, store.tuple.target.server.schema)
                .observeMarker(
                    ContinuityScope(env.identity.installation, env.workspace),
                    StoreParticipant(store.tuple.bindingId, 1L),
                )?.committedSequence shouldBe
                env
                    .prefix()
                    .markers
                    ?.metadata
                    ?.committedSequence
        }
        return rev1 to rev2
    }

    @Suppress("LongParameterList")
    private fun verifyDetachBlockersAndSiblingDetach(
        env: EnrolledPeerRig,
        service: SiteContentStoreService,
        pools: PagesContentStorePools,
        store: StoreFixture,
        site1Id: UUID,
        rev1: Long,
        site2Id: UUID,
        rev2: Long,
    ) {
        shouldThrow<DatapipelinesException> { service.detach(env.workspace, site1Id, rev1) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        service.detach(env.workspace, site2Id, rev2) shouldBe 3L
        pools.isAttached(store.tuple.bindingId) shouldBe true
        pools.reservedCapacity() shouldBe 6
    }

    private fun verifyBoundRecoverySweep(
        env: EnrolledPeerRig,
        continuity: co.datapipelines.pages.WorkspaceContinuity,
        service: SiteContentStoreService,
        pools: PagesContentStorePools,
        store: StoreFixture,
    ) {
        val beforePending = env.prefix()
        val prevMarkers = checkNotNull(beforePending.markers)
        val prevMeta = prevMarkers.metadata
        val prevContent = checkNotNull(prevMarkers.content)
        val abandonedOp = UUID.randomUUID()
        val abandonedTarget =
            ParticipantMarkers(
                prevMeta.copy(committedSequence = prevMeta.committedSequence + 1, epoch = prevMeta.epoch + 1),
                prevContent.copy(committedSequence = prevContent.committedSequence + 1, epoch = prevContent.epoch + 1),
            )
        env.authority.reserve(beforePending, abandonedOp, abandonedTarget)
        val sweepCompat = DesignCompatibility(env.fleet, continuity, env.authority, contentStores = service)
        var clock = 0L
        val sweep =
            PagesRecoverySweep(
                sweepCompat,
                env.transactions,
                env.jdbc,
                Duration.ofSeconds(30),
                clock = { clock },
                boundRecovery = { res -> service.recoverBound(res) },
            )
        sweep.tick().awaiting shouldBe 1
        clock += Duration.ofSeconds(35).toNanos()
        sweep.tick().recovered shouldBe 1
        env.prefix().state shouldBe WorkspacePrefix.State.READY
        val tombstone =
            pools.withConnection(store.tuple.bindingId, StoreRole.WRITER) { db ->
                ContentStoreJournal(db, store.tuple.target.server.schema).readOperation(abandonedOp)
            }
        tombstone?.outcome shouldBe OperationOutcome.CANCELLED
        tombstone?.recordId shouldBe null
        tombstone?.resultRevision shouldBe null
    }

    @Suppress("LongParameterList")
    private fun verifyLastDetachRetiresStore(
        env: EnrolledPeerRig,
        service: SiteContentStoreService,
        pools: PagesContentStorePools,
        store: StoreFixture,
        site1Id: UUID,
        rev1: Long,
    ) {
        SharedPostgres.ownerJdbc.execute("""TRUNCATE "${store.tuple.target.server.schema}".content_records CASCADE""")
        service.detach(env.workspace, site1Id, rev1) shouldBe 3L
        pools.isAttached(store.tuple.bindingId) shouldBe false
        pools.reservedCapacity() shouldBe 0
        env
            .prefix()
            .markers
            ?.metadata
            ?.store shouldBe null
        env.jdbc.queryForObject(
            "SELECT retired_at IS NOT NULL FROM site_content_stores WHERE workspace_id = ?",
            Boolean::class.java,
            env.workspace,
        ) shouldBe true
    }

    @Test
    fun `d1 d2 d4 d5 drain-first design-narrow survivor vs journal-1 peer, narrow reboot global scan, and L1 held reconcile`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val wsA = env.workspace
        val wsB = env.workspace("ws-b")
        val peerWide = env.Peer("wide").also { it.start() }

        val dirExt = DirectoryCustodyExtension(env.location.path, env.identity)
        dirExt.writeCutoverOnce(env.authority.observe(ContinuityScope(env.identity.installation, wsA)).deployment)
        seedStaticFormat1Page(env, peerWide, wsA)

        val pageNarrow = decodeFleet(env.fleet.catalogIds, env.fleet.schemas + ("page" to 1..1), env.fleet.writers + ("page" to 1..1))
        val journal1Fleet = decodeFleet(env.fleet.catalogIds, env.fleet.schemas + ("witness-journal" to 1..1), env.fleet.writers)
        val catalogNarrow = decodeFleet(env.fleet.catalogIds - "single-column@1", env.fleet.schemas, env.fleet.writers)

        val startupA =
            EnrolledStartup(
                env.identity.installation,
                co.datapipelines.pages.witness
                    .WitnessTarget(env.location, null),
                peerWide.registry,
            )
        verifyD1AndD2DrainFirst(env, dirExt, startupA, wsA, wsB, pageNarrow, catalogNarrow, journal1Fleet)
        verifyD4HeldReconcile(env, peerWide, dirExt, startupA, wsA)
        verifyD5UnsupportedEnrollSeed(env, catalogNarrow)
    }

    @Test
    fun `Test 4e Plant 7 EnrolledStartup L1 wrapper refuses RETIRING consume before revocation`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peer = env.Peer("l1").also { it.start() }
        val ws = env.workspace
        val scope = ContinuityScope(env.identity.installation, ws)
        val dirExt = DirectoryCustodyExtension(env.location.path, env.identity)
        val head0 = env.authority.observe(scope).deployment
        dirExt.writeCutoverOnce(head0)

        val joined = env.authority.join(env.authority.observe(scope))
        val held = env.authority.close(joined)
        val eid = UUID.randomUUID()
        val op = UUID.randomUUID()
        dirExt.recordReport(
            RecordReportRequest(
                expectedHead = held.deployment,
                evidenceId = eid,
                workspaceId = ws,
                holdGeneration = checkNotNull(held.holdGeneration),
                holdPosition = checkNotNull(held.position),
                markers = checkNotNull(held.markers),
                participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
                manifestDigest = "e".repeat(64),
            ),
        )
        val rep = checkNotNull(dirExt.findReport(eid))
        dirExt.beginReconciliation(rep, UUID.randomUUID(), 1L, op)

        val startup =
            EnrolledStartup(
                env.identity.installation,
                co.datapipelines.pages.witness
                    .WitnessTarget(env.location, null),
                peer.registry,
            )
        val l1Port = AdmittedReconciliationPort(env.fleet, startup::checkedAdmission, dirExt)
        // Before RETIRING: L1 admission passes (findReport returns rep).
        l1Port.findReport(eid)?.evidenceId shouldBe eid

        // Transition registry to RETIRING (pre-revocation): L1 wrapper refuses consumeReport with 0 R4 written!
        val retiringPin =
            env.custodian.update(env.published) { current ->
                EnrollmentRecord(
                    current.generation + 1,
                    current.installation,
                    EnrollmentPhase.RETIRING,
                    current.mixedRouting,
                    current.witness,
                    current.bindings,
                    current.history,
                )
            }
        peer.mount(Files.readAllBytes(env.operator), retiringPin)
        shouldThrow<co.datapipelines.pages.witness.WitnessUnavailableException> {
            l1Port.consumeReport(eid, op)
        }
        dirExt.findReport(eid)?.consumedBy shouldBe null
    }

    @Test
    fun `SiteContentStoreService covers verifyStartupBindings, rotate, no-op detach, and AdmittedReconciliationPort delegates`() {
        val env = EnrolledPeerRig(tempDir).also { it.enroll() }
        rig = env
        val peer = env.Peer("cov").also { it.start() }
        val site = createSiteCommands(env, peer).createDisabled(env.workspace, "cov-site")
        val store = provisionAndRegisterStore(env, peer, peer, "cov")
        val mountDir = Files.createDirectory(tempDir.resolve("cov-secrets")).toRealPath()
        writeSecret(mountDir, "r1", store.reader)
        writeSecret(mountDir, "w1", store.writer)
        val creds = ContentStoreCredentialAdapter(testEncryptor(), mountDir)
        val startup =
            EnrolledStartup(
                env.identity.installation,
                co.datapipelines.pages.witness
                    .WitnessTarget(env.location, null),
                peer.registry,
            )
        verifyAttachRotateAndStartupProbe(env, startup, creds, store, site)
        verifyL1PortDelegates(env, startup, store.tuple.bindingId)
    }

    private fun verifyAttachRotateAndStartupProbe(
        env: EnrolledPeerRig,
        startup: EnrolledStartup,
        creds: ContentStoreCredentialAdapter,
        store: StoreFixture,
        site: SiteHead,
    ) {
        PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 1000).use { pools ->
            val service =
                SiteContentStoreService(
                    startup.continuity(env.fleet, env.jdbc, pools.asMarkerProbe()),
                    env.authority,
                    env.transactions,
                    env.jdbc,
                    creds,
                    pools,
                    startup::verifiedRegistry,
                )
            service.detach(env.workspace, site.id, site.revision) shouldBe site.revision
            val attachReq =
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
                )
            val rev2 = service.attach(attachReq, env.fleet)
            service.rotate(env.workspace, site.id, rev2, "r1", "w1", env.fleet) shouldBe rev2 + 1L
        }
        PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 1000).use { rebootPools ->
            val rebootSvc =
                SiteContentStoreService(
                    startup.continuity(env.fleet, env.jdbc, rebootPools.asMarkerProbe()),
                    env.authority,
                    env.transactions,
                    env.jdbc,
                    creds,
                    rebootPools,
                    startup::verifiedRegistry,
                )
            rebootSvc.verifyStartupBindings(env.fleet)
            rebootPools.isAttached(store.tuple.bindingId) shouldBe true
        }
    }

    private fun verifyL1PortDelegates(
        env: EnrolledPeerRig,
        startup: EnrolledStartup,
        bindingId: UUID,
    ) {
        val dirExt = DirectoryCustodyExtension(env.location.path, env.identity)
        val head = env.authority.observe(ContinuityScope(env.identity.installation, env.workspace)).deployment
        dirExt.writeCutoverOnce(head)
        val l1Port = AdmittedReconciliationPort(env.fleet, startup::checkedAdmission, dirExt)
        l1Port.readCutover().sequence shouldBe head.sequence
        l1Port.pendingOperation(UUID.randomUUID()) shouldBe null
        l1Port.liveOperation(env.workspace) shouldBe null
        l1Port.lookupRegisteredMigrationPin(env.workspace, bindingId, 1L) shouldBe null
        l1Port.operationView(evidenceId = UUID.randomUUID()) shouldBe null
    }

    private fun seedStaticFormat1Page(
        env: EnrolledPeerRig,
        peerWide: EnrolledPeerRig.Peer,
        wsA: UUID,
    ) {
        val wideWriter =
            DesignWriter(
                MetadataWriterGuard.NONE,
                env.transactions,
                env.jdbc,
                DesignFleetFence(env.jdbc, 4),
                DesignCompatibility(env.fleet, peerWide.continuity(), env.authority),
            )
        val wideCommands =
            DesignCommands(
                wideWriter,
                DesignCompilation(
                    Pages.compiler(),
                    mockk(relaxed = true),
                    ClosedDesignReader(),
                    co.datapipelines.pages.DesignLimits(),
                    co.datapipelines.pages.PagesPresentations
                        .productionDefault(null),
                ),
                DesignCompatibility(env.fleet, peerWide.continuity(), env.authority),
                authoring = true,
                selection = co.datapipelines.pages.RefusingProtectedSelectionPort(),
            )
        val staticPageBody =
            """
            {"name":"About","site":"community","route":"/about","title":"About us",
             "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
             "theme":{"preset":"light"},"access_policy":"public-directory",
             "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
             "parameters":{},"bindings":{}}
            """.trimIndent().toByteArray(Charsets.UTF_8)
        wideCommands.save(DesignEdit(DesignAddress(wsA, DesignKind.PAGE, UUID.randomUUID()), UUID.randomUUID(), null), staticPageBody)
    }

    @Suppress("LongParameterList")
    private fun verifyD1AndD2DrainFirst(
        env: EnrolledPeerRig,
        dirExt: DirectoryCustodyExtension,
        startupA: EnrolledStartup,
        wsA: UUID,
        wsB: UUID,
        pageNarrow: PagesCapabilities,
        catalogNarrow: PagesCapabilities,
        journal1Fleet: PagesCapabilities,
    ) {
        val headBeforePin = env.authority.observe(ContinuityScope(env.identity.installation, wsA)).deployment
        val pinEntry =
            RegisteredMigrationPin(
                installationId = env.identity.installation,
                workspaceId = wsB,
                bindingId = UUID.randomUUID(),
                bindingGeneration = 1L,
                operationId = UUID.randomUUID(),
                installedAt = "2026-12-28T12:00:00Z",
                writerContractVersion = 1,
                dedicatedLogin = "dp_settlement_runtime_b",
            )
        dirExt.appendRegisteredMigrationPin(headBeforePin, pinEntry)

        val pageNarrowCont = startupA.continuity(pageNarrow, env.jdbc)
        val catalogNarrowCont = startupA.continuity(catalogNarrow, env.jdbc)
        val journal1Cont = startupA.continuity(journal1Fleet, env.jdbc)
        DesignBrowser(env.jdbc, true, pageNarrowCont).count(wsA) shouldBe 1
        DesignBrowser(env.jdbc, true, catalogNarrowCont).count(wsA) shouldBe 1
        shouldThrow<DatapipelinesException> { DesignBrowser(env.jdbc, true, journal1Cont).count(wsA) }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE

        val stagedReal =
            PromotionStagedVersionRepository(
                org.springframework.jdbc.core.namedparam
                    .NamedParameterJdbcTemplate(env.jdbc),
            )
        shouldThrow<IllegalStateException> { DesignCompatibility(catalogNarrow).verifyRetained(env.jdbc, stagedReal) }
        DesignCompatibility(env.fleet).verifyRetained(env.jdbc, stagedReal)
    }

    private fun verifyD4HeldReconcile(
        env: EnrolledPeerRig,
        peerWide: EnrolledPeerRig.Peer,
        dirExt: DirectoryCustodyExtension,
        startupA: EnrolledStartup,
        wsA: UUID,
    ) {
        val siteA = createSiteCommands(env, peerWide).createDisabled(wsA, "held-site")
        val heldPrefix = env.authority.close(env.authority.observe(ContinuityScope(env.identity.installation, wsA)))
        val wideCont = startupA.continuity(env.fleet, env.jdbc)
        shouldThrow<DatapipelinesException> { wideCont.pin(wsA) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD

        val evidenceId = UUID.randomUUID()
        dirExt.recordReport(
            RecordReportRequest(
                expectedHead = heldPrefix.deployment,
                evidenceId = evidenceId,
                workspaceId = wsA,
                holdGeneration = checkNotNull(heldPrefix.holdGeneration),
                holdPosition = checkNotNull(heldPrefix.position),
                markers = checkNotNull(heldPrefix.markers),
                participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
                manifestDigest = "c".repeat(64),
            ),
        )
        val reconcile =
            SiteReconciliation(
                wideCont,
                env.authority,
                env.transactions,
                env.jdbc,
                ReconcileAuthority { ReconcileAuthority.Decision.ADMINISTRATOR },
                WitnessRecoveryEvidenceAdapter(dirExt),
                dirExt,
            )
        reconcile.reconcile(siteA.id, siteA.revision, evidenceId).siteId shouldBe siteA.id
        env.prefix(wsA).state shouldBe WorkspacePrefix.State.READY
    }

    private fun verifyD5UnsupportedEnrollSeed(
        env: EnrolledPeerRig,
        catalogNarrow: PagesCapabilities,
    ) {
        val seedRoot = Files.createTempDirectory("d5-seed-").toRealPath()
        try {
            val seedDir = Files.createDirectories(seedRoot.resolve("wit"))
            val seedReg = seedRoot.resolve("d5-reg.json")
            val seedInst = UUID.randomUUID()
            val seedWit = UUID.randomUUID()
            val seedIdentity =
                co.datapipelines.pages.witness
                    .WitnessIdentity(seedInst, seedWit)
            val seedLoc =
                co.datapipelines.pages.witness.WitnessLocation
                    .Directory(seedDir)
            Files.createFile(seedDir.resolve("writer.lock"))
            val seedDw =
                co.datapipelines.pages.witness
                    .DirectoryWitness(seedDir, seedIdentity)
            val custodian =
                co.datapipelines.pages.witness
                    .RegistryCustodian(seedReg)
            val enrollingPin =
                custodian.first(
                    EnrollmentRecord(1L, seedInst, EnrollmentPhase.ENROLLING, false, seedLoc, emptyMap(), emptyList()),
                )
            val seedPin =
                custodian.update(enrollingPin) {
                    EnrollmentRecord(2L, seedInst, EnrollmentPhase.ACTIVE, false, seedLoc, emptyMap(), emptyList())
                }
            val missingId = env.fleet.catalogIds.first { it !in catalogNarrow.catalogIds }
            seedDw.provision(1L, encodeD5EnrollPayload(seedInst, seedWit, enrollingPin, seedPin, missingId))
            val seedAdmission =
                co.datapipelines.pages.witness
                    .ServingAdmission(seedReg, seedPin, seedIdentity, seedLoc, 1L, 1L, seedDw::replay)
            shouldThrow<IllegalStateException> { seedAdmission.verify(catalogNarrow) { _, _ -> } }
            seedAdmission.verify(env.fleet) { _, _ -> }
        } finally {
            seedRoot.toFile().deleteRecursively()
        }
    }

    private data class StoreFixture(
        val tuple: BindingTuple,
        val reader: StoreLogin,
        val writer: StoreLogin,
    )

    private fun provisionContentStore(
        installation: UUID,
        workspaceId: UUID,
        tag: String,
    ): StoreFixture {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val migPass = "mig_$suffix"
        val rdrPass = "rdr_$suffix"
        val wtrPass = "wtr_$suffix"
        val bindingId = UUID.randomUUID()
        createdSchemas.add(schema)
        createdRoles.addAll(listOf(reader, writer, migrator))

        val admin = SharedPostgres.ownerJdbc
        val dbName = SharedPostgres.postgres.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD '$migPass'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD '$rdrPass'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD '$wtrPass'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")

        val rawSql = TestRepoFiles.read("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val checksum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray(Charsets.UTF_8)))
        val rendered =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", checksum)
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, migrator, migPass).use { conn ->
            conn.createStatement().use { it.execute(rendered) }
        }
        val sysId =
            checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        return StoreFixture(
            BindingTuple(installation, workspaceId, bindingId, PhysicalTarget(server, sysId)),
            StoreLogin(reader, rdrPass.toCharArray()),
            StoreLogin(writer, wtrPass.toCharArray()),
        )
    }
}

private fun encodeD5EnrollPayload(
    seedInst: UUID,
    seedWit: UUID,
    enrollingPin: co.datapipelines.pages.witness.RegistryPin,
    seedPin: co.datapipelines.pages.witness.RegistryPin,
    requiredCatalogId: String,
): ByteArray {
    val attemptId = UUID.randomUUID().toString()
    val seedDoc =
        mapOf(
            "format" to 1L,
            "installation_id" to seedInst.toString(),
            "attempt_id" to attemptId,
            "predecessor_digest" to null,
            "required_ids" to listOf(requiredCatalogId),
            "schema_floors" to emptyMap<String, Long>(),
            "writer_floors" to emptyMap<String, Long>(),
            "active_pins" to emptyList<String>(),
            "rollback_pins" to emptyList<String>(),
        )
    return WitnessCoordinates.encode(
        mapOf(
            "format" to 1L,
            "installation_id" to seedInst.toString(),
            "witness_id" to seedWit.toString(),
            "attempt_id" to attemptId,
            "predecessor_sequence" to null,
            "predecessor_fence" to null,
            "predecessor_digest" to null,
            "epoch" to 1L,
            "admission_generation" to 1L,
            "before_generation" to enrollingPin.generation,
            "before_digest" to enrollingPin.digest,
            "after_generation" to seedPin.generation,
            "after_digest" to seedPin.digest,
            "seed" to seedDoc,
        ),
    )
}

private fun decodeFleet(
    catalogIds: Set<String>,
    schemas: Map<String, IntRange>,
    writers: Map<String, IntRange>,
): PagesCapabilities {
    val doc =
        mapOf(
            "catalogIds" to catalogIds.sorted(),
            "schemas" to schemas.mapValues { (_, r) -> listOf(r.first.toLong(), r.last.toLong()) },
            "writers" to writers.mapValues { (_, r) -> listOf(r.first.toLong(), r.last.toLong()) },
        )
    return PagesCapabilities.decode(WitnessCoordinates.encode(doc))
}

private fun testEncryptor(): CredentialEncryptor {
    val keyBytes = ByteArray(32) { (it + 19).toByte() }
    return CredentialEncryptor(
        object : KeyProvider {
            override val name: String = "test"
            private val key = DataKey(1, keyBytes)

            override fun current(): DataKey = key

            override fun byVersion(version: Int): DataKey? = if (version == 1) key else null
        },
    )
}

private fun writeSecret(
    dir: Path,
    name: String,
    login: StoreLogin,
) {
    login.useSecret { u, p ->
        Files.write(dir.resolve(name), WitnessCoordinates.encode(mapOf("username" to u, "password" to p)))
    }
}

private fun insertRecord(
    db: java.sql.Connection,
    schema: String,
    recordId: UUID,
    siteId: UUID,
) {
    db
        .prepareStatement(
            """
            INSERT INTO ${ContentStoreContract.qualified(schema, "content_records")}
            (id, site_id, record_type, edit_revision, working_revision, archived, created_at, created_by, updated_at, updated_by)
            VALUES (?, ?, 'faq', 1, 1, false, now(), 'author-1', now(), 'author-1')
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, recordId)
            st.setObject(2, siteId)
            st.executeUpdate()
        }
    db
        .prepareStatement(
            """
            INSERT INTO ${ContentStoreContract.qualified(schema, "content_record_revisions")}
            (record_id, revision, shape_id, shape_version, working_slug, payload_json, author, created_at)
            VALUES (?, 1, ?, 1, 'entry-one', '{}'::jsonb, 'author-1', now())
            """.trimIndent(),
        ).use { st ->
            st.setObject(1, recordId)
            st.setObject(2, UUID.randomUUID())
            st.executeUpdate()
        }
}
