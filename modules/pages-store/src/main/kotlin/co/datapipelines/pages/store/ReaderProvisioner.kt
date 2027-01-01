package co.datapipelines.pages.store

import co.datapipelines.pages.EnrollmentReaderAccess
import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.PGConnection
import java.nio.file.Path
import java.sql.Connection

/** Use a dedicated administrator connection. Verify privileges as the actual session user before changing a password. */
internal class ReaderProvisioner(
    private val admin: Connection,
    private val server: WitnessLocation.Postgres,
    private val login: String,
) {
    private val postgres = admin.unwrap(PGConnection::class.java)
    private val role = postgres.escapeIdentifier(login)
    private val database = postgres.escapeIdentifier(server.database)

    fun install(
        registry: Path,
        password: String,
    ) {
        require(server.schema == "public" && login.matches(LOGIN) && !login.startsWith("pg_"))
        require(password.isNotEmpty() && admin.autoCommit && admin.catalog == server.database)
        admin.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        admin.autoCommit = false
        try {
            val cluster = primary()
            val custody = ReaderCustody(registry, server, cluster, login)
            custody.provision(
                roleId(),
                {
                    create()
                    val created = checkNotNull(roleId())
                    rotate(password, created)
                    created
                },
                { expected -> rotate(password, expected) },
            )
        } finally {
            admin.rollback()
        }
    }

    private fun primary(): String =
        admin.createStatement().use { statement ->
            statement
                .executeQuery(
                    """
                    SELECT system_identifier::text FROM pg_catalog.pg_control_system()
                    WHERE NOT pg_catalog.pg_is_in_recovery() AND pg_catalog.current_setting('transaction_read_only') = 'off'
                    """.trimIndent(),
                ).use { rows ->
                    check(rows.next())
                    rows.getString(1)
                }
        }

    private fun roleId(): Long? =
        admin.prepareStatement("SELECT oid FROM pg_catalog.pg_roles WHERE rolname = ?").use { statement ->
            statement.setString(1, login)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getLong(1) else null }
        }

    private fun create() {
        admin.createStatement().use { sql ->
            sql.execute("CREATE ROLE $role LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS NOINHERIT")
            sql.execute("GRANT CONNECT ON DATABASE $database TO $role")
            sql.execute("GRANT USAGE ON SCHEMA public TO $role")
            sql.execute(
                "GRANT SELECT ON public.pages, public.shapes, public.page_versions, " +
                    "public.shape_versions, public.promotion_staged_version TO $role",
            )
        }
    }

    private fun rotate(
        password: String,
        expected: Long,
    ) {
        admin.commit()
        admin.isReadOnly = true
        admin.createStatement().use { sql ->
            sql.execute("SET LOCAL SESSION AUTHORIZATION $role")
            EnrollmentReaderAccess.verify(admin, login)
            check(roleId() == expected)
        }
        admin.commit()
        admin.isReadOnly = false
        admin.createStatement().use { sql ->
            sql.execute("LOCK TABLE pg_catalog.pg_authid IN SHARE ROW EXCLUSIVE MODE")
            check(roleId() == expected)
            postgres.alterUserPassword(login, password.toCharArray(), "scram-sha-256")
            admin.commit()
        }
    }

    private companion object {
        val LOGIN = Regex("[a-z_][a-z0-9_]{0,62}")
    }
}
