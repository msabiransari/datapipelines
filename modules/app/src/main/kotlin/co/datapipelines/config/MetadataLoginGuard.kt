package co.datapipelines.config

import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.boot.flyway.autoconfigure.FlywayMigrationStrategy
import java.sql.Connection
import java.sql.SQLException
import java.util.UUID
import javax.sql.DataSource

/**
 * The metadata privilege split (#1236, metadata-db.md §7.9) and optional Business schema lifecycle (#1292),
 * checked against the DATABASE before and around Flyway runs.
 *
 * The application owns nothing: it signs in as a runtime login that may read and write rows and no more, while every
 * schema (`public`, `customer_auth`, and optional `business_auth`) belongs to the migration login Flyway signs in as.
 * Were the runtime login able to become the owner, every grant the migrations make would be decoration, so an
 * installation where it can is refused here — before the first migration, and before any grant changes.
 *
 * Everything is asked over the MIGRATION connection, whose view of the catalog is the one the migrations will act on.
 * Pool-login identity and runtime-privilege probes go to the application's own pool.
 */
internal class MetadataLoginGuard(
    private val runtimeLogin: String,
    private val applicationPool: DataSource,
    private val businessEnabled: Boolean = false,
    /**
     * Runs after the public migration and before Business migration / directory finalization in BOTH
     * deployment modes (#1293 R5-D9, #1337 §A.1), using the application pool separately from privileged
     * migration-login reconciliation.
     */
    private val beforeBusinessMigration: () -> Unit = {},
    /**
     * #1337 r3 D2: writes the namespace row of every provider that has none, on the MIGRATION login's data source, after
     * the import and before Business V2/V3 and the directory reconciliation.
     */
    private val backfillNamespaces: (DataSource) -> Unit = {},
) : FlywayMigrationStrategy {
    private val log = LoggerFactory.getLogger(MetadataLoginGuard::class.java)

    override fun migrate(flyway: Flyway) {
        val migrationDataSource = requireNotNull(flyway.configuration.dataSource)
        val problems = migrationDataSource.connection.use { problemsSeenBy(it) }
        refuseIfAny(problems)
        // Asked second: a pool refused by a database that already refused its login would only bury the reason.
        refuseIfAny(applicationPool.connection.use(::poolLoginProblem))
        // #1337 start-up order, each step committed on its own (docs/metadata-db.md §7.17, handed to #1327):
        // 1. public migration (V78 stages the legacy inventory and commits HELD);
        flyway.migrate()
        // 2. the one-time provider import, on the application pool, in BOTH modes;
        beforeBusinessMigration()
        // 3. the namespace backfill of providers that predate V78, on the migration login;
        backfillNamespaces(migrationDataSource)
        // 4-7. Business V1/V2, a first reconciliation pass, Business V3–V5 and the final reconciliation (Business on),
        //      or the final reconciliation alone (Business off).
        if (businessEnabled) {
            migrateBusinessMetadata(migrationDataSource)
        } else {
            reconcileDisabledBusinessMetadata(migrationDataSource)
            finalizeDirectoryReadiness(migrationDataSource)
        }
    }

    private fun migrateBusinessMetadata(migrationDataSource: DataSource) {
        withBusinessLock(migrationDataSource) { owner ->
            verifyBusinessSchemaPreconditions(owner)
            val businessFlyway = businessFlyway(migrationDataSource)
            val pending = businessFlyway.info().pending()
            if (pending.isNotEmpty()) {
                holdDirectoryForBusinessEnablement(owner)
            }
            if (pending.any { it.version?.version == SHARED_DIRECTORY_BUSINESS_VERSION }) {
                // r3 D1: V2 first, then one committed privileged pass classifies the staged credentials of BOTH sides
                // before V3 gives any legacy link a binding. Its dispositions survive a V3 that stops.
                businessFlyway(migrationDataSource, BEFORE_SHARED_DIRECTORY_VERSION).migrate()
                runDirectoryReconciliation(owner)
            }
            if (pending.any { it.version?.version == TENANT_ASSIGNMENT_BUSINESS_VERSION }) {
                // Apply the repeatable barrier on a compatible schema first. A failed or interrupted V5 must not leave
                // an upgraded schema a pre-V5 Business reader can open.
                businessFlyway(migrationDataSource, BEFORE_TENANT_ASSIGNMENT_VERSION).migrate()
            }
            if (pending.any { it.version?.version == ASSIGNMENT_RESTORE_BUSINESS_VERSION }) {
                businessFlyway(migrationDataSource, TENANT_ASSIGNMENT_BUSINESS_VERSION).migrate()
            }
            businessFlyway.migrate()
            refuseIfAny(problemsSeenBy(owner))
            verifyBusinessPostMigration(owner)
            reconcileReenableIfDisabled()
            runDirectoryReconciliation(owner)
        }
    }

    private fun businessFlyway(
        migrationDataSource: DataSource,
        target: String? = null,
    ): Flyway {
        val configuration =
            Flyway
                .configure()
                .dataSource(migrationDataSource)
                .locations(BUSINESS_MIGRATION_LOCATION)
                .schemas(BUSINESS_SCHEMA)
                .defaultSchema(BUSINESS_SCHEMA)
                .createSchemas(true)
                .table(FLYWAY_HISTORY_TABLE)
                .placeholders(mapOf("runtimeRole" to runtimeLogin))
                .cleanDisabled(true)
        return (if (target == null) configuration else configuration.target(target)).load()
    }

    private fun finalizeDirectoryReadiness(migrationDataSource: DataSource) {
        withBusinessLock(migrationDataSource) { owner ->
            runDirectoryReconciliation(owner)
        }
    }

    private fun holdDirectoryForBusinessEnablement(owner: Connection) {
        if (owner.rows(DIRECTORY_READINESS_EXISTS).single() != "true") return
        inTransaction(owner) { conn ->
            conn.prepareStatement(HOLD_DIRECTORY_FOR_BUSINESS_ENABLEMENT).use { it.executeUpdate() }
        }
    }

    private fun runDirectoryReconciliation(owner: Connection) {
        if (owner.rows(DIRECTORY_READINESS_EXISTS).single() != "true") return
        val sql = loadReconciliationSql()
        inTransaction(owner) { conn ->
            conn.createStatement().use { stmt -> stmt.execute(sql) }
        }
    }

    private fun loadReconciliationSql(): String =
        requireNotNull(MetadataLoginGuard::class.java.classLoader.getResourceAsStream(DIRECTORY_RECONCILE_SQL)) {
            "Missing privileged directory reconciliation resource: $DIRECTORY_RECONCILE_SQL"
        }.bufferedReader().use { it.readText() }

    private fun reconcileDisabledBusinessMetadata(migrationDataSource: DataSource) {
        val installed =
            migrationDataSource.connection.use { conn ->
                conn.rows(BUSINESS_INSTALLATION_EXISTS).single() == "true"
            }
        if (!installed) return
        withBusinessLock(migrationDataSource) { _ ->
            applicationPool.connection.use { runtime ->
                val state = runtime.rows(BUSINESS_SERVICE_STATE).singleOrNull()
                if (state == "ENABLED") {
                    markBusinessDisabledWhenDrained(runtime)
                }
            }
        }
    }

    /**
     * Counts the unsettled work and marks the service disabled in one transaction that holds the installation row. An
     * admission holds that row in share mode until it commits, so none can slip in between the count and the mark.
     */
    private fun markBusinessDisabledWhenDrained(runtime: Connection) {
        inTransaction(runtime) { conn ->
            conn.rows(LOCK_BUSINESS_INSTALLATION)
            val unsettled = conn.rows(UNSETTLED_BUSINESS_WORK).single().toLong()
            check(unsettled == 0L) {
                "Refusing to disable Business metadata (datapipelines.business.enabled=false): " +
                    "$unsettled unsettled Business write admissions, transitions, or pending command receipts exist."
            }
            val updated = conn.prepareStatement(MARK_BUSINESS_DISABLED).use { it.executeUpdate() }
            if (updated == 1) {
                appendLifecycleAudit(conn, "business.disabled", """{"reason":"disabled_startup"}""")
            }
        }
    }

    private fun reconcileReenableIfDisabled() {
        applicationPool.connection.use { runtime ->
            if (runtime.rows(BUSINESS_SERVICE_STATE).singleOrNull() != "DISABLED") return
            inTransaction(runtime) { conn ->
                val updated = conn.prepareStatement(REENABLE_BUSINESS).use { it.executeUpdate() }
                if (updated == 1) {
                    conn.prepareStatement(REVOKE_ACTIVE_SESSIONS_ON_REENABLE).use { it.executeUpdate() }
                    conn.prepareStatement(QUARANTINE_PENDING_LINKS_ON_REENABLE).use { it.executeUpdate() }
                    conn.prepareStatement(QUARANTINE_PENDING_BINDINGS_ON_REENABLE).use { it.executeUpdate() }
                    appendLifecycleAudit(conn, "business.reenabled", """{"reason":"reenabled_startup"}""")
                }
            }
        }
    }

    private fun inTransaction(
        conn: Connection,
        block: (Connection) -> Unit,
    ) {
        val originalAutoCommit = conn.autoCommit
        conn.autoCommit = false
        var committed = false
        try {
            block(conn)
            conn.commit()
            committed = true
        } finally {
            if (!committed) runCatching { conn.rollback() }
            conn.autoCommit = originalAutoCommit
        }
    }

    private fun verifyBusinessSchemaPreconditions(owner: Connection) {
        val schemaExists = owner.rows(BUSINESS_SCHEMA_EXISTS).single() == "true"
        if (!schemaExists) return
        val historyExists = owner.rows(BUSINESS_HISTORY_EXISTS).single() == "true"
        val issues =
            buildList {
                if (!historyExists) {
                    val objectCount = owner.rows(BUSINESS_SCHEMA_OBJECT_COUNT).single().toLong()
                    if (objectCount > 0L) {
                        add(
                            "schema business_auth already exists with $objectCount unmanaged object(s) and no " +
                                "business_auth.flyway_schema_history",
                        )
                    }
                } else {
                    val failedCount = owner.rows(BUSINESS_HISTORY_FAILED_COUNT).single().toLong()
                    if (failedCount > 0L) {
                        add("business_auth.flyway_schema_history records $failedCount failed migration(s)")
                    }
                }
            }
        check(issues.isEmpty()) { "Business metadata pre-check refused startup: ${issues.joinToString("; ")}" }
    }

    private fun verifyBusinessPostMigration(owner: Connection) {
        val seedIssues =
            buildList {
                if (owner.rows(VERIFY_INSTALLATION_SEED).single() != "1") add("missing business_auth.installation singleton")
                if (owner.rows(VERIFY_DEFAULT_TENANT_SEED).single() != "1") add("missing built-in default tenant")
                if (owner.rows(VERIFY_ADMIN_ROLE_SEED).single() != "1") add("missing built-in business.admin v1 role")
            }
        check(seedIssues.isEmpty()) { "Business metadata seed verification failed: ${seedIssues.joinToString("; ")}" }
        check(owner.rows(VERIFY_TENANT_ASSIGNMENT_CARDINALITY).single() == "true") {
            "Business metadata tenant assignment verification refused startup"
        }
        check(owner.rows(VERIFY_ASSIGNMENT_RESTORE_INVENTORY).single() == "true") {
            "Business metadata assignment restore verification refused startup"
        }
        applicationPool.connection.use { runtime ->
            check(runtime.rows(BUSINESS_SERVICE_STATE).size == 1) {
                "Runtime login cannot read business_auth.installation after Business migration"
            }
            verifyRuntimeCannotReadBusinessHistory(runtime)
        }
    }

    private fun verifyRuntimeCannotReadBusinessHistory(runtime: Connection) {
        val denied =
            try {
                runtime.rows(PROBE_BUSINESS_HISTORY)
                false
            } catch (ex: SQLException) {
                ex.sqlState == INSUFFICIENT_PRIVILEGE
            }
        check(denied) {
            "Runtime login must be refused SELECT on business_auth.flyway_schema_history (SQLSTATE 42501)"
        }
    }

    private fun appendLifecycleAudit(
        conn: Connection,
        eventType: String,
        detailsJson: String,
    ) {
        conn.prepareStatement(INSERT_LIFECYCLE_AUDIT).use { stmt ->
            stmt.setObject(PARAM_AUDIT_ID, UUID.randomUUID())
            stmt.setObject(PARAM_AUDIT_CORRELATION_ID, UUID.randomUUID())
            stmt.setString(PARAM_AUDIT_EVENT_TYPE, eventType)
            stmt.setString(PARAM_AUDIT_DETAILS, detailsJson)
            stmt.executeUpdate()
        }
    }

    private fun <T> withBusinessLock(
        migrationDataSource: DataSource,
        block: (Connection) -> T,
    ): T =
        migrationDataSource.connection.use { owner ->
            owner.prepareStatement(ACQUIRE_BUSINESS_LOCK).use { it.executeQuery().close() }
            try {
                block(owner)
            } finally {
                runCatching {
                    owner.prepareStatement(RELEASE_BUSINESS_LOCK).use { it.executeQuery().close() }
                }
            }
        }

    private fun problemsSeenBy(owner: Connection): List<String> {
        val login = owner.rows(LOGIN_STATE, runtimeLogin)
        if (login.isEmpty()) return listOf("the runtime login does not exist in the database")
        return buildList {
            if (login.single() == NO_LOGIN) add("the runtime role may not log in")
            if (login.single() == ELEVATED) {
                add("the runtime login is a superuser, or may create databases or roles, replicate or bypass row security")
            }
            named("the runtime login is a member of", owner.rows(ELEVATED_MEMBERSHIPS, runtimeLogin, runtimeLogin))
            named("the runtime login owns, itself or through a role it is a member of,", owner.rows(OWNED, runtimeLogin, runtimeLogin))
            named("the runtime login holds", owner.rows(ELEVATED_GRANTS, runtimeLogin, runtimeLogin))
            named(
                "the migration login's default privileges name a role the runtime login is a member of " +
                    "(revoke the default privilege or the membership)",
                owner.rows(HELD_DEFAULT_PRIVILEGES, runtimeLogin, runtimeLogin),
            )
            named("the migration login does not own", owner.rows(NOT_OWNED_BY_MIGRATION_LOGIN))
        }
    }

    private fun poolLoginProblem(connection: Connection): List<String> =
        if (connection.rows(SESSION_LOGIN).single() == runtimeLogin) {
            emptyList()
        } else {
            listOf("the application pool signs in as a login other than spring.datasource.username")
        }

    private fun MutableList<String>.named(
        what: String,
        found: List<String>,
    ) {
        if (found.isEmpty()) return
        val rest = found.size - MAX_NAMED
        add("$what: ${found.take(MAX_NAMED).joinToString(", ")}${if (rest > 0) " and $rest more" else ""}")
    }

    private fun refuseIfAny(problems: List<String>) {
        if (problems.isEmpty()) return
        val message =
            problems.joinToString(
                prefix = "Metadata database logins refused before any migration ran (metadata-db.md §7.9):\n  - ",
                separator = "\n  - ",
                postfix = "\nRun the role provisioning step (deployment.md §4.1.1) as a database administrator, then start again.",
            )
        log.error(message)
        throw IllegalStateException(message)
    }

    private fun Connection.rows(
        sql: String,
        vararg parameters: String,
    ): List<String> =
        prepareStatement(sql).use { statement ->
            parameters.forEachIndexed { index, value -> statement.setString(index + 1, value) }
            statement.executeQuery().use { rows -> generateSequence { if (rows.next()) rows.getString(1) else null }.toList() }
        }

    companion object {
        /** A bound on the message; an installation that was never provisioned fails on every table it has. */
        private const val MAX_NAMED = 5
        private const val BUSINESS_SCHEMA = "business_auth"
        private const val BUSINESS_MIGRATION_LOCATION = "classpath:db/business-auth"
        private const val VERIFY_TENANT_ASSIGNMENT_CARDINALITY = """
            SELECT (NOT EXISTS (
                SELECT 1 FROM business_auth.assignment_hold_members h
                LEFT JOIN business_auth.assignments a
                  ON a.hold_assignment_id = h.assignment_id AND a.principal_id = h.principal_id AND a.tenant_id = h.tenant_id
                WHERE a.id IS NULL OR (a.status <> 'ACTIVE' AND h.phase = 'active')
            ) AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignments a
                WHERE a.hold_assignment_id IS NOT NULL
                  AND (SELECT count(*) FROM business_auth.assignment_hold_members h
                        WHERE h.assignment_id = a.id AND h.principal_id = a.principal_id AND h.tenant_id = a.tenant_id)
                    <> CASE WHEN a.status = 'ACTIVE' THEN 2 ELSE 1 END
            ) AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignments a
                JOIN business_auth.assignments b
                  ON a.principal_id = b.principal_id AND a.tenant_id = b.tenant_id AND a.id < b.id
                WHERE a.principal_kind = 'human' AND a.scope = 'tenant' AND a.status = 'ACTIVE' AND a.hold_assignment_id IS NULL
                  AND b.principal_kind = 'human' AND b.scope = 'tenant' AND b.status = 'ACTIVE' AND b.hold_assignment_id IS NULL
                  AND tstzrange(a.valid_from, a.valid_until, '[)') && tstzrange(b.valid_from, b.valid_until, '[)')
            ) AND 2 = (
                SELECT count(*) FROM pg_catalog.pg_constraint c
                JOIN pg_catalog.pg_index ix ON ix.indexrelid = c.conindid
                WHERE c.conrelid = 'business_auth.assignments'::regclass AND c.contype = 'x'
                  AND c.convalidated AND ix.indisvalid
                  AND c.conname IN ('ex_business_assignments_tenant_hold', 'ex_business_assignments_tenant_interval')
            ))::text
        """
        private const val DIRECTORY_RECONCILE_SQL = "db/reconciliation/V78__shared_login_directory_reconcile.sql"
        private const val SHARED_DIRECTORY_BUSINESS_VERSION = "3"
        private const val BEFORE_SHARED_DIRECTORY_VERSION = "2"
        private const val TENANT_ASSIGNMENT_BUSINESS_VERSION = "5"
        private const val BEFORE_TENANT_ASSIGNMENT_VERSION = "4"
        private const val ASSIGNMENT_RESTORE_BUSINESS_VERSION = "6"
        private const val VERIFY_ASSIGNMENT_RESTORE_INVENTORY = """
            SELECT (NOT EXISTS (
                SELECT 1 FROM business_auth.command_receipts r CROSS JOIN business_auth.installation i
                LEFT JOIN business_auth.assignment_restore_boundaries b ON b.installation_id = i.installation_id AND b.receipt_id = r.id
                WHERE r.state = 'APPLIED' AND r.command_kind = 'installation.restore_quarantine' AND b.receipt_id IS NULL
            ) AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignment_births b JOIN business_auth.assignments a ON a.id = b.assignment_id
                JOIN business_auth.command_receipts r ON r.id = b.receipt_id CROSS JOIN business_auth.installation i
                WHERE b.installation_id <> i.installation_id OR b.authorization_revision > i.authorization_revision
                    OR r.state <> 'APPLIED' OR r.command_kind <> 'assignment.grant' OR r.result_revision <> b.authorization_revision
                    OR r.result_ref IS DISTINCT FROM 'assignment:' || a.id::text
                    OR a.principal_kind <> 'human' OR a.scope <> 'tenant' OR r.tenant_id IS DISTINCT FROM a.tenant_id
            ) AND NOT EXISTS (
                SELECT 1 FROM business_auth.assignment_hold_recovery w CROSS JOIN business_auth.installation i
                WHERE w.installation_id <> i.installation_id OR (w.audit_id IS NULL AND NOT EXISTS (
                    SELECT 1 FROM business_auth.assignment_hold_members h
                    WHERE h.principal_id = w.principal_id AND h.tenant_id = w.tenant_id
                ))
            ))::text
        """
        private const val FLYWAY_HISTORY_TABLE = "flyway_schema_history"
        private const val INSUFFICIENT_PRIVILEGE = "42501"
        private const val BUSINESS_LOCK_KEY = 7094709172264980595L
        private const val PARAM_AUDIT_ID = 1
        private const val PARAM_AUDIT_CORRELATION_ID = 2
        private const val PARAM_AUDIT_EVENT_TYPE = 3
        private const val PARAM_AUDIT_DETAILS = 4

        private const val NO_LOGIN = "no-login"
        private const val ELEVATED = "elevated"

        private const val SESSION_LOGIN = "SELECT session_user::text"
        private const val ACQUIRE_BUSINESS_LOCK = "SELECT pg_catalog.pg_advisory_lock($BUSINESS_LOCK_KEY)"
        private const val RELEASE_BUSINESS_LOCK = "SELECT pg_catalog.pg_advisory_unlock($BUSINESS_LOCK_KEY)"

        private const val BUSINESS_SCHEMA_EXISTS =
            "SELECT EXISTS(SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = '$BUSINESS_SCHEMA')::text"
        private const val BUSINESS_HISTORY_EXISTS =
            "SELECT (pg_catalog.to_regclass('$BUSINESS_SCHEMA.$FLYWAY_HISTORY_TABLE') IS NOT NULL)::text"
        private const val BUSINESS_INSTALLATION_EXISTS =
            "SELECT (pg_catalog.to_regclass('$BUSINESS_SCHEMA.installation') IS NOT NULL)::text"
        private const val DIRECTORY_READINESS_EXISTS =
            "SELECT (pg_catalog.to_regclass('public.auth_directory_readiness') IS NOT NULL)::text"

        // #1337 r17 X1: `v78_staged` has one writer, V78. This hold keeps it, so the first pass is still recognised as one
        // on a Business-enabled upgrade; it sets the phase, the reason and the revision only.
        private const val HOLD_DIRECTORY_FOR_BUSINESS_ENABLEMENT =
            """
            UPDATE public.auth_directory_readiness
               SET phase = 'HELD',
                   checkpoint = CASE
                       WHEN checkpoint = 'v78_staged' THEN checkpoint
                       ELSE 'business_enablement_in_progress'
                   END,
                   hold_reason = CASE
                       WHEN business_inventory_missing THEN 'missing_prior_business_inventory'
                       ELSE 'business_enablement_reconciliation'
                   END,
                   revision = revision + 1,
                   updated_at = NOW()
             WHERE singleton_key = 1
            """
        private const val BUSINESS_SCHEMA_OBJECT_COUNT =
            """
            SELECT (
                (SELECT count(*) FROM pg_catalog.pg_class c
                   JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                  WHERE n.nspname = '$BUSINESS_SCHEMA')
                + (SELECT count(*) FROM pg_catalog.pg_proc p
                     JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                    WHERE n.nspname = '$BUSINESS_SCHEMA')
            )::text
            """
        private const val BUSINESS_HISTORY_FAILED_COUNT =
            "SELECT count(*)::text FROM $BUSINESS_SCHEMA.$FLYWAY_HISTORY_TABLE WHERE NOT success"
        private const val VERIFY_INSTALLATION_SEED =
            "SELECT count(*)::text FROM $BUSINESS_SCHEMA.installation WHERE singleton_key = 1"
        private const val VERIFY_DEFAULT_TENANT_SEED =
            """
            SELECT count(*)::text FROM $BUSINESS_SCHEMA.tenants
             WHERE id = '00000000-0000-4000-8000-00000000b001'::uuid AND is_default AND status = 'ACTIVE'
            """
        private const val VERIFY_ADMIN_ROLE_SEED =
            """
            SELECT count(*)::text FROM $BUSINESS_SCHEMA.standard_role_versions
             WHERE role_id = '00000000-0000-4000-8000-00000000b100'::uuid
               AND version = 1 AND status = 'RELEASED'
            """
        private const val BUSINESS_SERVICE_STATE =
            "SELECT service_state FROM $BUSINESS_SCHEMA.installation WHERE singleton_key = 1"
        private const val LOCK_BUSINESS_INSTALLATION =
            "SELECT service_state FROM $BUSINESS_SCHEMA.installation WHERE singleton_key = 1 FOR UPDATE"
        private const val PROBE_BUSINESS_HISTORY =
            "SELECT '1' FROM $BUSINESS_SCHEMA.$FLYWAY_HISTORY_TABLE LIMIT 1"
        private const val UNSETTLED_BUSINESS_WORK =
            """
            SELECT (
                (SELECT count(*) FROM public.write_admissions
                  WHERE state = 'admitted' AND scope IN ('business', 'tenant'))
                + (SELECT count(*) FROM public.write_transitions
                    WHERE state = 'pending' AND (namespace = 'business' OR scope IN ('business', 'tenant')))
                + (SELECT count(*) FROM $BUSINESS_SCHEMA.command_receipts
                    WHERE state = 'PENDING')
            )::text
            """
        private const val MARK_BUSINESS_DISABLED =
            """
            UPDATE $BUSINESS_SCHEMA.installation
               SET service_state = 'DISABLED',
                   updated_at = clock_timestamp()
             WHERE singleton_key = 1 AND service_state = 'ENABLED'
            """
        private const val REENABLE_BUSINESS =
            """
            UPDATE $BUSINESS_SCHEMA.installation
               SET service_state = 'ENABLED',
                   restore_epoch = restore_epoch + 1,
                   authorization_revision = authorization_revision + 1,
                   updated_at = clock_timestamp()
             WHERE singleton_key = 1 AND service_state = 'DISABLED'
            """
        private const val REVOKE_ACTIVE_SESSIONS_ON_REENABLE =
            """
            WITH ended AS (
                UPDATE $BUSINESS_SCHEMA.sessions
                   SET state = 'REVOKED',
                       session_revision = session_revision + 1,
                       updated_at = clock_timestamp(),
                       ended_at = CASE WHEN protocol THEN clock_timestamp() ELSE ended_at END
                 WHERE state IN ('UNBOUND', 'NO_ACCESS', 'CHOOSING', 'ACTIVE', 'ACTING', 'PENDING_TRANSITION')
                RETURNING sid
            ),
            closed_openings AS (
                UPDATE $BUSINESS_SCHEMA.opening_grants
                   SET state = 'CLOSED', consumed_at = clock_timestamp()
                 WHERE state = 'ISSUED'
            ),
            closed_bearers AS (
                UPDATE $BUSINESS_SCHEMA.session_bearers
                   SET state = 'CLOSED', closed_at = clock_timestamp()
                 WHERE state = 'LIVE'
            ),
            closed_proofs AS (
                UPDATE $BUSINESS_SCHEMA.page_proofs
                   SET state = 'CLOSED', closed_at = clock_timestamp()
                 WHERE state = 'LIVE'
            ),
            closed_families AS (
                UPDATE $BUSINESS_SCHEMA.oauth_families
                   SET state = 'CLOSED', closed_at = clock_timestamp(), close_cause = 'session_closed',
                       revision = revision + 1
                 WHERE state = 'OPEN' AND session_id IS NOT NULL
            )
            UPDATE $BUSINESS_SCHEMA.oauth_grants
               SET state = 'REVOKED', revoked_at = clock_timestamp(), revision = revision + 1
             WHERE state = 'ACTIVE' AND session_id IS NOT NULL
            """
        private const val QUARANTINE_PENDING_LINKS_ON_REENABLE =
            """
            UPDATE $BUSINESS_SCHEMA.identity_links
               SET status = 'QUARANTINED',
                   updated_at = clock_timestamp()
             WHERE status = 'PENDING'
            """
        private const val QUARANTINE_PENDING_BINDINGS_ON_REENABLE =
            """
            UPDATE public.auth_identity_bindings
               SET state = 'QUARANTINED',
                   revision = revision + 1,
                   updated_at = clock_timestamp()
             WHERE side = 'business'
               AND state = 'PENDING'
            """
        private const val INSERT_LIFECYCLE_AUDIT =
            """
            INSERT INTO $BUSINESS_SCHEMA.audit_events
                (id, correlation_id, action, scope, outcome, reason_code, details_json)
            VALUES (?, ?, ?, 'installation', 'ALLOWED', 'lifecycle', ?::jsonb)
            """

        private const val LOGIN_STATE =
            """
            SELECT CASE WHEN NOT rolcanlogin THEN '$NO_LOGIN'
                        WHEN rolsuper OR rolcreatedb OR rolcreaterole OR rolbypassrls OR rolreplication THEN '$ELEVATED'
                        ELSE 'plain' END
              FROM pg_catalog.pg_roles WHERE rolname = ?
            """

        /** Every role the runtime login is in, however deep — a NOINHERIT one too, since `SET ROLE` reaches it. */
        private const val HELD =
            """
            WITH RECURSIVE held(oid, admin) AS (
                SELECT m.roleid, m.admin_option
                  FROM pg_catalog.pg_auth_members m JOIN pg_catalog.pg_roles r ON r.oid = m.member
                 WHERE r.rolname = ?
                UNION
                SELECT m.roleid, m.admin_option FROM pg_catalog.pg_auth_members m JOIN held h ON h.oid = m.member
            ),
            identity(oid) AS (
                SELECT oid FROM held
                UNION
                SELECT oid FROM pg_catalog.pg_roles WHERE rolname = ?
            )
            """

        /** A membership that could become an administrator, a predefined role's power, or the owner itself. */
        private const val ELEVATED_MEMBERSHIPS =
            """
            $HELD
            SELECT DISTINCT r.rolname::text
              FROM held h JOIN pg_catalog.pg_roles r ON r.oid = h.oid
             WHERE h.admin OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolbypassrls OR r.rolreplication
                OR r.rolname LIKE 'pg\_%' OR r.rolname = current_user
             ORDER BY 1
            """

        /** `pg_shdepend` records every owner of every kind of object, so a kind this list forgot cannot hide one. */
        private const val OWNED =
            """
            $HELD
            SELECT DISTINCT pg_catalog.pg_describe_object(d.classid, d.objid, d.objsubid)
              FROM pg_catalog.pg_shdepend d
             WHERE d.deptype = 'o' AND d.refclassid = 'pg_catalog.pg_authid'::regclass
               AND d.refobjid IN (SELECT oid FROM identity)
               AND (d.dbid = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database())
                    OR (d.classid = 'pg_catalog.pg_database'::regclass
                        AND d.objid = (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database())))
             ORDER BY 1
            """

        /** Grants made to the runtime login or a role it holds. What PUBLIC holds is the migrations' to remove. */
        private const val ELEVATED_GRANTS =
            """
            $HELD,
            grants(target, grantee, privilege, grantable) AS (
                SELECT 'the database', a.grantee, a.privilege_type, a.is_grantable
                  FROM pg_catalog.pg_database d, pg_catalog.aclexplode(d.datacl) a WHERE d.datname = current_database()
                UNION ALL
                SELECT 'schema ' || n.nspname, a.grantee, a.privilege_type, a.is_grantable
                  FROM pg_catalog.pg_namespace n, pg_catalog.aclexplode(n.nspacl) a
                 WHERE n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA')
                UNION ALL
                SELECT CASE
                           WHEN n.nspname = '$BUSINESS_SCHEMA' AND c.relname = '$FLYWAY_HISTORY_TABLE'
                               THEN 'the $BUSINESS_SCHEMA migration history'
                           WHEN c.relname = '$FLYWAY_HISTORY_TABLE'
                               THEN 'the migration history'
                           WHEN n.nspname = '$BUSINESS_SCHEMA'
                               THEN 'table $BUSINESS_SCHEMA.' || c.relname
                           ELSE 'table ' || c.relname
                       END,
                       a.grantee, a.privilege_type, a.is_grantable
                  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace,
                       pg_catalog.aclexplode(c.relacl) a
                 WHERE n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA')
            )
            SELECT DISTINCT privilege || ' on ' || target
              FROM grants
             WHERE grantee IN (SELECT oid FROM identity)
               AND (grantable OR privilege IN ('CREATE', 'TEMPORARY', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN')
                    OR (target = 'the migration history' AND privilege IN ('INSERT', 'UPDATE', 'DELETE'))
                    OR (target = 'the $BUSINESS_SCHEMA migration history'
                        AND privilege IN ('SELECT', 'INSERT', 'UPDATE', 'DELETE')))
             ORDER BY 1
            """

        /**
         * Default privileges of the migration login that name a role the runtime login is in (at any depth, including
         * `NOINHERIT` memberships), globally or in any application schema (`public`, `customer_auth`, `business_auth`),
         * for any object kind and any privilege. Entries for `PUBLIC` and the runtime login itself are excluded here:
         * V70 and Business V1 clear those on migration.
         */
        private const val HELD_DEFAULT_PRIVILEGES =
            """
            $HELD
            SELECT DISTINCT pg_catalog.pg_get_userbyid(a.grantee) || ' on ' ||
                   CASE d.defaclobjtype WHEN 'r' THEN 'tables' WHEN 'S' THEN 'sequences' WHEN 'f' THEN 'routines'
                                        WHEN 'T' THEN 'types' WHEN 'n' THEN 'schemas'
                                        ELSE d.defaclobjtype::text END ||
                   CASE WHEN d.defaclnamespace = 0 THEN ' in every schema' ELSE ' in schema ' || n.nspname END
              FROM pg_catalog.pg_default_acl d LEFT JOIN pg_catalog.pg_namespace n ON n.oid = d.defaclnamespace,
                   pg_catalog.aclexplode(d.defaclacl) a
             WHERE d.defaclrole = (SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user)
               AND (d.defaclnamespace = 0 OR n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA'))
               AND a.grantee IN (SELECT oid FROM held)
             ORDER BY 1
            """

        /**
         * What the migrations will have to grant on, and cannot: a `GRANT` by a login that is not the owner is a
         * WARNING to PostgreSQL, not an error, so an unprovisioned installation would otherwise migrate "successfully".
         */
        private const val NOT_OWNED_BY_MIGRATION_LOGIN =
            """
            SELECT what FROM (
                SELECT 'the database' AS what, d.datdba AS owner
                  FROM pg_catalog.pg_database d WHERE d.datname = current_database()
                UNION ALL
                SELECT 'schema ' || n.nspname, n.nspowner
                  FROM pg_catalog.pg_namespace n WHERE n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA')
                UNION ALL
                SELECT CASE WHEN n.nspname = '$BUSINESS_SCHEMA'
                            THEN 'relation $BUSINESS_SCHEMA.' || c.relname
                            ELSE 'relation ' || c.relname END,
                       c.relowner
                  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA')
                   AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
                   AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                                    WHERE e.classid = 'pg_catalog.pg_class'::regclass AND e.objid = c.oid AND e.deptype = 'e')
                UNION ALL
                SELECT CASE WHEN n.nspname = '$BUSINESS_SCHEMA'
                            THEN 'routine $BUSINESS_SCHEMA.' || p.proname
                            ELSE 'routine ' || p.proname END,
                       p.proowner
                  FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname IN ('public', 'customer_auth', '$BUSINESS_SCHEMA')
                   AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                                    WHERE e.classid = 'pg_catalog.pg_proc'::regclass AND e.objid = p.oid AND e.deptype = 'e')
            ) needed
             WHERE NOT pg_catalog.pg_has_role(current_user, owner, 'USAGE')
             ORDER BY 1
            """
    }
}
