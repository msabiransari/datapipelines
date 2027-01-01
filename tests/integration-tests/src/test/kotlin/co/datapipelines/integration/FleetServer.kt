package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** What a fleet reads from one lifecycle page: every count by its key. */
internal data class FleetPage(
    val status: Int,
    val counts: Map<String, Int>,
) {
    val total: Int? get() = counts["total"]
    val active: Int? get() = counts[ACTIVE]

    /** Everything the activity setting has no part in. */
    val unrelated: Map<String, Int> get() = counts - ACTIVE

    private companion object {
        const val ACTIVE = "actively-developed"
    }
}

/** The parent's side of one [FleetServerProbe]. */
internal class FleetServer(
    private val process: ConfigurationBootProcess,
) : AutoCloseable {
    private val commands = AtomicInteger()
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(HTTP_SECONDS)).build()
    val alive: Boolean get() = process.alive
    val pid: Long get() = process.pid

    /** True once the web server has opened its port. */
    val listening: Boolean get() = ConfigurationBootProcess.PORT.containsMatchIn(process.logs())
    private val port: Int
        get() =
            requireNotNull(ConfigurationBootProcess.PORT.find(process.logs())) { "the server does not listen" }
                .groupValues[1]
                .toInt()

    val origin: URI get() = URI.create("http://127.0.0.1:$port")

    fun logs(): String = process.logs()

    fun awaitReady(): FleetServer = also { process.awaitReady() }

    fun awaitExit(): Int = process.awaitExit()

    fun terminate() = process.terminate()

    fun kill() = process.kill()

    /** Sends one command without waiting, for a call that a gate will hold. */
    fun begin(command: String): CompletableFuture<JsonNode> {
        val number = commands.incrementAndGet()
        process.send("$number $command")
        return CompletableFuture.supplyAsync({ answer(number, command) }, WAITERS)
    }

    fun ask(command: String): JsonNode = begin(command).join()

    private fun answer(
        number: Int,
        command: String,
    ): JsonNode {
        val pattern = Regex("(?m)${FleetServerProbe.ANSWER}$number (.*)\n")
        var found: String? = null
        process.await("the answer of `$command`") { log ->
            pattern
                .find(log)
                ?.groupValues
                ?.get(1)
                ?.also { found = it } != null
        }
        val answer = parsedJson(requireNotNull(found))
        check(!answer.path("broken").isTextual) { "`$command` broke: ${answer["broken"].textValue()}" }
        return answer
    }

    fun state(): JsonNode = ask("state")

    fun status(): JsonNode = ask("status")

    /** The row of this server in its own status answer. */
    fun ownRow(): JsonNode = status().let { all -> all["instances"].single { it["boot_id"] == all["serving_boot_id"] } }

    fun ownSetting(key: String = ActivitySetting.KEY): JsonNode = ownRow()["settings"][key]

    /** One save of the activity window through the real commands of this server, over [head]. */
    fun save(
        head: ConfigurationHead,
        window: Int,
        operation: UUID = UUID.randomUUID(),
    ): JsonNode = ask("save ${ConfigurationTag.format(head)} $operation ${proposal(window)}")

    fun preview(
        head: ConfigurationHead,
        window: Int,
    ): JsonNode = ask("preview ${ConfigurationTag.format(head)} ${proposal(window)}")

    private fun proposal(window: Int) = """{"changes":[{"key":"${ActivitySetting.KEY}","action":"set","value":$window}]}"""

    /** Waits until a gate holds someone. */
    fun awaitHeld(gate: String) = awaitTrue("someone at the gate $gate", seconds = 120) { ask("gates")[gate].booleanValue() }

    fun awaitState(
        admission: String,
        revision: Long,
    ): JsonNode {
        var last = state()
        awaitTrue("$admission at revision $revision, not $last") {
            last = state()
            last["admission"].textValue() == admission && last["revision"].longValue() == revision
        }
        return last
    }

    /** How often [cause] has asked this process for a read of the primary. */
    fun reads(cause: String): Int = Regex("event=configuration.read_requested cause=$cause\\b").findAll(process.logs()).count()

    fun ready(): Int = get("/ready", null).statusCode()

    fun health(): JsonNode = parsedJson(get("/health", null).body())

    fun page(family: FleetFamily): FleetPage = parsed(get("/overview/${family.path}", session))

    fun beginPage(family: FleetFamily): CompletableFuture<FleetPage> = CompletableFuture.supplyAsync({ page(family) }, WAITERS)

    /** The number of recently edited drafts that every family's page shows now. */
    fun active(): Set<Int?> =
        FleetFamily.entries
            .map { page(it) }
            .onEach { check(it.total == FleetInstallation.AGES.size) { "unexpected inventory: $it" } }
            .map { it.active }
            .toSet()

    fun get(
        path: String,
        cookie: String?,
    ): HttpResponse<String> = send(HttpRequest.newBuilder(), path, cookie)

    /** One JSON call as the seeded administrator. */
    fun post(
        path: String,
        body: String,
        ifMatch: String? = null,
    ): JsonNode {
        val request = HttpRequest.newBuilder().POST(HttpRequest.BodyPublishers.ofString(body)).header("Content-Type", "application/json")
        ifMatch?.let { request.header("If-Match", it) }
        val answer = send(request, path, session)
        check(answer.statusCode() in SUCCESS) { "$path answered ${answer.statusCode()}: ${answer.body().take(EXCERPT)}" }
        return parsedJson(answer.body())["data"]
    }

    fun read(path: String): JsonNode = parsedJson(get(path, session).body())["data"]

    private fun send(
        request: HttpRequest.Builder,
        path: String,
        cookie: String?,
    ): HttpResponse<String> {
        request.uri(URI.create("http://127.0.0.1:$port$path")).timeout(Duration.ofSeconds(REQUEST_SECONDS))
        cookie?.let { request.header("Cookie", it).header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun parsed(answer: HttpResponse<String>): FleetPage =
        FleetPage(answer.statusCode(), COUNT.findAll(answer.body()).associate { it.groupValues[1] to it.groupValues[2].toInt() })

    override fun close() = process.close()

    companion object {
        private const val HTTP_SECONDS = 5L
        private const val REQUEST_SECONDS = 150L
        private const val EXCERPT = 400
        private val COUNT = Regex("data-count=\"([^\"]+)\".*?app-overview-count-v\">(\\d+)<", RegexOption.DOT_MATCHES_ALL)
        private val SUCCESS = 200..299
        private val WAITERS = Executors.newCachedThreadPool { work -> Thread(work, "fleet-waiter").apply { isDaemon = true } }
        val session: String by lazy {
            E2eSession.cookieHeader(
                E2eSession.jwt(
                    SharedApp.jwtSecret,
                    FleetControls.ADMIN.toString(),
                    FleetInstallation.EMAIL,
                    FleetInstallation.WORKSPACE,
                    seedAuthenticator = false,
                    signIn = FleetInstallation.SIGN_IN,
                ),
            )
        }

        fun awaitTrue(
            description: String,
            seconds: Long = 60,
            holds: () -> Boolean,
        ) {
            val deadline = System.nanoTime() + Duration.ofSeconds(seconds).toNanos()
            while (!holds()) {
                check(System.nanoTime() < deadline) { "timed out waiting for $description" }
                Thread.sleep(POLL_MILLIS)
            }
        }

        private const val POLL_MILLIS = 50L
    }
}
