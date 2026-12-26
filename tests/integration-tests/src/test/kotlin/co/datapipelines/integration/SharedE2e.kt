package co.datapipelines.integration

import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient
import software.amazon.awssdk.regions.Region
import software.amazon.awssdk.services.s3.S3Client
import software.amazon.awssdk.services.s3.S3Configuration
import software.amazon.awssdk.services.s3.model.ObjectIdentifier
import java.net.URI
import java.sql.DriverManager
import java.sql.SQLException
import java.util.concurrent.atomic.AtomicReference

/**
 * ONE Postgres, ONE Redis and (round 141) ONE MinIO for this module's whole test JVM — the singleton
 * pattern `dag`'s `RedisSupport` established. First touch starts each container and resets
 * it to a provably empty state; the suites here boot full application contexts against
 * them through `@DynamicPropertySource` instead of declaring their own `@Container` pairs,
 * so a module gate pays one cold start per engine rather than one per suite.
 *
 * ## Migrations: the first context's Flyway, exactly as production applies them
 *
 * This module boots the real application (`app` carries the Flyway dependency,
 * module-structure §3.1 rule 2), so this object deliberately migrates NOTHING: the first
 * context to boot migrates the empty database through Spring Boot's Flyway
 * autoconfiguration — the exact path production takes — and every later context finds
 * the schema history complete and no-ops.
 *
 * ## The isolation model that makes sharing safe
 *
 * Today's per-suite containers are replaced by per-suite DATA isolation, which the suites
 * already mostly have: seeds carry suite-unique emails, user ids, names and keys, and
 * assertions are scoped to them. A suite whose assertions are GLOBAL (an exact-set
 * listing, a whole-table count) calls [E2eClean.once] at the top of its first-test seed
 * hook, which truncates every table the migrations created (derived from `pg_tables`,
 * never a hand-copied list — `flyway_schema_history` excluded) and re-seeds the V4
 * `default` workspace, i.e. exactly the state a freshly migrated database is in. Suites
 * that need the schema in a partial migration state (the V4 rekey test) take a
 * [scratchDatabase]; the two-deployment promotion suite keeps its own containers because
 * per-deployment isolation is its subject.
 *
 * ## Reuse (DEVELOPMENT.md, "Reusing test containers across runs")
 *
 * `withReuse(true)` is declared on every container so a developer who opts in locally via
 * `~/.testcontainers.properties` keeps them across Gradle runs; without the opt-in it is
 * a no-op and Ryuk reaps them at JVM exit as always. The database is dropped and
 * recreated, the keyspace FLUSHALLed and every bucket deleted at first touch either way,
 * so a reused set behaves exactly like fresh ones. A container wedged by a killed run is
 * removed with `docker rm`.
 *
 * ## MinIO: the lake suites' S3, one server, one bucket per suite
 *
 * The two lake suites each seed a bucket of their own (`dp-lake-it`, `dp-lake-e2e`) — S3's
 * namespace unit — and every key they read carries their bucket, so they cannot see each
 * other's objects. First touch deletes every bucket the server holds (objects first), which
 * is the whole reset a reused container needs. The suites that pair MinIO with engines whose
 * isolation IS the subject (a second Postgres, the compose stack's exact MySQL) keep those
 * private and take only the S3 from here.
 */
internal object SharedE2e {
    private const val PG_IMAGE = "postgres:16-alpine"

    /** Module-unique: two modules' test JVMs must never land on one container. */
    private const val DATABASE = "datapipelines_e2e"

    private const val USER = "dp"
    private const val PASSWORD = "dp"

    private const val REDIS_IMAGE = "redis:7-alpine"
    private const val REDIS_PORT = 6379

    @Volatile
    internal var isPostgresStarted: Boolean = false
        private set

    /** The shared Postgres, started and reset to an empty database on first touch. */
    val postgres: PostgreSQLContainer by lazy {
        PostgreSQLContainer(PG_IMAGE)
            .withDatabaseName(DATABASE)
            .withUsername(USER)
            .withPassword(PASSWORD)
            // The context cache keeps each cached context and its Hikari pool open until
            // eviction (one cached entry after #934's cold-CI recurrence). Fifteen-odd pools
            // exhausted Postgres's default 100
            // connections mid-gate (observed as Flyway's "too many clients already"). A
            // shared server needs a shared-sized connection budget.
            .withCommand("postgres", "-c", "max_connections=400")
            .withReuse(true)
            .also { container ->
                container.start()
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
                    statement.execute("""CREATE DATABASE "$DATABASE" OWNER "$USER"""")
                }
                isPostgresStarted = true
            }
    }

    /**
     * The shared Redis (`noeviction`, as every suite declared): the engine's result store
     * must never evict. FLUSHALLed at first touch so a reused container is semantically
     * fresh.
     */
    val redis: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(REDIS_IMAGE))
            .withCommand("redis-server", "--maxmemory-policy", "noeviction")
            .withExposedPorts(REDIS_PORT)
            .withReuse(true)
            .also { container ->
                container.start()
                container
                    .execInContainer("redis-cli", "FLUSHALL")
                    .also { result -> check(result.exitCode == 0) { "redis-cli FLUSHALL failed: ${result.stderr}" } }
            }
    }

    val redisHost: String get() = redis.host

    val redisPort: Int get() = redis.getMappedPort(REDIS_PORT)

    /**
     * Chainguard's MinIO, pinned by DIGEST (DEVELOPMENT.md §9.2a). The digest held MinIO
     * `RELEASE.2026-09-22T19-25-18Z` when pinned on 2026-09-24; Chainguard's free tier publishes
     * `latest` only and states that old digests are never deleted. Why not MinIO's own image: on
     * 2026-09-24 MinIO removed EVERY tag from `quay.io/minio/minio` (after withdrawing the Docker
     * Hub tag on 2026-09-11) and its binary downloads — every local gate stayed green because the
     * laptop had the image cached, and CI failed on every push. `scripts/verify-image-pins.sh`
     * checks this pin against the registry before CI runs the suites. The image runs as a non-root
     * user; `server /data` and the readiness wait below work unchanged (proven 2026-09-24 on
     * LakeMinioE2eTest + TaxiVsRideshareFourEngineE2eTest, 7/7).
     */
    internal const val MINIO_IMAGE = "cgr.dev/chainguard/minio@sha256:bd014394a80898e68c149f2311fdf8d5a2c2f3bb2c33b9327ae6d02b4b065ae1"
    private const val MINIO_PORT = 9000

    /** The root credential the lake datasources and the seeding client both present. */
    const val MINIO_USER = "minioadmin"
    const val MINIO_PASSWORD = "minioadmin"

    /** The shared MinIO, started and emptied of every bucket on first touch. */
    val minio: GenericContainer<*> by lazy {
        GenericContainer(DockerImageName.parse(MINIO_IMAGE))
            .withEnv("MINIO_ROOT_USER", MINIO_USER)
            .withEnv("MINIO_ROOT_PASSWORD", MINIO_PASSWORD)
            .withCommand("server", "/data")
            .withExposedPorts(MINIO_PORT)
            .withReuse(true)
            .waitingFor(Wait.forHttp("/minio/health/ready").forPort(MINIO_PORT))
            .also { container ->
                container.start()
                s3ClientFor(container).use { s3 ->
                    s3.listBuckets().buckets().forEach { bucket ->
                        val name = bucket.name()
                        s3.listObjectsV2Paginator { it.bucket(name) }.contents().chunked(1000).forEach { page ->
                            s3.deleteObjects { req ->
                                req.bucket(name).delete { d ->
                                    d.objects(page.map { ObjectIdentifier.builder().key(it.key()).build() })
                                }
                            }
                        }
                        s3.deleteBucket { it.bucket(name) }
                    }
                }
            }
    }

    /** `host:port`, the form a LAKE datasource's `endpoint` and an S3 endpoint override both take. */
    val minioEndpoint: String get() = "localhost:${minio.getMappedPort(MINIO_PORT)}"

    /** A path-style S3 client on the shared MinIO with its root credential; the caller closes it. */
    fun s3Client(): S3Client = s3ClientFor(minio)

    private fun s3ClientFor(container: GenericContainer<*>): S3Client =
        S3Client
            .builder()
            .endpointOverride(URI.create("http://localhost:${container.getMappedPort(MINIO_PORT)}"))
            .region(Region.US_EAST_1)
            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(MINIO_USER, MINIO_PASSWORD)))
            .serviceConfiguration(S3Configuration.builder().pathStyleAccessEnabled(true).build())
            .httpClient(UrlConnectionHttpClient.builder().build())
            .build()

    /**
     * A fresh EMPTY database on the shared Postgres, for a suite that builds a partial
     * schema itself (the V4 rekey test). [name] namespaces it; the caller applies whatever
     * migration subset is its subject.
     */
    fun scratchDatabase(name: String): SharedPostgresRef {
        val database = "scratch_$name"
        withAdminConnection(postgres) { statement ->
            statement.execute("""DROP DATABASE IF EXISTS "$database" WITH (FORCE)""")
            statement.execute("""CREATE DATABASE "$database" OWNER "$USER"""")
        }
        return SharedPostgresRef(
            jdbcUrl = urlFor(postgres, database),
            username = USER,
            password = PASSWORD,
        )
    }

    /** The endpoint a suite connects to. */
    data class SharedPostgresRef(
        val jdbcUrl: String,
        val username: String,
        val password: String,
    )

    /**
     * Seeds one human user fixture paired with its shared-directory reservation in `public.auth_identities` (#1337).
     * Idempotent when [onConflictDoNothing] is true and a row with the same [id] or normalized [email] already exists.
     */
    @Suppress("LongParameterList")
    fun insertHumanUser(
        jdbc: JdbcTemplate,
        id: java.util.UUID = java.util.UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
        profilePictureUrl: String? = null,
        onConflictDoNothing: Boolean = false,
    ): java.util.UUID {
        val normalized = email.trim().lowercase()
        if (onConflictDoNothing) {
            val existing =
                jdbc
                    .queryForList(
                        "SELECT id FROM public.users WHERE id = ? OR email = ? LIMIT 1",
                        java.util.UUID::class.java,
                        id,
                        normalized,
                    ).firstOrNull()
            if (existing != null) return existing
        }
        val identityId = java.util.UUID.randomUUID()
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
        id: java.util.UUID = java.util.UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
        profilePictureUrl: String? = null,
        onConflictDoNothing: Boolean = false,
    ): java.util.UUID =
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
            onConflictDoNothing = onConflictDoNothing,
        )

    /** Convenience overload for plain JDBC [java.sql.Connection] callers. */
    @Suppress("LongParameterList")
    fun insertHumanUser(
        connection: java.sql.Connection,
        id: java.util.UUID = java.util.UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
        passwordHash: String? = null,
        mustChangePassword: Boolean = false,
        profilePictureUrl: String? = null,
        onConflictDoNothing: Boolean = false,
    ): java.util.UUID =
        insertHumanUser(
            jdbc =
                JdbcTemplate(
                    org.springframework.jdbc.datasource
                        .SingleConnectionDataSource(connection, true),
                ),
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
            onConflictDoNothing = onConflictDoNothing,
        )

    /**
     * Rewrites a human `INSERT INTO users` (or `public.users`) fixture statement into a single-statement PostgreSQL CTE
     * that reserves `public.auth_identities` and populates `auth_identity_id`/`auth_identity_side` (#1337).
     *
     * Multi-statement SQL strings are supported; non-human (`'service'`/`'system'`) inserts and unrelated statements
     * are returned verbatim. A test that deletes a person it seeded this way must delete the directory row too (person
     * first, then `public.auth_identities`).
     */
    fun withHumanDirectory(sql: String): String =
        HUMAN_USERS_INSERT_REGEX.replace(sql) { match ->
            val fullStmt = match.value
            val colsRaw = match.groupValues[1]
            val body = match.groupValues[2]
            if (body.contains("'service'", ignoreCase = true) || body.contains("'system'", ignoreCase = true)) {
                return@replace fullStmt
            }
            val cols = colsRaw.split(',').map { it.trim().lowercase() }
            if ("email" !in cols || "provider" !in cols) return@replace fullStmt
            rewriteHumanUsersInsert(cols, body)
        }

    private fun rewriteHumanUsersInsert(
        cols: List<String>,
        body: String,
    ): String {
        val tailMatch = ON_CONFLICT_OR_RETURNING_REGEX.find(body)
        val valuesPart = (if (tailMatch != null) body.substring(0, tailMatch.range.first) else body).trim()
        val tailPart = tailMatch?.value?.trim().orEmpty()
        val hasOnConflict = tailPart.contains("ON CONFLICT", ignoreCase = true)
        val hasId = "id" in cols
        val hasActive = "is_active" in cols

        val seedSelects =
            buildList {
                if (!hasId) add("gen_random_uuid() AS id")
                cols.forEach { col -> add(typedSeedProjection(col)) }
                if (!hasActive) add("TRUE AS _is_active")
            }
        val activeExpr = if (hasActive) "is_active" else "_is_active"
        val reservedConflict = if (hasOnConflict) "ON CONFLICT DO NOTHING" else ""
        val insertCols = (if (hasId) cols else listOf("id") + cols) + listOf("auth_identity_id", "auth_identity_side")
        val selectCols = (if (hasId) cols else listOf("id") + cols).map { "s.$it" } + listOf("r.id", "'system'")

        return buildString {
            append("WITH raw_seed(")
                .append(cols.joinToString(", "))
                .append(") AS (VALUES ")
                .append(valuesPart)
                .append("), ")
            append("seed AS (SELECT ").append(seedSelects.joinToString(", ")).append(" FROM raw_seed), ")
            append("reserved AS (")
            append("INSERT INTO public.auth_identities ")
            append("(id, normalized_email, side, local_account_id, state, ever_active, generation, revision) ")
            append("SELECT gen_random_uuid(), email, 'system', id, ")
            append("CASE WHEN ").append(activeExpr).append(" THEN 'ACTIVE' ELSE 'DISABLED' END, ")
            append("TRUE, nextval('public.auth_directory_generation_seq'), 1 FROM seed ")
            if (reservedConflict.isNotEmpty()) append(reservedConflict).append(' ')
            append("RETURNING id, normalized_email, local_account_id) ")
            append("INSERT INTO public.users (").append(insertCols.joinToString(", ")).append(") ")
            append("SELECT ").append(selectCols.joinToString(", ")).append(" FROM seed s ")
            append("JOIN reserved r ON r.local_account_id = s.id AND r.normalized_email = s.email")
            if (tailPart.isNotEmpty()) append(' ').append(tailPart)
        }
    }

    private fun typedSeedProjection(col: String): String =
        when (col) {
            "id" -> "CAST(id AS UUID) AS id"
            "email" -> "lower(btrim(CAST(email AS TEXT))) AS email"
            "is_active", "is_admin", "must_change_password", "new_user_notice_pending" -> "CAST($col AS BOOLEAN) AS $col"
            "password_changed_at", "created_at", "updated_at", "last_login_at" -> "CAST($col AS TIMESTAMPTZ) AS $col"
            else -> "CAST($col AS TEXT) AS $col"
        }

    private val HUMAN_USERS_INSERT_REGEX =
        Regex(
            """INSERT\s+INTO\s+(?:public\.)?users\s*\(([^)]+)\)\s*VALUES\s*([^;]+)""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

    private val ON_CONFLICT_OR_RETURNING_REGEX =
        Regex(
            """\b(?:ON\s+CONFLICT|RETURNING)\b.*$""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
        )

    private inline fun withAdminConnection(
        container: PostgreSQLContainer,
        block: (java.sql.Statement) -> Unit,
    ) {
        val adminUrl = urlFor(container, "postgres")
        DriverManager.getConnection(adminUrl, container.username, container.password).use { connection ->
            connection.createStatement().use(block)
        }
    }

    private fun urlFor(
        container: PostgreSQLContainer,
        database: String,
    ): String = container.jdbcUrl.substringBeforeLast('/').substringBefore('?') + "/" + database
}

/**
 * Data reset to the freshly-migrated state, for suites whose seeds or assertions need the
 * empty world their former per-suite container guaranteed: suites that re-seed the shared
 * acme/globex fixture vocabulary, suites with exact-set or whole-table assertions, and
 * the fresh-deployment walkthrough. Derives the table list from `pg_tables` — a migration
 * that adds a table is included automatically, never a hand-copied list — excludes
 * `flyway_schema_history` (dropping it would make every later context re-migrate or
 * fail), truncates with CASCADE, and re-seeds the V4 `default` workspace, the V53 lake-control singleton and the
 * V61 built-in lake profiles.
 *
 * ALWAYS call [beforeSeeding] from the suite's first-test seed hook BEHIND its `seeded` flag — the
 * flag, not this object, provides the once-per-suite guarantee (several suites in one JVM each
 * need their own reset). A static `@BeforeAll` is too early for it: it runs before the context —
 * and with it Flyway — so the tables would not exist yet; [beforeContext] is the one exception,
 * for suites whose context seeds a bootstrap actor at boot.
 */
internal object E2eClean {
    /** Monotonic counter incremented every time [clear] truncates the shared database. */
    @Volatile
    internal var cleanEpoch: Long = 0L
        private set

    private data class ActiveSharedContext(
        val ownerClass: Class<*>,
        val appCtx: ApplicationContext,
    )

    private val activeSharedContext = AtomicReference<ActiveSharedContext?>()

    /**
     * Registers [appCtx] as the active shared-context callback owner for [ownerClass] so any
     * [beforeSeeding] / [beforeContext] truncation during [ownerClass] synchronizes in-memory
     * caches and retired pools with the freshly truncated database.
     */
    internal fun registerActiveSharedContext(
        ownerClass: Class<*>,
        appCtx: ApplicationContext,
    ) {
        activeSharedContext.set(ActiveSharedContext(ownerClass, appCtx))
    }

    /**
     * Unregisters the active shared-context callback only if [ownerClass] still owns it, so a
     * subsequent dedicated suite's `@BeforeAll` [beforeContext] cannot invoke a stale context.
     */
    internal fun unregisterActiveSharedContext(ownerClass: Class<*>) {
        activeSharedContext.updateAndGet { current ->
            if (current != null && current.ownerClass == ownerClass) null else current
        }
    }

    /** The V4-seeded `default` workspace (metadata-db §4.11) — a pinned literal, not a guess. */
    private const val DEFAULT_WORKSPACE =
        "INSERT INTO workspaces (id, name, display_name) VALUES " +
            "('defa0000-0000-0000-0000-000000000001', 'default', 'Default') ON CONFLICT DO NOTHING"

    /** V53's required singleton must exist before the next managed-lake context's startup check. */
    private const val LAKE_CONTROL = "INSERT INTO lake_control (id, mode) VALUES (1, 'normal')"

    /** V77's required auth-registry singleton row (#1293). */
    private const val AUTH_REGISTRY_STATE =
        "INSERT INTO auth_registry_state (singleton_key, initialized, registry_revision) " +
            "VALUES (1, FALSE, 1) ON CONFLICT (singleton_key) DO NOTHING"

    /** V78's required shared-directory readiness singleton row in finalized READY state on an empty DB (#1337). */
    private const val AUTH_DIRECTORY_READINESS =
        "INSERT INTO auth_directory_readiness (" +
            "singleton_key, phase, checkpoint, inventory_generation, baseline_identity_digest, " +
            "expected_system_count, observed_system_count, expected_business_count, observed_business_count, " +
            "outstanding_conflicts, quarantined_count, business_schema_detected, hold_reason, revision" +
            ") VALUES (1, 'READY', 'finalized_ready', 1, " +
            "'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855', 0, 0, 0, 0, 0, 0, FALSE, NULL, 2) " +
            "ON CONFLICT (singleton_key) DO NOTHING"

    /**
     * V61's two built-in profiles, exactly as the migration inserts them (`production` the default, with its seed mark;
     * `development` with the whole-day window). `lake_profiles.created_by` references `users`, so the CASCADE
     * truncation empties it, and every new managed table takes the default profile by a sub-select (brief 956 D5).
     * [E2eCleanSeedRestorationTest] pins this literal against a freshly migrated database.
     */
    internal val LAKE_PROFILES: String =
        "INSERT INTO lake_profiles (name, is_default, seed_pending, values_json) VALUES " +
            "('production', TRUE, TRUE, '${builtInProfile("02:00-05:00")}'), " +
            "('development', FALSE, FALSE, '${builtInProfile("00:00-00:00")}') " +
            "ON CONFLICT (name) DO NOTHING"

    /** V61's built-in value document; the two built-ins differ only in the maintenance window. */
    private fun builtInProfile(window: String): String =
        """{"maintenance": {"window": "$window", "max_bytes_rewritten_per_run": 53687091200, """ +
            """"target_file_bytes": 67108864, "compact_min_small_files": 5, "compact_small_file_ratio": 0.75, """ +
            """"rewrite_manifests_min_count": 100, "cleanup_interval_hours": 24}, "write": {"row_group_bytes": 1048576}, """ +
            """"retention": {"keep": [], "keep_time_zone": "UTC"}, """ +
            """"reporting": {"lateness_sample": 20, "lateness_overdue_factor": 2, "lateness_min_deliveries": 5}}"""

    /**
     * The tables of the installed configuration, which no reset touches (#1363). A context of this fork that is still cached
     * reads them again every few seconds, and an installation that is new again would close its admission for good. They
     * reference only each other, which [E2eCleanSeedRestorationTest] checks, so the CASCADE cannot reach them.
     */
    internal const val CONFIGURATION_TABLES = "system_config_"

    fun beforeSeeding() = clear(requireMigrated = true)

    /**
     * The one legitimate `@BeforeAll` use: a suite whose CONTEXT seeds a bootstrap actor at boot
     * (`LocalAdminSeeder`) must clear the database BEFORE the context boots — the seeder refuses to
     * seed when another bootstrap actor is already there (`auth.local.bootstrap_mismatch`, auth §5A.2),
     * and a suite's first-test hook is too late for a decision the boot already took. On a fresh JVM
     * no context has run and there is nothing to clear: an unmigrated database IS the precondition,
     * so it returns instead of refusing. (The 3a249c36 gate: `LocalAdminSeedE2eTest` then
     * `WorkspaceInvitationLocalE2eTest` in one fork seeded nothing for the second.)
     */
    fun beforeContext() = clear(requireMigrated = false)

    private fun clear(requireMigrated: Boolean) {
        val pg = SharedE2e.postgres
        DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
            connection.createStatement().use { statement ->
                val tables =
                    statement
                        .executeQuery(
                            "SELECT tablename FROM pg_tables WHERE schemaname = 'public' AND tablename <> 'flyway_schema_history' " +
                                "AND left(tablename, ${CONFIGURATION_TABLES.length}) <> '$CONFIGURATION_TABLES'",
                        ).use { rows ->
                            generateSequence { if (rows.next()) rows.getString(1) else null }.toList()
                        }
                if (tables.isEmpty() && !requireMigrated) return
                check(tables.isNotEmpty()) { "No public tables found — has a context (and Flyway) run yet?" }
                // The application's jobs tick when the context boots — the moment a suite's first
                // test reaches here — and the key-retention purge (233c) locks several tables per
                // statement. A TRUNCATE over every table takes AccessExclusive on each in list
                // order; two multi-table statements locking in different orders can deadlock, and
                // Postgres picks a victim (40P01) — the walk's TRUNCATE, once, in 8f0a23a7's gate.
                // The purge's next tick is its retry; this is ours.
                retryingDeadlockVictim {
                    statement.execute("TRUNCATE ${tables.joinToString(", ") { "\"$it\"" }} CASCADE")
                }
                statement.execute(DEFAULT_WORKSPACE)
                if ("lake_control" in tables) statement.execute(LAKE_CONTROL)
                if ("lake_profiles" in tables) statement.execute(LAKE_PROFILES)
                if ("auth_registry_state" in tables) statement.execute(AUTH_REGISTRY_STATE)
                if ("auth_directory_readiness" in tables) statement.execute(AUTH_DIRECTORY_READINESS)
            }
        }
        synchronized(this) {
            cleanEpoch += 1L
        }
        activeSharedContext.get()?.let { active ->
            syncApplicationStateWithDatabase(active.appCtx)
        }
    }
}

/**
 * Runs [block] again when Postgres ends it as a deadlock victim — SQLSTATE `40P01`, the one
 * failure a statement that races the application's background jobs earns through no fault of
 * its own. Any other failure propagates on the first throw; the last attempt's deadlock
 * propagates too. Test infrastructure only: production code has no TRUNCATE to protect.
 */
internal fun <T> retryingDeadlockVictim(
    attempts: Int = DEADLOCK_RETRY_ATTEMPTS,
    pauseMillis: Long = DEADLOCK_RETRY_PAUSE_MILLIS,
    block: () -> T,
): T {
    require(attempts >= 1) { "attempts must be >= 1" }
    var attempt = 1
    while (true) {
        try {
            return block()
        } catch (e: SQLException) {
            if (e.sqlState != DEADLOCK_DETECTED || attempt == attempts) throw e
            attempt += 1
            Thread.sleep(pauseMillis)
        }
    }
}

/** Postgres's SQLSTATE for "deadlock detected" (Class 40 — Transaction Rollback). */
private const val DEADLOCK_DETECTED = "40P01"
private const val DEADLOCK_RETRY_ATTEMPTS = 5
private const val DEADLOCK_RETRY_PAUSE_MILLIS = 250L
