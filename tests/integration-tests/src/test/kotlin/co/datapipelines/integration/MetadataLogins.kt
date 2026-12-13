package co.datapipelines.integration

import org.testcontainers.containers.PostgreSQLContainer
import java.io.File
import java.sql.Connection
import java.sql.DriverManager

/**
 * The two logins an installation runs as (#1236), made in a test database by the SHIPPED provisioning SQL
 * (`deploy/postgres`). What a suite exercises signs in as [RUNTIME], which may read and write rows and no more; the
 * migrations run as [MIGRATOR], which owns the schema. A suite that cleans up with `TRUNCATE`, or builds a fixture
 * with DDL, does it as the container's administrator, because the application no longer can.
 *
 * A suite that boots the application does not call this: [MetadataLoginsInitializer] does, for every context.
 *
 * Copied per module, like the shared container it provisions: no module's tests may depend on another's.
 */
internal object MetadataLogins {
    const val RUNTIME = "dp_runtime"
    const val MIGRATOR = "dp_migrator"
    private const val BUSINESS = "business"

    /** Both logins get the administrator's own [password]: a test has one, and draws it where it likes. */
    fun provision(
        jdbcUrl: String,
        administrator: String,
        password: String,
    ) = DriverManager.getConnection(jdbcUrl, administrator, password).use { connection ->
        connection.setting("kind", "application")
        connection.setting("password", password)
        listOf(RUNTIME, MIGRATOR).forEach { login ->
            connection.setting("login", login)
            connection.createStatement().use { it.execute(shipped("login.sql")) }
        }
        connection.setting("owner", MIGRATOR)
        connection.createStatement().use { it.execute(shipped("ownership.sql")) }
    }

    /** One session setting the shipped scripts read: bound, so a password is never spliced into SQL. */
    private fun Connection.setting(
        name: String,
        value: String,
    ) = prepareStatement("SELECT set_config(?, ?, false)").use { statement ->
        statement.setString(1, "dp.$name")
        statement.setString(2, value)
        statement.execute()
    }

    /** A shipped migration as Flyway runs it: the one placeholder it fills in, filled in. */
    fun migration(sql: String): String = sql.replace("\${runtimeRole}", RUNTIME)

    /**
     * The four settings a suite that runs the application as its own PROCESS passes it. No Spring context of the
     * suite's own boots there, so [MetadataLoginsInitializer] never runs: this does the same for the child.
     */
    fun environment(database: PostgreSQLContainer<*>): Map<String, String> {
        provision(database.jdbcUrl, database.username, database.password)
        return mapOf(
            "SPRING_DATASOURCE_USERNAME" to RUNTIME,
            "SPRING_DATASOURCE_PASSWORD" to database.password,
            "SPRING_FLYWAY_USER" to MIGRATOR,
            "SPRING_FLYWAY_PASSWORD" to database.password,
        )
    }

    /**
     * The URL of a business database on the metadata database's own server, for a suite that wants a real PostgreSQL
     * datasource and has only the one container. A datasource may not BE the metadata database; it may be beside it.
     */
    fun businessDatabase(metadata: PostgreSQLContainer<*>): String {
        DriverManager.getConnection(metadata.jdbcUrl, metadata.username, metadata.password).use { connection ->
            connection.createStatement().use { statement ->
                val exists = statement.executeQuery("SELECT 1 FROM pg_database WHERE datname = '$BUSINESS'").use { it.next() }
                if (!exists) statement.execute("CREATE DATABASE $BUSINESS")
            }
        }
        return metadata.jdbcUrl.substringBefore('?').substringBeforeLast('/') + "/$BUSINESS"
    }

    private fun shipped(file: String): String {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        return File(root, "deploy/postgres/$file").readText()
    }
}
