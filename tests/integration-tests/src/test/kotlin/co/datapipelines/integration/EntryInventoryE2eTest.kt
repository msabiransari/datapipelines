package co.datapipelines.integration

import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * **Every entry point the application registers has a reviewed row, and every row a registration**
 * (security-assurance record §4, ratified B3/B5; lane 217a, A.1).
 *
 * The running application is read, never a list someone kept: the servlet container's own servlet
 * and filter registrations (with each filter's order from Spring Boot's sorted initializers), every
 * filter of every Spring Security chain in the order the chain runs them, every handler mapping, and
 * every `@Scheduled` task — and, from the PACKAGED jar booted as its own process, the sockets that
 * process listens on and the actuator endpoints its management port exposes. Each is compared BOTH
 * ways with auth.md §8.6's entry inventory: a registration with no row fails by name (somebody added
 * a filter, a servlet, a job or a listener nobody reviewed), and a row with no registration fails by
 * name (the doc promises a guard that is not there).
 *
 * Handler methods are not in that table: their contract is auth.md §7.6 (B3 — one reviewed table,
 * never two). The second test places every handler the application registers — from every module,
 * not only `web`'s, which is what `MatrixRowReachabilityTest` sees at build time — on the §7.6 row
 * of the permission it declares, or in §8.6.2's public contract; and every route §7.6 names must be
 * registered.
 *
 * ## §8.6.1's conditional table — a condition admits a registration or it does not (#838)
 * The conditional entry inventory's rows describe registrations a configuration condition admits
 * (`LakeSettlementScheduler#sweep`, `datapipelines.lake.enabled=true`). The DEFAULT profile must
 * hold none of them: this test fails if any conditional row's key is registered here. The
 * lake-enabled profile's half is `LakeEnabledEntryInventoryE2eTest`, which reads the same runtime
 * helpers (`EntryRuntime`).
 *
 * ## B5 — a job is not an entry point a request can reach
 * Every scheduled row must say "reachable from a request: no", and no scheduled task's bean may be a
 * handler bean. `ArchitectureGuardTest` carries the source half: no transport imports a job.
 *
 * ## Non-vacuity
 * The counts per family are printed (`event=entry.inventory …`) and floored; a family whose
 * discovery found nothing fails rather than agreeing with an empty table.
 */
class EntryInventoryE2eTest : SharedOneProviderOidcE2eBase() {
    @Autowired
    private lateinit var context: ApplicationContext

    private val doc = RoleMatrixDocE2e.read()
    private val inventory = EntryContract.inventory(doc)
    private val conditionalInventory = EntryContract.conditionalInventory(doc)

    @Test
    fun `every registration the running application holds has an inventory row - and every row a registration`() {
        val runtime =
            EntryRuntime.servlets(context) + EntryRuntime.filters(context) + EntryRuntime.securityChain(context) +
                EntryRuntime.handlerMappings(context) + EntryRuntime.scheduledTasks(context) + EntryRuntime.schedulerTasks(context)
        val documented = inventory.filter { it.family in IN_CONTEXT_FAMILIES }

        val counts = runtime.groupingBy { it.family }.eachCount()
        println("event=entry.inventory ${IN_CONTEXT_FAMILIES.joinToString(" ") { "$it=${counts[it] ?: 0}" }}")
        println(runtime.joinToString("\n") { "event=entry.inventory.row ${it.key}" })

        // Joined into ONE string (the role walk's rule): a collection assertion prints its first
        // element and elides the rest, and the point of an inventory's failure is the LIST.
        withClue("registrations with no auth.md §8.6.1 row — an entry point nobody reviewed") {
            (runtime.map { it.key } - documented.map { it.key }.toSet()).joinToString("\n") shouldBe ""
        }
        withClue("auth.md §8.6.1 rows with no registration — the doc promises an entry that is not there") {
            (documented.map { it.key } - runtime.map { it.key }.toSet()).joinToString("\n") shouldBe ""
        }
        documented.filter { it.purpose.isBlank() || it.bounded.isBlank() }.map { it.key }.shouldBeEmpty()

        // #838: a conditional row describes a registration its condition must admit — the default
        // profile, whose boot never sets the condition's property, must hold NONE of them.
        withClue(
            "conditional entry inventory rows registered in the default profile — a conditional entry appeared without its condition",
        ) {
            conditionalInventory.map { it.key }.intersect(runtime.map { it.key }.toSet()).joinToString("\n") shouldBe ""
        }

        counts.getOrDefault("servlet", 0) shouldBeGreaterThanOrEqual SERVLET_FLOOR
        counts.getOrDefault("filter", 0) shouldBeGreaterThanOrEqual FILTER_FLOOR
        counts.getOrDefault("security-chain", 0) shouldBeGreaterThanOrEqual SECURITY_CHAIN_FLOOR
        counts.getOrDefault("handler-mapping", 0) shouldBeGreaterThanOrEqual HANDLER_MAPPING_FLOOR
        counts.getOrDefault("scheduled", 0) shouldBeGreaterThanOrEqual SCHEDULED_FLOOR
        counts.getOrDefault("scheduler-task", 0) shouldBeGreaterThanOrEqual SCHEDULER_TASK_FLOOR
    }

    @Test
    fun `every handler is placed - on its permission's §7-6 row or in the §8-6-2 public contract - and every placed route exists`() {
        val handlers = EntryDiscovery.handlerMethods(context)
        val rows = RoleMatrixDocE2e.permissionRows(doc)
        val businessOnly = EntryDiscovery.businessOnlyPermissions
        val publicHandlers = EntryContract.publicContract(doc).flatMap { it.handlers }.toSet()

        val leakedBusiness =
            handlers
                .filter { it.permission in businessOnly }
                .map { "${it.method} ${EntryDiscovery.canonical(it.pattern)} ${it.handler} (${it.permission})" }
        val unplaced =
            handlers.mapNotNull { h ->
                val route = "${h.method} ${EntryDiscovery.canonical(h.pattern)}"
                val placed =
                    if (h.public) {
                        "$route ${h.handler}" in publicHandlers
                    } else {
                        h.permission != null && route in rows[h.permission]?.routes.orEmpty()
                    }
                if (placed) null else "$route ${h.handler} (${h.permission ?: if (h.public) "public" else "no permission"})"
            }
        val registered =
            handlers
                .filterNot { it.public }
                .flatMap { h -> h.verbs.map { "${h.permission} $it ${EntryDiscovery.canonical(h.pattern)}" } }
                .toSet()
        val phantom =
            rows
                .filterKeys { it !in businessOnly }
                .flatMap { (permission, cells) -> cells.routes.map { "$permission $it" } }
                .filterNot { it in registered }

        println("event=entry.inventory.handlers total=${handlers.size} public=${handlers.count { it.public }}")
        withClue("Business-only handlers registered while datapipelines.business.enabled=false") {
            leakedBusiness.joinToString("\n") shouldBe ""
        }
        withClue("handlers placed on no §7.6 row and in no §8.6.2 row") { unplaced.joinToString("\n") shouldBe "" }
        withClue("§7.6 routes (permission VERB pattern) no registered handler declares") { phantom.joinToString("\n") shouldBe "" }
        handlers.size shouldBeGreaterThanOrEqual HANDLER_FLOOR
    }

    @Test
    fun `no scheduled job is reachable from a request - B5`() {
        val jobs = inventory.filter { it.family == "scheduled" || it.family == "scheduler-task" }
        withClue("scheduled rows that say 'reachable from a request: yes' — a job is not an entry point (B5)") {
            jobs.filter { it.reachable }.map { it.key }.shouldBeEmpty()
        }
        val handlerTypes = EntryRuntime.handlerBeanTypes(context)
        val reachable = EntryRuntime.scheduledTargets(context).filter { target -> handlerTypes.any { it.isAssignableFrom(target) } }
        withClue("@Scheduled targets that are also request handlers") { reachable.map { it.name }.shouldBeEmpty() }
        // #9: a db-scheduler task bean is a job too — never a request handler.
        val taskBeans = EntryRuntime.schedulerTaskBeanTypes(context)
        withClue("db-scheduler task beans that are also request handlers") {
            taskBeans.filter { task -> handlerTypes.any { it.isAssignableFrom(task) } }.map { it.name }.shouldBeEmpty()
        }
        jobs.size shouldBeGreaterThanOrEqual SCHEDULED_FLOOR + SCHEDULER_TASK_FLOOR
    }

    /**
     * The packaged jar as its own process — the only honest subject for "what does this application
     * listen on": the test JVM holds every cached context's server at once. Its sockets are read from
     * `/proc/<pid>/fd` (the socket inodes it owns) joined with `/proc/<pid>/net/tcp{,6}` (LISTEN
     * rows), so another process's listener on the same box can never be counted as the app's.
     */
    @Test
    fun `the packaged app listens only on its declared ports and addresses - and exposes only its declared actuator endpoints`() {
        val session = seedObserver()
        assertProcessInventory(PackagedApp.boot().use { app -> app.listeningRows() + app.actuatorRows(session) })
    }

    /**
     * #1260: a port chosen here is released before the child binds it, so another process can take
     * it. Both server ports are collided in turn, and the held application port belongs to a
     * responder that answers `/health` with UP: readiness read from HTTP alone would accept it.
     */
    @Test
    fun `the packaged app retries on fresh ports when a chosen port is taken before bind - ignores a foreign health responder`() {
        val session = seedObserver()
        val foreignHealthHits = AtomicInteger(0)
        val foreignServer = HttpServer.create(InetSocketAddress(LOOPBACK, 0), 0)
        foreignServer.createContext("/health") { exchange ->
            foreignHealthHits.incrementAndGet()
            val body = """{"status":"UP"}""".toByteArray()
            exchange.sendResponseHeaders(HTTP_OK, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        foreignServer.start()
        try {
            ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { occupiedMgmt ->
                val ports = CollidingPorts(foreignServer.address.port, occupiedMgmt.localPort)
                leavesNoLog {
                    PackagedApp.boot(choosePorts = ports::choose, onRetry = ports::record).use { app ->
                        println("event=entry.inventory.boot attempts=${ports.attempts} foreignHealthHits=${foreignHealthHits.get()}")
                        withClue("/health requests sent to a listener the child does not own") { foreignHealthHits.get() shouldBe 0 }
                        ports.assertBothCollided()
                        assertProcessInventory(app.listeningRows() + app.actuatorRows(session))
                    }
                }
            }
        } finally {
            foreignServer.stop(0)
        }
    }

    @Test
    fun `a packaged app startup failure for any reason other than a port collision fails on the first attempt without retry`() {
        var attempts = 0
        val retries = mutableListOf<PackagedApp.RetryEvent>()
        val err =
            shouldThrow<IllegalStateException> {
                PackagedApp
                    .boot(
                        choosePorts = {
                            attempts++
                            PackagedApp.freePorts()
                        },
                        envOverrides = NO_JWT_SECRET,
                        onRetry = retries::add,
                    ).close()
            }
        attempts shouldBe 1
        retries.shouldBeEmpty()
        err.message shouldContain MISSING_JWT_SECRET
        err.message shouldNotContain "did not become healthy"
    }

    @Test
    fun `port-collision retry stops at maxAttempts - keeps diagnostics past LOG_TAIL - cleans up errors - handles mid-scan child exit`() {
        assertRetryBudgetIsExact()
        assertCollisionClassifierIsPortBound()
        assertFaultExcerptKeepsTheViolation()
        assertSetupErrorsAreCleanedUp()
        assertLivePollErrorIsCleanedUp()
        assertPostSnapshotCallbackErrorPropagates()
        assertMidScanExitIsAChildExit()
    }

    /**
     * F1: the child can also exit AFTER a successful ownership poll — between `listening` returning
     * and the readiness probe. A child already dead at that point must be routed through the
     * child-exit classification on the same tick, never probed for health on ports it no longer
     * holds: once with both ports owned and the child killed here, once on the occupied-port
     * collision where the child dies on its own.
     */
    @Test
    fun `a child exit after a successful port-ownership snapshot skips the health probe and classifies the child log`() {
        assertPostSnapshotExitAfterBothPortsBoundSkipsHealthProbe()
        assertPostSnapshotPortCollisionExitClassifiesChildLog()
    }

    private fun assertRetryBudgetIsExact() {
        val loopback = InetAddress.getByName(LOOPBACK)
        ServerSocket(0, 1, loopback).use { first ->
            ServerSocket(0, 1, loopback).use { second ->
                val held = listOf(first.localPort, second.localPort)
                var attempts = 0
                leavesNoLog {
                    val err =
                        shouldThrow<IllegalStateException> {
                            PackagedApp
                                .boot(
                                    maxAttempts = held.size,
                                    choosePorts = { held[attempts++] to PackagedApp.freePortDistinctFrom(held.toSet()) },
                                ).close()
                        }
                    attempts shouldBe held.size
                    err.message shouldContain "after ${held.size} attempts"
                    err.message shouldContain "matchedPort=${second.localPort}"
                }
            }
        }
    }

    private fun assertCollisionClassifierIsPortBound() {
        fun classify(log: String) = PackagedApp.findPortInUseCollision(log, appPort = 33943, managementPort = 33944)

        val banner = "Port 33943 was already in use"
        val app = requireNotNull(classify("p".repeat(350) + " Web server failed to start. $banner.\n" + "x".repeat(LOG_TAIL + 500)))
        app.port shouldBe 33943
        app.matchedLine.length shouldBeLessThanOrEqual 300
        app.matchedLine shouldContain banner

        val management = requireNotNull(classify("PortInUseException: Port 33944 is already in use"))
        management.port shouldBe 33944

        listOf(
            "Port 9999 was already in use",
            "Port 339430 was already in use",
            "java.net.BindException: Address already in use",
            MISSING_JWT_SECRET,
        ).forEach { other -> withClue(other) { classify(other) shouldBe null } }
    }

    private fun assertFaultExcerptKeepsTheViolation() {
        val log = "Error: " + "e".repeat(1_200) + "\n" + "p".repeat(400) + " $MISSING_JWT_SECRET\n" + "x".repeat(LOG_TAIL + 500)
        val excerpt = PackagedApp.extractFaultExcerpt(log)
        excerpt.length shouldBeLessThanOrEqual 1_000
        excerpt shouldContain MISSING_JWT_SECRET
    }

    private fun assertSetupErrorsAreCleanedUp() {
        failsOnceAndCleansUp(IllegalArgumentException("synthetic post-log setup failure")) { choosePorts, failure ->
            PackagedApp.boot(choosePorts = choosePorts, afterLogAllocated = { throw failure })
        }

        val preWrapperPid = AtomicLong(0)
        failsOnceAndCleansUp(IllegalStateException("synthetic pre-wrapper failure")) { choosePorts, failure ->
            PackagedApp.boot(
                choosePorts = choosePorts,
                afterProcessLaunched = { child ->
                    preWrapperPid.set(child.pid())
                    throw failure
                },
            )
        }
        assertReaped(preWrapperPid.get())
    }

    /** A `/proc` read that fails while the child lives is a real error: no retry, and never "the child exited". */
    private fun assertLivePollErrorIsCleanedUp() {
        val polledPid = AtomicLong(0)
        failsOnceAndCleansUp(IOException("synthetic live proc failure")) { choosePorts, failure ->
            PackagedApp.boot(
                choosePorts = choosePorts,
                beforeSocketTableRead = { child, _ ->
                    polledPid.set(child.pid())
                    throw failure
                },
            )
        }
        assertReaped(polledPid.get())
    }

    /**
     * F2: `afterSocketTableRead` runs outside `pollOwnedPorts`'s `/proc` `IOException` catch, so an
     * `IOException` from the callback propagates unchanged through `release` cleanup — both after the
     * child exits inside the callback (never turned into `ChildExited`) and while the child is live.
     */
    private fun assertPostSnapshotCallbackErrorPropagates() {
        val exitedPid = AtomicLong(0)
        val exitedInHook = AtomicBoolean(false)
        failsOnceAndCleansUp(IOException("synthetic post-snapshot callback failure after exit")) { choosePorts, failure ->
            PackagedApp.boot(
                choosePorts = choosePorts,
                afterSocketTableRead = { child, _, deadlineMs ->
                    exitedPid.set(child.pid())
                    child.destroyForcibly()
                    val remainingMs = deadlineMs - System.currentTimeMillis()
                    check(remainingMs > 0L && child.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                        "post-snapshot callback setup: child did not exit before deadline (remainingMs=$remainingMs)"
                    }
                    exitedInHook.set(true)
                    throw failure
                },
            )
        }
        exitedInHook.get() shouldBe true
        assertReaped(exitedPid.get())

        val livePid = AtomicLong(0)
        failsOnceAndCleansUp(IOException("synthetic post-snapshot callback failure while live")) { choosePorts, failure ->
            PackagedApp.boot(
                choosePorts = choosePorts,
                afterSocketTableRead = { child, _, _ ->
                    livePid.set(child.pid())
                    throw failure
                },
            )
        }
        assertReaped(livePid.get())
    }

    /** The child is held until it has exited, after the poll's liveness check and before its socket table is opened. */
    private fun assertMidScanExitIsAChildExit() {
        val hookRan = AtomicBoolean(false)
        val childExitedInHook = AtomicBoolean(false)
        val err =
            shouldThrow<IllegalStateException> {
                PackagedApp
                    .boot(
                        maxAttempts = 1,
                        envOverrides = NO_JWT_SECRET,
                        beforeSocketTableRead = { child, deadlineMs ->
                            if (hookRan.compareAndSet(false, true)) {
                                val remainingMs = deadlineMs - System.currentTimeMillis()
                                check(remainingMs > 0L && child.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                                    "mid-scan setup: child did not exit before awaitHealthy deadline (remainingMs=$remainingMs)"
                                }
                                childExitedInHook.set(true)
                            }
                        },
                    ).close()
            }
        hookRan.get() shouldBe true
        childExitedInHook.get() shouldBe true
        err.message shouldContain "the jar died during boot"
        err.message shouldContain "datapipelines.jwt.secret is missing (set DATAPIPELINES_JWT_SECRET)"
    }

    /**
     * A complete two-port ownership snapshot is followed by the child's exit: `awaitHealthy` must
     * classify it on the SAME tick — no `/health` probe, no second snapshot, no retry on the non-port
     * exit — and the thrown diagnostic must carry the exit code and the child's own log.
     */
    private fun assertPostSnapshotExitAfterBothPortsBoundSkipsHealthProbe() {
        var attempts = 0
        var chosenPorts = 0 to 0
        val retries = mutableListOf<PackagedApp.RetryEvent>()
        val polls = AtomicInteger(0)
        val snapshotPoll = AtomicInteger(0)
        val attemptAtSnapshot = AtomicInteger(0)
        val observedSnapshot = AtomicReference<Set<Int>>(emptySet())
        val exitedCode = AtomicInteger(0)
        val healthProbes = AtomicInteger(0)
        leavesNoLog {
            val err =
                shouldThrow<IllegalStateException> {
                    PackagedApp
                        .boot(
                            choosePorts = {
                                attempts++
                                PackagedApp.freePorts().also { chosenPorts = it }
                            },
                            onRetry = retries::add,
                            beforeHealthProbe = { healthProbes.incrementAndGet() },
                            afterSocketTableRead = { child, ports, deadlineMs ->
                                val poll = polls.incrementAndGet()
                                val completeSnapshot =
                                    ports.containsAll(setOf(chosenPorts.first, chosenPorts.second)) &&
                                        snapshotPoll.compareAndSet(0, poll)
                                if (completeSnapshot) {
                                    attemptAtSnapshot.set(attempts)
                                    observedSnapshot.set(ports)
                                    child.destroyForcibly()
                                    val remainingMs = deadlineMs - System.currentTimeMillis()
                                    check(remainingMs > 0L && child.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                                        "post-snapshot exit: child did not exit before awaitHealthy deadline (remainingMs=$remainingMs)"
                                    }
                                    exitedCode.set(child.exitValue())
                                }
                            },
                        ).close()
                }
            snapshotPoll.get() shouldBeGreaterThanOrEqual 1
            observedSnapshot.get() shouldBe setOf(chosenPorts.first, chosenPorts.second)
            withClue("/health probes sent after child exited post-snapshot") { healthProbes.get() shouldBe 0 }
            polls.get() shouldBe snapshotPoll.get()
            attempts shouldBe attemptAtSnapshot.get()
            retries.size shouldBe attempts - 1
            val diedDuringBoot =
                "the jar died during boot (attempt ${attemptAtSnapshot.get()}/${PackagedApp.MAX_BOOT_ATTEMPTS}, " +
                    "exit=${exitedCode.get()},"
            err.message shouldContain diedDuringBoot
            err.message shouldContain "Tomcat started on port ${chosenPorts.first}"
        }
    }

    /**
     * An occupied-port launch whose ownership poll succeeds before the child dies on the collision:
     * `awaitHealthy` must classify the exit on poll 1 — no probe, no second snapshot — and the child's
     * own "already in use" diagnostic, matched port and exit code stay in the thrown error.
     */
    private fun assertPostSnapshotPortCollisionExitClassifiesChildLog() {
        ServerSocket(0, 1, InetAddress.getByName(LOOPBACK)).use { occupied ->
            val occupiedPort = occupied.localPort
            var attempts = 0
            val polls = AtomicInteger(0)
            val snapshotTaken = AtomicBoolean(false)
            val childExitedInHook = AtomicBoolean(false)
            val exitedCode = AtomicInteger(-1)
            val healthProbes = AtomicInteger(0)
            leavesNoLog {
                val err =
                    shouldThrow<IllegalStateException> {
                        PackagedApp
                            .boot(
                                maxAttempts = 1,
                                choosePorts = {
                                    attempts++
                                    occupiedPort to PackagedApp.freePortDistinctFrom(setOf(occupiedPort))
                                },
                                beforeHealthProbe = { healthProbes.incrementAndGet() },
                                afterSocketTableRead = { child, _, deadlineMs ->
                                    polls.incrementAndGet()
                                    if (snapshotTaken.compareAndSet(false, true)) {
                                        val remainingMs = deadlineMs - System.currentTimeMillis()
                                        check(remainingMs > 0L && child.waitFor(remainingMs, TimeUnit.MILLISECONDS)) {
                                            "collision exit: child did not exit before awaitHealthy deadline (remainingMs=$remainingMs)"
                                        }
                                        exitedCode.set(child.exitValue())
                                        childExitedInHook.set(true)
                                    }
                                },
                            ).close()
                    }
                snapshotTaken.get() shouldBe true
                childExitedInHook.get() shouldBe true
                healthProbes.get() shouldBe 0
                polls.get() shouldBe 1
                attempts shouldBe 1
                exitedCode.get() shouldBe 1
                err.message shouldContain "the jar failed to bind free ports after 1 attempts"
                err.message shouldContain "matchedPort=$occupiedPort"
                err.message shouldContain "Port $occupiedPort was already in use"
                err.message shouldContain "exit=1"
            }
        }
    }

    /** [boot] must fail with [failure] itself, on one attempt, with nothing suppressed by its cleanup and no log left. */
    private fun <T : Exception> failsOnceAndCleansUp(
        failure: T,
        boot: (choosePorts: () -> Pair<Int, Int>, failure: T) -> PackagedApp,
    ) {
        var attempts = 0
        leavesNoLog {
            val choosePorts = {
                attempts++
                PackagedApp.freePorts()
            }
            val thrown = shouldThrow<Exception> { boot(choosePorts, failure).close() }
            withClue("the original failure propagates unchanged, but got: $thrown") { (thrown === failure) shouldBe true }
            thrown.suppressed.toList().shouldBeEmpty()
        }
        attempts shouldBe 1
    }

    private fun assertReaped(pid: Long) {
        pid shouldBeGreaterThan 0L
        withClue("the launched child $pid is still alive") {
            ProcessHandle.of(pid).map { it.isAlive }.orElse(false) shouldBe false
        }
    }

    private fun leavesNoLog(block: () -> Unit) {
        val before = packagedAppLogs()
        block()
        withClue("child logs left in the temp directory") { (packagedAppLogs() - before).shouldBeEmpty() }
    }

    private fun packagedAppLogs(): Set<Path> =
        Files.newDirectoryStream(Path.of(System.getProperty("java.io.tmpdir")), "entry-inventory-app*.log").use { it.toSet() }

    /** The packaged process's ports and actuator endpoints against the inventory, both ways. */
    private fun assertProcessInventory(runtime: List<EntryRuntime.Entry>) {
        val documented = inventory.filter { it.family in PROCESS_FAMILIES }

        println(runtime.joinToString("\n") { "event=entry.inventory.row ${it.key}" })
        withClue("listening sockets or actuator endpoints with no auth.md §8.6.1 row") {
            (runtime.map { it.key } - documented.map { it.key }.toSet()).joinToString("\n") shouldBe ""
        }
        withClue("auth.md §8.6.1 port/actuator rows the packaged application does not have") {
            (documented.map { it.key } - runtime.map { it.key }.toSet()).joinToString("\n") shouldBe ""
        }
        runtime.count { it.family == "port" } shouldBe PORT_COUNT
    }

    /** A person the packaged process accepts a session from — only to read the management port's own index. */
    private fun seedObserver(): String {
        val pg = SharedE2e.postgres
        java.sql.DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
            c.createStatement().use { s ->
                s.execute(
                    SharedE2e.withHumanDirectory(
                        "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin) VALUES " +
                            "('$OBSERVER_ID', '$OBSERVER_EMAIL', 'Inventory', 'test', 'inventory-observer', TRUE, FALSE) " +
                            "ON CONFLICT (id) DO NOTHING",
                    ),
                )
            }
        }
        return E2eSession.jwt(SharedApp.jwtSecret, OBSERVER_ID, OBSERVER_EMAIL, workspace = null)
    }

    /**
     * Port choices that collide on the held application port, then on the held management port, then
     * are free. Each phase ends only when ITS port was the one named: a companion port another process
     * happens to take re-runs the phase instead of passing for it.
     */
    private class CollidingPorts(
        private val occupiedAppPort: Int,
        private val occupiedMgmtPort: Int,
    ) {
        private val occupied = setOf(occupiedAppPort, occupiedMgmtPort)
        private val retries = mutableListOf<PackagedApp.RetryEvent>()
        var attempts = 0
            private set

        fun choose(): Pair<Int, Int> {
            attempts++
            return when {
                !collided(occupiedAppPort) -> occupiedAppPort to PackagedApp.freePortDistinctFrom(occupied)
                !collided(occupiedMgmtPort) -> PackagedApp.freePortDistinctFrom(occupied) to occupiedMgmtPort
                else -> PackagedApp.freePorts()
            }
        }

        fun record(event: PackagedApp.RetryEvent) {
            println(
                "event=entry.inventory.retry attempt=${event.attempt} appPort=${event.appPort} " +
                    "managementPort=${event.managementPort} matchedPort=${event.matchedPort} exit=${event.exitCode} " +
                    "diagnostic=${event.matchedDiagnostic}",
            )
            retries += event
        }

        fun assertBothCollided() {
            attempts shouldBeInRange 3..PackagedApp.MAX_BOOT_ATTEMPTS
            occupied.forEach { port ->
                withClue("no retry named the held port $port: $retries") {
                    retries.any { it.matchedPort == port && "Port $port" in it.matchedDiagnostic } shouldBe true
                }
            }
        }

        private fun collided(port: Int): Boolean = retries.any { it.matchedPort == port }
    }

    // ------------------------------------------------------------------ the packaged application, as a process

    /**
     * The application jar booted as `java -jar` against the shared containers — the same launch
     * `JarSmokeE2eTest` makes (its boot machinery is private to it; consolidating the two is a
     * follow-up). Two ports, both chosen here, so "declared" is a fact of this run, not a guess.
     *
     * A chosen port is free only until something else takes it (#1260). [boot] tries again on new ports
     * when the dead child's own log names one of them as in use, and for no other failure; readiness
     * asks `/health` only once the CHILD holds both ports, so a foreign listener is never mistaken for it.
     */
    private class PackagedApp private constructor(
        private val process: Process,
        private val log: File,
        private val appPort: Int,
        private val managementPort: Int,
    ) : AutoCloseable {
        private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()

        /** One row per LISTEN socket this process owns: the declared name of its port and its bind address. */
        fun listeningRows(): List<EntryRuntime.Entry> {
            val deadline = System.currentTimeMillis() + LISTEN_SETTLE_MS
            var sockets = listening()
            // The management server starts after the application's; wait until both are bound.
            while (sockets.map { it.second }.toSet() != setOf(appPort, managementPort) && System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_MS)
                sockets = listening()
            }
            return sockets.map { (address, port) ->
                val name =
                    when (port) {
                        appPort -> "server.port"
                        managementPort -> "management.server.port"
                        else -> "undeclared port $port"
                    }
                EntryRuntime.Entry("port", name, "listening socket", "bound to $address")
            }
        }

        /**
         * The actuator endpoints the management port's discovery page links, read with a real session
         * (the security chain guards the management context too), each with the status it gives an
         * ANONYMOUS caller — so opening the port to anonymous callers is a diff in the inventory, not a
         * silent change. The `-path` template links are the same endpoint and are not rows.
         */
        fun actuatorRows(session: String): List<EntryRuntime.Entry> {
            val response = send("http://127.0.0.1:$managementPort/actuator", session)
            val body = response.body()
            check(
                response.statusCode() == HTTP_OK,
            ) { "the management port's discovery page answered ${response.statusCode()}: ${body.take(LOG_TAIL)}" }
            val links = Regex("\"([a-z-]+)\"\\s*:\\s*\\{\\s*\"href\"\\s*:\\s*\"([^\"]+)\"").findAll(body)
            return links
                .map { it.groupValues[1] to it.groupValues[2] }
                .filterNot { (name, _) -> name == "self" || name.endsWith("-path") }
                .map { (name, href) -> name to URI.create(href).path }
                .map { (name, path) ->
                    val anonymous = send("http://127.0.0.1:$managementPort$path").statusCode()
                    EntryRuntime.Entry("actuator", name, "management endpoint", "$path · anonymous $anonymous")
                }.toList()
        }

        /**
         * `(bind address, port)` of every TCP socket in LISTEN state whose inode this process holds open.
         * [beforeSocketTableRead] runs between the inode scan and the socket tables.
         */
        private fun listening(beforeSocketTableRead: () -> Unit = {}): List<Pair<String, Int>> {
            val pid = process.pid()
            val inodes =
                File("/proc/$pid/fd")
                    .listFiles()
                    .orEmpty()
                    .mapNotNull { fd ->
                        runCatching { Files.readSymbolicLink(fd.toPath()).toString() }
                            .getOrNull()
                            ?.let { Regex("socket:\\[(\\d+)]").matchEntire(it)?.groupValues?.get(1) }
                    }.toSet()
            beforeSocketTableRead()
            return listOf("tcp", "tcp6")
                .flatMap { table ->
                    Files.readAllLines(Path.of("/proc/$pid/net/$table")).drop(1).mapNotNull { line ->
                        val cells = line.trim().split(Regex("\\s+"))
                        val local = cells[1]
                        if (cells[3] != TCP_LISTEN || cells[9] !in inodes) {
                            null
                        } else {
                            address(local.substringBefore(':')) to local.substringAfter(':').toInt(HEX)
                        }
                    }
                }.distinct()
        }

        /**
         * `*` for the any-address (v4 or v6), dotted form for v4 and for a v4-mapped v6 address (a
         * dual-stack JVM binds `127.0.0.1` as `::ffff:127.0.0.1`), `::1` for v6 loopback. /proc writes
         * each 32-bit word little-endian.
         */
        private fun address(hex: String): String =
            when {
                hex.all { it == '0' } -> "*"
                hex.length == IPV4_HEX -> ipv4(hex)
                hex.startsWith(IPV4_MAPPED_PREFIX) -> ipv4(hex.removePrefix(IPV4_MAPPED_PREFIX))
                hex == IPV6_LOOPBACK -> "::1"
                else -> hex
            }

        private fun ipv4(hex: String): String = hex.chunked(2).reversed().joinToString(".") { it.toInt(HEX).toString() }

        fun get(url: String): String = send(url).body()

        private fun send(
            url: String,
            session: String? = null,
        ): HttpResponse<String> {
            val request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(HTTP_TIMEOUT_S)).GET()
            session?.let { request.header("Cookie", E2eSession.cookieHeader(it)) }
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
        }

        override fun close() = release(process, log, primary = null)

        data class PortCollisionMatch(
            val port: Int,
            val matchedLine: String,
        )

        data class RetryEvent(
            val attempt: Int,
            val appPort: Int,
            val managementPort: Int,
            val matchedPort: Int,
            val matchedDiagnostic: String,
            val exitCode: Int,
            val logTail: String,
        )

        /** How one attempt's wait ended; the log is read here because the attempt's cleanup deletes it. */
        private sealed interface BootOutcome {
            data object Ready : BootOutcome

            data class ChildExited(
                val exitCode: Int,
                val logText: String,
            ) : BootOutcome

            data class TimedOut(
                val logText: String,
            ) : BootOutcome
        }

        /** [boot]'s test seams, bundled so one attempt's hooks travel together. */
        private class BootSeams(
            val afterLogAllocated: () -> Unit = {},
            val afterProcessLaunched: (Process) -> Unit = {},
            val beforeSocketTableRead: (Process, Long) -> Unit = { _, _ -> },
            val afterSocketTableRead: (Process, Set<Int>, Long) -> Unit = { _, _, _ -> },
            val beforeHealthProbe: () -> Unit = {},
        )

        companion object {
            private const val TCP_LISTEN = "0A"
            private const val HEX = 16
            private const val IPV4_HEX = 8
            private const val IPV6_LOOPBACK = "00000000000000000000000001000000"
            private const val IPV4_MAPPED_PREFIX = "0000000000000000FFFF0000"
            private const val BOOT_TIMEOUT_MS = 180_000L
            private const val LISTEN_SETTLE_MS = 30_000L
            private const val POLL_MS = 250L
            private const val HTTP_TIMEOUT_S = 5L
            private const val STOP_WAIT_S = 30L

            /** Attempts [boot] makes when every one of them loses a chosen port to another process. */
            const val MAX_BOOT_ATTEMPTS = 5
            private const val MAX_DIAGNOSTIC_LINE_CHARS = 300
            private const val MAX_FAULT_EXCERPT_CHARS = 1_000
            private const val MAX_VIOLATION_SPAN_CHARS = 400
            private const val VIOLATION_TRAILER_CHARS = 40
            private const val VIOLATION_MARKER = "required by configuration.md"
            private val VIOLATION = Regex("""required by configuration\.md §\d+\.""")

            /**
             * Boots the jar and returns once it is healthy, on ports from [choosePorts]. An attempt is
             * repeated, at most [maxAttempts] times in all, only when the child's log names one of its own
             * two ports as in use ([onRetry] sees each such attempt). Every attempt that does not return
             * its app reaps the child and deletes its log. The remaining parameters are test seams.
             */
            fun boot(
                choosePorts: () -> Pair<Int, Int> = ::freePorts,
                envOverrides: Map<String, String> = emptyMap(),
                maxAttempts: Int = MAX_BOOT_ATTEMPTS,
                onRetry: (RetryEvent) -> Unit = {},
                afterLogAllocated: () -> Unit = {},
                afterProcessLaunched: (Process) -> Unit = {},
                beforeSocketTableRead: (Process, Long) -> Unit = { _, _ -> },
                afterSocketTableRead: (Process, Set<Int>, Long) -> Unit = { _, _, _ -> },
                beforeHealthProbe: () -> Unit = {},
            ): PackagedApp {
                require(maxAttempts >= 1) { "maxAttempts must be at least 1, was $maxAttempts" }
                // Before any log exists: a missing bootJar is not an attempt.
                val jarFile = jar()
                val tempDir = childTempDirectory()
                val seams =
                    BootSeams(
                        afterLogAllocated,
                        afterProcessLaunched,
                        beforeSocketTableRead,
                        afterSocketTableRead,
                        beforeHealthProbe,
                    )
                for (attempt in 1..maxAttempts) {
                    val (appPort, managementPort) = choosePorts()
                    val log = Files.createTempFile("entry-inventory-app", ".log").toFile()
                    var launchedProcess: Process? = null
                    var transferredToCaller = false
                    var primary: Throwable? = null
                    try {
                        seams.afterLogAllocated()
                        val process = launch(jarFile, tempDir, log, environment(appPort, managementPort) + envOverrides)
                        launchedProcess = process
                        seams.afterProcessLaunched(process)
                        val app = PackagedApp(process, log, appPort, managementPort)
                        val ready = finishAttempt(app, app.awaitHealthy(seams), attempt, maxAttempts, onRetry)
                        if (ready != null) {
                            transferredToCaller = true
                            return ready
                        }
                    } catch (t: Throwable) {
                        primary = t
                        throw t
                    } finally {
                        if (!transferredToCaller) release(launchedProcess, log, primary)
                    }
                }
                error("unreachable: the last of $maxAttempts attempts either returns its app or throws")
            }

            /**
             * One attempt's verdict: returns its app when ready, hands a child exit to [onRetry] through
             * `retryOrFail` for the fresh-port retry, and fails a timeout outright.
             */
            private fun finishAttempt(
                app: PackagedApp,
                outcome: BootOutcome,
                attempt: Int,
                maxAttempts: Int,
                onRetry: (RetryEvent) -> Unit,
            ): PackagedApp? =
                when (outcome) {
                    BootOutcome.Ready -> {
                        app
                    }

                    is BootOutcome.ChildExited -> {
                        onRetry(app.retryOrFail(outcome, attempt, maxAttempts))
                        null
                    }

                    is BootOutcome.TimedOut -> {
                        val tail = outcome.logText.takeLast(LOG_TAIL)
                        error("the jar did not become healthy in ${BOOT_TIMEOUT_MS / 1000}s — tail:\n$tail")
                    }
                }

            /**
             * Reaps [process] and deletes [log], each whether or not the other worked. A cleanup failure
             * is never dropped: it joins [primary] when an error is already on its way out, or is thrown.
             */
            private fun release(
                process: Process?,
                log: File,
                primary: Throwable?,
            ) {
                val failures =
                    listOfNotNull(
                        runCatching { process?.let(::terminate) }.exceptionOrNull(),
                        runCatching { Files.deleteIfExists(log.toPath()) }.exceptionOrNull(),
                    )
                val cleanupError = failures.firstOrNull() ?: return
                failures.drop(1).forEach(cleanupError::addSuppressed)
                if (primary == null) throw cleanupError
                primary.addSuppressed(cleanupError)
            }

            private fun terminate(process: Process) {
                process.destroy()
                if (!process.waitFor(STOP_WAIT_S, TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
            }

            private fun launch(
                jarFile: File,
                tempDir: Path,
                log: File,
                env: Map<String, String>,
            ): Process {
                val builder =
                    ProcessBuilder(
                        File(System.getProperty("java.home"), "bin/java").absolutePath,
                        "-Djava.io.tmpdir=$tempDir",
                        "-jar",
                        jarFile.absolutePath,
                    ).redirectErrorStream(true)
                        .redirectOutput(log)
                builder.environment().putAll(env)
                return builder.start()
            }

            private fun environment(
                appPort: Int,
                managementPort: Int,
            ): Map<String, String> =
                mapOf(
                    "SERVER_PORT" to appPort.toString(),
                    "MANAGEMENT_SERVER_PORT" to managementPort.toString(),
                    "SPRING_DATASOURCE_URL" to SharedE2e.postgres.jdbcUrl,
                    "DATAPIPELINES_REDIS_HOST" to SharedE2e.redisHost,
                    "DATAPIPELINES_REDIS_PORT" to SharedE2e.redisPort.toString(),
                    "DATAPIPELINES_JWT_SECRET" to SharedApp.jwtSecret,
                    "DATAPIPELINES_DB_ENCRYPTION_KEY" to SharedApp.encryptionKey,
                    "DATAPIPELINES_AUTH_BASE_URL" to "http://127.0.0.1:$appPort",
                    "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_NAME" to "google",
                    "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_CLIENT_ID" to "inventory",
                    "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_CLIENT_SECRET" to "inventory",
                    "DATAPIPELINES_AUTH_OIDC_PROVIDERS_0_ISSUER_URI" to SharedApp.oidc.issuer,
                ) + MetadataLogins.environment(SharedE2e.postgres)

            /**
             * Spring Boot's own sentence for a taken port, and only for one of the two ports this attempt
             * chose: a portless `Address already in use`, or any other port, is not this race.
             */
            fun findPortInUseCollision(
                logText: String,
                appPort: Int,
                managementPort: Int,
            ): PortCollisionMatch? {
                val match = Regex("""\bPort ($appPort|$managementPort) (?:was|is) already in use\b""").find(logText) ?: return null
                val lineStart = logText.lastIndexOf('\n', match.range.first) + 1
                val lineEnd = logText.indexOf('\n', match.range.last).let { if (it < 0) logText.length else it }
                // The window ends at or after the match, so a long prefix on the line never cuts the port off.
                val windowStart = maxOf(lineStart, match.range.last + 1 - MAX_DIAGNOSTIC_LINE_CHARS)
                val windowEnd = minOf(lineEnd, windowStart + MAX_DIAGNOSTIC_LINE_CHARS)
                return PortCollisionMatch(
                    port = match.groupValues[1].toInt(),
                    matchedLine = logText.substring(windowStart, windowEnd).trim(),
                )
            }

            /**
             * The startup fault from the FULL log: configuration violations first, then the generic error
             * lines, so neither earlier noise nor output after the fault pushes the cause out.
             */
            fun extractFaultExcerpt(logText: String): String {
                val lines = logText.lineSequence().map(String::trim).toList()
                val violations = lines.filter(VIOLATION::containsMatchIn).map(::violationSpan)
                val genericContext =
                    lines.filter { line ->
                        VIOLATION_MARKER !in line &&
                            ("APPLICATION FAILED TO START" in line || "Exception:" in line || "Error" in line)
                    }
                return (violations + genericContext)
                    .joinToString(" | ")
                    .ifEmpty { logText.trim() }
                    .take(MAX_FAULT_EXCERPT_CHARS)
            }

            private fun violationSpan(line: String): String {
                if (line.length <= MAX_VIOLATION_SPAN_CHARS) return line
                val violationEnd = requireNotNull(VIOLATION.find(line)).range.last + 1
                val end = minOf(line.length, violationEnd + VIOLATION_TRAILER_CHARS)
                return line.substring(maxOf(0, end - MAX_VIOLATION_SPAN_CHARS), end).trim()
            }

            // Keep both sockets bound until both ports are chosen: a released port can be chosen again (#1027).
            fun freePorts(): Pair<Int, Int> =
                ServerSocket(0).use { app ->
                    ServerSocket(0).use { management -> app.localPort to management.localPort }
                }

            /** A free port outside [reserved]; a rejected probe stays open so it cannot be offered again. */
            fun freePortDistinctFrom(reserved: Set<Int>): Int {
                val probes = mutableListOf<ServerSocket>()
                try {
                    while (true) {
                        val port = ServerSocket(0).also(probes::add).localPort
                        if (port !in reserved) return port
                    }
                } finally {
                    probes.forEach(ServerSocket::close)
                }
            }

            /** The packaged app's own temp directory, below this test JVM's (DEVELOPMENT.md §9.7, #998). */
            private fun childTempDirectory(): Path =
                Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir"), "entry-inventory-app"))

            private fun jar(): File {
                var dir: File? = File("").absoluteFile
                while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
                val jar = File(requireNotNull(dir) { "repository root not found" }, "modules/app/build/libs/datapipelines-app.jar")
                check(jar.isFile) { "bootJar output not found at ${jar.absolutePath} — ./gradlew :modules:app:bootJar" }
                return jar
            }
        }

        /**
         * Waits for the child to own both ports and answer `/health`. Ownership comes first: while
         * another process holds [appPort], a request there would reach that process. A child that has
         * exited by the time the poll returns is classified on the SAME tick, before any probe: a dead
         * child's ports cannot vouch for it.
         */
        private fun awaitHealthy(seams: BootSeams): BootOutcome {
            val deadline = System.currentTimeMillis() + BOOT_TIMEOUT_MS
            while (System.currentTimeMillis() < deadline) {
                val ownedPorts = pollOwnedPorts(deadline, seams)
                if (ownedPorts == null || !process.isAlive) {
                    process.waitFor(STOP_WAIT_S, TimeUnit.SECONDS)
                    return BootOutcome.ChildExited(process.exitValue(), logText())
                }
                if (appPort in ownedPorts && managementPort in ownedPorts && answersUp(seams.beforeHealthProbe)) {
                    return BootOutcome.Ready
                }
                Thread.sleep(POLL_MS)
            }
            return BootOutcome.TimedOut(logText())
        }

        private fun answersUp(beforeHealthProbe: () -> Unit): Boolean {
            beforeHealthProbe()
            return runCatching { get("http://127.0.0.1:$appPort/health") }.getOrNull()?.contains("UP") == true
        }

        private fun logText(): String = runCatching { log.readText() }.getOrDefault("")

        /**
         * The ports the child listens on now, or null when it has exited, which can happen between the
         * liveness check and the read of its `/proc` tables. A read that fails on a LIVE child is a real
         * error. [BootSeams.afterSocketTableRead] observes each successful snapshot before it returns.
         */
        private fun pollOwnedPorts(
            deadlineMs: Long,
            seams: BootSeams,
        ): Set<Int>? {
            if (!process.isAlive) return null
            val ports =
                try {
                    listening { seams.beforeSocketTableRead(process, deadlineMs) }.map { it.second }.toSet()
                } catch (e: IOException) {
                    // /proc can go before the JVM's reaper has seen the exit.
                    if (process.waitFor(1, TimeUnit.SECONDS) || !process.isAlive) return null
                    throw e
                }
            seams.afterSocketTableRead(process, ports, deadlineMs)
            return ports
        }

        /** The retry a dead child's log asks for; any other cause, or a spent budget, is thrown instead. */
        private fun retryOrFail(
            exit: BootOutcome.ChildExited,
            attempt: Int,
            maxAttempts: Int,
        ): RetryEvent {
            val tail = exit.logText.takeLast(LOG_TAIL)
            val collision =
                findPortInUseCollision(exit.logText, appPort, managementPort)
                    ?: error(
                        "the jar died during boot (attempt $attempt/$maxAttempts, exit=${exit.exitCode}, " +
                            "cause=${extractFaultExcerpt(exit.logText)}) — tail:\n$tail",
                    )
            check(attempt < maxAttempts) {
                "the jar failed to bind free ports after $maxAttempts attempts (last appPort=$appPort, managementPort=$managementPort, " +
                    "matchedPort=${collision.port}, diagnostic=${collision.matchedLine}, exit=${exit.exitCode}) — tail:\n$tail"
            }
            return RetryEvent(attempt, appPort, managementPort, collision.port, collision.matchedLine, exit.exitCode, tail)
        }
    }

    private companion object {
        /** The families read off this context, and the two read off the packaged process. */
        val IN_CONTEXT_FAMILIES = listOf("servlet", "filter", "security-chain", "handler-mapping", "scheduled", "scheduler-task")
        val PROCESS_FAMILIES = listOf("port", "actuator")

        const val LOG_TAIL = 4000
        const val LOOPBACK = "127.0.0.1"
        const val HTTP_OK = 200

        /** A startup fault that is not a port: the validator refuses the boot before anything binds. */
        val NO_JWT_SECRET = mapOf("DATAPIPELINES_JWT_SECRET" to "")
        const val MISSING_JWT_SECRET =
            "datapipelines.jwt.secret is missing (set DATAPIPELINES_JWT_SECRET) — required by configuration.md §2."
        const val OBSERVER_ID = "5a170000-0000-0000-0000-000000000217"
        const val OBSERVER_EMAIL = "inventory-observer@entry.test"

        /**
         * Floors, not targets — measured on this lane's base (2026-09-24, cc779dcc): see the
         * handback's inventory counts. A discovery well under these is a broken scan, not a leaner app.
         */
        const val SERVLET_FLOOR = 2
        const val FILTER_FLOOR = 8
        const val SECURITY_CHAIN_FLOOR = 15
        const val HANDLER_MAPPING_FLOOR = 3
        const val SCHEDULED_FLOOR = 3

        /** #9 — the dispatcher, the reconciler and the run task. */
        const val SCHEDULER_TASK_FLOOR = 3
        const val HANDLER_FLOOR = 180

        /** The application port and the management port — nothing else may listen. */
        const val PORT_COUNT = 2
    }
}
