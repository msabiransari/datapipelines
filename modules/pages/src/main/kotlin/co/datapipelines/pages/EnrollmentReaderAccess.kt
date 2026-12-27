package co.datapipelines.pages

import java.sql.Connection
import java.sql.ResultSet

/** V83 reader admission runs inside the metadata snapshot, before any retained or staged body is inspected. */
object EnrollmentReaderAccess {
    fun verify(
        connection: Connection,
        expectedUser: String,
    ) {
        require(expectedUser.isNotBlank())
        check(!connection.autoCommit && connection.isReadOnly)
        check(connection.transactionIsolation == Connection.TRANSACTION_REPEATABLE_READ)
        connection.prepareStatement(IDENTITY).use { statement ->
            statement.setString(1, expectedUser)
            statement.executeQuery().use { rows -> check(rows.next() && rows.getBoolean(1)) }
        }
        connection.createStatement().use { query ->
            query.executeQuery(INVENTORY).use { rows -> check(readableRelations(rows) == READ_SET) }
        }
    }

    private fun readableRelations(rows: ResultSet): Set<String> =
        buildSet {
            while (rows.next()) {
                check(rows.getBoolean("permitted"))
                if (rows.getBoolean("readable")) add(rows.getString("relation"))
            }
        }

    private val READ_SET = setOf("pages", "shapes", "page_versions", "shape_versions", "promotion_staged_version")

    private val IDENTITY =
        """
        SELECT session_user::text = ? AND current_user = session_user AND r.rolcanlogin
           AND NOT (r.rolsuper OR r.rolcreatedb OR r.rolcreaterole OR r.rolreplication OR r.rolbypassrls)
           AND NOT pg_catalog.pg_is_in_recovery()
           AND pg_catalog.current_setting('transaction_read_only') = 'on'
           AND pg_catalog.current_setting('transaction_isolation') = 'repeatable read'
           AND NOT pg_catalog.has_database_privilege(current_database(), 'CREATE,TEMP')
           AND NOT pg_catalog.has_database_privilege(current_database(), 'CONNECT WITH GRANT OPTION')
           AND pg_catalog.has_schema_privilege('public', 'USAGE')
           AND NOT pg_catalog.has_schema_privilege('public', 'USAGE WITH GRANT OPTION')
           AND NOT EXISTS (SELECT FROM pg_catalog.pg_auth_members WHERE member = r.oid)
           AND NOT EXISTS (
               SELECT FROM pg_catalog.pg_shdepend d
               WHERE d.refclassid = 'pg_catalog.pg_authid'::regclass AND d.refobjid = r.oid AND d.deptype = 'o'
           )
           AND NOT EXISTS (
               SELECT FROM pg_catalog.pg_namespace n WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema'
                 AND (pg_catalog.has_schema_privilege(n.oid, 'CREATE') OR
                      (n.nspname <> 'public' AND pg_catalog.has_schema_privilege(n.oid, 'USAGE')))
           )
           AND NOT EXISTS (
               SELECT FROM pg_catalog.pg_proc p JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
               WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema' AND pg_catalog.has_function_privilege(p.oid, 'EXECUTE')
           )
           AND NOT EXISTS (
               SELECT FROM pg_catalog.pg_default_acl d CROSS JOIN LATERAL pg_catalog.aclexplode(d.defaclacl) a
               WHERE a.grantee IN (0, r.oid)
           )
        FROM pg_catalog.pg_roles r WHERE r.rolname = session_user
        """.trimIndent()

    private val INVENTORY =
        """
        SELECT c.relname AS relation,
               CASE WHEN c.relkind = 'S' THEN false
                 ELSE n.nspname = 'public' AND c.relkind = 'r' AND NOT c.relrowsecurity
                    AND pg_catalog.has_table_privilege(c.oid, 'SELECT')
               END AS readable,
               CASE WHEN c.relkind = 'S' THEN NOT pg_catalog.has_sequence_privilege(c.oid, 'SELECT,USAGE,UPDATE')
                 ELSE NOT pg_catalog.has_table_privilege(c.oid, 'INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,SELECT WITH GRANT OPTION')
                    AND NOT pg_catalog.has_any_column_privilege(c.oid, 'INSERT,UPDATE,REFERENCES,SELECT WITH GRANT OPTION')
                    AND (NOT pg_catalog.has_any_column_privilege(c.oid, 'SELECT') OR
                         (n.nspname = 'public' AND c.relkind = 'r' AND NOT c.relrowsecurity
                            AND pg_catalog.has_table_privilege(c.oid, 'SELECT')))
               END AS permitted
        FROM pg_catalog.pg_class c JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
        WHERE n.nspname !~ '^pg_' AND n.nspname <> 'information_schema' AND c.relkind IN ('S','r','p','f','v','m')
        """.trimIndent()
}
