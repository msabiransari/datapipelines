package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.pages.ContentMarker
import co.datapipelines.pages.ContentMarkerProbe
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.MetadataMarker
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.StoreParticipant
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.witness.DirectoryCustodyClosure
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.PrimaryWitnessPin
import co.datapipelines.pages.witness.ReconciliationStepBounds
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.RegisteredMigrationPin
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WitnessRefusedException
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
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Section E closing tests (Tests 2, 3, 4, 5, 6, 7) on BOTH real PostgreSQL 16 (`witness/custody-v1`) and
 * Directory (`DirectoryCustodyExtension` + `DirectoryCustodyClosure`) witness backends.
 */
class WitnessCustodyExtensionPostgresTest {
    @TempDir
    lateinit var tempDir: Path

    enum class Backend { DIRECTORY, POSTGRES }

    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()

    @AfterEach
    fun cleanup() {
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
    fun `Test 2 real assembly and E-7 byte-exact payload enforcement on both backends`(backend: Backend) {
        val fx = setupWitness(backend, "t2")
        val ws = UUID.randomUUID()
        val scope = ContinuityScope(fx.identity.installation, ws)
        val joined = fx.custodyAuthority.join(fx.custodyAuthority.observe(scope))
        val held = fx.custodyAuthority.close(joined)
        val holdHead = held.deployment
        val eid = UUID.randomUUID()
        val req = reportRequest(holdHead, eid, ws, held)
        fx.custodyWriter.recordReport(req) shouldBe eid

        // Head unchanged after R1 record.
        fx.runtimeAuthority.observe(scope).deployment shouldBe holdHead

        val found = fx.runtimePort.findReport(eid).shouldNotBeNull()
        found.evidenceId shouldBe eid
        found.consumedBy.shouldBeNull()

        // Peer A begins & consumes; head still unchanged through consume.
        val siteId = UUID.randomUUID()
        val opA = UUID.randomUUID()
        fx.runtimePort.beginReconciliation(found, siteId, 1L, opA) shouldBe opA
        fx.runtimePort.pendingOperation(eid) shouldBe opA
        fx.runtimeAuthority.observe(scope).deployment shouldBe holdHead

        // Direct release without R4 is REFUSED (Plant 1 control).
        val validPayload = WorkspacePrefix.releasePayload(eid, checkNotNull(held.position), checkNotNull(held.markers))
        shouldThrow<WitnessRefusedException> {
            fx.runtimePort.reconciledRelease(eid, opA, validPayload)
        }
        fx.runtimeAuthority.observe(scope).deployment shouldBe holdHead

        fx.runtimePort.consumeReport(eid, opA)
        fx.runtimeAuthority.observe(scope).deployment shouldBe holdHead

        // Payloads varying only position=wrongPos(E), only parent, or only marker epoch are REFUSED (Plants 2a/2b).
        val wrongPos = UUID(eid.mostSignificantBits xor 1L, eid.leastSignificantBits)
        val badPosPayload = WorkspacePrefix.releasePayload(wrongPos, checkNotNull(held.position), checkNotNull(held.markers))
        val badParentPayload = WorkspacePrefix.releasePayload(eid, UUID.randomUUID(), checkNotNull(held.markers))
        val badMarker =
            checkNotNull(held.markers).let { m ->
                ParticipantMarkers(m.metadata.copy(epoch = m.metadata.epoch + 99), m.content)
            }
        val badMarkerPayload = WorkspacePrefix.releasePayload(eid, checkNotNull(held.position), badMarker)
        for (bad in listOf(badPosPayload, badParentPayload, badMarkerPayload)) {
            shouldThrow<WitnessRefusedException> { fx.runtimePort.reconciledRelease(eid, opA, bad) }
            fx.runtimeAuthority.observe(scope).deployment shouldBe holdHead
        }

        // Peer B resumes opA and releases once (position == E); second attempt refused.
        val releasedHead = fx.runtimePort.reconciledRelease(eid, opA, validPayload)
        releasedHead.sequence shouldBe holdHead.sequence + 1
        val after = fx.runtimeAuthority.observe(scope)
        after.state shouldBe WorkspacePrefix.State.READY
        after.hasRelease(eid, checkNotNull(held.position), checkNotNull(held.markers)) shouldBe true
        shouldThrow<WitnessRefusedException> { fx.runtimePort.reconciledRelease(eid, opA, validPayload) }
        fx.runtimePort.findReport(eid).shouldBeNull()

        // E-9(a) attributes release to opA.
        val view = fx.runtimePort.operationView(operationId = opA).shouldNotBeNull()
        view.evidenceId shouldBe eid
        view.operationId shouldBe opA
        view.consumed shouldBe true
        view.current shouldBe false
        view.releasedAtSequence shouldBe releasedHead.sequence
    }

    @ParameterizedTest
    @EnumSource(Backend::class)
    fun `Test 4 barriers, RETIRE Current(E) flip, and supersession pre vs post R4`(backend: Backend) {
        val fx = setupWitness(backend, "t4")
        val ws1 = UUID.randomUUID()
        val ws2 = UUID.randomUUID()
        val scope1 = ContinuityScope(fx.identity.installation, ws1)
        val scope2 = ContinuityScope(fx.identity.installation, ws2)

        val j1 = fx.custodyAuthority.join(fx.custodyAuthority.observe(scope1))
        val h1 = fx.custodyAuthority.close(j1)
        val eid1 = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(h1.deployment, eid1, ws1, h1))

        // Same held inputs return existing live eid1 with 0 writes.
        val sameReq = reportRequest(h1.deployment, UUID.randomUUID(), ws1, h1)
        fx.custodyWriter.recordReport(sameReq) shouldBe eid1

        // Changed inputs pre-R4 supersede eid1 with eid2 (report_order 2).
        val eid2 = UUID.randomUUID()
        val changedReq = reportRequest(h1.deployment, eid2, ws1, h1, manifestDigest = "b".repeat(64))
        fx.custodyWriter.recordReport(changedReq) shouldBe eid2
        fx.runtimePort.findReport(eid1).shouldBeNull()
        fx.runtimePort.findReport(eid2).shouldNotBeNull()

        // Consume eid2 -> changed inputs post-R4 are REFUSED (Plant 6).
        val op2 = UUID.randomUUID()
        val rep2 = fx.runtimePort.findReport(eid2).shouldNotBeNull()
        fx.runtimePort.beginReconciliation(rep2, UUID.randomUUID(), 1L, op2) shouldBe op2
        fx.runtimePort.consumeReport(eid2, op2)
        shouldThrow<WitnessRefusedException> {
            fx.custodyWriter.recordReport(reportRequest(h1.deployment, UUID.randomUUID(), ws1, h1, manifestDigest = "c".repeat(64)))
        }

        // Test 4a: incomplete reconstruction barrier (complete=false) refuses R1 on a fresh settled-held ws3 until complete=true (Plant 4b).
        val ws3 = UUID.randomUUID()
        val scope3 = ContinuityScope(fx.identity.installation, ws3)
        val h3 = fx.custodyAuthority.close(fx.custodyAuthority.join(fx.custodyAuthority.observe(scope3)))
        val j2 = fx.runtimeAuthority.join(fx.runtimeAuthority.observe(scope2))
        val m2 = checkNotNull(j2.markers).metadata
        fx.runtimeAuthority.reserve(j2, UUID.randomUUID(), ParticipantMarkers(m2.copy(committedSequence = 1, epoch = 1), null))
        var checkedIncomplete = false
        val reconHead =
            fx.reconstruction.rebuild(fx.custodyAuthority.observe(scope1).deployment, 2L, "operator") {
                val hIncomplete = fx.custodyAuthority.observe(scope3)
                shouldThrow<WitnessRefusedException> {
                    fx.custodyWriter.recordReport(reportRequest(hIncomplete.deployment, UUID.randomUUID(), ws3, h3))
                }
                checkedIncomplete = true
            }
        checkedIncomplete shouldBe true
        // After completed reconstruction at epoch 2, old eid2 is obsolete (Plant 4a).
        fx.runtimePort.findReport(eid2).shouldBeNull()
        shouldThrow<WitnessRefusedException> {
            fx.runtimePort.reconciledRelease(eid2, op2, rep2.canonicalReleasePayload)
        }
        // New report on reconstructed hold works.
        val h1New = fx.custodyAuthority.observe(scope1)
        val eid3 = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(reconHead.committed, eid3, ws1, h1New, manifestDigest = "d".repeat(64))) shouldBe eid3
        fx.runtimePort.findReport(eid3).shouldNotBeNull()

        // Test 4b RETIRE predicate (R1-1 / Plant 4c): direct witness find(eid3) flips non-null -> null across RETIRE
        // with (H, P, pending, report_order) identical.
        fx.retireWitness(reconHead.committed)
        fx.runtimePort.findReport(eid3).shouldBeNull()
    }

    @ParameterizedTest
    @EnumSource(Backend::class)
    fun `Test 5 D2a-arg, D2a-state, and Test 7 unique O to E across concurrent begin and R3 step bounds`(backend: Backend) {
        val fx = setupWitness(backend, "t57")
        val ws1 = UUID.randomUUID()
        val ws2 = UUID.randomUUID()
        val s1 = ContinuityScope(fx.identity.installation, ws1)
        val s2 = ContinuityScope(fx.identity.installation, ws2)

        val h1 = fx.custodyAuthority.close(fx.custodyAuthority.join(fx.custodyAuthority.observe(s1)))
        val h2 = fx.custodyAuthority.close(fx.custodyAuthority.join(fx.custodyAuthority.observe(s2)))
        val e1 = UUID.randomUUID()
        val e2 = UUID.randomUUID()
        fx.custodyWriter.recordReport(reportRequest(h2.deployment, e1, ws1, h1))
        fx.custodyWriter.recordReport(reportRequest(h2.deployment, e2, ws2, h2))
        val r1 = fx.runtimePort.findReport(e1).shouldNotBeNull()
        val r2 = fx.runtimePort.findReport(e2).shouldNotBeNull()

        // D2a-arg: wrong manifestDigest -> REFUSED, 0 R2 written.
        shouldThrow<WitnessRefusedException> {
            fx.runtimePort.beginReconciliation(r1.copy(manifestDigest = "f".repeat(64)), UUID.randomUUID(), 1L, UUID.randomUUID())
        }
        fx.runtimePort.pendingOperation(e1).shouldBeNull()

        // Test 7(b): CyclicBarrier(2) racing same operation O on live E1 != E2 binds exactly one winner (R3-1, R8-1).
        val sharedOp = UUID.randomUUID()
        val site1 = UUID.randomUUID()
        val site2 = UUID.randomUUID()
        val barrier = CyclicBarrier(2)
        val exec = Executors.newFixedThreadPool(2)
        val wins = AtomicInteger(0)
        val refusals = AtomicInteger(0)
        val f1 =
            exec.submit {
                barrier.await(5, TimeUnit.SECONDS)
                try {
                    fx.runtimePort.beginReconciliation(r1, site1, 1L, sharedOp)
                    wins.incrementAndGet()
                } catch (_: WitnessRefusedException) {
                    refusals.incrementAndGet()
                }
            }
        val f2 =
            exec.submit {
                barrier.await(5, TimeUnit.SECONDS)
                try {
                    fx.runtimePort.beginReconciliation(r2, site2, 1L, sharedOp)
                    wins.incrementAndGet()
                } catch (_: WitnessRefusedException) {
                    refusals.incrementAndGet()
                }
            }
        f1.get(10, TimeUnit.SECONDS)
        f2.get(10, TimeUnit.SECONDS)
        exec.shutdownNow()
        wins.get() shouldBe 1
        refusals.get() shouldBe 1

        val winnerE = if (fx.runtimePort.pendingOperation(e1) == sharedOp) e1 else e2
        val loserE = if (winnerE == e1) e2 else e1
        val loserR = if (loserE == e1) r1 else r2
        val winnerSite = if (winnerE == e1) site1 else site2
        val winnerWs = if (winnerE == e1) ws1 else ws2
        fx.runtimePort.pendingOperation(loserE).shouldBeNull()

        // Sequential retry of sharedOp on loserE returns L4 REFUSED; fresh O2 succeeds on loserE.
        shouldThrow<WitnessRefusedException> { fx.runtimePort.beginReconciliation(loserR, site2, 1L, sharedOp) }
        val op2 = UUID.randomUUID()
        fx.runtimePort.beginReconciliation(loserR, site2, 1L, op2) shouldBe op2

        // D2a-arg: sibling site on existing R2[winnerE] -> REFUSED (Plant 8a); same (site, rev) returns sharedOp.
        val winnerR = if (winnerE == e1) r1 else r2
        shouldThrow<WitnessRefusedException> {
            fx.runtimePort.beginReconciliation(winnerR, UUID.randomUUID(), 1L, UUID.randomUUID())
        }
        fx.runtimePort.beginReconciliation(winnerR, winnerSite, 1L, UUID.randomUUID()) shouldBe sharedOp

        // Test 7(c): write-once R3 steps, liveOperation, bounds, and post-R4 refusal (Plant 12).
        fx.runtimePort.liveOperation(winnerWs)?.operationId shouldBe sharedOp
        val v1 = "step-v1".toByteArray()
        val v2 = "step-v2".toByteArray()
        fx.runtimePort.recordStep(sharedOp, "phase.1", v1)
        // Idempotent repeat succeeds; conflicting value refused.
        fx.runtimePort.recordStep(sharedOp, "phase.1", v1)
        shouldThrow<WitnessRefusedException> { fx.runtimePort.recordStep(sharedOp, "phase.1", v2) }
        // Exceeding 512-byte value or invalid key refused.
        shouldThrow<WitnessRefusedException> { fx.runtimePort.recordStep(sharedOp, "phase.big", ByteArray(ReconciliationStepBounds.MAX_VALUE_BYTES + 1)) }
        shouldThrow<WitnessRefusedException> { fx.runtimePort.recordStep(sharedOp, "INVALID KEY!", v1) }

        val opView = fx.runtimePort.operationView(operationId = sharedOp).shouldNotBeNull()
        opView.steps["phase.1"]?.contentEquals(v1) shouldBe true

        // Consume winnerE -> further step writes refused (D2a-state).
        fx.runtimePort.consumeReport(winnerE, sharedOp)
        shouldThrow<WitnessRefusedException> { fx.runtimePort.recordStep(sharedOp, "phase.2", v1) }
    }

    @Test
    fun `Test 5 D1a D3 and Test 6b PG 16 E-2 4-row invariant, pre-cutover J_pre, and post-cutover SESSION_USER trigger`() {
        val fx = setupWitness(Backend.POSTGRES, "t56pg", preCutoverRelease = true)
        val pg = checkNotNull(fx.pg)
        val ws = UUID.randomUUID()
        val scope = ContinuityScope(fx.identity.installation, ws)

        // Test 6(b): post-cutover direct custody WorkspaceAuthority.release is refused by SESSION_USER <> witnessRuntime trigger (R19-1 / Plant 14e)!
        val joined = fx.custodyAuthority.join(fx.custodyAuthority.observe(scope))
        val held = fx.custodyAuthority.close(joined)
        val headAtN = held.deployment
        shouldThrow<Exception> { fx.custodyAuthority.release(held) }
        fx.custodyAuthority.observe(scope).deployment shouldBe headAtN

        // D1a: cross-caller privileges denied (42501) on ext_nsp routines and direct table DML.
        DriverManager.getConnection(witnessPg.jdbcUrl, pg.runtimeRole, pg.pass).use { db ->
            shouldThrow<SQLException> {
                db.prepareStatement("""SELECT * FROM "${pg.extSchema}".recovery_reports""").use { it.executeQuery() }
            }.sqlState shouldBe "42501"
            shouldThrow<SQLException> {
                db
                    .prepareStatement(
                        """SELECT "${pg.extSchema}".record_report(?, ?, ?, ?, ?, ?, ?, '{}'::jsonb, ''::bytea, '{}'::jsonb, ?, ?)""",
                    ).use { st ->
                        st.setObject(1, fx.identity.installation)
                        st.setObject(2, fx.identity.witness)
                        st.setBytes(3, ByteArray(32))
                        st.setObject(4, UUID.randomUUID())
                        st.setObject(5, ws)
                        st.setObject(6, UUID.randomUUID())
                        st.setObject(7, UUID.randomUUID())
                        st.setString(8, "a".repeat(64))
                        st.setString(9, "a".repeat(64))
                        st.executeQuery()
                    }
            }.sqlState shouldBe "42501"
        }

        // D3 positive controls: unrelated reporting-schema default grant, unrelated BYPASSRLS login, and inert membership PASS E-2!
        val admin = witnessAdmin
        val reportingSchema = "rep_${pg.suffix}"
        val unrelated = "dp_unrel_${pg.suffix}"
        val bypassLogin = "dp_byp_${pg.suffix}"
        val inertGrp = "dp_inert_${pg.suffix}"
        createdSchemas.add(reportingSchema)
        createdRoles.addAll(listOf(unrelated, bypassLogin, inertGrp))
        admin.execute("""CREATE ROLE "$unrelated" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$bypassLogin" LOGIN BYPASSRLS PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$inertGrp" NOLOGIN""")
        admin.execute("""GRANT pg_read_all_data TO "$inertGrp"""")
        admin.execute("""GRANT "$inertGrp" TO "$unrelated" WITH INHERIT FALSE, SET FALSE, ADMIN FALSE""")
        admin.execute("""CREATE SCHEMA "$reportingSchema" AUTHORIZATION "${pg.ownerRole}"""")
        admin.execute("""ALTER DEFAULT PRIVILEGES FOR ROLE "${pg.ownerRole}" IN SCHEMA "$reportingSchema" GRANT SELECT ON TABLES TO "$unrelated"""")

        // E-2 passes with all three harmless settings present!
        (fx.runtimePort as PostgresCustodyExtension).verifyInstalled()

        // D3 negative 1 (Plant 11a): moving default table-read grant to IN SCHEMA ext_nsp -> UNAVAILABLE; revoke restores.
        admin.execute("""ALTER DEFAULT PRIVILEGES FOR ROLE "${pg.ownerRole}" IN SCHEMA "${pg.extSchema}" GRANT SELECT ON TABLES TO "$unrelated"""")
        shouldThrow<WitnessUnavailableException> { fx.runtimePort.verifyInstalled() }
        admin.execute("""ALTER DEFAULT PRIVILEGES FOR ROLE "${pg.ownerRole}" IN SCHEMA "${pg.extSchema}" REVOKE SELECT ON TABLES FROM "$unrelated"""")
        fx.runtimePort.verifyInstalled()

        // D3 negative 2 (Plant 11a): column attacl on ext_nsp -> UNAVAILABLE; revoke restores.
        admin.execute("""GRANT SELECT (evidence_id) ON "${pg.extSchema}".recovery_reports TO "$inertGrp"""")
        shouldThrow<WitnessUnavailableException> { fx.runtimePort.verifyInstalled() }
        admin.execute("""REVOKE SELECT (evidence_id) ON "${pg.extSchema}".recovery_reports FROM "$inertGrp"""")
        fx.runtimePort.verifyInstalled()

        // D3 negative 3 (Plant 11b): SET TRUE membership to pg_read_all_data group -> UNAVAILABLE; revoke restores.
        admin.execute("""GRANT "$inertGrp" TO "$unrelated" WITH INHERIT FALSE, SET TRUE, ADMIN FALSE""")
        shouldThrow<WitnessUnavailableException> { fx.runtimePort.verifyInstalled() }
        admin.execute("""REVOKE "$inertGrp" FROM "$unrelated"""")
        fx.runtimePort.verifyInstalled()
    }

    @Test
    fun `Test 4g E-12 off-host directory closures, 4g(i)-(iv) tamper checks, and continuous exclusion gate`() {
        val fx = setupWitness(Backend.DIRECTORY, "t4g")
        val dirRoot = checkNotNull(fx.dirRoot)
        val dirExt = fx.custodyWriter as DirectoryCustodyExtension
        val ws = UUID.randomUUID()
        val scope = ContinuityScope(fx.identity.installation, ws)
        val offHost = Files.createDirectory(tempDir.resolve("offhost-t4g"))

        // Open interval 1, commit hold at N, record R1, begin O, step, consume.
        val open1 = DirectoryCustodyClosure.appendIntervalEvent(offHost, fx.identity, 1L, "open", null)
        val held = fx.custodyAuthority.close(fx.custodyAuthority.join(fx.custodyAuthority.observe(scope)))
        val eid = UUID.randomUUID()
        val op = UUID.randomUUID()
        dirExt.recordReport(reportRequest(held.deployment, eid, ws, held))
        val rep = dirExt.findReport(eid).shouldNotBeNull()
        dirExt.beginReconciliation(rep, UUID.randomUUID(), 1L, op)
        dirExt.recordStep(op, "probe", "v1".toByteArray())
        dirExt.consumeReport(eid, op)

        // Capture C_consumed at N and close interval 1.
        val cConsumedDir = offHost.resolve("cap-consumed")
        val cConsumed = DirectoryCustodyClosure.capture(dirRoot, fx.identity, cConsumedDir, "fence-1")
        val close1 =
            DirectoryCustodyClosure.appendIntervalEvent(
                offHost,
                fx.identity,
                1L,
                "close",
                open1.eventDigest,
                captureRef = "cap-consumed",
                headDigest = cConsumed.head.digest,
                extensionSetSha256 = cConsumed.extensionSetSha256,
            )
        DirectoryCustodyClosure.provesLastIntervalClosed(offHost, fx.identity, cConsumed, "cap-consumed") shouldBe true

        // Rewind to a fresh copy missing extension files; reinstate refuses without continuous exclusion!
        val rewound = copyDir(dirRoot, tempDir.resolve("rewound-dir"))
        Files.walk(rewound.resolve("custody-v1")).sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        shouldThrow<WitnessRefusedException> {
            DirectoryCustodyClosure.reinstateOrVerifyDescendant(
                rewound,
                fx.identity,
                cConsumedDir,
                lastIntervalFinal = true,
                uninterruptedExclusion = false,
            )
        }
        // Valid reinstatement succeeds and restores consumed=true and step("probe"="v1").
        DirectoryCustodyClosure.reinstateOrVerifyDescendant(
            rewound,
            fx.identity,
            cConsumedDir,
            lastIntervalFinal = true,
            uninterruptedExclusion = true,
        ) shouldBe true
        val restoredExt = DirectoryCustodyExtension(rewound, fx.identity)
        val restoredView = restoredExt.operationView(operationId = op).shouldNotBeNull()
        restoredView.consumed shouldBe true
        restoredView.steps["probe"]?.decodeToString() shouldBe "v1"

        // 4g(i) 1-byte tamper in R1[E] manifest_digest (still valid JSON) keeping manifest & extension_set_sha256 untouched -> E-12(i-a) fails (Plant 14a).
        val tamperedR1 = copyDir(cConsumedDir, tempDir.resolve("cap-tamper-r1"))
        val r1File = tamperedR1.resolve("custody-v1/reports/$eid.json")
        val r1Text = Files.readString(r1File)
        val flippedDigest = if (r1Text.contains("aaaaaaaaaaaaaaaa")) r1Text.replaceFirst("a", "b") else r1Text.replaceFirst("1", "2")
        Files.writeString(r1File, flippedDigest)
        shouldThrow<IllegalStateException> { DirectoryCustodyClosure.verifyCapture(tamperedR1, fx.identity) }

        // 4g(ii) remove R3 step from BOTH disk AND manifest while keeping capture.json extension_set_sha256 untouched -> E-12(i-b) fails (Plant 14b).
        val tamperedR3 = copyDir(cConsumedDir, tempDir.resolve("cap-tamper-r3"))
        Files.walk(tamperedR3.resolve("custody-v1/steps")).filter { Files.isRegularFile(it) }.forEach { Files.delete(it) }
        val manifestNoStep =
            WitnessCoordinates.document(Files.readAllBytes(tamperedR3.resolve("extension-manifest.json")))
                .filterKeys { !it.startsWith("steps/") }
        Files.write(tamperedR3.resolve("extension-manifest.json"), WitnessCoordinates.encode(manifestNoStep))
        shouldThrow<IllegalStateException> { DirectoryCustodyClosure.verifyCapture(tamperedR3, fx.identity) }

        // 4g(iii) digest-valid capture after post-cutover RELEASE missing R2 & R4 -> E-12(ii) checkReleases fails (Plant 14c).
        val releasedRoot = copyDir(rewound, tempDir.resolve("dir-post-rel"))
        val relExt = DirectoryCustodyExtension(releasedRoot, fx.identity)
        val relPayload = WorkspacePrefix.releasePayload(eid, checkNotNull(held.position), checkNotNull(held.markers))
        relExt.reconciledRelease(eid, op, relPayload)
        val capReleased = offHost.resolve("cap-released")
        DirectoryCustodyClosure.capture(releasedRoot, fx.identity, capReleased, "fence-rel")
        val missingAttr = copyDir(capReleased, tempDir.resolve("cap-missing-attr"))
        Files.delete(missingAttr.resolve("custody-v1/pending/$eid.json"))
        Files.delete(missingAttr.resolve("custody-v1/consumed/$eid.json"))
        Files.walk(missingAttr.resolve("custody-v1/steps")).sorted(Comparator.reverseOrder()).forEach { Files.delete(it) }
        rehashCaptureExtension(missingAttr)
        shouldThrow<IllegalStateException> { DirectoryCustodyClosure.verifyCapture(missingAttr, fx.identity) }

        // 4g(iv) digest-valid capture omitting R1[E] while keeping R2[E->O] -> E-12(ii)(c) r2Ok fails (Plant 14d-dir).
        val orphanR2 = copyDir(cConsumedDir, tempDir.resolve("cap-orphan-r2"))
        Files.delete(orphanR2.resolve("custody-v1/reports/$eid.json"))
        Files.delete(orphanR2.resolve("custody-v1/consumed/$eid.json"))
        rehashCaptureExtension(orphanR2)
        shouldThrow<IllegalStateException> { DirectoryCustodyClosure.verifyCapture(orphanR2, fx.identity) }

        // Plant 14e (Dir): post-cutover direct custody WorkspaceAuthority.release refuses!
        shouldThrow<WitnessRefusedException> { fx.custodyAuthority.release(held) }

        // Open interval 2 (unclosed) -> provesLastIntervalClosed becomes false!
        DirectoryCustodyClosure.appendIntervalEvent(offHost, fx.identity, 2L, "open", close1.eventDigest)
        DirectoryCustodyClosure.provesLastIntervalClosed(offHost, fx.identity, cConsumed, "cap-consumed") shouldBe false
    }

    private fun rehashCaptureExtension(captureDir: Path) {
        val extDir = captureDir.resolve("custody-v1")
        val manifest = sortedMapOf<String, String>()
        Files.walk(extDir).use { stream ->
            stream.filter { Files.isRegularFile(it) }.sorted().forEach { file ->
                val rel = extDir.relativize(file).toString().replace('\\', '/')
                manifest[rel] = sha256Hex(Files.readAllBytes(file))
            }
        }
        val manifestBytes = WitnessCoordinates.encode(manifest)
        Files.write(captureDir.resolve("extension-manifest.json"), manifestBytes)
        val metaFile = captureDir.resolve("closure.json")
        val meta = WitnessCoordinates.document(Files.readAllBytes(metaFile)).toMutableMap()
        meta["extension_set_sha256"] = sha256Hex(manifestBytes)
        Files.write(metaFile, WitnessCoordinates.encode(meta))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun reportRequest(
        head: co.datapipelines.pages.witness.WitnessHead,
        evidenceId: UUID,
        workspaceId: UUID,
        held: WorkspacePrefix,
        manifestDigest: String = "a".repeat(64),
    ): RecordReportRequest =
        RecordReportRequest(
            expectedHead = head,
            evidenceId = evidenceId,
            workspaceId = workspaceId,
            holdGeneration = checkNotNull(held.holdGeneration),
            holdPosition = checkNotNull(held.position),
            markers = checkNotNull(held.markers),
            participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
            manifestDigest = manifestDigest,
        )

    private data class PgDetails(
        val suffix: String,
        val baseSchema: String,
        val extSchema: String,
        val ownerRole: String,
        val runtimeRole: String,
        val operatorRole: String,
        val pass: String,
    )

    private data class WitnessFixture(
        val identity: WitnessIdentity,
        val custodyAuthority: WorkspaceAuthority,
        val runtimeAuthority: WorkspaceAuthority,
        val reconstruction: WitnessReconstruction,
        val custodyWriter: WitnessCustodyWriter,
        val runtimePort: WitnessReconciliationPort,
        val retireWitness: (co.datapipelines.pages.witness.WitnessHead) -> Unit,
        val dirRoot: Path? = null,
        val pg: PgDetails? = null,
    )

    private fun setupWitness(
        backend: Backend,
        tag: String,
        preCutoverRelease: Boolean = false,
    ): WitnessFixture {
        val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
        return when (backend) {
            Backend.DIRECTORY -> {
                val root = Files.createDirectory(tempDir.resolve("dir-$tag-${UUID.randomUUID().toString().take(6)}"))
                Files.createFile(root.resolve("writer.lock"))
                val dw = DirectoryWitness(root, identity)
                val enrollHead = dw.provision(1L, "enrolled".toByteArray())
                val ext = DirectoryCustodyExtension(root, identity)
                ext.writeCutoverOnce(enrollHead)
                val auth = WorkspaceAuthority(dw)
                WitnessFixture(
                    identity = identity,
                    custodyAuthority = auth,
                    runtimeAuthority = auth,
                    reconstruction = WitnessReconstruction(dw),
                    custodyWriter = ext,
                    runtimePort = ext,
                    retireWitness = { expected -> dw.advance(expected, expected.fence, WitnessKind.RETIRE, "retired".toByteArray()) },
                    dirRoot = root,
                )
            }

            Backend.POSTGRES -> {
                val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
                val baseSchema = "w_$suffix"
                val owner = "dp_wo_$suffix"
                val runtime = "dp_wr_$suffix"
                val operator = "dp_wc_$suffix"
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

                val sysId =
                    checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
                val metaSysId = if (sysId == "9999999999999999999") "9999999999999999998" else "9999999999999999999"
                val loc = WitnessLocation.Postgres(witnessPg.host, witnessPg.firstMappedPort, dbName, baseSchema)
                val opDs = DriverManagerDataSource(witnessPg.jdbcUrl, operator, pass)
                val rtDs = DriverManagerDataSource(witnessPg.jdbcUrl, runtime, pass)
                val opPin = PrimaryWitnessPin(identity, loc, sysId, operator, custodian = true, setOf(metaSysId))
                val rtPin = PrimaryWitnessPin(identity, loc, sysId, runtime, custodian = false, setOf(metaSysId))
                val opBase = PostgresWitness(opDs, opPin)
                val rtBase = PostgresWitness(rtDs, rtPin)
                opBase.provision(1L, "enrolled".toByteArray())

                if (preCutoverRelease) {
                    val preScope = ContinuityScope(identity.installation, UUID.randomUUID())
                    val preAuth = WorkspaceAuthority(opBase)
                    val preHeld = preAuth.close(preAuth.join(preAuth.observe(preScope)))
                    preAuth.release(preHeld)
                }

                // Install custody-v1 + verify.sql as owner_oid.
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

                val opExt = PostgresCustodyExtension(opDs, opPin)
                val rtExt = PostgresCustodyExtension(rtDs, rtPin)
                WitnessFixture(
                    identity = identity,
                    custodyAuthority = WorkspaceAuthority(opBase),
                    runtimeAuthority = WorkspaceAuthority(rtBase),
                    reconstruction = WitnessReconstruction(opBase),
                    custodyWriter = opExt,
                    runtimePort = rtExt,
                    retireWitness = { expected -> opBase.advance(expected, expected.fence, WitnessKind.RETIRE, "retired".toByteArray()) },
                    pg = PgDetails(suffix, baseSchema, "${baseSchema}_custody_v1", owner, runtime, operator, pass),
                )
            }
        }
    }

    private fun copyDir(
        src: Path,
        dst: Path,
    ): Path {
        Files.walk(src).forEach { path ->
            val target = dst.resolve(src.relativize(path))
            if (Files.isDirectory(path)) Files.createDirectories(target) else Files.copy(path, target)
        }
        return dst
    }

    private companion object {
        val witnessPg: PostgreSQLContainer by lazy {
            PostgreSQLContainer("postgres:16-alpine")
                .withDatabaseName("dp_witness_ext")
                .withUsername("postgres")
                .withPassword("postgres")
                .withCommand("postgres", "-c", "fsync=on", "-c", "synchronous_commit=on", "-c", "full_page_writes=on")
                .also { it.start() }
        }

        val witnessAdmin: JdbcTemplate by lazy {
            JdbcTemplate(DriverManagerDataSource(witnessPg.jdbcUrl, witnessPg.username, witnessPg.password))
        }
    }
}
