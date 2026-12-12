package co.datapipelines.pipeline

import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1245 — pipeline-contract §7.2's precedence, asked of EVERY typed reader through the one validator: a calculator input
 * (§12.10), a SCRIPT value input (§12.13), a composition argument (§12.9) and the dry render's sample Context (§12.6).
 *
 * Each case supplies `org_region` a different way — a deployment's own org key (none of the shipped names), a parameter
 * of the same spelling, a node that writes it — and the readers must agree on what they read. The synthetic key is the
 * point: a rule that consults the build's recognized names instead of THIS deployment's keys passes on every shipped one.
 */
class ContextProvidersTest {
    private val workspaceId = UUID.randomUUID()

    /** This deployment's own org tier: the shipped keys and one synthetic one. */
    private val regional = OrgContext.ofValues(OrgContext.DEFAULTS.values + (KEY to "EU"))

    // ------------------------------------------------------------------ the org tier

    @Test
    fun `an org key only this deployment defines is STRING to every reader`() {
        Reader.entries.forEach { reader ->
            withClue("$reader, a STRING target") { codes(reader, LogicalType.STRING) shouldContainExactly emptyList() }
            withClue("$reader, a DATE target") { codes(reader, LogicalType.DATE) shouldContainExactly listOf(reader.mismatch) }
        }
    }

    @Test
    fun `the same body is refused by every reader where the deployment does not define the key`() {
        Reader.entries.forEach { reader ->
            withClue("$reader") {
                codes(reader, LogicalType.STRING, org = OrgContext.DEFAULTS) shouldContainExactly listOf(reader.unknown)
            }
        }
    }

    // ------------------------------------------------------------------ the parameter tier

    @Test
    fun `a declared parameter shadows the org key, and its type is the one read`() {
        val asInteger = mapOf(KEY to Parameter(LogicalType.INTEGER, required = true))
        val asString = mapOf(KEY to Parameter(LogicalType.STRING, required = true))
        Reader.entries.forEach { reader ->
            withClue("$reader, INTEGER parameter, INTEGER target") {
                codes(reader, LogicalType.INTEGER, parameters = asInteger).shouldBeEmpty()
            }
            withClue("$reader, INTEGER parameter, STRING target") {
                codes(reader, LogicalType.STRING, parameters = asInteger) shouldContainExactly listOf(reader.mismatch)
            }
            withClue("$reader, STRING parameter, STRING target") {
                codes(reader, LogicalType.STRING, parameters = asString).shouldBeEmpty()
            }
            withClue("$reader, STRING parameter, INTEGER target") {
                codes(reader, LogicalType.INTEGER, parameters = asString) shouldContainExactly listOf(reader.mismatch)
            }
        }
    }

    @Test
    fun `a declared parameter shadows a platform key the same way`() {
        val asString = mapOf(ContextKeys.CURRENT_DATE to Parameter(LogicalType.STRING, required = true))
        Reader.entries.forEach { reader ->
            withClue("$reader, undeclared") { codes(reader, LogicalType.DATE, key = ContextKeys.CURRENT_DATE).shouldBeEmpty() }
            withClue("$reader, declared STRING") {
                codes(reader, LogicalType.DATE, key = ContextKeys.CURRENT_DATE, parameters = asString) shouldContainExactly
                    listOf(reader.mismatch)
            }
        }
    }

    // ------------------------------------------------------------------ the writer tier

    @Test
    fun `an ordered calculator writer shadows the org key, and its type is the one read`() {
        val writer = calculatorWriter()
        Reader.entries.forEach { reader ->
            withClue("$reader, INTEGER target") {
                codes(reader, LogicalType.INTEGER, writer = writer, ordered = true).shouldBeEmpty()
            }
            withClue("$reader, STRING target") {
                codes(reader, LogicalType.STRING, writer = writer, ordered = true) shouldContainExactly listOf(reader.mismatch)
            }
        }
    }

    @Test
    fun `an ordered script writer shadows the org key, and its contract's type is the one read`() {
        val writer = scriptWriter()
        Reader.entries.forEach { reader ->
            withClue("$reader, INTEGER target") {
                codes(reader, LogicalType.INTEGER, writer = writer, ordered = true).shouldBeEmpty()
            }
            withClue("$reader, STRING target") {
                codes(reader, LogicalType.STRING, writer = writer, ordered = true) shouldContainExactly listOf(reader.mismatch)
            }
        }
    }

    @Test
    fun `recognized locale and currency names keep an ordered writer's type`() {
        val configured = OrgContext.of("Dollar", "$", "01-01", "monday", "Asia/Dubai", locale = "ar-AE", currencyCode = "AED")

        listOf(OrgContext.LOCALE, OrgContext.CURRENCY_CODE).forEach { key ->
            listOf(calculatorWriter(key), scriptWriter(key)).forEach { writer ->
                Reader.entries.forEach { reader ->
                    withClue("$reader reading $key from ${writer.type}") {
                        codes(reader, LogicalType.INTEGER, key, configured, writer = writer, ordered = true).shouldBeEmpty()
                        codes(reader, LogicalType.STRING, key, configured, writer = writer, ordered = true) shouldContainExactly
                            listOf(reader.mismatch)
                    }
                }
            }
        }
    }

    @Test
    fun `a writer the reader does not depend on is refused, though the deployment defines the key`() {
        // The refusal the org key could hide: the value is always present, so the run would read the deployment's value or
        // the writer's depending on which node the scheduler happened to finish first.
        listOf(calculatorWriter(), scriptWriter()).forEach { writer ->
            Reader.entries.forEach { reader ->
                val result = validate(reader, LogicalType.STRING, writer = writer, ordered = false)
                withClue("$reader after ${writer.type}") {
                    result.codes shouldContainExactly listOf(Validation.CALCULATOR_INPUT_UNORDERED)
                    result.failures.single().details["written_by"] shouldBe WRITER
                    result.failures.single().message shouldContain "depends_on"
                }
            }
        }
    }

    @Test
    fun `an unordered writer is refused on a deployment that does not define the key either`() {
        Reader.entries.forEach { reader ->
            withClue("$reader") {
                val found = codes(reader, LogicalType.STRING, org = OrgContext.DEFAULTS, writer = calculatorWriter(), ordered = false)
                found shouldContainExactly listOf(Validation.CALCULATOR_INPUT_UNORDERED)
            }
        }
    }

    @Test
    fun `an ordinary script key stays untyped in a calculator input and a composition argument`() {
        // The pinned contract types it at the node (§12.10, §12.9): no body that saves today starts being refused for it.
        val writer = scriptWriter(key = "run_region")
        listOf(Reader.CALCULATOR, Reader.COMPOSITION).forEach { reader ->
            withClue("$reader") {
                codes(reader, LogicalType.STRING, key = "run_region", writer = writer, ordered = true).shouldBeEmpty()
            }
        }
    }

    // ------------------------------------------------------------------ the SQL reader

    @Test
    fun `a SQL node binding a key an unordered node writes is refused, though the deployment defines it`() {
        fun result(ordered: Boolean) =
            validator(regional, StubTemplates(bound = mapOf("test/fetch_orders.sql" to listOf(KEY))))
                .validate(
                    Fixtures.pipeline(
                        nodes =
                            listOf(
                                calculatorWriter(),
                                Fixtures.node(dependsOn = if (ordered) listOf(WRITER) else emptyList()),
                            ),
                    ),
                    workspaceId,
                )

        result(ordered = false).codes shouldContainExactly listOf(Validation.CALCULATOR_INPUT_UNORDERED)
        result(ordered = true).failures.shouldBeEmpty()
    }

    @Test
    fun `the save's dry render reads the deployment's org keys under the declared parameters`() {
        fun rendered(parameters: Map<String, Parameter>): Map<String, Any?> {
            val templates = StubTemplates()
            validator(regional, templates).validate(Fixtures.pipeline(parameters = parameters), workspaceId).failures.shouldBeEmpty()
            return templates.renderedContexts.getValue("test/fetch_orders.sql")
        }

        val undeclared = rendered(emptyMap())
        undeclared[KEY] shouldBe "EU"
        undeclared.keys shouldContain ContextKeys.CURRENT_DATE

        rendered(mapOf(KEY to Parameter(LogicalType.INTEGER, default = Fixtures.json("7"))))[KEY] shouldBe 7
        rendered(mapOf(KEY to Parameter(LogicalType.STRING, default = Fixtures.json("\"US\""))))[KEY] shouldBe "US"
    }

    // ------------------------------------------------------------------ what a body names

    @Test
    fun `a body's references are its typed inputs, list elements included, and its whole composition arguments`() {
        val pipeline =
            Fixtures.pipeline(
                nodes =
                    listOf(
                        Fixtures.calculatorNode(
                            inputs =
                                mapOf(
                                    "values" to Fixtures.json("[\"\$org_a\", \"literal\", \"\$org_b\"]"),
                                    "x" to Fixtures.ref("org_c"),
                                ),
                        ),
                        composition(mapOf("a" to Fixtures.json("\"\${org_d}\""), "b" to Fixtures.json("\"pre\${org_e}\"")), emptyList()),
                    ),
            )

        pipeline.referencedContextKeys() shouldBe setOf("org_a", "org_b", "org_c", "org_d")
    }

    // ------------------------------------------------------------------ fixture

    /** The three typed readers, with the code each answers a wrong type and an absent key with. */
    private enum class Reader(
        val mismatch: String,
        val unknown: String,
    ) {
        CALCULATOR(Validation.CALCULATOR_INPUT_TYPE_MISMATCH, Validation.CALCULATOR_INPUT_UNKNOWN),
        SCRIPT(Validation.SCRIPT_INPUT_CONTRACT, Validation.SCRIPT_INPUT_UNKNOWN),
        COMPOSITION(Validation.PIPELINE_PARAMETER_TYPE_MISMATCH, Validation.PIPELINE_PARAMETER_TYPE_MISMATCH),
    }

    private fun codes(
        reader: Reader,
        target: LogicalType,
        key: String = KEY,
        org: OrgContext = regional,
        parameters: Map<String, Parameter> = emptyMap(),
        writer: Node? = null,
        ordered: Boolean = false,
    ): List<String> = validate(reader, target, key, org, parameters, writer, ordered).codes.toList()

    /** One pipeline whose [reader] reads [key] into a [target]-typed place, after [writer] when [ordered]. */
    @Suppress("LongParameterList") // one named knob per tier under test
    private fun validate(
        reader: Reader,
        target: LogicalType,
        key: String = KEY,
        org: OrgContext = regional,
        parameters: Map<String, Parameter> = emptyMap(),
        writer: Node? = null,
        ordered: Boolean = false,
    ): ValidationResult {
        val dependsOn = if (ordered) listOf(WRITER) else emptyList()
        val node =
            when (reader) {
                Reader.CALCULATOR -> calculator(key, target, dependsOn)
                Reader.SCRIPT -> script(READER, SCRIPT_READER, mapOf("v" to Fixtures.ref(key)), "read_back", dependsOn)
                Reader.COMPOSITION -> composition(mapOf("v" to Fixtures.json("\"\${$key}\"")), dependsOn)
            }
        val pipeline = Fixtures.pipeline(nodes = listOfNotNull(writer, node, Fixtures.node(id = "report")), parameters = parameters)
        return validator(org, scripts(target), target).validate(pipeline, workspaceId)
    }

    /** A kind with one input of each target type under test, chosen from the shipped catalog. */
    private fun calculator(
        key: String,
        target: LogicalType,
        dependsOn: List<String>,
    ): Node {
        val (kind, inputs) =
            when (target) {
                LogicalType.STRING -> {
                    "fiscal_quarter" to
                        mapOf("date" to Fixtures.literal("2026-08-14"), "fiscal_start" to Fixtures.ref(key))
                }

                LogicalType.DATE -> {
                    "fiscal_quarter" to
                        mapOf("date" to Fixtures.ref(key), "fiscal_start" to Fixtures.literal("01-01"))
                }

                else -> {
                    "add_days" to mapOf("date" to Fixtures.literal("2026-08-14"), "days" to Fixtures.ref(key))
                }
            }
        return Fixtures.calculatorNode(id = READER, kind = kind, inputs = inputs, contextKey = "read_back", dependsOn = dependsOn)
    }

    private fun calculatorWriter(key: String = KEY): Node =
        Fixtures.calculatorNode(
            id = WRITER,
            inputs = mapOf("date" to Fixtures.ref("current_date"), "fiscal_start" to Fixtures.literal("01-01")),
            contextKey = key,
        )

    private fun scriptWriter(key: String = KEY): Node = script(WRITER, SCRIPT_WRITER, emptyMap(), key, emptyList())

    private fun script(
        id: String,
        template: String,
        inputs: Map<String, JsonNode>,
        contextKey: String,
        dependsOn: List<String>,
    ): Node =
        Node(
            id = id,
            description = "A script.",
            type = NodeType.SCRIPT,
            source = "",
            template = TemplateRef(template, 1),
            output = null,
            dependsOn = dependsOn,
            inputs = inputs,
            contextKey = contextKey,
        )

    private fun composition(
        parameters: Map<String, JsonNode>,
        dependsOn: List<String>,
    ): Node =
        Node(
            id = READER,
            description = "Runs the child pipeline.",
            type = NodeType.PIPELINE,
            source = "",
            template = TemplateRef(),
            output = null,
            dependsOn = dependsOn,
            pipeline = PipelineNodeRef(CHILD, 1),
            parameters = parameters,
        )

    private fun scripts(target: LogicalType): StubTemplates {
        fun contract(
            inputs: Map<String, ScriptContractView.Input>,
            output: LogicalType,
        ) = ScriptContractView(ScriptContractView.Mode.VALUE, inputs, ScriptContractView.Output.Value(output), rejects = false)
        return StubTemplates(
            lookups = listOf(SCRIPT_READER, SCRIPT_WRITER).associateWith { TemplateLookup.Found(null, TemplateType.JSONATA) },
            contracts =
                mapOf(
                    SCRIPT_READER to contract(mapOf("v" to ScriptContractView.Input.Value(target)), LogicalType.STRING),
                    SCRIPT_WRITER to contract(emptyMap(), LogicalType.INTEGER),
                ),
        )
    }

    private fun validator(
        org: OrgContext,
        templates: StubTemplates,
        childParameter: LogicalType = LogicalType.STRING,
    ): PipelineValidator =
        Fixtures.validator(
            templates = templates,
            orgContext = org,
            pipelines = { _, name, _ ->
                val child = Fixtures.pipeline(name = name, parameters = mapOf("v" to Parameter(childParameter, required = true)))
                ResolvedPipeline(child, false).takeIf { name == CHILD }
            },
        )

    private companion object {
        const val KEY = "org_region"
        const val WRITER = "writer"
        const val READER = "reader"
        const val CHILD = "test/child"
        const val SCRIPT_READER = "test/read_back.jsonata"
        const val SCRIPT_WRITER = "test/write.jsonata"
    }
}
