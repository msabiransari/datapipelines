package co.datapipelines.datasources

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariConfig

/** Why a datasource may not be used — the closed set a diagnostic may name (#1236). */
enum class MetadataTargetReason(
    val wire: String,
    /** The registration field a save-time refusal is reported under. */
    internal val field: String,
) {
    /** It reaches the metadata database, or it cannot be shown not to. */
    TARGET("target", "jdbc_url"),

    /** It signs in as one of the metadata database's own logins. */
    LOGIN("login", "username"),
}

/**
 * A stored datasource that reaches the metadata database was about to be connected to (datasources.md §5.9).
 *
 * Its own type so the lease boundary can tell a POLICY refusal from a database that is down: both arrive as a
 * `RuntimeException` out of a pool build, and only the second is `DatasourceUnreachableException`'s. It carries the
 * name and the closed reason, never a URL, a login or a host.
 */
class MetadataTargetForbiddenException(
    datasourceName: String,
    val reason: MetadataTargetReason,
) : DatapipelinesException(
        code = DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN,
        message = MetadataTargetPolicy.MESSAGE,
        details = mapOf("datasource" to datasourceName.safeForDiagnostics(), "reason" to reason.wire),
    )

/** One saved registration the policy refuses, as the start-up inventory reports it: an escaped name and a reason. */
data class MetadataTargetConflict(
    val name: String,
    val reason: MetadataTargetReason,
)

/**
 * The datasource half of the metadata privilege split (#1236, datasources.md §5.9): a SQL datasource may never reach
 * the application's own database, and may never sign in as one of its logins.
 *
 * Two independent rules. The TARGET rule refuses a connection whose effective host, port and database match the
 * metadata database under any of its names, whoever it signs in as. The LOGIN rule refuses either metadata login
 * whatever database it names, because the credential itself is the thing being kept in. A target nobody can determine
 * is refused as a match: the guard fails closed.
 *
 * ONE instance decides at save ([DatasourceValidator]) and again before any connection ([DefaultDatasourceRegistry]'s
 * pool build and probe). Both matter: a row can predate the rule, or be written straight into the table.
 *
 * Only `POSTGRES` datasources are judged — the metadata database speaks nothing else. A different database on the same
 * server, under its own login, is an ordinary datasource and is admitted.
 */
class MetadataTargetPolicy private constructor(
    private val endpoints: Set<HostPort>,
    private val database: String?,
    private val reservedLogins: Set<String>,
) {
    /** Why [datasource] is refused, or null when it may be used. Opens nothing. */
    fun refusalFor(datasource: Datasource): MetadataTargetReason? {
        if (datasource.dialect != Dialect.POSTGRES || database == null) return null
        val target = effectiveTarget(datasource) ?: return MetadataTargetReason.TARGET
        return when {
            target.database == database && target.hosts.any { it in endpoints } -> MetadataTargetReason.TARGET
            target.login in reservedLogins -> MetadataTargetReason.LOGIN
            else -> null
        }
    }

    /** @throws MetadataTargetForbiddenException when [datasource] may not be used. */
    fun requireAllowed(datasource: Datasource) {
        refusalFor(datasource)?.let { throw MetadataTargetForbiddenException(datasource.name, it) }
    }

    /**
     * Read off the very `HikariConfig` a pool would be built from, so a property that redirects the pool — including
     * HikariCP's own `dataSource.*` passthrough — redirects this answer too. A configuration HikariCP refuses to build
     * opens no connection; its URL and driver properties are still judged, so the row is reported for what it names.
     */
    private fun effectiveTarget(datasource: Datasource): PostgresEffectiveTarget? {
        val config =
            poolConfigOf(datasource)
                ?: return PostgresEffectiveTarget.resolve(datasource.jdbcUrl, datasource.properties.jdbc, datasource.username)
        return PostgresEffectiveTarget.of(config)
    }

    @Suppress("TooGenericExceptionCaught", "SwallowedException") // HikariConfig refuses a bad property with bare RuntimeExceptions
    private fun poolConfigOf(datasource: Datasource): HikariConfig? =
        try {
            // The credential plays no part in the target and is never read here.
            DialectAdapters
                .forDialect(datasource.dialect)
                .buildHikariConfig(datasource.copy(secret = DatasourceValidator.VALIDATION_ONLY_SECRET))
        } catch (e: RuntimeException) {
            null
        }

    companion object {
        internal const val MESSAGE =
            "This datasource points at the application's own metadata database, or signs in as one of its logins. " +
                "Use a separate database and a separate login for business data."

        /** Judges nothing. For a caller that has no metadata database; the application always builds [of]. */
        val NONE = MetadataTargetPolicy(emptySet(), null, emptySet())

        /**
         * @param metadataUrl `spring.datasource.url`.
         * @param logins the runtime and the migration login, both reserved.
         * @param hostAliases other names for the metadata host ([MetadataHostAliases.parse]); each is paired with every
         *   metadata port.
         */
        fun of(
            metadataUrl: String,
            logins: Set<String>,
            hostAliases: Set<String> = emptySet(),
        ): MetadataTargetPolicy {
            val target =
                requireNotNull(PostgresEffectiveTarget.resolve(metadataUrl, emptyMap<String, String>(), logins.firstOrNull())) {
                    "spring.datasource.url does not name a PostgreSQL host, port and database"
                }
            val aliased = target.hosts.flatMap { known -> hostAliases.map { HostPort(it, known.port) } }
            return MetadataTargetPolicy(target.hosts + aliased, target.database, logins + target.login)
        }
    }
}

/** `datapipelines.datasources.metadata-host-aliases` (configuration.md §3.26): the parse both its readers share. */
object MetadataHostAliases {
    const val CONFIG_KEY = "datapipelines.datasources.metadata-host-aliases"

    /**
     * The hosts of a comma-separated list, in their canonical spelling; a blank list is none.
     *
     * @throws IllegalArgumentException naming the key and the POSITION of an entry that is not a DNS name or an IP
     *   literal. A port, a URL or an empty entry is a mistake an operator must see, not one to skip.
     */
    fun parse(raw: String?): Set<String> {
        if (raw.isNullOrBlank()) return emptySet()
        return raw
            .split(',')
            .mapIndexedTo(mutableSetOf()) { index, entry ->
                requireNotNull(entry.trim().ifEmpty { null }?.let(HostNames::canonicalOrNull)) {
                    "$CONFIG_KEY entry ${index + 1} is not a host name or an IP address"
                }
            }
    }
}

private const val MAX_DIAGNOSTIC_CHARS = 128
private val UNSAFE_IN_DIAGNOSTICS = Regex("[^A-Za-z0-9_.-]")

/**
 * A registration name as a log line or an error may carry it: bounded, and every character outside the safe set
 * escaped. A name that passed registration needs none of this; a row written straight into the table may.
 */
internal fun String.safeForDiagnostics(): String =
    take(MAX_DIAGNOSTIC_CHARS).replace(UNSAFE_IN_DIAGNOSTICS) { "\\u%04x".format(it.value.single().code) }
