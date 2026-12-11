package co.datapipelines.config

import org.flywaydb.core.Flyway
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy
import java.sql.Connection
import javax.sql.DataSource

/**
 * The metadata privilege split (#1236, metadata-db.md §7.9), checked against the DATABASE before Flyway runs.
 *
 * The application owns nothing: it signs in as a runtime login that may read and write rows and no more, while the
 * schema belongs to the migration login Flyway signs in as. Were the runtime login able to become the owner, every
 * grant the migrations make would be decoration, so an installation where it can is refused here — before the first
 * migration, and before any grant changes.
 *
 * Everything is asked over the MIGRATION connection, whose view of the catalog is the one the migrations will act on.
 * One question goes to the application's own pool: who it really signs in as, since a URL argument can say otherwise.
 *
 * Also refuses any default-privilege entry of the migration login (globally or in `public` or `customer_auth`, for any
 * object kind or privilege) that names a role the runtime login is a member of at any depth — V70 clears defaults for
 * `PUBLIC` and the runtime login only, so an entry for a held role would grant on future tables, sequences or routines.
 */
internal class MetadataLoginGuard(
    private val runtimeLogin: String,
    private val applicationPool: DataSource,
) : FlywayMigrationStrategy {
    private val log = LoggerFactory.getLogger(MetadataLoginGuard::class.java)

    override fun migrate(flyway: Flyway) {
        val problems = requireNotNull(flyway.configuration.dataSource).connection.use { problemsSeenBy(it) }
        refuseIfAny(problems)
        // Asked second: a pool refused by a database that already refused its login would only bury the reason.
        refuseIfAny(applicationPool.connection.use(::poolLoginProblem))
        flyway.migrate()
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

        private const val NO_LOGIN = "no-login"
        private const val ELEVATED = "elevated"

        private const val SESSION_LOGIN = "SELECT session_user::text"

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
                 WHERE n.nspname IN ('public', 'customer_auth')
                UNION ALL
                SELECT CASE c.relname WHEN 'flyway_schema_history' THEN 'the migration history' ELSE 'table ' || c.relname END,
                       a.grantee, a.privilege_type, a.is_grantable
                  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace,
                       pg_catalog.aclexplode(c.relacl) a
                 WHERE n.nspname IN ('public', 'customer_auth')
            )
            SELECT DISTINCT privilege || ' on ' || target
              FROM grants
             WHERE grantee IN (SELECT oid FROM identity)
               AND (grantable OR privilege IN ('CREATE', 'TEMPORARY', 'TRUNCATE', 'REFERENCES', 'TRIGGER', 'MAINTAIN')
                    OR (target = 'the migration history' AND privilege IN ('INSERT', 'UPDATE', 'DELETE')))
             ORDER BY 1
            """

        /**
         * Default privileges of the migration login that name a role the runtime login is in (at any depth, including
         * `NOINHERIT` memberships), globally or in either application schema, for any object kind and any privilege.
         * Entries for `PUBLIC` and the runtime login itself are excluded here: V70 clears those on upgrade.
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
               AND (d.defaclnamespace = 0 OR n.nspname IN ('public', 'customer_auth'))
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
                  FROM pg_catalog.pg_namespace n WHERE n.nspname IN ('public', 'customer_auth')
                UNION ALL
                SELECT 'relation ' || c.relname, c.relowner
                  FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname IN ('public', 'customer_auth') AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
                   AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                                    WHERE e.classid = 'pg_catalog.pg_class'::regclass AND e.objid = c.oid AND e.deptype = 'e')
                UNION ALL
                SELECT 'routine ' || p.proname, p.proowner
                  FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname IN ('public', 'customer_auth')
                   AND NOT EXISTS (SELECT 1 FROM pg_catalog.pg_depend e
                                    WHERE e.classid = 'pg_catalog.pg_proc'::regclass AND e.objid = p.oid AND e.deptype = 'e')
            ) needed
             WHERE NOT pg_catalog.pg_has_role(current_user, owner, 'USAGE')
             ORDER BY 1
            """
    }
}
