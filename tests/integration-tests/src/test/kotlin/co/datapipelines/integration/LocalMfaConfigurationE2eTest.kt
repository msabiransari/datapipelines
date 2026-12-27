package co.datapipelines.integration

import co.datapipelines.auth.UserService
import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_OK
import co.datapipelines.integration.LocalMfaApp.Companion.HTTP_UNAUTHORIZED
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #1417, row R7 for the configuration routes: a super admin signed in through a provider on a local development app, with
 * no MFA claims, through the application's own wiring. The configuration check builds a repository of its own, so these
 * cases fail if the mode never reaches it. A write is judged a second time under the configuration lock; each write case
 * lets the request filter admit the session first and changes the account while the write waits for that lock.
 */
class LocalMfaConfigurationE2eTest {
    @Test
    fun `a super admin without MFA reads and saves the configuration`() {
        val admin = ProviderAdmin()

        app.read(admin.session, "$BASE/values").statusCode shouldBe HTTP_OK
        save(admin, 7).statusCode shouldBe HTTP_OK
        save(admin, 8).statusCode shouldBe HTTP_OK
    }

    @Test
    fun `a waiting save is refused once the account is deactivated or its directory identity is disabled`() {
        val ends =
            mapOf(
                "account deactivated" to "UPDATE public.users SET is_active = FALSE WHERE id = ?",
                "directory identity disabled" to "UPDATE public.auth_identities SET state = 'DISABLED' WHERE local_account_id = ?",
            )
        ends.forEach { (label, end) ->
            withClue(label) {
                val admin = ProviderAdmin()
                val answer = whileSaveWaits(admin) { apps.jdbc.update(end, admin.member.id) shouldBe 1 }
                answer.statusCode shouldBe HTTP_UNAUTHORIZED
                answer.jsonPath().getString("error.code") shouldBe "auth.mfa_required"
                app.read(admin.session, "$BASE/values").statusCode shouldBe HTTP_UNAUTHORIZED
            }
        }
    }

    /**
     * The configuration check reads no credential binding, in either mode and since before #1417: only the request filter
     * does. A save the filter admitted before the reset therefore completes; every later request is refused.
     */
    @Test
    fun `a binding reset is enforced by the request filter and not by the configuration check`() {
        val admin = ProviderAdmin()
        val operator = apps.member(admin = true)

        val answer =
            whileSaveWaits(admin) {
                app.context.getBean(UserService::class.java).resetIdentity(admin.member.id, operator.id) shouldBe true
            }

        answer.statusCode shouldBe HTTP_OK
        val later = app.read(admin.session, "$BASE/values")
        later.statusCode shouldBe HTTP_UNAUTHORIZED
        later.jsonPath().getString("error.code") shouldBe "auth.session.invalid"
    }

    private fun save(
        admin: ProviderAdmin,
        value: Int,
        tag: String = checkNotNull(app.read(admin.session, "$BASE/values").header("ETag")),
    ): Response = app.putJson(admin.session, "$BASE/values", ConfigurationApiClient.window(value), tag)

    /** Sends a save that waits for the configuration singleton, runs [change] meanwhile, and returns the save's answer. */
    private fun whileSaveWaits(
        admin: ProviderAdmin,
        change: () -> Unit,
    ): Response {
        val tag = checkNotNull(app.read(admin.session, "$BASE/values").header("ETag"))
        val source = checkNotNull(apps.jdbc.dataSource)
        return source.connection.use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
            val saving = CompletableFuture.supplyAsync { save(admin, 9, tag) }
            try {
                awaitWaiter(saving)
                change()
            } finally {
                holder.rollback()
            }
            saving.get(WAIT_SECONDS, TimeUnit.SECONDS)
        }
    }

    private fun awaitWaiter(saving: CompletableFuture<Response>) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        while (System.nanoTime() < deadline) {
            check(!saving.isDone) { "the save answered ${saving.get().statusCode} without waiting for the lock" }
            val waiting =
                apps.jdbc.queryForObject(
                    "SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid " +
                        "WHERE NOT l.granted AND a.datname = current_database()",
                    Int::class.java,
                )
            if (waiting != 0) return
            Thread.sleep(POLL_MILLIS)
        }
        error("the save never waited for the configuration lock")
    }

    /** A super admin with a provider, the directory binding a provider sign-in stores, and a session without MFA. */
    private class ProviderAdmin {
        val member = apps.member(admin = true)
        private val provider = UUID.randomUUID()
        private val binding = UUID.randomUUID()

        init {
            val name = "local-idp-${provider.toString().take(8)}"
            apps.jdbc.update(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                    authorization_uri, token_uri, callback_uri, client_id, credential_ref, credential_version, owner_id,
                    current_version, revision, metadata_expires_at, created_at, updated_at
                ) VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, 'Local', 'https://' || ? || '.example', 'https://idp.example/d',
                          'https://idp.example/j', 'https://idp.example/a', 'https://idp.example/t', 'http://localhost:8080/cb',
                          'e2e-client', 'e2e-cred', 1, 'system', 1, 1, NOW() + INTERVAL '1 hour', NOW(), NOW())
                """.trimIndent(),
                provider,
                name,
                name,
            )
            apps.jdbc.update(
                """
                INSERT INTO public.auth_provider_namespaces (
                    provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
                ) SELECT id, 1, 'oidc_issuer', issuer_uri, 'oidc-sub', 'e2e', 'VERIFIED' FROM public.auth_providers WHERE id = ?
                """.trimIndent(),
                provider,
            )
            apps.jdbc.update(
                """
                INSERT INTO public.auth_identity_bindings (
                    id, identity_id, side, local_account_id, provider_id, provider_revision, namespace_kind, namespace_value,
                    subject, state, ever_active, generation, revision
                ) SELECT ?, u.auth_identity_id, 'system', u.id, p.id, 1, 'oidc_issuer', p.issuer_uri, u.provider_subject,
                         'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1
                    FROM public.users u CROSS JOIN public.auth_providers p WHERE u.id = ? AND p.id = ?
                """.trimIndent(),
                binding,
                member.id,
                provider,
            )
        }

        val session =
            E2eSession.jwt(
                apps.jwtSecret,
                member.id.toString(),
                member.email,
                workspace = null,
                includeMfaClaims = false,
                loginMethod = "oidc",
                providerPin = provider.toString() to 1L,
                bindingPin = binding.toString() to 1L,
                revocationEpoch = 0,
            )
    }

    companion object {
        private const val WAIT_SECONDS = 30L
        private const val POLL_MILLIS = 25L
        private lateinit var apps: LocalMfaApps
        private lateinit var app: LocalMfaApp

        @JvmStatic
        @BeforeAll
        fun boot() {
            apps = LocalMfaApps(SharedE2e.scratchDatabase("local_mfa_configuration_1417"))
            app = apps.start(DERIVED)
        }

        @JvmStatic
        @AfterAll
        fun stop() = apps.close()
    }
}
