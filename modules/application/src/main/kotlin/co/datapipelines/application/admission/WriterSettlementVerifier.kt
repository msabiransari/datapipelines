package co.datapipelines.application.admission

import co.datapipelines.authorization.WriterCompatibilityResult
import co.datapipelines.authorization.WriterCompatibilityStatus
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Properties

/** Immutable identity snapshot of a verified PostgreSQL writer database installation. */
data class WriterDatabaseIdentity(
    val databaseName: String,
    val databaseOid: Long,
    val contractInstalledAt: Instant,
)

/** Combined verification result carrying both compatibility status and observed database identity. */
data class WriterVerificationReport(
    val compatibility: WriterCompatibilityResult,
    val identity: WriterDatabaseIdentity? = null,
) {
    val isCompatible: Boolean get() = compatibility.isCompatible
}

/**
 * Verifies a PostgreSQL writer database against the packaged v1 settlement contract over a read-only
 * connection signed in as the dedicated writer runtime login (#1285 §A.3).
 *
 * Refuses missing schema, version drift, modified objects/constraints/triggers/routines, privilege drift
 * (including recursive memberships, `pg_default_acl`, and `PUBLIC`), and database identity changes.
 */
class WriterSettlementVerifier {
    /** Verifies a writer endpoint using managed connection credentials over a read-only JDBC session. */
    fun verifyEndpoint(
        jdbcUrl: String,
        username: String,
        password: String,
        expectedIdentity: WriterDatabaseIdentity? = null,
        timeoutSeconds: Int = DEFAULT_TIMEOUT_SECONDS,
    ): WriterVerificationReport {
        if (!WriterSettlementPackage.verifyPackageIntegrity()) {
            return incompatible("packaged_install_digest_mismatch")
        }
        if (containsEmbeddedCredentials(jdbcUrl) || !jdbcUrl.startsWith("jdbc:postgresql:")) {
            return unavailable("invalid_writer_jdbc_url")
        }
        val props =
            Properties().apply {
                setProperty("user", username)
                setProperty("password", password)
                setProperty("connectTimeout", timeoutSeconds.toString())
                setProperty("socketTimeout", timeoutSeconds.toString())
                setProperty("loginTimeout", timeoutSeconds.toString())
                setProperty("readOnly", "true")
            }
        return try {
            DriverManager.getConnection(jdbcUrl, props).use { conn ->
                conn.isReadOnly = true
                conn.createStatement().use { stmt ->
                    stmt.queryTimeout = timeoutSeconds
                    stmt.execute("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY")
                }
                verifyConnection(conn, expectedIdentity)
            }
        } catch (_: SQLException) {
            unavailable("writer_connection_unavailable")
        }
    }

    /** Verifies an already-open read-only JDBC [connection] signed in as the writer runtime login. */
    fun verifyConnection(
        connection: Connection,
        expectedIdentity: WriterDatabaseIdentity? = null,
    ): WriterVerificationReport {
        if (!WriterSettlementPackage.verifyPackageIntegrity()) {
            return incompatible("packaged_install_digest_mismatch")
        }
        return try {
            verifyConnectedPostgres(connection, expectedIdentity)
        } catch (_: SQLException) {
            unavailable("writer_query_unavailable")
        }
    }

    private fun verifyConnectedPostgres(
        connection: Connection,
        expectedIdentity: WriterDatabaseIdentity?,
    ): WriterVerificationReport {
        val precheckIssue =
            when {
                !isPostgres(connection) -> "non_postgresql_writer"
                else -> checkSchemaAndObjects(connection)
            }
        if (precheckIssue != null) return incompatible(precheckIssue)

        val versionAndIdentity =
            readVersionAndIdentity(connection) ?: return incompatible("contract_version_mismatch")
        val (version, identity) = versionAndIdentity
        val postcheckIssue =
            when {
                version != WriterSettlementPackage.EXPECTED_WRITER_CONTRACT_VERSION -> "contract_version_mismatch"
                expectedIdentity != null && identity != expectedIdentity -> "writer_database_identity_changed"
                else -> checkDefinitions(connection) ?: checkPrivileges(connection)
            }
        return if (postcheckIssue != null) {
            incompatible(postcheckIssue)
        } else {
            WriterVerificationReport(
                compatibility = WriterCompatibilityResult(WriterCompatibilityStatus.OK, version),
                identity = identity,
            )
        }
    }

    private fun isPostgres(conn: Connection): Boolean = conn.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

    private fun checkSchemaAndObjects(conn: Connection): String? {
        val schemaExists = queryStrings(conn, SCHEMA_EXISTS_SQL).singleOrNull() == "true"
        if (!schemaExists) return "schema_missing"
        val relations = queryStrings(conn, RELATIONS_SQL)
        if (relations != EXPECTED_RELATIONS) return "relations_mismatch"
        val contractColumns = queryStrings(conn, CONTRACT_COLUMNS_SQL)
        if (contractColumns != EXPECTED_CONTRACT_COLUMNS) return "contract_columns_mismatch"
        val receiptColumns = queryStrings(conn, RECEIPT_COLUMNS_SQL)
        return if (receiptColumns != EXPECTED_RECEIPT_COLUMNS) "receipt_columns_mismatch" else null
    }

    private fun readVersionAndIdentity(conn: Connection): Pair<Int, WriterDatabaseIdentity>? =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(VERSION_AND_IDENTITY_SQL).use { rs ->
                if (!rs.next()) return null
                val count = rs.getInt("cnt")
                if (count != 1) return null
                val version = rs.getInt("writer_contract_version")
                val identity =
                    WriterDatabaseIdentity(
                        databaseName = rs.getString("db_name"),
                        databaseOid = rs.getLong("db_oid"),
                        contractInstalledAt = rs.getObject("installed_at", OffsetDateTime::class.java).toInstant(),
                    )
                version to identity
            }
        }

    private fun checkDefinitions(conn: Connection): String? {
        val constraints = queryStrings(conn, CONSTRAINTS_SQL)
        if (constraints != EXPECTED_CONSTRAINTS) return "constraints_mismatch"
        val triggers = queryStrings(conn, TRIGGERS_SQL)
        if (triggers != EXPECTED_TRIGGERS) return "triggers_mismatch"
        val routines = queryStrings(conn, ROUTINES_META_SQL)
        if (routines != EXPECTED_ROUTINE_META) return "routines_meta_mismatch"
        return checkRoutineBodies(conn)
    }

    private fun checkRoutineBodies(conn: Connection): String? {
        val expected = WriterSettlementPackage.expectedRoutineBodies()
        if (expected.size != EXPECTED_ROUTINE_COUNT) return "packaged_routines_incomplete"
        val actual = linkedMapOf<String, String>()
        conn.createStatement().use { stmt ->
            stmt.executeQuery(ROUTINE_BODIES_SQL).use { rs ->
                while (rs.next()) {
                    actual["dp_settlement.${rs.getString("proname").lowercase()}"] = rs.getString("prosrc").trim()
                }
            }
        }
        return if (actual == expected) null else "routine_body_drift"
    }

    private fun checkPrivileges(conn: Connection): String? {
        val postureProblems = queryStrings(conn, RUNTIME_POSTURE_SQL)
        if (postureProblems.isNotEmpty()) return "runtime_posture:${postureProblems.first()}"
        val aclProblems = queryStrings(conn, PRIVILEGE_MATRIX_SQL)
        return if (aclProblems.isNotEmpty()) "privilege_drift:${aclProblems.first()}" else null
    }

    private fun queryStrings(
        conn: Connection,
        sql: String,
    ): List<String> =
        conn.createStatement().use { stmt ->
            stmt.executeQuery(sql).use { rs ->
                generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
            }
        }

    private fun incompatible(reason: String): WriterVerificationReport =
        WriterVerificationReport(
            compatibility = WriterCompatibilityResult(WriterCompatibilityStatus.INCOMPATIBLE, null, reason),
        )

    private fun unavailable(reason: String): WriterVerificationReport =
        WriterVerificationReport(
            compatibility = WriterCompatibilityResult(WriterCompatibilityStatus.UNAVAILABLE, null, reason),
        )

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 5
        private const val EXPECTED_ROUTINE_COUNT = 7

        /** Rejects credentials embedded in JDBC URL query parameters or userinfo. */
        fun containsEmbeddedCredentials(jdbcUrl: String): Boolean {
            val lower = jdbcUrl.lowercase()
            return lower.contains("password=") || lower.contains("user=") || lower.contains("@")
        }

        private val EXPECTED_RELATIONS = listOf("contract:r", "receipts:r")
        private val EXPECTED_CONTRACT_COLUMNS =
            listOf(
                "installed_at:timestamp with time zone:NO",
                "writer_contract_version:integer:NO",
            )
        private val EXPECTED_RECEIPT_COLUMNS =
            listOf(
                "command_digest:bytea:NO",
                "created_at:timestamp with time zone:NO",
                "decision_id:uuid:NO",
                "outcome:text:NO",
                "receipt_ref:uuid:YES",
                "updated_at:timestamp with time zone:NO",
            )
        private val EXPECTED_CONSTRAINTS =
            listOf(
                "contract.chk_dp_settlement_contract_version:c",
                "contract.contract_pkey:p",
                "receipts.chk_dp_settlement_receipts_digest_len:c",
                "receipts.chk_dp_settlement_receipts_outcome:c",
                "receipts.chk_dp_settlement_receipts_ref:c",
                "receipts.receipts_pkey:p",
                "receipts.trg_dp_settlement_forbid_committed_claimed:t",
            )
        private val EXPECTED_TRIGGERS =
            listOf(
                "contract.trg_dp_settlement_contract_immutable:false:false",
                "receipts.trg_dp_settlement_enforce_immutability:false:false",
                "receipts.trg_dp_settlement_forbid_committed_claimed:true:true",
            )
        private val EXPECTED_ROUTINE_META =
            listOf(
                "dp_settlement.cancel(uuid,bytea):true:true",
                "dp_settlement.claim(uuid,bytea):true:true",
                "dp_settlement.enforce_contract_immutability():false:true",
                "dp_settlement.enforce_immutability():false:true",
                "dp_settlement.finish(uuid,bytea,text,uuid):true:true",
                "dp_settlement.forbid_committed_claimed():true:true",
                "dp_settlement.lookup(uuid,bytea):true:true",
            )

        private const val SCHEMA_EXISTS_SQL =
            "SELECT EXISTS (SELECT 1 FROM pg_catalog.pg_namespace WHERE nspname = 'dp_settlement')::text"

        private const val RELATIONS_SQL =
            """
            SELECT c.relname::text || ':' || c.relkind::text
              FROM pg_catalog.pg_class c
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'dp_settlement'
               AND c.relkind IN ('r', 'p', 'v', 'm', 'S', 'f')
             ORDER BY c.relname COLLATE "C"
            """

        private const val CONTRACT_COLUMNS_SQL =
            """
            SELECT a.attname::text || ':' || pg_catalog.format_type(a.atttypid, a.atttypmod) || ':' ||
                   CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'dp_settlement' AND c.relname = 'contract'
               AND a.attnum > 0 AND NOT a.attisdropped
             ORDER BY a.attname COLLATE "C"
            """

        private const val RECEIPT_COLUMNS_SQL =
            """
            SELECT a.attname::text || ':' || pg_catalog.format_type(a.atttypid, a.atttypmod) || ':' ||
                   CASE WHEN a.attnotnull THEN 'NO' ELSE 'YES' END
              FROM pg_catalog.pg_attribute a
              JOIN pg_catalog.pg_class c ON c.oid = a.attrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
             WHERE n.nspname = 'dp_settlement' AND c.relname = 'receipts'
               AND a.attnum > 0 AND NOT a.attisdropped
             ORDER BY a.attname COLLATE "C"
            """

        private const val VERSION_AND_IDENTITY_SQL =
            """
            SELECT (SELECT count(*) FROM dp_settlement.contract) AS cnt,
                   c.writer_contract_version,
                   c.installed_at,
                   pg_catalog.current_database() AS db_name,
                   d.oid AS db_oid
              FROM dp_settlement.contract c
              JOIN pg_catalog.pg_database d ON d.datname = pg_catalog.current_database()
             LIMIT 1
            """

        private const val CONSTRAINTS_SQL =
            """
            SELECT rel.relname::text || '.' || con.conname::text || ':' || con.contype::text
              FROM pg_catalog.pg_constraint con
              JOIN pg_catalog.pg_class rel ON rel.oid = con.conrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = rel.relnamespace
             WHERE n.nspname = 'dp_settlement'
             ORDER BY rel.relname COLLATE "C", con.conname COLLATE "C"
            """

        private const val TRIGGERS_SQL =
            """
            SELECT rel.relname || '.' || t.tgname || ':' || t.tgdeferrable::text || ':' || t.tginitdeferred::text
              FROM pg_catalog.pg_trigger t
              JOIN pg_catalog.pg_class rel ON rel.oid = t.tgrelid
              JOIN pg_catalog.pg_namespace n ON n.oid = rel.relnamespace
             WHERE n.nspname = 'dp_settlement' AND NOT t.tgisinternal
             ORDER BY rel.relname COLLATE "C", t.tgname COLLATE "C"
            """

        private const val ROUTINES_META_SQL =
            """
            SELECT p.oid::regprocedure::text || ':' || p.prosecdef::text || ':' ||
                   COALESCE(p.proconfig @> ARRAY['search_path=pg_catalog'], FALSE)::text
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
             WHERE n.nspname = 'dp_settlement'
             ORDER BY p.oid::regprocedure::text COLLATE "C"
            """

        private const val ROUTINE_BODIES_SQL =
            """
            SELECT p.proname, p.prosrc
              FROM pg_catalog.pg_proc p
              JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
             WHERE n.nspname = 'dp_settlement'
             ORDER BY p.proname COLLATE "C"
            """

        private const val HELD_CTE =
            """
            WITH RECURSIVE held(oid, admin) AS (
                SELECT m.roleid, m.admin_option
                  FROM pg_catalog.pg_auth_members m
                  JOIN pg_catalog.pg_roles r ON r.oid = m.member
                 WHERE r.rolname = current_user
                UNION
                SELECT m.roleid, m.admin_option
                  FROM pg_catalog.pg_auth_members m
                  JOIN held h ON h.oid = m.member
            ),
            identity(oid) AS (
                SELECT oid FROM held
                UNION
                SELECT oid FROM pg_catalog.pg_roles WHERE rolname = current_user
            )
            """

        private const val RUNTIME_POSTURE_SQL =
            """
            $HELD_CTE
            SELECT problem FROM (
                SELECT 'elevated_runtime_role' AS problem
                  FROM pg_catalog.pg_roles
                 WHERE rolname = current_user
                   AND (rolsuper OR rolcreatedb OR rolcreaterole OR rolbypassrls OR rolreplication)
                UNION ALL
                SELECT 'elevated_membership:' || r.rolname
                  FROM held h
                  JOIN pg_catalog.pg_roles r ON r.oid = h.oid
                 WHERE h.admin OR r.rolsuper OR r.rolcreatedb OR r.rolcreaterole
                    OR r.rolbypassrls OR r.rolreplication OR r.rolname LIKE 'pg\_%'
                UNION ALL
                SELECT 'missing_runtime_group'
                 WHERE NOT EXISTS (
                     SELECT 1 FROM held h
                       JOIN pg_catalog.pg_roles r ON r.oid = h.oid
                      WHERE r.rolname = 'dp_settlement_runtime' AND NOT r.rolcanlogin
                 )
                UNION ALL
                SELECT 'owns_settlement_schema'
                  FROM pg_catalog.pg_namespace n
                 WHERE n.nspname = 'dp_settlement' AND n.nspowner IN (SELECT oid FROM identity)
                UNION ALL
                SELECT 'owns_settlement_relation:' || c.relname
                  FROM pg_catalog.pg_class c
                  JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace
                 WHERE n.nspname = 'dp_settlement' AND c.relowner IN (SELECT oid FROM identity)
                UNION ALL
                SELECT 'owns_settlement_routine:' || p.proname
                  FROM pg_catalog.pg_proc p
                  JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname = 'dp_settlement' AND p.proowner IN (SELECT oid FROM identity)
                UNION ALL
                SELECT 'database_create_privilege'
                 WHERE pg_catalog.has_database_privilege(current_user, pg_catalog.current_database(), 'CREATE')
                UNION ALL
                SELECT 'default_acl_drift'
                  FROM pg_catalog.pg_default_acl d
                  JOIN pg_catalog.pg_namespace n ON n.oid = d.defaclnamespace,
                       pg_catalog.aclexplode(d.defaclacl) a
                 WHERE n.nspname = 'dp_settlement'
                   AND (a.grantee = 0 OR a.grantee IN (SELECT oid FROM identity))
            ) problems
            ORDER BY 1
            """

        private const val PRIVILEGE_MATRIX_SQL =
            """
            SELECT problem FROM (
                SELECT 'public_schema_priv' AS problem
                 WHERE pg_catalog.has_schema_privilege('public', 'dp_settlement', 'USAGE, CREATE')
                UNION ALL
                SELECT 'public_table_priv'
                 WHERE pg_catalog.has_table_privilege(
                           'public', 'dp_settlement.contract',
                           'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER'
                       )
                    OR pg_catalog.has_table_privilege(
                           'public', 'dp_settlement.receipts',
                           'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER'
                       )
                UNION ALL
                SELECT 'public_routine_priv'
                  FROM pg_catalog.pg_proc p
                  JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname = 'dp_settlement'
                   AND pg_catalog.has_function_privilege('public', p.oid, 'EXECUTE')
                UNION ALL
                SELECT 'runtime_schema_priv'
                 WHERE NOT pg_catalog.has_schema_privilege(current_user, 'dp_settlement', 'USAGE')
                    OR pg_catalog.has_schema_privilege(current_user, 'dp_settlement', 'CREATE')
                UNION ALL
                SELECT 'runtime_contract_priv'
                 WHERE NOT pg_catalog.has_table_privilege(current_user, 'dp_settlement.contract', 'SELECT')
                    OR pg_catalog.has_table_privilege(
                           current_user, 'dp_settlement.contract',
                           'INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER'
                       )
                UNION ALL
                SELECT 'runtime_receipts_raw_priv'
                 WHERE pg_catalog.has_table_privilege(
                           current_user, 'dp_settlement.receipts',
                           'SELECT, INSERT, UPDATE, DELETE, TRUNCATE, REFERENCES, TRIGGER'
                       )
                UNION ALL
                SELECT 'runtime_missing_execute:' || p.proname
                  FROM pg_catalog.pg_proc p
                  JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname = 'dp_settlement'
                   AND p.proname IN ('claim', 'finish', 'cancel', 'lookup')
                   AND NOT pg_catalog.has_function_privilege(current_user, p.oid, 'EXECUTE')
                UNION ALL
                SELECT 'runtime_extra_execute:' || p.proname
                  FROM pg_catalog.pg_proc p
                  JOIN pg_catalog.pg_namespace n ON n.oid = p.pronamespace
                 WHERE n.nspname = 'dp_settlement'
                   AND p.proname NOT IN ('claim', 'finish', 'cancel', 'lookup')
                   AND pg_catalog.has_function_privilege(current_user, p.oid, 'EXECUTE')
            ) problems
            ORDER BY 1
            """
    }
}
