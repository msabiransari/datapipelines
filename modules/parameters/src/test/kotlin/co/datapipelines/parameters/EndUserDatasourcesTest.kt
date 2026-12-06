package co.datapipelines.parameters

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationFailure
import co.datapipelines.typesystem.Dialect
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1135 r5 F3 — the owner's ruling of 2026-12-06 (option 2): a picker whose query reads the end user's id is unsupported
 * on every H2 datasource, per template-backed source, over its exact closure and its own datasource. These cases drive the
 * REAL validator over the fakes: the save (and the REST/MCP validate, the same call, including the same-body write's
 * `dryRun = false`), release's and import's recheck, and restore — each refuses with `parameter.validation.end_user_unsupported`
 * at the source's datasource field BEFORE any trial statement, and each lets a PostgreSQL reader and an H2 non-reader through.
 */
class EndUserDatasourcesTest {
    private val workspace = UUID.fromString("defa0000-0000-0000-0000-000000001135")

    /** The H2 reader, the H2 non-reader, and the same reader written for PostgreSQL (a template names its dialect). */
    private val kids = TemplateRef("acme/school/my_children.sql", 1)
    private val plain = TemplateRef("acme/school/classes.sql", 2)
    private val pgKids = TemplateRef("acme/school/my_children_pg.sql", 1)
    private val templates =
        FakeTemplates().also {
            it[kids] = FakeTemplate(dialect = Dialect.H2, binds = listOf(SetEndUser.NAME))
            it[plain] = FakeTemplate(dialect = Dialect.H2, binds = emptyList())
            it[pgKids] = FakeTemplate(binds = listOf(SetEndUser.NAME))
        }
    private val probe = RecordingProbe()
    private val datasources = FakeDatasources(mapOf(WAREHOUSE to Dialect.POSTGRES, H2 to Dialect.H2))

    private fun validator() = ParameterSetValidator(ParametersConfig(), templates, templates, datasources, probe)

    private fun body(vararg parameters: String): ParameterSetBody =
        ParameterSetReader().readOrThrow(ParameterSetFixtures.tree(ParameterSetFixtures.setJson(*parameters))).body

    private fun document(vararg parameters: String): ParameterSetDocument =
        ParameterSetReader().readOrThrow(ParameterSetFixtures.tree(ParameterSetFixtures.setJson(*parameters)))

    private fun picker(
        name: String,
        ref: TemplateRef,
        datasource: String,
    ) = """{ "name": "$name", "label": "L", "type": "STRING", "kind": "SELECT",
             "source": { "template": { "id": "${ref.id}", "version": ${ref.version} }, "datasource": "$datasource" } }"""

    private fun refusals(validation: ParameterSetValidation): List<ValidationFailure> =
        validation.shouldBeInstanceOf<ParameterSetValidation.Invalid>().result.failures

    @Test
    fun `an H2 picker that binds end_user_id is refused at save with the owner's sentence, before any trial statement`() {
        listOf(true, false).forEach { dryRun ->
            val refused = refusals(validator().validate(workspace, document(picker("child", kids, H2)), dryRun)).single()
            withClue("dryRun=$dryRun") {
                refused.code shouldBe ParameterErrorCodes.END_USER_UNSUPPORTED
                refused.path shouldBe "parameters[0].source.datasource"
                refused.message shouldBe EndUserDatasources.MESSAGE_READS
                refused.message shouldBe
                    "This picker reads the end user's id. H2 does not support that. Use a supported datasource for this picker."
                refused.details shouldBe
                    mapOf(
                        "parameter" to "child",
                        "datasource" to H2,
                        "dialect" to Dialect.H2.wire,
                        "template_id" to kids.id,
                        "template_version" to kids.version,
                        "reason" to EndUserDatasources.REASON_READS,
                    )
            }
        }
        withClue("no trial statement and no render reached the customer datasource") {
            probe.probes.shouldBeEmpty()
            probe.renders.shouldBeEmpty()
        }
    }

    @Test
    fun `an H2 picker whose reading is undecided is refused with its own reason`() {
        templates[kids] = FakeTemplate(dialect = Dialect.H2, reading = BindReading.UNDECIDED)
        val refused = refusals(validator().validate(workspace, document(picker("child", kids, H2)))).single()
        refused.code shouldBe ParameterErrorCodes.END_USER_UNSUPPORTED
        refused.details["reason"] shouldBe EndUserDatasources.REASON_UNDECIDED
        refused.message shouldBe EndUserDatasources.MESSAGE_UNDECIDED
        probe.probes.shouldBeEmpty()
    }

    @Test
    fun `the same reader on PostgreSQL saves, an ordinary H2 picker saves, and a constants select needs no reading`() {
        probe[pgKids.id] = ProbeScript.rows(listOf("k1", "Kid", true))
        probe[plain.id] = ProbeScript.rows(listOf("c1", "Class", true))
        validator()
            .validate(
                workspace,
                document(picker("child", pgKids, WAREHOUSE), picker("klass", plain, H2), ParameterSetFixtures.countryJson()),
            ).shouldBeInstanceOf<ParameterSetValidation.Valid>()
        withClue("both template pickers ran their trial: the rule refused nothing") { probe.probes.size shouldBe 2 }
    }

    @Test
    fun `one refused source among siblings names only itself, and a PostgreSQL reader sibling does not taint an H2 non-reader`() {
        val failures =
            refusals(
                validator().validate(
                    workspace,
                    document(picker("klass", plain, H2), picker("child", kids, H2), picker("pg", pgKids, WAREHOUSE)),
                ),
            )
        failures.map { it.code to it.path } shouldBe listOf(ParameterErrorCodes.END_USER_UNSUPPORTED to "parameters[1].source.datasource")
    }

    @Test
    fun `release's and import's recheck and restore refuse a stored H2 reader - and pass a supported body`() {
        val stored = body(picker("child", kids, H2))
        validator().revalidateSources(workspace, stored).failures.map { it.code to it.path } shouldBe
            listOf(ParameterErrorCodes.END_USER_UNSUPPORTED to "parameters[0].source.datasource")
        validator()
            .validateRestorePins(workspace, stored)
            .result.failures
            .map { it.code to it.path } shouldBe
            listOf(ParameterErrorCodes.END_USER_UNSUPPORTED to "parameters[0].source.datasource")
        probe.probes.shouldBeEmpty()

        val supported = body(picker("child", pgKids, WAREHOUSE), picker("klass", plain, H2))
        validator()
            .validateRestorePins(workspace, supported)
            .result.failures
            .shouldBeEmpty()
    }

    @Test
    fun `the rule over a body alone - unsupported lists exactly the refused sources, refusals carries them as failures`() {
        val mixed =
            body(picker("klass", plain, H2), picker("child", kids, H2), picker("pg", pgKids, WAREHOUSE), picker("ghost", kids, "missing"))
        val reading = { ref: TemplateRef -> templates.bindReading(workspace, ref, SetEndUser.NAME) }
        EndUserDatasources.unsupported(workspace, mixed, datasources, reading) shouldBe
            listOf(UnsupportedPicker(1, "child", H2, Dialect.H2, kids, EndUserDatasources.REASON_READS))
        EndUserDatasources
            .refusals(workspace, mixed, datasources, reading)
            .failures
            .single()
            .path shouldBe "parameters[1].source.datasource"
        EndUserDatasources.refusals(workspace, body(picker("klass", plain, H2)), datasources, reading).failures.shouldBeEmpty()
    }

    @Test
    fun `refusal asks the reading only for an unsupported dialect`() {
        var asked = 0
        Dialect.entries.filter { it !in EndUserDatasources.UNSUPPORTED }.forEach { dialect ->
            EndUserDatasources.refusal(dialect) { BindReading.BINDS.also { asked++ } } shouldBe null
        }
        asked shouldBe 0
        EndUserDatasources.refusal(Dialect.H2) { BindReading.BINDS } shouldBe EndUserDatasources.REASON_READS
        EndUserDatasources.refusal(Dialect.H2) { BindReading.UNDECIDED } shouldBe EndUserDatasources.REASON_UNDECIDED
        EndUserDatasources.refusal(Dialect.H2) { BindReading.DOES_NOT_BIND } shouldBe null
    }

    private companion object {
        const val WAREHOUSE = "warehouse"
        const val H2 = "h2_school"
    }
}
