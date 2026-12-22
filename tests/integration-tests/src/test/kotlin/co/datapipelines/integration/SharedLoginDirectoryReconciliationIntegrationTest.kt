package co.datapipelines.integration

import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.sql.SQLException
import java.util.UUID

/**
 * The privileged reconciliation script over upgraded installations it can not finish (#1337 A.1): an undecided legacy
 * row holds new claims for the whole installation, running the script again (what a restart does) never clears the hold,
 * and only the repair of the row releases it. Every database is migrated by the shipped scripts from real V77 rows.
 */
class SharedLoginDirectoryReconciliationIntegrationTest {
    @Test
    fun `disputed legacy addresses are staged and held through restarts and replicas`() {
        val legacy = DisputedInstallation(v77("reconcile_disputed_addresses_1337"))
        val db = legacy.db
        val (upper, lower, robot) = legacy.disputedPeople

        // Read back from a second connection: V78 staged every person and committed HELD with the disputes.
        val second = db.secondConnection()
        val disputed = listOf(upper to "CONFLICT_DUPLICATE_EMAIL", lower to "CONFLICT_DUPLICATE_EMAIL", robot to "CONFLICT_RESERVED_EMAIL")
        disputed.forEach { (person, disposition) -> second.disposition(person) shouldBe disposition }
        listOf(upper, lower, robot).forEach { second.identityOf(it) shouldBe null }
        listOf(upper to "Twin@Example.test", lower to "twin@example.test", robot to "robot@keys.invalid").forEach { (person, email) ->
            second.storedEmail(person) shouldBe email
        }
        second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=5:observed=1:conflicts=3"
        // A direct human insert without a directory reference still fails while the disputes stand.
        val refused = shouldThrow<DataAccessException> { db.legacyUser("direct@example.test", "local", "direct") }
        (refused.mostSpecificCause as SQLException).sqlState shouldBe "23514"
        // A disputed row can not be updated at all.
        shouldThrow<DataAccessException> { db.jdbc.update("UPDATE public.users SET display_name = 'x' WHERE id = ?", upper) }

        // One staged legacy row disappears after staging.
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", legacy.local) shouldBe 1

        repeat(RESTARTS) { attempt ->
            db.reconcile()
            withClue("restart $attempt") {
                disputed.forEach { (person, disposition) -> second.disposition(person) shouldBe disposition }
                second.disposition(legacy.returning) shouldBe "RECONCILED"
                second.counts() shouldBe "HELD:inventory_conflicts_outstanding:expected=5:observed=1:conflicts=3"
                second.presentSystemRows() shouldBe 4L
            }
        }

        // A second replica of the writer: no new reservation, while a returning undisputed person still signs in.
        db.replica().use { replica ->
            replica.newLocalAccount("newcomer@example.test").shouldBeInstanceOf<DirectoryReservationOutcome.Impaired>().reasonCode shouldBe
                SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
            replica
                .returning("https://corp.example", "subject-returning")
                .shouldBeInstanceOf<DirectoryReservationOutcome.Owned<Unit>>()
                .receipt.localAccountId shouldBe legacy.returning
        }
    }

    @Test
    fun `only the audited repair of every disputed or missing row releases the hold`() {
        val legacy = DisputedInstallation(v77("reconcile_audited_repair_1337"))
        val db = legacy.db
        val (upper, lower, robot) = legacy.disputedPeople
        val second = db.secondConnection()
        db.jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", legacy.local) shouldBe 1

        // A release without its decision on record holds everything.
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET disposition = 'STAGED', revision = revision + 1 WHERE source_id = ?",
            robot,
        ) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:repair_unaudited"
        db.audit("system_user", robot, "CONFLICT_RESERVED_EMAIL", "robot account given its owner's address")
        db.jdbc.update(
            "UPDATE public.auth_directory_inventory SET normalized_email = 'robot.owner@example.test' WHERE source_id = ?",
            robot,
        )

        // The documented repair, as the migration login, from fresh ownership evidence.
        db.repair("system_user", lower, "second twin proved to own another address", correctedEmail = "twin.second@example.test")
        db.repair("system_user", upper, "first twin keeps the shared address")
        db.reconcile()
        db.readiness() shouldBe "HELD:legacy_inventory_missing"
        listOf(upper, lower, robot).forEach { second.disposition(it) shouldBe "RECONCILED" }

        db.restoreStagedRow(legacy.local, "local@example.test")
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        second.counts() shouldBe "READY:-:expected=5:observed=5:conflicts=0"
        val settled = mapOf(upper to "twin@example.test", lower to "twin.second@example.test", robot to "robot.owner@example.test")
        settled.forEach { (person, email) ->
            second.storedEmail(person) shouldBe email
            second.identityOf(person) shouldBe email
        }
        second.validatedChecks() shouldBe listOf("chk_users_human_auth_identity:true", "chk_users_human_reserved_email:true")
        db.jdbc.queryForObject(
            "SELECT count(*) FROM public.auth_directory_audit WHERE action = 'directory.repair' AND actor_side = 'migration'",
            Long::class.java,
        ) shouldBe 4L
    }

    @Test
    fun `a disputed person is refused like an unknown one by password and by provider and nothing about them changes`() {
        val db = v77("reconcile_disputed_sign_in_1337")
        val twin = db.legacyUser("twin@example.test", "local", "twin-lower")
        db.legacyUser("Twin@Example.test", "local", "twin-upper")
        val settled = db.legacyUser("settled@example.test", "local", "settled@example.test")
        val federated = db.legacyUser("federated@example.test", "corp", "subject-disputed")
        listOf(twin, settled).forEach { db.jdbc.update("UPDATE public.users SET password_hash = ? WHERE id = ?", TestHasher.HASH, it) }
        db.migratePublic("78")
        val provider = db.oidcProvider("corp", "https://corp.example", state = "DISPUTED")
        db.reconcile()
        db.disposition(twin) shouldBe "CONFLICT_DUPLICATE_EMAIL"
        db.disposition(federated) shouldBe "CONFLICT_DISPUTED_NAMESPACE"

        db.replica().use { replica ->
            val before = listOf(twin, federated).map(db::userRow)

            // The right password of a disputed account answers exactly what an address nobody has answers.
            replica.passwordSignIn("twin@example.test") shouldBe LocalAuthService.LocalLoginResult.BadCredentials
            replica.passwordSignIn("nobody@example.test") shouldBe LocalAuthService.LocalLoginResult.BadCredentials
            replica
                .passwordSignIn("settled@example.test")
                .shouldBeInstanceOf<LocalAuthService.LocalLoginResult.Success>()
                .user.id shouldBe
                settled
            db.failedSignInUsers() shouldBe listOf("-", "-")

            val claim = { replica.federatedClaim("federated@example.test", provider, "https://corp.example", "subject-disputed") }
            shouldThrow<DirectoryReservationConflictException> { claim() }.reasonCode shouldBe
                SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
            // The provider is settled, the person is not: still refused, now by the hold.
            db.jdbc.update("UPDATE public.auth_provider_namespaces SET state = 'VERIFIED' WHERE provider_id = ?", provider) shouldBe 1
            shouldThrow<DirectoryUnavailableException> { claim() }.reasonCode shouldBe SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD

            listOf(twin, federated).map(db::userRow) shouldBe before
            db.bindings() shouldBe emptyList()
        }
    }

    @Test
    fun `two repaired persons who each take the other's stored address stay disputed and the script still ends`() {
        val db = v77("reconcile_swapped_addresses_1337")
        val oneUpper = db.legacyUser("One@Example.test", "local", "one-upper", id = UUID(0L, 1L))
        val oneLower = db.legacyUser("one@example.test", "local", "one-lower", id = UUID(0L, 2L))
        val twoUpper = db.legacyUser("Two@Example.test", "local", "two-upper", id = UUID(0L, 3L))
        val twoLower = db.legacyUser("two@example.test", "local", "two-lower", id = UUID(0L, 4L))
        db.migratePublic("78")
        db.repair("system_user", oneUpper, "moved away", correctedEmail = "one.upper@example.test")
        db.repair("system_user", twoUpper, "moved away", correctedEmail = "two.upper@example.test")
        db.repair("system_user", oneLower, "swapped with two", correctedEmail = "two@example.test")
        db.repair("system_user", twoLower, "swapped with one", correctedEmail = "one@example.test")

        db.reconcile()

        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(oneUpper, twoUpper).map(db::disposition) shouldBe List(2) { "RECONCILED" }
        listOf(oneLower, twoLower).map(db::disposition) shouldBe List(2) { "CONFLICT_DUPLICATE_EMAIL" }
        db.secondConnection().storedEmail(oneLower) shouldBe "one@example.test"
    }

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
        // r3 D1: mapping the provider is a change of the source rows; a restart alone still moves no disputed row.
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.disposition(person) shouldBe "CONFLICT_UNMAPPED_NAMESPACE"

        db.repair("system_user", person, "provider corp mapped by the operator")
        db.reconcile()

        db.readiness() shouldBe "READY:-"
        db.bindings() shouldBe listOf("system:$person:https://corp.example:subject-1:ACTIVE")
        db.jdbc.queryForList(
            "SELECT outcome FROM public.auth_directory_audit WHERE action = 'directory.reconciliation' ORDER BY before_revision",
            String::class.java,
        ) shouldBe listOf("HELD", "HELD", "HELD", "READY")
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
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        db.repair("system_user", person, "namespace settled by the operator")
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

        // The operator decides for the newer account by resetting the older one, and records the decision for both rows.
        db.jdbc.update("UPDATE public.users SET provider = 'bootstrap', provider_subject = email WHERE id = ?", older) shouldBe 1
        db.reconcile()
        db.readiness() shouldBe "HELD:inventory_conflicts_outstanding"
        listOf(older, newer).forEach { db.repair("system_user", it, "credential decided for the newer account") }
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

        /** The owner's own connection: what another session sees once each step committed. */
        fun secondConnection() = Observer(JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, ref.username, ref.password)))

        /** A provider row as the V77 import left it, before V78; its namespace is written after V78 by [oidcNamespace]. */
        fun oidcProviderBeforeV78(
            registration: String,
            issuer: String,
        ) {
            jdbc.update(
                """
                INSERT INTO public.auth_providers (
                    id, registration_id, protocol, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                    callback_uri, client_id, credential_ref, owner_id
                ) VALUES (gen_random_uuid(), ?, 'oidc', TRUE, 'Corp', ?, ?, ?, 'http://localhost/callback', 'client', 'ref', 'system')
                """.trimIndent(),
                registration,
                issuer,
                "$issuer/.well-known/openid-configuration",
                "$issuer/jwks",
            )
        }

        fun oidcNamespace(
            registration: String,
            issuer: String,
        ) = namespace(
            requireNotNull(
                jdbc.queryForObject("SELECT id FROM public.auth_providers WHERE registration_id = ?", UUID::class.java, registration),
            ),
            issuer,
            "VERIFIED",
        )

        /** Restores a staged row from the verified checkpoint, with its decision on record (docs/metadata-db.md §7.17). */
        fun restoreStagedRow(
            user: UUID,
            email: String,
        ) {
            jdbc.update(
                "INSERT INTO public.auth_directory_inventory (inventory_generation, source_kind, source_id, side, owner_id, " +
                    "normalized_email, raw_issuer, raw_subject, disposition, revision) " +
                    "VALUES (1, 'system_user', ?, 'system', ?, ?, 'local', ?, 'STAGED', 2)",
                user,
                user,
                email,
                email,
            )
            audit("system_user", user, null, "staged row restored from the verified checkpoint")
        }

        fun replica() = WriterReplica(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.RUNTIME, ref.password))

        fun legacyUser(
            email: String,
            provider: String,
            subject: String,
            id: UUID = UUID.randomUUID(),
        ): UUID {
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

        /**
         * The documented repair (docs/metadata-db.md §7.17), as the migration login: the decision releases one disputed or
         * restored source row back to STAGED and leaves its audit row; the next reconciliation judges it again.
         */
        fun repair(
            sourceKind: String,
            sourceId: UUID,
            evidence: String,
            correctedEmail: String? = null,
        ) {
            val previous =
                jdbc.queryForObject(
                    "SELECT disposition FROM public.auth_directory_inventory " +
                        "WHERE inventory_generation = 1 AND source_kind = ? AND source_id = ?",
                    String::class.java,
                    sourceKind,
                    sourceId,
                )
            jdbc.update(
                "UPDATE public.auth_directory_inventory SET disposition = 'STAGED', conflict_detail = NULL, " +
                    "normalized_email = COALESCE(?, normalized_email), revision = revision + 1, updated_at = NOW() " +
                    "WHERE inventory_generation = 1 AND source_kind = ? AND source_id = ?",
                correctedEmail,
                sourceKind,
                sourceId,
            ) shouldBe 1
            audit(sourceKind, sourceId, previous, evidence)
        }

        fun audit(
            sourceKind: String,
            sourceId: UUID,
            previous: String?,
            evidence: String,
        ) = jdbc.update(
            "INSERT INTO public.auth_directory_audit (id, correlation_id, actor_side, actor_id, action, target_side, target_account_id, " +
                "outcome, reason_code, details_json) VALUES (gen_random_uuid(), gen_random_uuid(), 'migration', current_user, " +
                "'directory.repair', ?, ?, 'RELEASED', 'operator_repair', " +
                "jsonb_build_object('source_kind', ?::text, 'source_id', ?::text, " +
                "'inventory_generation', 1, 'previous_disposition', ?::text, 'evidence', ?::text))",
            if (sourceKind == "system_user") "system" else "business",
            sourceId,
            sourceKind,
            sourceId.toString(),
            previous,
            evidence,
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

        fun userRow(user: UUID): String? =
            jdbc.queryForObject("SELECT to_jsonb(u)::text FROM public.users u WHERE id = ?", String::class.java, user)

        /** The account each failed password sign-in was recorded against; a dash is nobody. */
        fun failedSignInUsers(): List<String> =
            jdbc.queryForList(
                "SELECT COALESCE(user_id::text, '-') FROM public.audit_log WHERE event = 'auth.login.bad_credentials' ORDER BY id",
                String::class.java,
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

    /** Five legacy people upgraded to V78: two who share an address, one on a reserved address, two without a dispute. */
    private class DisputedInstallation(
        val db: Installation,
    ) {
        // The row that keeps the shared address is judged first, while the other twin's row still stores it.
        private val upper = db.legacyUser("Twin@Example.test", "local", "twin-upper", id = UUID(0L, 1L))
        private val lower = db.legacyUser("twin@example.test", "local", "twin-lower", id = UUID(0L, 2L))
        private val robot = db.legacyUser("robot@keys.invalid", "local", "robot")
        val local = db.legacyUser("local@example.test", "local", "local@example.test")
        val returning = db.legacyUser("returning@example.test", "corp", "subject-returning")
        val disputedPeople = Triple(upper, lower, robot)

        init {
            db.oidcProviderBeforeV78("corp", "https://corp.example")
            db.migratePublic("78")
            db.oidcNamespace("corp", "https://corp.example")
        }
    }

    /** Reads committed rows from another session. */
    private class Observer(
        private val jdbc: JdbcTemplate,
    ) {
        fun disposition(user: UUID): String? =
            jdbc.queryForObject(
                "SELECT disposition FROM public.auth_directory_inventory WHERE source_kind = 'system_user' AND source_id = ?",
                String::class.java,
                user,
            )

        fun identityOf(user: UUID): String? =
            jdbc
                .queryForList("SELECT normalized_email FROM public.auth_identities WHERE local_account_id = ?", String::class.java, user)
                .singleOrNull()

        fun storedEmail(user: UUID): String? = jdbc.queryForObject("SELECT email FROM public.users WHERE id = ?", String::class.java, user)

        fun counts(): String? =
            jdbc.queryForObject(
                "SELECT phase || ':' || COALESCE(hold_reason, '-') || ':expected=' || expected_system_count || ':observed=' || " +
                    "observed_system_count || ':conflicts=' || outstanding_conflicts FROM public.auth_directory_readiness",
                String::class.java,
            )

        fun presentSystemRows(): Long? =
            jdbc.queryForObject("SELECT count(*) FROM public.auth_directory_inventory WHERE source_kind = 'system_user'", Long::class.java)

        fun validatedChecks(): List<String> =
            jdbc.queryForList(
                "SELECT conname || ':' || convalidated FROM pg_catalog.pg_constraint WHERE conrelid = 'public.users'::regclass " +
                    "AND conname IN ('chk_users_human_auth_identity', 'chk_users_human_reserved_email') ORDER BY conname",
                String::class.java,
            )
    }

    /** One more replica of the writer, under the runtime login, as a restarted application would run it. */
    private class WriterReplica(
        dataSource: DriverManagerDataSource,
    ) : AutoCloseable {
        private val directory =
            SharedLoginDirectoryCoordinator(
                SharedLoginDirectoryRepository(JdbcTemplate(dataSource), jacksonObjectMapper()),
                DataSourceTransactionManager(dataSource),
            )

        private val users = UserRepository(NamedParameterJdbcTemplate(dataSource))
        private val audit = AuditLogger(NamedParameterJdbcTemplate(dataSource), jacksonObjectMapper())
        private val properties = AuthProperties()

        fun passwordSignIn(email: String) = LocalAuthService(users, TestHasher, properties, audit).authenticate(email, "right", null, null)

        fun federatedClaim(
            email: String,
            provider: UUID,
            issuer: String,
            subject: String,
        ) = UserService(users, AuthCache(properties), properties, audit, directory).claimFederatedLogin(
            email = email,
            displayName = "Changed",
            pictureUrl = null,
            provider = "corp",
            providerSubject = subject,
            credential = VerifiedCredentialInput(provider, 1L, NamespaceKind.OIDC_ISSUER, issuer, subject),
        )

        fun newLocalAccount(email: String) =
            directory.execute(
                DirectoryReservationCommand<Unit>(
                    intentKind = ReservationIntentKind.SYSTEM_LOCAL_CREATE,
                    actorSide = "system",
                    actorId = "test",
                    side = LoginSide.SYSTEM,
                    localAccountId = UUID.randomUUID(),
                    rawEmail = email,
                ) {},
            )

        fun returning(
            issuer: String,
            subject: String,
        ): DirectoryReservationOutcome<Unit> {
            val provider = directory.findSystemBindingByCredential(NamespaceKind.OIDC_ISSUER, issuer, subject)
            return directory.execute(
                DirectoryReservationCommand<Unit>(
                    intentKind = ReservationIntentKind.SYSTEM_FEDERATED_RETURNING,
                    actorSide = "system",
                    actorId = "test",
                    side = LoginSide.SYSTEM,
                    localAccountId = UUID.randomUUID(),
                    credential =
                        VerifiedCredentialInput(
                            requireNotNull(provider).providerId,
                            provider.providerRevision,
                            NamespaceKind.OIDC_ISSUER,
                            issuer,
                            subject,
                        ),
                ) {},
            )
        }

        override fun close() = Unit
    }

    /** Accepts one password against one stored value, so a refusal can only come from the account. */
    private object TestHasher : SecretHasher {
        const val HASH = "test-hash"

        override fun hash(raw: String): String = HASH

        override fun verify(
            encodedHash: String,
            raw: String,
        ): Boolean = encodedHash == HASH && raw == "right"
    }

    private companion object {
        const val RESTARTS = 2
    }
}
