package co.datapipelines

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

    /** Both logins get the administrator's own [password]: a test has one, and draws it where it likes. */
    fun provision(
        jdbcUrl: String,
        administrator: String,
        password: String,
        runtime: String = RUNTIME,
        migrator: String = MIGRATOR,
    ) = DriverManager.getConnection(jdbcUrl, administrator, password).use { connection ->
        connection.setting("kind", "application")
        connection.setting("password", password)
        listOf(runtime, migrator).forEach { login ->
            connection.setting("login", login)
            connection.createStatement().use { it.execute(shipped("login.sql")) }
        }
        connection.setting("owner", migrator)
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

    private fun shipped(file: String): String {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        return File(root, "deploy/postgres/$file").readText()
    }
}
