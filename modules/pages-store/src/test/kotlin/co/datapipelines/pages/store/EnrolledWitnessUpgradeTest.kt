package co.datapipelines.pages.store

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.CutoverPin
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessUnavailableException
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.util.UUID

/** Section E.3 Test 6(b): a witness that already holds history gains recovery reports, while older peers keep serving. */
class EnrolledWitnessUpgradeTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `an enrolled history keeps its releases and gains reports from its cutover on`(backend: MatrixWitnessBackend) {
        PagesStoreRig(backend, root).use { rig ->
            enrollBeforeCustody(rig)
            val custody = rig.fx.custodyAuthority()
            val peer = basePeer(rig)
            WitnessedWorkspace(rig).open()
            val scope = ContinuityScope(rig.fx.installation, rig.workspace)
            custody.close(peer.observe(scope))
            custody.release(custody.observe(scope)).state shouldBe WorkspacePrefix.State.READY
            val earlier = rig.releases().single()
            val held = custody.close(peer.observe(scope))
            val cutover = held.deployment

            upgrade(rig) shouldBe CutoverPin(cutover.sequence, cutover.digest)
            rig.head() shouldBe cutover
            shouldThrowAny { custody.release(custody.observe(scope)) }
            rig.head() shouldBe cutover

            val port = rig.fx.reconciliationPort()
            val evidence = report(rig, held)
            val report = port.findReport(evidence).shouldNotBeNull()
            val operation = port.beginReconciliation(report, UUID.randomUUID(), 1L, UUID.randomUUID())
            port.consumeReport(evidence, operation)
            rig.head() shouldBe cutover
            port.reconciledRelease(evidence, operation, held.proposedReleasePayload(evidence)).sequence shouldBe cutover.sequence + 1

            rig.releases() shouldBe listOf(evidence, earlier)
            port.operationView(evidenceId = earlier).shouldBeNull()
            port.operationView(evidenceId = evidence).shouldNotBeNull().releasedAtSequence shouldBe cutover.sequence + 1
            olderPeerStillServes(rig, peer, scope)
            olderFleetBlocksTheNewJournal(rig)
            driftClosesReportsOnly(rig, peer, scope)
        }
    }

    /** What the previous release left behind: an active registry and a journal without any custody record. */
    private fun enrollBeforeCustody(rig: PagesStoreRig) {
        val enrolled = rig.fx.enrollWithSocket()
        check(enrolled.exitCode == 0) { enrolled.stderr }
        if (rig.fx.backend == MatrixWitnessBackend.DIRECTORY) check(custodyDirectory(rig).toFile().deleteRecursively())
        rig.repin()
        MatrixMetadataDb.seedWorkspace(rig.workspace)
    }

    /** The operator's upgrade step. A repeat after the head moved answers the same pin. */
    private fun upgrade(rig: PagesStoreRig): CutoverPin {
        if (rig.fx.backend == MatrixWitnessBackend.POSTGRES) {
            rig.fx.installCustodyExtension()
        } else {
            recordCutover(rig) shouldBe recordCutover(rig)
        }
        return rig.fx.reconciliationPort().readCutover()
    }

    private fun recordCutover(rig: PagesStoreRig): String {
        val identity = arrayOf("--installation", "${rig.fx.installation}", "--witness", "${rig.fx.witnessId}")
        val out = mutableListOf<String>()
        val command = arrayOf("record-cutover", "--witness-root", "${rig.fx.historyDir}", *identity)
        OffHostCustodyMain.execute(command, out::add, out::add) shouldBe 0
        return out.single()
    }

    /** The witness client of an application from before the upgrade. The PostgreSQL client class has not changed since. */
    private fun basePeer(rig: PagesStoreRig): WorkspaceAuthority {
        val runtime = rig.fx.runtimeAuthority()
        val directory = rig.fx.location as? WitnessLocation.Directory ?: return runtime
        return BaseDirectoryPeer(directory, rig.fx.identity).authority
    }

    private fun report(
        rig: PagesStoreRig,
        held: WorkspacePrefix,
    ): UUID =
        rig.fx.custodyWriter().recordReport(
            RecordReportRequest(
                expectedHead = held.deployment,
                evidenceId = UUID.randomUUID(),
                workspaceId = rig.workspace,
                holdGeneration = checkNotNull(held.holdGeneration),
                holdPosition = checkNotNull(held.position),
                markers = checkNotNull(held.markers),
                participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
                manifestDigest = "a".repeat(DIGEST_LENGTH),
            ),
        )

    private fun olderPeerStillServes(
        rig: PagesStoreRig,
        peer: WorkspaceAuthority,
        scope: ContinuityScope,
    ) {
        peer.observe(scope).state shouldBe WorkspacePrefix.State.READY
        val before = rig.head().sequence
        val second = rig.fx.seedSettledMember(UUID.randomUUID(), peer)
        rig.head().sequence shouldBe before + JOIN_RESERVE_SETTLE
        peer.observe(second).state shouldBe WorkspacePrefix.State.READY
        rig.fx.custodyAuthority().close(peer.observe(second))
        peer.observe(second).state shouldBe WorkspacePrefix.State.HELD
    }

    /** The new journal format is admitted only by a fleet in which no older application is left. */
    private fun olderFleetBlocksTheNewJournal(rig: PagesStoreRig) {
        val bound = rig.migrateVirgin()
        check(bound.exitCode == 0) { bound.stderr }
        rig.repin()
        rig.selectSettlement(1L)
        val before = rig.head()
        val build = Files.readString(rig.fx.fleetFile)
        val older = build.replace(Regex("\"witness-journal\"\\s*:\\s*\\[1,\\s*2]"), "\"witness-journal\":[1,1]")
        check(older != build)
        Files.writeString(rig.fx.fleetFile, older)
        rig.fx.environment += rig.fx.fleetEnvironment()
        val refused = rig.migrateRegistered()
        refused.exitCode shouldBe 1
        refused.stderr.trim() shouldBe """{"code":"page.incompatible"}"""
        rig.head() shouldBe before

        Files.writeString(rig.fx.fleetFile, build)
        rig.fx.environment += rig.fx.fleetEnvironment()
        rig.migrateRegistered().stderr.trim() shouldBe """{"code":"page.conflict"}"""
        rig.head() shouldBe before
        rig.script.approve().exitCode shouldBe 0
        val drained = rig.migrateRegistered()
        check(drained.exitCode == 0) { drained.stderr }
        PagesStoreRig.document(drained)["pin_appended"] shouldBe true
        rig.head().sequence shouldBe before.sequence + 1
    }

    private fun driftClosesReportsOnly(
        rig: PagesStoreRig,
        peer: WorkspaceAuthority,
        scope: ContinuityScope,
    ) {
        requireCustody(rig)
        val (apply, revert) = drift(rig)
        apply()
        shouldThrow<WitnessUnavailableException> { requireCustody(rig) }
        peer.observe(scope).state shouldBe WorkspacePrefix.State.READY
        revert()
        requireCustody(rig)
    }

    private fun requireCustody(rig: PagesStoreRig) {
        rig.fx.reconciliationPort().readCutover()
        if (rig.fx.backend == MatrixWitnessBackend.DIRECTORY) {
            DirectoryCustodyExtension(rig.fx.historyDir, rig.fx.identity).verifyServingPermissions("another-account")
        }
    }

    private fun drift(rig: PagesStoreRig): Pair<() -> Unit, () -> Unit> {
        if (rig.fx.backend == MatrixWitnessBackend.POSTGRES) {
            val schema = "\"${rig.fx.pgSchema}_custody_v1\""
            return { owner(rig, "GRANT USAGE ON SCHEMA $schema TO PUBLIC") } to { owner(rig, "REVOKE USAGE ON SCHEMA $schema FROM PUBLIC") }
        }
        val cutover = custodyDirectory(rig).resolve("cutover")

        fun mode(value: String): () -> Unit = { Files.setPosixFilePermissions(cutover, PosixFilePermissions.fromString(value)) }
        return mode("rw-rw----") to mode("rw-r-----")
    }

    private fun owner(
        rig: PagesStoreRig,
        sql: String,
    ) = DriverManager.getConnection(MatrixWitnessDb.container.jdbcUrl, rig.fx.pgOwner, rig.fx.pgSecret).use { db ->
        db.createStatement().use { it.execute(sql) }
        Unit
    }

    private fun custodyDirectory(rig: PagesStoreRig): Path = rig.fx.historyDir.resolve("custody-v1")

    private fun PagesStoreRig.head() = fx.replayEntries().first().head

    /** Positions of the committed releases, newest first. */
    private fun PagesStoreRig.releases(): List<UUID> = fx.replayEntries().filter { it.kind == WitnessKind.RELEASE }.map(::positionOf)

    private companion object {
        const val DIGEST_LENGTH = 64
        const val JOIN_RESERVE_SETTLE = 3L
    }
}
