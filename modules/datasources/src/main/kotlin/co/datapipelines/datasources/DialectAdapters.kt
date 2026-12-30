package co.datapipelines.datasources

import co.datapipelines.datasources.pooling.PoolSettings
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.IngressTypeMapper
import co.datapipelines.typesystem.TypeMappers
import com.zaxxer.hikari.HikariConfig
import java.lang.management.ManagementFactory
import java.nio.file.Path
import java.util.Properties
import java.util.UUID

/**
 * Shared [DialectAdapter] behavior. A concrete adapter declares only what actually differs
 * per dialect — its [Dialect] and the URL [subProtocol] — and inherits its §5.6 refusal set,
 * identical URL validation, and identical `HikariConfig` construction, which is the invariant
 * §4.2 relies on (save-time and runtime pools are built the same way).
 */
abstract class AbstractDialectAdapter(
    final override val dialect: Dialect,
    /** The expected `jdbc:<subProtocol>:` scheme (e.g. `postgresql`, `sqlserver`). */
    private val subProtocol: String,
) : DialectAdapter {
    final override val jdbcDriverClassName: String get() = JdbcDrivers.classNameFor(dialect)

    override val defaultProperties: Map<String, String> = emptyMap()

    /**
     * Whether the dialect's driver honors `Connection.setReadOnly` — HikariCP applies the
     * pool's `readOnly` flag (workspaces §6 layer 2b) to every NEW physical connection at pool
     * init, so a driver that throws from `setReadOnly` fails the ENTIRE pool build of a
     * readonly datasource. The DuckDB driver is the known refusal ("Can't change read-only
     * status on connection level", duckdb_jdbc 1.5.6.0, re-probed 2026-11-13 — found live by the 089 §F MinIO
     * suite), so the two DuckDB-family adapters override this to false and the D6 layer-2a
     * executor re-check carries their enforcement alone.
     *
     * What HikariCP actually does (read from the 6.3.3 `PoolBase.setupConnection` bytecode,
     * 2026-09-08; the method is unchanged in the pinned 7.0.2, #834):
     * `if (connection.isReadOnly() != pool.isReadOnly) connection.setReadOnly(pool.isReadOnly)`.
     * So for a driver that refuses to CHANGE the flag, the pool's flag must MIRROR the state
     * the connection opens in — see [poolReadOnlyFlag]. "Never set it" (089) broke the other
     * half: a DuckDB file opened `access_mode=READ_ONLY` reports `isReadOnly() == true`, the
     * pool's `false` differed, Hikari called `setReadOnly(false)`, and every `--demo trade`
     * pool failed to build (093 §2, 2026-09-08).
     */
    protected open val driverSupportsConnectionReadOnly: Boolean get() = true

    /**
     * The value of the pool's `readOnly` flag for [datasource]: the datasource's own flag when
     * the driver can be asked to change it; otherwise whatever state the connection OPENS in
     * ([connectionOpensReadOnly]), so HikariCP's mirror check never calls `setReadOnly` at all.
     */
    protected fun poolReadOnlyFlag(datasource: Datasource): Boolean =
        if (driverSupportsConnectionReadOnly) datasource.isReadonly else connectionOpensReadOnly(datasource)

    /**
     * Whether a NEW physical connection to [datasource] reports `isReadOnly() == true` at open
     * time, from the driver's own open-mode setting. False by default; the DuckDB adapter reads
     * `properties.jdbc.access_mode` (datasources.md §8A.5 — the property form is the one the
     * driver honors).
     */
    protected open fun connectionOpensReadOnly(datasource: Datasource): Boolean = false

    final override val typeMapper: IngressTypeMapper get() = TypeMappers.forDialect(dialect)

    /** The §5.6 set for this dialect, resolved by the enum-total lookup — never adapter-local state. */
    final override val refusedPropertyKeys: Set<String> get() = DialectRefusalSets.forDialect(dialect)

    final override fun validateJdbcUrl(url: String): ValidationResult =
        JdbcUrlGuard.validate(url, subProtocol, RefusedPropertyKeys.forDialect(dialect, this))

    final override fun buildHikariConfig(datasource: Datasource): HikariConfig {
        // §5.6 / DS-SEC-10: a pool is never built on a silently-empty credential. The save-time
        // check (§5.4) that legitimately has no secret — a PUT that omits it — must pass an
        // explicit placeholder (DatasourceValidator.VALIDATION_ONLY_SECRET) rather than let a
        // null slip through to a real connection attempt.
        //
        // CredentialKind.NONE is the ONE exemption, and it is not a weakening: there is no
        // credential to be silently empty. An embedded file database, an IAM role or OS auth
        // supplies the authority, and V13's CHECK makes "kind = none" and "no stored
        // ciphertext" the same fact — so requiring a secret here would demand the dummy
        // password this round exists to delete (datasources.md §8A.1).
        val secret =
            if (datasource.credentialKind == CredentialKind.NONE) {
                null
            } else {
                requireNotNull(datasource.secret) {
                    "datasource '${datasource.name}' has no plaintext credential to build a pool with"
                }
            }

        // ONE `Properties`, layered LOWEST-first, then ONE `HikariConfig` built from it — the
        // §5 default order the create/edit dialog renders and names: HikariCP's own (implicit,
        // whatever this map does not carry), then this application's, then this dialect's, then
        // the caller's `properties.hikari`. Later `setProperty` calls overwrite earlier ones, so
        // the layering IS the map's insertion order and there is no second place to get it wrong.
        //
        // `minimumIdle` is the one application default today: HikariCP's own is
        // `maximumPoolSize` (10) — 5x the number §5 publishes — so leaving it unset would
        // silently contradict the spec. `PoolSettings` owns that number; this is its consumer.
        //
        // Building the config from the merged map (rather than assigning defaults onto a config
        // afterwards) is what keeps the caller's value winning: HikariCP resolves each name
        // reflectively HERE, so an unknown name — including a mis-cased `minimumidle` that would
        // otherwise sit unnoticed beside the real key — throws at exactly the save-time moment
        // §5.4 wants.
        val hikariProps = Properties()
        PoolSettings.APPLICATION_DEFAULTS.forEach { (key, value) -> hikariProps.setProperty(key, value.toString()) }
        defaultHikariProperties.forEach { (key, value) -> hikariProps.setProperty(key, value) }
        datasource.properties.hikari.forEach { (key, value) ->
            hikariProps.setProperty(key, value?.toString() ?: "")
        }
        val config = HikariConfig(hikariProps)

        // Server-managed fields — derived from the entity and adapter, never from properties.*.
        config.jdbcUrl = datasource.jdbcUrl
        // The kind→slot decision is the ADAPTER's (§3.4): the default pair for a password or a
        // token, nothing at all for NONE, and an override for a driver that spells it its own way.
        applyCredential(config, datasource, secret)
        config.driverClassName = jdbcDriverClassName
        config.poolName = "ds-${datasource.name}"
        // Workspaces design §6 layer 2b (D6): a readonly datasource's pools are built with
        // Hikari `readOnly = true`. Defense in depth, not containment — JDBC read-only
        // enforcement varies by driver, and even pool→connection propagation is not guaranteed
        // (verified against the pinned HikariCP 6.3.0 + H2: the flag reaches the pool, not the
        // leased connection) — and `properties.hikari.readOnly` is §5.6-refused so an operator
        // cannot flip it either way. The flag's real boundary is the SELECT-only DB user of
        // datasources.md §5.7.
        //
        // [driverSupportsConnectionReadOnly] gates it: HikariCP applies the flag to every NEW
        // physical connection at pool init, and a driver whose `Connection.setReadOnly` throws
        // (DuckDB: "Can't change read-only status on connection level" — found live by the
        // 089 §F MinIO suite) would fail the ENTIRE pool build of a readonly datasource, which
        // is every lake the demo ships. The DuckDB-family adapters declare false; their D6
        // layer-2a executor re-check and their engine posture are the enforcement that remains.
        config.isReadOnly = poolReadOnlyFlag(datasource)
        // Note: queryTimeoutSeconds is an execution-layer policy (§5.5), applied per-statement
        // by the executor — deliberately NOT a pool or connection property here.

        // §4.2A: the adapter's TYPED connect-time setup, joined into HikariCP's single
        // `connectionInitSql` slot. Empty for every dialect that needs none — and it is set
        // AFTER the hikari passthrough deliberately: `connectionInitSql` is not in the §5.6
        // SERVER_MANAGED set today, so the assignment here is what makes it server-owned in
        // practice, and a `properties.hikari.connectionInitSql` can never survive it.
        val init = connectionInit(datasource)
        if (init.isNotEmpty()) config.connectionInitSql = init.joinToString("; ")

        // Driver defaults first, then explicit jdbc.* overrides them (§4.2).
        defaultProperties.forEach { (key, value) -> config.addDataSourceProperty(key, value) }
        datasource.properties.jdbc.forEach { (key, value) ->
            config.addDataSourceProperty(key, value?.toString() ?: "")
        }
        return config
    }

    companion object {
        /**
         * datasources.md §5: the server's documented `minimumIdle` default.
         *
         * The VALUE lives in [PoolSettings.APPLICATION_DEFAULTS] — the same map the create/edit
         * dialog prefills from, so the form and the pool cannot publish different numbers. This
         * alias is kept because it is the name the adapter tests read.
         */
        const val DEFAULT_MINIMUM_IDLE: Int = PoolSettings.DEFAULT_MINIMUM_IDLE.toInt()
    }
}

/**
 * Postgres — the one adapter whose introspection vocabulary differs (datasources.md §7A):
 * users create partitioned tables, materialized views and foreign tables, and the engine's own
 * catalogs (`pg_catalog`, `information_schema`) report their contents under the plain `VIEW`
 * type, so the type vocabulary alone cannot keep them out.
 */
class PostgresDialectAdapter : AbstractDialectAdapter(Dialect.POSTGRES, "postgresql") {
    // §4.2: `[database, schema]`, one browsable level — a connection cannot leave the database
    // its URL named. (pgjdbc ignores the getTables catalog argument entirely; the outer segment
    // travels in a row's namespace as context, not as a filter dimension.)
    override val namespaceShape: NamespaceShape = NamespaceShape.DATABASE_AND_SCHEMA

    override val introspectionTableTypes: List<String> =
        listOf("TABLE", "VIEW", "PARTITIONED TABLE", "MATERIALIZED VIEW", "FOREIGN TABLE")

    override val introspectionSystemSchemas: Set<String> = setOf("pg_catalog", "information_schema")

    // 123 §A: pgjdbc's getTables filters by has_table_privilege ONLY under
    // hideUnprivilegedObjects (default false, set nowhere in this repo) — the catalog listing
    // shows every table, so an absent one does not exist.
    override val introspectionCatalogIsComplete: Boolean get() = true

    /** §7C: `pg_class` / `pg_stats` — the richest catalog statistics of the fleet. */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.POSTGRES

    /** §7D: plain `EXPLAIN` — non-executing, so the plan survives a probe that times out. */
    override fun explainSelectSql(sql: String): String = "EXPLAIN $sql"
}

class OracleDialectAdapter : AbstractDialectAdapter(Dialect.ORACLE, "oracle") {
    // §4.2: Oracle has schemas (= users) and no catalogs at all — `getCatalogs()` is empty.
    override val namespaceShape: NamespaceShape = NamespaceShape.SCHEMA_ONLY

    // 123 §A: ALL_TABLES lists only the tables the login has ANY privilege on — an absent
    // table may exist and merely be invisible to the datasource's credentials.
    override val introspectionCatalogIsComplete: Boolean get() = false

    // Datasources §7B: 12c+ `FETCH FIRST`, never `ROWNUM` (pre-sort assignment would preview
    // the wrong rows — the applyRowLimit KDoc on [DialectAdapter] records the decision).
    override val rowLimitStyle: RowLimitStyle = RowLimitStyle.FETCH_FIRST

    // The instance's administrative schemas ship as ordinary TABLE/VIEW rows in ALL_/DBA_
    // listings; the type vocabulary cannot keep them out of a user's listing. A FLOOR,
    // deliberately known-incomplete: these are the schemas every Oracle install maintains;
    // site-specific engine schemas (Spatial, Text, Java VM options beyond MDSYS/CTXSYS) are
    // additions, not omissions. No `information_schema` — Oracle has no such schema. `apex_*`
    // is the one prefix entry: Oracle versions its APEX schemas (APEX_220200, APEX_240100, …),
    // so no exact-name list could enumerate them.
    override val introspectionSystemSchemas: Set<String> =
        setOf(
            "sys",
            "system",
            "outln",
            "xdb",
            "ctxsys",
            "mdsys",
            "ordsys",
            "dbsnmp",
            "wmsys",
            "audsys",
            "olapsys",
            "xs\$null",
            "apex_*",
        )

    /** §7C: `all_tables` / `all_indexes` — by construction; no container exists (§5.4.1). */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.ORACLE
}

class MssqlDialectAdapter : AbstractDialectAdapter(Dialect.MSSQL, "sqlserver") {
    // §4.2: `[database, schema]`. ONE browsable level, stated conservatively: mssql-jdbc may well
    // enumerate every database on the server through getCatalogs(), but this round ran no probe
    // against a live SQL Server, and advertising a level the driver might not honour is exactly
    // the kind of unverified claim the shape exists to replace.
    override val namespaceShape: NamespaceShape = NamespaceShape.DATABASE_AND_SCHEMA

    // 123 §A: sys.tables is permission-filtered (a login sees only what it has some grant on,
    // per Microsoft's own documentation) — absence may mean invisible, not nonexistent.
    override val introspectionCatalogIsComplete: Boolean get() = false

    // Datasources §7B: `[...]` brackets with `]]` escaping, and `TOP (n)` sits after SELECT —
    // the two shapes that make quoting and row-limiting whole-statement concerns.
    override val identifierQuoteStyle: IdentifierQuoteStyle = IdentifierQuoteStyle.BRACKET
    override val rowLimitStyle: RowLimitStyle = RowLimitStyle.TOP

    // SQL Server hides `sys` (the resource-DB views surface under it) beside INFORMATION_SCHEMA,
    // and every database carries the built-in fixed-role/special schemas (db_owner,
    // db_accessadmin, db_securityadmin, db_ddladmin, db_backupoperator, db_datareader,
    // db_datawriter, db_denydatareader, db_denydatawriter, guest) — they list as ordinary
    // schemas an agent would then walk. A FLOOR, deliberately known-incomplete like Oracle's:
    // these are the schemas every SQL Server database maintains; site-specific server-level
    // schemas are additions, not omissions. `dbo` is deliberately ABSENT — it is the
    // database's default USER schema, not an engine schema.
    override val introspectionSystemSchemas: Set<String> =
        setOf(
            "information_schema",
            "sys",
            "db_owner",
            "db_accessadmin",
            "db_securityadmin",
            "db_ddladmin",
            "db_backupoperator",
            "db_datareader",
            "db_datawriter",
            "db_denydatareader",
            "db_denydatawriter",
            "guest",
        )

    /** §7C: `sys.partitions` — by construction; the module's MSSQL container is amd64-gated. */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.MSSQL
}

/**
 * MySQL — the catalog-routing dialect (datasources.md §7A): Connector/J defaults put the
 * database in TABLE_CAT and leave TABLE_SCHEM null, so introspection routes the schema filter
 * to the catalog argument and reads TABLE_CAT as the schema (see
 * [DialectAdapter.schemaArrivesInCatalog]).
 *
 * The `mysql`, `performance_schema` and `sys` schemas must be excluded **by name**: Connector/J
 * reports their contents as ordinary TABLE/VIEW rows, so the table-type vocabulary — which the
 * default exclusion story leans on for `SYSTEM TABLE`/`SYSTEM VIEW` types — cannot catch them.
 */
class MysqlDialectAdapter : AbstractDialectAdapter(Dialect.MYSQL, "mysql") {
    // §4.2: `[schema]` — one level, arriving in the JDBC catalog. The SHAPE says so; the reader
    // consults no boolean.
    override val namespaceShape: NamespaceShape = NamespaceShape.SCHEMA_IN_CATALOG

    // 123 §A: Connector/J reads information_schema, which is privilege-filtered — it lists
    // only the tables the login has some privilege on, so absence may mean invisible.
    override val introspectionCatalogIsComplete: Boolean get() = false

    // Datasources §7B: backtick quoting with `` doubling — ANSI_QUOTES is NOT assumed, since
    // the adapter cannot know a server's sql_mode.
    override val identifierQuoteStyle: IdentifierQuoteStyle = IdentifierQuoteStyle.BACKTICK

    override val introspectionSystemSchemas: Set<String> =
        setOf("information_schema", "mysql", "performance_schema", "sys")

    /** §7C: `information_schema.tables` estimates + `information_schema.statistics` indexes. */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.MYSQL

    /** §7D: plain `EXPLAIN` — the tabular plan (`type`/`key`/`rows` columns). */
    override fun explainSelectSql(sql: String): String = "EXPLAIN $sql"
}

/**
 * H2 — an embedded engine like SQLite and DuckDB, but one that DOES have a login: an H2 database
 * may be opened with a user and password, or with neither. So its credential set is
 * `{NONE, PASSWORD}` (§3.4) and never `TOKEN`: no H2 deployment authenticates with a bearer
 * token, and declaring a kind the pinned driver cannot use is the defect this seam removes.
 */
class H2DialectAdapter : AbstractDialectAdapter(Dialect.H2, "h2") {
    // §4.2: `[database, schema]`, one browsable level. H2's catalog argument IS honoured by the
    // pinned driver (a wrong catalog matches nothing — probed 2026-09-07 against h2 2.3.232), but
    // one connection sees exactly one database, so there is one level to browse.
    override val namespaceShape: NamespaceShape = NamespaceShape.DATABASE_AND_SCHEMA

    override val supportedCredentialKinds: Set<CredentialKind> = setOf(CredentialKind.NONE, CredentialKind.PASSWORD)

    /** §7C: H2's `information_schema` carries a maintained row-count estimate. */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.H2

    /** §7D: plain `EXPLAIN` — the rewritten-statement text whose `/* ... */` comments carry the access path. */
    override fun explainSelectSql(sql: String): String = "EXPLAIN $sql"
}

/**
 * DuckDB — an **embedded, in-process** engine, hardened at the adapter per §5.6 (v1.8).
 *
 * DuckDB runs inside the server JVM, so author-authored SQL against a DuckDB datasource executes
 * *in this process*: a loaded native extension is arbitrary code in the pipeline server, not in a
 * remote database. The §5.6 refusal set governs `properties.jdbc` and `jdbc_url` keys, but it
 * cannot reach this vector at all — DuckDB **autoloads** known and community extensions with no
 * property involvement whatsoever, because `allow_community_extensions` and
 * `autoload_known_extensions` ship as `true`. Containment therefore has to happen at connect.
 *
 * ## What actually holds the line
 *
 * Only **three** of the five survive a session-SQL override, and claiming otherwise would
 * misdescribe the defense. Verified against duckdb_jdbc 1.5.6.0 by [EmbeddedDialectBehaviorTest] (2026-11-13):
 *
 *  - `allow_unsigned_extensions`, `allow_community_extensions` and `enable_external_access` are
 *    **runtime-locked** — a `SET … = true` from author SQL fails with *"cannot change … while
 *    database is running"* / *"cannot enable external access while database is running"*.
 *  - `autoload_known_extensions` and `autoinstall_known_extensions` **are** settable at runtime,
 *    and are **inert**: they only decide whether DuckDB *attempts* an autoload. With
 *    `enable_external_access=false` locked on there is no filesystem and no network, so
 *    `INSTALL` / `LOAD` / `ATTACH` / `read_csv` / `COPY` fail regardless — the test flips both
 *    toggles back to `true` and proves every load path stays closed.
 *
 * So `enable_external_access=false` is the load-bearing control and the other four are defense in
 * depth. (A `LOAD json` *does* succeed: that extension is statically linked into the pinned jar
 * rather than fetched — DuckDB's own shipped code with no attacker input, not a hole. `INSTALL
 * json` failing on filesystem access while `LOAD json` succeeds is what proves it came from the
 * binary.)
 *
 * All five are additionally in [DialectRefusalSets.DUCKDB], because `properties.jdbc` is applied
 * **after** [defaultProperties] ([AbstractDialectAdapter.buildHikariConfig]) — without that an
 * operator could save a datasource carrying `enable_external_access=true` and re-open the surface
 * this class closes. See that set's KDoc for why refusing four of them became correct only once
 * these defaults existed.
 *
 * This is the datasource analogue of staging §9.5's de-privileging: an in-process engine must not
 * hand author SQL — or an operator's `properties.jdbc` — a code-execution primitive.
 */
class DuckdbDialectAdapter : AbstractDialectAdapter(Dialect.DUCKDB, "duckdb") {
    /**
     * §4.2: `[catalog, schema]` with ONE browsable level. DuckDB genuinely has catalogs — two
     * `ATTACH`ed files are two of them — but this adapter's `enable_external_access = false` lock
     * makes `ATTACH` impossible (verified 2026-09-07: *"file system operations are disabled by
     * configuration"*), so an embedded DuckDB datasource has exactly one user catalog. The
     * lake-mode adapter is the two-level twin, and the lock is the whole difference.
     */
    override val namespaceShape: NamespaceShape = NamespaceShape.CATALOG_AND_SCHEMA_EMBEDDED

    /**
     * §3.4: a DuckDB file has no login. `NONE` is the truthful kind and the one the demo's
     * `sample-trade-us` entry now uses; `PASSWORD` stays supported only because pre-V13 rows
     * carry it (the backfill cannot know that a stored dummy was never a credential).
     */
    override val supportedCredentialKinds: Set<CredentialKind> = setOf(CredentialKind.NONE, CredentialKind.PASSWORD)

    // DuckDB is Postgres-lineage: the pinned driver reports `information_schema` AND
    // `pg_catalog` as plain getSchemas() rows beside the user's `main` (verified against
    // duckdb_jdbc 1.5.6.0, 2026-11-13) — the bare {information_schema} default leaked pg_catalog into the
    // schemas listing. A FLOOR, deliberately known-incomplete like Oracle's.
    //
    // The two DOTTED entries are 087's: once the listing carries catalogs, DuckDB's engine
    // catalogs become visible, and each of them holds a schema called `main` (probed
    // 2026-09-07 against duckdb_jdbc 1.5.5.1: `getSchemas()` reports `system.main`,
    // `system.information_schema`, `system.pg_catalog` and `temp.main` beside the user's
    // `memory.main`). `main` alone cannot be excluded — it is the ordinary user schema of every
    // DuckDB database — so only the qualified name identifies the engine's own.
    override val introspectionSystemSchemas: Set<String> =
        setOf("information_schema", "pg_catalog", "system.main", "temp.main")

    /** §7C: `duckdb_tables()` / `duckdb_constraints()` / `duckdb_indexes()` (see the plan's KDoc). */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.DUCKDB

    /** §7D: plain `EXPLAIN` — the box-drawing plan carries `Scanning Files: x/y` already; see the seam's KDoc. */
    override fun explainSelectSql(sql: String): String = "EXPLAIN $sql"

    override val defaultProperties: Map<String, String> =
        mapOf(
            // Never load an unsigned or community extension. Both are runtime-locked once set.
            "allow_unsigned_extensions" to "false",
            "allow_community_extensions" to "false",
            // Defense in depth: these two stop DuckDB *attempting* an autoload, but author SQL can
            // set them back at runtime, so they are not what the containment rests on.
            "autoload_known_extensions" to "false",
            "autoinstall_known_extensions" to "false",
            // THE load-bearing lock: no filesystem, no network — so nothing external can be
            // fetched, loaded, attached, read or written, whatever the two toggles above say.
            "enable_external_access" to "false",
            // #816 (§5.8, defense in depth beside the author-SQL guard): freezes every
            // configuration option at open, so author SQL cannot SET the toggles above back.
            // Session state (`SET search_path`, `USE`) stays settable — measured on 1.5.6.0, 2026-11-13.
            "lock_configuration" to "true",
        )

    /** The DuckDB driver throws from `Connection.setReadOnly` — see the declaration's KDoc. */
    override val driverSupportsConnectionReadOnly: Boolean get() = false

    /**
     * `properties.jdbc.access_mode: READ_ONLY` opens the file read-only and the connection then
     * reports `isReadOnly() == true`; the pool flag mirrors it (see [poolReadOnlyFlag]). The
     * URL-query spelling is ignored by the driver (the census bootstrap file says so), so only
     * the property is consulted.
     */
    override fun connectionOpensReadOnly(datasource: Datasource): Boolean =
        datasource.properties.jdbc[ACCESS_MODE_KEY]
            ?.toString()
            ?.trim()
            .equals(READ_ONLY_ACCESS_MODE, ignoreCase = true)

    private companion object {
        const val ACCESS_MODE_KEY = "access_mode"
        const val READ_ONLY_ACCESS_MODE = "READ_ONLY"
    }
}

/**
 * SQLite -- an **embedded, in-process** engine, hardened at the adapter per §5.6 (v1.9).
 *
 * SQLite runs inside the server JVM, so author-authored SQL against a SQLite datasource executes
 * in this process. The existing §5.6 refusal set blocks `enable_load_extension` (native code
 * loading) and `temp_store_directory`, but `ATTACH DATABASE '/any/file.db' AS other` is NOT
 * blocked by either — an attacker can open and query ANY file on the server filesystem.
 *
 * ## What holds the line
 *
 * `SQLITE_LIMIT_ATTACHED` controls the maximum number of simultaneously attached databases.
 * The xerial driver (3.49.1.0) exposes it as the `limit_attached` pragma key. Setting it to 0
 * at connect time prevents any `ATTACH` — the driver's `sqlite3_limit(conn, SQLITE_LIMIT_ATTACHED, 0)`
 * call runs before author SQL.
 *
 * Both keys are additionally in [DialectRefusalSets.SQLITE], because `properties.jdbc` is applied
 * **after** [defaultProperties] ([AbstractDialectAdapter.buildHikariConfig]) — without that an
 * operator could save a datasource carrying `limit_attached=10` and re-open the surface this
 * class closes.
 *
 * This is the datasource analogue of staging §9.5's de-privileging: an in-process engine must not
 * hand author SQL a filesystem-access primitive.
 */
class SqliteDialectAdapter : AbstractDialectAdapter(Dialect.SQLITE, "sqlite") {
    /**
     * §3.4: a SQLite file has no login — the xerial driver ignores both values entirely. `NONE`
     * is the truthful kind and the one the demo's `sample-reference`/`sample-fx` entries now use
     * (datasources.md §8A.1's dummy password is gone); `PASSWORD` stays supported only because
     * pre-V13 rows carry it.
     */
    override val supportedCredentialKinds: Set<CredentialKind> = setOf(CredentialKind.NONE, CredentialKind.PASSWORD)

    /**
     * §4.2/§7A: SQLite has no namespace dimension at all — `getSchemas()` reports no rows and
     * `getSchema()` is hardcoded null in the vendored driver — so an unqualified
     * tables()/columns() read cannot merge same-named tables and is exempt from the
     * unknown-current-schema guard (see [NamespaceShape.isFlat]).
     */
    override val namespaceShape: NamespaceShape = NamespaceShape.FLAT

    /** §7C: `sqlite_stat1` (post-ANALYZE only) + the table-valued index pragmas. */
    override val tableStatsPlan: TableStatsPlan get() = TableStatsPlans.SQLITE

    /** §7D: `EXPLAIN QUERY PLAN` — the only non-bytecode plan SQLite exposes. */
    override fun explainSelectSql(sql: String): String = "EXPLAIN QUERY PLAN $sql"

    /**
     * xerial sqlite-jdbc throws `"Cannot change read-only flag after establishing a connection"` from
     * `Connection.setReadOnly` unless `explicit_readonly=true` — identical to DuckDB; `PRAGMA query_only = ON`
     * (ReadOnlyConnectionMode) and OS-level read-only mounts carry read-only enforcement instead (#1352).
     */
    override val driverSupportsConnectionReadOnly: Boolean get() = false

    /**
     * Mirrors `sqlite-jdbc`'s actual connection read-only state at open time (#1352-r2.5, `docs/datasources.md` §8A.4):
     * - Effective `open_mode` (URL query parameter or `properties.jdbc.open_mode`) with `SQLITE_OPEN_READONLY` bit 0
     *   set (`(mode and 1) != 0`) opens connections with `isReadOnly() == true`, so Hikari `poolReadOnly = true`.
     * - Connections opened without `SQLITE_OPEN_READONLY` (including `explicit_readonly=true` without `open_mode=1`
     *   and POSIX `0444` files) open with `isReadOnly() == false` in `sqlite-jdbc` 3.49.1.0, so Hikari keeps
     *   `poolReadOnly = false` and `ReadOnlyConnectionMode` applies per-lease `PRAGMA query_only = ON`.
     */
    override fun connectionOpensReadOnly(datasource: Datasource): Boolean {
        val openModeRaw = effectiveSqliteParam(datasource, OPEN_MODE_KEY) ?: return false
        val mode = openModeRaw.trim().toIntOrNull() ?: 0
        return (mode and SQLITE_OPEN_READONLY) != 0
    }

    private fun effectiveSqliteParam(
        datasource: Datasource,
        key: String,
    ): String? {
        val urlQuery = datasource.jdbcUrl.substringAfter('?', "")
        if (urlQuery.isNotEmpty()) {
            urlQuery
                .split('&')
                .mapNotNull { pair ->
                    val eq = pair.indexOf('=')
                    if (eq <= 0) null else pair.substring(0, eq) to pair.substring(eq + 1)
                }.lastOrNull { (k, _) -> k.equals(key, ignoreCase = true) }
                ?.let { return it.second }
        }
        return datasource.properties.jdbc.entries
            .firstOrNull { (k, _) -> k.equals(key, ignoreCase = true) }
            ?.value
            ?.toString()
    }

    override val defaultProperties: Map<String, String> =
        mapOf(
            "enable_load_extension" to "false",
            "limit_attached" to "0",
        )

    private companion object {
        const val OPEN_MODE_KEY = "open_mode"
        const val SQLITE_OPEN_READONLY = 1
    }
}

/**
 * **LAKE** — object storage read in place (Parquet, Iceberg on S3), with DuckDB as the engine
 * (datasources.md §4.1/§4.2A, round 087). The offering is `dp-lake`; DuckDB is the engine
 * underneath and is named once.
 *
 * ## The one difference from [DuckdbDialectAdapter], and why it needs its own dialect
 *
 * The embedded adapter's `enable_external_access = false` is a **runtime lock**: DuckDB refuses
 * to change it once the database is running, which is what makes it the load-bearing control
 * there. A lake cannot read S3 — or a local Parquet file — with that lock on (verified
 * 2026-09-07 against duckdb_jdbc 1.5.5.1: `ATTACH` of a file fails with *"file system operations
 * are disabled by configuration"*). So this adapter does not set it, and the engine default
 * (`true`) applies.
 *
 * **This is the correction the warehouse-and-lake design note needed.** Its §4 described Round B
 * as running `INSTALL/LOAD httpfs, aws, iceberg` and `ATTACH` on "a DuckDB database", which is
 * impossible on the shipped adapter — the lock forbids every one of those statements. Round B
 * runs on THIS adapter; the note now says so.
 *
 * ## What is still refused
 *
 *  - `allow_unsigned_extensions` and `allow_community_extensions` stay `false` and stay
 *    runtime-locked. Opening the filesystem is not the same as accepting unsigned native code,
 *    and a lake needs the first and never the second.
 *  - The full [DialectRefusalSets.DUCKDB] set applies unchanged (`Dialect.LAKE -> DUCKDB`),
 *    including `enable_external_access` itself: the adapter opens it by NOT defaulting it,
 *    never by letting `properties.jdbc` set it, because `properties.jdbc` is applied AFTER
 *    `defaultProperties` and a settable sandbox switch is row data deciding a security posture.
 *  - `autoload_known_extensions` / `autoinstall_known_extensions` stay `false`. Extensions are
 *    loaded by [connectionInit]'s EXPLICIT statements — `INSTALL`+`LOAD`, or bare `LOAD` against
 *    the bundled [extensionDirectory] (089 §D) — which is a list this adapter generates, never
 *    an implicit fetch triggered by whatever function author SQL happens to call.
 *
 * ## The typed configuration
 *
 * Everything the setup block needs arrives as `properties.dialect.*` (§12.1) and is validated
 * key by key here. There is deliberately no free-text setup field: this SQL runs in the app's own
 * process, and an operator-supplied connect hook would be the §5.6 `session_init_sql_file`
 * surface under a friendlier name.
 *
 * | Key | Meaning |
 * |---|---|
 * | `catalog.kind` | `s3`, `glue`, `s3_tables` or `rest` — how the data is addressed. |
 * | `catalog.ref` | The catalog's identifier: an ARN, an account id, or a REST endpoint. |
 * | `region` | The AWS region for the S3 secret. |
 * | `endpoint` | An S3-compatible endpoint (MinIO, on-prem) — host[:port], no scheme. |
 * | `url_style` | `path` or `vhost`, for S3-compatible endpoints. |
 * | `attach` | `alias=path` pairs, comma-separated: catalogs to ATTACH read-only; a path or a URL ([attachStatements]). |
 * | `memory_limit` | The engine's memory budget, e.g. `2GB` / `512MB` (§5 of the design record). |
 * | `threads` | The engine's worker threads — a positive integer. |
 * | `temp_directory` | Spill directory for oversized operators; a path under the app's data volume. |
 *
 * ## Limits (089 §D — compute is on the app's box)
 *
 * Every lake pool generation gets the engine limits as `SET` statements (after the
 * extension/secret/attach setup, before phase B's views): `memory_limit`, optional `threads`,
 * `temp_directory` (a unique path under the JVM temp directory for anonymous engines by default),
 * and `preserve_insertion_order = false` ALWAYS — insertion
 * order costs the engine memory and temp-file discipline it would otherwise spend on a
 * guarantee a read-only lake never asks for. An engine that loads `httpfs` (any `catalog.kind`)
 * then gets the object-store request bounds, [LakeHttpBounds] (#818d) — constants, not keys.
 *
 * The DEFAULT memory limit, when `memory_limit` is unset, is either the operator's
 * [defaultMemoryLimit] (`datapipelines.duckdb.memory-limit`, configuration.md §3.25) verbatim,
 * or — when that is also unset — **25 % of the container's memory as DuckDB sees it**: the
 * cgroup limit reported by the container-aware `OperatingSystemMXBean.totalMemorySize` (the
 * same figure DuckDB's own 80 % default reads), hard-capped at 4 GiB and floored at 64 MiB —
 * DuckDB shares the box with the JVM, and an uncapped fraction of a large host would let one
 * lake query evict the app itself. Precedence is datasource `properties.dialect.memory_limit`
 * (this adapter's per-instance grammar) > [defaultMemoryLimit] (the deployment's own number,
 * used exactly as supplied, no cap) > the derived 25 % default. The computation is injectable
 * ([containerMemoryBytes]) so tests pin it; the operator paragraph with the numbers lives in
 * configuration.md's lake-limits section.
 *
 * ## Credentials (§3.4)
 *
 * `kind: none` = the IAM credential chain (`CREATE SECRET … PROVIDER credential_chain`) — the
 * self-hosted answer, with nothing to encrypt or rotate. `kind: password` = an explicit key pair,
 * the access key id as `username` and the secret as the credential; it reaches the engine through
 * [connectionInit], never through `properties.jdbc`, which §5.6 refuses precisely because it is
 * stored plaintext and returned to `read` scope.
 */
class LakeDialectAdapter(
    /**
     * 089 §D — the deployment's bundled extension directory (configuration.md §3.25,
     * `datapipelines.duckdb.extension-directory`). When set, [extensionStatements] emits
     * `SET extension_directory` plus BARE `LOAD`s and never an `INSTALL`: the §7.3 spike
     * measured that `LOAD` reads only files already present in the directory (no download code
     * path runs at all), so a deployment whose image ships the extensions connects with zero
     * egress. Null keeps the explicit `INSTALL`+`LOAD` pairs developer machines rely on.
     */
    private val extensionDirectory: String? = null,
    /**
     * The deployment's operator-level default `memory_limit` (configuration.md §3.25,
     * `datapipelines.duckdb.memory-limit`), used verbatim — no cap — when a datasource sets
     * no `properties.dialect.memory_limit` of its own. Null (the shipped default) keeps the
     * derived 25 %-of-container computation exactly as before this key existed.
     */
    private val defaultMemoryLimit: String? = null,
    /**
     * The container's total memory in bytes, read once per pool build when `memory_limit` is
     * unset — injectable so tests pin the default computation (see the class KDoc's §D block).
     */
    private val containerMemoryBytes: () -> Long = ::detectContainerMemoryBytes,
) : AbstractDialectAdapter(Dialect.LAKE, "duckdb") {
    init {
        // The directory is interpolated into a SQL string literal, so — the same grammar as
        // properties.dialect.temp_directory below — a value that would need escaping is
        // refused, not escaped. It is an OPERATOR value, but the refusal is defense in depth:
        // a mistyped path fails at pool build with this message, not as a DuckDB parse error.
        require(extensionDirectory == null || isSafeExtensionDirectory(extensionDirectory)) {
            "datapipelines.duckdb.extension-directory must be an absolute path with no quotes, " +
                "backslashes, whitespace or control characters; '$extensionDirectory' is not."
        }
        // Refuse at the entry point: an operator typo in the env var must fail the deployment's
        // boot (DomainConfiguration.kt validates this eagerly at context start), not silently
        // fall back to the derived default and surface only when someone reads a SET statement.
        require(defaultMemoryLimit == null || MEMORY_LIMIT_VALUE.matches(defaultMemoryLimit.trim())) {
            "datapipelines.duckdb.memory-limit must be a size like '512MB' or '2GB' " +
                "(B, KB, MB, GB or TB); '$defaultMemoryLimit' is not."
        }
    }

    /** §4.2: two BROWSABLE levels — `ATTACH` is allowed here, so catalogs are real. */
    override val namespaceShape: NamespaceShape = NamespaceShape.CATALOG_AND_SCHEMA

    // 123 §A: the lake's table resolution runs through the REGISTRY branches (lakeColumns,
    // lakeTableStats — datasource.lake_table_not_found), never this property; declared true
    // because the underlying DuckDB catalog is complete, in case a JDBC-path read ever asks.
    override val introspectionCatalogIsComplete: Boolean get() = true

    /** §3.4: the IAM chain (`none`) or an explicit key id + secret (`password`). */
    override val supportedCredentialKinds: Set<CredentialKind> = setOf(CredentialKind.NONE, CredentialKind.PASSWORD)

    /** DuckDB's engine catalogs, as [DuckdbDialectAdapter] excludes them. */
    override val introspectionSystemSchemas: Set<String> =
        setOf("information_schema", "pg_catalog", "system.main", "temp.main")

    /**
     * §7D: plain `EXPLAIN`, like the embedded twin. The pruning signal the probe reports
     * (`Scanning Files: x/y`) is STATIC plan information — verified 2026-09-09 against
     * duckdb_jdbc 1.5.5.1 — so the executing `EXPLAIN ANALYZE` variant is neither needed nor
     * safe here: it would run the probe statement once for the plan and again for the rows, and
     * a statement over the timebox would kill the plan read along with the query.
     */
    override fun explainSelectSql(sql: String): String = "EXPLAIN $sql"

    /** Same driver, same refusal — see the declaration's KDoc (and the demo's readonly lake). */
    override val driverSupportsConnectionReadOnly: Boolean get() = false

    /**
     * The embedded five, MINUS `enable_external_access` — the one setting a lake exists to have
     * on. Native-code loading stays closed in both directions.
     */
    override val defaultProperties: Map<String, String> =
        mapOf(
            "allow_unsigned_extensions" to "false",
            "allow_community_extensions" to "false",
            "autoload_known_extensions" to "false",
            "autoinstall_known_extensions" to "false",
        )

    /**
     * §4.2A — the setup applies [storageInit], then attaches catalogs and sets engine limits.
     * Nothing here interpolates author SQL, and every value that reaches a string literal is
     * single-quote-escaped. Managed generations apply their lockdown after this setup and the views.
     */
    override fun connectionInit(datasource: Datasource): List<String> =
        buildList {
            addAll(storageInit(datasource))
            addAll(attachStatements(datasource))
            addAll(limitStatements(datasource))
        }

    /**
     * Load the declared extensions, turn off implicit host credentials after loading AWS, forbid
     * new extension repositories engine-wide, then create the configured credential secret.
     * Trusted staging uses the same storage setup with its own memory and execution limits.
     */
    fun storageInit(datasource: Datasource): List<String> =
        buildList {
            val properties = datasource.properties.dialect
            addAll(extensionStatements(properties))
            if (properties["catalog.kind"] != null) add("SET GLOBAL aws_default_credentials = false")
            add("SET GLOBAL allow_extension_repositories = 'forbidden'")
            secretStatement(datasource, properties)?.let { add(it) }
        }

    /**
     * TEMPORARY (duckdb/duckdb-httpfs#560, #1271). Creates the compaction scratch's scoped output secret.
     * The statement carries credentials and belongs only in the trusted initializer.
     */
    fun compactionOutputsSecretStatement(
        datasource: Datasource,
        scope: String,
    ): String {
        val options = checkNotNull(secretOptions(datasource, datasource.properties.dialect)) { "compaction needs a lake storage secret" }
        return "CREATE OR REPLACE SECRET dp_lake_outputs (${options.joinToString(", ")}, " +
            "URL_COMPATIBILITY_MODE false, SCOPE ${quoted(scope)})"
    }

    override fun validateDialectProperties(properties: Map<String, Any?>): ValidationResult {
        val errors =
            properties.keys
                .filter { it !in DIALECT_KEYS }
                .map {
                    ValidationResult.ValidationError(
                        DatasourceErrorCodes.PROPERTIES_INVALID,
                        "properties.dialect.$it",
                        "dialect LAKE does not recognize properties.dialect.$it; accepted keys are ${DIALECT_KEYS.sorted()}.",
                    )
                }.toMutableList()
        enumValue(properties, "catalog.kind", CATALOG_KINDS)?.let { errors += it }
        enumValue(properties, "url_style", URL_STYLES)?.let { errors += it }
        enumValue(properties, "unsigned", BOOLEAN_WORDS)?.let { errors += it }
        enumValue(properties, "managed", BOOLEAN_WORDS)?.let { errors += it }
        limitValueError(properties)?.let { errors += it }
        egressProxyError(properties)?.let { errors += it }
        attachLocationError(properties)?.let { errors += it }
        return ValidationResult.of(errors)
    }

    /**
     * #845 (D2) — [LakeHttpBounds.EGRESS_PROXY_KEY] belongs to the managed row only: configuration writes it through
     * the registrar, and DefaultDatasourceRegistry refuses `managed` on every caller's save, so a caller can never reach
     * an accepted proxy key. It is admitted only beside `managed: true` and a `catalog.kind` (the `SET` exists only once
     * `httpfs` is loaded), and only in the [LakeHttpBounds.isEgressProxy] grammar.
     */
    private fun egressProxyError(properties: Map<String, Any?>): ValidationResult.ValidationError? {
        val key = LakeHttpBounds.EGRESS_PROXY_KEY
        // A blank value is the generic EMPTY rule's (DatasourceValidator, PROPERTY_EMPTY): one cause, one error.
        val value = properties[key]?.toString()?.takeIf { it.isNotBlank() } ?: return null
        val problem =
            when {
                properties["managed"]?.toString()?.lowercase() != "true" -> {
                    "properties.dialect.$key is accepted only on the managed lake datasource (managed: true)."
                }

                properties["catalog.kind"] == null -> {
                    "properties.dialect.$key needs properties.dialect.catalog.kind: the proxy applies to the object-store client."
                }

                !LakeHttpBounds.isEgressProxy(value) -> {
                    "properties.dialect.$key must be host:port (letters, digits, '.', '-'; port 1-65535)."
                }

                else -> {
                    return null
                }
            }
        return ValidationResult.ValidationError(DatasourceErrorCodes.PROPERTIES_INVALID, "properties.dialect.$key", problem)
    }

    /**
     * §D's engine limits as `SET` statements, in a fixed order: `memory_limit` (explicit, or
     * the class-KDoc default), optional `threads`, explicit or generated `temp_directory`,
     * `preserve_insertion_order = false` always, then — for a datasource with `catalog.kind`,
     * whose engine loads `httpfs` — [LakeHttpBounds.STATEMENTS] (#818d), code constants, and then, for the managed row
     * carrying [LakeHttpBounds.EGRESS_PROXY_KEY], the egress proxy `SET` (#845). Every value reached here already passed
     * [validateDialectProperties] at save — the memory-limit regex admits no quote, `threads`
     * is a bare integer, and `temp_directory` carries none of the refused characters — so the
     * interpolation into the two string literals cannot break out of them.
     */
    private fun limitStatements(datasource: Datasource): List<String> =
        buildList {
            val properties = datasource.properties.dialect
            val memoryLimit = properties["memory_limit"]?.toString()?.trim()
            add("SET memory_limit = '${memoryLimit ?: defaultMemoryLimit?.trim() ?: "${defaultMemoryLimitMb()}MB"}'")
            properties["threads"]?.toString()?.trim()?.let { add("SET threads = $it") }
            // DuckDB's relative .tmp default fails in the non-root image's working directory.
            // Each anonymous engine gets an isolated engine-owned path, created lazily on spill
            // and removed by DuckDB when that instance closes. Do not delete it at pool release:
            // a driver that refused close can still own files there.
            // Named/file URLs can join an already-spilling engine: retain its directory unless
            // the operator explicitly sets one. DuckDB refuses changing a directory in use.
            val spillDirectory = properties["temp_directory"]?.toString()?.trim()
            val anonymous = datasource.jdbcUrl == "jdbc:duckdb:" || datasource.jdbcUrl == "jdbc:duckdb::memory:"
            val effectiveSpillDirectory =
                spillDirectory ?: if (anonymous) {
                    Path
                        .of(System.getProperty("java.io.tmpdir"))
                        .toAbsolutePath()
                        .resolve("datapipelines-lake-${UUID.randomUUID()}")
                        .toString()
                } else {
                    null
                }
            effectiveSpillDirectory?.let { add("SET temp_directory = '${it.replace("'", "''")}'") }
            add("SET preserve_insertion_order = false")
            // #818d: the object-store request bounds the silent-store hygiene budget is measured from. Only where `httpfs` is
            // loaded (the extension statements' own predicate): the settings do not exist before it.
            if (properties["catalog.kind"] != null) {
                addAll(LakeHttpBounds.STATEMENTS)
                // #845: the managed row's egress proxy, after the bounds and therefore before the §15a lockdown that the
                // managed generation runs after this init (ManagedLakeGeneration.LOCKDOWN_STATEMENTS), which refuses
                // any later SET or RESET of it. Validation admitted the key only beside managed: true.
                properties[LakeHttpBounds.EGRESS_PROXY_KEY]?.toString()?.let { add(LakeHttpBounds.proxyStatement(it)) }
            }
        }

    /** The class KDoc's default: 25 % of the container's memory, floored and hard-capped. */
    private fun defaultMemoryLimitMb(): Long =
        (containerMemoryBytes() / MEMORY_LIMIT_FRACTION_DIVISOR / BYTES_PER_MB)
            .coerceIn(MEMORY_LIMIT_FLOOR_MB, MEMORY_LIMIT_CAP_MB)

    /**
     * The §D values' per-key validation — one error for the FIRST bad key found, mirroring
     * [enumValue]'s shape: unknown keys are already reported above; these refuse bad VALUES.
     */
    private fun limitValueError(properties: Map<String, Any?>): ValidationResult.ValidationError? {
        properties["memory_limit"]?.toString()?.trim()?.let { value ->
            if (!MEMORY_LIMIT_VALUE.matches(value)) {
                return error(
                    "memory_limit",
                    "properties.dialect.memory_limit must be a size like '512MB' or '2GB' " +
                        "(B, KB, MB, GB or TB); '$value' is not.",
                )
            }
        }
        properties["threads"]?.toString()?.trim()?.let { value ->
            val threads = value.toIntOrNull()
            if (threads == null || threads <= 0) {
                return error("threads", "properties.dialect.threads must be a positive integer; '$value' is not.")
            }
        }
        properties["temp_directory"]?.toString()?.trim()?.let { value ->
            // The location-grammar refusal (LakeTableValidator's twin): interpolated into a
            // SQL string literal, so a value that would need escaping is refused, not escaped.
            val carriesRefusedChar = value.any { ch -> ch in "'\"\\" || ch <= ' ' || ch == '\u007F' }
            if (!value.startsWith("/") || carriesRefusedChar) {
                return error(
                    "temp_directory",
                    "properties.dialect.temp_directory must be an absolute path under the app's data volume " +
                        "with no quotes, backslashes, whitespace or control characters; '$value' is not.",
                )
            }
        }
        return null
    }

    private fun error(
        key: String,
        message: String,
    ) = ValidationResult.ValidationError(DatasourceErrorCodes.PROPERTIES_INVALID, "properties.dialect.$key", message)

    /**
     * The extension statements the declared catalog kind needs — and NOTHING when no
     * `catalog.kind` is declared.
     *
     * That conditional is the difference between two real deployments, not a convenience.
     * `catalog.kind` present means the data is on S3, which needs `httpfs` + `aws` (and `iceberg`
     * for the Iceberg catalog kinds — loading an extension nothing will call is surface for
     * nothing). `catalog.kind` ABSENT means a lake over paths the process can already reach: a
     * mounted volume, an NFS export, files a sidecar syncs. Emitting `INSTALL httpfs` there
     * would make the pool build require **egress to DuckDB's extension repository** for a
     * datasource that never touches the network — turning an air-gapped deployment's working
     * configuration into a connect failure.
     *
     * These are EXPLICIT statements and not autoloads on purpose: the adapter decides what the
     * engine may fetch, rather than whatever function name reaches the parser.
     *
     * ## Bundled-directory mode (089 §D — the §7.3 spike's verdict: CAN)
     *
     * With [extensionDirectory] set (configuration.md §3.25 — the shipped image sets it), the
     * statements are `SET extension_directory = '<dir>'` followed by BARE `LOAD`s, **never an
     * `INSTALL`**. The spike measured the semantics this relies on (re-probed 2026-11-13): in DuckDB v1.5.6 `LOAD`
     * strictly loads already-present files — a missing one fails in ~1 ms with no download code
     * path running at all — so when the image pre-populates the directory (`httpfs`, `aws`,
     * `iceberg`, `avro` under `<dir>/v1.5.6/linux_amd64/`), a lake pool connects with zero
     * egress. `avro` appears in this mode's Iceberg list because `LOAD iceberg` auto-loads it
     * from the directory, and an explicit `LOAD avro` first keeps a forgotten bundle's failure
     * message about avro, not about iceberg's init function. With the directory unset the
     * `INSTALL`+`LOAD` pairs run, `avro` explicitly before `iceberg` — `INSTALL iceberg` does
     * NOT pull avro in: `LOAD iceberg` tries to AUTO-install it, and this adapter's
     * `autoinstall_known_extensions=false` refuses exactly that (measured on CI, 2026-09-11).
     */
    private fun extensionStatements(properties: Map<String, Any?>): List<String> {
        val kind = properties["catalog.kind"]?.toString()?.lowercase() ?: return emptyList()
        val iceberg = kind in ICEBERG_KINDS
        val directory = extensionDirectory
        return when {
            directory != null -> {
                val extensions = if (iceberg) BUNDLED_ICEBERG_EXTENSIONS else BUNDLED_S3_EXTENSIONS
                listOf("SET extension_directory = '$directory'") + extensions.map { "LOAD $it" }
            }

            else -> {
                // `avro` BEFORE `iceberg` here too: `LOAD iceberg` asks DuckDB to auto-install
                // avro, and `autoinstall_known_extensions=false` (defence in depth, above) refuses
                // that — so on a box with no cached avro the iceberg init function throws
                // "Install it first using INSTALL avro" (every GitHub run until 2026-09-11; a
                // laptop with avro already in ~/.duckdb never showed it).
                val extensions = if (iceberg) listOf("httpfs", "aws", "avro", "iceberg") else listOf("httpfs", "aws")
                extensions.flatMap { listOf("INSTALL $it", "LOAD $it") }
            }
        }
    }

    /**
     * The S3 secret, from the CREDENTIAL and never from `properties.*` — `kind: none` is the IAM
     * chain, `kind: password` is an explicit key id (`username`) plus secret.
     *
     * Null when the credential is a password whose secret has not been decrypted yet: the
     * save-time test pool build (§5.4) never connects, so a statement naming a placeholder
     * credential would be noise in the config it checks.
     */
    private fun secretStatement(
        datasource: Datasource,
        properties: Map<String, Any?>,
    ): String? = secretOptions(datasource, properties)?.joinToString(", ", "CREATE OR REPLACE SECRET dp_lake (", ")")

    private fun secretOptions(
        datasource: Datasource,
        properties: Map<String, Any?>,
    ): List<String>? {
        // No declared catalog kind = no S3 target, so no S3 secret. `TYPE s3` is registered by
        // the httpfs extension, which the branch above deliberately did not load, so emitting
        // one here would fail the connection of a purely local lake.
        properties["catalog.kind"] ?: return null
        // A PUBLICLY readable bucket wants NO secret at all (`unsigned: true`): the
        // credential_chain provider VALIDATES at create time, so on a credentials-free box —
        // the public-bucket demo's whole premise — the CREATE fails and takes the pool down
        // with it (found by the 089 live gate). With no secret the engine's reads go unsigned,
        // which is exactly what a public object needs. `unsigned` beats every credential kind.
        if (properties["unsigned"]?.toString()?.lowercase() == "true") return null
        val region = properties["region"]?.toString()
        val endpoint = properties["endpoint"]?.toString()?.let(::s3Endpoint)
        val urlStyle = properties["url_style"]?.toString()
        return buildList {
            add("TYPE s3")
            when (datasource.credentialKind) {
                CredentialKind.NONE -> {
                    add("PROVIDER credential_chain")
                }

                else -> {
                    val secret = datasource.secret ?: return null
                    add("KEY_ID ${quoted(datasource.username.orEmpty())}")
                    add("SECRET ${quoted(secret)}")
                }
            }
            region?.let { add("REGION ${quoted(it)}") }
            endpoint?.let { add("ENDPOINT ${quoted(it.hostAndPort)}") }
            urlStyle?.let { add("URL_STYLE ${quoted(it)}") }
            // dp-lake call 24 (#785): the endpoint's SCHEME decides TLS — `https://` → USE_SSL true,
            // `http://` → false. A scheme-less endpoint keeps the pre-#785 reading: a declared
            // endpoint is a deliberate non-AWS target (MinIO, on-prem), plain HTTP wherever it was
            // registered without one. DuckDB's ENDPOINT takes host[:port], so the scheme is stripped.
            endpoint?.let { add("USE_SSL ${it.tls}") }
        }
    }

    /** A LAKE `endpoint` as DuckDB's secret wants it: host[:port] plus whether TLS is on (call 24). */
    private class S3Endpoint(
        val hostAndPort: String,
        val tls: Boolean,
    )

    private fun s3Endpoint(raw: String): S3Endpoint {
        val trimmed = raw.trim()
        return when {
            trimmed.startsWith("https://", ignoreCase = true) -> S3Endpoint(trimmed.substring("https://".length).trimEnd('/'), tls = true)
            trimmed.startsWith("http://", ignoreCase = true) -> S3Endpoint(trimmed.substring("http://".length).trimEnd('/'), tls = false)
            else -> S3Endpoint(trimmed, tls = false)
        }
    }

    /** One `alias=location` pair of `dialect.attach`. */
    private class Attachment(
        val alias: String,
        val location: String,
    ) {
        /**
         * Whether the engine would read the location's first word as a storage type instead of a path. Its rule, measured
         * on the pinned driver: two or more identifier characters, then a colon not followed by `//`. One
         * letter and a colon, a colon after a slash, and `scheme://` are paths. `duckdb:` and `iceberg:` name the storage
         * a lake reads anyway.
         */
        val selectsStorageType: Boolean
            get() = STORAGE_TYPE_PREFIX.find(location)?.let { it.groupValues[1].lowercase() !in ADMITTED_STORAGE_TYPES } ?: false
    }

    private fun attachments(properties: Map<String, Any?>): List<Attachment> =
        properties["attach"]
            ?.toString()
            .orEmpty()
            .split(',')
            .map { it.trim() }
            .filter { it.contains('=') }
            .map { Attachment(alias = it.substringBefore('=').trim(), location = it.substringAfter('=').trim()) }

    /** The save-time half of [attachStatements]' location rule (#1229): one error for the first refused location. */
    private fun attachLocationError(properties: Map<String, Any?>): ValidationResult.ValidationError? =
        attachments(properties)
            .firstOrNull { it.selectsStorageType }
            ?.let { error("attach", "properties.dialect.attach: $ATTACH_LOCATION_RULE") }

    /**
     * `ATTACH … (READ_ONLY)` for each `alias=location` pair in `dialect.attach`. Read-only is not
     * configurable: a lake datasource is a READ connector, and the §5.7 readonly flag is a
     * datapipelines-level rule that a driver-level one should back rather than contradict.
     *
     * A location that selects a storage type by its prefix is refused here as well as at save (#1229): this statement
     * runs in the pool's own setup, where the author-SQL guard never looks, and a row stored before the rule must not
     * open either.
     */
    private fun attachStatements(datasource: Datasource): List<String> =
        attachments(datasource.properties.dialect).map { attachment ->
            if (attachment.selectsStorageType) {
                throw DatapipelinesException(
                    DatasourceErrorCodes.PROPERTIES_INVALID,
                    "datasource '${datasource.name}' cannot build a pool: properties.dialect.attach: $ATTACH_LOCATION_RULE",
                    mapOf("datasource" to datasource.name),
                )
            }
            "ATTACH ${quoted(attachment.location)} AS ${quoteIdentifier(attachment.alias)} (READ_ONLY)"
        }

    private fun enumValue(
        properties: Map<String, Any?>,
        key: String,
        allowed: Set<String>,
    ): ValidationResult.ValidationError? {
        val value = properties[key]?.toString()?.lowercase() ?: return null
        if (value in allowed) return null
        return ValidationResult.ValidationError(
            DatasourceErrorCodes.PROPERTIES_INVALID,
            "properties.dialect.$key",
            "properties.dialect.$key must be one of ${allowed.sorted()}; '$value' is not.",
        )
    }

    /** A SQL string literal with embedded single quotes doubled — the only interpolation here. */
    private fun quoted(value: String): String = "'" + value.replace("'", "''") + "'"

    private companion object {
        val DIALECT_KEYS =
            setOf(
                "catalog.kind",
                "catalog.ref",
                "region",
                "endpoint",
                "url_style",
                "unsigned",
                "attach",
                "memory_limit",
                "threads",
                "temp_directory",
                // #818: marks the server-owned managed lake datasource (design record §6). Accepted
                // here so the registrar's row validates; DefaultDatasourceRegistry refuses it on
                // every caller's save (`datasource.managed`).
                "managed",
                // #845: the managed row's egress proxy (host:port), accepted only beside managed: true.
                LakeHttpBounds.EGRESS_PROXY_KEY,
            )
        val CATALOG_KINDS = setOf("s3", "glue", "s3_tables", "rest")

        /** The engine's storage-type prefix of an attach location ([Attachment.selectsStorageType]). */
        val STORAGE_TYPE_PREFIX = Regex("^([A-Za-z0-9_]{2,}):(?!//)")
        val ADMITTED_STORAGE_TYPES = setOf("duckdb", "iceberg")

        /** Says what a location may be; never echoes the refused one, which can carry a signed URL. */
        const val ATTACH_LOCATION_RULE =
            "a location must be a file path or an s3://, https:// or file:// URL. " +
                "The only `<word>:` prefixes accepted are duckdb: and iceberg:."
        val ICEBERG_KINDS = setOf("glue", "s3_tables", "rest")
        val URL_STYLES = setOf("path", "vhost")
        val BOOLEAN_WORDS = setOf("true", "false")

        /** Bundled-directory LOAD list for `catalog.kind: s3` — `httpfs` before `aws`. */
        val BUNDLED_S3_EXTENSIONS = listOf("httpfs", "aws")

        /** The Iceberg kinds' list — `avro` BEFORE `iceberg`, which auto-loads it (089 §7.3). */
        val BUNDLED_ICEBERG_EXTENSIONS = listOf("httpfs", "aws", "avro", "iceberg")

        /** DuckDB's size grammar, restricted to byte units — a `%` of an unknown base is refused. */
        val MEMORY_LIMIT_VALUE = Regex("^\\d+(\\.\\d+)?\\s?(B|KB|MB|GB|TB)$", RegexOption.IGNORE_CASE)

        /** The default memory limit is 1/4 of the container's memory (the class KDoc's 25 %). */
        const val MEMORY_LIMIT_FRACTION_DIVISOR = 4L

        /** The hard cap on the DEFAULT — an explicit `memory_limit` is the operator's own number. */
        const val MEMORY_LIMIT_CAP_MB = 4096L

        /** Below this the engine cannot usefully spill or scan; the default never goes lower. */
        const val MEMORY_LIMIT_FLOOR_MB = 64L

        const val BYTES_PER_MB = 1024L * 1024L

        /**
         * The `temp_directory` grammar's twin ([limitValueError]), applied to the operator-level
         * extension directory: absolute, and carrying no character a SQL string literal would
         * need escaping for.
         */
        private fun isSafeExtensionDirectory(value: String): Boolean =
            value.startsWith("/") && value.none { ch -> ch in "'\"\\" || ch <= ' ' || ch == '\u007F' }
    }
}

/**
 * The container's total memory as the JVM reports it: `OperatingSystemMXBean.totalMemorySize`,
 * which is cgroup-aware on every JDK this app ships on (so it reads the CONTAINER's limit, not
 * the host's — the same figure DuckDB's own default reads), with `Runtime.maxMemory()` as the
 * fallback when the MX bean is not the HotSpot one. [LakeDialectAdapter] injects this so tests
 * never depend on the machine they run on.
 */
private fun detectContainerMemoryBytes(): Long {
    val mxBean = ManagementFactory.getOperatingSystemMXBean() as? com.sun.management.OperatingSystemMXBean
    val total = mxBean?.totalMemorySize ?: 0L
    return if (total > 0) total else Runtime.getRuntime().maxMemory()
}

/**
 * Dispatches a [Dialect] to its [DialectAdapter]. Total over the enum — every value has an
 * adapter, mirroring `TypeMappers.forDialect`; [DialectAdaptersTest] asserts completeness so a
 * newly added dialect fails a test rather than a lookup at runtime.
 */
object DialectAdapters {
    private val BY_DIALECT: Map<Dialect, DialectAdapter> =
        listOf(
            PostgresDialectAdapter(),
            OracleDialectAdapter(),
            MssqlDialectAdapter(),
            MysqlDialectAdapter(),
            H2DialectAdapter(),
            DuckdbDialectAdapter(),
            SqliteDialectAdapter(),
            LakeDialectAdapter(),
        ).associateBy { it.dialect }

    /** The adapter for [dialect]. Throws only if a dialect is added without an adapter. */
    fun forDialect(dialect: Dialect): DialectAdapter = BY_DIALECT[dialect] ?: error("No DialectAdapter registered for dialect $dialect")

    /**
     * The adapter for [dialect], bound to the deployment's bundled DuckDB extension directory
     * (089 §D, configuration.md §3.25) and its operator default `memory_limit`
     * (configuration.md §3.25, `datapipelines.duckdb.memory-limit`). Only [Dialect.LAKE] honors
     * either — it is the only DuckDB-family dialect whose connection setup loads extensions or
     * sets engine limits — so every other dialect gets the same singleton [forDialect] returns,
     * either value or not. A LAKE lookup with both null also returns the singleton: the
     * save-time config check (§5.4, which never connects) and every non-pool caller see the
     * same statements either way.
     */
    fun forDialect(
        dialect: Dialect,
        duckdbExtensionDirectory: String?,
        duckdbMemoryLimit: String? = null,
    ): DialectAdapter =
        when {
            dialect == Dialect.LAKE && (duckdbExtensionDirectory != null || duckdbMemoryLimit != null) -> {
                LakeDialectAdapter(extensionDirectory = duckdbExtensionDirectory, defaultMemoryLimit = duckdbMemoryLimit)
            }

            else -> {
                forDialect(dialect)
            }
        }

    /** All registered adapters — the completeness-test surface. */
    fun all(): Collection<DialectAdapter> = BY_DIALECT.values
}
