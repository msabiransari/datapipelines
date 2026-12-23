package co.datapipelines.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.springframework.dao.DataIntegrityViolationException
import java.sql.SQLException
import java.util.UUID

/**
 * The upgrade to public V79 and Business V4 (#1338), over the real start-up path: which rows an installation holds before,
 * after and after a restart, from public V76 with Business V1 and from public V78 with Business V3, that neither approves
 * anything, and what each foreign key of the new tables refuses in both directions.
 */
internal class EntryApprovalUpgradeStartupTest : ProviderUpgradeStartupBed() {
    @Test
    fun `E1 - from V76 and Business V1 every seeded row keeps its ID and nothing is approved, across a restart`() {
        val url = seeded("entry_upgrade_e1")
        val before = ids(url, SEEDED_TABLES)
        before.forEach { (table, ids) -> withClue(table) { ids.size shouldNotBe 0 } }

        boot(url, business = true)

        publicVersions(url).last() shouldBe "79"
        businessVersions(url) shouldContainExactly listOf("1", "2", "3", "4")
        ids(url, SEEDED_TABLES) shouldBe before
        assertDirectory(url)
        assertNothingApproved(url)
        providerRevisions(url, "trust_revision").values.toList() shouldBe listOf(1L)
        val upgraded = rows(url)

        boot(url, business = true)

        rows(url) shouldBe upgraded
        assertDirectory(url)
        assertNothingApproved(url)
    }

    @Test
    fun `E2 - from V78 and Business V3 every row stays as it was and nothing is approved, across a restart`() {
        val url = seeded("entry_upgrade_e2")
        val revisions = upgradedToV78(url)
        revisions.values.toSet() shouldBe setOf(1L, LEGACY_REVISION)
        val before = rows(url)
        before.forEach { (table, rows) -> withClue(table) { rows.size shouldNotBe 0 } }
        assertDirectory(url, listOf("1:VERIFIED", "$LEGACY_REVISION:VERIFIED"))

        repeat(STARTS) {
            boot(url, business = true)

            publicVersions(url).last() shouldBe "79"
            businessVersions(url) shouldContainExactly listOf("1", "2", "3", "4")
            rows(url) shouldBe before
            providerRevisions(url, "revision") shouldBe revisions
            providerRevisions(url, "trust_revision") shouldBe revisions
            assertDirectory(url, listOf("1:VERIFIED", "$LEGACY_REVISION:VERIFIED"))
            assertNothingApproved(url)
        }
        assertTrustRevisionConstraint(url, revisions.keys.first())
    }

    private fun assertTrustRevisionConstraint(
        url: String,
        provider: UUID,
    ) {
        val jdbc = migrator(url)
        val before = providerRevisions(url, "trust_revision")
        val sql = "UPDATE public.auth_providers SET trust_revision = ? WHERE id = ?"
        val invalid = shouldThrow<DataIntegrityViolationException> { jdbc.update(sql, 0L, provider) }
        (invalid.mostSpecificCause as SQLException).sqlState shouldBe "23514"
        val absent = shouldThrow<DataIntegrityViolationException> { jdbc.update(sql, null, provider) }
        (absent.mostSpecificCause as SQLException).sqlState shouldBe "23502"
        providerRevisions(url, "trust_revision") shouldBe before
    }

    @Test
    fun `E3 - each foreign key of the entry tables refuses a child without its parent and a parent a row names`() {
        val url = seeded("entry_upgrade_e3")
        boot(url, business = true)
        chain(url)
        val keys = EntryForeignKeys(requireNotNull(owner(url).dataSource))

        val all = keys.all()
        all.map { it.name } shouldContainExactlyInAnyOrder FOREIGN_KEYS

        all.forEach { key ->
            withClue(key.name) {
                key.deleteRule shouldBe "r"
                keys.refusalOfChildWithoutParent(key) shouldBe key.name
                keys.refusalOfParentDeletion(key) shouldBe key.name
                withClue("without the key the same deletion goes through") { keys.parentsDeletedWithout(key) shouldBe 1 }
            }
        }
    }

    /** V76 and Business V1 with a System person beside the Business principal, client, admission and link. */
    private fun seeded(name: String): String =
        prepared(name, listOf(issuerX)).also { legacySystemUser(it, "person@example.test", PROVIDER_X, "sub-system") }

    /** Build the occupied checkpoint using only the schema of the preceding release. */
    private fun upgradedToV78(url: String): Map<UUID, Long> {
        flyway(url).target("78").load().migrate()
        val jdbc = migrator(url)
        val configured = legacyProvider(url, PROVIDER_X, issuerX, 1L, systemEnabled = true)
        legacyProvider(url, "legacy-secondary", stub.issuerFor("legacy-secondary"), LEGACY_REVISION, systemEnabled = false)
        jdbc.update(
            "UPDATE public.auth_registry_state SET initialized = TRUE, initialized_at = NOW(), registry_revision = ?",
            LEGACY_REVISION,
        )
        jdbc.update(
            "INSERT INTO public.auth_registry_audit (id, correlation_id, provider_id, action, outcome, reason_code, after_revision) " +
                "VALUES (gen_random_uuid(), gen_random_uuid(), ?, 'provider.config_import', 'ALLOWED', 'config_imported', 1)",
            configured,
        )
        val reconcile =
            checkNotNull(javaClass.classLoader.getResource("db/reconciliation/V78__shared_login_directory_reconcile.sql")).readText()
        businessFlyway(url).target("2").load().migrate()
        jdbc.execute(reconcile)
        businessFlyway(url).target("3").load().migrate()
        jdbc.execute(reconcile)
        val client = owner(url).queryForObject("SELECT id FROM business_auth.clients", UUID::class.java)
        owner(url).update(
            "INSERT INTO business_auth.client_audiences (id, client_id, audience) " +
                "VALUES (gen_random_uuid(), ?, 'https://api.example/legacy')",
            client,
        )
        browserClient(url, UUID.randomUUID())
        publicVersions(url).last() shouldBe "78"
        businessVersions(url) shouldContainExactly listOf("1", "2", "3")
        count(
            owner(url),
            "information_schema.columns WHERE table_schema = 'public' AND table_name = 'auth_providers' AND column_name = 'trust_revision'",
        ) shouldBe 0L
        return providerRevisions(url, "revision")
    }

    private fun legacyProvider(
        url: String,
        registration: String,
        issuer: String,
        revision: Long,
        systemEnabled: Boolean,
    ): UUID {
        val provider = UUID.randomUUID()
        val jdbc = migrator(url)
        jdbc.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                authorization_uri, token_uri, user_info_uri, callback_uri, client_id, credential_ref, owner_id, revision
            ) VALUES (?, ?, 'oidc', ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'fixture', 'system:config_import', ?)
            """.trimIndent(),
            provider,
            registration,
            systemEnabled,
            registration,
            issuer,
            "$issuer/.well-known/openid-configuration",
            "$issuer/jwks",
            "$issuer/auth",
            "$issuer/token",
            "$issuer/userinfo",
            "http://localhost:8080/login/oauth2/code/$registration",
            "client-$registration",
            revision,
        )
        val metadataDigest = "d".repeat(64)
        jdbc.update(
            "INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json) " +
                "VALUES (?, 1, ?, jsonb_build_object('issuer', ?::text))",
            provider,
            metadataDigest,
            issuer,
        )
        jdbc.update(
            """
            INSERT INTO public.auth_provider_namespaces
                (provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state)
            VALUES (?, ?, 'oidc_issuer', ?, 'oidc:sub:v1', ?, 'VERIFIED')
            """.trimIndent(),
            provider,
            revision,
            issuer,
            "oidc:oidc:sub:v1:metadata:v1:$metadataDigest",
        )
        return provider
    }

    private fun providerRevisions(
        url: String,
        column: String,
    ): Map<UUID, Long> =
        owner(url)
            .query("SELECT id, $column FROM public.auth_providers") { row, _ ->
                row.getObject(1, UUID::class.java) to row.getLong(2)
            }.toMap()

    private fun browserClient(
        url: String,
        client: UUID,
    ) {
        owner(url).update(
            "INSERT INTO business_auth.clients (id, code, kind, display_name, pkce_method, browser_origin) " +
                "VALUES (?, 'browser-client', 'browser', 'Browser', 'S256', 'https://app.example')",
            client,
        )
        owner(url).update(
            "INSERT INTO business_auth.client_redirects (id, client_id, client_kind, exact_uri) " +
                "VALUES (gen_random_uuid(), ?, 'browser', 'https://app.example/cb')",
            client,
        )
    }

    /** One valid approval and entry on each side, with the audit row that names an approval, written as the runtime login. */
    private fun chain(url: String) {
        val client = UUID.randomUUID()
        browserClient(url, client)
        val owner = owner(url)
        val provider = owner.queryForObject("SELECT id FROM public.auth_providers WHERE issuer_uri = ?", UUID::class.java, issuerX)
        val actor = owner.queryForObject("SELECT id FROM public.users WHERE email = 'person@example.test'", UUID::class.java)
        val runtime = runtime(url)
        val approvals = listOf("system", "business").associateWith { UUID.randomUUID() }
        approvals.forEach { (side, approval) ->
            runtime.update(
                "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                    "actor_user_id) VALUES (?, ?, ?, 1, 'browser', 'https://app.example', 'https://app.example/cb', ?)",
                approval,
                side,
                provider,
                actor,
            )
        }
        runtime.update(
            "INSERT INTO public.auth_registry_audit (id, correlation_id, action, outcome, reason_code, approval_id) " +
                "VALUES (gen_random_uuid(), gen_random_uuid(), 'entry.approve', 'ALLOWED', 'applied', ?)",
            approvals["business"],
        )
        runtime.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) " +
                "VALUES (gen_random_uuid(), gen_random_uuid(), 1, ?, 'browser', 1, ?, 1, 'https://api.example')",
            approvals["system"],
            provider,
        )
        val binding = UUID.randomUUID()
        runtime.update(
            "INSERT INTO business_auth.provider_bindings (id, provider_id, client_id, audience, label) " +
                "VALUES (?, ?, ?, 'https://api.example', 'Corp X')",
            binding,
            provider,
            client,
        )
        runtime.update(
            "INSERT INTO business_auth.applications (installation_id, app_key, founding_client_id) " +
                "SELECT installation_id, ?, ? FROM business_auth.installation",
            client,
            client,
        )
        runtime.update(
            "INSERT INTO business_auth.client_entries (entry_id, installation_id, app_key, client_id, client_kind, client_revision, " +
                "provider_binding_id, provider_binding_revision, approval_id, approval_revision, provider_id, provider_revision, " +
                "audience, fixed_tenant_id) SELECT gen_random_uuid(), installation_id, ?, ?, 'browser', 1, ?, 1, ?, 1, ?, 1, " +
                "'https://api.example', default_tenant_id FROM business_auth.installation",
            client,
            client,
            binding,
            approvals["business"],
            provider,
        )
    }

    private fun ids(
        url: String,
        tables: List<String>,
    ): Map<String, List<String>> =
        tables.associateWith { owner(url).queryForList("SELECT id::text FROM ${kept(it)} t ORDER BY id", String::class.java) }

    /** Retained rows, with the original provider projection at both schema heads. */
    private fun rows(url: String): Map<String, List<String>> =
        KEPT_TABLES.associateWith {
            val projection = if (it == "public.auth_providers") "to_jsonb(t) - 'trust_revision'" else "to_jsonb(t)"
            owner(url).queryForList("SELECT jsonb_strip_nulls($projection)::text FROM ${kept(it)} t ORDER BY 1", String::class.java)
        }

    /** People only: a first start also creates the installation's own system user, which no upgrade brings. */
    private fun kept(table: String) = if (table == "public.users") "(SELECT * FROM public.users WHERE kind = 'human')" else table

    /** One import, one quarantined Business link without an email, one bound person, all at their first generation. */
    private fun assertDirectory(
        url: String,
        namespaces: List<String> = listOf("1:VERIFIED"),
    ) {
        val owner = owner(url)
        count(owner, "public.auth_registry_audit WHERE action = 'provider.config_import'") shouldBe 1L
        held(url) shouldBe "READY:-:expected=1/1:conflicts=0"
        owner.queryForObject(
            "SELECT inventory_generation || ':' || quarantined_count FROM public.auth_directory_readiness",
            String::class.java,
        ) shouldBe "1:1"
        owner.queryForList(
            "SELECT provider_revision || ':' || state FROM public.auth_provider_namespaces ORDER BY provider_revision",
            String::class.java,
        ) shouldBe namespaces
        owner.queryForList("SELECT side || ':' || generation FROM public.auth_identities", String::class.java) shouldBe listOf("system:1")
    }

    private fun assertNothingApproved(url: String) = ENTRY_TABLES.forEach { withClue(it) { count(owner(url), it) shouldBe 0L } }

    private companion object {
        const val STARTS = 2
        const val LEGACY_REVISION = 7L
        val SEEDED_TABLES =
            listOf(
                "public.users",
                "business_auth.principals",
                "business_auth.clients",
                "business_auth.client_admissions",
                "business_auth.identity_links",
                "business_auth.tenants",
            )

        /** Held at V78 and Business V3 already; the readiness row is read apart, since each start moves its revision. */
        val KEPT_TABLES =
            SEEDED_TABLES +
                listOf(
                    "public.auth_providers",
                    "public.auth_provider_versions",
                    "public.auth_registry_state",
                    "public.auth_registry_audit",
                    "public.auth_provider_namespaces",
                    "public.auth_identities",
                    "public.auth_identity_bindings",
                    "public.auth_directory_inventory",
                    "business_auth.client_redirects",
                    "business_auth.client_audiences",
                    "business_auth.installation",
                )
        val FOREIGN_KEYS =
            listOf(
                "fk_auth_entry_approvals_provider",
                "fk_auth_entry_approvals_actor",
                "fk_auth_system_entries_approval",
                "fk_auth_system_entries_provider",
                "fk_auth_registry_audit_approval",
                "fk_business_applications_installation",
                "fk_business_applications_founding_client",
                "fk_business_client_entries_application",
                "fk_business_client_entries_client",
                "fk_business_client_entries_binding",
                "fk_business_client_entries_approval",
                "fk_business_client_entries_tenant",
            )
    }
}
