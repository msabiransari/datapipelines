package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/**
 * Two-replica acceptance suite for management MFA (#1237, dp-auth-spec §§4, 6, 9):
 * Two full Spring Boot application contexts share ONE private PostgreSQL container and ONE private
 * Redis container (completely isolated from [SharedE2e] so container pause/unpause tests have zero
 * blast radius on sibling suites):
 * 1. Concurrent same-step TOTP replay race across Replica A & Replica B -> exactly 1 succeeds, 1 fails
 * 2. Assisted recovery on Replica A immediately invalidates a warm cached session on Replica B inside AuthCache TTL
 * 3. Shared Redis MFA admission budget holds across Replica A & Replica B (429 + Retry-After)
 * 4. Redis outage fails closed (503 auth.authorization_unavailable) and recovers automatically
 * 5. Primary PostgreSQL outage fails closed (503 auth.authorization_unavailable) WITHOUT clearing `dp_session`, and recovers
 */
class MemberMfaTwoReplicaE2eTest {
    @Test
    fun `concurrent same-step TOTP submissions across two replicas allow exactly one winner`() {
        val email = "race-${UUID.randomUUID().toString().take(8)}@replica.test"
        insertLocalUser(email, PASSWORD)
        val secret = E2eMfa.seedActiveFactorForEmail(pg.jdbcUrl, pg.username, pg.password, email, ENCRYPTION_KEY)

        val txA = primaryLogin(portA, email, PASSWORD)
        val txB = primaryLogin(portB, email, PASSWORD)
        val code = E2eMfa.totpCode(secret, E2eMfa.currentStep())

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val fA = pool.submit(Callable { raceChallenge(portA, txA, code, ready, go) })
            val fB = pool.submit(Callable { raceChallenge(portB, txB, code, ready, go) })
            ready.await()
            go.countDown()
            val results = listOf(fA.get(), fB.get())
            results.count { it.statusCode == 302 && it.header("Location") == "/dashboard" && it.cookie("dp_session") != null } shouldBe 1
            results.count { it.statusCode != 302 || it.header("Location") != "/dashboard" } shouldBe 1
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `assisted recovery on replica A immediately invalidates a warm cached session on replica B inside AuthCache TTL`() {
        val email = "cache-${UUID.randomUUID().toString().take(8)}@replica.test"
        val memberId = insertLocalUser(email, PASSWORD)
        E2eSession.seedAuthenticator(pg.jdbcUrl, pg.username, pg.password, memberId)
        val memberSession = E2eSession.jwt(JWT_SECRET, memberId, email, workspace = null, seedAuthenticator = false)

        // Warm AuthCache on Replica B (using /api/v1/workspaces which requires no workspace context).
        given()
            .port(portB)
            .cookie("dp_session", memberSession)
            .get("/api/v1/workspaces")
            .statusCode shouldBe 200

        // Reset target member on Replica A as super admin.
        val adminSession = E2eSession.jwt(JWT_SECRET, SUPER_ADMIN_ID, SUPER_ADMIN_EMAIL, workspace = null, seedAuthenticator = false)
        given()
            .port(portA)
            .asSession(adminSession)
            .header("Origin", "http://localhost:$portA")
            .post("/api/v1/auth/mfa/members/$memberId/recovery")
            .statusCode shouldBe 200

        // Immediate retry on Replica B (well inside AuthCache TTL) MUST fail 401 auth.mfa_required.
        val after =
            given()
                .port(portB)
                .cookie("dp_session", memberSession)
                .accept("application/json")
                .get("/api/v1/workspaces")
        after.statusCode shouldBe 401
        E2eMfa.assertRedactedContains(after.asString(), "auth.mfa_required", "post-recovery session response")
    }

    @Test
    fun `assisted recovery on replica A cuts an open execution stream on replica B without aborting the run (#1237 r9 C1)`() {
        val email = "stream-reset-${UUID.randomUUID().toString().take(8)}@replica.test"
        val memberId = insertLocalUser(email, PASSWORD)
        E2eSession.seedAuthenticator(pg.jdbcUrl, pg.username, pg.password, memberId)
        val wsId = UUID.randomUUID().toString()
        val wsName = "mfa-sse-${UUID.randomUUID().toString().take(6)}"
        seedWorkspaceAndAuthor(wsId, wsName, memberId)
        val adminSession = E2eSession.jwt(JWT_SECRET, SUPER_ADMIN_ID, SUPER_ADMIN_EMAIL, workspace = wsName, seedAuthenticator = false)
        val memberSession = E2eSession.jwt(JWT_SECRET, memberId, email, workspace = wsName, seedAuthenticator = false)
        val pipelineId = createSlowPipeline(portB, adminSession, wsName)

        val lines = CopyOnWriteArrayList<String>()
        val firstData = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val reader = pool.submit { collectExecutionStream(pipelineId, memberSession, lines, firstData) }
            check(firstData.await(30, TimeUnit.SECONDS)) {
                if (reader.isDone) reader.get()
                "Member execution stream on replica B sent no data line"
            }
            val first = checkNotNull(lines.firstOrNull { it.startsWith("data:") }) { "Member stream ended before sending data" }
            val executionId =
                checkNotNull(ObjectMapper().readTree(first.removePrefix("data:")).get("execution_id")?.asText()) {
                    "First stream data line carried no execution_id"
                }
            val stream = awaitExecutionStream(UUID.fromString(executionId))
            withClue("Member stream must admit a heartbeat before recovery") { stream.heartbeat() shouldBe true }

            given()
                .port(portA)
                .asSession(adminSession)
                .header("Origin", "http://localhost:$portA")
                .post("/api/v1/auth/mfa/members/$memberId/recovery")
                .statusCode shouldBe 200
            val returnedAt = System.currentTimeMillis()
            check(!stream.isTerminal) { "Pipeline finished before the recovery call returned" }

            withClue("First controlled heartbeat after recovery must be refused") { stream.heartbeat() shouldBe false }
            stream.isRevoked shouldBe true
            try {
                reader.get(30, TimeUnit.SECONDS)
            } catch (e: TimeoutException) {
                throw AssertionError("Revoked member execution stream on replica B never ended", e)
            }
            withClue("Member stream must not write an event or heartbeat after recovery returns") {
                (stream.lastActivityAtMillis <= returnedAt) shouldBe true
            }
            withClue("Last non-blank member stream line must be :revoked") {
                (lines.lastOrNull { it.isNotBlank() } == ":revoked") shouldBe true
            }
            lines.any { it == "event:pipeline_completed" } shouldBe false
            lines.any { it == "event:data_ready" } shouldBe false
            awaitExecutionSuccess(portB, adminSession, executionId)
        } finally {
            pool.shutdownNow()
        }
    }

    private fun collectExecutionStream(
        pipelineId: String,
        memberSession: String,
        lines: MutableList<String>,
        firstData: CountDownLatch,
    ) {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$portB/api/v1/pipelines/$pipelineId/execute"))
                .timeout(Duration.ofSeconds(30))
                .header("Cookie", E2eSession.cookieHeader(memberSession))
                .header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""{"parameters": {}}"""))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofLines())
        response.body().use { body ->
            check(response.statusCode() == 200) { "Execute answered ${response.statusCode()}" }
            body.forEach { line ->
                lines.add(line)
                if (line.startsWith("data:")) firstData.countDown()
            }
        }
    }

    private fun awaitExecutionStream(executionId: UUID): ReplicaExecutionStream {
        val registry = replicaB.getBean("executionStreamRegistry")
        val find = registry.javaClass.getMethod("find", UUID::class.java)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            find.invoke(registry, executionId)?.let { return ReplicaExecutionStream(it) }
            Thread.sleep(25)
        }
        error("Replica B never registered the member execution stream")
    }

    // The integration module boots web through app's runtime classpath.
    private class ReplicaExecutionStream(
        private val stream: Any,
    ) {
        private val type = stream.javaClass

        fun heartbeat(): Boolean = type.getMethod("heartbeat").invoke(stream) as Boolean

        val isTerminal: Boolean
            get() = type.getMethod("isTerminal").invoke(stream) as Boolean

        val isRevoked: Boolean
            get() = type.getMethod("isRevoked").invoke(stream) as Boolean

        val lastActivityAtMillis: Long
            get() = (type.getMethod("getLastActivityAtMillis").invoke(stream) as AtomicLong).get()
    }

    @Test
    fun `shared Redis MFA admission budget holds across both replicas`() {
        val email = "budget-${UUID.randomUUID().toString().take(8)}@replica.test"
        insertLocalUser(email, PASSWORD)
        val secret = E2eMfa.seedActiveFactorForEmail(pg.jdbcUrl, pg.username, pg.password, email, ENCRYPTION_KEY)

        val txA = primaryLogin(portA, email, PASSWORD)
        val txB = primaryLogin(portB, email, PASSWORD)
        val wrongCode = E2eMfa.codeRejectedAt(E2eMfa.currentStep(), secret)
        repeat(3) { postChallenge(portA, txA, wrongCode).statusCode shouldBe 400 }
        repeat(2) { postChallenge(portB, txB, wrongCode).statusCode shouldBe 400 }

        val sixth = postChallenge(portB, txB, wrongCode)
        sixth.statusCode shouldBe 429
        sixth.header("Retry-After").toInt() shouldBeGreaterThanOrEqual 1
    }

    @Test
    fun `Redis and primary PostgreSQL outages fail closed with 503 preserving dp_session and recover cleanly`() {
        val email = "outage-${UUID.randomUUID().toString().take(8)}@replica.test"
        val memberId = insertLocalUser(email, PASSWORD)
        val secret = E2eMfa.seedActiveFactorForEmail(pg.jdbcUrl, pg.username, pg.password, email, ENCRYPTION_KEY)
        val session = E2eSession.jwt(JWT_SECRET, memberId, email, workspace = null, seedAuthenticator = false)
        val tx = primaryLogin(portA, email, PASSWORD)

        // 1. Redis paused -> MFA challenge fails closed 503; unpaused -> succeeds.
        withContainerPaused(redis.containerId) {
            val down = postChallenge(portA, tx, "123456")
            down.statusCode shouldBe 503
        }
        val validCode = E2eMfa.totpCode(secret, E2eMfa.currentStep())
        val recovered = postChallenge(portA, tx, validCode)
        recovered.statusCode shouldBe 302
        recovered.header("Location") shouldBe "/dashboard"

        // 2. Primary PostgreSQL paused -> live session assurance, recovery API and replacement verify
        // all fail closed 503 WITHOUT clearing dp_session or dp_mfa_tx; unpaused -> succeed (#1237 r9 C11).
        val pwdSession = E2eSession.jwt(JWT_SECRET, memberId, email, workspace = null, seedAuthenticator = false, loginMethod = "pwd")
        val adminSession = E2eSession.jwt(JWT_SECRET, SUPER_ADMIN_ID, SUPER_ADMIN_EMAIL, workspace = null, seedAuthenticator = false)
        val repTargetId = insertLocalUser("outage-rec-${UUID.randomUUID().toString().take(8)}@replica.test", PASSWORD)
        val epochBefore = factorEpoch(memberId)
        val (newRepSecret, repTxCookie) = startReplacementForOutage(pwdSession, secret)

        given()
            .port(portA)
            .cookie("dp_session", session)
            .get("/api/v1/auth/me")
            .statusCode shouldBe 200
        withContainerPaused(pg.containerId) {
            assertOutageResponses(session, adminSession, repTargetId, pwdSession, repTxCookie, newRepSecret)
        }
        given()
            .port(portA)
            .cookie("dp_session", session)
            .get("/api/v1/auth/me")
            .statusCode shouldBe 200
        given()
            .port(portA)
            .asSession(adminSession)
            .header("Origin", "http://localhost:$portA")
            .post("/api/v1/auth/mfa/members/$repTargetId/recovery")
            .statusCode shouldBe 200
        val replacement = postReplaceVerify(pwdSession, repTxCookie, E2eMfa.totpCode(newRepSecret, E2eMfa.currentStep()))
        replacement.statusCode shouldBe 302
        // The verified sign-in joined the member to the demo workspace.
        replacement.header("Location") shouldBe "/settings?ok=mfa_replaced"
        factorEpoch(memberId) shouldBe epochBefore + 1
    }

    private fun factorEpoch(memberId: String): Int =
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
            connection.prepareStatement("SELECT epoch FROM public.member_authenticators WHERE member_id = ?").use { query ->
                query.setObject(1, UUID.fromString(memberId))
                query.executeQuery().use { result ->
                    check(result.next()) { "Member has no authenticator epoch" }
                    result.getInt(1)
                }
            }
        }

    private fun startReplacementForOutage(
        pwdSession: String,
        secret: String,
    ): Pair<String, String> {
        val repStart =
            given()
                .port(portA)
                .cookies(mapOf("dp_session" to pwdSession, "dp_csrf" to E2eSession.CSRF_TOKEN))
                .header("Origin", "http://localhost:$portA")
                .header("Sec-Fetch-Site", "same-origin")
                .contentType(ContentType.URLENC)
                .formParam("_csrf", E2eSession.CSRF_TOKEN)
                .formParam("stage", "start")
                .formParam("currentPassword", PASSWORD)
                .formParam("currentCode", E2eMfa.totpCode(secret, E2eMfa.currentStep() + 1L))
                .post("/auth/mfa/replace")
        repStart.statusCode shouldBe 200
        return E2eMfa.extractManualSecret(repStart.asString()) to repStart.cookie("dp_mfa_tx")!!
    }

    @Suppress("LongParameterList")
    private fun assertOutageResponses(
        session: String,
        adminSession: String,
        repTargetId: String,
        pwdSession: String,
        repTxCookie: String,
        newRepSecret: String,
    ) {
        val down =
            given()
                .port(portA)
                .cookie("dp_session", session)
                .accept("application/json")
                .get("/api/v1/auth/me")
        down.statusCode shouldBe 503
        E2eMfa.assertRedactedContains(down.asString(), "auth.authorization_unavailable", "session outage response")
        down.headers.getValues("Set-Cookie").none { it.startsWith("dp_session=") } shouldBe true

        // #1239: a sign-out that cannot be committed is not reported as one: 503, and the cookie stays for the retry.
        val downLogout =
            given()
                .port(portA)
                .asSession(session)
                .header("Origin", "http://localhost:$portA")
                .header("Sec-Fetch-Site", "same-origin")
                .accept("application/json")
                .redirects()
                .follow(false)
                .post("/logout")
        downLogout.statusCode shouldBe 503
        E2eMfa.assertRedactedContains(downLogout.asString(), "auth.authorization_unavailable", "logout outage response")
        downLogout.headers.getValues("Set-Cookie").none { it.startsWith("dp_session=") } shouldBe true

        val downRecovery =
            given()
                .port(portA)
                .asSession(adminSession)
                .header("Origin", "http://localhost:$portA")
                .accept("application/json")
                .post("/api/v1/auth/mfa/members/$repTargetId/recovery")
        downRecovery.statusCode shouldBe 503
        E2eMfa.assertRedactedContains(downRecovery.asString(), "auth.authorization_unavailable", "recovery outage response")
        downRecovery.headers.getValues("Set-Cookie").none { it.startsWith("dp_session=") } shouldBe true

        val downReplaceVerify = postReplaceVerify(pwdSession, repTxCookie, E2eMfa.totpCode(newRepSecret, E2eMfa.currentStep()))
        downReplaceVerify.statusCode shouldBe 503
        E2eMfa.assertRedactedContains(downReplaceVerify.asString(), "auth.authorization_unavailable", "replacement outage response")
        downReplaceVerify.headers
            .getValues("Set-Cookie")
            .none { it.startsWith("dp_session=") || it.startsWith("dp_mfa_tx=") } shouldBe true
    }

    private fun postReplaceVerify(
        pwdSession: String,
        repTxCookie: String,
        code: String,
    ): Response =
        given()
            .port(portA)
            .cookies(mapOf("dp_session" to pwdSession, "dp_mfa_tx" to repTxCookie, "dp_csrf" to E2eSession.CSRF_TOKEN))
            .header("Origin", "http://localhost:$portA")
            .header("Sec-Fetch-Site", "same-origin")
            .accept("application/json")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", E2eSession.CSRF_TOKEN)
            .formParam("stage", "verify")
            .formParam("code", code)
            .redirects()
            .follow(false)
            .post("/auth/mfa/replace")

    private fun raceChallenge(
        port: Int,
        cookies: Map<String, String>,
        code: String,
        ready: CountDownLatch,
        go: CountDownLatch,
    ): Response {
        ready.countDown()
        go.await()
        return postChallenge(port, cookies, code)
    }

    private fun primaryLogin(
        port: Int,
        email: String,
        password: String,
    ): Map<String, String> {
        val page =
            given()
                .port(port)
                .get("/login")
                .then()
                .statusCode(200)
                .extract()
        val csrf = Regex("""name="_csrf" value="([^"]+)"""").find(page.asString())!!.groupValues[1]
        val baseCookies = page.detailedCookies().asList().associate { it.name to it.value }
        val resp =
            given()
                .port(port)
                .cookies(baseCookies)
                .contentType(ContentType.URLENC)
                .formParam("_csrf", csrf)
                .formParam("email", email)
                .formParam("password", password)
                .redirects()
                .follow(false)
                .post("/login")
        resp.statusCode shouldBe 302
        return baseCookies + resp.detailedCookies().asList().associate { it.name to it.value }
    }

    private fun postChallenge(
        port: Int,
        cookies: Map<String, String>,
        code: String,
    ): Response {
        val csrf = cookies["dp_csrf"] ?: E2eSession.CSRF_TOKEN
        return given()
            .port(port)
            .cookies(cookies + ("dp_csrf" to csrf))
            .header("Origin", "http://localhost:$port")
            .header("Sec-Fetch-Site", "same-origin")
            .contentType(ContentType.URLENC)
            .formParam("_csrf", csrf)
            .formParam("code", code)
            .redirects()
            .follow(false)
            .post("/auth/mfa/challenge")
    }

    private fun withContainerPaused(
        containerId: String,
        block: () -> Unit,
    ) {
        val docker = pg.dockerClient
        docker.pauseContainerCmd(containerId).exec()
        try {
            block()
        } finally {
            docker.unpauseContainerCmd(containerId).exec()
        }
    }

    companion object {
        private const val PASSWORD = "Replica-Test-Password-1237!"
        private const val SUPER_ADMIN_ID = "fa123700-0000-0000-0000-000000000099"
        private const val SUPER_ADMIN_EMAIL = "replica-super@replica.test"

        private val JWT_SECRET = E2eSession.newSecret()
        private val ENCRYPTION_KEY = E2eSession.newSecret()

        private lateinit var pg: PostgreSQLContainer
        private lateinit var redis: GenericContainer<*>
        private lateinit var replicaA: ConfigurableApplicationContext
        private lateinit var replicaB: ConfigurableApplicationContext
        private var portA: Int = 0
        private var portB: Int = 0

        @JvmStatic
        @BeforeAll
        fun bootReplicas() {
            pg =
                PostgreSQLContainer("postgres:16-alpine")
                    .withDatabaseName("mfa_two_replica")
                    .withUsername("dp")
                    .withPassword("dp")
                    .also { it.start() }
            redis =
                GenericContainer(DockerImageName.parse("redis:7-alpine"))
                    .withCommand("redis-server", "--maxmemory-policy", "noeviction")
                    .withExposedPorts(6379)
                    .waitingFor(Wait.forListeningPort())
                    .also { it.start() }
            replicaA = startReplica()
            replicaB = startReplica()
            portA = replicaA.environment.getRequiredProperty("local.server.port").toInt()
            portB = replicaB.environment.getRequiredProperty("local.server.port").toInt()
            seedSuperAdmin()
        }

        @JvmStatic
        @AfterAll
        fun stopReplicas() {
            runCatching { replicaB.close() }
            runCatching { replicaA.close() }
            runCatching { redis.stop() }
            runCatching { pg.stop() }
        }

        private fun startReplica(): ConfigurableApplicationContext {
            val sep = if ('?' in pg.jdbcUrl) "&" else "?"
            val jdbcUrl = "${pg.jdbcUrl}${sep}socketTimeout=2&connectTimeout=2"
            return SpringApplication(DatapipelinesApplication::class.java).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=$jdbcUrl",
                "--spring.datasource.username=${pg.username}",
                "--spring.datasource.password=${pg.password}",
                "--spring.datasource.hikari.connection-timeout=1500",
                "--spring.datasource.hikari.validation-timeout=1000",
                "--spring.datasource.hikari.maximum-pool-size=4",
                "--datapipelines.redis.host=${redis.host}",
                "--datapipelines.redis.port=${redis.getMappedPort(6379)}",
                "--datapipelines.redis.password=",
                "--datapipelines.redis.command-timeout-seconds=1",
                "--datapipelines.jwt.secret=$JWT_SECRET",
                "--datapipelines.db.encryption-key=$ENCRYPTION_KEY",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.auth.oauth.enabled=false",
                "--datapipelines.auth.oauth.mfa-per-account=5",
                "--datapipelines.auth.rate-limit.login-per-minute=100",
                "--datapipelines.sse.heartbeat-interval-seconds=1",
                "--datapipelines.sse.disconnect-grace-seconds=2",
            )
        }

        private fun seedWorkspaceAndAuthor(
            wsId: String,
            wsName: String,
            memberId: String,
        ) {
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use { s ->
                    s.execute("INSERT INTO public.workspaces (id, name, display_name) VALUES ('$wsId', '$wsName', 'MFA SSE')")
                    s.execute(
                        "INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES " +
                            "('$wsId', '$SUPER_ADMIN_ID', 'workspace_admin'), ('$wsId', '$memberId', 'author')",
                    )
                }
            }
        }

        private fun createSlowPipeline(
            port: Int,
            adminSession: String,
            wsName: String,
        ): String {
            val dsName = "mfa-sse-pg-${UUID.randomUUID().toString().take(6)}"
            val tplId = "test/mfa_sse_slow_${UUID.randomUUID().toString().take(6)}.sql"
            val pipeId = "test/mfa_sse_pipe_${UUID.randomUUID().toString().take(6)}"
            val mapper =
                com.fasterxml.jackson.databind
                    .ObjectMapper()
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession)
                .body(
                    """
                    {"name": "$dsName", "display_name": "MFA SSE source", "dialect": "POSTGRES",
                     "jdbc_url": "${MetadataLogins.businessDatabase(pg)}",
                     "username": "${pg.username}", "password": "${pg.password}",
                     "workspace": "$wsName"}
                    """.trimIndent(),
                ).post("/api/v1/datasources")
                .statusCode shouldBe 201
            given()
                .port(port)
                .contentType(ContentType.JSON)
                .asSession(adminSession)
                .body(
                    """
                    {"id": "$tplId", "dialect": "POSTGRES", "display_name": "$tplId",
                     "description": "mfa sse reset fixture", "imports": [],
                     "body": ${mapper.writeValueAsString("SELECT pg_sleep(6) AS waited, 1 AS n")}}
                    """.trimIndent(),
                ).post("/api/v1/templates")
                .statusCode shouldBe 201
            val nodes =
                """[
                  { "id": "slow_read", "type": "DQL", "source": "$dsName", "template": { "id": "$tplId", "version": 1 },
                    "output": { "target": "caller" }, "depends_on": [] }
                ]"""
            val created =
                given()
                    .port(port)
                    .contentType(ContentType.JSON)
                    .asSession(adminSession)
                    .body("""{"name": "$pipeId", "nodes": $nodes}""")
                    .post("/api/v1/pipelines")
            created.statusCode shouldBe 201
            return created.jsonPath().getString("data.id")
        }

        private fun awaitExecutionSuccess(
            port: Int,
            adminSession: String,
            executionId: String,
        ) {
            val deadline = System.currentTimeMillis() + 60_000L
            while (System.currentTimeMillis() < deadline) {
                val status =
                    given()
                        .port(port)
                        .asSession(adminSession)
                        .get("/api/v1/executions/$executionId")
                        .then()
                        .statusCode(200)
                        .extract()
                        .jsonPath()
                        .getString("data.status")
                if (status == "SUCCESS") return
                if (status == "ABORTED" || status == "FAILED") {
                    throw AssertionError("execution $executionId ended $status after stream factor reset")
                }
                Thread.sleep(500L)
            }
            throw AssertionError("execution $executionId did not reach SUCCESS within 60 s")
        }

        private fun seedSuperAdmin() {
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                                "VALUES ('$SUPER_ADMIN_ID', '$SUPER_ADMIN_EMAIL', 'Replica Super', 'local', " +
                                "'$SUPER_ADMIN_EMAIL', TRUE, TRUE) ON CONFLICT (id) DO NOTHING",
                        ),
                    )
                }
            }
            E2eSession.seedAuthenticator(pg.jdbcUrl, pg.username, pg.password, SUPER_ADMIN_ID)
        }

        private fun insertLocalUser(
            email: String,
            password: String,
        ): String {
            val id = UUID.randomUUID().toString()
            val hash = E2eAuth.argon2Hash(password)
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute(
                        SharedE2e.withHumanDirectory(
                            "INSERT INTO public.users " +
                                "(id, email, display_name, provider, provider_subject, is_active, is_admin, password_hash) " +
                                "VALUES ('$id', '$email', 'Replica Member', 'local', '$email', TRUE, FALSE, '$hash')",
                        ),
                    )
                }
            }
            return id
        }
    }
}
