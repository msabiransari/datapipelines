package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.micrometer.observation.Observation
import io.micrometer.observation.ObservationHandler
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.specification.RequestSpecification
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.MethodOrderer
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.TestMethodOrder
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.web.server.context.WebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.scheduling.annotation.ScheduledAnnotationBeanPostProcessor
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler
import org.springframework.scheduling.config.ScheduledTaskRegistrar
import org.springframework.scheduling.config.TaskManagementConfigUtils
import org.springframework.scheduling.config.TaskSchedulerRouter
import org.springframework.scheduling.support.ScheduledTaskObservationContext
import org.springframework.test.util.ReflectionTestUtils
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.Supplier

/**
 * #316 over the REAL application: every `@Scheduled` job ticks on the jobs' own scheduler thread
 * (`dp-scheduled`), never on the SSE log streamer's (`dp-sse-log`), so a stalled tick no longer
 * stalls a replay — and the jobs' scheduler stops after both shutdown drains.
 *
 * On PRIVATE containers, the `PersistenceRestartE2eTest` shape: the suite holds a table lock, waits
 * for the stale sweep's own `UPDATE` to queue behind it (read off `pg_stat_activity`, where only
 * this application runs), and closes the application — none of which the shared containers' other
 * suites may see, and none of which another application's sweep may satisfy.
 *
 * - **Which thread** — read off Spring's own observation of every `@Scheduled` execution
 *   (`tasks.scheduled.execution`, which Boot wires into the registrar): [TickRecorder] is an
 *   `ObservationHandler` bean, so it is registered before the first tick and sees each job's startup
 *   tick — the job's own execution, scheduled by Spring, never a call the test makes.
 * - **The replay during a stalled tick** — rest-api §10.3's replay of a finished execution, served
 *   while the sweep's tick waits on a held lock (the brief's "held table lock for 3 s"). Until #316
 *   the tick held `dp-sse-log` and the replay waited for the lock to go.
 * - **The sweep's statement bound** (#326) — the same held lock, held PAST the sweep's bound: the
 *   `UPDATE` is cancelled at the bound (`57014` on its failed-tick line) while the lock is still granted,
 *   and the next tick starts once it goes.
 * - **The shutdown order** — `shutdown.drain_complete` < every writer's `persistence.drained` <
 *   `shutdown.scheduled_jobs_stopped`, off the application's own log.
 *
 * The web module's `ScheduledJobsSchedulerTest` is the small-context twin (and the one that proves a
 * tick cannot START once the context is closing).
 *
 * #818d (dp-lake record §10 RULING 4, second amendment, item 5): the pool reaper alone left `dp-scheduled`
 * for a single-thread scheduler of its own, `dp-reaper` (`poolReaperTaskScheduler`, named on its
 * `@Scheduled`), so no sibling job's statement can delay a pass. The thread case pins both schedulers and
 * that the default is still `taskScheduler`; the shutdown case pins that the reaper's scheduler is
 * terminated by the time the application has closed.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation::class)
@ExtendWith(OutputCaptureExtension::class)
@Timeout(value = 5, unit = TimeUnit.MINUTES)
class ScheduledJobsSchedulerE2eTest {
    private val postgres: PostgreSQLContainer =
        PostgreSQLContainer("postgres:16-alpine").withDatabaseName("datapipelines_316").withUsername("dp").withPassword("dp")
    private val redis: GenericContainer<*> =
        GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withCommand("redis-server", "--maxmemory-policy", "noeviction")
            .withExposedPorts(REDIS_PORT)
    private val http = HttpClient.newHttpClient()
    private val mapper =
        com.fasterxml.jackson.databind
            .ObjectMapper()
    private lateinit var app: ConfigurableApplicationContext

    @BeforeAll
    fun start() {
        postgres.start()
        redis.start()
        DriverManager.getConnection(H2_URL, "sa", "sa").use { h2 ->
            h2.createStatement().execute("CREATE TABLE IF NOT EXISTS probe (id INT)")
            h2.createStatement().execute("INSERT INTO probe VALUES (1), (2)")
        }
        app = boot()
    }

    @AfterAll
    fun stop() {
        if (app.isActive) app.close()
        redis.stop()
        postgres.stop()
        oidc.close()
    }

    @Test
    @Order(1)
    fun `every scheduled job but the reaper ticks on dp-scheduled, the reaper alone on dp-reaper`() {
        val recorder = app.getBean(TickRecorder::class.java)
        awaitCondition("a startup tick of each job") { SCHEDULED_METHODS.all { job -> recorder.threadsOf(job).isNotEmpty() } }
        val observed = SCHEDULED_METHODS.associateWith { job -> recorder.threadsOf(job) }
        // Non-vacuity: the clue names the thread each job was actually observed on.
        withClue("the thread each job's ticks ran on, as Spring's observation saw them: $observed") {
            observed shouldBe
                SCHEDULED_METHODS.associateWith { job ->
                    setOf(
                        when (job) {
                            REAP -> REAPER_THREAD
                            READER -> "dp-reader-lease"
                            else -> JOBS_THREAD
                        },
                    )
                }
            // Every @Scheduled task the application runs, not just the ones named here.
            recorder.jobs() shouldBe SCHEDULED_METHODS
        }

        // The registrar's default is the `taskScheduler` bean — one thread — and the only bean wired to it
        // is Spring's @Scheduled processor (its router registers itself when it resolves the default).
        val scheduler = app.getBean(SCHEDULER_BEAN).shouldBeInstanceOf<ThreadPoolTaskScheduler>()
        val processor =
            app
                .getBean(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)
                .shouldBeInstanceOf<ScheduledAnnotationBeanPostProcessor>()
        val registrar = ReflectionTestUtils.getField(processor, "registrar").shouldBeInstanceOf<ScheduledTaskRegistrar>()
        val router = registrar.scheduler.shouldBeInstanceOf<TaskSchedulerRouter>()
        ReflectionTestUtils.getField(router, "defaultScheduler").shouldBeInstanceOf<Supplier<*>>().get() shouldBeSameInstanceAs scheduler
        scheduler.poolSize shouldBe 1
        processor.scheduledTasks.map { it.task.toString() }.toSet() shouldBe SCHEDULED_METHODS
        app.beanFactory.getDependentBeans(SCHEDULER_BEAN).toList() shouldBe
            listOf(TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME)

        // #818d: the reaper's own scheduler — one thread, a different bean from the default, which it never is.
        val reaperScheduler = app.getBean(REAPER_SCHEDULER_BEAN).shouldBeInstanceOf<ThreadPoolTaskScheduler>()
        (reaperScheduler === scheduler) shouldBe false
        reaperScheduler.poolSize shouldBe 1
        // Nothing but Spring's @Scheduled processor is wired to it: the reaper is the only task it runs (above).
        app.beanFactory
            .getDependentBeans(REAPER_SCHEDULER_BEAN)
            .filter { it != TaskManagementConfigUtils.SCHEDULED_ANNOTATION_PROCESSOR_BEAN_NAME }
            .shouldBeEmpty()
    }

    @Test
    @Order(2)
    fun `a replay is served in its own time while the stale sweep's tick waits on a held lock`() {
        seedAdmin()
        val port = portOf(app)
        registerDatasource(port)
        val (executionId, liveIds) = executeToEnd(port, pipeline(port))
        // Non-vacuity: the replay serves this execution's ids before anything is held.
        replay(port, executionId).second shouldBe liveIds

        val stalled = replayWhileTheSweepWaits(port, executionId)
        // The measurement itself, for the evidence log — a green run should show its number too.
        println("316 replay during a stalled sweep tick: $stalled")
        withClue("$stalled; the sweep's ticks ran on ${app.getBean(TickRecorder::class.java).threadsOf(SWEEP)}") {
            stalled.ids shouldBe liveIds
            // The stall was real: the sweep's UPDATE was still queued behind the lock when it was let go.
            stalled.sweepWaitingAtRelease shouldBe true
            // And the replay did not wait for it.
            stalled.servedWhileHeld shouldBe true
            stalled.elapsedMs shouldBeLessThan REPLAY_BOUND_MS
        }
    }

    /**
     * #326: the sweep's `UPDATE` carries a statement bound, so a lock that never goes no longer holds the
     * tick — and the `dp-scheduled` thread every job shares — for the lock's whole life. The lock is held
     * PAST the bound: the statement must leave `pg_stat_activity`'s lock waiters at the bound, with the
     * cancel's SQLState (`57014`) on the failed-tick line, while the lock is provably still granted; once
     * it goes, the next tick starts on its cadence. At #326's base (no bound) the `UPDATE` is still queued
     * at bound + slack, and the wait below names it.
     */
    @Test
    @Order(3)
    fun `the sweep's statement is cancelled at its bound while the lock is still held, and the next tick runs`(output: CapturedOutput) {
        val bounded = sweepCancelledWhileHeld(output)
        // The measurement itself, for the evidence log — a green run should show its numbers too.
        println("326 sweep statement bound under a held lock: $bounded")
        withClue("$bounded") {
            bounded.queuedToGoneMs shouldBeGreaterThanOrEqual TimeUnit.SECONDS.toMillis(SWEEP_BOUND_SECONDS - 1)
            bounded.queuedToGoneMs shouldBeLessThanOrEqual TimeUnit.SECONDS.toMillis(SWEEP_BOUND_SECONDS + BOUND_SLACK_SECONDS)
            // Cancelled while the lock was still granted — the bound, not a release, ended the statement.
            bounded.lockGrantedAtCancel shouldBe true
            bounded.failedLine shouldContain "sql_state=$CANCEL_SQL_STATE"
            // #321's rule holds on the cancel's line: the class and the SQLState, never the statement's text.
            bounded.failedLine shouldNotContain "UPDATE pipeline_executions"
            bounded.nextTickStarted shouldBe true
        }
    }

    @Test
    @Order(4)
    fun `on close the jobs' scheduler stops after the execution drain and every writer's drain`(output: CapturedOutput) {
        val reaperExecutor = app.getBean(REAPER_SCHEDULER_BEAN).shouldBeInstanceOf<ThreadPoolTaskScheduler>().scheduledExecutor
        val readerExecutor = app.getBean("readerLeaseTaskScheduler").shouldBeInstanceOf<ThreadPoolTaskScheduler>().scheduledExecutor
        app.close()
        readerExecutor.isTerminated shouldBe true
        val log = output.out
        val executionDrain = log.indexOf("event=shutdown.drain_complete")
        val drained = WRITERS.map { writer -> log.indexOf("event=persistence.drained writer=$writer") }
        val stopped = log.indexOf("event=shutdown.scheduled_jobs_stopped")
        withClue("the application's own shutdown log, in order: drain $executionDrain, writers $drained, scheduler $stopped") {
            (executionDrain >= 0) shouldBe true
            drained.filter { it <= executionDrain }.shouldBeEmpty()
            drained.filter { it >= stopped }.shouldBeEmpty()
            log.contains("event=shutdown.scheduled_jobs_stopped thread=$JOBS_THREAD") shouldBe true
            log.contains("event=shutdown.scheduled_jobs_incomplete") shouldBe false
            // #818d: the reaper's scheduler stops in the same phase, with its own bounded await.
            reaperExecutor.isTerminated shouldBe true
        }
    }

    // ------------------------------------------------------------------ the stalled tick

    private data class StalledReplay(
        val elapsedMs: Long,
        val ids: List<Int>,
        val servedWhileHeld: Boolean,
        val sweepWaitingAtRelease: Boolean,
    )

    /**
     * Holds `SHARE` on `pipeline_executions` — it blocks the sweep's `UPDATE` and leaves every
     * `SELECT` (the replay's authority checks) alone — waits for the sweep's own statement to queue
     * behind it, then replays while a timer lets the lock go [HOLD_MS] later. The release is on its
     * own thread, never after the replay returns: with the tick on the replay's thread (the defect)
     * the replay can only finish once the lock goes, and that must read as a slow replay, not a hang.
     */
    private fun replayWhileTheSweepWaits(
        port: Int,
        executionId: String,
    ): StalledReplay =
        connection().use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE pipeline_executions IN SHARE MODE") }
            // The sweep ticks every 15 s: its next UPDATE queues behind the lock within one cadence.
            // Polled on its own connection — pg_stat_activity inside a transaction is a frozen snapshot.
            connection().use { watcher ->
                awaitCondition("the sweep's UPDATE waiting on the lock", SWEEP_WAIT_SECONDS) { sweepWaiting(watcher) }
            }
            val released = CountDownLatch(1)
            val waitingAtRelease = AtomicBoolean(false)
            val releaser =
                Thread {
                    Thread.sleep(HOLD_MS)
                    waitingAtRelease.set(connection().use { sweepWaiting(it) })
                    lock.rollback()
                    released.countDown()
                }.apply { start() }
            val (elapsedMs, ids) = replay(port, executionId)
            val servedWhileHeld = released.count == 1L
            releaser.join()
            StalledReplay(elapsedMs, ids, servedWhileHeld, waitingAtRelease.get())
        }

    private data class BoundedSweep(
        val queuedToGoneMs: Long,
        val heldMs: Long,
        val lockGrantedAtCancel: Boolean,
        val failedLine: String,
        val nextTickStarted: Boolean,
    )

    /**
     * Holds the same `SHARE` lock as [replayWhileTheSweepWaits], waits for the sweep's `UPDATE` to queue,
     * then keeps holding while it waits — up to the bound plus [BOUND_SLACK_SECONDS] — for the statement to
     * leave the lock waiters AND the failed-tick line to carry `57014`. Only then is the lock let go, and the
     * sweep's next tick awaited ([SWEEP_CADENCE_SECONDS] after the cancelled one ended, `fixedDelay`).
     */
    private fun sweepCancelledWhileHeld(output: CapturedOutput): BoundedSweep {
        val recorder = app.getBean(TickRecorder::class.java)
        val logFrom = output.out.length
        return connection().use { lock ->
            lock.autoCommit = false
            lock.createStatement().use { it.execute("LOCK TABLE pipeline_executions IN SHARE MODE") }
            val heldAt = System.nanoTime()
            connection().use { watcher ->
                awaitCondition("the sweep's UPDATE waiting on the lock", SWEEP_WAIT_SECONDS) { sweepWaiting(watcher) }
                val queuedAt = System.nanoTime()
                val goneAt = awaitCancelWhileHeld(watcher, output, logFrom)
                val granted = shareLockGranted(watcher)
                val ticksAtCancel = recorder.countOf(SWEEP)
                lock.rollback()
                val heldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - heldAt)
                val nextTick =
                    runCatching {
                        awaitCondition("the sweep's next tick after the lock went", SWEEP_CADENCE_SECONDS + BOUND_SLACK_SECONDS) {
                            recorder.countOf(SWEEP) > ticksAtCancel
                        }
                    }.isSuccess
                BoundedSweep(
                    queuedToGoneMs = TimeUnit.NANOSECONDS.toMillis(goneAt - queuedAt),
                    heldMs = heldMs,
                    lockGrantedAtCancel = granted,
                    failedLine = requireNotNull(sweepFailedLine(output, logFrom)),
                    nextTickStarted = nextTick,
                )
            }
        }
    }

    /**
     * Waits, up to the bound plus [BOUND_SLACK_SECONDS], for the queued `UPDATE` to leave the lock waiters
     * AND the `57014` line to be logged; returns when the statement was first seen gone. A red run's
     * message says which of the two never happened.
     */
    private fun awaitCancelWhileHeld(
        watcher: Connection,
        output: CapturedOutput,
        logFrom: Int,
    ): Long {
        var goneAt = 0L
        try {
            awaitCondition(
                "the sweep's UPDATE cancelled at its bound (gone from the lock waiters, sql_state=$CANCEL_SQL_STATE logged) " +
                    "while the lock is still held",
                SWEEP_BOUND_SECONDS + BOUND_SLACK_SECONDS,
            ) {
                if (goneAt == 0L && !sweepWaiting(watcher)) goneAt = System.nanoTime()
                goneAt != 0L && sweepFailedLine(output, logFrom) != null
            }
        } catch (e: IllegalStateException) {
            val statement = if (sweepWaiting(watcher)) "was STILL waiting on the lock" else "had gone"
            val line = if (sweepFailedLine(output, logFrom) == null) "never logged" else "logged"
            throw IllegalStateException("${e.message}; at the deadline the UPDATE $statement and the $CANCEL_SQL_STATE line was $line", e)
        }
        return goneAt
    }

    /** The application's own failed-sweep line carrying the cancel's SQLState, logged after [from]. */
    private fun sweepFailedLine(
        output: CapturedOutput,
        from: Int,
    ): String? =
        output.out
            .substring(from)
            .lineSequence()
            .firstOrNull { it.contains("event=execution.sweep_failed") && it.contains("sql_state=$CANCEL_SQL_STATE") }

    private fun shareLockGranted(connection: Connection): Boolean =
        connection
            .prepareStatement(
                "SELECT count(*) FROM pg_locks l JOIN pg_class c ON c.oid = l.relation " +
                    "WHERE c.relname = 'pipeline_executions' AND l.mode = 'ShareLock' AND l.granted",
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getInt(1) > 0
                }
            }

    private fun sweepWaiting(connection: Connection): Boolean =
        connection
            .prepareStatement(
                "SELECT count(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock' " +
                    "AND query LIKE 'UPDATE pipeline_executions%' AND query LIKE '%SET status = CASE WHEN commit_confirmed_at%'",
            ).use { statement ->
                statement.executeQuery().use { rows ->
                    rows.next()
                    rows.getInt(1) > 0
                }
            }

    // ------------------------------------------------------------------ the application

    /** Spring's observation of each `@Scheduled` execution → the thread it ran on, per job. */
    class TickRecorder : ObservationHandler<ScheduledTaskObservationContext> {
        private val ticks = ConcurrentLinkedQueue<Pair<String, String>>()

        override fun supportsContext(context: Observation.Context): Boolean = context is ScheduledTaskObservationContext

        override fun onStart(context: ScheduledTaskObservationContext) {
            ticks += "${context.targetClass.name}.${context.method.name}" to Thread.currentThread().name
        }

        fun threadsOf(job: String): Set<String> = ticks.filter { it.first == job }.map { it.second }.toSet()

        fun jobs(): Set<String> = ticks.map { it.first }.toSet()

        fun countOf(job: String): Int = ticks.count { it.first == job }
    }

    /** The recorder as a bean, so Boot registers it with the observation registry before the first tick. */
    @Configuration(proxyBeanMethods = false)
    class TickRecorderConfiguration {
        @Bean
        fun tickRecorder(): TickRecorder = TickRecorder()
    }

    private fun boot(): ConfigurableApplicationContext {
        val properties =
            mapOf(
                "server.port" to "0",
                "management.server.port" to "0",
                "spring.datasource.url" to postgres.jdbcUrl,
                "spring.datasource.username" to postgres.username,
                "spring.datasource.password" to postgres.password,
                "datapipelines.redis.password" to "",
                "datapipelines.redis.host" to redis.host,
                "datapipelines.redis.port" to redis.getMappedPort(REDIS_PORT).toString(),
                "datapipelines.jwt.secret" to JWT_SECRET,
                "datapipelines.db.encryption-key" to ENCRYPTION_KEY,
                "datapipelines.auth.oidc.providers[0].name" to "google",
                "datapipelines.auth.oidc.providers[0].client-id" to "test-google-client-id",
                "datapipelines.auth.oidc.providers[0].client-secret" to "test-google-client-secret",
                "datapipelines.auth.oidc.providers[0].issuer-uri" to oidc.issuer,
                "datapipelines.auth.oidc.providers[0].display-name" to "Test google",
                "datapipelines.auth.base-url" to "http://localhost:8080",
                // #818: the freshness tick's startup tick must land inside the await (its default is 60 s).
                "datapipelines.lake.reads.freshness-tick-seconds" to "1",
            )
        // As command-line arguments, NOT builder `properties(...)` — PersistenceRestartE2eTest says why.
        return SpringApplicationBuilder(DatapipelinesApplication::class.java, TickRecorderConfiguration::class.java)
            .run(*properties.map { (k, v) -> "--$k=$v" }.toTypedArray())
    }

    private fun portOf(context: ConfigurableApplicationContext): Int =
        checkNotNull((context as WebServerApplicationContext).webServer) { "a started servlet context has a web server" }.port

    private fun connection(): Connection = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password)

    private fun seedAdmin() {
        connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                            "('$ADMIN', '$ADMIN_EMAIL', 'Scheduler 316', 'test', 'scheduler-316', TRUE, TRUE)",
                    ),
                )
                statement.execute(
                    "INSERT INTO workspace_members (workspace_id, user_id, role) " +
                        "VALUES ('$DEFAULT_WORKSPACE', '$ADMIN', 'workspace_admin')",
                )
            }
        }
    }

    private fun session(port: Int): RequestSpecification =
        given()
            .port(port)
            .header("Cookie", E2eSession.cookieHeader(SESSION))
            .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)

    private fun registerDatasource(port: Int) {
        session(port)
            .contentType(ContentType.JSON)
            .body(
                """{"name": "$DATASOURCE", "display_name": "316 scheduler", "dialect": "H2", """ +
                    """"jdbc_url": "$H2_URL", "username": "sa", "password": "sa"}""",
            ).`when`()
            .post("/api/v1/datasources")
            .then()
            .statusCode(201)
    }

    /** A template and a pipeline, both RELEASED; the pipeline's id (the PersistenceRestartE2eTest setup). */
    private fun pipeline(port: Int): String {
        session(port)
            .contentType(ContentType.JSON)
            .body(
                """{"id": "$TEMPLATE", "dialect": "H2", "display_name": "s", "description": "316 scheduler.", """ +
                    """"imports": [], "body": "SELECT id FROM probe"}""",
            ).`when`()
            .post("/api/v1/templates")
            .then()
            .statusCode(201)
        val templateHash =
            session(port)
                .queryParam("name", TEMPLATE)
                .`when`()
                .get("/api/v1/templates")
                .then()
                .extract()
                .jsonPath()
                .getString("data.body_hash")
        session(port)
            .contentType(ContentType.JSON)
            .header("If-Match", templateHash)
            .body("""{"name": "$TEMPLATE"}""")
            .`when`()
            .post("/api/v1/templates/release")
            .then()
            .statusCode(200)
        val created =
            session(port)
                .contentType(ContentType.JSON)
                .body(
                    """
                    {"schema_version": 1, "name": "$PIPELINE", "display_name": "s", "description": "316 scheduler.", "parameters": {},
                     "nodes": [{"id": "rows", "description": "rows", "type": "DQL", "source": "$DATASOURCE",
                                "template": {"id": "$TEMPLATE", "version": 1}, "depends_on": []}]}
                    """.trimIndent(),
                ).`when`()
                .post("/api/v1/pipelines")
                .then()
                .statusCode(201)
                .extract()
        val id = created.jsonPath().getString("data.id")
        session(port)
            .header("If-Match", created.jsonPath().getString("data.body_hash"))
            .`when`()
            .post("/api/v1/pipelines/$id/release")
            .then()
            .statusCode(200)
        return id
    }

    /** One REST execution read to the end of its live stream: its id and the `id:` sequence the stream carried. */
    private fun executeToEnd(
        port: Int,
        pipelineId: String,
    ): Pair<String, List<Int>> {
        val body =
            http
                .send(
                    HttpRequest
                        .newBuilder(URI.create("http://localhost:$port/api/v1/pipelines/$pipelineId/execute"))
                        .header("Cookie", E2eSession.cookieHeader(SESSION))
                        .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                        .header("Content-Type", "application/json")
                        .header("Accept", "text/event-stream")
                        .POST(HttpRequest.BodyPublishers.ofString("""{"parameters": {}}"""))
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).body()
        val executionId =
            E2eSse
                .parseEvents(body, mapper)
                .first { it.first == "execution_started" }
                .second["execution_id"]
                .asText()
        return executionId to ids(body)
    }

    /** rest-api §10.3's replay, read to its end: how long it took, and the `id:` sequence it served. */
    private fun replay(
        port: Int,
        executionId: String,
    ): Pair<Long, List<Int>> {
        val started = System.nanoTime()
        val body =
            http
                .send(
                    HttpRequest
                        .newBuilder(URI.create("http://localhost:$port/api/v1/executions/$executionId/events"))
                        .header("Cookie", E2eSession.cookieHeader(SESSION))
                        .header("Accept", "text/event-stream")
                        .timeout(Duration.ofSeconds(REPLAY_TIMEOUT_SECONDS))
                        .GET()
                        .build(),
                    HttpResponse.BodyHandlers.ofString(),
                ).body()
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) to ids(body)
    }

    private fun ids(body: String): List<Int> = body.lines().filter { it.startsWith("id:") }.map { it.removePrefix("id:").trim().toInt() }

    private fun awaitCondition(
        what: String,
        seconds: Long = AWAIT_SECONDS,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "not within $seconds s: $what" }
            Thread.sleep(POLL_MS)
        }
    }

    private companion object {
        const val REDIS_PORT = 6379
        const val SCHEDULER_BEAN = "taskScheduler"

        /** The spec's name (#316), a literal — never read back from the class under test. */
        const val JOBS_THREAD = "dp-scheduled"

        /** #818d: the reaper's own scheduler and thread (record §10 RULING 4, second amendment), literals. */
        const val REAPER_SCHEDULER_BEAN = "poolReaperTaskScheduler"
        const val REAPER_THREAD = "dp-reaper"
        const val REAP = "co.datapipelines.web.config.DatasourcePoolReaperScheduler.reap"
        const val SWEEP = "co.datapipelines.web.config.StaleExecutionSweepScheduler.sweep"
        const val READER = "co.datapipelines.web.config.ReaderLeaseKeeper.heartbeat"
        val SCHEDULED_METHODS =
            setOf(
                SWEEP,
                READER,
                REAP,
                "co.datapipelines.web.config.ExecutionEventRetentionScheduler.retain",
                // #10 L2: the dashboard refresh sweep — an approved `@Scheduled` home riding the same thread.
                "co.datapipelines.web.dashboards.runtime.DashboardRefreshSweepScheduler.sweep",
                // #818: the managed lake's freshness tick, booted at a one-second cadence below.
                "co.datapipelines.web.config.ManagedLakeFreshnessScheduler.tick",
                // #1286: internal write recovery on `dp-scheduled`; inactive (no statement) without a verified runtime.
                "co.datapipelines.web.config.WriteRecoveryScheduler.sweep",
                // #1349: Pages reservation recovery on `dp-scheduled`; reads nothing without enrolled continuity.
                "co.datapipelines.web.config.PagesRecoveryScheduler.sweep",
                // #1363: the managed settings are read again on `dp-scheduled`, each tick within its work budget.
                "co.datapipelines.web.configuration.ConfigurationReconciliationJob.reconcile",
            )
        val WRITERS = listOf("audit", "execution_events", "replay_log")

        /** The brief's held lock: three seconds. */
        const val HOLD_MS = 3_000L

        /** A replay of a handful of events, on a loaded box — far under the hold, which is the point. */
        const val REPLAY_BOUND_MS = 1_500L
        const val REPLAY_TIMEOUT_SECONDS = 30L
        const val SWEEP_WAIT_SECONDS = 30L

        /** #326's sweep statement bound — the issue's number, a literal; never read back from the class under test. */
        const val SWEEP_BOUND_SECONDS = 10L

        /** The sweep's cadence (`fixedDelay`, 15 s) — when the tick after a cancelled one starts. */
        const val SWEEP_CADENCE_SECONDS = 15L

        /** A loaded box's margin on either wait above. */
        const val BOUND_SLACK_SECONDS = 5L

        /** `query_canceled` — what Postgres reports for a statement cancelled at its JDBC `queryTimeout`. */
        const val CANCEL_SQL_STATE = "57014"
        const val AWAIT_SECONDS = 20L
        const val POLL_MS = 50L
        val RUN_ID: String = Integer.toHexString(SecureRandom().nextInt(0x10000))
        val DATASOURCE = "h2-316-$RUN_ID"
        val H2_URL = "jdbc:h2:mem:p316_$RUN_ID;DB_CLOSE_DELAY=-1"
        val TEMPLATE = "test/p316_$RUN_ID.sql"
        val PIPELINE = "test/p316_$RUN_ID"
        val DEFAULT_WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val ADMIN: UUID = UUID.randomUUID()
        const val ADMIN_EMAIL = "scheduler-316@datapipelines.test"
        val JWT_SECRET: String = E2eSession.newSecret()
        val SESSION: String get() = E2eSession.jwt(JWT_SECRET, ADMIN.toString(), ADMIN_EMAIL)
        val ENCRYPTION_KEY: String = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
        val oidc = OidcDiscoveryStub()
    }
}
