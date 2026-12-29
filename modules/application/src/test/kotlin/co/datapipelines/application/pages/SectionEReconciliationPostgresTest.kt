package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryRuntime
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessRefusedException
import co.datapipelines.pages.witness.WitnessReportRecord
import co.datapipelines.pages.witness.WitnessUnavailableException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Section E closing tests: Test 3 (monotone `(R2, R4, J)` lattice, paused `C9` timeout with late commit & abort,
 * withdrawn `ReconcileAuthority` -> `403`, `C3` order pre-`find`, `POST` Rows 3 & 6 foreign `E_B`, stale rev vs
 * superseded `E1`, sibling `S2`, edit/`HOLD` between `J` & `:106` replay, single-writer & two-peer `C10` race +
 * symmetric lost-reply, B 519 `A->detach->rebind B` & `A->detach` active projection, `C6` vs `C8` active-B mismatch,
 * empty metadata DB `C1` `404`), `ordinary.sock` runtime RPCs via `DirectoryTransitionWriter`, Test 4(b) equivalence
 * replay, and Test 4(f) PG pre-`ENROLL` `cutover == (-1, NULL)` sequence-bound check.
 */
class SectionEReconciliationPostgresTest {
    @TempDir
    lateinit var tempDir: Path

    enum class Backend { DIRECTORY, POSTGRES }

    private val metaSource = SharedPostgres.dataSource()
    private val metaJdbc = JdbcTemplate(metaSource)
    private val metaTx = TransactionTemplate(DataSourceTransactionManager(metaSource))
    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private val createdWorkspaces = mutableListOf<UUID>()

    @AfterEach
    fun cleanup() {
        createdWorkspaces.asReversed().forEach { ws ->
            runCatching { metaJdbc.update("DELETE FROM sites WHERE workspace_id = ?", ws) }
            runCatching { metaJdbc.update("DELETE FROM site_continuity WHERE workspace_id = ?", ws) }
            runCatching { metaJdbc.update("DELETE FROM site_content_stores WHERE workspace_id = ?", ws) }
            runCatching { metaJdbc.update("DELETE FROM workspaces WHERE id = ?", ws) }
        }
        createdWorkspaces.clear()
        val admin = witnessAdmin
        createdSchemas.asReversed().forEach { s ->
            runCatching { admin.execute("""DROP SCHEMA IF EXISTS "${s}_custody_v1" CASCADE""") }
            runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$s" CASCADE""") }
        }
        createdRoles.asReversed().forEach { r ->
            runCatching { admin.execute("""DROP OWNED BY "$r" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$r"""") }
        }
        createdSchemas.clear()
        createdRoles.clear()
    }

    @ParameterizedTest
    @EnumSource(Backend::class)
    fun `Test 3(i) monotone lattice, paused C9 timeout late commit and abort, withdrawn C2, and C8 refusals`(backend: Backend) {
        val fx = setupWitness(backend, "t3i")
        val ws = seedWorkspace(fx.identity.installation)
        val site = seedSite(ws, revision = 5L)
        val scope = ContinuityScope(fx.identity.installation, ws)

        val joined = fx.custodyAuthority.join(fx.custodyAuthority.observe(scope))
        seedContinuity(fx.identity.installation, ws, checkNotNull(joined.markers).metadata)
        val held = fx.custodyAuthority.close(joined)

        val e1 = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(held.deployment, e1, ws, held, manifest = "1".repeat(64)))

        // Late-commit history: pause C9 consume so caller times out (503) while pre-commit readback is (1,0,0),
        // then let C9 commit -> retry with withdrawn authority gives 403 (0 witness calls), then admitted retry gives (1,1,1).
        val decision = AtomicReference(ReconcileAuthority.Decision.ADMINISTRATOR)
        val witnessCalls = AtomicInteger(0)
        val enteredC9 = CountDownLatch(1)
        val releaseC9 = CountDownLatch(1)
        val pauseConsume = AtomicBoolean(true)
        val commitAfterPause = AtomicBoolean(true)

        val gatedPort =
            object : WitnessReconciliationPort by fx.runtimePort {
                override fun findReport(evidenceId: UUID): WitnessReportRecord? {
                    witnessCalls.incrementAndGet()
                    return fx.runtimePort.findReport(evidenceId)
                }

                override fun consumeReport(
                    evidenceId: UUID,
                    operationId: UUID,
                ) {
                    if (pauseConsume.compareAndSet(true, false)) {
                        enteredC9.countDown()
                        releaseC9.await(5, TimeUnit.SECONDS)
                        if (commitAfterPause.get()) {
                            fx.runtimePort.consumeReport(evidenceId, operationId)
                        }
                        throw WitnessUnavailableException("simulated C9 timeout")
                    }
                    fx.runtimePort.consumeReport(evidenceId, operationId)
                }
            }

        val recon = buildReconciliation(fx, gatedPort, decision)
        val bg = Executors.newSingleThreadExecutor()
        val firstCall =
            bg.submit<DatapipelinesException> {
                shouldThrow<DatapipelinesException> { recon.reconcile(site, 5L, e1) }
            }
        enteredC9.await(30, TimeUnit.SECONDS) shouldBe true
        // Before C9 commits: durable state is (1, 0, 0).
        val opBound = fx.runtimePort.pendingOperation(e1).shouldNotBeNull()
        fx.runtimePort.findReport(e1).shouldNotBeNull().consumedBy.shouldBeNull()
        fx.runtimeAuthority.observe(scope).state shouldBe WorkspacePrefix.State.HELD

        // Let C9 commit late; first caller still sees 503.
        releaseC9.countDown()
        firstCall.get(30, TimeUnit.SECONDS).code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        fx.runtimePort.findReport(e1).shouldNotBeNull().consumedBy shouldBe opBound

        // Withdraw ReconcileAuthority -> C2 returns 403 with 0 witness calls.
        decision.set(ReconcileAuthority.Decision.NOT_ADMINISTRATOR)
        val callsBefore = witnessCalls.get()
        shouldThrow<DatapipelinesException> { recon.reconcile(site, 5L, e1) }.code shouldBe AuthErrorCodes.ROLE_REQUIRED
        witnessCalls.get() shouldBe callsBefore

        // Consumed (1,1,0) retry failing at C8 (wrong revision mutated between C4 and C8) stays (1,1,0) with 0 releases.
        decision.set(ReconcileAuthority.Decision.ADMINISTRATOR)
        val c8Recon = buildReconciliation(fx, fx.runtimePort, decision)
        metaJdbc.update("UPDATE sites SET revision = 6 WHERE id = ?", site)
        shouldThrow<DatapipelinesException> { c8Recon.reconcile(site, 5L, e1) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        fx.runtimeAuthority.observe(scope).state shouldBe WorkspacePrefix.State.HELD
        metaJdbc.update("UPDATE sites SET revision = 5 WHERE id = ?", site)

        // Admitted retry finishes (1,1,1) with same opBound.
        val done = c8Recon.reconcile(site, 5L, e1)
        done.operationId shouldBe opBound
        fx.runtimeAuthority.observe(scope).state shouldBe WorkspacePrefix.State.READY

        // Now run abort-C9 history on a fresh hold of the same workspace.
        val held2 = fx.custodyAuthority.close(fx.custodyAuthority.observe(scope))
        val e2 = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(held2.deployment, e2, ws, held2, manifest = "2".repeat(64)))
        val abortPort =
            object : WitnessReconciliationPort by fx.runtimePort {
                private val tripped = AtomicBoolean(false)

                override fun consumeReport(
                    evidenceId: UUID,
                    operationId: UUID,
                ) {
                    if (tripped.compareAndSet(false, true)) {
                        throw WitnessUnavailableException("simulated C9 abort before commit")
                    }
                    fx.runtimePort.consumeReport(evidenceId, operationId)
                }
            }
        val abortRecon = buildReconciliation(fx, abortPort, decision)
        shouldThrow<DatapipelinesException> { abortRecon.reconcile(site, 5L, e2) }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        val op2 = fx.runtimePort.pendingOperation(e2).shouldNotBeNull()
        fx.runtimePort.findReport(e2).shouldNotBeNull().consumedBy.shouldBeNull()
        // Pre-R4 supersession after R2 -> C3(d) 409 keeping (1,0,0) on e2.
        val e2Sup = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(held2.deployment, e2Sup, ws, held2, manifest = "3".repeat(64)))
        shouldThrow<DatapipelinesException> { abortRecon.reconcile(site, 5L, e2) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        fx.runtimePort.pendingOperation(e2) shouldBe op2
        // Retry with live e2Sup succeeds cleanly -> (1,1,1).
        abortRecon.reconcile(site, 5L, e2Sup).workspaceId shouldBe ws
        fx.runtimeAuthority.observe(scope).state shouldBe WorkspacePrefix.State.READY
        bg.shutdownNow()
    }

    @ParameterizedTest
    @EnumSource(Backend::class)
    fun `Test 3(ii)-(iii) C3 order pre-find, POST Rows 3 and 6 foreign E_B, sibling S2, post-J edit, and two-peer C10 race`(
        backend: Backend,
    ) {
        val fx = setupWitness(backend, "t3ii")
        val wsA = seedWorkspace(fx.identity.installation)
        val wsB = seedWorkspace(fx.identity.installation)
        val siteA = seedSite(wsA, revision = 3L)
        val siteA2 = seedSite(wsA, revision = 3L)
        val siteB = seedSite(wsB, revision = 4L)
        val scopeA = ContinuityScope(fx.identity.installation, wsA)
        val scopeB = ContinuityScope(fx.identity.installation, wsB)

        val joinA = fx.custodyAuthority.join(fx.custodyAuthority.observe(scopeA))
        seedContinuity(fx.identity.installation, wsA, checkNotNull(joinA.markers).metadata)
        val joinB = fx.custodyAuthority.join(fx.custodyAuthority.observe(scopeB))
        seedContinuity(fx.identity.installation, wsB, checkNotNull(joinB.markers).metadata)
        val heldB = fx.custodyAuthority.close(joinB)
        val eB = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(heldB.deployment, eB, wsB, heldB, manifest = "b".repeat(64)))

        val findCalls = AtomicInteger(0)
        val countingPort =
            object : WitnessReconciliationPort by fx.runtimePort {
                override fun findReport(evidenceId: UUID): WitnessReportRecord? {
                    findCalls.incrementAndGet()
                    return fx.runtimePort.findReport(evidenceId)
                }
            }
        val decision = AtomicReference(ReconcileAuthority.Decision.ADMINISTRATOR)
        val recon = buildReconciliation(fx, countingPort, decision)

        // C1 on missing site -> 404 with 0 witness/find calls.
        shouldThrow<DatapipelinesException> { recon.reconcile(UUID.randomUUID(), 1L, eB) }.code shouldBe PagesErrorCodes.PAGE_NOT_FOUND
        findCalls.get() shouldBe 0

        // C3(b): READY -> 409 pre-find (0 find calls).
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, eB) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        findCalls.get() shouldBe 0

        // C3(b): PENDING (unsettled reserve) -> 409 pre-find (0 find calls).
        val freshA = fx.runtimeAuthority.observe(scopeA)
        val metaA = checkNotNull(freshA.markers).metadata
        val pendingA =
            fx.runtimeAuthority.reserve(
                freshA,
                UUID.randomUUID(),
                ParticipantMarkers(metaA.copy(committedSequence = 1, epoch = 1), null),
            )
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, eB) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        findCalls.get() shouldBe 0

        // C3(c) / POST Row 3: HELD && pending != null -> 503 pre-find (0 find calls) for absent E AND live foreign E_B!
        val heldUnsettledA = fx.custodyAuthority.close(fx.custodyAuthority.observe(scopeA))
        heldUnsettledA.pending.shouldNotBeNull()
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, UUID.randomUUID()) }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, eB) }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        findCalls.get() shouldBe 0

        // Settle A's pending reservation so A is settled-held.
        val settledHeldA =
            fx.runtimeAuthority.settle(
                heldUnsettledA,
                WorkspaceReceipt(pendingA.operationId, pendingA.target.metadata, OperationOutcome.COMMITTED),
                pendingA.target,
            )
        seedContinuity(fx.identity.installation, wsA, checkNotNull(settledHeldA.markers).metadata)
        val eA = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(settledHeldA.deployment, eA, wsA, settledHeldA, manifest = "a".repeat(64)))

        // POST Row 6: A settled-held with absent E vs live foreign E_B -> identical 409, 1 find call each, 0 B mutations.
        findCalls.set(0)
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, UUID.randomUUID()) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        findCalls.get() shouldBe 1
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 3L, eB) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        findCalls.get() shouldBe 2
        fx.runtimePort.pendingOperation(eB).shouldBeNull()

        // Bind R2[eA] on siteA, then test sibling siteA2 -> C7 409, and stale rev -> C4 409 page.conflict keeping R2[eA].
        val repA = fx.runtimePort.findReport(eA).shouldNotBeNull()
        val opA = UUID.randomUUID()
        fx.runtimePort.beginReconciliation(repA, siteA, 3L, opA) shouldBe opA
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA2, 3L, eA) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        shouldThrow<DatapipelinesException> { recon.reconcile(siteA, 99L, eA) }.code shouldBe PagesErrorCodes.PAGE_CONFLICT
        fx.runtimePort.pendingOperation(eA) shouldBe opA

        // Consume eA so both peers are past C9 -> two-peer C10 race (Plant 10a): one Result winner, one 409 loser.
        fx.runtimePort.consumeReport(eA, opA)
        val preAppendUnavailable =
            object : WitnessReconciliationPort by fx.runtimePort {
                override fun reconciledRelease(
                    evidenceId: UUID,
                    operationId: UUID,
                    proposedPayload: ByteArray,
                ): WitnessHead = throw WitnessUnavailableException("L1-L3 outage before append")
            }
        shouldThrow<DatapipelinesException> {
            buildReconciliation(fx, preAppendUnavailable, decision).reconcile(siteA, 3L, eA)
        }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        fx.runtimeAuthority.observe(scopeA).state shouldBe WorkspacePrefix.State.HELD

        // Inject a subsequent HOLD between J commit and :106 replay (Plant 10b): winner still returns Result!
        val holdAfterReleasePort =
            object : WitnessReconciliationPort by fx.runtimePort {
                override fun reconciledRelease(
                    evidenceId: UUID,
                    operationId: UUID,
                    proposedPayload: ByteArray,
                ): WitnessHead {
                    val h = fx.runtimePort.reconciledRelease(evidenceId, operationId, proposedPayload)
                    fx.custodyAuthority.close(fx.custodyAuthority.observe(scopeA))
                    return h
                }
            }
        val winner = buildReconciliation(fx, holdAfterReleasePort, decision).reconcile(siteA, 3L, eA)
        winner.operationId shouldBe opA
        val opView = fx.runtimePort.operationView(operationId = opA).shouldNotBeNull()
        opView.releasedAtSequence.shouldNotBeNull()
        // Loser attempting C10 after winner committed gets 409 (Plant 10a).
        shouldThrow<DatapipelinesException> {
            buildReconciliation(fx, fx.runtimePort, decision).reconcile(siteA, 3L, eA)
        }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        // Ensure siteB was untouched.
        fx.runtimeAuthority.observe(scopeB).state shouldBe WorkspacePrefix.State.HELD
        metaJdbc.queryForObject("SELECT revision FROM sites WHERE id = ?", Long::class.java, siteB) shouldBe 4L
    }

    @ParameterizedTest
    @EnumSource(Backend::class)
    fun `Test 3(iv) activeParticipants B 519 A-detach-rebind-B opens 0 A conns and separates C6 vs C8 mismatch`(backend: Backend) {
        val fx = setupWitness(backend, "t3iv")
        val ws = seedWorkspace(fx.identity.installation)
        val site = seedSite(ws, revision = 2L)
        val scope = ContinuityScope(fx.identity.installation, ws)
        val retiredA = UUID.randomUUID()
        val activeB = UUID.randomUUID()

        val joined = fx.custodyAuthority.join(fx.custodyAuthority.observe(scope))
        val m0 = checkNotNull(joined.markers).metadata
        val boundMeta = m0.copy(committedSequence = 1, epoch = 1, store = StoreParticipant(activeB, 2L))
        val boundContent = ContentMarker(scope, StoreParticipant(activeB, 2L), 1L, 1L)
        val boundTarget = ParticipantMarkers(boundMeta, boundContent)
        val boundRes = fx.runtimeAuthority.reserve(joined, UUID.randomUUID(), boundTarget)
        fx.runtimeAuthority.settle(
            fx.runtimeAuthority.observe(scope),
            WorkspaceReceipt(boundRes.operationId, boundMeta, OperationOutcome.COMMITTED),
            boundTarget,
        )
        seedActiveStore(ws, activeB, epoch = 1L)
        seedContinuity(fx.identity.installation, ws, boundMeta)
        val held = fx.custodyAuthority.close(fx.custodyAuthority.observe(scope))

        val participants =
            listOf(
                ReportParticipant("metadata", null, 0L, activeAtHold = true),
                ReportParticipant("content", retiredA, 1L, activeAtHold = false),
                ReportParticipant("content", activeB, 2L, activeAtHold = true),
            )
        val eId = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(held.deployment, eId, ws, held, participants = participants))

        val probedBindings = mutableListOf<UUID>()
        val liveContentEpoch = AtomicReference(99L) // mismatch first -> C6 refuses at (0,0,0) (Plant 9a)!
        val probe =
            ContentMarkerProbe { _, bindingId ->
                probedBindings.add(bindingId)
                ContentMarker(scope, StoreParticipant(bindingId, 2L), 1L, liveContentEpoch.get())
            }
        val decision = AtomicReference(ReconcileAuthority.Decision.ADMINISTRATOR)
        val recon = buildReconciliation(fx, fx.runtimePort, decision, probe)

        // C6 mismatch refuses with 409 BEFORE begin -> 0 R2 writes, and 0 probes to retiredA!
        shouldThrow<DatapipelinesException> { recon.reconcile(site, 2L, eId) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        fx.runtimePort.pendingOperation(eId).shouldBeNull()
        probedBindings shouldBe listOf(activeB)

        // C8 mismatch (flip epoch after C7 begin): C7 binds R2, then C8 refuses at (1,0,0) with 0 R4/J (Plant 9b).
        val flipAfterBeginPort =
            object : WitnessReconciliationPort by fx.runtimePort {
                override fun beginReconciliation(
                    report: WitnessReportRecord,
                    siteId: UUID,
                    expectedRevision: Long,
                    operationId: UUID,
                ): UUID {
                    val op = fx.runtimePort.beginReconciliation(report, siteId, expectedRevision, operationId)
                    liveContentEpoch.set(88L)
                    return op
                }
            }
        liveContentEpoch.set(1L)
        probedBindings.clear()
        shouldThrow<DatapipelinesException> {
            buildReconciliation(fx, flipAfterBeginPort, decision, probe).reconcile(site, 2L, eId)
        }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        fx.runtimePort.pendingOperation(eId).shouldNotBeNull()
        fx.runtimePort.findReport(eId).shouldNotBeNull().consumedBy.shouldBeNull()
        probedBindings.all { it == activeB } shouldBe true

        // Restore liveContentEpoch = 1L -> completes cleanly with 0 probes to retiredA.
        liveContentEpoch.set(1L)
        // Plant 9b: active B's site_content_stores.epoch differs from held content epoch -> C6/C8 refuses 409!
        val origEpoch = metaJdbc.queryForObject("SELECT epoch FROM site_content_stores WHERE binding_id = ?", Long::class.java, activeB)
        metaJdbc.update("UPDATE site_content_stores SET epoch = 99 WHERE binding_id = ?", activeB)
        shouldThrow<DatapipelinesException> { recon.reconcile(site, 2L, eId) }.code shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        metaJdbc.update("UPDATE site_content_stores SET epoch = ? WHERE binding_id = ?", origEpoch, activeB)

        probedBindings.clear()
        recon.reconcile(site, 2L, eId).workspaceId shouldBe ws
        probedBindings.all { it == activeB } shouldBe true
        fx.runtimeAuthority.observe(scope).state shouldBe WorkspacePrefix.State.READY
    }

    @Test
    fun `Test 3(v) DirectoryTransitionWriter ordinary sock RPCs and Test 4(f) PG pre-ENROLL cutover (-1, NULL)`() {
        // Part 1: real Unix domain socket ordinary.sock RPC round-trip via DirectoryTransitionWriter + DirectoryRuntime.
        val root = Files.createTempDirectory(Path.of("/tmp"), "dsw")
        try {
            Files.createFile(root.resolve("writer.lock"))
            val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
            val dw = DirectoryWitness(root, identity)
            val enrollHead = dw.provision(1L, "enrolled".toByteArray())
            val ext = DirectoryCustodyExtension(root, identity)
            ext.writeCutoverOnce(enrollHead)
            val auth = WorkspaceAuthority(dw)
            val ws = UUID.randomUUID()
            val scope = ContinuityScope(identity.installation, ws)
            val held = auth.close(auth.join(auth.observe(scope)))
            val eid = UUID.randomUUID()
            ext.recordReport(reportRequest(held.deployment, eid, ws, held))

            val currentUser = Files.getOwner(Path.of("/proc/self").toRealPath()).name
            val location = WitnessLocation.Directory(root)
            val exec = Executors.newSingleThreadExecutor()
            // Plant 11b (Dir): servingUser == directory owner can write custody-v1 -> ordinary.sock refuses UNAVAILABLE!
            DirectoryTransitionWriter(location, identity, currentUser).use { sameUserWriter ->
                val t = exec.submit { runCatching { sameUserWriter.serveOne() } }
                shouldThrow<WitnessUnavailableException> { DirectoryRuntime(location, identity).probeWriterProtocol() }
                t.get(5, TimeUnit.SECONDS)
            }
            // Plant 11b (Dir): group-writable custody-v1 file refuses UNAVAILABLE even with distinct servingUser!
            val cutFile = root.resolve("custody-v1/cutover")
            Files.setPosixFilePermissions(cutFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-rw----"))
            DirectoryTransitionWriter(location, identity, "nobody").use { writableWriter ->
                val t = exec.submit { runCatching { writableWriter.serveOne() } }
                shouldThrow<WitnessUnavailableException> { DirectoryRuntime(location, identity).probeWriterProtocol() }
                t.get(5, TimeUnit.SECONDS)
            }
            Files.setPosixFilePermissions(cutFile, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r-----"))

            // Distinct servingUser != owner -> real ordinary.sock probe returns protocol version 2, while non-servingUser
            // runtime write RPCs are rejected via SO_PEERCRED (D1b)!
            DirectoryTransitionWriter(location, identity, "nobody").use { writer ->
                val serverTask =
                    exec.submit {
                        while (!Thread.currentThread().isInterrupted) {
                            runCatching { writer.serveOne() }
                        }
                    }
                val runtime = DirectoryRuntime(location, identity)
                runtime.probeWriterProtocol() shouldBe 2
                shouldThrow<WitnessUnavailableException> { runtime.reconciliationPort().findReport(eid) }
                serverTask.cancel(true)
            }
            exec.shutdownNow()
        } finally {
            root.toFile().deleteRecursively()
        }

        // Part 2: Test 4(f) PG pre-ENROLL cutover == (-1, NULL): R1 at head.sequence passes, head.sequence + 1 refuses (Plant 14f).
        val preEnroll = setupPreEnrollPostgres("t4f")
        val preWs = UUID.randomUUID()
        val preScope = ContinuityScope(preEnroll.identity.installation, preWs)
        preEnroll.opExt.readCutover().sequence shouldBe -1L
        preEnroll.opExt.readCutover().digest.shouldBeNull()
        val preHeld = preEnroll.opAuth.close(preEnroll.opAuth.join(preEnroll.opAuth.observe(preScope)))
        val preEid = UUID.randomUUID()
        preEnroll.opExt.recordReport(reportRequest(preHeld.deployment, preEid, preWs, preHeld)) shouldBe preEid
        preEnroll.opExt.verifyConsistency() shouldBe true

        // Plant R1.recorded_sequence = head.sequence + 1 as owner -> verifyConsistency() flips false & operationView refuses!
        DriverManager.getConnection(witnessPg.jdbcUrl, preEnroll.owner, preEnroll.pass).use { db ->
            db.createStatement().use { st ->
                st.executeUpdate(
                    """UPDATE "${preEnroll.extSchema}".recovery_reports SET recorded_sequence = recorded_sequence + 1 WHERE evidence_id = '$preEid'""",
                )
            }
        }
        preEnroll.opExt.verifyConsistency() shouldBe false
        shouldThrow<WitnessUnavailableException> { preEnroll.rtExt.operationView(evidenceId = preEid) }
    }

    private fun buildReconciliation(
        fx: WitnessFx,
        port: WitnessReconciliationPort,
        decision: AtomicReference<ReconcileAuthority.Decision>,
        contentProbe: ContentMarkerProbe = ContentMarkerProbe { _, _ -> null },
    ): SiteReconciliation {
        val continuity =
            WorkspaceContinuity(
                fx.identity.installation,
                fx.runtimeAuthority::observe,
                { key ->
                    checkNotNull(
                        metaJdbc.execute(
                            ConnectionCallback { db -> ServingParticipants.captured(db, fx.identity.installation, key.workspaceId) },
                        ),
                    )
                },
            )
        return SiteReconciliation(
            continuity = continuity,
            witness = fx.runtimeAuthority,
            transaction = metaTx,
            jdbc = metaJdbc,
            authority = { decision.get() },
            evidence = WitnessRecoveryEvidenceAdapter(port),
            reconciliationPort = port,
            contentProbe = contentProbe,
        )
    }

    private fun seedWorkspace(installation: UUID): UUID {
        val ws = UUID.randomUUID()
        createdWorkspaces.add(ws)
        metaJdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'SecE')", ws, "sece-$ws")
        return ws
    }

    private fun seedSite(
        ws: UUID,
        revision: Long,
    ): UUID {
        val site = UUID.randomUUID()
        metaJdbc.update(
            "INSERT INTO sites(id, workspace_id, name, enabled, revision, policies_json, branding_json) " +
                "VALUES (?, ?, ?, false, ?, '{}', '{}')",
            site,
            ws,
            "s-${site.toString().take(8)}",
            revision,
        )
        return site
    }

    private fun seedContinuity(
        installation: UUID,
        ws: UUID,
        marker: MetadataMarker,
    ) {
        metaJdbc.update(
            """
            INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch, binding_id, binding_generation)
            VALUES (?, ?, ?, ?, ?, ?)
            ON CONFLICT (workspace_id) DO UPDATE
               SET installation_id = EXCLUDED.installation_id,
                   committed_sequence = EXCLUDED.committed_sequence,
                   metadata_epoch = EXCLUDED.metadata_epoch,
                   binding_id = EXCLUDED.binding_id,
                   binding_generation = EXCLUDED.binding_generation
            """.trimIndent(),
            ws,
            installation,
            marker.committedSequence,
            marker.epoch,
            marker.store?.bindingId,
            marker.store?.generation,
        )
    }

    private fun seedActiveStore(
        ws: UUID,
        bindingId: UUID,
        epoch: Long,
    ) {
        metaJdbc.update(
            """
            INSERT INTO site_content_stores(
                workspace_id, binding_id, database_identity, schema_name, schema_level,
                reader_envelope, writer_envelope, credential_generation, epoch, retired_at
            ) VALUES (?, ?, '2002', ?, 1, ?, ?, 1, ?, NULL)
            ON CONFLICT (workspace_id) DO UPDATE
               SET binding_id = EXCLUDED.binding_id, epoch = EXCLUDED.epoch, retired_at = NULL
            """.trimIndent(),
            ws,
            bindingId,
            "pages_${bindingId.toString().replace("-", "").take(8)}",
            "enc_r".toByteArray(),
            "enc_w".toByteArray(),
            epoch,
        )
    }

    private fun reportRequest(
        expectedHead: WitnessHead,
        evidenceId: UUID,
        workspaceId: UUID,
        held: WorkspacePrefix,
        manifest: String = "a".repeat(64),
        participants: List<ReportParticipant> =
            listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
    ): RecordReportRequest =
        RecordReportRequest(
            expectedHead = expectedHead,
            evidenceId = evidenceId,
            workspaceId = workspaceId,
            holdGeneration = checkNotNull(held.holdGeneration),
            holdPosition = checkNotNull(held.position),
            markers = checkNotNull(held.markers),
            participants = participants,
            manifestDigest = manifest,
        )

    private data class WitnessFx(
        val identity: WitnessIdentity,
        val custodyAuthority: WorkspaceAuthority,
        val runtimeAuthority: WorkspaceAuthority,
        val custodyWriter: WitnessCustodyWriter,
        val runtimePort: WitnessReconciliationPort,
    )

    private data class PreEnrollPg(
        val identity: WitnessIdentity,
        val owner: String,
        val pass: String,
        val extSchema: String,
        val opAuth: WorkspaceAuthority,
        val opExt: PostgresCustodyExtension,
        val rtExt: PostgresCustodyExtension,
    )

    private fun setupWitness(
        backend: Backend,
        tag: String,
    ): WitnessFx {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        return when (backend) {
            Backend.DIRECTORY -> {
                val root = Files.createTempDirectory(tempDir, "sece-dir-$tag-")
                Files.createFile(root.resolve("writer.lock"))
                val dw = DirectoryWitness(root, identity)
                val enrollHead = dw.provision(1L, "enrolled".toByteArray())
                val ext = DirectoryCustodyExtension(root, identity)
                ext.writeCutoverOnce(enrollHead)
                val auth = WorkspaceAuthority(dw)
                WitnessFx(identity, auth, auth, ext, ext)
            }

            Backend.POSTGRES -> {
                val (opBase, rtBase, opExt, rtExt) = provisionPgWitness(identity, tag, enrollFirst = true)
                WitnessFx(identity, WorkspaceAuthority(opBase), WorkspaceAuthority(rtBase), opExt, rtExt)
            }
        }
    }

    private fun setupPreEnrollPostgres(tag: String): PreEnrollPg {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        val (opBase, _, opExt, rtExt, owner, pass, extSchema) = provisionPgWitness(identity, tag, enrollFirst = false)
        opBase.provision(1L, "enrolled".toByteArray())
        return PreEnrollPg(identity, owner, pass, extSchema, WorkspaceAuthority(opBase), opExt, rtExt)
    }

    private data class PgBundle(
        val opBase: PostgresWitness,
        val rtBase: PostgresWitness,
        val opExt: PostgresCustodyExtension,
        val rtExt: PostgresCustodyExtension,
        val owner: String,
        val pass: String,
        val extSchema: String,
    )

    private fun provisionPgWitness(
        identity: WitnessIdentity,
        tag: String,
        enrollFirst: Boolean,
    ): PgBundle {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val baseSchema = "se_$suffix"
        val owner = "dp_so_$suffix"
        val runtime = "dp_sr_$suffix"
        val operator = "dp_sc_$suffix"
        val pass = "pw_$suffix"
        createdSchemas.add(baseSchema)
        createdRoles.addAll(listOf(runtime, operator, owner))

        val admin = witnessAdmin
        val dbName = witnessPg.databaseName
        admin.execute("""CREATE ROLE "$owner" LOGIN PASSWORD '$pass'""")
        admin.execute("""CREATE ROLE "$runtime" LOGIN PASSWORD '$pass'""")
        admin.execute("""CREATE ROLE "$operator" LOGIN PASSWORD '$pass'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$owner"""")

        val bootSql =
            TestRepoFiles
                .read("modules/pages-store/src/main/resources/witness/v1/bootstrap.sql")
                .replace("\${witnessSchema}", baseSchema)
                .replace("\${witnessRuntime}", runtime)
                .replace("\${witnessOperator}", operator)
                .replace("\${installation}", identity.installation.toString())
                .replace("\${witness}", identity.witness.toString())
        DriverManager.getConnection(witnessPg.jdbcUrl, owner, pass).use { db ->
            db.createStatement().use { it.execute(bootSql) }
        }
        val sysId = checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val metaSysId = if (sysId == "9999999999999999999") "9999999999999999998" else "9999999999999999999"
        val loc = WitnessLocation.Postgres(witnessPg.host, witnessPg.firstMappedPort, dbName, baseSchema)
        val opDs = DriverManagerDataSource(witnessPg.jdbcUrl, operator, pass)
        val rtDs = DriverManagerDataSource(witnessPg.jdbcUrl, runtime, pass)
        val opPin = PrimaryWitnessPin(identity, loc, sysId, operator, custodian = true, setOf(metaSysId))
        val rtPin = PrimaryWitnessPin(identity, loc, sysId, runtime, custodian = false, setOf(metaSysId))
        val opBase = PostgresWitness(opDs, opPin)
        val rtBase = PostgresWitness(rtDs, rtPin)
        if (enrollFirst) opBase.provision(1L, "enrolled".toByteArray())

        val installSql = TestRepoFiles.read("modules/pages-store/src/main/resources/witness/custody-v1/install.sql")
        val verifySql = TestRepoFiles.read("modules/pages-store/src/main/resources/witness/custody-v1/verify.sql")
        DriverManager.getConnection(witnessPg.jdbcUrl, owner, pass).use { db ->
            db.autoCommit = false
            try {
                db.createStatement().use { st ->
                    st.execute(installSql)
                    st.execute(verifySql)
                }
                db.commit()
            } catch (ex: Throwable) {
                runCatching { db.rollback() }
                throw ex
            }
        }
        return PgBundle(opBase, rtBase, PostgresCustodyExtension(opDs, opPin), PostgresCustodyExtension(rtDs, rtPin), owner, pass, "${baseSchema}_custody_v1")
    }

    companion object {
        private val witnessPg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on", "-c", "full_page_writes=on")
                .apply { start() }
        }
        private val witnessAdmin: JdbcTemplate by lazy {
            JdbcTemplate(DriverManagerDataSource(witnessPg.jdbcUrl, witnessPg.username, witnessPg.password))
        }
    }
}
