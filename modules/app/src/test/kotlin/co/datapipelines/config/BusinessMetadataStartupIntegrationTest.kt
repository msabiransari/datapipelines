package co.datapipelines.config

import co.datapipelines.MetadataLogins
import co.datapipelines.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.flywaydb.core.Flyway
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * Optional `business_auth` Flyway migration, privilege split, concurrent enablement, disable, and re-enable
 * lifecycle proofs (#1292) against a real PostgreSQL instance.
 */
class BusinessMetadataStartupIntegrationTest {
    private val postgres get() = SharedPostgres.postgres

    @Test
    fun `disabled startup creates no business_auth schema and keeps customer_auth empty`() {
        val url = provisionFresh("business_disabled")
        start(url, businessEnabled = false)

        val admin = adminJdbc(url)
        admin.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM pg_namespace WHERE nspname = 'business_auth')",
            Boolean::class.java,
        ) shouldBe false
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'customer_auth'",
            Int::class.java,
        ) shouldBe 0
    }

    @Test
    fun `enabled startup migrates isolated business_auth, seeds built-ins, enforces runtime privileges, and repeats cleanly`() {
        val url = provisionFresh("business_enabled")
        start(url, businessEnabled = true)
        start(url, businessEnabled = true)

        val admin = adminJdbc(url)
        val runtime = runtimeJdbc(url)
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'business_auth' AND table_type = 'BASE TABLE'",
            Int::class.java,
        ) shouldBe 65 // 64 product tables through Business V7 + flyway_schema_history
        admin.queryForObject(
            "SELECT count(*) FROM information_schema.tables WHERE table_schema = 'customer_auth'",
            Int::class.java,
        ) shouldBe 0
        runtime.queryForObject(
            "SELECT service_state FROM business_auth.installation WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "ENABLED"
        runtime.queryForObject("SELECT count(*) FROM business_auth.tenants WHERE is_default", Int::class.java) shouldBe 1
        runtime.queryForObject("SELECT count(*) FROM business_auth.permissions", Int::class.java) shouldBe 6
        runtime.queryForObject("SELECT count(*) FROM business_auth.principals", Int::class.java) shouldBe 0
        runtime.queryForObject("SELECT count(*) FROM business_auth.assignments", Int::class.java) shouldBe 0
        runtime.queryForObject("SELECT count(*) FROM business_auth.assignment_hold_members", Int::class.java) shouldBe 0

        assertSqlState42501 { runtime.queryForObject("SELECT count(*) FROM business_auth.flyway_schema_history", Int::class.java) }
        assertSqlState42501 { runtime.execute("CREATE TABLE business_auth.unwanted (id int)") }
        assertSqlState42501 { runtime.execute("TRUNCATE business_auth.audit_events") }
        // The writer takes a share lock on the readiness row (#1337), which needs one column's UPDATE and no more.
        runtime.queryForObject("SELECT phase FROM public.auth_directory_readiness FOR SHARE", String::class.java) shouldBe "READY"
        assertSqlState42501 { runtime.update("UPDATE public.auth_directory_readiness SET phase = 'HELD'") }
        runtime.queryForObject(
            "SELECT phase FROM public.auth_directory_readiness WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "READY"
    }

    @Test
    fun `btree_gist in another schema refuses Business enablement but standalone still starts`() {
        val url = provisionFresh("business_gist_wrong_schema")
        start(url, businessEnabled = false)
        val admin = adminJdbc(url)
        admin.execute("CREATE EXTENSION btree_gist WITH SCHEMA public")
        start(url, businessEnabled = false)
        val refusal = shouldThrow<RuntimeException> { start(url, businessEnabled = true) }
        refusal.message shouldContain "Business V5 requires btree_gist in business_auth"
        admin.queryForObject("SELECT to_regclass('business_auth.assignment_hold_members')::text", String::class.java) shouldBe null
        admin.queryForObject(
            "SELECT count(*) FROM business_auth.flyway_schema_history WHERE script = 'R__tenant_role_cardinality_downgrade_barrier.sql'",
            Long::class.java,
        ) shouldBe 1L
    }

    @Test
    fun `concurrent enablement by two replicas serializes cleanly to one installation`() {
        val url = provisionFresh("business_concurrent")
        start(url, businessEnabled = false)

        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures =
                (1..2).map {
                    pool.submit(
                        Callable {
                            ready.countDown()
                            go.await(10, TimeUnit.SECONDS)
                            start(url, businessEnabled = true)
                            true
                        },
                    )
                }
            ready.await(10, TimeUnit.SECONDS) shouldBe true
            go.countDown()
            futures.forEach { it.get(30, TimeUnit.SECONDS) shouldBe true }
        } finally {
            pool.shutdownNow()
        }

        val runtime = runtimeJdbc(url)
        runtime.queryForObject("SELECT count(*) FROM business_auth.installation", Int::class.java) shouldBe 1
        runtime.queryForObject(
            "SELECT authorization_revision FROM business_auth.installation WHERE singleton_key = 1",
            Long::class.java,
        ) shouldBe 1L
    }

    @Test
    fun `disable refuses unsettled business work, succeeds when drained, and re-enable invalidates prior authority`() {
        val url = provisionFresh("business_lifecycle")
        start(url, businessEnabled = true)

        val runtime = runtimeJdbc(url)
        val (receiptId, linkId, sessionId) = seedPendingBusinessState(runtime)

        shouldThrow<IllegalStateException> { start(url, businessEnabled = false) }.message shouldContain "unsettled Business"

        runtime.update("UPDATE business_auth.command_receipts SET state = 'APPLIED' WHERE id = ?", receiptId)
        start(url, businessEnabled = false)

        runtime.queryForObject(
            "SELECT service_state FROM business_auth.installation WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "DISABLED"
        runtime.queryForObject("SELECT count(*) FROM business_auth.principals", Int::class.java) shouldBe 1
        val protocolSession = seedUnboundProtocolSession(url)

        start(url, businessEnabled = true)
        runtime.queryForObject(
            "SELECT state FROM business_auth.sessions WHERE sid = ? AND ended_at IS NOT NULL AND session_revision = 2",
            String::class.java,
            protocolSession,
        ) shouldBe "REVOKED"
        runtime.queryForObject(
            "SELECT state FROM business_auth.session_bearers WHERE session_id = ? AND closed_at IS NOT NULL",
            String::class.java,
            protocolSession,
        ) shouldBe "CLOSED"
        runtime.queryForObject(
            "SELECT service_state FROM business_auth.installation WHERE singleton_key = 1",
            String::class.java,
        ) shouldBe "ENABLED"
        runtime.queryForObject(
            "SELECT restore_epoch FROM business_auth.installation WHERE singleton_key = 1",
            Long::class.java,
        ) shouldBe 2L
        runtime.queryForObject(
            "SELECT authorization_revision FROM business_auth.installation WHERE singleton_key = 1",
            Long::class.java,
        ) shouldBe 2L
        runtime.queryForObject("SELECT state FROM business_auth.sessions WHERE sid = ?", String::class.java, sessionId) shouldBe "REVOKED"
        runtime.queryForObject(
            "SELECT status FROM business_auth.identity_links WHERE id = ?",
            String::class.java,
            linkId,
        ) shouldBe "QUARANTINED"
        runtime.queryForObject("SELECT count(*) FROM business_auth.assignment_restore_boundaries", Long::class.java) shouldBe 0L
        val auditTypes = runtime.queryForList("SELECT action FROM business_auth.audit_events", String::class.java)
        auditTypes shouldContain "business.disabled"
        auditTypes shouldContain "business.reenabled"
    }

    /**
     * A sign-in the OAuth protocol opened without a chosen identity (#1239, Business V7). Its entry and proof are not under
     * test, so their two foreign keys are dropped in this scratch database.
     */
    private fun seedUnboundProtocolSession(url: String): UUID {
        val sid = UUID.randomUUID()
        val admin = adminJdbc(url)
        admin.execute(
            "ALTER TABLE business_auth.sessions DROP CONSTRAINT fk_business_sessions_entry, " +
                "DROP CONSTRAINT fk_business_sessions_evidence",
        )
        admin.update(
            "INSERT INTO business_auth.sessions (sid, client_id, restore_epoch, state, created_at, expires_at, protocol, entry_id, " +
                "evidence_proof_id, pins_json, last_activity_at) SELECT ?, id, 1, 'UNBOUND', now(), now() + INTERVAL '1 hour', TRUE, " +
                "gen_random_uuid(), gen_random_uuid(), '{}'::jsonb, now() FROM business_auth.clients LIMIT 1",
            sid,
        ) shouldBe 1
        admin.update(
            "INSERT INTO business_auth.session_bearers (id, session_id, client_id, bearer_digest, session_revision, context_revision, " +
                "restore_epoch, created_at, expires_at) SELECT gen_random_uuid(), sid, client_id, sha256('bearer'), 1, 1, 1, now(), " +
                "now() + INTERVAL '15 minutes' FROM business_auth.sessions WHERE sid = ?",
            sid,
        ) shouldBe 1
        return sid
    }

    @Test
    fun `disable waits for an admission in progress and then refuses because of its unsettled write`() {
        val url = provisionFresh("business_disable_race")
        start(url, businessEnabled = true)
        val observer = adminJdbc(url)
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource(url, MetadataLogins.RUNTIME).connection.use { admission ->
                admission.autoCommit = false
                val pid = holdAdmission(admission)
                val disable = pool.submit(Callable { runCatching { start(url, businessEnabled = false) }.exceptionOrNull() })
                awaitBlockedBy(observer, pid)
                admission.commit()

                val refusal = disable.get(30, TimeUnit.SECONDS)
                (refusal as? IllegalStateException)?.message.orEmpty() shouldContain "1 unsettled Business write admissions"
            }
        } finally {
            pool.shutdownNow()
        }
        observer.queryForObject("SELECT service_state FROM business_auth.installation", String::class.java) shouldBe "ENABLED"
    }

    /** Does what an admission does before it commits: the installation row shared, and one admitted Business write. */
    private fun holdAdmission(admission: Connection): Int {
        val jdbc = JdbcTemplate(SingleConnectionDataSource(admission, true))
        jdbc.queryForList("SELECT service_state FROM business_auth.installation FOR SHARE")
        jdbc.execute(ADMITTED_BUSINESS_WRITE)
        return requireNotNull(jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java))
    }

    /** Returns once another backend waits for a lock that [blockerPid] holds, seen from an autocommit connection. */
    private fun awaitBlockedBy(
        observer: JdbcTemplate,
        blockerPid: Int,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
        val blocked = "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid))"
        while (observer.queryForObject(blocked, Int::class.java, blockerPid) == 0) {
            check(System.nanoTime() < deadline) { "No backend waits for $blockerPid" }
            Thread.sleep(20)
        }
    }

    @Suppress("LongMethod") // one linear seed: every parent of the pending rows, in foreign-key order
    private fun seedPendingBusinessState(runtime: JdbcTemplate): Triple<UUID, UUID, UUID> {
        val receiptId = UUID.randomUUID()
        val principalId = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val linkId = UUID.randomUUID()
        val sessionId = UUID.randomUUID()
        val providerId = UUID.randomUUID()
        runtime.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, state, system_enabled, display_name,
                issuer_uri, discovery_uri, jwks_uri, authorization_uri, token_uri, user_info_uri,
                user_name_attribute, scopes_json, picture_hosts_json, approved_redirects_json, approved_origins_json,
                callback_uri, client_id, credential_ref, owner_id
            ) VALUES (
                ?, 'idp-example', 'oidc', 'ACTIVE', TRUE, 'IdP Example',
                'https://idp.example', 'https://idp.example/.well-known/openid-configuration',
                'https://idp.example/jwks', 'https://idp.example/auth', 'https://idp.example/token', 'https://idp.example/userinfo',
                'sub', '["openid","email","profile"]'::jsonb, '[]'::jsonb,
                '["https://dp.example/login/oauth2/code/idp-example"]'::jsonb, '["https://idp.example"]'::jsonb,
                'https://dp.example/login/oauth2/code/idp-example', 'dp-client', 'sealed:seed:v1', 'system-seed'
            )
            """.trimIndent(),
            providerId,
        )
        val identityId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        runtime.update(
            """
            INSERT INTO public.auth_provider_namespaces (
                provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
            ) VALUES (?, 1, 'oidc_issuer', 'https://idp.example', 'oidc:sub:v1', 'oidc:oidc:sub:v1:rev:1', 'VERIFIED')
            """.trimIndent(),
            providerId,
        )
        runtime.update(
            """
            INSERT INTO public.auth_identities (
                id, normalized_email, side, local_account_id, state, ever_active, generation, revision
            ) VALUES (?, 'biz-startup@example.test', 'business', ?, 'PENDING', FALSE, nextval('public.auth_directory_generation_seq'), 1)
            """.trimIndent(),
            identityId,
            principalId,
        )
        runtime.update(
            """
            INSERT INTO public.auth_identity_bindings (
                id, identity_id, side, local_account_id, provider_id, provider_revision,
                namespace_kind, namespace_value, subject, state, ever_active, generation, revision
            ) VALUES (
                ?, ?, 'business', ?, ?, 1,
                'oidc_issuer', 'https://idp.example', 'sub-1', 'PENDING', FALSE,
                nextval('public.auth_directory_generation_seq'), 1
            )
            """.trimIndent(),
            bindingId,
            identityId,
            principalId,
            providerId,
        )
        runtime.update("INSERT INTO business_auth.principals (id, kind, status) VALUES (?, 'human', 'ACTIVE')", principalId)
        runtime.update(
            "INSERT INTO business_auth.clients (id, code, display_name, kind, enabled, state, pkce_method, token_endpoint_auth_method) " +
                "VALUES (?, 'browser-1', 'Browser 1', 'browser', TRUE, 'ACTIVE', 'S256', 'none')",
            clientId,
        )
        runtime.update(
            "INSERT INTO business_auth.identity_links " +
                "(id, principal_id, provider_id, issuer, subject, status, auth_binding_id, auth_binding_side, namespace_kind) " +
                "VALUES (?, ?, ?, 'https://idp.example', 'sub-1', 'PENDING', ?, 'business', 'oidc_issuer')",
            linkId,
            principalId,
            providerId,
            bindingId,
        )
        runtime.update(
            "INSERT INTO business_auth.sessions (sid, client_id, subject_principal_id, restore_epoch, state, expires_at) " +
                "VALUES (?, ?, ?, 1, 'ACTIVE', clock_timestamp() + INTERVAL '1 hour')",
            sessionId,
            clientId,
            principalId,
        )
        runtime.update(
            "INSERT INTO business_auth.command_receipts " +
                "(id, command_identity_key, caller_principal_id, scope, command_kind, request_digest, state, " +
                "transition_id, result_ref, result_revision, correlation_id) " +
                "VALUES (?, ?, ?, 'business', 'assignment.revoke', ?, 'PENDING', ?, 'ref', 1, ?)",
            receiptId,
            "b".repeat(64),
            principalId,
            "a".repeat(64),
            UUID.randomUUID(),
            UUID.randomUUID(),
        )
        return Triple(receiptId, linkId, sessionId)
    }

    @Test
    fun `guard refuses unmanaged non-empty business_auth schema and refuses runtime SELECT on business_auth history even when disabled`() {
        val unmanagedUrl = provisionFresh("business_unmanaged")
        start(unmanagedUrl, businessEnabled = false)
        val unmanagedAdmin = adminJdbc(unmanagedUrl)
        unmanagedAdmin.execute("CREATE SCHEMA business_auth AUTHORIZATION ${MetadataLogins.MIGRATOR}")
        unmanagedAdmin.execute("CREATE TABLE business_auth.stray (id INT PRIMARY KEY)")
        unmanagedAdmin.execute("ALTER TABLE business_auth.stray OWNER TO ${MetadataLogins.MIGRATOR}")
        shouldThrow<IllegalStateException> { start(unmanagedUrl, businessEnabled = true) }.message shouldContain "unmanaged object"

        val spoiledUrl = provisionFresh("business_spoiled")
        start(spoiledUrl, businessEnabled = true)
        val spoiledAdmin = adminJdbc(spoiledUrl)
        spoiledAdmin.execute("GRANT SELECT ON business_auth.flyway_schema_history TO ${MetadataLogins.RUNTIME}")
        shouldThrow<IllegalStateException> { start(spoiledUrl, businessEnabled = false) }.message shouldContain
            "SELECT on the business_auth migration history"
    }

    private fun provisionFresh(dbName: String): String {
        val url = SharedPostgres.scratchDatabase(dbName)
        MetadataLogins.provision(url, postgres.username, postgres.password)
        return url
    }

    private fun start(
        url: String,
        businessEnabled: Boolean,
    ) {
        val migrator = dataSource(url, MetadataLogins.MIGRATOR)
        val runtime = dataSource(url, MetadataLogins.RUNTIME)
        val flyway =
            Flyway
                .configure()
                .dataSource(migrator)
                .locations("classpath:db/migration")
                .placeholders(mapOf("runtimeRole" to MetadataLogins.RUNTIME))
                .load()
        MetadataLoginGuard(MetadataLogins.RUNTIME, runtime, businessEnabled).migrate(flyway)
    }

    private fun dataSource(
        url: String,
        user: String,
    ): DataSource = DriverManagerDataSource(url, user, postgres.password)

    private fun adminJdbc(url: String): JdbcTemplate = JdbcTemplate(dataSource(url, postgres.username))

    private fun runtimeJdbc(url: String): JdbcTemplate = JdbcTemplate(dataSource(url, MetadataLogins.RUNTIME))

    private fun assertSqlState42501(block: () -> Unit) {
        val ex = shouldThrow<DataAccessException> { block() }
        val sqlState = generateSequence<Throwable>(ex) { it.cause }.filterIsInstance<SQLException>().firstOrNull()?.sqlState
        sqlState shouldBe "42501"
    }

    private companion object {
        /** One admitted Business write, shaped as the admission store stores it. */
        const val ADMITTED_BUSINESS_WRITE =
            """
            INSERT INTO public.write_admissions
                (decision_id, command_id, command_digest, deadline_at, caller_kind, caller_id, client_id, subject_id, subject_kind,
                 channel, audience, scope, resource_workspace_id, datasource_id, operation_id, resource_id, policy_id, role_id,
                 action, version, resource_version, policy_version, grant_revision)
            VALUES (gen_random_uuid(), decode(repeat('a1', 32), 'hex'), decode(repeat('b2', 32), 'hex'),
                    clock_timestamp() + INTERVAL '1 minute', 'service', 'subject', 'client', 'subject', 'service',
                    'rest', 'audience', 'business', 'workspace', 'datasource', 'operation', 'resource', 'policy', 'role',
                    'write', 1, 1, 1, 1)
            """
    }
}
