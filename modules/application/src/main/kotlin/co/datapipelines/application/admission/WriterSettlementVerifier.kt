package co.datapipelines.application.admission

import co.datapipelines.authorization.WriterCompatibilityResult
import co.datapipelines.authorization.WriterCompatibilityStatus
import co.datapipelines.datasources.pooling.ConnectionPool
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Clock
import java.time.Duration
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

    /** False when the writer could not be queried, so its connection must not be reused. */
    internal val connectionAnswered: Boolean get() = compatibility.status != WriterCompatibilityStatus.UNAVAILABLE

    internal companion object {
        fun incompatible(reason: String): WriterVerificationReport =
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.INCOMPATIBLE, null, reason))

        fun unavailable(reason: String): WriterVerificationReport =
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.UNAVAILABLE, null, reason))
    }
}

/**
 * Verifies a PostgreSQL writer database against the packaged v1 settlement contract over a read-only
 * transaction signed in as the dedicated writer runtime login (#1285 §A.3).
 *
 * Refuses missing schema, version drift, any changed relation, column, constraint, trigger or routine,
 * any effective right beyond v1 (direct, inherited, column-level, `PUBLIC` or default), a second runtime
 * login, and database identity changes. The catalog it compares against is [WriterSettlementCatalog].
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
        if (containsEmbeddedCredentials(jdbcUrl) || !jdbcUrl.startsWith("jdbc:postgresql:")) {
            return WriterVerificationReport.unavailable("invalid_writer_jdbc_url")
        }
        val endpoint = EndpointConnections(jdbcUrl, username, password, timeoutSeconds)
        return WriterOperationSupervisor.run(
            budget = OperationBudget.ofDuration(Clock.systemUTC(), Duration.ofSeconds(timeoutSeconds.toLong())),
            onExpired = { WriterVerificationReport.unavailable("deadline_exceeded") },
            onFailure = { WriterVerificationReport.unavailable("writer_connection_unavailable") },
        ) { operation ->
            val conn = operation.lease(endpoint)
            try {
                verifyReadOnly(operation, conn, expectedIdentity)
            } finally {
                operation.release(conn, healthy = false)
            }
        }
    }

    /** Verifies an already-open JDBC [connection] signed in as the writer runtime login. */
    fun verifyConnection(
        connection: Connection,
        expectedIdentity: WriterDatabaseIdentity? = null,
    ): WriterVerificationReport {
        val budget = OperationBudget.ofDuration(Clock.systemUTC(), Duration.ofSeconds(DEFAULT_TIMEOUT_SECONDS.toLong()))
        return verifyReadOnly(WriterOperation(budget), connection, expectedIdentity)
    }

    /**
     * Verifies [connection] inside its own read-only transaction, which is rolled back before returning: the
     * caller keeps the same physical connection, with no transaction open and its auto-commit mode unchanged.
     */
    internal fun verifyReadOnly(
        operation: WriterOperation,
        connection: Connection,
        expectedIdentity: WriterDatabaseIdentity?,
    ): WriterVerificationReport =
        try {
            val priorAutoCommit = connection.autoCommit
            connection.autoCommit = false
            try {
                WriterStatements.beginReadOnly(operation, connection)
                verifyInTransaction(operation, connection, expectedIdentity)
            } finally {
                connection.rollback()
                connection.autoCommit = priorAutoCommit
            }
        } catch (e: WriterDeadlineExceededException) {
            throw e
        } catch (_: SQLException) {
            operation.requireBudget()
            WriterVerificationReport.unavailable("writer_query_unavailable")
        }

    /** Runs every check in the transaction the caller already opened on [connection]. */
    internal fun verifyInTransaction(
        operation: WriterOperation,
        connection: Connection,
        expectedIdentity: WriterDatabaseIdentity?,
    ): WriterVerificationReport {
        if (!WriterSettlementPackage.verifyPackageIntegrity()) {
            return WriterVerificationReport.incompatible("packaged_install_digest_mismatch")
        }
        val reader = CatalogReader(operation, connection)
        val objectProblem = if (isPostgres(connection)) checkObjects(reader) else "non_postgresql_writer"
        if (objectProblem != null) return WriterVerificationReport.incompatible(objectProblem)

        val (version, identity) =
            readVersionAndIdentity(operation, connection)
                ?: return WriterVerificationReport.incompatible(REASON_VERSION_MISMATCH)
        val contractProblem =
            when {
                version != WriterSettlementPackage.EXPECTED_WRITER_CONTRACT_VERSION -> REASON_VERSION_MISMATCH
                expectedIdentity != null && identity != expectedIdentity -> REASON_IDENTITY_CHANGED
                else -> checkDefinitions(reader) ?: checkRuntimeRights(reader)
            }
        return if (contractProblem != null) {
            WriterVerificationReport.incompatible(contractProblem)
        } else {
            WriterVerificationReport(WriterCompatibilityResult(WriterCompatibilityStatus.OK, version), identity)
        }
    }

    /** Reads the contract version and database identity of the writer [connection] is attached to. */
    internal fun readVersionAndIdentity(
        operation: WriterOperation,
        connection: Connection,
    ): Pair<Int, WriterDatabaseIdentity>? =
        operation.query(connection, WriterSettlementCatalog.VERSION_AND_IDENTITY_SQL) { rs ->
            if (!rs.next() || rs.getInt("cnt") != 1) {
                null
            } else {
                val identity =
                    WriterDatabaseIdentity(
                        databaseName = rs.getString("db_name"),
                        databaseOid = rs.getLong("db_oid"),
                        contractInstalledAt = rs.getObject("installed_at", OffsetDateTime::class.java).toInstant(),
                    )
                rs.getInt("writer_contract_version") to identity
            }
        }

    private fun isPostgres(conn: Connection): Boolean = conn.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

    private fun checkObjects(reader: CatalogReader): String? {
        reader.rows(WriterSettlementCatalog.SET_SEARCH_PATH_SQL)
        val schemaExists = reader.rows(WriterSettlementCatalog.SCHEMA_EXISTS_SQL) == listOf("true")
        return when {
            !schemaExists -> {
                "schema_missing"
            }

            reader.rows(WriterSettlementCatalog.RELATIONS_SQL) != WriterSettlementCatalog.EXPECTED_RELATIONS -> {
                "relations_mismatch"
            }

            reader.rows(WriterSettlementCatalog.EXTRA_OBJECTS_SQL).isNotEmpty() -> {
                "unexpected_objects"
            }

            reader.rows(WriterSettlementCatalog.COLUMNS_SQL) != WriterSettlementCatalog.EXPECTED_COLUMNS -> {
                "columns_mismatch"
            }

            else -> {
                null
            }
        }
    }

    private fun checkDefinitions(reader: CatalogReader): String? =
        when {
            reader.rows(WriterSettlementCatalog.CONSTRAINTS_SQL) != WriterSettlementCatalog.EXPECTED_CONSTRAINTS -> {
                "constraints_mismatch"
            }

            reader.rows(WriterSettlementCatalog.REPLICATION_ROLE_SQL) != listOf("origin") -> {
                "triggers_bypassed"
            }

            reader.rows(WriterSettlementCatalog.TRIGGERS_SQL) != WriterSettlementCatalog.EXPECTED_TRIGGERS -> {
                "triggers_mismatch"
            }

            reader.rows(WriterSettlementCatalog.ROUTINES_SQL) != WriterSettlementCatalog.EXPECTED_ROUTINES -> {
                "routines_meta_mismatch"
            }

            reader.rows(WriterSettlementCatalog.ROUTINE_BODIES_SQL) != WriterSettlementPackage.expectedRoutineBodyDigests() -> {
                "routine_body_drift"
            }

            else -> {
                null
            }
        }

    private fun checkRuntimeRights(reader: CatalogReader): String? {
        val problem = reader.rows(WriterSettlementCatalog.RUNTIME_RIGHTS_SQL).firstOrNull()
        return when {
            problem != null -> "runtime_rights:$problem"
            reader.rows(WriterSettlementCatalog.RUNTIME_SESSION_SQL) != listOf("true") -> "not_the_runtime_login"
            else -> null
        }
    }

    private class CatalogReader(
        private val operation: WriterOperation,
        private val connection: Connection,
    ) {
        fun rows(sql: String): List<String> =
            operation.query(connection, sql) { rs ->
                generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
            }
    }

    /** One fresh read-only session per verification; never pooled. */
    private class EndpointConnections(
        private val jdbcUrl: String,
        private val username: String,
        private val password: String,
        private val timeoutSeconds: Int,
    ) : ConnectionPool {
        override val name: String = "writer-endpoint"

        override fun leaseConnection(): Connection {
            val props =
                Properties().apply {
                    setProperty("user", username)
                    setProperty("password", password)
                    for (bound in listOf("connectTimeout", "socketTimeout", "loginTimeout")) {
                        setProperty(bound, timeoutSeconds.toString())
                    }
                    setProperty("readOnly", "true")
                }
            return DriverManager.getConnection(jdbcUrl, props)
        }

        override fun close() = Unit
    }

    companion object {
        const val DEFAULT_TIMEOUT_SECONDS = 5
        internal const val REASON_VERSION_MISMATCH = "contract_version_mismatch"
        internal const val REASON_IDENTITY_CHANGED = "writer_database_identity_changed"

        /** Rejects credentials embedded in JDBC URL query parameters or userinfo. */
        fun containsEmbeddedCredentials(jdbcUrl: String): Boolean {
            val lower = jdbcUrl.lowercase()
            return lower.contains("password=") || lower.contains("user=") || lower.contains("@")
        }
    }
}
