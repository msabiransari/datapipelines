package co.datapipelines.integration

import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.authorization.SystemActionPin
import co.datapipelines.authorization.SystemWriteTarget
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
    /** Its web origin; null for a native application, which has none. */
    private val origin: String? = ORIGIN,
    private val redirect: String = REDIRECT,
    /** The System resource of the installation's issuer: its base URL's API root. */
    private val resource: String = RESOURCE,
) {
    private val challenge =
        Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)),
        )

    fun parameters(): Map<String, String> =
        mapOf(
            "response_type" to "code",
            "client_id" to id.toString(),
            "redirect_uri" to redirect,
            "state" to STATE,
            "code_challenge" to challenge,
            "code_challenge_method" to "S256",
            "resource" to resource,
        )

    /** The same application, its next request sent through the server at [port]. */
    fun via(
        port: Int,
        address: String? = this.address,
    ) = OauthLiveClient(id, port, address, verifier, origin, redirect, resource)

    private fun given() = OauthLiveClient.from(port, address)

    private fun page() = given().apply { if (origin != null) header("Origin", origin) }

    /** Asks for a code; [selectors] make it the pickup of one confirmed delegation. */
    fun authorize(
        cookies: Map<String, String> = emptyMap(),
        selectors: Map<String, String> = emptyMap(),
    ): Response =
        given()
            .cookies(cookies)
            .redirects()
            .follow(false)
            .queryParams(parameters() + selectors)
            .get(AUTHORIZE)

    /** The return of a browser that has signed in: the same route with no parameters. */
    fun resume(cookies: Map<String, String>): Response =
        given()
            .cookies(cookies)
            .redirects()
            .follow(false)
            .get(AUTHORIZE)

    /** Redeems [code]; a [purpose] names a code that is not an ordinary one. */
    fun redeem(
        code: String,
        purpose: String? = null,
    ): Response =
        page()
            .contentType(ContentType.URLENC)
            .formParams(
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "client_id" to id.toString(),
                    "redirect_uri" to redirect,
                    "resource" to resource,
                    "code_verifier" to verifier,
                ) + listOfNotNull(purpose?.let { "purpose" to it }),
            ).post(TOKEN)

    fun revoke(token: String): Response =
        page()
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
        fun returned(
            location: String,
            redirect: String = REDIRECT,
        ): Map<String, String> {
            check(location.startsWith("$redirect?")) { "not the registered return: ${location.substringBefore('?')}" }
            return URI(location).rawQuery.split("&").associate {
                it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), Charsets.UTF_8)
            }
        }
    }
}

/** The rows of one installation with an approved browser client behind the provider [registrationId] (#1239). */
internal class OauthLiveInstallation(
    val owner: JdbcTemplate,
    val script: OauthLiveScript,
    registrationId: String,
    /** The System resource its clients are registered for, as [OauthLiveClient.resource] names it. */
    private val resource: String = OauthLiveClient.RESOURCE,
) {
    private val operator = person("oauth-operator-${UUID.randomUUID()}@example.test")
    val workspace: UUID = UUID.randomUUID()
    private val provider =
        owner.queryForMap("SELECT id, revision FROM public.auth_providers WHERE registration_id = ?", registrationId)
    private val approval: UUID = UUID.randomUUID()
    private val nativeApproval: UUID = UUID.randomUUID()
    val browser: UUID

    init {
        owner.update(
            "INSERT INTO public.workspaces (id, name, display_name, created_by) VALUES (?, ?, 'OAuth', ?)",
            workspace,
            "oauth-${workspace.toString().take(SLUG_CHARS)}",
            operator,
        )
        approve(approval, "browser", OauthLiveClient.ORIGIN, OauthLiveClient.REDIRECT)
        approve(nativeApproval, "native", null, NATIVE_REDIRECT)
        browser = browserClient()
        script.writeTarget = SystemWriteTarget(workspace, DATASOURCE)
    }

    /** One more browser client behind the same approval. */
    fun browserClient(): UUID = unenteredBrowserClient().also(::enter)

    /** A browser client nobody approved an entry for yet; [enter] does. */
    fun unenteredBrowserClient(): UUID = client("serving_browser", "browser", OauthLiveClient.ORIGIN, "[\"${OauthLiveClient.REDIRECT}\"]")

    fun enter(client: UUID) = enter(client, "browser", approval)

    /** A native client, which has no web origin, behind an approval of its own. */
    fun nativeClient(): UUID =
        client("serving_native", "native", null, "[\"$NATIVE_REDIRECT\"]").also { enter(it, "native", nativeApproval) }

    fun client(
        profile: String,
        kind: String,
        origin: String?,
        redirects: String,
        id: UUID = UUID.randomUUID(),
    ): UUID {
        owner.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) VALUES (?, ?, ?, 'Synthetic', ?, ?, CAST(? AS jsonb), ?, 1)",
            id,
            profile,
            kind,
            resource,
            origin,
            redirects,
            operator,
        )
        return id
    }

    private fun enter(
        client: UUID,
        kind: String,
        by: UUID,
    ) {
        owner.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, ?, 1, ?, ?, ?)",
            UUID.randomUUID(),
            client,
            by,
            kind,
            provider["id"],
            provider["revision"],
            resource,
        )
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
            resource,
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

    /** [userId] may use [clientId] in the workspace, for both actions these suites know. */
    fun admission(
        clientId: UUID,
        userId: UUID,
    ) {
        val admission =
            OauthLiveScript.Admission(
                UUID.randomUUID(),
                workspace,
                "author",
                listOf(READ, WRITE).map { SystemActionPin(it, UUID.randomUUID(), 1, null, "policy:1") },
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

    /** The closure receipts naming [userId], as trigger and state, oldest first. */
    fun receipts(userId: UUID): List<String> =
        texts("SELECT trigger_kind || ' ' || state FROM public.oauth_revocations WHERE subject_user_id = ? ORDER BY created_at", userId)

    /** What the closures of [userId] ended, one entry per finished transition. */
    fun transitions(userId: UUID): List<String> =
        texts(
            "SELECT t.target_kind FROM public.oauth_revocation_targets t JOIN public.oauth_revocations r ON r.id = t.revocation_id " +
                "JOIN public.write_transitions w ON w.transition_id = t.transition_id WHERE r.subject_user_id = ? " +
                "AND w.completed_at IS NOT NULL ORDER BY t.target_kind",
            userId,
        )

    /** How many grants of [service] are in each state. */
    fun grants(service: OauthLiveService): Map<String, Int> =
        listOf("ACTIVE", "REVOKED")
            .associateWith { count("oauth_grants", "client_id = '${service.id}' AND state = '$it'") }
            .filterValues { it > 0 }

    private fun texts(
        sql: String,
        id: UUID,
    ): List<String> = owner.query(sql, { row, _ -> row.getString(1) }, id)

    /** The waiting attempt of [locator] has run out of time; returns how many attempts that was. */
    fun expireAttempt(locator: String): Int =
        owner.update(
            "UPDATE public.oauth_attempts SET created_at = created_at - INTERVAL '20 minutes', " +
                "expires_at = expires_at - INTERVAL '20 minutes' WHERE locator_digest = ? AND state = 'PENDING'",
            OpaqueSecrets.locatorDigest(locator),
        )

    private fun approve(
        id: UUID,
        kind: String,
        origin: String?,
        redirect: String,
    ) {
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) VALUES (?, 'system', ?, ?, ?, ?, ?, ?)",
            id,
            provider["id"],
            provider["revision"],
            kind,
            origin,
            redirect,
            operator,
        )
    }

    companion object {
        const val READ = "dashboard.read"
        const val WRITE = "dashboard.execute"
        const val DATASOURCE = "live-warehouse"
        const val NATIVE_REDIRECT = "https://native.example.test/cb"
        private const val SLUG_CHARS = 8
    }
}
