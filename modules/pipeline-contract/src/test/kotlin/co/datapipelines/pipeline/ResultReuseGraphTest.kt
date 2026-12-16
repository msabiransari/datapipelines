package co.datapipelines.pipeline

import co.datapipelines.pipeline.ResultReuseGraph.Kind
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.UUID

/** #1288 A.3 — what rules a graph out of result reuse, over the whole tree and after shadowing. */
class ResultReuseGraphTest {
    private val workspaceId = UUID.fromString("00000000-0000-0000-0000-000000001288")

    @Test
    fun `a plain read is not ruled out, and neither is a child that is one`() {
        obstacle(root()).shouldBeNull()
        obstacle(root(child()), children = mapOf(CHILD to Fixtures.pipeline(name = CHILD))).shouldBeNull()
    }

    @Test
    fun `each platform value is volatile wherever a node can read it`() {
        ContextKeys.PLATFORM.forEach { name ->
            withClue(name) {
                volatile(name) { obstacle(root(), StubTemplates(bound = mapOf(SQL to listOf(name)))) }
                volatile(name) { obstacle(root(), StubTemplates(interpolated = mapOf(SQL to setOf(name)))) }
                volatile(name) { obstacle(root(), StubTemplates(conditioned = mapOf(SQL to setOf(name)))) }
                volatile(name, node = "calc") { obstacle(root(reader(name))) }
                volatile(name, node = "run_child") {
                    obstacle(
                        root(child(mapOf("as_of" to Fixtures.literal("\${$name}")))),
                        children =
                            mapOf(CHILD to Fixtures.pipeline(name = CHILD)),
                    )
                }
            }
        }
    }

    @Test
    fun `a parameter or another node's output of the same name is an ordinary input`() {
        val binds = StubTemplates(bound = mapOf(SQL to listOf("current_date")))
        val declared = Parameter(type = LogicalType.DATE, required = true)
        obstacle(Fixtures.pipeline(parameters = mapOf("current_date" to declared)), binds).shouldBeNull()

        val writer =
            Fixtures.calculatorNode(
                id = "w",
                inputs = mapOf("date" to Fixtures.literal("2026-01-01")),
                contextKey = "current_date",
            )
        obstacle(root(writer), binds).shouldBeNull()
    }

    @Test
    fun `a node that writes a platform name still reads the platform's value under it`() {
        val self = Fixtures.calculatorNode(id = "calc", inputs = mapOf("date" to Fixtures.ref("current_date")), contextKey = "current_date")

        volatile("current_date", node = "calc") { obstacle(root(self)) }
    }

    @Test
    fun `a parent's name shadows nothing in a child, at any depth`() {
        val declared = mapOf("current_date" to Parameter(type = LogicalType.DATE, required = true))
        val parent = Fixtures.pipeline(nodes = listOf(Fixtures.node(), child()), parameters = declared)
        val middle = Fixtures.pipeline(name = CHILD, nodes = listOf(Fixtures.node(id = "m"), child(name = GRANDCHILD, id = "deeper")))
        val leaf =
            Fixtures.pipeline(
                name = GRANDCHILD,
                nodes = listOf(Fixtures.node(id = "leaf", template = TemplateRef("test/leaf.sql", 1))),
            )

        val found =
            obstacle(
                parent,
                StubTemplates(bound = mapOf("test/leaf.sql" to listOf("current_date"))),
                mapOf(
                    CHILD to middle,
                    GRANDCHILD to leaf,
                ),
            )

        found shouldBe ResultReuseGraph.Obstacle(Kind.VOLATILE, GRANDCHILD, "leaf", listOf("current_date"))
    }

    @Test
    fun `what the template scan reports is named, for scripts too`() {
        val script = Fixtures.node(id = "s", type = NodeType.SCRIPT, template = TemplateRef("test/s.js", 1))
        val found = obstacle(root(script), volatileReads = { _, ref -> if (ref.id == "test/s.js") listOf("Date.now") else emptyList() })

        found shouldBe ResultReuseGraph.Obstacle(Kind.VOLATILE, ROOT, "s", listOf("Date.now"))
    }

    @Test
    fun `a write, a child without output, a missing child and a tree too deep are each their own obstacle`() {
        val writes = Fixtures.pipeline(name = CHILD, nodes = listOf(Fixtures.node(), Fixtures.node(id = "w", type = NodeType.DML)))
        val silent = Fixtures.pipeline(name = CHILD, nodes = listOf(Fixtures.node(output = NodeOutput.Tempdb("t"))))
        val itself = Fixtures.pipeline(name = CHILD, nodes = listOf(Fixtures.node(), child()))

        obstacle(root(child()), children = mapOf(CHILD to writes)) shouldBe ResultReuseGraph.Obstacle(Kind.WRITES, CHILD, "w")
        obstacle(root(child()), children = mapOf(CHILD to silent)) shouldBe
            ResultReuseGraph.Obstacle(Kind.NO_OUTPUT_CHILD, ROOT, "run_child")
        obstacle(root(child())) shouldBe ResultReuseGraph.Obstacle(Kind.UNRESOLVED, ROOT, "run_child")
        obstacle(root(child()), children = mapOf(CHILD to itself)).shouldNotBeNull().kind shouldBe Kind.UNRESOLVED
    }

    @Test
    fun `the validator refuses the declaration with ineligible_graph and names the node`() {
        val templates = StubTemplates(bound = mapOf(SQL to listOf("current_timestamp")))
        val declared = root().copy(settings = PipelineSettings(result = ResultSettings(cache = true)))

        val failure =
            Fixtures
                .validator(templates = templates)
                .validate(declared, workspaceId)
                .failures
                .single { it.code == PipelineErrorCodes.Validation.RESULT_OUTPUT_INVALID }

        failure.path shouldBe "settings.result.cache"
        failure.details["reason"] shouldBe "ineligible_graph"
        failure.details["cause"] shouldBe "volatile_input"
        failure.details["node"] shouldBe "fetch_orders"
        failure.details["names"] shouldBe listOf("current_timestamp")
        failure.message shouldContain "fetch_orders"

        // The same graph without the declaration is none of this rule's business.
        Fixtures
            .validator(templates = templates)
            .validate(root(), workspaceId)
            .failures
            .filter { it.code == PipelineErrorCodes.Validation.RESULT_OUTPUT_INVALID }
            .shouldBeEmpty()
    }

    private fun volatile(
        name: String,
        node: String = "fetch_orders",
        find: () -> ResultReuseGraph.Obstacle?,
    ) {
        val found = find().shouldNotBeNull()
        found.kind shouldBe Kind.VOLATILE
        found.node shouldBe node
        found.names shouldContainExactly listOf(name)
    }

    private fun obstacle(
        pipeline: Pipeline,
        templates: TemplateDryRenderer = StubTemplates(),
        children: Map<String, Pipeline> = emptyMap(),
        volatileReads: VolatileTemplateReads = VolatileTemplateReads { _, _ -> emptyList() },
    ): ResultReuseGraph.Obstacle? =
        ResultReuseGraph({ _, name, _ -> children[name]?.let { ResolvedPipeline(it, false) } }, templates, volatileReads, MAX_DEPTH)
            .firstObstacle(pipeline, workspaceId)

    private fun root(vararg more: Node): Pipeline = Fixtures.pipeline(name = ROOT, nodes = listOf(Fixtures.node()) + more)

    private fun reader(name: String): Node =
        Fixtures.calculatorNode(id = "calc", inputs = mapOf("date" to Fixtures.ref(name)), contextKey = "derived")

    private fun child(
        parameters: Map<String, JsonNode>? = null,
        name: String = CHILD,
        id: String = "run_child",
    ): Node =
        Node(
            id = id,
            description = "Runs the child pipeline.",
            type = NodeType.PIPELINE,
            source = "",
            template = TemplateRef(),
            output = NodeOutput.Tempdb("child_rows"),
            dependsOn = emptyList(),
            pipeline = PipelineNodeRef(name, 1),
            parameters = parameters,
        )

    private companion object {
        const val ROOT = "test/root"
        const val CHILD = "test/child"
        const val GRANDCHILD = "test/grandchild"
        const val SQL = "test/fetch_orders.sql"
        const val MAX_DEPTH = 5
    }
}
