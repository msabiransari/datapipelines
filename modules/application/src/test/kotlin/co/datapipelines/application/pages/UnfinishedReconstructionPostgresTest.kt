package co.datapipelines.application.pages

import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.witness.WitnessRefusedException
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.UUID

/**
 * Section E.3 Test 4a: no report is recorded while a reconstruction is unfinished, wherever its barrier stands in the journal.
 * Behind an open barrier the directory reads the reconstruction's own hold generation and PostgreSQL still the earlier
 * hold's, so each backend is offered both and only the barrier can refuse the one it reads.
 */
class UnfinishedReconstructionPostgresTest {
    @TempDir
    lateinit var work: Path

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `an unfinished reconstruction refuses every report, also behind a later settlement`(backend: CustodyBackend) {
        CustodyWitnessRig(backend, work).use { rig ->
            val control = UUID.randomUUID()
            rig.held(control)
            rig.report(control)
            rig.reports() shouldBe 1

            val earlier = rig.held(UUID.randomUUID())
            val sibling = rig.scope(UUID.randomUUID())
            val joined = rig.runtime.join(rig.runtime.observe(sibling))
            val target = ParticipantMarkers(checkNotNull(joined.markers).metadata.copy(committedSequence = 1, epoch = 1), null)
            val pending = rig.runtime.reserve(joined, UUID.randomUUID(), target)

            val interrupted = IllegalStateException("custody stopped before it finished")
            shouldThrow<IllegalStateException> {
                rig.reconstruction.rebuild(rig.head(), 2L, "operator") {
                    refusesEveryReport(rig, earlier)
                    val receipt = WorkspaceReceipt(pending.operationId, target.metadata, OperationOutcome.COMMITTED)
                    val settled = rig.runtime.settle(rig.runtime.observe(sibling), receipt, target)
                    settled.pending.shouldBeNull()
                    refusesEveryReport(rig, earlier)
                    throw interrupted
                }
            } shouldBe interrupted
        }
    }

    private fun refusesEveryReport(
        rig: CustodyWitnessRig,
        earlier: WorkspacePrefix,
    ) {
        val open = rig.custody.observe(earlier.scope)
        open.holdGeneration shouldNotBe earlier.holdGeneration
        val request = CustodyWitnessRig.metadataReport(open)
        val before =
            request.copy(
                evidenceId = UUID.randomUUID(),
                holdGeneration = checkNotNull(earlier.holdGeneration),
                holdPosition = checkNotNull(earlier.position),
            )
        for (offered in listOf(request, before)) {
            shouldThrow<WitnessRefusedException> { rig.writer.recordReport(offered) }
            rig.reports() shouldBe 1
        }
    }
}
