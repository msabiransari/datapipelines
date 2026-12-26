package co.datapipelines.integration

import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.authorization.SystemActionPin
import com.fasterxml.jackson.databind.ObjectMapper
import io.restassured.RestAssured
import io.restassured.http.ContentType
import io.restassured.response.Response
import io.restassured.specification.RequestSpecification
import org.springframework.jdbc.core.JdbcTemplate
import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID

/** What an application holds of one authorization request it started: its verifier, and where its answer comes back. */
internal class OauthLiveClient(
    val id: UUID,
    val port: Int,
    /** The caller's address as the trusted proxy names it; null for a direct connection. */
    val address: String? = null,
    private val verifier: String = OpaqueSecrets.generate(),
) {
    private val challenge =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )

    fun parameters(): Map<String, String> =
        mapOf(
            "response_type" to "code",
            "client_id" to id.toString(),
            "redirect_uri" to REDIRECT,
            "state" to STATE,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "resource" to RESOURCE,
        )

    /** The same application, its next request sent through the server at [port]. */
    fun via(
        port: Int,
        address: String? = this.address,
    ) = OauthLiveClient(id, port, address, verifier)

    private fun given() = OauthLiveClient.from(port, address)

    fun authorize(cookies: Map<String, String> = emptyMap()): Response =
        given()
            .cookies(cookies)
            .redirects()
            .follow(false)
            .queryParams(parameters())
            .get(AUTHORIZE)

    /** The return of a browser that has signed in: the same route with no parameters. */
    fun resume(cookies: Map<String, String>): Response =
        given()
            .cookies(cookies)
            .redirects()
            .follow(false)
            .get(AUTHORIZE)

    fun redeem(code: String): Response =
        given()
            .header("Origin", ORIGIN)
            .contentType(ContentType.URLENC)
            .formParams(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to id.toString(),
                    "redirect_uri" to REDIRECT,
                    "resource" to RESOURCE,
                    "code_verifier" to verifier,
                ),
            ).post(TOKEN)

    fun revoke(token: String): Response =
        given()
            .header("Origin", ORIGIN)
            .contentType(ContentType.URLENC)
            .formParams(mapOf("token" to token, "client_id" to id.toString()))
            .post(REVOKE)

    companion object {
        const val TOKEN = "/oauth2/token"
        const val REVOKE = "/oauth2/revoke"

        const val AUTHORIZE = "/oauth2/authorize"
        const val ORIGIN = "https://app.example.test"
        const val REDIRECT = "https://app.example.test/cb"
        const val STATE = "caller-state"
        const val RESOURCE = OauthLiveApp.BASE_URL + "/api/system/v1/"

        fun from(
            port: Int,
            address: String?,
        ): RequestSpecification = RestAssured.given().port(port).apply { if (address != null) header("X-Forwarded-For", address) }

        /** What a resource token says, read without checking it. */
        fun claims(token: String): Map<*, *> = ObjectMapper().readValue(Base64.getUrlDecoder().decode(token.split('.')[1]), Map::class.java)

        /** The parameters an answer was sent back with. */
        fun returned(location: String): Map<String, String> {
            check(location.startsWith("$REDIRECT?")) { "not the registered return: ${location.substringBefore('?')}" }
            return URI(location).rawQuery.split("&").associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
        }
    }
}

/** The rows of one installation with an approved browser client behind the provider [registrationId] (#1239). */
internal class OauthLiveInstallation(
    private val owner: JdbcTemplate,
    private val script: OauthLiveScript,
    registrationId: String,
) {
    private val operator = person("oauth-operator-${UUID.randomUUID()}@example.test")
    val workspace: UUID = UUID.randomUUID()
    private val provider =
        owner.queryForMap("SELECT id, revision FROM public.auth_providers WHERE registration_id = ?", registrationId)
    private val approval: UUID = UUID.randomUUID()
    val browser: UUID

    init {
        owner.update(
            "INSERT INTO public.workspaces (id, name, display_name, created_by) VALUES (?, ?, 'OAuth', ?)",
            workspace,
            "oauth-${workspace.toString().take(SLUG_CHARS)}",
            operator,
        )
        approve()
        browser = browserClient()
    }

    /** One more browser client behind the same approval. */
    fun browserClient(): UUID {
        val id = UUID.randomUUID()
        owner.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, 'serving_browser', 'browser', 'Synthetic', ?, ?, CAST(? AS jsonb), ?, 1)",
            id,
            OauthLiveClient.RESOURCE,
            OauthLiveClient.ORIGIN,
            "[\"${OauthLiveClient.REDIRECT}\"]",
            operator,
        )
        owner.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', 1, ?, ?, ?)",
            UUID.randomUUID(),
            id,
            approval,
            provider["id"],
            provider["revision"],
            OauthLiveClient.RESOURCE,
        )
        return id
    }

    /** A person who signs in with a password. */
    fun person(
        email: String,
        password: String = UUID.randomUUID().toString(),
        mustChange: Boolean = false,
    ): UUID {
        val id = UUID.randomUUID()
        owner.execute(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO public.users (
                    id, email, display_name, provider, provider_subject, is_active, is_admin, password_hash, must_change_password
                )
                VALUES ('$id', '$email', 'OAuth Member', 'local', '$email', TRUE, FALSE, '${E2eAuth.argon2Hash(password)}', $mustChange)
                """.trimIndent(),
            ),
        )
        return id
    }

    fun userId(email: String): UUID =
        requireNotNull(owner.queryForObject("SELECT id FROM public.users WHERE email = ?", UUID::class.java, email))

    /** [userId] belongs to the workspace and may use [clients] there. */
    fun admit(
        userId: UUID,
        clients: List<UUID> = listOf(browser),
    ) {
        owner.update("INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')", workspace, userId)
        clients.forEach { admission(it, userId) }
    }

    /** A service with one key, a service account and an admission to the workspace. */
    fun service(): OauthLiveService {
        val service = OauthLiveService()
        owner.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, owner_user_id, owner_epoch) " +
                "VALUES (?, 'serving_service', 'confidential', 'Synthetic service', ?, ?, 1)",
            service.id,
            OauthLiveClient.RESOURCE,
            operator,
        )
        owner.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'Synthetic service', 'service', ?, TRUE, FALSE, 'service')",
            service.account,
            "oauth-service-${service.account}@example.test",
            "oauth-service-${service.account}",
        )
        owner.update(
            "INSERT INTO public.oauth_system_services (id, client_id, user_id) VALUES (gen_random_uuid(), ?, ?)",
            service.id,
            service.account,
        )
        owner.update(
            "INSERT INTO public.oauth_system_service_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            service.id,
            OauthLiveService.KID,
            service.publicJwk(),
        )
        admission(service.id, service.account)
        return service
    }

    private fun admission(
        clientId: UUID,
        userId: UUID,
    ) {
        val admission =
            OauthLiveScript.Admission(
                UUID.randomUUID(),
                workspace,
                "author",
                listOf(SystemActionPin(READ, UUID.randomUUID(), 1, null, "policy:1")),
            )
        owner.update(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope, workspace_id, role_ceiling) " +
                "VALUES (?, ?, ?, 'workspace', ?, 'author')",
            admission.id,
            clientId,
            userId,
            workspace,
        )
        script.admissions[clientId to userId] = admission
    }

    fun count(
        table: String,
        where: String = "TRUE",
    ): Int = requireNotNull(owner.queryForObject("SELECT count(*) FROM public.$table WHERE $where", Int::class.java))

    /** The waiting attempt of [locator] has run out of time; returns how many attempts that was. */
    fun expireAttempt(locator: String): Int =
        owner.update(
            "UPDATE public.oauth_attempts SET created_at = created_at - INTERVAL '20 minutes', " +
                "expires_at = expires_at - INTERVAL '20 minutes' WHERE locator_digest = ? AND state = 'PENDING'",
            OpaqueSecrets.locatorDigest(locator),
        )

    private fun approve() {
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) VALUES (?, 'system', ?, ?, 'browser', ?, ?, ?)",
            approval,
            provider["id"],
            provider["revision"],
            OauthLiveClient.ORIGIN,
            OauthLiveClient.REDIRECT,
            operator,
        )
    }

    companion object {
        const val READ = "dashboard.read"
        private const val SLUG_CHARS = 8
    }
}
