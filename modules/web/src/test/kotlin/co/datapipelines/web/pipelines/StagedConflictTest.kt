package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.templates.TemplateDraft
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.templates.TemplateImportService
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.UUID

/** #1291 R3-D7 - a family's conflict over a staged row names that row, whatever members the family's own conflict has. */
class StagedConflictTest {
    private fun over(details: Map<String, Any?>): Map<String, Any?> =
        StagedConflict
            .over(DatapipelinesException("x.version_conflict", "taken", details), HASH)
            .shouldBeInstanceOf<DatapipelinesException>()
            .also { it.code shouldBe "x.version_conflict" }
            .also { it.message shouldBe "taken" }
            .details

    @Test
    fun `a family that reports the target gets the staged hash, the released status and the visibility`() {
        over(mapOf("pipeline_version" to 1, "target_body_hash" to "", "target_status" to "ABSENT")) shouldContainExactly
            mapOf("pipeline_version" to 1, "target_body_hash" to HASH, "target_status" to "RELEASED", "target_visibility" to "staged")
    }

    @Test
    fun `a family that reports the current row gets the same three under its own names`() {
        over(mapOf("current_body_hash" to "", "current_status" to "UNKNOWN", "reason" to "version_taken")) shouldContainExactly
            mapOf(
                "current_body_hash" to HASH,
                "current_status" to "RELEASED",
                "reason" to "version_taken",
                "current_visibility" to "staged",
            )
    }

    @Test
    fun `a family without a hash member gets the visibility alone, and another exception passes through`() {
        over(mapOf("version" to 2)) shouldContainExactly mapOf("version" to 2, "target_visibility" to "staged")
        val other = IllegalStateException("not a refusal")
        StagedConflict.over(other, HASH) shouldBeSameInstanceAs other
    }

    /** A staged template has no runtime version row; the conflict used to answer `404 template.not_found` for it. */
    @Test
    fun `a template held only as staged conflicts with the staged row and is not reported absent`() {
        val templates = mockk<TemplateRepository>()
        every { templates.findVersionDetail(any(), any(), any()) } returns null
        val release = TemplateImportService.StepRelease("acme/lib", 1, "b".repeat(HASH.length), mockk<TemplateDraft>(), null)

        val family = TemplateImportService(templates, mockk(), mockk(), mockk()).stepConflict(UUID.randomUUID(), release)

        family.code shouldBe PipelineErrorCodes.Template.VERSION_CONFLICT
        val details = (StagedConflict.over(family, HASH) as DatapipelinesException).details
        details["target_body_hash"] shouldBe HASH
        details["target_status"] shouldBe "RELEASED"
        details["target_visibility"] shouldBe "staged"
    }

    private companion object {
        val HASH = "a".repeat(64)
    }
}
