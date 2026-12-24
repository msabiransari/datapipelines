package co.datapipelines.datasources

import com.zaxxer.hikari.HikariConfig
import java.lang.reflect.InvocationTargetException
import java.util.Properties

/** One `host:port` a connection may reach, the host in its [HostNames] spelling. */
internal data class HostPort(
    val host: String,
    val port: Int,
)

/**
 * Where a PostgreSQL connection really goes, and as whom: every host it may try, the database, and the login (#1236).
 *
 * The URL text is not that answer. pgjdbc lets a URL argument override the authority (`?PGHOST=`, `?dbname=`), fills
 * the database from the user, falls back to `localhost`, decodes the path, and takes any of it from the connection
 * properties as well. So this asks the DRIVER: [resolve] calls pgjdbc's own `Driver.parseURL` with the properties
 * HikariCP would hand it, through reflection because this module compiles against no driver (§10.3).
 *
 * **Null means "cannot say"**, and a caller deciding a refusal treats it as one: a URL the driver would not parse, or
 * a `service` (`pg_service.conf`), whose real target lives in a file this process has not been told about, or a value
 * holding a control character. The last is not tidiness: the wire protocol ends each start-up value at a NUL, so
 * `datapipelines%00x` READS as another database here and IS the metadata database there.
 */
internal data class PostgresEffectiveTarget(
    val hosts: Set<HostPort>,
    val database: String,
    val login: String,
) {
    companion object {
        private const val URL_PREFIX = "jdbc:postgresql:"
        private const val DRIVER = "org.postgresql.Driver"
        private const val SERVICE = "service"
        private const val USER = "user"
        private const val DEFAULT_PORT = "5432"
        private val PORTS = 1..65_535

        /** The server cuts a longer database or login name down to this many bytes (`NAMEDATALEN` - 1) before using it. */
        private const val SERVER_NAME_BYTES = 63
        private val BROKEN_ESCAPE = Regex("%(?![0-9A-Fa-f]{2})")

        /** What a pool built from [config] connects to: its URL, its driver properties and its login, in pgjdbc's own precedence. */
        fun of(config: HikariConfig): PostgresEffectiveTarget? {
            // A DataSource class or a JNDI name connects somewhere the URL does not say.
            if (config.dataSourceClassName != null || config.dataSourceJNDI != null) return null
            return resolve(config.jdbcUrl.orEmpty(), config.dataSourceProperties, config.username)
        }

        /**
         * @param properties the driver properties beside the URL. A `user` among them wins over [username], which is
         *   HikariCP's own rule (`DriverDataSource`, 6.3.3 and 7.0.2); a URL argument wins over both, which is pgjdbc's.
         */
        fun resolve(
            jdbcUrl: String,
            properties: Map<*, *>,
            username: String?,
        ): PostgresEffectiveTarget? {
            if (namesService(jdbcUrl, properties) || !parseable(jdbcUrl)) return null
            val info = Properties()
            System.getProperty("user.name")?.let { info.setProperty(USER, it) }
            properties.forEach { (key, value) -> if (key is String && value != null) info.setProperty(key, value.toString()) }
            if (properties[USER] == null && username != null) info.setProperty(USER, username)
            return driverParse(jdbcUrl, info)?.takeUnless(::holdsControlCharacter)?.let(::read)
        }

        /** A service definition's target is in a file; naming one is refused before the driver can read it. */
        private fun namesService(
            jdbcUrl: String,
            properties: Map<*, *>,
        ): Boolean =
            SERVICE in JdbcUrlGuard.propertyKeys(JdbcUrlGuard.subNameOf(jdbcUrl)) ||
                properties.keys.any { (it as? String).equals(SERVICE, ignoreCase = true) }

        /**
         * The shapes pgjdbc refuses, refused here first: it logs the whole URL when it refuses one, and an inventory
         * of saved rows must not print their URLs.
         */
        private fun parseable(jdbcUrl: String): Boolean {
            if (!jdbcUrl.startsWith(URL_PREFIX) || BROKEN_ESCAPE.containsMatchIn(jdbcUrl)) return false
            val server = jdbcUrl.removePrefix(URL_PREFIX).substringBefore('?')
            if (server == "//" || server == "///") return true
            if (!server.startsWith("//")) return '/' !in server
            val authority = server.removePrefix("//")
            return authority.count { it == '/' } == 1 && authority.substringBefore('/').split(',').all(::portIsValid)
        }

        private fun portIsValid(address: String): Boolean {
            val colon = address.lastIndexOf(':')
            if (colon < 0 || address.lastIndexOf(']') > colon) return true
            return address.substring(colon + 1).toIntOrNull() in PORTS
        }

        private fun driverParse(
            jdbcUrl: String,
            info: Properties,
        ): Properties? =
            try {
                Class
                    .forName(DRIVER, true, JdbcDrivers::class.java.classLoader)
                    .getMethod("parseURL", String::class.java, Properties::class.java)
                    .invoke(null, jdbcUrl, info) as Properties?
            } catch (_: InvocationTargetException) {
                // The driver could not read its own URL: it names no target anyone can check.
                null
            }

        private fun holdsControlCharacter(parsed: Properties): Boolean =
            parsed.stringPropertyNames().any { name -> (name + parsed.getProperty(name)).any(Char::isISOControl) }

        private fun asServerReads(name: String): String {
            val bytes = name.toByteArray()
            return if (bytes.size <= SERVER_NAME_BYTES) name else String(bytes, 0, SERVER_NAME_BYTES)
        }

        private fun read(parsed: Properties): PostgresEffectiveTarget? {
            val login = parsed.getProperty(USER)?.takeIf { it.isNotBlank() } ?: return null
            val hosts = parsed.getProperty("PGHOST").orEmpty().split(',')
            val ports = (parsed.getProperty("PGPORT")?.ifBlank { null } ?: DEFAULT_PORT).split(',').map { it.trim().toIntOrNull() }
            if (hosts.size != ports.size || ports.any { it !in PORTS }) return null
            return PostgresEffectiveTarget(
                hosts =
                    hosts.zip(ports).mapTo(mutableSetOf()) { (host, port) ->
                        HostPort(HostNames.canonical(host), requireNotNull(port))
                    },
                // The server's own rule for a connection that names no database: the one named after the login.
                database = asServerReads(parsed.getProperty("PGDBNAME")?.ifEmpty { null } ?: login),
                login = asServerReads(login),
            )
        }
    }
}
