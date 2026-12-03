package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningLimits
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.Node
import co.datapipelines.pipeline.NodeOutput
import co.datapipelines.pipeline.NodeType
import co.datapipelines.pipeline.Pipeline
import co.datapipelines.pipeline.PipelineNodeRef
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.pipeline.PipelineSettings
import co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.ArtifactRef
import co.datapipelines.visualization.BodyCodec
import co.datapipelines.visualization.DashboardBody
import co.datapipelines.visualization.DashboardLayout
import co.datapipelines.visualization.DashboardObjectType
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.DashboardSource
import co.datapipelines.visualization.ParameterBinding
import co.datapipelines.visualization.RendererKind
import co.datapipelines.visualization.RendererSpec
import co.datapipelines.visualization.TransformBinding
import co.datapipelines.visualization.VisualizationBody
import co.datapipelines.visualization.VisualizationOccurrence
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.DependencyGraphNonArtifactConfiguration
import co.datapipelines.web.incoming.CompleteAnswerSeed
import co.datapipelines.web.release.ReleaseConfiguration
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.io.File
import java.lang.management.GarbageCollectorMXBean
import java.lang.management.ManagementFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Collections
import java.util.UUID

/**
 * #523 r12 §B / r13 — a FINDING TOOL, not a guard: it asserts no duration. The real press path
 * ([PromotionService.promote]) over the real PostgreSQL with the PRODUCTION providers (the release configuration's bean
 * methods over a real statement ceiling), a held deadline that never expires, and a recording clock that notes the real
 * monotonic time, the code site and the JVM's cumulative collection time of EVERY deadline read. It writes the twenty
 * longest intervals between two consecutive reads, with both sites, so each can be explained as a statement, a D50 unit
 * operation or at most 255 counted units, and every site pair with its count, median and largest interval.
 *
 * The fixture is heavy on purpose: one body per family near the size its write path admits (2,000,000-character
 * descriptions under the 2 MiB request cap; a 262,000-character template body under `max-body-chars`), a parameter set
 * at the default `max-parameters-per-set` (64), a dashboard at the default `max-visualizations-per-dashboard` (50
 * sources and 50 occurrences) with 64 bindings per source (3,200 bindings), and a plan of 512 releases with shared
 * template and child-pipeline dependencies.
 */
class PromotionPlanningGapRunTest {
    private val dataSource = SharedPostgres.dataSource()
    private val jdbc = NamedParameterJdbcTemplate(dataSource)
    private val manager = DataSourceTransactionManager(dataSource)
    private val ceiling = PostgresStatementCeiling(dataSource)
    private val salt =
        UUID
            .randomUUID()
            .toString()
            .replace("-", "")
            .take(SALT)
    private val userId = UUID.randomUUID()
    private val workspaceId = UUID.randomUUID()
    private val workspaceName = "gaprun_$salt"
    private val root = "gaprun$salt"
    private val datasource = "gaprun_$salt"
    private val seed = CompleteAnswerSeed(jdbc, userId, workspaceId)

    private fun template(i: Int) = "$root/t/t_%03d.sql".format(i)

    private fun pipeline(i: Int) = "$root/p/p_%03d".format(i)

    private fun visualization(i: Int) = "$root/v/v_%03d".format(i)

    private val set = "$root/s/set_000"
    private val dashboard = "$root/d/d_000"

    @BeforeEach
    fun build() {
        jdbc.update(
            "INSERT INTO users (id, email, display_name, provider, provider_subject) VALUES (:id, :email, 'G', 'google', :email)",
            mapOf("id" to userId, "email" to "$userId@gaprun.test"),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, 'G', :owner)",
            mapOf("id" to workspaceId, "name" to workspaceName, "owner" to userId),
        )
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by)" +
                " VALUES (:name, :name, 'POSTGRES', 'jdbc:postgresql://x/y', 'none', :actor)",
            mapOf("name" to datasource, "actor" to userId),
        )
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (:name, :ws, :actor)",
            mapOf("name" to datasource, "ws" to workspaceId, "actor" to userId),
        )
        templates()
        pipelines()
        parameterSet()
        visualizations()
        dashboard()
    }

    @AfterEach
    fun clean() {
        listOf("dashboards", "visualizations", "parameter_sets", "pipelines", "templates").forEach {
            jdbc.update("DELETE FROM $it WHERE workspace_id = :ws", mapOf("ws" to workspaceId))
        }
        jdbc.update("DELETE FROM datasources WHERE name = :name", mapOf("name" to datasource))
        jdbc.update("DELETE FROM workspaces WHERE id = :ws", mapOf("ws" to workspaceId))
        jdbc.update("DELETE FROM users WHERE id = :id", mapOf("id" to userId))
    }

    @Test
    fun `the press over production providers - every interval between two deadline reads, the twenty longest written`() {
        val clock = RecordingClock()
        val started = System.nanoTime()
        val outcome = press(clock)
        val elapsed = System.nanoTime() - started
        clock.recording = false

        val reads = clock.reads.toList()
        val report = report(reads, outcome, elapsed)
        println(report)
        File(System.getProperty("dp.gapRun.out") ?: "build/gap-run/intervals.txt").also { it.parentFile.mkdirs() }.writeText(report)
        reads.size shouldBeGreaterThan MIN_READS
    }

    /** One press of every seeded object; the clock stops recording at the first payload, after planning. */
    private fun press(clock: RecordingClock): String {
        val client = mockk<PromotionTargetClient>()
        every { client.targetBaseUrl } returns "https://uat.example"
        every { client.invalidate(workspaceName) } returns Unit
        every { client.inventory(workspaceName) } returns
            PromotionWire.Inventory(
                "uat",
                false,
                workspaceName,
                datasources = listOf(datasource),
                promotionSteps = 1,
                storedReleases = PromotionWire.StoredReleases(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()),
            )
        val payloads = mockk<PromotionStepPayloads>()
        // A value-class matcher (`any()` for a FamilyKey) cannot be built by mockk: one stub per family.
        FAMILIES.forEach { family ->
            every { payloads.entryOf(workspaceId, family, any()) } answers {
                clock.recording = false
                throw PromotionFamilies.notFound(family, "gap-run-stops-at-the-first-payload")
            }
        }
        val service =
            PromotionService(
                client = client,
                promotionProperties =
                    PromotionProperties(
                        target = PromotionProperties.Target("https://uat.example", "dpk_x.y"),
                        planDeadlineSeconds = HELD_SECONDS,
                    ),
                deploymentName = "dev",
                views = mockk(),
                sourceReads = sourceReads(clock),
                payloads = payloads,
                clock = clock,
            )

        val run =
            runCatching {
                service.promote(
                    workspaceId,
                    workspaceName,
                    userId,
                    false,
                    (0 until TEMPLATES).map(::template),
                    listOf(set),
                    (0 until PIPELINES).map(::pipeline),
                    (0 until VISUALIZATIONS).map(::visualization),
                    listOf(dashboard),
                )
            }
        return run.fold(
            { "run state=${it.state} steps=${it.plan.steps.size} releases=${it.plan.steps.sumOf { step -> step.releases.size }}" },
            { "refused ${it.javaClass.simpleName}: ${it.message}" },
        )
    }

    private fun report(
        reads: List<Read>,
        outcome: String,
        elapsed: Long,
    ): String {
        val intervals =
            reads
                .zipWithNext { a, b -> Interval(b.start - a.end, a.site, b.site, b.gcMillis - a.gcMillis) }
                .sortedByDescending { it.nanos }
        return buildString {
            appendLine("event=promotion.gap_run outcome=$outcome")
            appendLine("reads=${reads.size} intervals=${intervals.size} press_millis=${elapsed / NANOS_PER_MILLI}")
            appendLine(FIXTURE)
            appendLine(bodySizes())
            intervals.take(TOP).forEachIndexed { rank, interval ->
                appendLine("#${rank + 1} micros=${interval.nanos / NANOS_PER_MICRO} gc_millis_inside=${interval.gcMillis}")
                appendLine("  from: ${interval.from}")
                appendLine("  to:   ${interval.to}")
            }
            appendLine("== every site pair, by its largest interval: count, largest micros, from -> to")
            intervals
                .groupBy { it.from to it.to }
                .map { (pair, all) -> pair to all.sortedBy { it.nanos } }
                .sortedByDescending { it.second.last().nanos }
                .take(PAIRS)
                .forEach { (pair, sorted) ->
                    val largest = sorted.last()
                    appendLine(
                        "count=${sorted.size} largest_micros=${largest.nanos / NANOS_PER_MICRO} " +
                            "gc_millis_inside_largest=${largest.gcMillis} median_micros=${sorted[sorted.size / 2].nanos / NANOS_PER_MICRO}",
                    )
                    appendLine("  from: ${pair.first}")
                    appendLine("  to:   ${pair.second}")
                }
        }
    }

    /** The largest stored body of each family in this workspace, as the read returns it (the database's text). */
    private fun bodySizes(): String {
        val ws = mapOf("ws" to workspaceId)
        val artifact = { versions: String, entities: String, key: String ->
            jdbc.queryForObject(
                "SELECT max(octet_length(v.body_json::text)) FROM $versions v JOIN $entities e ON e.id = v.$key WHERE e.workspace_id = :ws",
                ws,
                Long::class.java,
            )
        }
        val template =
            jdbc.queryForObject(
                "SELECT max(octet_length(v.body)) FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                    " WHERE t.workspace_id = :ws",
                ws,
                Long::class.java,
            )
        return "stored_bytes: pipeline=${artifact("pipeline_versions", "pipelines", "pipeline_id")} " +
            "parameter_set=${artifact("parameter_set_versions", "parameter_sets", "parameter_set_id")} " +
            "visualization=${artifact("visualization_versions", "visualizations", "visualization_id")} " +
            "dashboard=${artifact("dashboard_versions", "dashboards", "dashboard_id")} template_body=$template"
    }

    private fun sourceReads(clock: Clock): PromotionSourceReads {
        val release = ReleaseConfiguration()
        val registry =
            FamilyRegistry.production(
                listOf(
                    release.pipelineDependencyFamily(ceiling),
                    release.templateDependencyFamily(ceiling),
                    release.parameterSetDependencyFamily(ceiling),
                    release.visualizationDependencyFamily(ceiling),
                    release.dashboardDependencyFamily(ceiling),
                    DependencyGraphNonArtifactConfiguration().datasourceDependencyFamily(ceiling),
                ),
            )
        // The clock is held, so neither deadline ever passes; the walk's own is the production default.
        val limits = ReleasePlanningLimits()
        val walk =
            ReleasePlanningWalk(
                registry,
                ReleaseBounds(),
                ReleasePlanningWalk.planningTransaction(manager),
                ReleasePlanningWalk.speculativeReads(manager),
                ReleasePlanningDeadline.after(limits.metadataTimeout, clock),
                clock = clock,
                planning = limits,
            )
        val repositoryJdbc = ceiling.jdbc
        return PromotionSourceReads(
            PromotionStoredReleases(
                PipelineRepository(repositoryJdbc),
                TemplateRepository(repositoryJdbc),
                ParameterSetRepository(repositoryJdbc),
                VisualizationRepository(repositoryJdbc),
                DashboardRepository(repositoryJdbc),
            ),
            walk,
            PipelineRepository(repositoryJdbc),
            TemplateRepository(repositoryJdbc),
            ParameterSetRepository(repositoryJdbc),
            VisualizationRepository(repositoryJdbc),
            DashboardRepository(repositoryJdbc),
            ceiling,
            transactions = ReleasePlanningWalk.planningTransaction(manager),
            statementLimit = limits.statementTimeout,
        )
    }

    /** A library template, then templates importing it; template 1's body is near `max-body-chars`. */
    private fun templates() {
        (0 until TEMPLATES).forEach { i ->
            val imports = if (i == 0) "[]" else """[{"id":"${template(0)}","version":1,"alias":"lib"}]"""
            val body = if (i == 1) "SELECT 1 -- " + "x".repeat(TEMPLATE_BODY_CHARS) else "SELECT $i"
            seed.template(template(i), 1, RELEASED)
            jdbc.update(
                "UPDATE template_versions SET imports_json = CAST(:imports AS jsonb), body = :body, is_library = :library" +
                    " WHERE template_id = :id AND version = 1",
                mapOf(
                    "imports" to imports,
                    "body" to body,
                    "library" to (i == 0),
                    "id" to CompleteAnswerSeed.idOf("template", template(i)),
                ),
            )
        }
    }

    /** Two released versions each; version 2 of the second half also runs a child pipeline of the first half. */
    private fun pipelines() {
        (0 until PIPELINES).forEach { i ->
            (1..2).forEach { version ->
                val nodes =
                    (0 until NODES).map { k ->
                        Node(
                            id = "n$k",
                            description = "",
                            type = NodeType.DQL,
                            source = datasource,
                            template = TemplateRef(template(1 + (i * NODES + k) % (TEMPLATES - 1)), 1),
                            output = NodeOutput.Caller,
                            dependsOn = emptyList(),
                        )
                    } +
                        if (version == 2 && i >= PIPELINES / 2) {
                            listOf(
                                Node(
                                    id = "child",
                                    description = "",
                                    type = NodeType.PIPELINE,
                                    source = "",
                                    template = TemplateRef(),
                                    output = NodeOutput.Tempdb("stg_child"),
                                    dependsOn = emptyList(),
                                    pipeline = PipelineNodeRef(pipeline(i - PIPELINES / 2), 2),
                                ),
                            )
                        } else {
                            emptyList()
                        }
                val description = if (i == 0 && version == 2) "d".repeat(BIG_DESCRIPTION) else ""
                pipelineVersion(pipeline(i), version, nodes, description)
            }
        }
    }

    private fun pipelineVersion(
        name: String,
        version: Int,
        nodes: List<Node>,
        description: String,
    ) {
        seed.pipelineNodes(name, version, RELEASED, nodes)
        if (description.isEmpty()) return
        val body =
            Pipeline(
                schemaVersion = Pipeline.SUPPORTED_SCHEMA_VERSION,
                name = name,
                displayName = "P",
                description = description,
                settings = PipelineSettings(),
                parameters = emptyMap(),
                nodes = nodes,
            )
        jdbc.update(
            "UPDATE pipeline_versions SET body_json = CAST(:body AS jsonb) WHERE pipeline_id = :id AND version = :version",
            mapOf("body" to PipelineSerializer().write(body), "id" to CompleteAnswerSeed.idOf("pipeline", name), "version" to version),
        )
    }

    /** One set at the default parameter cap: the first 16 are selectors pinning a template and reading the datasource. */
    private fun parameterSet() {
        val parameters =
            (0 until SET_PARAMETERS).joinToString(",", "[", "]") { i ->
                if (i < SELECTORS) {
                    """{"name":"p$i","label":"P$i","type":"INTEGER","kind":"SELECT",""" +
                        """"source":{"template":{"id":"${template(1 + i)}","version":1},"datasource":"$datasource"}}"""
                } else {
                    """{"name":"p$i","label":"P$i","type":"INTEGER","kind":"INPUT","default_value":1}"""
                }
            }
        seed.parameterSetBody(set, 1, RELEASED) {
            """{"display_name":"S","description":"${"s".repeat(BIG_DESCRIPTION)}","parameters":$parameters}"""
        }
    }

    private fun visualizations() {
        (0 until VISUALIZATIONS).forEach { i ->
            val body =
                VisualizationBody(
                    displayName = "V",
                    description = if (i == 0) "v".repeat(BIG_DESCRIPTION) else null,
                    renderer = RendererSpec(RendererKind.TABLE, "1"),
                    inputs = emptyMap(),
                    transform = TransformBinding(ArtifactRef(template(1 + i % (TEMPLATES - 1)), 1), emptyMap()),
                    config = JsonNodeFactory.instance.objectNode(),
                )
            seed.artifactBody("visualizations", "visualization_versions", "visualization_id", visualization(i), 1, RELEASED) {
                BodyCodec.Visualization.write(body)
            }
        }
    }

    private fun dashboard() {
        val body =
            DashboardBody(
                displayName = "D",
                description = "b".repeat(BIG_DESCRIPTION - DASHBOARD_HEADROOM),
                parameterSet = ArtifactRef(set, 1),
                sources =
                    (0 until VISUALIZATIONS).map { s ->
                        DashboardSource(
                            "s$s",
                            ArtifactRef(pipeline(s), 2),
                            (0 until SET_PARAMETERS).associate { b -> "b$b" to ParameterBinding(parameter = "p$b") },
                        )
                    },
                visualizations =
                    (0 until VISUALIZATIONS).map { v ->
                        VisualizationOccurrence(
                            name = "o$v",
                            type = DashboardObjectType.VISUALIZATION,
                            visualization = ArtifactRef(visualization(v), 1),
                        )
                    },
                layout = DashboardLayout(),
            )
        seed.artifactBody("dashboards", "dashboard_versions", "dashboard_id", dashboard, 1, RELEASED) { BodyCodec.Dashboard.write(body) }
    }

    /** One interval between two consecutive deadline reads: its length, and the site of each read. */
    private data class Interval(
        val nanos: Long,
        val from: String,
        val to: String,
        val gcMillis: Long,
    )

    /** One deadline read: the monotonic time it started and ended (the site capture is excluded), and its site. */
    private data class Read(
        val start: Long,
        val end: Long,
        val site: String,
        val gcMillis: Long,
    )

    /**
     * A clock held at [START] — so the deadline never expires — that records the real monotonic time and the code site of
     * every read while [recording]. The site is the first [SITE_FRAMES] frames outside the JDK, Kotlin, this clock and
     * the [co.datapipelines.dependencies.Deadline] class itself.
     */
    private class RecordingClock : Clock() {
        @Volatile var recording = true
        val reads: MutableList<Read> = Collections.synchronizedList(ArrayList())

        override fun instant(): Instant {
            if (recording) {
                val start = System.nanoTime()
                val site = site()
                val gc = GC.sumOf { it.collectionTime.coerceAtLeast(0) }
                reads += Read(start, System.nanoTime(), site, gc)
            }
            return START
        }

        private fun site(): String =
            STACK.walk { frames ->
                frames
                    .filter { frame -> SKIPPED.none { frame.className.startsWith(it) } }
                    .limit(SITE_FRAMES)
                    .map { "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}" }
                    .toList()
                    .joinToString(" < ")
            }

        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this
    }

    private companion object {
        val START: Instant = Instant.parse("2026-12-03T00:00:00Z")
        val STACK: StackWalker = StackWalker.getInstance()
        val GC: List<GarbageCollectorMXBean> = ManagementFactory.getGarbageCollectorMXBeans()
        val SKIPPED =
            listOf(
                "java.",
                "jdk.",
                "kotlin.",
                "sun.",
                "co.datapipelines.web.pipelines.PromotionPlanningGapRunTest",
                "co.datapipelines.dependencies.Deadline",
            )
        val FAMILIES =
            listOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION, FamilyKey.DASHBOARD)
        const val SITE_FRAMES = 4L
        const val FIXTURE =
            "fixture: templates=60, pipelines=200 x 2 releases (8 nodes; 100 with a child), sets=1 (64 parameters), " +
                "visualizations=50, dashboards=1 (50 sources x 64 bindings, 50 occurrences)"
        const val SALT = 10
        const val HELD_SECONDS = 600
        const val TEMPLATES = 60
        const val PIPELINES = 200
        const val NODES = 8
        const val VISUALIZATIONS = 50
        const val SET_PARAMETERS = 64
        const val SELECTORS = 16
        const val BIG_DESCRIPTION = 2_000_000
        const val DASHBOARD_HEADROOM = 100_000
        const val TEMPLATE_BODY_CHARS = 262_000
        const val TOP = 20
        const val PAIRS = 60
        const val MIN_READS = 1000
        const val NANOS_PER_MICRO = 1_000L
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
