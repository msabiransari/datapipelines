package co.datapipelines.application.pages

import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.UUID

/** Which of the three admissions a held or damaged workspace meets on a serving peer (r3 H.2.2 d4 and d5(4)). */
class HeldSurvivorPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: EnrolledPeerRig
    private lateinit var peer: EnrolledPeerRig.Peer
    private lateinit var site: SiteHead

    @AfterEach
    fun cleanup() {
        if (::rig.isInitialized) rig.drop()
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d4 a held workspace refuses a ready pin and is released once from its consumed report`(backend: CustodyBackend) {
        val evidence = held(backend)
        peer.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        rig.witness.releases() shouldBe 0

        val released = reconcile(evidence)
        released.siteId shouldBe site.id
        rig.witness.releases() shouldBe 1
        rig.witness.port
            .operationView(evidence, null)
            ?.let { it.operationId to it.consumed } shouldBe (released.operationId to true)
        rig.prefix().state shouldBe WorkspacePrefix.State.READY
        peer.write("After the release")
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d4 an unsupported witness frame leaves the hold unavailable and unreleased`(backend: CustodyBackend) {
        val evidence = held(backend)
        rig.registerSettlement(rig.workspace("pinned"))
        val before = rig.evidence()

        refusal { reconcile(evidence, rig.fleet.journalOne) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refusal { reconcile(evidence, rig.fleet, rig.fleet.journalOne) } shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        rig.evidence() shouldBe before
        rig.witness.releases() shouldBe 0
        rig.witness.port.pendingOperation(evidence) shouldBe null

        reconcile(evidence).siteId shouldBe site.id
        rig.witness.releases() shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d4 the report of an earlier hold does not release the next one`(backend: CustodyBackend) {
        val stale = held(backend)
        reconcile(stale)
        rig.custody.close(rig.custody.observe(rig.scope()))
        val before = rig.evidence()

        refusal { reconcile(stale) } shouldBe PagesErrorCodes.PAGE_RECOVERY_HOLD
        rig.evidence() shouldBe before
        rig.witness.releases() shouldBe 1

        reconcile(report()).siteId shouldBe site.id
        rig.witness.releases() shouldBe 2
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d5-4 a marker that contradicts the witness holds its workspace and leaves the sibling serving`(backend: CustodyBackend) {
        enroll(backend)
        val sibling = rig.workspace("sibling")
        peer.write("Settled")
        peer.write("Settled", sibling)
        rig.owner.update(
            "UPDATE site_continuity SET metadata_epoch = metadata_epoch + 1 WHERE workspace_id = ?",
            rig.workspace,
        ) shouldBe 1
        val before = rig.evidence()

        peer.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        rig.evidence() shouldBe before
        rig.name() shouldBe "Settled"

        peer.admitted(sibling)
        peer.write("Still served", sibling)
        rig.name(sibling) shouldBe "Still served"
    }

    private fun enroll(backend: CustodyBackend) {
        rig = EnrolledPeerRig(root, backend).also { it.enroll() }
        rig.witness.installCustody()
        peer = rig.Peer("wide").also { it.start() }
    }

    /** A settled workspace with one site, held by the custodian with one recorded report. */
    private fun held(backend: CustodyBackend): UUID {
        enroll(backend)
        site = SiteCommands(peer.writer(), PagesWriterInventory.empty()).createDisabled(rig.workspace, "held-site")
        rig.custody.close(rig.custody.observe(rig.scope()))
        return report()
    }

    private fun report(): UUID = rig.witness.writer.recordReport(CustodyWitnessRig.metadataReport(rig.custody.observe(rig.scope())))

    /** The peer's own reconciliation; [port] narrows only the reconciliation port's admission. */
    private fun reconcile(
        evidence: UUID,
        fleet: PagesCapabilities = rig.fleet,
        port: PagesCapabilities = fleet,
    ): SiteReconciliation.Result =
        SiteReconciliation(
            peer.startup.continuity(fleet, rig.jdbc),
            rig.authority,
            rig.transactions,
            rig.jdbc,
            { ReconcileAuthority.Decision.ADMINISTRATOR },
            WitnessRecoveryEvidenceAdapter(admitted(port)),
            admitted(port),
        ).reconcile(site.id, site.revision, evidence)

    /**
     * The peer's admission in front of the custody port. The directory service refuses a serving account that owns the
     * custody files, and this process owns them, so that backend is entered behind its socket; `EnrolledRecoveryPeersTest`
     * and `EnrolledWitnessUpgradeTest` cross the socket between two accounts.
     */
    private fun admitted(port: PagesCapabilities): WitnessReconciliationPort =
        when (rig.witness) {
            is DirectoryInstallation -> AdmittedReconciliationPort(port, peer.startup::checkedAdmission, rig.witness.port)
            is PostgresInstallation -> peer.startup.reconciliationPort(port)
        }

    private fun refusal(command: () -> Unit): String = shouldThrow<DatapipelinesException> { command() }.code
}
