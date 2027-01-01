package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.witness.RecordReportRequest
import co.datapipelines.pages.witness.ReportParticipant
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import java.nio.file.Path
import java.util.UUID

/** One enrolled installation with custody-v1 installed on the chosen backend, opened separately as custodian and runtime. */
internal class CustodyWitnessRig(
    backend: CustodyBackend,
    work: Path,
) : AutoCloseable {
    val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val witness =
        WitnessInstallation.of(backend, work, identity).also {
            it.provision(ENROLLMENT)
            it.installCustody()
        }
    val custody: WorkspaceAuthority = witness.custody
    val runtime: WorkspaceAuthority = witness.runtime
    val writer: WitnessCustodyWriter = witness.writer
    val port: WitnessReconciliationPort = witness.port
    val reconstruction: WitnessReconstruction = witness.reconstruction
    val pg: CustodyPostgres get() = (witness as PostgresInstallation).database

    fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    fun held(workspace: UUID): WorkspacePrefix = custody.close(custody.join(custody.observe(scope(workspace))))

    /** Records the custodian's report for the current hold of [workspace] at the selected head. */
    fun report(
        workspace: UUID,
        evidence: UUID = UUID.randomUUID(),
        manifest: String = "a".repeat(DIGEST_LENGTH),
    ): UUID = writer.recordReport(metadataReport(custody.observe(scope(workspace)), evidence, manifest))

    fun releases(): Int = witness.releases()

    fun reports(): Int = witness.reports()

    fun head(): WitnessHead = witness.head()

    override fun close() = witness.close()

    companion object {
        private const val DIGEST_LENGTH = 64
        private val ENROLLMENT = "enrolled".toByteArray()

        /** The report of a metadata-only workspace over its hold as observed now. */
        fun metadataReport(
            held: WorkspacePrefix,
            evidence: UUID = UUID.randomUUID(),
            manifest: String = "a".repeat(DIGEST_LENGTH),
        ) = RecordReportRequest(
            expectedHead = held.deployment,
            evidenceId = evidence,
            workspaceId = held.scope.workspaceId,
            holdGeneration = checkNotNull(held.holdGeneration),
            holdPosition = checkNotNull(held.position),
            markers = checkNotNull(held.markers),
            participants = listOf(ReportParticipant("metadata", null, 0L, activeAtHold = true)),
            manifestDigest = manifest,
        )
    }
}
