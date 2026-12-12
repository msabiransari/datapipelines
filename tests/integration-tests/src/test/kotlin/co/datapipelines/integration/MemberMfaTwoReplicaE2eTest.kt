package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.utility.DockerImageName
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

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
        after.asString() shouldContain "auth.mfa_required"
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

        // 2. Primary PostgreSQL paused -> live session assurance fails closed 503 WITHOUT clearing dp_session; unpaused -> 200.
        given()
            .port(portA)
            .cookie("dp_session", session)
            .get("/api/v1/auth/me")
            .statusCode shouldBe 200
        withContainerPaused(pg.containerId) {
            val down =
                given()
                    .port(portA)
                    .cookie("dp_session", session)
                    .accept("application/json")
                    .get("/api/v1/auth/me")
            down.statusCode shouldBe 503
            down.asString() shouldContain "auth.authorization_unavailable"
            down.headers.getValues("Set-Cookie").none { it.startsWith("dp_session=") } shouldBe true
        }
        given()
            .port(portA)
            .cookie("dp_session", session)
            .get("/api/v1/auth/me")
            .statusCode shouldBe 200
    }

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

        private lateinit var pg: PostgreSQLContainer<*>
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
            )
        }

        private fun seedSuperAdmin() {
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use {
                    it.execute(
                        "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                            "VALUES ('$SUPER_ADMIN_ID', '$SUPER_ADMIN_EMAIL', 'Replica Super', 'local', " +
                            "'$SUPER_ADMIN_EMAIL', TRUE, TRUE) ON CONFLICT (id) DO NOTHING",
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
                        "INSERT INTO public.users " +
                            "(id, email, display_name, provider, provider_subject, is_active, is_admin, password_hash) " +
                            "VALUES ('$id', '$email', 'Replica Member', 'local', '$email', TRUE, FALSE, '$hash')",
                    )
                }
            }
            return id
        }
    }
}
