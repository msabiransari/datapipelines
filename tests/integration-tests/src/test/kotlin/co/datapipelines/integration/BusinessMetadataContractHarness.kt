package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The database side of the Business contract suites (#1292): PostgreSQL 16 with separate `dp_migrator` and `dp_runtime`
 * logins, the shipped migrations, replicas with a pool of their own, races held open by a row lock, and the packaged
 * `dp-admin` as a child process. No `@SpringBootTest`.
 */
internal class BusinessMetadataContractHarness(
    private val contractDb: SharedE2e.SharedPostgresRef,
    val digests: WriteAdmissionDigests = WriteAdmissionDigests(ByteArray(DIGEST_KEY_BYTES) { (it + 31).toByte() }),
) {
    val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    /** Owns the schema: for reading rows and for planting states no port can produce. */
    val migrator = JdbcTemplate(DriverManagerDataSource(contractDb.jdbcUrl, MetadataLogins.MIGRATOR, contractDb.password))

    /** Autocommit, and the administrator's: it sees the wait state of every login. */
    private val observer = JdbcTemplate(DriverManagerDataSource(contractDb.jdbcUrl, contractDb.username, contractDb.password))

    /** Runs [query] as the owner of the scratch cluster, which no replica is. */
    fun <T> onOwner(query: (JdbcTemplate) -> T): T = query(observer)

    fun provisionAndMigrate() {
        DpAdminCli.migrateWithSplitLogins(contractDb)
        migrateBusiness(contractDb)
        seedDefaultProvider()
        migrator.execute(
            File(root, "modules/app/src/main/resources/db/reconciliation/V78__shared_login_directory_reconcile.sql").readText(),
        )
    }

    fun seedDefaultProvider() {
        migrator.execute(SEED_CONTRACT_PROVIDER_SQL)
    }

    fun migrateBusiness(targetDb: SharedE2e.SharedPostgresRef) {
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayClass.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, targetDb.jdbcUrl, MetadataLogins.MIGRATOR, targetDb.password)
        cfg.javaClass
            .getMethod("locations", Array<String>::class.java)
            .invoke(cfg, arrayOf("classpath:db/business-auth"))
        cfg.javaClass
            .getMethod("schemas", Array<String>::class.java)
            .invoke(cfg, arrayOf("business_auth"))
        cfg.javaClass
            .getMethod("defaultSchema", String::class.java)
            .invoke(cfg, "business_auth")
        cfg.javaClass
            .getMethod("createSchemas", Boolean::class.javaPrimitiveType)
            .invoke(cfg, true)
        cfg.javaClass
            .getMethod("table", String::class.java)
            .invoke(cfg, "flyway_schema_history")
        cfg.javaClass
            .getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        cfg.javaClass
            .getMethod("cleanDisabled", Boolean::class.javaPrimitiveType)
            .invoke(cfg, true)
        val flyway = cfg.javaClass.getMethod("load").invoke(cfg)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    /** Back to the state right after the migration. */
    fun reset() {
        migrator.execute(BUSINESS_RESET_SQL)
        seedDefaultProvider()
    }

    /** [controlled] is one per deployment: every replica of it asks the same later service. */
    fun openReplica(
        poolSize: Int = 4,
        controlled: ContractControlledAuthority = ContractControlledAuthority(),
        restore: ContractBusinessRecovery = ContractBusinessRecovery(),
    ): BusinessContractReplica = BusinessContractReplica(contractDb, digests, poolSize, controlled, restore)

    /** Runs [block] with two independent replicas of one deployment. */
    fun <T> onTwoReplicas(
        restore: ContractBusinessRecovery = ContractBusinessRecovery(),
        block: (BusinessContractReplica, BusinessContractReplica) -> T,
    ): T {
        val controlled = ContractControlledAuthority()
        return openReplica(controlled = controlled, restore = restore).use { first ->
            openReplica(controlled = controlled, restore = restore).use { second -> block(first, second) }
        }
    }

    /**
     * [first] is held inside its transaction by a row that a connection of the test locks with [holdSql]; [second] starts
     * after that and is seen waiting for [first]. [whileWaiting] inspects the locks before the held row is released.
     */
    fun <A, B> race(
        holdSql: String,
        first: () -> A,
        second: () -> B,
        whileWaiting: () -> Unit = {},
    ): Pair<A, B> =
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.MIGRATOR, contractDb.password).use { holder ->
            holder.autoCommit = false
            check(firstText(holder, holdSql) != null) { "Nothing to hold: $holdSql" }
            val holderPid = checkNotNull(firstText(holder, "SELECT pg_backend_pid()")).toInt()
            val leader = CompletableFuture.supplyAsync(first)
            val leaderPid = awaitBlockedBy(holderPid, leader)
            val follower = CompletableFuture.supplyAsync(second)
            awaitBlockedBy(leaderPid, follower)
            val observation =
                try {
                    runCatching(whileWaiting)
                } finally {
                    holder.rollback()
                }
            val result = leader.get(RACE_SECONDS, TimeUnit.SECONDS) to follower.get(RACE_SECONDS, TimeUnit.SECONDS)
            observation.getOrThrow()
            result
        }

    /** Starts the contender once a leader has written the pinned receipt and is about to commit it. */
    fun <A, B> raceBeforeCommit(
        statements: StatementCountingDataSource,
        receiptId: UUID,
        leader: () -> A,
        follower: () -> B,
    ): Pair<A, B> {
        val ready = CompletableFuture<Int>()
        val release = CompletableFuture<Unit>()
        statements.interruptCommitWhen { connection ->
            if (!ready.isDone) {
                val pid = rejectedReceiptBackend(connection, receiptId)
                if (pid != null && ready.complete(pid)) release.get(RACE_SECONDS, TimeUnit.SECONDS)
            }
            false
        }
        val first = CompletableFuture.supplyAsync(leader)
        val second =
            try {
                val blocker = ready.get(RACE_SECONDS, TimeUnit.SECONDS)
                CompletableFuture.supplyAsync(follower).also { awaitBlockedBy(blocker, it) }
            } finally {
                release.complete(Unit)
            }
        return first.get(RACE_SECONDS, TimeUnit.SECONDS) to second.get(RACE_SECONDS, TimeUnit.SECONDS)
    }

    private fun rejectedReceiptBackend(
        connection: Connection,
        receiptId: UUID,
    ): Int? =
        connection
            .prepareStatement("SELECT pg_backend_pid() FROM business_auth.command_receipts WHERE id = ? AND state = 'REJECTED'")
            .use { statement ->
                statement.setObject(1, receiptId)
                statement.executeQuery().use { rows -> if (rows.next()) rows.getInt(1) else null }
            }

    /**
     * Ends the connection of [command] while it waits, inside its transaction, for a row a connection of the test locks with
     * [holdSql] (#1338): the process died before its commit. Returns what the command answered its caller.
     */
    fun <T> crashWhileWaiting(
        holdSql: String,
        command: () -> T,
    ): T =
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.MIGRATOR, contractDb.password).use { holder ->
            holder.autoCommit = false
            check(firstText(holder, holdSql) != null) { "Nothing to hold: $holdSql" }
            val holderPid = checkNotNull(firstText(holder, "SELECT pg_backend_pid()")).toInt()
            val running = CompletableFuture.supplyAsync(command)
            val backend = awaitBlockedBy(holderPid, running)
            // Only the owner of the scratch cluster may end another login's connection.
            check(onOwner { it.queryForObject("SELECT pg_terminate_backend(?)", Boolean::class.java, backend) } == true) {
                "Backend $backend was not terminated"
            }
            running.get(RACE_SECONDS, TimeUnit.SECONDS).also { holder.rollback() }
        }

    /** Observe the actual blocked statement while only the test's provider row is held. */
    fun <T> whileProviderRowHeld(
        holdSql: String,
        requireLockingRead: (String) -> Unit,
        command: () -> T,
    ): T =
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.MIGRATOR, contractDb.password).use { holder ->
            holder.autoCommit = false
            check(firstText(holder, holdSql) != null) { "No provider row to hold" }
            val holderPid = checkNotNull(firstText(holder, "SELECT pg_backend_pid()")).toInt()
            val running = CompletableFuture.supplyAsync(command)
            val observed =
                try {
                    runCatching {
                        val backend = awaitBlockedBy(holderPid, running)
                        val statement =
                            requireNotNull(
                                observer.queryForObject("SELECT query FROM pg_stat_activity WHERE pid = ?", String::class.java, backend),
                            )
                        requireLockingRead(statement)
                    }
                } finally {
                    holder.rollback()
                }
            running.get(RACE_SECONDS, TimeUnit.SECONDS).also { observed.getOrThrow() }
        }

    /**
     * [read] is started and seen waiting for [table], which a connection of the test holds; [meanwhile] then runs to its
     * end, and only after it may the read go on (#1338). Returns what the read answered and what [meanwhile] did.
     */
    fun <A, B> whileReadWaits(
        table: String,
        read: () -> A,
        meanwhile: () -> B,
    ): Pair<A, B> =
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.MIGRATOR, contractDb.password).use { holder ->
            holder.autoCommit = false
            holder.createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE") }
            val holderPid = checkNotNull(firstText(holder, "SELECT pg_backend_pid()")).toInt()
            val reading = CompletableFuture.supplyAsync(read)
            awaitBlockedBy(holderPid, reading)
            val done = CompletableFuture.supplyAsync(meanwhile).get(RACE_SECONDS, TimeUnit.SECONDS)
            holder.rollback()
            reading.get(RACE_SECONDS, TimeUnit.SECONDS) to done
        }

    private fun firstText(
        connection: Connection,
        sql: String,
    ): String? =
        connection.prepareStatement(sql).use { statement ->
            statement.executeQuery().use { if (it.next()) it.getString(1) else null }
        }

    /** The backend that waits for a lock of [blockerPid], once the autocommit observer sees one. */
    private fun awaitBlockedBy(
        blockerPid: Int,
        task: CompletableFuture<*>,
    ): Int {
        val deadline = System.nanoTime() + Duration.ofSeconds(RACE_SECONDS).toNanos()
        while (true) {
            val wait = observer.queryForList(BLOCKED_BY, blockerPid).firstOrNull()
            if (wait != null) {
                println("waiting pid=${wait["pid"]} wait_event_type=${wait["wait_event_type"]} blocking pids=${wait["blockers"]}")
                return (wait.getValue("pid") as Number).toInt()
            }
            if (task.isDone) error("Backend completed before waiting for $blockerPid with outcome ${task.join()}")
            check(System.nanoTime() < deadline) { "No backend waits for $blockerPid" }
            Thread.sleep(OBSERVER_PAUSE_MS)
        }
    }

    /** Runs the contender while a raw insert from the first transaction remains uncommitted. */
    fun <T> raceAgainstInsert(
        insert: (Connection) -> Unit,
        contender: () -> T,
    ): T =
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.RUNTIME, contractDb.password).use { connection ->
            connection.autoCommit = false
            insert(connection)
            val backend = requireNotNull(firstText(connection, "SELECT pg_backend_pid()")).toInt()
            val running = CompletableFuture.supplyAsync(contender)
            try {
                awaitBlockedBy(backend, running)
                connection.commit()
            } finally {
                connection.rollback()
            }
            running.get(RACE_SECONDS, TimeUnit.SECONDS)
        }

    fun runtimeConnection(): Connection = DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.RUNTIME, contractDb.password)

    /** Stages two adjacent fixtures as the overlapping inventory the upgrade would have held. */
    fun stageLegacyOverlap(
        first: UUID,
        second: UUID,
    ) {
        val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(migrator.dataSource)))
        transactions.executeWithoutResult {
            migrator.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold DEFERRED")
            migrator.update(
                """
                INSERT INTO business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase)
                SELECT id, principal_id, tenant_id, phase
                  FROM business_auth.assignments CROSS JOIN (VALUES ('active'), ('ended')) phases (phase)
                 WHERE id IN (?, ?)
                """,
                first,
                second,
            )
            migrator.update("UPDATE business_auth.assignments SET hold_assignment_id = id WHERE id IN (?, ?)", first, second)
            migrator.update(
                "UPDATE business_auth.assignments SET valid_from = (SELECT valid_from FROM business_auth.assignments WHERE id = ?) " +
                    "WHERE id = ?",
                first,
                second,
            )
        }
    }

    fun runPackagedDpAdmin(
        targetDb: SharedE2e.SharedPostgresRef,
        businessEnabled: Boolean,
        stdinText: String? = null,
        vararg args: String,
    ): DpAdminCli.Result {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val scriptArgs = wrapperArguments(jarFile().absolutePath)
        val childTmp = Files.createTempDirectory("dp-admin-biz-tmp")
        val stdout = Files.createTempFile(childTmp, "dp-admin-biz", ".out").toFile()
        val stderr = Files.createTempFile(childTmp, "dp-admin-biz", ".err").toFile()
        val builder =
            ProcessBuilder(
                listOf(javaBin, "-Djava.io.tmpdir=${childTmp.toAbsolutePath()}") + scriptArgs + args.toList(),
            ).redirectOutput(stdout).redirectError(stderr)
        builder.environment().putAll(
            mapOf(
                "SPRING_DATASOURCE_URL" to targetDb.jdbcUrl,
                "SPRING_DATASOURCE_USERNAME" to MetadataLogins.RUNTIME,
                "SPRING_DATASOURCE_PASSWORD" to targetDb.password,
                "DATAPIPELINES_DB_ENCRYPTION_KEY" to E2eSession.newSecret(),
                "DATAPIPELINES_BUSINESS_ENABLED" to businessEnabled.toString(),
            ),
        )
        val child = builder.start()
        try {
            child.outputStream.use { os ->
                if (stdinText != null) {
                    os.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                    os.flush()
                }
            }
            check(child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "dp-admin child timed out" }
            return DpAdminCli.Result(
                child.exitValue(),
                stdout.readText(StandardCharsets.UTF_8),
                stderr.readText(StandardCharsets.UTF_8),
            )
        } finally {
            child.destroyForcibly()
            childTmp.toFile().deleteRecursively()
        }
    }

    /** Writes the whole database to a file inside the PostgreSQL container, as an operator's backup would. */
    fun checkpoint(): String {
        val file = "/tmp/${databaseName()}.dump"
        inContainer("pg_dump", "-U", contractDb.username, "-Fc", "-f", file, databaseName())
        return file
    }

    /** Drops the database and creates it again from [checkpoint]. Every replica must be closed. */
    fun restore(checkpoint: String) {
        inContainer("pg_restore", "-U", contractDb.username, "--clean", "--if-exists", "--create", "-d", "postgres", checkpoint)
    }

    private fun databaseName(): String = contractDb.jdbcUrl.substringAfterLast('/').substringBefore('?')

    private fun inContainer(vararg command: String) {
        val result = SharedE2e.postgres.execInContainer(*command)
        check(result.exitCode == 0) { "${command.first()} failed with ${result.exitCode}: ${result.stderr.take(ERROR_CHARS)}" }
    }

    private fun jarFile(): File {
        val libsDir = File(root, "modules/app/build/libs")
        val jars =
            libsDir
                .listFiles { _, name -> name.endsWith(".jar") && !name.endsWith("-plain.jar") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
        check(jars.isNotEmpty()) { "Packaged bootJar not found under ${libsDir.absolutePath}; run :modules:app:bootJar first." }
        return jars.first()
    }

    private fun wrapperArguments(jarPath: String): List<String> {
        val script = File(root, "scripts/dp-admin").readLines()
        val start = script.indexOfFirst { it.trimStart().startsWith("exec java") }
        check(start >= 0) { "scripts/dp-admin has no 'exec java' line" }
        val lines = mutableListOf<String>()
        var i = start
        while (true) {
            val line = script[i].trimEnd()
            lines += line.removeSuffix("\\").trim()
            if (!line.endsWith("\\")) break
            i++
        }
        val tokens =
            lines
                .joinToString(" ")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .drop(1)
        return tokens.drop(1).dropLast(1).map { if (it == "/app/datapipelines.jar") jarPath else it }
    }

    private companion object {
        const val DIGEST_KEY_BYTES = 32
        const val CHILD_TIMEOUT_SECONDS = 60L
        const val ERROR_CHARS = 2_000
        const val RACE_SECONDS = 20L
        const val OBSERVER_PAUSE_MS = 10L
        const val BLOCKED_BY =
            "SELECT pid, wait_event_type, pg_blocking_pids(pid)::text AS blockers FROM pg_stat_activity " +
                "WHERE wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid))"
    }
}

private const val SEEDED_ROLE = "'00000000-0000-4000-8000-00000000b100'"
private const val SEEDED_PERMISSIONS = "(SELECT permission_id FROM business_auth.role_permissions WHERE role_id = $SEEDED_ROLE)"

private const val SEED_CONTRACT_PROVIDER_SQL =
    """
    INSERT INTO public.auth_registry_state (singleton_key, initialized, initialized_at, registry_revision)
    VALUES (1, TRUE, NOW(), 1)
    ON CONFLICT (singleton_key) DO UPDATE SET initialized = TRUE, initialized_at = COALESCE(public.auth_registry_state.initialized_at, NOW());
    INSERT INTO public.auth_providers (
        id, registration_id, protocol, state, system_enabled, display_name,
        issuer_uri, discovery_uri, jwks_uri, callback_uri, client_id,
        credential_ref, credential_version, owner_id, current_version, revision,
        created_at, updated_at
    ) VALUES (
        '00000000-0000-4000-8000-00000000a001',
        'idp-example',
        'oidc',
        'ACTIVE',
        TRUE,
        'Example OIDC',
        'https://idp.example',
        'https://idp.example/.well-known/openid-configuration',
        'https://idp.example/jwks',
        'http://localhost:8080/login/oauth2/code/idp-example',
        'contract-client',
        'contract-cred',
        1,
        'system',
        1,
        1,
        NOW(),
        NOW()
    ) ON CONFLICT (registration_id) DO NOTHING;
    -- #1293 round 5 (R5-D8): resolve reads the version row the provider names; a provider without one is Unavailable.
    INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json)
    VALUES ('00000000-0000-4000-8000-00000000a001', 1, repeat('a', 64), '{}'::jsonb)
    ON CONFLICT (provider_id, revision) DO NOTHING;
    INSERT INTO public.auth_provider_namespaces (
        provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
    ) VALUES (
        '00000000-0000-4000-8000-00000000a001', 1, 'oidc_issuer', 'https://idp.example',
        'oidc:sub:v1', 'oidc:oidc:sub:v1:rev:1', 'VERIFIED'
    ) ON CONFLICT (provider_id, provider_revision) DO NOTHING;
    UPDATE public.auth_directory_readiness
       SET phase = 'READY', checkpoint = 'finalized_ready',
           expected_system_count = 0, observed_system_count = 0,
           expected_business_count = 0, observed_business_count = 0,
           outstanding_conflicts = 0, quarantined_count = 0,
           business_schema_detected = TRUE, hold_reason = NULL,
           revision = revision + 1, updated_at = NOW()
     WHERE singleton_key = 1;
    """

/** The seeded manifest stays: a `TRUNCATE … CASCADE` from a definition table would empty it. */
private const val BUSINESS_RESET_SQL =
    """
    TRUNCATE public.write_hold_permits, public.write_restore_holds, public.write_recovery_work,
             public.write_transition_decisions, public.write_transition_fences, public.write_transitions,
             public.write_admission_fences, public.write_admissions, public.write_fences,
             public.auth_directory_audit, public.auth_directory_inventory,
             public.auth_identity_bindings, public.auth_identities, public.auth_provider_namespaces,
             public.auth_registry_audit, public.auth_registry_commands, public.auth_provider_versions,
             public.auth_providers, public.users,
             business_auth.audit_events, business_auth.command_receipts, business_auth.setup_proofs,
             business_auth.approvals, business_auth.sessions, business_auth.assignments, business_auth.assignment_hold_members,
             business_auth.service_mappings, business_auth.service_keys, business_auth.admission_scopes,
             business_auth.client_admissions, business_auth.client_audiences, business_auth.client_redirects,
             business_auth.clients, business_auth.provider_bindings,
             business_auth.memberships, business_auth.identity_link_attempts, business_auth.identity_link_intents,
             business_auth.identity_links, business_auth.principals,
             business_auth.datasource_bindings, business_auth.custom_role_permissions,
             business_auth.custom_role_versions, business_auth.custom_roles CASCADE;
    DELETE FROM business_auth.tenants WHERE NOT is_default;
    DELETE FROM business_auth.active_manifest
     WHERE kind = 'policy' OR (definition_id <> $SEEDED_ROLE AND definition_id NOT IN $SEEDED_PERMISSIONS);
    DELETE FROM business_auth.role_generations WHERE role_id <> $SEEDED_ROLE;
    UPDATE business_auth.role_generations SET per_role_generation = 1, eviction_generation = 1;
    DELETE FROM business_auth.role_permissions WHERE role_id <> $SEEDED_ROLE;
    DELETE FROM business_auth.standard_role_versions WHERE role_id <> $SEEDED_ROLE;
    DELETE FROM business_auth.standard_roles WHERE id <> $SEEDED_ROLE;
    DELETE FROM business_auth.permission_versions WHERE permission_id NOT IN $SEEDED_PERMISSIONS;
    DELETE FROM business_auth.permissions WHERE id NOT IN $SEEDED_PERMISSIONS;
    DELETE FROM business_auth.role_codes WHERE code <> 'business.admin';
    UPDATE business_auth.installation
       SET restore_epoch = 1, authorization_revision = 1, multi_tenant_enabled = FALSE,
           setup_completed = FALSE, setup_completed_at = NULL, service_state = 'ENABLED';
    """

internal fun queryList(
    conn: Connection,
    sql: String,
): List<String> =
    conn.createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
        }
    }
