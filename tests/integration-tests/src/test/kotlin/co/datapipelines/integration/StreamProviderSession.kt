package co.datapipelines.integration

import co.datapipelines.auth.UserService
import io.kotest.matchers.shouldBe
import io.restassured.RestAssured.given
import org.springframework.context.ApplicationContext
import java.sql.DriverManager
import java.util.UUID

/**
 * #1338 r6 S1 (C2S-2): a provider-signed-in subscriber for the open-stream revocation cases. [create] gives a seeded human
 * an ACTIVE, System-enabled provider and the directory binding a provider sign-in stores, pinned the way a real sign-in
 * pins them (#1293, #1337); [session] is that person's provider session cookie; [reset] is a second super admin's identity
 * reset through the application's own [UserService] bean; [cleanup] removes the provider again, because these contexts are
 * shared with suites that sign in with passwords only.
 */
internal class StreamProviderSession private constructor(
    val userId: String,
    val email: String,
    val providerPin: Pair<String, Long>,
    val bindingPin: Pair<String, Long>,
) {
    /** A provider session (`amr` `oidc`) of this person with [workspace] active, signed with [secret]. */
    fun session(
        secret: String,
        workspace: String?,
    ): String =
        E2eSession.jwt(
            secret,
            userId,
            email,
            workspace = workspace,
            loginMethod = "oidc",
            providerPin = providerPin,
            bindingPin = bindingPin,
        )

    /** The identity reset a super admin performs, through the running application's account service. */
    fun reset(
        context: ApplicationContext,
        actorId: String,
    ) {
        context.getBean(UserService::class.java).resetIdentity(UUID.fromString(userId), UUID.fromString(actorId)) shouldBe true
        bindingState() shouldBe "REVOKED"
    }

    /** The binding row's state as stored. */
    fun bindingState(): String? = query("SELECT state FROM public.auth_identity_bindings WHERE id = '${bindingPin.first}'")

    /** A new request with [session] is refused `401 auth.session.invalid`: the filter's own answer after the reset. */
    fun assertRefusedAtTheFilter(
        port: Int,
        session: String,
    ) {
        val response =
            given()
                .port(port)
                .cookie("dp_session", session)
                .get("/api/v1/workspaces")
                .then()
                .extract()
        response.statusCode() shouldBe UNAUTHORIZED
        response.jsonPath().getString("error.code") shouldBe "auth.session.invalid"
    }

    fun cleanup() {
        exec("DELETE FROM public.auth_identity_bindings WHERE provider_id = '${providerPin.first}'")
        exec("DELETE FROM public.auth_provider_namespaces WHERE provider_id = '${providerPin.first}'")
        exec("DELETE FROM public.auth_providers WHERE id = '${providerPin.first}'")
    }

    companion object {
        private const val UNAUTHORIZED = 401

        /** A provider and its live binding for the seeded human [userId], whose address is [email]. */
        fun create(
            userId: String,
            email: String,
        ): StreamProviderSession {
            val providerId = UUID.randomUUID().toString()
            val name = "stream-idp-${providerId.take(8)}"
            exec(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                    authorization_uri, token_uri, callback_uri, client_id, credential_ref, credential_version, owner_id,
                    current_version, revision, metadata_expires_at, created_at, updated_at
                ) VALUES ('$providerId', '$name', 'oidc', 'ACTIVE', TRUE, '$name', 'https://$name.example',
                          'https://$name.example/.well-known/openid-configuration', 'https://$name.example/jwks',
                          'https://$name.example/authorize', 'https://$name.example/token',
                          'http://localhost:8080/login/oauth2/code/$name', 'e2e-client', 'e2e-cred', 1, 'system', 1, 1,
                          NOW() + INTERVAL '1 hour', NOW(), NOW())
                """.trimIndent(),
            )
            exec(
                """
                INSERT INTO public.auth_provider_namespaces (
                    provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
                ) SELECT id, 1, 'oidc_issuer', issuer_uri, 'oidc-sub', 'e2e', 'VERIFIED'
                    FROM public.auth_providers WHERE id = '$providerId'
                """.trimIndent(),
            )
            val bindingId = UUID.randomUUID().toString()
            exec(
                """
                INSERT INTO public.auth_identity_bindings (
                    id, identity_id, side, local_account_id, provider_id, provider_revision, namespace_kind, namespace_value,
                    subject, state, ever_active, generation, revision
                ) SELECT '$bindingId', u.auth_identity_id, 'system', u.id, '$providerId', 1, 'oidc_issuer', p.issuer_uri,
                         u.provider_subject, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1
                    FROM public.users u CROSS JOIN public.auth_providers p
                   WHERE u.id = '$userId' AND p.id = '$providerId'
                """.trimIndent(),
            )
            val session = StreamProviderSession(userId, email, providerId to 1L, bindingId to 1L)
            session.bindingState() shouldBe "ACTIVE"
            return session
        }

        private fun exec(sql: String) {
            val pg = SharedE2e.postgres
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c -> c.createStatement().use { it.execute(sql) } }
        }

        private fun query(sql: String): String? {
            val pg = SharedE2e.postgres
            // Closing the statement also closes its result set (java.sql.Statement.close).
            return DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { c ->
                c.createStatement().use { statement ->
                    val rows = statement.executeQuery(sql)
                    if (rows.next()) rows.getString(1) else null
                }
            }
        }
    }
}
