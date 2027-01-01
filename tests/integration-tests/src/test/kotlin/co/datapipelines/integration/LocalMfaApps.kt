package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.integration.E2eSession.asSession
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import io.restassured.http.ContentType
import io.restassured.response.Response
import org.springframework.boot.SpringApplication
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.Base64
import java.util.UUID

/** The value of `datapipelines.auth.mfa.required` that leaves the decision to its derived default. */
internal const val DERIVED = ""

/**
 * Whole applications that share one database, one signing key and one Redis, each with a fixed authenticator mode (#1417).
 * All are local development apps on a loopback base URL, so an app started with [DERIVED] signs in without an authenticator
 * and one started with `true` requires it. A mode never changes while an app runs, so "restart in the other mode" and "a
 * second server" are both another app of this fixture.
 */
internal class LocalMfaApps(
    private val db: SharedE2e.SharedPostgresRef,
) : AutoCloseable {
    val jwtSecret = E2eSession.newSecret()
    val encryptionKey = E2eSession.newSecret()
    val jdbc = JdbcTemplate(DriverManagerDataSource(db.jdbcUrl, db.username, db.password))
    private val running = mutableListOf<ConfigurableApplicationContext>()

    init {
        E2eSession.registerSignInDb(db.jdbcUrl, db.username, db.password)
    }

    /** A seeded local account; its password is [PASSWORD]. */
    data class Member(
        val id: UUID,
        val email: String,
    )

    fun start(mfaRequired: String): LocalMfaApp {
        val context =
            SpringApplication(DatapipelinesApplication::class.java).run(
                "--server.port=0",
                "--management.server.port=0",
                "--spring.datasource.url=${db.jdbcUrl}",
                "--spring.datasource.username=${db.username}",
                "--spring.datasource.password=${db.password}",
                "--spring.datasource.hikari.maximum-pool-size=6",
                "--datapipelines.redis.host=${SharedE2e.redisHost}",
                "--datapipelines.redis.port=${SharedE2e.redisPort}",
                "--datapipelines.redis.password=",
                "--datapipelines.jwt.secret=$jwtSecret",
                "--datapipelines.db.encryption-key=$encryptionKey",
                "--datapipelines.auth.local.enabled=true",
                "--datapipelines.auth.base-url=http://localhost:8080",
                "--datapipelines.auth.mfa.required=$mfaRequired",
                "--datapipelines.auth.rate-limit.login-per-minute=1000",
            )
        running += context
        return LocalMfaApp(context)
    }

    override fun close() = running.asReversed().forEach { it.close() }

    fun member(
        admin: Boolean = false,
        mustChangePassword: Boolean = false,
        active: Boolean = true,
    ): Member {
        val email = "local-mfa-${UUID.randomUUID()}@e2e.test"
        val id =
            SharedE2e.insertHumanUser(
                jdbc = jdbc,
                email = email,
                provider = "local",
                providerSubject = email,
                isActive = active,
                isAdmin = admin,
                passwordHash = PASSWORD_HASH,
                mustChangePassword = mustChangePassword,
            )
        return Member(id, email)
    }

    /** Gives [member] an active authenticator at epoch 1 and returns its seed. */
    fun enroll(member: Member): String = E2eMfa.seedActiveFactorForEmail(db.jdbcUrl, db.username, db.password, member.email, encryptionKey)

    /** A session of an MFA sign-in, as every installation holds them when it is upgraded to this build. */
    fun mfaSession(
        member: Member,
        workspace: String? = null,
        epoch: Int = 1,
    ): String =
        E2eSession.jwt(
            jwtSecret,
            member.id.toString(),
            member.email,
            workspace,
            mfaEpoch = epoch,
            seedAuthenticator = false,
            loginMethod = "pwd",
        )

    fun workspaceWith(vararg members: Pair<Member, String>): String {
        val name = "local-mfa-${UUID.randomUUID().toString().take(8)}"
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (?, ?, 'Local MFA')", id, name)
        members.forEach { (member, role) ->
            jdbc.update("INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, ?)", id, member.id, role)
        }
        return name
    }

    /** The details of every `auth.login.success` row of [member], oldest first. */
    fun signInDetails(member: Member): List<JsonNode> =
        jdbc
            .queryForList(
                "SELECT details_json::text FROM public.audit_log WHERE event = 'auth.login.success' AND user_id = ? ORDER BY 1",
                String::class.java,
                member.id,
            ).map { parsedJson(checkNotNull(it)) }

    /** How many `auth.factor` events of [member] there are, by event name. */
    fun factorEvents(member: Member): Map<String, Int> =
        jdbc
            .queryForList(
                "SELECT event FROM public.audit_log WHERE event LIKE 'auth.factor.%' AND user_id = ?",
                String::class.java,
                member.id,
            ).map { checkNotNull(it) }
            .groupingBy { it }
            .eachCount()

    fun factorRow(member: Member): Map<String, Any?>? =
        jdbc
            .queryForList("SELECT status, epoch, last_accepted_step FROM public.member_authenticators WHERE member_id = ?", member.id)
            .singleOrNull()

    fun <T : Any> ofUser(
        member: Member,
        column: String,
        type: Class<T>,
    ): T? = jdbc.queryForObject("SELECT $column FROM public.users WHERE id = ?", type, member.id)

    companion object {
        const val PASSWORD = "Local-Sign-In-Password-1417!"
        private val PASSWORD_HASH: String by lazy { E2eAuth.argon2Hash(PASSWORD) }
    }
}

/** One running application of [LocalMfaApps], driven over HTTP. No call follows a redirect. */
internal class LocalMfaApp(
    val context: ConfigurableApplicationContext,
) {
    val port: Int = context.environment.getRequiredProperty("local.server.port").toInt()
    private val origin = "http://localhost:$port"

    private fun request() =
        given()
            .port(port)
            .redirects()
            .follow(false)

    /** The raw answer of the primary step: nothing after it is followed or completed. */
    fun signIn(
        email: String,
        password: String = LocalMfaApps.PASSWORD,
    ): Response =
        request()
            .cookie(E2eSession.CSRF_COOKIE, E2eSession.CSRF_TOKEN)
            .contentType(ContentType.URLENC)
            .formParam("_csrf", E2eSession.CSRF_TOKEN)
            .formParam("email", email)
            .formParam("password", password)
            .post("/login")

    fun read(
        session: String,
        path: String = "/api/v1/workspaces",
    ): Response =
        request()
            .cookie(E2eSession.COOKIE, session)
            .accept(ContentType.JSON)
            .get(path)

    fun page(
        session: String,
        path: String = "/dashboard",
    ): Response =
        request()
            .cookie(E2eSession.COOKIE, session)
            .accept("text/html")
            .get(path)

    fun switchTo(
        session: String,
        workspace: String,
    ): Response =
        request()
            .asSession(session)
            .contentType(ContentType.URLENC)
            .formParam("name", workspace)
            .post("/workspace/switch")

    fun recover(
        session: String,
        target: LocalMfaApps.Member,
    ): Response =
        request()
            .asSession(session)
            .header("Origin", origin)
            .post("/api/v1/auth/mfa/members/${target.id}/recovery")

    fun postJson(
        session: String,
        path: String,
        body: String,
    ): Response =
        request()
            .asSession(session)
            .contentType(ContentType.JSON)
            .body(body)
            .post(path)

    /** A configuration save against the version [tag], as the editor sends it. */
    fun putJson(
        session: String,
        path: String,
        body: String,
        tag: String,
    ): Response =
        request()
            .asSession(session)
            .header("Origin", origin)
            .header("If-Match", tag)
            .header("Idempotency-Key", UUID.randomUUID().toString())
            .contentType(ContentType.JSON)
            .body(body)
            .put(path)

    fun cancelExecution(
        session: String,
        execution: UUID,
    ): Response = request().asSession(session).delete("/api/v1/executions/$execution")

    /** One step of the sign-in or replacement ceremony at `/auth/mfa/<step>`. */
    fun mfaStep(
        step: String,
        cookies: Map<String, String>,
        vararg fields: Pair<String, String>,
    ): Response {
        val call =
            request()
                .cookies(cookies + (E2eSession.CSRF_COOKIE to E2eSession.CSRF_TOKEN))
                .header("Origin", origin)
                .header("Sec-Fetch-Site", "same-origin")
                .contentType(ContentType.URLENC)
                .formParam("_csrf", E2eSession.CSRF_TOKEN)
        fields.forEach { (name, value) -> call.formParam(name, value) }
        return call.post("/auth/mfa/$step")
    }

    /** Replaces the authenticator of the person behind [session]; the answer carries the reissued session. */
    fun replaceAuthenticator(
        session: String,
        currentSeed: String,
    ): Pair<Response, String> {
        val step = E2eMfa.currentStep()
        val start =
            mfaStep(
                "replace",
                mapOf(E2eSession.COOKIE to session),
                "stage" to "start",
                "currentPassword" to LocalMfaApps.PASSWORD,
                "currentCode" to E2eMfa.totpCode(currentSeed, step),
            )
        start.statusCode shouldBe HTTP_OK
        val newSeed = E2eMfa.extractManualSecret(start.asString())
        val cookies = mapOf(E2eSession.COOKIE to session, PRE_SESSION to checkNotNull(start.preSession()))
        val verified = mfaStep("replace", cookies, "stage" to "verify", "code" to E2eMfa.totpCode(newSeed, step))
        verified.statusCode shouldBe HTTP_FOUND
        return verified to newSeed
    }

    companion object {
        const val PRE_SESSION = "dp_mfa_tx"
        const val HTTP_OK = 200
        const val HTTP_FOUND = 302
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
    }
}

internal fun Response.location(): String? = header("Location")

/** The session this answer sets, or null when it sets none or clears it. */
internal fun Response.session(): String? = detailedCookies.getValue(E2eSession.COOKIE)?.ifBlank { null }

internal fun Response.preSession(): String? = detailedCookies.getValue(LocalMfaApp.PRE_SESSION)?.ifBlank { null }

internal fun Response.issuedSession(): String = checkNotNull(session()) { "the answer $statusCode ${location()} set no session" }

/** The answer of a judge that requires MFA: `401 auth.mfa_required` with the session cookie cleared. */
internal fun Response.shouldRequireMfa() {
    statusCode shouldBe LocalMfaApp.HTTP_UNAUTHORIZED
    jsonPath().getString("error.code") shouldBe "auth.mfa_required"
    val written = headers.getValues("Set-Cookie").filter { it.startsWith("${E2eSession.COOKIE}=") }
    withClue("Set-Cookie of the session: $written") {
        written.isNotEmpty() shouldBe true
        written.all { it.startsWith("${E2eSession.COOKIE}=;") && "Expires=Thu, 01 Jan 1970" in it } shouldBe true
    }
}

/** The claims of a session, read without judging it. */
internal fun claimsOf(session: String): JsonNode = ObjectMapper().readTree(Base64.getUrlDecoder().decode(session.split('.')[1]))
