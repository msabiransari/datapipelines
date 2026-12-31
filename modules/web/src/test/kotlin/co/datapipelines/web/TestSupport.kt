package co.datapipelines.web

import io.lettuce.core.ClientOptions
import io.lettuce.core.SocketOptions
import org.springframework.data.redis.connection.RedisStandaloneConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceClientConfiguration
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter
import org.testcontainers.containers.GenericContainer
import org.testcontainers.utility.DockerImageName
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch

/**
 * Locates files relative to the repository root, whichever directory the test task runs from —
 * the same helper `dag`, `auth` and `pipeline-contract` keep in their own test source sets to
 * read the specs and app's shipped migrations (module-structure §3.1 rule 2: no domain
 * module takes a Flyway dependency).
 */
object TestRepoFiles {
    private val root: File by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) {
            dir = dir.parentFile
        }
        requireNotNull(dir) { "Could not locate repository root (no settings.gradle.kts on any ancestor)" }
    }

    fun read(relativePath: String): String =
        File(root, relativePath)
            .also { require(it.exists()) { "Expected repo file not found: $relativePath (root=$root)" } }
            .readText()

    /**
     * Asserts [classpathPath] — a resource a test found by scanning the classpath — also
     * exists under one of [sourceDirs], the repo-relative directories the build COPIES
     * resources from, returning the path for chaining (034 D1).
     *
     * The test classpath is the BUILD OUTPUT, and `build/resources` keeps a file deleted
     * from source until `clean` — `--rerun-tasks` re-runs tasks but removes no orphaned
     * resources, so a scanner that trusts the classpath audits ghosts (the 029+031 merged
     * tree went red on `partials/datasource-row.html`, deleted in `ee2aa83`). A ghost now
     * fails HERE with "stale build artifact" instead of a confusing content error. One
     * helper for every classpath scanner in this module: the cause is fixed once. The
     * source dirs are a parameter because not everything packaged lives under this module's
     * own main resources — test fixtures ship from `src/test/resources` and the packaged
     * spec set is copied from the repo-root `docs/` (033).
     */
    fun requireInSources(
        classpathPath: String,
        vararg sourceDirs: String,
    ): String {
        require(sourceDirs.any { File(root, "$it/$classpathPath").isFile }) {
            "'$classpathPath' is on the test classpath but under none of ${sourceDirs.toList()} — " +
                "a stale build artifact (build/resources is not pruned by --rerun-tasks). " +
                "Run ./gradlew :modules:web:clean (or a full clean) and re-run."
        }
        return classpathPath
    }

    /** [requireInSources] rooted at this module's own main AND test resources. */
    fun requireInModuleResources(classpathPath: String): String =
        requireInSources(classpathPath, "modules/web/src/main/resources", "modules/web/src/test/resources")

    /**
     * Every shipped migration as a repo-relative path, in NUMERIC version order — derived from
     * the real directory, never a hand-copied list: a migration added to `app` but not to a
     * literal list would run this suite against a stale schema (the R4 F5 failure that
     * datasources' `ShippedMigrations` guards against). Lexicographic order would apply V10
     * between V1 and V2.
     */
    fun migrationPaths(directory: String = MIGRATION_DIR): List<String> =
        File(root, directory)
            .listFiles { f: File -> f.isFile }
            .orEmpty()
            .mapNotNull { f -> VERSION_PREFIX.matchEntire(f.name)?.let { it.groupValues[1].toInt() to f.name } }
            .sortedBy { it.first }
            .map { "$directory/${it.second}" }
            .also { require(it.isNotEmpty()) { "No migrations found under $directory (root=$root)" } }

    private const val MIGRATION_DIR = "modules/app/src/main/resources/db/migration"
    private val VERSION_PREFIX = Regex("""^V(\d+)__.*\.sql$""")

    const val CONTRACT_SPEC_PATH = "docs/pipeline-contract.md"
    const val REST_SPEC_PATH = "docs/rest-api.md"
    const val CONFIG_SPEC_PATH = "docs/configuration.md"
}

/**
 * A one-row `getTables` [java.sql.ResultSet] — the single (schema, name, type) row the
 * schema-controller tests' tables walk reports ([schemaColumn] selects the dialect's
 * vocabulary; TABLE_CAT for catalog-routing drivers). This module's OWN copy of the small
 * builder the datasources and mcp-server test sources also keep — no cross-module coupling
 * (R5 F8; the hand-copied stanza had 12+ copies across the three modules).
 */
fun tablesResultSet(
    schema: String?,
    name: String,
    type: String = "TABLE",
    schemaColumn: String = "TABLE_SCHEM",
): java.sql.ResultSet {
    val rs = io.mockk.mockk<java.sql.ResultSet>(relaxed = true)
    io.mockk.every { rs.next() } returns true andThen false
    io.mockk.every { rs.getString(schemaColumn) } returns schema
    io.mockk.every { rs.getString("TABLE_NAME") } returns name
    io.mockk.every { rs.getString("TABLE_TYPE") } returns type
    return rs
}

/**
 * One Redis container shared by this module's integration tests — the singleton pattern
 * `dag`'s RedisSupport established (one image startup, Ryuk reaps it at JVM exit).
 */
object TestRedis {
    /**
     * The two client bounds EVERY factory this object builds carries — the production posture,
     * not a test convenience (#482). Before this lane, `LettuceConnectionFactory(config)` built
     * Lettuce's own defaults (60 s per command), which is precisely the production defect: with
     * Redis stopped, the limiter's fail-closed refusal arrived only after Lettuce gave up.
     * application.yml ships the same two defaults (`${DATAPIPELINES_REDIS_COMMAND_TIMEOUT:2s}` /
     * `${DATAPIPELINES_REDIS_CONNECT_TIMEOUT:2s}`, bound by RedisClientProperties), and
     * [TestRedisDefaultsTest] goes red when either side changes alone. The stopped-Redis
     * cases in `WebPersistenceIntegrationTest` derive their wall-clock bounds from
     * [COMMAND_TIMEOUT], so a slower default widens the bound honestly.
     */
    val COMMAND_TIMEOUT: Duration = Duration.ofSeconds(2)
    val CONNECT_TIMEOUT: Duration = Duration.ofSeconds(2)

    private val container: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(IMAGE))
            // No snapshots: with save points, the FLUSHALL in [flush] writes one before it answers (#1384).
            .withCommand("redis-server", "--save", "", "--appendonly", "no")
            .withExposedPorts(PORT)
            .also { it.start() }
    }

    /** A live [StringRedisTemplate] against the shared container. */
    fun template(): StringRedisTemplate {
        val config = RedisStandaloneConfiguration(container.host, container.getMappedPort(PORT))
        val factory = LettuceConnectionFactory(config, clientConfiguration()).apply { afterPropertiesSet() }
        return StringRedisTemplate(factory).apply { afterPropertiesSet() }
    }

    /** Wipes the keyspace between tests so one suite's keys cannot satisfy another's assertion. */
    fun flush(template: StringRedisTemplate) {
        template.connectionFactory?.getConnection()?.use { it.serverCommands().flushAll() }
    }

    /** Files in the server's data directory: a snapshot leaves `dump.rdb` here (#1384). */
    fun dataFiles(): List<String> =
        container
            .execInContainer("ls", "-A", "/data")
            .also { result -> check(result.exitCode == 0) { "ls /data failed: ${result.stderr}" } }
            .stdout
            .lines()
            .filter { it.isNotBlank() }

    /**
     * A THROWAWAY container plus a template on it, for the one kind of test whose subject is
     * Redis **going away** (083 §A: the limiter's fail-closed refusal).
     *
     * Deliberately NOT the shared container: stopping that one would take every other suite in
     * this test JVM down with it, and a fixture that can break its neighbours is worse than the
     * flake it was meant to remove. The caller stops it — [Disposable.close] is idempotent, so a
     * test that already stopped it to provoke the outage can still close it in a `finally`.
     */
    fun disposable(): Disposable {
        val container =
            GenericContainer(DockerImageName.parse(IMAGE))
                .withExposedPorts(PORT)
                .also { it.start() }
        val config = RedisStandaloneConfiguration(container.host, container.getMappedPort(PORT))
        val factory = LettuceConnectionFactory(config, clientConfiguration()).apply { afterPropertiesSet() }
        return Disposable(container, StringRedisTemplate(factory).apply { afterPropertiesSet() })
    }

    /**
     * The client configuration every web test factory builds with: the two production bounds above.
     * The two-argument `LettuceConnectionFactory` constructor is the ONLY way to set them — the
     * one-argument form used before #482 silently fell back to Lettuce's 60 s command default.
     * The command timeout rides the builder directly; the connect timeout has no builder method,
     * so it goes through `SocketOptions` — the same mechanism RedisClientConfiguration uses
     * for the production `datapipelines.redis.connect-timeout` binding.
     */
    internal fun clientConfiguration(): LettuceClientConfiguration =
        LettuceClientConfiguration
            .builder()
            .commandTimeout(COMMAND_TIMEOUT)
            .clientOptions(
                ClientOptions
                    .builder()
                    .socketOptions(
                        SocketOptions
                            .builder()
                            .connectTimeout(CONNECT_TIMEOUT)
                            .build(),
                    ).build(),
            ).build()

    /** A private Redis and the template on it; [close] stops the container. */
    class Disposable(
        private val container: GenericContainer<*>,
        val template: StringRedisTemplate,
    ) : AutoCloseable {
        /** Stops the server under the template — what makes the next command a `DataAccessException`. */
        fun stopServer() {
            if (container.isRunning) container.stop()
        }

        override fun close() = stopServer()
    }

    private const val IMAGE = "redis:7-alpine"
    private const val PORT = 6379
}

/**
 * An `SseEmitter` whose frames a test can read. Spring's `ResponseBodyEmitter.Handler` — the
 * intended capture point — is package-private, and `SseEmitter.send(SseEventBuilder)` calls
 * `super.send(...)`, which bypasses subclass overrides of the `Set` overload. The one virtual
 * method every send in this module funnels through is the `SseEventBuilder` overload, so that is
 * the capture point.
 */
class CapturingSseEmitter : SseEmitter(0L) {
    private val frames = ConcurrentLinkedQueue<String>()
    val completed = CountDownLatch(1)

    /** #324 — the error-completion twin of [completed]: a `completeWithError` lands here. */
    val errorCompleted = CountDownLatch(1)

    private val errors = ConcurrentLinkedQueue<Throwable>()

    /** When set, the next send throws it — the dropped-client signal a servlet container gives. */
    @Volatile var failNextSendWith: IOException? = null

    override fun send(builder: SseEventBuilder) {
        failNextSendWith?.let { throw it }
        builder.build().forEach { frames.add(it.data.toString()) }
    }

    override fun complete() {
        completed.countDown()
        super.complete()
    }

    override fun completeWithError(ex: Throwable) {
        errors.add(ex)
        errorCompleted.countDown()
        super.completeWithError(ex)
    }

    /** The captured frame fragments. */
    fun frames(): List<String> = frames.toList()

    /** The `event:` names captured, in order. */
    fun eventNames(): List<String> = frames().mapNotNull { EVENT_REGEX.find(it)?.groupValues?.get(1) }

    /** The `id:` values captured, in order. */
    fun eventIds(): List<String> = frames().mapNotNull { ID_REGEX.find(it)?.groupValues?.get(1) }

    /** The throwable the emitter was completed with — the error-completion's cause (#324). */
    fun error(): Throwable? = errors.peek()

    private companion object {
        val EVENT_REGEX = Regex("""event: ?(\w+)""")
        val ID_REGEX = Regex("""id: ?(\d+)""")
    }
}

/**
 * A REAL [co.datapipelines.pipeline.PipelineService] over a suite's own mocked collaborators
 * (056).
 *
 * The pipeline controllers take the service rather than the repository now. Building it here from
 * the SAME mocks a suite already stubs is what kept the round's promise that no REST or UI test
 * assertion changed: `every { repository.findById(…) } returns …` still fires, because the service
 * is a thin composition over exactly those repository calls.
 */
fun pipelineServiceOver(
    pipelines: co.datapipelines.pipeline.PipelineRepository,
    validator: co.datapipelines.pipeline.PipelineValidator =
        io.mockk.mockk {
            // These default fixtures contain no managed-lake writes; feature tests supply real registry facts.
            io.mockk.every { writesManagedLake(any(), any()) } returns false
        },
    authoring: co.datapipelines.pipeline.AuthoringGuard = co.datapipelines.pipeline.AuthoringGuard(true),
): co.datapipelines.pipeline.PipelineService =
    co.datapipelines.pipeline.PipelineService(
        pipelines = pipelines,
        validator = validator,
        drafts = co.datapipelines.pipeline.PipelineDraftService(pipelines, authoring),
        releases =
            co.datapipelines.pipeline.PipelineReleaseService(
                pipelines,
                validator,
                authoring,
                dashboards = NO_DASHBOARDS,
                endpointVersions = NO_API_VERSION_PINS,
                schedules = NO_SCHEDULE_PINS,
            ),
        authoring = authoring,
        // 101: the entity purge's port — empty offer (this helper's callers pin no templates).
        draftTemplates = NO_EXCLUSIVE_DRAFT_TEMPLATES,
        dashboards = NO_DASHBOARDS,
        endpointVersions = NO_API_VERSION_PINS,
        schedules = NO_SCHEDULE_PINS,
        coordination = NO_RELEASES,
    )

/**
 * #877 §E.3 — the pipeline service's release coordinator for a construction that never releases: since the native
 * release was retired the service has no release path without a coordinator, so a release here is a bug in the test,
 * and it says so. A test that releases wires the real coordinator (`web/release`'s `NativeReleaseWorld`).
 */
val NO_RELEASES =
    co.datapipelines.pipeline.release.PipelineReleaseCoordination {
        error("this test never releases a pipeline: it wired NO_RELEASES")
    }

/** #320 — the pipeline service's dashboard port with no dashboards: explicit, the port has no default. */
val NO_DASHBOARDS =
    object : co.datapipelines.pipeline.PipelineVersionConsumers {
        override fun liveVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
            version: Int,
        ) = emptyList<co.datapipelines.pipeline.DashboardPin>()

        override fun anyVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
        ) = emptyList<co.datapipelines.pipeline.DashboardPin>()
    }

/** #786 B.4 — the pipeline service's API-version port with no API versions: explicit, the port has no default. */
val NO_API_VERSION_PINS =
    object : co.datapipelines.pipeline.EndpointVersionConsumers {
        override fun liveVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
            version: Int,
        ) = emptyList<co.datapipelines.pipeline.EndpointVersionPin>()

        override fun anyVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
        ) = emptyList<co.datapipelines.pipeline.EndpointVersionPin>()
    }

/** #786 B.4 — the pipeline service's schedule port with no schedules: explicit, the port has no default. */
val NO_SCHEDULE_PINS =
    object : co.datapipelines.pipeline.ScheduleConsumers {
        override fun liveVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
            version: Int,
        ) = emptyList<co.datapipelines.pipeline.SchedulePin>()

        override fun anyVersionPins(
            workspaceId: java.util.UUID,
            pipelineName: String,
        ) = emptyList<co.datapipelines.pipeline.SchedulePin>()

        override fun workspaceVersionPins(workspaceId: java.util.UUID) = emptyMap<String, List<co.datapipelines.pipeline.SchedulePin>>()
    }

/** The 101 entity-purge port with an always-empty offer — the fixture default. */
val NO_EXCLUSIVE_DRAFT_TEMPLATES =
    object : co.datapipelines.pipeline.ExclusiveDraftTemplates {
        override fun exclusiveIds(
            workspaceId: java.util.UUID,
            pipelineId: java.util.UUID,
        ) = emptyList<String>()

        override fun purge(
            workspaceId: java.util.UUID,
            templateId: String,
        ) = Unit
    }

/**
 * A [co.datapipelines.web.ui.PipelineBrowseModel] over [pipelines], with the runs/usage-side
 * collaborators as STRICT mocks by default.
 *
 * Strict is the right double here, and the reason is the inverse of the usual one: these five
 * were read by the detail pane's fill — removed with the pane (#401) — and by nothing else in
 * the list surface, so
 * a listing test that touches one has a bug and must go red. A relaxed mock would swallow
 * exactly that. A test that DOES exercise a tab passes its own real doubles.
 */
@Suppress("LongParameterList") // the model's own constructor, mirrored
fun pipelineBrowseModelOver(
    pipelines: co.datapipelines.pipeline.PipelineRepository,
    service: co.datapipelines.pipeline.PipelineService = pipelineServiceOver(pipelines),
    executions: co.datapipelines.executor.ExecutionRepository = io.mockk.mockk(),
    endpoints: co.datapipelines.application.endpoints.PublishedEndpointRepository = io.mockk.mockk(),
    datasources: co.datapipelines.pipeline.DatasourceRegistry = co.datapipelines.pipeline.DatasourceRegistry.EMPTY,
    actors: co.datapipelines.web.ui.ActorNames = anonymousActors(),
    runStats: co.datapipelines.web.ui.PipelineRunStats = io.mockk.mockk(),
    schedules: co.datapipelines.scheduler.ScheduleService = io.mockk.mockk(),
    dashboards: co.datapipelines.pipeline.PipelineVersionConsumers = NO_DASHBOARDS,
): co.datapipelines.web.ui.PipelineBrowseModel =
    co.datapipelines.web.ui
        .PipelineBrowseModel(service, pipelines, executions, endpoints, datasources, actors, runStats, schedules, dashboards)

/**
 * The templates twin of [pipelineBrowseModelOver], for the same reason. Since 178 the model
 * reads through the REAL `TemplateService` over the (usually mocked) repository: under the
 * all-visible lens the service delegates call for call, so a test's repository stubs keep
 * answering exactly as before.
 */
fun templateBrowseModelOver(
    templates: co.datapipelines.templates.TemplateRepository,
    usage: co.datapipelines.application.templates.TemplateUsage =
        io.mockk.mockk<co.datapipelines.application.templates.TemplateUsage>(relaxed = true),
    executions: co.datapipelines.executor.ExecutionRepository = io.mockk.mockk(),
    actors: co.datapipelines.web.ui.ActorNames = anonymousActors(),
): co.datapipelines.web.ui.TemplateBrowseModel =
    co.datapipelines.web.ui
        .TemplateBrowseModel(co.datapipelines.templates.TemplateService(templates), usage, executions, actors)

/**
 * 178 — the promoter lens every controller now takes, as the view every non-promoter gets:
 * `Everything`, at no cost. A test of the LENS builds its own (see `PromoterLensSweepTest`).
 */
val EVERYTHING_LENS: co.datapipelines.application.lens.PromoterLens =
    co.datapipelines.application.lens
        .PromoterLens { co.datapipelines.application.lens.LensedView.EVERYTHING }

/**
 * An [co.datapipelines.web.ui.ActorNames] that resolves NOBODY.
 *
 * The empty map is the production miss case — a user removed after stamping a version — so a
 * test that does not care who made a version still exercises the fallback the row renders,
 * rather than a mock that throws. A test that DOES care stubs its own names.
 */
fun anonymousActors(): co.datapipelines.web.ui.ActorNames =
    io.mockk.mockk<co.datapipelines.web.ui.ActorNames>().also {
        io.mockk.every { it.lookup(any()) } returns emptyMap()
    }
