package co.datapipelines.integration

import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LocalAuthService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.User
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.shouldBe
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.sql.SQLException
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** One installation's database, reached with the migration login that owns it. */
internal class UpgradedInstallation(
    val ref: SharedE2e.SharedPostgresRef,
) {
    val jdbc = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password))

    fun migratePublic(target: String) = migrate("db/migration", target, schema = null)

    fun migrateBusiness(target: String) = migrate("db/business-auth", target, schema = "business_auth")

    fun reconcile() = jdbc.execute(resource("db/reconciliation/V78__shared_login_directory_reconcile.sql").readText())

    /**
     * One start of the real `MetadataLoginGuard` (#1337 r17 X1): the public migration to the latest version, [beforeBusiness]
     * where the provider import runs, the namespace backfill of every provider without a namespace at its current revision
     * (written VERIFIED, as a reviewed import leaves it), then the Business migration and the reconciliation passes in the
     * guard's own order. The guard is internal to the application module, so it is reached by name, as Flyway is.
     */
    fun start(
        business: Boolean,
        beforeBusiness: () -> Unit = {},
    ) {
        val guardType = Class.forName("co.datapipelines.config.MetadataLoginGuard")
        val backfill: (javax.sql.DataSource) -> Unit = { JdbcTemplate(it).update(BACKFILL_NAMESPACES) }
        val guard =
            guardType
                .getConstructor(
                    String::class.java,
                    javax.sql.DataSource::class.java,
                    Boolean::class.javaPrimitiveType,
                    Function0::class.java,
                    Function1::class.java,
                ).newInstance(
                    MetadataLogins.RUNTIME,
                    DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.RUNTIME, ref.password),
                    business,
                    beforeBusiness,
                    backfill,
                )
        val flyway = flyway("db/migration", target = null, schema = null)
        try {
            guardType.getMethod("migrate", flyway.javaClass).invoke(guard, flyway)
        } catch (failure: java.lang.reflect.InvocationTargetException) {
            throw failure.targetException
        }
    }

    /** The readiness checkpoint, which only V78 writes as `v78_staged`. */
    fun checkpointLabel(): String? =
        jdbc.queryForObject("SELECT checkpoint FROM public.auth_directory_readiness WHERE singleton_key = 1", String::class.java)

    /** The readiness row, whole, so [restoreReadiness] can put it back alone. */
    fun readinessRow(): String? = jdbc.queryForObject("SELECT to_jsonb(r)::text FROM public.auth_directory_readiness r", String::class.java)

    fun restoreReadiness(row: String) {
        jdbc.update("DELETE FROM public.auth_directory_readiness") shouldBe 1
        jdbc.update(
            "INSERT INTO public.auth_directory_readiness " +
                "SELECT * FROM jsonb_populate_record(NULL::public.auth_directory_readiness, ?::jsonb)",
            row,
        ) shouldBe 1
    }

    /** Each trace of a committed pass that `auth_directory_inventory_facts` reads, and the fact itself (#1337 r17 X1). */
    fun passTraces(): Map<String, Boolean> =
        TRACES.mapValues { (_, sql) -> jdbc.queryForObject(sql, Boolean::class.java) == true } +
            (
                "cutover_contradicted" to
                    (
                        jdbc.queryForObject(
                            "SELECT (public.auth_directory_inventory_facts(r, FALSE)).cutover_contradicted " +
                                "FROM public.auth_directory_readiness r",
                            Boolean::class.java,
                        ) == true
                    )
            )

    private val databaseName = ref.jdbcUrl.substringAfterLast('/').substringBefore('?')

    /** A second database with the same rows and IDs. Nothing may be connected to this one. */
    fun copyTo(name: String): UpgradedInstallation {
        val database = "scratch_$name"
        server().run {
            execute("DROP DATABASE IF EXISTS \"$database\" WITH (FORCE)")
            execute("CREATE DATABASE \"$database\" TEMPLATE \"$databaseName\" OWNER ${MetadataLogins.MIGRATOR}")
        }
        return UpgradedInstallation(ref.copy(jdbcUrl = ref.jdbcUrl.replaceAfterLast('/', database)))
    }

    /** Writes the whole database to a file inside the PostgreSQL container, as an operator's backup would. */
    fun checkpoint(): String {
        val file = "/tmp/$databaseName.dump"
        inContainer("pg_dump", "-U", ref.username, "-Fc", "-f", file, databaseName)
        return file
    }

    /** Drops the database and creates it again from [checkpoint]. Nothing may be connected to it. */
    fun restore(checkpoint: String) =
        inContainer("pg_restore", "-U", ref.username, "--clean", "--if-exists", "--create", "--exit-on-error", "-d", "postgres", checkpoint)

    fun drop(vararg files: String) {
        server().execute("DROP DATABASE IF EXISTS \"$databaseName\" WITH (FORCE)")
        if (files.isNotEmpty()) inContainer("rm", "-f", *files)
    }

    private fun server() = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl.replaceAfterLast('/', "postgres"), ref.username, ref.password))

    private fun inContainer(vararg command: String) {
        val result = SharedE2e.postgres.execInContainer(*command)
        check(result.exitCode == 0) { "${command.first()} failed with ${result.exitCode}: ${result.stderr.take(ERROR_CHARS)}" }
    }

    /** The owner's own connection: what another session sees once each step committed. */
    fun secondConnection() = DirectoryObserver(JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, ref.username, ref.password)))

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

    /** The namespace of a provider whose reviewed contract is disputed. */
    fun disputedNamespace(
        registration: String,
        issuer: String,
    ) = namespace(provider(registration), issuer, "DISPUTED")

    /** The documented repair (docs/metadata-db.md §7.17), run as the migration login from the document's own blocks. */
    val runbook = DirectoryRepairRunbook(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.MIGRATOR, ref.password))

    fun replica() = WriterReplica(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.RUNTIME, ref.password))

    /** A session of the login the application runs with. */
    val runtime = JdbcTemplate(DriverManagerDataSource(ref.jdbcUrl, MetadataLogins.RUNTIME, ref.password))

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

    /** An ACTIVE management factor at epoch 1, as the V77 schema stores one; written before the upgrade. */
    fun legacyFactor(user: UUID) =
        jdbc.update(
            "INSERT INTO public.member_authenticators (member_id, status, epoch, secret_sealed, encryption_key_version, " +
                "last_accepted_step, enrolled_at) VALUES (?, 'ACTIVE', 1, '\\x01'::bytea, 1, 0, NOW())",
            user,
        )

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

    /** An OAuth2 registration with its own immutable `oauth2_provider` (`provider_id`) namespace (#1337 r15 U1). */
    fun oauthProvider(
        registration: String,
        state: String = "VERIFIED",
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, system_enabled, display_name, authorization_uri, token_uri, user_info_uri,
                user_name_attribute, scopes_json, callback_uri, client_id, credential_ref, owner_id
            ) VALUES (?, ?, 'oauth2', TRUE, 'Solo OAuth', 'https://solo.example/authorize', 'https://solo.example/token',
                      'https://solo.example/user', 'id', '["user"]', 'http://localhost/callback', 'client', 'ref', 'system')
            """.trimIndent(),
            id,
            registration,
        )
        jdbc.update(
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) VALUES (?, 1, 'oauth2_provider', ?, 'test:rule', 'test:1', ?)",
            id,
            id.toString(),
            state,
        )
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

    /** The next revision of a registration with the same trust, so its verified namespace carries over, as a provider edit does. */
    fun advance(registration: String) {
        jdbc.update("UPDATE public.auth_providers SET revision = revision + 1 WHERE registration_id = ?", registration) shouldBe 1
        jdbc.update(
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) SELECT p.id, p.revision, n.namespace_kind, n.namespace_value, " +
                "n.subject_rule_id, n.evidence_revision, n.state FROM public.auth_providers p JOIN public.auth_provider_namespaces n " +
                "ON n.provider_id = p.id AND n.provider_revision = p.revision - 1 WHERE p.registration_id = ?",
            registration,
        ) shouldBe 1
    }

    /** Edits an OIDC registration's issuer at a new revision with a VERIFIED namespace (#1337 r16 H4/H18). */
    fun editOidcIssuer(
        registration: String,
        newIssuer: String,
    ) {
        jdbc.update(
            "UPDATE public.auth_providers SET revision = revision + 1, issuer_uri = ?, discovery_uri = ?, jwks_uri = ? " +
                "WHERE registration_id = ?",
            newIssuer,
            "$newIssuer/.well-known/openid-configuration",
            "$newIssuer/jwks",
            registration,
        ) shouldBe 1
        jdbc.update(
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) SELECT p.id, p.revision, 'oidc_issuer', ?, 'test:rule', 'test:2', " +
                "'VERIFIED' FROM public.auth_providers p WHERE p.registration_id = ?",
            newIssuer,
            registration,
        ) shouldBe 1
    }

    /** Every row of `public.auth_directory_legacy_registrations`, ordered by `registration_id` (#1337 r16 W1). */
    fun legacyRegistrations(): List<String> =
        jdbc
            .queryForList(
                "SELECT concat_ws('|', registration_id, provider_id, provider_revision, namespace_kind, namespace_value, source, " +
                    "(decision_audit_id IS NOT NULL)::text) FROM public.auth_directory_legacy_registrations ORDER BY registration_id",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    fun conflictDetail(source: UUID): String? =
        jdbc.queryForObject(
            "SELECT conflict_detail FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            source,
        )

    /** Releases one disputed or restored person back to STAGED with its decision; the next reconciliation judges it. */
    fun repair(
        person: UUID,
        correctedEmail: String? = null,
    ) = runbook.decide {
        correctedEmail?.let { address(person, it) }
        release("system_user", person)
    }

    fun provider(registration: String): UUID =
        requireNotNull(
            jdbc.queryForObject("SELECT id FROM public.auth_providers WHERE registration_id = ?", UUID::class.java, registration),
        )

    fun businessHuman(): UUID {
        val id = UUID.randomUUID()
        jdbc.update("INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')", id)
        return id
    }

    fun legacyLink(
        principal: UUID,
        issuer: String,
        subject: String,
        status: String,
    ): UUID {
        val id = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO business_auth.identity_links (id, principal_id, issuer, subject, status, revoked_at) " +
                "VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'REVOKED' THEN NOW() END)",
            id,
            principal,
            issuer,
            subject,
            status,
            status,
        )
        return id
    }

    /** Inserts a person or service with exactly this directory reference; the SQLSTATE that refused it, or null. */
    fun insertDirectly(reference: DirectReference): String? =
        runCatching {
            jdbc.update(
                "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind, " +
                    "auth_identity_id, auth_identity_side) VALUES (?, ?, 'Direct', 'local', ?, TRUE, FALSE, ?, ?, ?)",
                UUID.randomUUID(),
                "direct@example.test",
                "direct",
                reference.kind,
                reference.identity,
                reference.side,
            )
        }.exceptionOrNull()?.let { ((it as DataAccessException).mostSpecificCause as SQLException).sqlState }

    /** A System identity whose person is not written yet: the identity and the account it is reserved for. */
    fun reservedSystemIdentity(email: String): Pair<UUID, UUID> {
        val identity = UUID.randomUUID()
        val account = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO public.auth_identities (id, normalized_email, side, local_account_id, state, ever_active) " +
                "VALUES (?, ?, 'system', ?, 'ACTIVE', TRUE)",
            identity,
            email,
            account,
        )
        return identity to account
    }

    /** The staged row a settled source leaves behind. */
    fun stagedRecord(source: UUID): String? =
        jdbc.queryForObject(
            "SELECT concat_ws('|', disposition, conflict_detail, owner_id, raw_issuer, raw_subject) " +
                "FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            source,
        )

    /** One person's staged row and its repair record, whole, so a planted mismatch can be undone exactly. */
    fun decisionOf(person: UUID): Pair<String?, String?> =
        jdbc.queryForObject(
            "SELECT to_jsonb(i)::text FROM public.auth_directory_inventory i WHERE source_id = ?",
            String::class.java,
            person,
        ) to
            jdbc.queryForObject(
                "SELECT to_jsonb(a)::text FROM public.auth_directory_audit a WHERE target_account_id = ?",
                String::class.java,
                person,
            )

    fun restoreDecision(
        person: UUID,
        saved: Pair<String?, String?>,
    ) {
        jdbc.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", person)
        jdbc.update("DELETE FROM public.auth_directory_audit WHERE target_account_id = ?", person)
        listOf("auth_directory_inventory" to saved.first, "auth_directory_audit" to saved.second).forEach { (table, row) ->
            jdbc.update("INSERT INTO public.$table SELECT * FROM jsonb_populate_record(NULL::public.$table, ?::jsonb)", row) shouldBe 1
        }
    }

    fun readiness(): String? =
        jdbc.queryForObject(
            "SELECT phase || ':' || COALESCE(hold_reason, '-') FROM public.auth_directory_readiness",
            String::class.java,
        )

    /** The phase, hold reason and conflict count of the readiness row. */
    fun readinessDetails(): Map<String, Any?> =
        jdbc.queryForMap(
            "SELECT phase, hold_reason, outstanding_conflicts FROM public.auth_directory_readiness WHERE singleton_key = 1",
        )

    /** The latest `directory.reconciliation` audit row's outcome, reason and `unresolved_witnesses` count (#1337 r15 U1). */
    fun latestReconciliationAudit(): Map<String, Any?> =
        jdbc.queryForMap(
            "SELECT outcome, reason_code, (details_json ->> 'unresolved_witnesses')::bigint AS unresolved_witnesses " +
                "FROM public.auth_directory_audit WHERE action = 'directory.reconciliation' ORDER BY before_revision DESC LIMIT 1",
        )

    fun disposition(user: UUID): String? =
        jdbc.queryForObject(
            "SELECT disposition FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            user,
        )

    fun userRow(user: UUID): String? =
        jdbc.queryForObject("SELECT to_jsonb(u)::text FROM public.users u WHERE id = ?", String::class.java, user)

    /** The account each failed password sign-in was recorded against; a dash is nobody. */
    fun failedSignInUsers(): List<String> =
        jdbc
            .queryForList(
                "SELECT COALESCE(user_id::text, '-') FROM public.audit_log WHERE event = 'auth.login.bad_credentials' ORDER BY id",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    fun bindings(): List<String> =
        jdbc
            .queryForList(
                "SELECT concat_ws(':', side, local_account_id, namespace_value, subject, state) FROM public.auth_identity_bindings",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    /** The one binding that holds [subject], whole; a tombstone must stay byte for byte the same row through later starts. */
    fun bindingRow(subject: String): String? =
        jdbc.queryForObject("SELECT to_jsonb(b)::text FROM public.auth_identity_bindings b WHERE subject = ?", String::class.java, subject)

    /** Every login the installation knows: who holds which address and which credential, on both sides. */
    fun logins(): List<String> =
        jdbc
            .queryForList(
                "SELECT concat_ws(':', 'identity', side, local_account_id, normalized_email, state) FROM public.auth_identities " +
                    "UNION ALL SELECT concat_ws(':', 'binding', side, local_account_id, subject, state) " +
                    "FROM public.auth_identity_bindings " +
                    "UNION ALL SELECT concat_ws(':', 'user', id, email, provider, provider_subject) FROM public.users ORDER BY 1",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    /** Flyway reaches this module at run time only, so it is configured by name. */
    private fun migrate(
        location: String,
        target: String,
        schema: String?,
    ) {
        val flyway = flyway(location, target, schema)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    private fun flyway(
        location: String,
        target: String?,
        schema: String?,
    ): Any {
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
        if (target != null) set("target", String::class.java, target)
        set("placeholders", Map::class.java, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        if (schema != null) {
            set("schemas", Array<String>::class.java, arrayOf(schema))
            set("defaultSchema", String::class.java, schema)
        }
        return config.javaClass.getMethod("load").invoke(config)
    }

    private fun resource(relative: String): File {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        return File(root, "modules/app/src/main/resources/$relative")
    }

    private companion object {
        const val ERROR_CHARS = 2_000

        /** The namespace each provider without one at its current revision gets, as the reviewed import writes it. */
        const val BACKFILL_NAMESPACES =
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) SELECT p.id, p.revision, CASE p.protocol WHEN 'oidc' THEN 'oidc_issuer' " +
                "ELSE 'oauth2_provider' END, CASE p.protocol WHEN 'oidc' THEN p.issuer_uri ELSE p.id::text END, 'test:rule', 'test:1', " +
                "'VERIFIED' FROM public.auth_providers p WHERE NOT EXISTS (SELECT 1 FROM public.auth_provider_namespaces n " +
                "WHERE n.provider_id = p.id AND n.provider_revision = p.revision)"

        /** The traces, one query each, in the order the fact reads them. */
        val TRACES =
            linkedMapOf(
                "reconciliation audit row" to
                    "SELECT EXISTS (SELECT 1 FROM public.auth_directory_audit WHERE action = 'directory.reconciliation')",
                "cutover record row" to
                    "SELECT EXISTS (SELECT 1 FROM public.auth_directory_legacy_registrations WHERE source = 'cutover')",
                "binding" to "SELECT EXISTS (SELECT 1 FROM public.auth_identity_bindings)",
                "settled inventory row" to
                    "SELECT EXISTS (SELECT 1 FROM public.auth_directory_inventory inv JOIN public.auth_directory_readiness r " +
                    "ON inv.inventory_generation = r.inventory_generation WHERE inv.binding_id IS NOT NULL " +
                    "OR inv.namespace_kind IS NOT NULL OR inv.provider_id IS NOT NULL)",
            )
    }
}

/** Five legacy people upgraded to V78: two who share an address, one on a reserved address, two without a dispute. */
internal class DisputedInstallation(
    val db: UpgradedInstallation,
) {
    // The row that keeps the shared address is judged first, while the other twin's row still stores it.
    private val upper = db.legacyUser("Twin@Example.test", "local", "Twin@Example.test", id = UUID(0L, 1L))
    private val lower = db.legacyUser("twin@example.test", "local", "twin@example.test", id = UUID(0L, 2L))
    private val robot = db.legacyUser("robot@keys.invalid", "local", "robot@keys.invalid")
    val local = db.legacyUser("local@example.test", "local", "local@example.test")
    val returning = db.legacyUser("returning@example.test", "corp", "subject-returning")
    val disputedPeople = Triple(upper, lower, robot)

    init {
        db.oidcProviderBeforeV78("corp", "https://corp.example")
        db.migratePublic("78")
        db.oidcNamespace("corp", "https://corp.example")
    }
}

/** People as the V77 schema allowed them: five the directory cannot hold as they are, and one ordinary person. */
internal class UnrepresentableInstallation(
    val db: UpgradedInstallation,
) {
    val noAt = db.legacyUser("no-at-sign", "local", "no-at-sign")
    val innerSpace = db.legacyUser("Inner Space@example.test", "local", "Inner Space@example.test")
    val tooLong = "a".repeat(TOO_LONG_EMAIL).let { db.legacyUser("$it@example.test", "local", "$it@example.test") }
    val blankSubject = db.legacyUser("blank.subject@example.test", "corp", "  ")
    val longSubject = db.legacyUser("Long.Subject@example.test", "corp", "s".repeat(TOO_LONG_SUBJECT))
    val ordinary = db.legacyUser("ordinary@example.test", "local", "ordinary@example.test")
    val expected =
        mapOf(
            noAt to "CONFLICT_UNREPRESENTABLE_EMAIL",
            innerSpace to "CONFLICT_UNREPRESENTABLE_EMAIL",
            tooLong to "CONFLICT_UNREPRESENTABLE_EMAIL",
            blankSubject to "CONFLICT_UNREPRESENTABLE_CREDENTIAL",
            longSubject to "CONFLICT_UNREPRESENTABLE_CREDENTIAL",
        )
    val stored = expected.keys.associateWith(db.secondConnection()::storedLogin)

    init {
        db.oidcProviderBeforeV78("corp", "https://corp.example")
        db.migratePublic("78")
        db.oidcNamespace("corp", "https://corp.example")
    }

    private companion object {
        const val TOO_LONG_EMAIL = 310
        const val TOO_LONG_SUBJECT = 513
    }
}

/** One directory reference as a direct insert would write it. */
internal data class DirectReference(
    val kind: String,
    val identity: UUID?,
    val side: String?,
)

/** Reads committed rows from another session. */
internal class DirectoryObserver(
    private val jdbc: JdbcTemplate,
) {
    fun disposition(user: UUID): String? =
        jdbc.queryForObject(
            "SELECT disposition FROM public.auth_directory_inventory WHERE source_id = ?",
            String::class.java,
            user,
        )

    fun identityOf(user: UUID): String? =
        jdbc
            .queryForList("SELECT normalized_email FROM public.auth_identities WHERE local_account_id = ?", String::class.java, user)
            .singleOrNull()

    fun displayName(user: UUID): String? =
        jdbc.queryForObject("SELECT display_name FROM public.users WHERE id = ?", String::class.java, user)

    fun storedEmail(user: UUID): String? = jdbc.queryForObject("SELECT email FROM public.users WHERE id = ?", String::class.java, user)

    /** The stored address, registration and subject, byte for byte. */
    fun storedLogin(user: UUID): String? =
        jdbc.queryForObject(
            "SELECT concat_ws('|', email, provider, provider_subject) FROM public.users WHERE id = ?",
            String::class.java,
            user,
        )

    fun counts(): String? =
        jdbc.queryForObject(
            "SELECT phase || ':' || COALESCE(hold_reason, '-') || ':expected=' || expected_system_count || ':observed=' || " +
                "observed_system_count || ':conflicts=' || outstanding_conflicts FROM public.auth_directory_readiness",
            String::class.java,
        )

    fun presentSystemRows(): Long? =
        jdbc.queryForObject("SELECT count(*) FROM public.auth_directory_inventory WHERE source_kind = 'system_user'", Long::class.java)

    fun validatedChecks(): List<String> =
        jdbc
            .queryForList(
                "SELECT conname || ':' || convalidated FROM pg_catalog.pg_constraint WHERE conrelid = 'public.users'::regclass " +
                    "AND conname IN ('chk_users_human_auth_identity', 'chk_users_human_reserved_email') ORDER BY conname",
                String::class.java,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }
}

/** One more replica of the writer, under the runtime login, as a restarted application would run it. */
internal class WriterReplica(
    private val dataSource: DriverManagerDataSource,
) : AutoCloseable {
    private val transactionManager = DataSourceTransactionManager(dataSource)
    private val directory =
        SharedLoginDirectoryCoordinator(
            SharedLoginDirectoryRepository(JdbcTemplate(dataSource), jacksonObjectMapper()),
            transactionManager,
        )

    private val users = UserRepository(NamedParameterJdbcTemplate(dataSource))
    private val audit = AuditLogger(NamedParameterJdbcTemplate(dataSource), jacksonObjectMapper())
    private val properties = AuthProperties()
    private val sessionFilter =
        SessionFilterProbe.filter(
            LegacySessions.jwt,
            MfaRepository(NamedParameterJdbcTemplate(dataSource)),
            properties,
            AuthProviderRepository(JdbcTemplate(dataSource), jacksonObjectMapper()),
            directory,
            audit,
        )

    /** This replica's workspace service and sign-in completion, wired as production wires them (#1337 D6). */
    fun signIn(): SystemSignInScenario =
        SystemSignInScenario(
            SignInStore(
                dataSource,
                users,
                audit,
                MfaRepository(NamedParameterJdbcTemplate(dataSource)),
                transactionManager,
                AuthProviderRepository(JdbcTemplate(dataSource), jacksonObjectMapper()),
                directory,
            ),
            UserService(users, AuthCache(properties), properties, audit, directory),
            LegacySessions.jwt,
            properties,
        )

    /** One request with [session] through the production session filter of this replica (#1337 D5). */
    fun useSession(session: String): SessionFilterProbe.Use = SessionFilterProbe.use(sessionFilter, session)

    /** The administrator's identity reset, as production wires it on this replica (#1337 r13 M2). */
    fun resetIdentity(
        person: UUID,
        actor: UUID,
    ): Boolean = UserService(users, AuthCache(properties), properties, audit, directory).resetIdentity(person, actor)

    fun passwordSignIn(email: String) = LocalAuthService(users, TestHasher, properties, audit).authenticate(email, "right", null, null)

    fun federatedClaim(
        email: String,
        provider: UUID,
        issuer: String,
        subject: String,
        registration: String = "corp",
        namespaceKind: NamespaceKind = NamespaceKind.OIDC_ISSUER,
    ) = UserService(users, AuthCache(properties), properties, audit, directory).claimFederatedLogin(
        email = email,
        displayName = "Changed",
        pictureUrl = null,
        provider = registration,
        providerSubject = subject,
        credential = VerifiedCredentialInput(provider, 1L, namespaceKind, issuer, subject),
    )

    /** A returning sign-in through [provider] at [revision], as the sign-in callback writes it (#1337 r14 N3). */
    fun returningThrough(
        provider: UUID,
        revision: Long,
        issuer: String,
        subject: String,
    ) = UserService(users, AuthCache(properties), properties, audit, directory).refreshReturningFederated(
        VerifiedCredentialInput(provider, revision, NamespaceKind.OIDC_ISSUER, issuer, subject),
        displayName = "Returned",
        pictureUrl = null,
    )

    /** The insert the application writes a reserved person with. */
    fun insertReserved(
        account: UUID,
        identity: UUID,
        email: String,
    ) = requireNotNull(
        users.insertFirstLogin(
            email = email,
            displayName = "Reserved",
            profilePictureUrl = null,
            provider = "local",
            providerSubject = email,
            isAdmin = false,
            id = account,
            authIdentityId = identity,
            authIdentitySide = LoginSide.SYSTEM.wire,
        ),
    )

    fun updateProfile(
        user: UUID,
        displayName: String,
    ) = users.updateDisplayProfile(user, displayName, null)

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

    fun businessReservation(
        principal: UUID,
        email: String,
        provider: UUID,
        issuer: String,
        subject: String,
        namespaceKind: NamespaceKind = NamespaceKind.OIDC_ISSUER,
    ) = directory.execute(
        DirectoryReservationCommand<Unit>(
            intentKind = ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE,
            actorSide = "business",
            actorId = "test",
            side = LoginSide.BUSINESS,
            localAccountId = principal,
            rawEmail = email,
            credential = VerifiedCredentialInput(provider, 1L, namespaceKind, issuer, subject),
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

/** Password sessions as any earlier binary issued them: one signing secret shared by every replica of the installation. */
internal object LegacySessions {
    private val properties = AuthProperties()
    val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(32) { (it + 3).toByte() })), properties)

    /**
     * A password session with valid MFA assurance at factor epoch 1, minted now for [user] stored at [email]. Without a
     * [signIn] it is the cookie of a release that recorded none (#1239).
     */
    fun password(
        user: UUID,
        email: String,
        signIn: UUID? = null,
    ): String {
        val now = Instant.now()
        return jwt.issue(
            User(user, email, "Legacy", null, "local", email, true, false, now, now, null),
            loginMethod = LoginMethod.PWD,
            mfaAtEpochSeconds = now.epochSecond,
            mfaEpoch = 1,
            primaryAtEpochSeconds = now.epochSecond,
            ceremonyId = signIn,
        )
    }
}

/** Accepts one password against one stored value, so a refusal can only come from the account. */
internal object TestHasher : SecretHasher {
    const val HASH = "test-hash"

    override fun hash(raw: String): String = HASH

    override fun verify(
        encodedHash: String,
        raw: String,
    ): Boolean = encodedHash == HASH && raw == "right"
}
