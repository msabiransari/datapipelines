package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.TransactionDefinition
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.containers.PostgreSQLContainer
import java.sql.DriverManager
import java.util.UUID
import javax.sql.DataSource

/**
 * ONE Postgres container for this module's whole test JVM (round 060) — the singleton
 * pattern `dag`'s `RedisSupport` established. First touch starts the container, resets the
 * database to empty, and applies the shipped migrations ONCE; every integration suite in
 * this module runs against it instead of declaring its own `@Container`, so a module gate
 * pays one cold start rather than one per suite.
 *
 * ## Migrations
 *
 * The shipped migrations are applied at first touch, in version order through
 * [RepoFiles.MIGRATION_PATHS] — the same derived-list-over-plain-JDBC mechanism every
 * suite used to apply per class (module-structure §3.1 rule 2: no domain module takes the Flyway
 * dependency, even as a test dependency; `app`'s own suite proves Flyway applies them).
 * Centralising it here retires the per-suite application loops: a suite now receives a
 * migrated database and only ever cleans the tables it touches.
 *
 * ## The cleaning rule that makes sharing safe
 *
 * Each spec cleans the tables it touches (`TRUNCATE ... CASCADE` plus re-seed) instead of
 * relying on a fresh container — the discipline this module's suites already follow.
 * This module has no partial-migration suites; [scratchDatabase] exists for the same
 * discipline the other modules follow.
 *
 * ## Reuse (DEVELOPMENT.md, "Reusing test containers across runs")
 *
 * `withReuse(true)` is declared so a developer who opts in locally via
 * `~/.testcontainers.properties` keeps the container across Gradle runs; without the
 * opt-in it is a no-op and Ryuk reaps the container at JVM exit as always. The database
 * is dropped and recreated at first touch either way, so a reused container behaves
 * exactly like a fresh one: yesterday's rows cannot leak into today's run. A container
 * wedged by a killed run is removed with `docker rm`.
 */
internal object SharedPostgres {
    private const val IMAGE = "postgres:16-alpine"

    /** Module-unique: two modules' test JVMs must never land on one container. */
    private const val DATABASE = "datapipelines_auth"

    private const val USER = "dp"
    private const val PASSWORD = "dp"

    /** The shared container, started and migrated on first touch. */
    val postgres: PostgreSQLContainer<*> by lazy {
        PostgreSQLContainer(IMAGE)
            .withDatabaseName(DATABASE)
            .withUsername(USER)
            .withPassword(PASSWORD)
            .withReuse(true)
            .also(::boot)
    }

    /**
     * An unpooled [DriverManagerDataSource] on the shared container — a new physical
     * connection per `getConnection()`, exactly the semantics the suites had when each
     * declared its own container.
     */
    fun dataSource(): DriverManagerDataSource =
        DriverManagerDataSource(postgres.jdbcUrl, MetadataLogins.RUNTIME, postgres.password).apply {
            setDriverClassName(postgres.driverClassName)
        }

    /**
     * A fresh EMPTY database on the shared container, for a suite that builds a partial
     * schema itself (the pre-V7 name-gate and pre-V8 typed-template suites). [name]
     * namespaces it; the database starts empty — the migration sequence is the caller's
     * subject under test.
     */
    fun scratchDatabase(name: String): DatabaseRef {
        val database = "scratch_$name"
        withAdminConnection(postgres) { statement ->
            statement.execute("""DROP DATABASE IF EXISTS "$database" WITH (FORCE)""")
            statement.execute("""CREATE DATABASE "$database" OWNER "$USER"""")
        }
        return DatabaseRef(
            jdbcUrl = urlFor(postgres, database),
            username = USER,
            password = PASSWORD,
        )
    }

    /** The endpoint a suite connects to. */
    data class DatabaseRef(
        val jdbcUrl: String,
        val username: String,
        val password: String,
    )

    /**
     * The administrator's connection, for what the application itself may no longer do (#1236): `TRUNCATE`, DDL and
     * the trigger switches a fixture needs. The code under test never gets it.
     */
    val ownerJdbc: JdbcTemplate by lazy {
        JdbcTemplate(DriverManagerDataSource(postgres.jdbcUrl, postgres.username, postgres.password))
    }

    /** Resets shared provider registry tables before a test context imports its own test providers (#1293). */
    fun resetProviderRegistry() {
        ownerJdbc.execute(
            """
            TRUNCATE public.auth_identity_bindings, public.auth_provider_namespaces,
                     public.auth_registry_audit, public.auth_registry_commands,
                     public.auth_provider_versions, public.auth_providers CASCADE;
            UPDATE public.auth_registry_state
               SET initialized = FALSE,
                   initialized_at = NULL,
                   config_import_digest = NULL,
                   config_drift_detected = FALSE,
                   config_drift_summary = NULL,
                   registry_revision = 1,
                   updated_at = NOW()
             WHERE singleton_key = 1;
            """.trimIndent(),
        )
    }

    /**
     * Seeds one human user fixture paired with its shared-directory reservation in `public.auth_identities` (#1337).
     */
    @Suppress("LongParameterList")
    fun insertHumanUser(
        jdbc: JdbcTemplate = ownerJdbc,
        id: UUID = UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
        profilePictureUrl: String? = null,
    ): UUID {
        val normalized = email.trim().lowercase()
        val identityId = UUID.randomUUID()
        val state = if (isActive) "ACTIVE" else "DISABLED"
        jdbc.update(
            """
            INSERT INTO public.auth_identities (
                id, normalized_email, side, local_account_id, state, ever_active, generation, revision
            ) VALUES (?, ?, 'system', ?, ?, TRUE, nextval('public.auth_directory_generation_seq'), 1)
            """.trimIndent(),
            identityId,
            normalized,
            id,
            state,
        )
        jdbc.update(
            """
            INSERT INTO public.users (
                id, email, display_name, profile_picture_url, provider, provider_subject,
                is_active, is_admin, password_hash, must_change_password, kind,
                auth_identity_id, auth_identity_side
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'human', ?, 'system')
            """.trimIndent(),
            id,
            normalized,
            displayName,
            profilePictureUrl,
            provider,
            providerSubject,
            isActive,
            isAdmin,
            passwordHash,
            mustChangePassword,
            identityId,
        )
        return id
    }

    /** Convenience overload for [NamedParameterJdbcTemplate] callers. */
    @Suppress("LongParameterList")
    fun insertHumanUser(
        jdbc: NamedParameterJdbcTemplate,
        id: UUID = UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
        profilePictureUrl: String? = null,
    ): UUID =
        insertHumanUser(
            jdbc = jdbc.jdbcTemplate,
            id = id,
            email = email,
            displayName = displayName,
            provider = provider,
            providerSubject = providerSubject,
            isActive = isActive,
            isAdmin = isAdmin,
            passwordHash = passwordHash,
            mustChangePassword = mustChangePassword,
            profilePictureUrl = profilePictureUrl,
        )

    /** Convenience overload returning the persisted [User] row for `modules/auth` integration tests. */
    @Suppress("LongParameterList")
    fun insertHumanFixture(
        users: UserRepository,
        jdbc: NamedParameterJdbcTemplate,
        email: String,
        displayName: String,
        profilePictureUrl: String? = null,
        provider: String,
        providerSubject: String,
        isAdmin: Boolean = false,
        newUserNoticePending: Boolean = false,
    ): User =
        users.insertHumanFixture(
            email = email,
            displayName = displayName,
            profilePictureUrl = profilePictureUrl,
            provider = provider,
            providerSubject = providerSubject,
            isAdmin = isAdmin,
            newUserNoticePending = newUserNoticePending,
            jdbc = jdbc.jdbcTemplate,
        )

    /**
     * Minimal real-PostgreSQL [SharedLoginDirectoryPort] test harness for `modules/auth` integration tests
     * that construct [UserService] directly without `modules/application`.
     */
    fun testDirectoryPort(dataSource: DataSource): SharedLoginDirectoryPort =
        AuthTestDirectoryPort(
            repository = SharedLoginDirectoryRepository(JdbcTemplate(dataSource), ObjectMapper()),
            tx =
                TransactionTemplate(DataSourceTransactionManager(dataSource)).apply {
                    propagationBehavior = TransactionDefinition.PROPAGATION_NESTED
                },
        )

    private fun boot(container: PostgreSQLContainer<*>) {
        container.start()
        // Drop every database this container may still hold (its own first-boot default
        // on a fresh container; yesterday's schema and scratch databases on a reused one)
        // so the JVM below starts from a provably empty server, then create the module's
        // database and apply the shipped migrations once.
        withAdminConnection(container) { statement ->
            val names =
                statement
                    .executeQuery(
                        "SELECT datname FROM pg_database WHERE datistemplate = false AND datname <> 'postgres'",
                    ).use { rows ->
                        generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                    }
            names.forEach { name ->
                statement.execute("""DROP DATABASE IF EXISTS "$name" WITH (FORCE)""")
            }
        }
        withAdminConnection(container) { statement ->
            statement.execute("""CREATE DATABASE "$DATABASE" OWNER "$USER"""")
        }
        MetadataLogins.provision(container.jdbcUrl, container.username, container.password)
        val jdbc = JdbcTemplate(DriverManagerDataSource(container.jdbcUrl, MetadataLogins.MIGRATOR, container.password))
        RepoFiles.MIGRATION_PATHS.forEach { path -> jdbc.execute(MetadataLogins.migration(RepoFiles.read(path))) }
        jdbc.execute(RepoFiles.read("modules/app/src/main/resources/db/reconciliation/V78__shared_login_directory_reconcile.sql"))
    }

    /** Opens the maintenance database (`postgres`) on [container] as its superuser. */
    private inline fun withAdminConnection(
        container: PostgreSQLContainer<*>,
        block: (java.sql.Statement) -> Unit,
    ) {
        val adminUrl = urlFor(container, "postgres")
        DriverManager.getConnection(adminUrl, container.username, container.password).use { connection ->
            connection.createStatement().use(block)
        }
    }

    private fun urlFor(
        container: PostgreSQLContainer<*>,
        database: String,
    ): String = container.jdbcUrl.substringBeforeLast('/').substringBefore('?') + "/" + database
}

/**
 * Seeds a `public.auth_identities` reservation and calls [UserRepository.insert] for a human test fixture (#1337).
 */
@Suppress("LongParameterList")
internal fun UserRepository.insertHumanFixture(
    email: String,
    displayName: String,
    profilePictureUrl: String? = null,
    provider: String,
    providerSubject: String,
    isAdmin: Boolean = false,
    newUserNoticePending: Boolean = false,
    jdbc: JdbcTemplate = SharedPostgres.ownerJdbc,
): User {
    val normalized = email.trim().lowercase()
    val userId = UUID.randomUUID()
    val identityId = UUID.randomUUID()
    jdbc.update(
        """
        INSERT INTO public.auth_identities (
            id, normalized_email, side, local_account_id, state, ever_active, generation, revision
        ) VALUES (?, ?, 'system', ?, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1)
        """.trimIndent(),
        identityId,
        normalized,
        userId,
    )
    return insert(
        email = normalized,
        displayName = displayName,
        profilePictureUrl = profilePictureUrl,
        provider = provider,
        providerSubject = providerSubject,
        isAdmin = isAdmin,
        kind = UserKind.HUMAN,
        newUserNoticePending = newUserNoticePending,
        id = userId,
        authIdentityId = identityId,
        authIdentitySide = "system",
    )
}
