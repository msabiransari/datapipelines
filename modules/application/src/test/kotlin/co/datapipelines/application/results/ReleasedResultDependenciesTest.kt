package co.datapipelines.application.results

import co.datapipelines.datasources.DatasourceGraphFacts
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.executor.ExecuteRequest
import co.datapipelines.executor.ResolvedArtifact
import co.datapipelines.executor.ResolvedDatasource
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.ResolvedPipeline
import co.datapipelines.pipeline.ResultReuseGraph
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateRef
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** #1288 A.3 — the production resolver: the whole graph at exact released content, or nothing. */
class ReleasedResultDependenciesTest {
    private val workspaceId = UUID(0, 1288)
    private val rootId = UUID(0, 1)
    private val childId = UUID(0, 2)
    private val child = pipeline(CHILD, dql("inner", "c.sql", "warehouse"))
    private val root = pipeline(ROOT, dql("q", "r.sql", "orders"), call("first"), call("second"))

    private var statuses = mapOf(rootId to PipelineVersionStatus.RELEASED, childId to PipelineVersionStatus.RELEASED)
    private var hashes = mapOf(rootId to "hash-root", childId to "hash-child")
    private var childBody: Pipeline? = child
    private var registry = MapRegistry(template("r.sql", imports = listOf("lib")), template("lib", library = true), template("c.sql"))
    private var visible = listOf("orders", "warehouse")

    @Test
    fun `the graph is resolved at exact released content, each part once`() {
        val found = resolve().shouldNotBeNull()

        found.pipelines shouldContainExactlyInAnyOrder
            listOf(ResolvedArtifact("$rootId", 4, "hash-root"), ResolvedArtifact("$childId", 1, "hash-child"))
        found.templates shouldContainExactlyInAnyOrder
            listOf("r.sql", "lib", "c.sql").map { ResolvedArtifact(it, 1, "hash-$it") }
        found.datasources shouldContainExactlyInAnyOrder
            listOf(ResolvedDatasource("orders", "${UUID(7, 0)}", 10), ResolvedDatasource("warehouse", "${UUID(7, 1)}", 11))
    }

    @Test
    fun `any part that is a draft, has no hash or does not resolve leaves nothing to share`() {
        val changes =
            mapOf<String, () -> Unit>(
                "a draft root" to { statuses = statuses + (rootId to PipelineVersionStatus.DRAFT) },
                "a draft child" to { statuses = statuses + (childId to PipelineVersionStatus.DRAFT) },
                "a root with no hash" to { hashes = hashes + (rootId to "") },
                "a child that is gone" to { childBody = null },
                "a child that writes" to
                    {
                        childBody =
                            child.copy(
                                nodes =
                                    child.nodes + dql("w", "c.sql", "orders").copy(type = NodeType.DML, output = NodeOutput.Discard),
                            )
                    },
                "a draft library" to {
                    registry =
                        MapRegistry(
                            template("r.sql", imports = listOf("lib")),
                            template("lib", library = true, status = PipelineVersionStatus.DRAFT),
                            template("c.sql"),
                        )
                },
                "a missing library" to { registry = MapRegistry(template("r.sql", imports = listOf("lib")), template("c.sql")) },
                "a template with no hash" to {
                    registry = MapRegistry(template("r.sql", hash = ""), template("c.sql"))
                },
                "a volatile template" to { registry = MapRegistry(template("r.sql", body = "SELECT now()"), template("c.sql")) },
                "a datasource that is not granted" to { visible = listOf("orders") },
            )
        changes.forEach { (what, change) ->
            val test = ReleasedResultDependenciesTest()
            withClue(what) {
                change()
                resolve().shouldBeNull()
                statuses = test.statuses
                hashes = test.hashes
                childBody = test.childBody
                registry = test.registry
                visible = test.visible
                resolve().shouldNotBeNull()
            }
        }
    }

    private fun resolve() =
        mockk<PipelineRepository>().let { pipelines ->
            every { pipelines.findByName(workspaceId, CHILD) } returns
                PipelineRecord(childId, CHILD, "", "", UUID(0, 9), 1, Instant.EPOCH, Instant.EPOCH)
            every { pipelines.findVersionDetail(workspaceId, any(), any()) } answers {
                val id = secondArg<UUID>()
                PipelineVersionDetail(id, thirdArg(), statuses.getValue(id), hashes.getValue(id), Instant.EPOCH, UUID(0, 9))
            }
            val resolver = PipelineResolver { _, name, _ -> childBody?.takeIf { name == CHILD }?.let { ResolvedPipeline(it, false) } }
            val renderer = mockk<TemplateDryRenderer>()
            every { renderer.boundParametersInClosure(any(), any()) } returns emptyList()
            every { renderer.interpolatedParametersInClosure(any(), any(), any(), any()) } returns emptyList()
            val scan = VolatileTemplateScan { registry }
            ReleasedResultDependencies(ResultReuseGraph(resolver, renderer, scan, 5), resolver, pipelines, { registry }, datasources())
                .resolve(request())
        }

    private fun datasources(): DatasourceRepository =
        mockk<DatasourceRepository>().also { repository ->
            every { repository.findVisibleGraphFacts(any(), workspaceId, any(), any(), any()) } answers {
                visible.filter { it in firstArg<Collection<String>>() }.mapIndexed { index, name ->
                    mockk<DatasourceGraphFacts> {
                        every { this@mockk.name } returns name
                        every { incarnationId } returns UUID(7, index.toLong())
                        every { generation } returns 10L + index
                    }
                }
            }
        }

    private fun request(): ExecuteRequest =
        mockk {
            every { workspaceId } returns this@ReleasedResultDependenciesTest.workspaceId
            every { pipeline } returns root
            every { pipelineId } returns rootId
            every { pipelineVersion } returns 4
        }

    private fun pipeline(
        name: String,
        vararg nodes: Node,
    ) = Pipeline(1, name, name, "d", PipelineSettings(), emptyMap(), nodes.toList())

    private fun dql(
        id: String,
        template: String,
        source: String,
    ) = Node(id, "d", NodeType.DQL, source, TemplateRef(template, 1), NodeOutput.Caller, emptyList())

    private fun call(id: String) =
        Node(id, "d", NodeType.PIPELINE, "", TemplateRef(), NodeOutput.Tempdb(id), emptyList(), pipeline = PipelineNodeRef(CHILD, 1))

    private companion object {
        const val ROOT = "test/root"
        const val CHILD = "test/child"
    }
}
