package co.datapipelines.integration

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.auth.Permission
import co.datapipelines.auth.PermissionResolution
import co.datapipelines.auth.PermissionResolver
import co.datapipelines.auth.PermissionResolverInstallation
import co.datapipelines.auth.WorkspaceRole
import io.kotest.matchers.shouldBe
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.BufferedInputStream
import java.net.Socket
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.security.SecureRandom
import java.util.UUID

internal data class SignedInLocalUser(
    val userId: UUID,
    val email: String,
    val password: String,
    val totpSecret: String,
    val sessionJwt: String,
)

/**
 * Shared two-peer real-Tomcat, real-Redis RESP inspection, and genuine local-login + TOTP MFA
 * helpers for `#1354-r2.1`..`#1354-r2.4` integration proofs.
 */
internal object PagesTwoPeerHelpers {
    private const val REDIS_CONNECT_TIMEOUT_MS = 5_000
    private val RANDOM = SecureRandom()
    private const val BASE32 = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    /** Lists live preview handoff keys (`dp:pages:pv:tok:*`) directly in Redis via RESP `KEYS`. */
    fun listRedisKeys(
        host: String,
        port: Int,
        pattern: String = "dp:pages:pv:tok:*",
    ): Set<String> =
        Socket(host, port).use { sock ->
            sock.soTimeout = REDIS_CONNECT_TIMEOUT_MS
            val patBytes = pattern.toByteArray(StandardCharsets.UTF_8)
            val cmd = "*2\r\n\$4\r\nKEYS\r\n\$${patBytes.size}\r\n$pattern\r\n"
            val out = sock.getOutputStream()
            out.write(cmd.toByteArray(StandardCharsets.UTF_8))
            out.flush()
            readRespStringSet(BufferedInputStream(sock.getInputStream()))
        }

    /** Counts live preview handoff keys (`dp:pages:pv:tok:*`) directly in Redis via RESP `KEYS`. */
    fun countRedisKeys(
        host: String,
        port: Int,
        pattern: String = "dp:pages:pv:tok:*",
    ): Int = listRedisKeys(host, port, pattern).size

    private fun readRespStringSet(input: BufferedInputStream): Set<String> {
        val header = readRespLine(input)
        check(header.startsWith("*")) { "Unexpected Redis RESP reply: $header" }
        val count = header.substring(1).toInt()
        val keys = linkedSetOf<String>()
        repeat(count) {
            val bulkLenLine = readRespLine(input)
            check(bulkLenLine.startsWith("$")) { "Unexpected Redis bulk header: $bulkLenLine" }
            val len = bulkLenLine.substring(1).toInt()
            if (len >= 0) {
                val buf = ByteArray(len + 2)
                var offset = 0
                while (offset < buf.size) {
                    val read = input.read(buf, offset, buf.size - offset)
                    check(read > 0) { "Unexpected EOF reading Redis bulk value" }
                    offset += read
                }
                keys.add(String(buf, 0, len, StandardCharsets.UTF_8))
            }
        }
        return keys
    }

    private fun readRespLine(input: BufferedInputStream): String {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            check(b >= 0) { "Unexpected EOF reading Redis line" }
            if (b == '\r'.code) {
                val lf = input.read()
                check(lf == '\n'.code) { "Expected LF after CR in Redis RESP" }
                return sb.toString()
            }
            sb.append(b.toCharArraySafe())
        }
    }

    private fun Int.toCharArraySafe(): Char = this.toChar()

    /** Shared Spring Boot env + property map containing both uppercase placeholders and dot keys. */
    @Suppress("LongParameterList")
    fun baseSpringProps(
        jdbcUrl: String,
        pgUser: String,
        pgPass: String,
        jwtSecret: String,
        redisHost: String = SharedE2e.redisHost,
        redisPort: Int = SharedE2e.redisPort,
        baseUrl: String = "http://localhost:8080",
    ): MutableMap<String, Any> =
        linkedMapOf(
            "SERVER_PORT" to "0",
            "server.port" to "0",
            "MANAGEMENT_SERVER_PORT" to "0",
            "management.server.port" to "0",
            "SPRING_DATASOURCE_URL" to jdbcUrl,
            "SPRING_DATASOURCE_USERNAME" to pgUser,
            "SPRING_DATASOURCE_PASSWORD" to pgPass,
            "spring.datasource.url" to jdbcUrl,
            "spring.datasource.username" to pgUser,
            "spring.datasource.password" to pgPass,
            "DATAPIPELINES_REDIS_HOST" to redisHost,
            "DATAPIPELINES_REDIS_PORT" to redisPort.toString(),
            "DATAPIPELINES_REDIS_PASSWORD" to "",
            "datapipelines.redis.host" to redisHost,
            "datapipelines.redis.port" to redisPort.toString(),
            "datapipelines.redis.password" to "",
            "DATAPIPELINES_JWT_SECRET" to jwtSecret,
            "datapipelines.jwt.secret" to jwtSecret,
            "DATAPIPELINES_DB_ENCRYPTION_KEY" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
            "datapipelines.db.encryption-key" to "dGVzdC1kYi1lbmNyeXB0aW9uLWtleS0zMi1ieXRlcyE=",
            "DATAPIPELINES_AUTH_LOCAL_ENABLED" to "true",
            "datapipelines.auth.local.enabled" to "true",
            "DATAPIPELINES_AUTH_BASE_URL" to baseUrl,
            "datapipelines.auth.base-url" to baseUrl,
            "datapipelines.org.currency.code" to "USD",
            "datapipelines.rate-limit.requests-per-second" to "10000",
            "datapipelines.rate-limit.requests-per-minute" to "100000",
            "datapipelines.auth.rate-limit.login-per-minute" to "1000",
            "datapipelines.auth.oauth.mfa-per-account" to "1000",
            "spring.main.allow-bean-definition-overriding" to "true",
        )

    /** Boots a real second Tomcat peer sharing the exact same PostgreSQL + Redis + mixed ingress files. */
    @Suppress("LongParameterList")
    fun bootMixedPeer(
        postgres: PostgreSQLContainer,
        redis: GenericContainer<*>,
        ingressFile: Path,
        handoffPwFile: Path,
        recoveryFile: Path,
        platformHost: String,
        previewHost: String,
        jwtSecret: String,
        extraProperties: Map<String, Any> = emptyMap(),
        extraSources: List<Class<*>> = emptyList(),
        jdbcUrl: String = postgres.jdbcUrl,
    ): ServletWebServerApplicationContext {
        val baseProps =
            baseSpringProps(
                jdbcUrl = jdbcUrl,
                pgUser = postgres.username,
                pgPass = postgres.password,
                jwtSecret = jwtSecret,
                redisHost = redis.host,
                redisPort = redis.getMappedPort(6379),
                baseUrl = "https://$platformHost",
            )
        baseProps.putAll(
            mapOf(
                "datapipelines.pages.preview-origin" to "https://$previewHost",
                "DATAPIPELINES_PAGES_PREVIEW_ORIGIN" to "https://$previewHost",
                "datapipelines.pages.ingress-listeners" to
                    "probe|probe|127.0.0.1|8080|127.0.0.1/32;external|external|0.0.0.0|8080|127.0.0.1/32",
                "DP_PAGES_INGRESS_FILE" to ingressFile.toAbsolutePath().toString(),
                "DP_PAGES_HANDOFF_PASSWORD_FILE" to handoffPwFile.toAbsolutePath().toString(),
                "DP_PAGES_PREVIEW_RECOVERY_FILE" to recoveryFile.toAbsolutePath().toString(),
            ),
        )
        baseProps.putAll(extraProperties)
        val sources = (listOf(DatapipelinesApplication::class.java) + extraSources).toTypedArray()
        return SpringApplicationBuilder(*sources)
            .properties(baseProps)
            .run("--server.port=0", "--management.server.port=0") as ServletWebServerApplicationContext
    }

    /** Seeds a real local user with Argon2 password hash, signs in via `POST /login` + real TOTP enroll, returns `dp_session`. */
    @Suppress("LongParameterList")
    fun seedAndSignInLocalUser(
        port: Int,
        host: String,
        jdbc: JdbcOperations,
        pgUrl: String,
        pgUser: String,
        pgPass: String,
        workspaceId: UUID,
        role: String = "author",
    ): SignedInLocalUser {
        val userId = UUID.randomUUID()
        val email = "local-pv-${userId.toString().take(8)}@pages1354.test"
        val password = "Pv1354-" + (1..20).map { BASE32[RANDOM.nextInt(BASE32.length)] }.joinToString("")
        jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = userId,
                    email = email,
                    displayName = "Local Preview Author",
                    provider = "local",
                    providerSubject = email,
                    isActive = true,
                    isAdmin = false,
                    passwordHash = E2eAuth.argon2Hash(password),
                )
            },
        )
        jdbc.update(
            "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, ?)",
            workspaceId,
            userId,
            role,
        )
        val cookies = linkedMapOf<String, String>()
        val loginResp = postLocalLogin(port, host, email, password, cookies)
        check(loginResp.status == 302 && loginResp.header("location") == "/auth/mfa/enroll") {
            "Expected /auth/mfa/enroll redirect, got ${loginResp.status} loc=${loginResp.header("location")}"
        }
        val enrollToken = E2eMfa.grantEnrollmentAuthorization(pgUrl, pgUser, pgPass, email)
        val csrf = cookies["dp_csrf"] ?: E2eSession.CSRF_TOKEN
        val startResp =
            rawPostForm(
                port,
                host,
                "/auth/mfa/enroll",
                mapOf("_csrf" to csrf, "stage" to "start", "enrollmentToken" to enrollToken),
                cookies,
            )
        startResp.status shouldBe 200
        absorbCookies(startResp, cookies)
        val secret = E2eMfa.extractManualSecret(startResp.body)
        E2eMfa.rememberSecret(email, secret)
        val code = E2eMfa.totpCode(secret, E2eMfa.nextStep(email))
        val verifyResp =
            rawPostForm(
                port,
                host,
                "/auth/mfa/enroll",
                mapOf("_csrf" to csrf, "stage" to "verify", "code" to code),
                cookies,
            )
        check(verifyResp.status in listOf(302, 303)) { "MFA enroll verify failed: ${verifyResp.status}" }
        absorbCookies(verifyResp, cookies)
        val jwt = requireNotNull(cookies[E2eSession.COOKIE]) { "dp_session cookie missing after MFA enrollment" }
        return SignedInLocalUser(userId, email, password, secret, jwt)
    }

    /** Executes a REAL subsequent sign-in (`POST /login` + `POST /auth/mfa/challenge`) issuing a fresh `dp_session`. */
    @Suppress("LongParameterList", "UnusedParameter")
    fun signInLocalWithMfa(
        port: Int,
        host: String,
        email: String,
        password: String,
        secret: String,
        pgUrl: String,
        pgUser: String,
        pgPass: String,
    ): String {
        val cookies = linkedMapOf<String, String>()
        val loginResp = postLocalLogin(port, host, email, password, cookies)
        check(loginResp.status == 302 && loginResp.header("location") == "/auth/mfa/challenge") {
            "Expected /auth/mfa/challenge redirect, got ${loginResp.status} loc=${loginResp.header("location")}"
        }
        val csrf = cookies["dp_csrf"] ?: E2eSession.CSRF_TOKEN
        val code = E2eMfa.totpCode(secret, E2eMfa.nextStep(email))
        val chalResp =
            rawPostForm(
                port,
                host,
                "/auth/mfa/challenge",
                mapOf("_csrf" to csrf, "code" to code),
                cookies,
            )
        check(chalResp.status in listOf(302, 303)) { "MFA challenge failed: ${chalResp.status} loc=${chalResp.header("location")}" }
        absorbCookies(chalResp, cookies)
        return requireNotNull(cookies[E2eSession.COOKIE]) { "dp_session cookie missing after MFA challenge" }
    }

    private fun postLocalLogin(
        port: Int,
        host: String,
        email: String,
        password: String,
        cookies: MutableMap<String, String>,
    ): RawHttpResponse {
        val loginGet = PagesHostDispatchTestSupport.rawHttp(port, "GET", "/login", host)
        absorbCookies(loginGet, cookies)
        val csrf = cookies.getOrPut("dp_csrf") { E2eSession.CSRF_TOKEN }
        val resp =
            rawPostForm(
                port,
                host,
                "/login",
                mapOf("_csrf" to csrf, "email" to email, "password" to password),
                cookies,
            )
        absorbCookies(resp, cookies)
        return resp
    }

    fun rawPostForm(
        port: Int,
        host: String,
        path: String,
        fields: Map<String, String>,
        cookies: Map<String, String>,
    ): RawHttpResponse {
        val body =
            fields.entries.joinToString("&") { (k, v) ->
                "${URLEncoder.encode(k, StandardCharsets.UTF_8)}=${URLEncoder.encode(v, StandardCharsets.UTF_8)}"
            }
        val cookieHeader = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
        val headers =
            buildMap {
                if (cookieHeader.isNotEmpty()) put("Cookie", cookieHeader)
                put("Origin", "https://$host")
                cookies["dp_csrf"]?.let { put(E2eSession.CSRF_HEADER, it) }
            }
        return PagesHostDispatchTestSupport.rawHttp(port, "POST", path, host, "application/x-www-form-urlencoded", body, headers)
    }

    fun absorbCookies(
        resp: RawHttpResponse,
        jar: MutableMap<String, String>,
    ) {
        for (raw in resp.headers["set-cookie"].orEmpty()) {
            val pair = raw.substringBefore(';')
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val name = pair.substring(0, eq).trim()
                val value = pair.substring(eq + 1).trim()
                if (value.isEmpty() || raw.contains("Max-Age=0", ignoreCase = true)) {
                    jar.remove(name)
                } else {
                    jar[name] = value
                }
            }
        }
    }

    /** Temporarily overrides [PermissionResolution.resolver] for a single test workspace and restores it on exit. */
    fun <T> withWorkspacePermissionOverride(
        workspaceId: UUID,
        override: (PermissionResolver, UUID?, WorkspaceRole?, Boolean, Permission) -> Boolean,
        block: () -> T,
    ): T {
        val previous = PermissionResolution.resolver
        val wrapped =
            object : PermissionResolver {
                override fun holds(
                    workspaceId: UUID?,
                    role: WorkspaceRole?,
                    superAdmin: Boolean,
                    permission: Permission,
                ): Boolean =
                    if (workspaceId == workspaceIdTarget) {
                        override(previous, workspaceId, role, superAdmin, permission)
                    } else {
                        previous.holds(workspaceId, role, superAdmin, permission)
                    }

                private val workspaceIdTarget: UUID = workspaceId
            }
        return PermissionResolverInstallation(wrapped).use { block() }
    }
}
