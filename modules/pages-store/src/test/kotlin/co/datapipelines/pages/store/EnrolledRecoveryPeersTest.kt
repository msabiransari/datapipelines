package co.datapipelines.pages.store

import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.application.pages.SiteReconciliation
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowAny
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import java.util.UUID

/** Section E.3 Tests 2 and 5 (`D1b`, `D1c`): the application's own assembly over a witness that another account serves. */
class EnrolledRecoveryPeersTest {
    @TempDir
    lateinit var root: Path

    @ParameterizedTest(name = "{0}")
    @EnumSource(MatrixWitnessBackend::class)
    fun `a second enrolled peer finishes what the first one began with an installed report`(backend: MatrixWitnessBackend) {
        RecoveryRig(backend, RecoveryArchive.DIRECTORY, root).use { recovery ->
            val evidence = recovered(recovery)
            val fx = recovery.rig.fx
            servedByAnotherAccount(fx) {
                val first = EnrolledPeer(recovery, fx.peer1)
                val second = EnrolledPeer(recovery, fx.peer2)
                val head = first.observe().deployment

                shouldThrowAny { first.reconcile(evidence, StoppedBeforeRelease(first.port)) }
                val operation = second.port.pendingOperation(evidence).shouldNotBeNull()
                val consumed = second.port.operationView(evidenceId = evidence).shouldNotBeNull()
                consumed.consumed shouldBe true
                consumed.releasedAtSequence.shouldBeNull()
                second.observe().also { it.state shouldBe WorkspacePrefix.State.HELD }.deployment shouldBe head
                fx.releases() shouldBe emptyList()

                second.reconcile(evidence, second.port).operationId shouldBe operation
                fx.releases() shouldBe listOf(evidence)
                first.port.operationView(operationId = operation).shouldNotBeNull().releasedAtSequence shouldBe head.sequence + 1
                first.observe().state shouldBe WorkspacePrefix.State.READY
                shouldThrowAny { first.reconcile(evidence, first.port) }
                fx.releases() shouldBe listOf(evidence)
            }
        }
    }

    @Test
    fun `D1b and D1c only the serving account may speak, never write, and never release through the ordinary path`() {
        PagesStoreRig(MatrixWitnessBackend.DIRECTORY, root).use { rig ->
            rig.enroll()
            WitnessedWorkspace(rig).open()
            val fx = rig.fx
            val scope = ContinuityScope(fx.installation, rig.workspace)
            val held = fx.custodyAuthority().let { it.close(it.observe(scope)) }
            fx.stopDirectoryWriter()
            WitnessServiceHost(fx.historyDir, fx.identity).use { host ->
                host.readAs(host.servingAccount).exitCode shouldBe 0
                host.readAs(host.strangerInGroup).exitCode shouldNotBe 0
                host.readAs(host.stranger).exitCode shouldNotBe 0
                refusesDirectWrites(fx)
                refusesOrdinaryRelease(fx, held)
            }
        }
    }

    /** This process is the serving account. The files are readable to it and nothing below them is writable. */
    private fun refusesDirectWrites(fx: OperatorMatrixFixture) {
        val before = fx.replayEntries().first().head
        val custody = fx.historyDir.resolve("custody-v1")
        DirectoryCustodyExtension(fx.historyDir, fx.identity).readCutover().sequence shouldBe 0L
        val writes =
            mapOf<String, () -> Unit>(
                "custody record" to { Files.writeString(custody.resolve("cutover"), "{}") },
                "new custody file" to { Files.createFile(custody.resolve("extra")) },
                "selected head" to { Files.writeString(fx.historyDir.resolve("head"), before.digest) },
                "new journal file" to { Files.createFile(fx.historyDir.resolve("a".repeat(64))) },
                "writer lock" to { FileChannel.open(fx.historyDir.resolve("writer.lock"), WRITE).close() },
                "service socket" to { Files.delete(fx.historyDir.resolve("ordinary.sock")) },
                "custodian call" to { DirectoryCustodyExtension(fx.historyDir, fx.identity).writeCutoverOnce(before) },
            )
        writes.forEach { (name, write) -> withClue(name) { shouldThrow<AccessDeniedException> { write() } } }
        fx.replayEntries().first().head shouldBe before
    }

    private fun refusesOrdinaryRelease(
        fx: OperatorMatrixFixture,
        held: WorkspacePrefix,
    ) {
        val peer = BaseDirectoryPeer(fx.location as WitnessLocation.Directory, fx.identity)
        val release = held.proposedReleasePayload(UUID.randomUUID())
        shouldThrowAny { peer.append(held.deployment, held.deployment.fence, WitnessKind.RELEASE, release) }
        peer.replay { } shouldBe held.deployment
        fx.releases() shouldBe emptyList()
        val joined = peer.authority.join(peer.authority.observe(ContinuityScope(fx.installation, UUID.randomUUID())))
        joined.deployment.sequence shouldBe held.deployment.sequence + 1
    }

    /** A workspace lost and restored, with the report that the installed command recorded for it. */
    private fun recovered(recovery: RecoveryRig): UUID {
        recovery.enroll()
        recovery.workspace.open()
        succeed(recovery.backup("base"))
        succeed(recovery.hold())
        recovery.restore("base")
        val reply = succeed(recovery.evidence("base"))
        recovery.rig.fx.publishPeerReceipts(recovery.rig.fx.currentPin(), epoch = 1L)
        return UUID.fromString(PagesStoreRig.document(reply)["evidence_id"] as String)
    }

    private fun succeed(result: CliResult): CliResult {
        withClue(result.stderr) { result.exitCode shouldBe 0 }
        return result
    }

    private fun servedByAnotherAccount(
        fx: OperatorMatrixFixture,
        block: () -> Unit,
    ) {
        if (fx.backend == MatrixWitnessBackend.POSTGRES) return block()
        fx.stopDirectoryWriter()
        WitnessServiceHost(fx.historyDir, fx.identity).use { block() }
    }

    private fun OperatorMatrixFixture.releases(): List<UUID> =
        replayEntries().filter { it.kind == WitnessKind.RELEASE }.map(::positionOf)

    /** The first application stops after its consume and before its release. */
    private class StoppedBeforeRelease(
        port: WitnessReconciliationPort,
    ) : WitnessReconciliationPort by port {
        override fun reconciledRelease(
            evidenceId: UUID,
            operationId: UUID,
            proposedPayload: ByteArray,
        ): WitnessHead = error("The application stopped here")
    }
}

/** One application instance, assembled by the production startup from its own registry copy and mounted credentials. */
private class EnrolledPeer(
    recovery: RecoveryRig,
    registry: Path,
) {
    private val rig = recovery.rig
    private val fx = rig.fx
    private val site = recovery.workspace.design.site
    private val fleet = PagesCapabilities.decode(Files.readAllBytes(fx.fleetFile))
    private val source =
        DriverManagerDataSource(
            "jdbc:postgresql://${SwitchableEndpoint.HOST}:${rig.metadataEndpoint.port}/${MatrixMetadataDb.container.databaseName}",
            MatrixMetadataDb.RUNTIME,
            "dp",
        )
    private val jdbc = JdbcTemplate(source)
    private val startup = startup(registry)
    private val continuity = startup.continuity(fleet, jdbc)
    val port: WitnessReconciliationPort = startup.reconciliationPort(fleet)

    fun observe(): WorkspacePrefix = continuity.observe(ContinuityScope(fx.installation, rig.workspace))

    fun reconcile(
        evidence: UUID,
        port: WitnessReconciliationPort,
    ): SiteReconciliation.Result =
        SiteReconciliation(
            continuity = continuity,
            witness = startup.authority(),
            transaction = TransactionTemplate(DataSourceTransactionManager(source)),
            jdbc = jdbc,
            authority = { ReconcileAuthority.Decision.ADMINISTRATOR },
            evidence = startup.recoveryEvidence(fleet),
            reconciliationPort = port,
        ).reconcile(site, 1L, evidence)

    private fun startup(registry: Path): EnrolledStartup {
        if (fx.backend == MatrixWitnessBackend.DIRECTORY) {
            return EnrolledStartup(fx.installation, WitnessTarget(fx.location, null), registry)
        }
        val mount = Files.createDirectories(registry.resolveSibling("witness"))
        Files.write(mount.resolve("runtime"), WitnessCoordinates.encode(mapOf("username" to fx.pgRuntime, "password" to fx.pgSecret)))
        Files.copy(MatrixWitnessDb.caCert, mount.resolve("root.crt"))
        return EnrolledStartup(fx.installation, WitnessTarget(fx.location, "runtime"), registry, mount)
    }
}
