package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.web.parameters.ParameterSetPromotion
import co.datapipelines.web.visualizations.DashboardPromotion
import co.datapipelines.web.visualizations.VisualizationPromotion
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * [PromotionStepPayloads] — the members a step entry carries, read from the stored rows (#523 §C; restored from the
 * base sender's cases by r8 D45). The repositories are strict mocks with exactly the reads the builder makes.
 */
class PromotionStepPayloadsTest {
    private val workspace = UUID.randomUUID()
    private val pipelines = mockk<PipelineRepository>()
    private val templates = mockk<TemplateRepository>()
    private val payloads =
        PromotionStepPayloads(
            pipelines,
            templates,
            mockk<ParameterSetPromotion>(),
            mockk<VisualizationPromotion>(),
            mockk<DashboardPromotion>(),
        )

    /**
     * #328 F (D5) — `caller_output` rides beside `version` and `body_hash` only for a version that HAS a record, verbatim
     * from the stored row; a version without one carries no member at all (base line 24's bare half).
     */
    @Test
    fun `a pipeline entry carries caller_output only when recorded - verbatim, and absent for a bare release`() {
        val recorded = UUID.randomUUID()
        val bare = UUID.randomUUID()
        stubPipeline(recorded, 3, callerOutput = """[{"name":"month","type":"DATE","nullable":false}]""")
        stubPipeline(bare, 1, callerOutput = null)

        val recordedEntry = payloads.entryOf(workspace, FamilyKey.PIPELINE, release(recorded, 3))
        val bareEntry = payloads.entryOf(workspace, FamilyKey.PIPELINE, release(bare, 1))

        recordedEntry["version"].asInt() shouldBe 3
        recordedEntry["body_hash"].asText() shouldBe "hash-3"
        recordedEntry["caller_output"][0]["name"].asText() shouldBe "month"
        recordedEntry["caller_output"][0]["type"].asText() shouldBe "DATE"
        bareEntry["version"].asInt() shouldBe 1
        bareEntry.has("caller_output") shouldBe false
    }

    private fun stubPipeline(
        id: UUID,
        version: Int,
        callerOutput: String?,
    ) {
        every { pipelines.findVersionDetail(workspace, id, version) } returns
            PipelineVersionDetail(
                pipelineId = id,
                version = version,
                status = PipelineVersionStatus.RELEASED,
                bodyHash = "hash-$version",
                createdAt = EPOCH,
                createdBy = UUID.randomUUID(),
                callerOutputJson = callerOutput,
            )
        every { pipelines.findVersionBody(workspace, id, version) } returns """{"name":"acme/p$version","nodes":[]}"""
        every { pipelines.releasedAtFor(workspace, listOf(id to version)) } returns mapOf((id to version) to EPOCH)
    }

    private fun release(
        id: UUID,
        version: Int,
    ) = PlannedRelease(id.toString(), version, "hash-$version", "acme/p$version", emptyList())

    private companion object {
        val EPOCH: Instant = Instant.EPOCH
    }
}
