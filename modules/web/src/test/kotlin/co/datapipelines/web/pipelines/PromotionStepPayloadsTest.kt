package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.ContractColumn
import co.datapipelines.templates.ScriptContract
import co.datapipelines.templates.ScriptInput
import co.datapipelines.templates.ScriptMode
import co.datapipelines.templates.ScriptOutput
import co.datapipelines.templates.Template
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.LogicalType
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
            BuiltInPromotableFamilies.readOnlyRegistry(pipelines, templates, mockk(), mockk(), mockk(), mockk()),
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

        val recordedEntry = payloads.stepEntryOf(workspace, FamilyKey.PIPELINE, release(recorded, 3), 1)
        val bareEntry = payloads.stepEntryOf(workspace, FamilyKey.PIPELINE, release(bare, 1), 1)

        recordedEntry.version shouldBe 3
        recordedEntry.bodyHash shouldBe "hash-3"
        recordedEntry.payload["caller_output"][0]["name"].asText() shouldBe "month"
        recordedEntry.payload["caller_output"][0]["type"].asText() shouldBe "DATE"
        bareEntry.version shouldBe 1
        bareEntry.payload.has("caller_output") shouldBe false
    }

    /**
     * 7b §A.3(4) (r8 D45, base line 27): a script template's entry is built field by field, so its contract, invariants
     * and tests ride only because the builder sets them — and the receiver's hash guard recomputes over them.
     */
    @Test
    fun `a script template's entry carries its contract, invariants and tests`() {
        val contract =
            ScriptContract(
                mode = ScriptMode.ROW,
                inputs = mapOf("orders" to ScriptInput.Table(listOf(ContractColumn("order_id", LogicalType.INTEGER)))),
                output = ScriptOutput.Table(listOf(ContractColumn("order_id", LogicalType.INTEGER))),
            )
        every { templates.findVersion(workspace, "acme/xform.jsonata", 1) } returns
            Template(
                id = "acme/xform.jsonata",
                version = 1,
                dialect = null,
                displayName = "Xform",
                description = "",
                body = "rows",
                createdAt = EPOCH,
                createdBy = UUID.randomUUID(),
                bodyHash = "hash-xform",
                type = TemplateType.JSONATA,
                engine = Template.NONE_ENGINE,
                contract = contract,
                invariants = emptyList(),
                tests = emptyList(),
            )

        every { templates.computeBodyHash(any(), any(), any(), any(), any(), any(), any(), any()) } returns "hash-xform"

        val entry =
            payloads
                .stepEntryOf(
                    workspace,
                    FamilyKey.TEMPLATE,
                    PlannedRelease("acme/xform.jsonata", 1, "hash-xform", "acme/xform.jsonata", emptyList()),
                    1,
                ).payload

        entry["type"].asText() shouldBe "jsonata"
        entry["engine"].asText() shouldBe "none"
        entry.has("contract") shouldBe true
        entry["contract"]["mode"].asText() shouldBe "row"
        entry["contract"]["inputs"]["orders"]["kind"].asText() shouldBe "table"
        entry["invariants"].isArray shouldBe true
        entry["tests"].isArray shouldBe true
    }

    private fun stubPipeline(
        id: UUID,
        version: Int,
        callerOutput: String?,
    ) {
        every { pipelines.findByIdAnyStatus(workspace, id) } returns
            PipelineRecord(
                id = id,
                name = "acme/p$version",
                displayName = "P$version",
                description = "",
                ownerId = UUID.randomUUID(),
                currentVersion = version,
                createdAt = EPOCH,
                updatedAt = EPOCH,
            )
        every { pipelines.computeBodyHash(match { it.contains("p$version") }) } returns "hash-$version"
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
