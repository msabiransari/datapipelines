package co.datapipelines.parameters

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1135 A.1 (D1, D2, D5) and D3/D4's reading — the save-time rules of a picker that reads the end user, through the REAL
 * reader and validator over the fakes: a query binding `:end_user_id` saves and its trial run binds the STRING sample;
 * interpolating it, or testing it in a conditional, is refused; a parameter named `end_user_id` is refused at save,
 * import (the same validate), release and restore.
 */
class SetEndUserSaveTimeTest {
    private val workspace = UUID.fromString("defa0000-0000-0000-0000-000000000001")
    private val kids = TemplateRef("acme/school/my_children.sql", 1)
    private val templates = FakeTemplates().also { it[kids] = FakeTemplate(binds = listOf("end_user_id")) }
    private val probe = RecordingProbe()

    private fun validator() = ParameterSetValidator(ParametersConfig(), templates, templates, FakeDatasources(), probe)

    private fun document(vararg parameters: String): ParameterSetDocument =
        ParameterSetReader().readOrThrow(ParameterSetFixtures.tree(ParameterSetFixtures.setJson(*parameters)))

    private fun failures(document: ParameterSetDocument): List<ValidationFailure> =
        validator()
            .validate(workspace, document)
            .shouldBeInstanceOf<ParameterSetValidation.Invalid>()
            .result.failures

    private fun picker(name: String = "child") =
        """{ "name": "$name", "label": "Child", "type": "STRING", "kind": "SELECT",
             "source": { "template": { "id": "${kids.id}", "version": ${kids.version} }, "datasource": "warehouse" } }"""

    private fun input(name: String) = """{ "name": "$name", "label": "L", "type": "STRING", "kind": "INPUT" }"""

    private fun sourcedInput() =
        """{ "name": "nickname", "label": "Nickname", "type": "STRING", "kind": "INPUT",
             "source": { "template": { "id": "${kids.id}", "version": ${kids.version} }, "datasource": "warehouse" } }"""

    @Test
    fun `a picker whose query binds end_user_id saves, and its trial run binds the STRING sample - never the render context`() {
        probe[kids.id] = ProbeScript.rows(listOf("k1", "Kid", true))
        validator().validate(workspace, document(picker())).shouldBeInstanceOf<ParameterSetValidation.Valid>()
        val statement = probe.probes.single()
        statement.binds[SetEndUser.NAME] shouldBe "sample"
        (SetEndUser.NAME in probe.renders.single().context) shouldBe false
    }

    @Test
    fun `an INPUT whose sourced initial value binds end_user_id is admitted by the same rule, and its set reads the end user`() {
        // The brief's NOT-list: "if the same rule admits it for free, say so and test it" — PinRules and the reading judge
        // every template-backed source, an INPUT's included; nothing was added for it.
        probe[kids.id] =
            ProbeScript(
                render = SelectorRender.Rendered("SELECT nickname AS value FROM kids WHERE parent_id = :end_user_id"),
                outcome = SelectorProbeOutcome.Probed(listOf(ColumnSchema("value", LogicalType.STRING)), listOf(listOf("Kid"))),
            )
        val document = document(sourcedInput())
        validator().validate(workspace, document).shouldBeInstanceOf<ParameterSetValidation.Valid>()
        probe.probes.single().binds[SetEndUser.NAME] shouldBe "sample"
        EndUserReadings(templates).of(workspace, document.body) shouldBe EndUserReading.READS
    }

    @Test
    fun `interpolating end_user_id, or testing it in a conditional, is the existing interpolation refusal`() {
        templates[kids] = FakeTemplate(binds = listOf("end_user_id"), interpolates = listOf("end_user_id"))
        failures(document(picker())).single().code shouldBe PipelineErrorCodes.Template.PARAMETER_INTERPOLATED
        templates[kids] = FakeTemplate(binds = listOf("end_user_id"), guards = listOf("end_user_id"))
        failures(document(picker())).single().code shouldBe PipelineErrorCodes.Template.PARAMETER_INTERPOLATED
    }

    /**
     * #1135 r3 F2 — the rule over the pinned closure: a library the selector imports that tests or interpolates the name
     * is refused at save (and the REST/MCP validate, the same call) and at release's and import's recheck, whatever the
     * sample would render. The reviewed tip scanned the root only, so each library case saved.
     */
    @Test
    fun `a library of the closure testing or interpolating end_user_id is refused at save and at the release and import recheck`() {
        // The two uses are told apart by the real scan (ClosureInterpolationScanTest); here, the rule's reach.
        templates[kids] = FakeTemplate(binds = listOf("end_user_id"), inLibraries = listOf("end_user_id"))
        val refused = failures(document(picker())).single()
        refused.code shouldBe PipelineErrorCodes.Template.PARAMETER_INTERPOLATED
        refused.path shouldBe "parameters[0].source.template"
        refused.message shouldContain "the end user's id is a VALUE"
        validator().revalidateSources(workspace, document(picker()).body).failures.map { it.code } shouldBe
            listOf(PipelineErrorCodes.Template.PARAMETER_INTERPOLATED)
        withClue("refused before any trial statement") { probe.probes.size shouldBe 0 }
    }

    @Test
    fun `a library that only binds end_user_id is the legal indirect reader - it saves and its trial binds the STRING sample`() {
        templates[kids] = FakeTemplate(binds = listOf("end_user_id"))
        probe[kids.id] = ProbeScript.rows(listOf("k1", "Kid", true))
        validator().validate(workspace, document(picker())).shouldBeInstanceOf<ParameterSetValidation.Valid>()
        probe.probes.single().binds[SetEndUser.NAME] shouldBe "sample"
    }

    @Test
    fun `a parameter named end_user_id is refused at save with name_reserved and a message that says why`() {
        val refused = failures(document(input("end_user_id"))).single()
        refused.code shouldBe ParameterErrorCodes.NAME_RESERVED
        refused.path shouldBe "parameters[0].name"
        refused.details["reason"] shouldBe SetEndUser.REASON_RESERVED
        refused.message shouldContain "end user's id"
        // Only the exact name: a near name is an ordinary parameter.
        validator().validate(workspace, document(input("end_user"))).shouldBeInstanceOf<ParameterSetValidation.Valid>()
    }

    @Test
    fun `a stored body carrying the reserved name is refused at release's and import's recheck and at restore`() {
        val body = document(input("region"), input("end_user_id")).body
        validator().revalidateSources(workspace, body).failures.map { it.code to it.path } shouldBe
            listOf(ParameterErrorCodes.NAME_RESERVED to "parameters[1].name")
        validator()
            .validateRestorePins(workspace, body)
            .result.failures
            .map { it.code to it.path } shouldBe
            listOf(ParameterErrorCodes.NAME_RESERVED to "parameters[1].name")
        // An unaffected body passes both.
        val clean = document(input("region")).body
        validator().revalidateSources(workspace, clean).failures.shouldBeEmpty()
        validator()
            .validateRestorePins(workspace, clean)
            .result.failures
            .shouldBeEmpty()
    }

    @Test
    fun `the reading - a reader, a non-reader, an undecided pin, and a stored parameter of the reserved name`() {
        val readings = EndUserReadings(templates)
        readings.of(workspace, document(picker()).body) shouldBe EndUserReading.READS
        readings.of(workspace, document(input("region")).body) shouldBe EndUserReading.DOES_NOT_READ
        templates[kids] = FakeTemplate(binds = listOf("country"))
        readings.of(workspace, document(picker()).body) shouldBe EndUserReading.DOES_NOT_READ
        templates[kids] = FakeTemplate(reading = BindReading.UNDECIDED)
        readings.of(workspace, document(picker()).body) shouldBe EndUserReading.UNDECIDED
        readings.of(workspace, document(input("end_user_id")).body) shouldBe EndUserReading.UNDECIDED
    }

    @Test
    fun `D4 - a set evaluated alone that reads the end user, or cannot be decided, is refused 409 with its reason`() {
        val readings = EndUserReadings(templates)
        val reader = version(document(picker()).body)
        shouldThrow<DatapipelinesException> { readings.refuseEvaluatedAlone(workspace, reader) }.let {
            it.code shouldBe ParameterErrorCodes.EVALUATE_END_USER_REQUIRED
            it.details["reason"] shouldBe SetEndUser.REASON_READS
            it.message shouldBe SetEndUser.EVALUATED_THROUGH_A_DASHBOARD
        }
        templates[kids] = FakeTemplate(reading = BindReading.UNDECIDED)
        shouldThrow<DatapipelinesException> { readings.refuseEvaluatedAlone(workspace, reader) }.details["reason"] shouldBe
            SetEndUser.REASON_UNDECIDED
        readings.refuseEvaluatedAlone(workspace, version(document(input("region")).body))
    }

    @Test
    fun `the end user's id never prints`() {
        EndUserBind("alice-42").toString() shouldBe "EndUserBind(redacted)"
    }

    private fun version(body: ParameterSetBody): ParameterSetVersion {
        val id = UUID.randomUUID()
        val actor = UUID.randomUUID()
        return ParameterSetVersion(
            ParameterSetRecord(id, workspace, "acme/school/children", "Children", "", 1, Instant.EPOCH, Instant.EPOCH, actor),
            ParameterSetVersionDetail(id, 1, co.datapipelines.pipeline.PipelineVersionStatus.RELEASED, "h", Instant.EPOCH, actor),
            body,
        )
    }
}
