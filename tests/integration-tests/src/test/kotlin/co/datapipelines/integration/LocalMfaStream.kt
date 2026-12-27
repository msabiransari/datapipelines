package co.datapipelines.integration

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** A pipeline whose only node reads slowly, so an execution stream over it is open for as long as a case needs (#1417). */
internal class SlowPipeline(
    private val app: LocalMfaApp,
    private val adminSession: String,
    workspace: String,
) {
    private val suffix = UUID.randomUUID().toString().take(8)
    private val id: String

    init {
        val pg = SharedE2e.postgres
        val source = "local-mfa-$suffix"
        val template = "test/local_mfa_slow_$suffix.sql"
        created(
            "/api/v1/datasources",
            """
            {"name": "$source", "display_name": "Local MFA", "dialect": "POSTGRES", "workspace": "$workspace",
             "jdbc_url": "${MetadataLogins.businessDatabase(pg)}", "username": "${pg.username}", "password": "${pg.password}"}
            """.trimIndent(),
        )
        created(
            "/api/v1/templates",
            """
            {"id": "$template", "dialect": "POSTGRES", "display_name": "Slow", "description": "local mfa stream", "imports": [],
             "body": "SELECT pg_sleep($HOLD_SECONDS) AS waited, 1 AS n"}
            """.trimIndent(),
        )
        id =
            created(
                "/api/v1/pipelines",
                """
                {"name": "test/local_mfa_$suffix", "nodes": [
                  {"id": "slow", "type": "DQL", "source": "$source", "template": {"id": "$template", "version": 1},
                   "output": {"target": "caller"}, "depends_on": []}]}
                """.trimIndent(),
            )
    }

    private fun created(
        path: String,
        body: String,
    ): String {
        val answer = app.postJson(adminSession, path, body)
        check(answer.statusCode == HTTP_CREATED) { "$path answered ${answer.statusCode}: ${answer.asString()}" }
        return answer.jsonPath().getString("data.id").orEmpty()
    }

    /** Runs [work] while [session] holds an open execution stream on this app, then cancels the run. */
    fun streamedTo(
        session: String,
        work: (LocalMfaStream) -> Unit,
    ) {
        val stream = LocalMfaStream(app, id, session)
        try {
            work(stream)
        } finally {
            app.cancelExecution(adminSession, stream.executionId).statusCode shouldBe HTTP_NO_CONTENT
        }
    }

    private companion object {
        const val HOLD_SECONDS = 60
        const val HTTP_CREATED = 201
        const val HTTP_NO_CONTENT = 204
    }
}

/** An open execution stream of one session: the bytes its client receives, and its server side to ask for a heartbeat. */
internal class LocalMfaStream(
    app: LocalMfaApp,
    pipelineId: String,
    session: String,
) {
    private val lines = CopyOnWriteArrayList<String>()
    private val firstData = CompletableFuture<String>()
    private val reader = CompletableFuture.runAsync { read(app, pipelineId, session) }
    val executionId: UUID
    private val served: Any

    init {
        reader.whenComplete { _, failure -> firstData.completeExceptionally(failure ?: IllegalStateException("no data line")) }
        val first = firstData.get(WAIT_SECONDS, TimeUnit.SECONDS)
        executionId = UUID.fromString(ObjectMapper().readTree(first.removePrefix("data:"))["execution_id"].textValue())
        // The integration module reaches the stream registry of a booted application by name, as MemberMfaTwoReplicaE2eTest does.
        val registry = app.context.getBean("executionStreamRegistry")
        served = checkNotNull(registry.javaClass.getMethod("find", UUID::class.java).invoke(registry, executionId)) { "no open stream" }
    }

    /** Asks the server for the next heartbeat now; false when the stream's authority refused it. */
    fun heartbeat(): Boolean = served.javaClass.getMethod("heartbeat").invoke(served) as Boolean

    /** The client saw the connection end, and the server's last word was the revocation. */
    fun shouldEndRevoked() {
        reader.get(WAIT_SECONDS, TimeUnit.SECONDS)
        lines.last { it.isNotBlank() } shouldBe ":revoked"
    }

    private fun read(
        app: LocalMfaApp,
        pipelineId: String,
        session: String,
    ) {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:${app.port}/api/v1/pipelines/$pipelineId/execute"))
                .timeout(Duration.ofSeconds(WAIT_SECONDS))
                .header("Cookie", E2eSession.cookieHeader(session))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""{"parameters": {}}"""))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofLines())
        response.body().use { body ->
            check(response.statusCode() == LocalMfaApp.HTTP_OK) { "execute answered ${response.statusCode()}" }
            body.forEach { line ->
                lines += line
                if (line.startsWith("data:")) firstData.complete(line)
            }
        }
    }

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
