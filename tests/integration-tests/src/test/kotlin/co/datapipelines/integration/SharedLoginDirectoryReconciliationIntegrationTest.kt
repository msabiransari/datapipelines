package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.util.UUID

/**
 * The privileged reconciliation script over upgraded installations it can not finish (#1337 A.1): an undecided legacy
 * row holds new claims for the whole installation, running the script again (what a restart does) never clears the hold,
 * and only the repair of the row releases it. Every database is migrated by the shipped scripts from real V77 rows.
 */
class SharedLoginDirectoryReconciliationIntegrationTest {
    @Test
    fun `a legacy credential whose provider is unknown holds the directory until that provider is mapped`() {
        val db = v77("reconcile_unmapped_1337")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.legacyUser("local@example.test", "local", "local@example.test")
        db.migratePublic("78")

        repeat(RESTARTS) { attempt ->
            db.reconcile()
            withClue("run $attempt") {
                db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
                db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"
                db.bindings() shouldBe emptyList()
            }
        }

        db.oidcProvider("corp", "https://corp.example")
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
        db.jdbc.queryForList(
            "SELECT outcome FROM public.auth_directory_audit WHERE action = 'directory.reconciliation' ORDER BY before_revision",
            String::class.java,
        ) shouldBe listOf("HELD", "HELD", "READY")
    }

    @Test
    fun `a disputed provider namespace holds the directory and binds nobody`() {
        val db = v77("reconcile_disputed_1337")
        val person = db.legacyUser("person@example.test", "corp", "subject-1")
        db.migratePublic("78")
        val provider = db.oidcProvider("corp", "https://corp.example", state = "DISPUTED")

        repeat(RESTARTS) { db.reconcile() }

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_DISPUTED_NAMESPACE"
        db.bindings() shouldBe emptyList()

        db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", provider) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
    }

    @Test
    fun `two accounts that name one credential both wait for an operator and row order picks no owner`() {
        val db = v77("reconcile_duplicate_1337")
        val older = db.legacyUser("older@example.test", "corp", "subject-1")
        val newer = db.legacyUser("newer@example.test", "corp-oauth", "subject-1")
        db.migratePublic("78")
        db.oidcProvider("corp", "https://corp.example")
        db.oauthAlias("corp-oauth", "https://corp.example")

        repeat(RESTARTS) { db.reconcile() }

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(older, newer).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_CREDENTIAL" }
        db.bindings() shouldBe emptyList()

        // The operator decides for the newer account by resetting the older one.
        db.jdbc.update("UPDATE public.users SET provider = 'bootstrap', provider_subject = email WHERE id = ?", older) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$newer:https://corp.example:subject-1:ACTIVE")
    }

    @Test
    fun `a Business schema that is not upgraded or has gone keeps the directory held`() {
        val db = v77("reconcile_business_1337")
        db.migrateBusinessV1()
        db.migratePublic("78")

        db.reconcile()
        db.readiness() shouldBe "HELD:business_schema_unreconciled"

        db.jdbc.execute("DROP SCHEMA business_auth CASCADE")
        repeat(RESTARTS) { db.reconcile() }
        db.readiness() shouldBe "HELD:missing_prior_business_inventory"
    }

    private fun v77(name: String): Installation {
        val ref = SharedE2e.scratchDatabase(name)
        MetadataLogins.provision(ref.jdbcUrl, ref.username, ref.password)
        return Installation(ref).also { it.migratePublic("77") }
    }

    /** One installation's database, reached with the migration login that owns it. */
    private class Installation(
        private val ref: SharedE2e.SharedPostgresRef,
    ) {
        val jdbc = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password))

        fun migratePublic(target: String) = migrate("db/migration", target, schema = null)

        fun migrateBusinessV1() = migrate("db/business-auth", "1", schema = "business_auth")

        fun reconcile() = jdbc.execute(resource("db/reconciliation/V78__shared_login_directory_reconcile.sql").readText())

        fun legacyUser(
            email: String,
            provider: String,
            subject: String,
        ): UUID {
            val id = UUID.randomUUID()
            jdbc.update(
                "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                    "VALUES (?, ?, 'Legacy', ?, ?, TRUE, FALSE)",
                id,
                email,
                provider,
                subject,
            )
            return id
        }

        fun oidcProvider(
            registration: String,
            issuer: String,
            state: String = "VERIFIED",
        ): UUID {
            val id = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                    callback_uri, client_id, credential_ref, owner_id
                ) VALUES (?, ?, 'oidc', TRUE, 'Corp', ?, ?, ?, 'http://localhost/callback', 'client', 'ref', 'system')
                """.trimIndent(),
                id,
                registration,
                issuer,
                "$issuer/.well-known/openid-configuration",
                "$issuer/jwks",
            )
            namespace(id, issuer, state)
            return id
        }

        /** An OAuth registration that a reviewed adapter mapped to the subjects of [issuer]. */
        fun oauthAlias(
            registration: String,
            issuer: String,
        ) {
            val id = UUID.randomUUID()
            jdbc.update(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, system_enabled, display_name, authorization_uri, token_uri, user_info_uri,
                    user_name_attribute, scopes_json, callback_uri, client_id, credential_ref, owner_id
                ) VALUES (?, ?, 'oauth2', TRUE, 'Corp OAuth', ?, ?, ?, 'id', '["user"]', 'http://localhost/callback', 'client',
                          'ref', 'system')
                """.trimIndent(),
                id,
                registration,
                "$issuer/authorize",
                "$issuer/token",
                "$issuer/user",
            )
            namespace(id, issuer, "VERIFIED")
        }

        private fun namespace(
            provider: UUID,
            issuer: String,
            state: String,
        ) = jdbc.update(
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) VALUES (?, 1, 'oidc_issuer', ?, 'test:rule', 'test:1', ?)",
            provider,
            issuer,
            state,
        )

        fun readiness(): String? =
            jdbc.queryForObject(
                "SELECT phase || ':' || COALESCE(hold_reason, '-') FROM public.auth_directory_readiness",
                String::class.java,
            )

        fun disposition(user: UUID): String? =
            jdbc.queryForObject(
                "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'system_user' AND source_id = ?",
                String::class.java,
                user,
            )

        fun bindings(): List<String> =
            jdbc.queryForList(
                "SELECT concat_ws(':', side, local_account_id, namespace_value, subject, state) FROM public.auth_identity_bindings",
                String::class.java,
            )

        /** Flyway reaches this module at run time only, so it is configured by name. */
        private fun migrate(
            location: String,
            target: String,
            schema: String?,
        ) {
            val flywayType = Class.forName("org.flywaydb.core.Flyway")
            val config = flywayType.getMethod("configure").invoke(null)

            fun set(
                name: String,
                type: Class<*>,
                value: Any,
            ) = config.javaClass.getMethod(name, type).invoke(config, value)
            config.javaClass
                .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
                .invoke(config, ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password)
            set("locations", Array<String>::class.java, arrayOf("filesystem:${resource(location).absolutePath}"))
            set("target", String::class.java, target)
            set("placeholders", Map::class.java, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
            if (schema != null) {
                set("schemas", Array<String>::class.java, arrayOf(schema))
                set("defaultSchema", String::class.java, schema)
            }
            val flyway = config.javaClass.getMethod("load").invoke(config)
            flywayType.getMethod("migrate").invoke(flyway)
        }

        private fun resource(relative: String): File {
            val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
            return File(root, "modules/app/src/main/resources/$relative")
        }
    }

    private companion object {
        const val RESTARTS = 2
    }
}
