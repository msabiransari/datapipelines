package co.datapipelines.datasources

import co.datapipelines.datasources.ValidationResult.ValidationError
import co.datapipelines.datasources.pooling.PoolSettings
import co.datapipelines.typesystem.Dialect
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import java.util.Properties

/**
 * Runs the datasources.md §9 validation rules on create and update, before any row is written
 * (§2 principle 7). Failures are **collected, not short-circuited** (§6.1): a save returns
 * every rule that failed so the UI renders one form pass.
 *
 * The rule that makes the passthrough model of §5 safe without an allowlist is the **test pool
 * build** (§5.4): the `hikari`/`jdbc` maps are validated by actually constructing a
 * `HikariConfig` (with `initializationFailTimeout = -1`, so no reachable database is required)
 * and letting HikariCP and the driver reject what they do not accept. This validator adds a
 * per-key probe on top so the offending `hikari` key can be **named** in the error, and an
 * explicit denylist for the server-managed and injection-surface keys HikariCP would otherwise
 * accept silently.
 *
 * `duplicate_name` (§9) is not here — it needs the database and is raised by
 * [DatasourceRepository] from the primary-key violation, the only atomic authority (the same
 * pattern `PipelineRepository` uses). `dialect_invalid` is enforced at deserialization: a
 * [Datasource] carries a typed [Dialect], so an invalid value cannot reach this point.
 */
class DatasourceValidator(
    private val adapters: (Dialect) -> DialectAdapter = DialectAdapters::forDialect,
    private val driverAvailable: (Dialect) -> Boolean = JdbcDrivers::isAvailable,
    /**
     * The declared file roots for in-process file-backed URLs (#186) — the save-time half of the
     * containment: an H2 `file:`/bare-path, DuckDB or SQLite file URL is refused unless its path
     * sits under a declared root, and with no roots declared (the default) no file-backed
     * datasource is registrable by anyone. Role-gating (in-process engines are a super admin's)
     * is a separate rule, enforced before save in the workspace rules; this one binds NO ONE's
     * role — it is the entry-point refusal the owner's "never store unchecked data" rule asks for.
     */
    private val fileRoots: DatasourceFileRoots = DatasourceFileRoots.EMPTY,
    /** #1236 — refuses a datasource that reaches the application's own database or uses its logins (§5.9). */
    private val metadataTargets: MetadataTargetPolicy = MetadataTargetPolicy.NONE,
) {
    /**
     * @param isCreate true on create (the credential secret becomes required, §9).
     * @param storedKind the kind the row currently holds, on an update — null on create and for
     *   callers that have not read the row. A kind CHANGE requires a secret (§3.4): without one
     *   the update would relabel the stored secret as something it is not, and `none` → any other
     *   kind would leave the column NULL against V13's `chk_datasource_credential_present`.
     */
    fun validate(
        datasource: Datasource,
        isCreate: Boolean,
        storedKind: CredentialKind? = null,
    ): ValidationResult {
        val errors = mutableListOf<ValidationError>()

        validateName(datasource.name, errors)
        validateCredential(datasource, isCreate, storedKind, errors)
        validateQueryTimeout(datasource.queryTimeoutSeconds, errors)
        validateIntrospectionIncludeSchemas(datasource, errors)
        validateJdbcUrl(datasource, errors)
        // #1236: judged BEFORE the test pool build, which a refused target must never reach — a pool, even one that
        // is told not to wait for a connection, may still try to open one while it exists.
        val metadataRefusal = metadataTargets.refusalFor(datasource)
        if (metadataRefusal != null && errors.none { it.field == JDBC_URL_FIELD }) {
            // A URL already refused as malformed has its own error; "we cannot tell where it goes" would only repeat it.
            errors += error(DatasourceErrorCodes.METADATA_TARGET_FORBIDDEN, metadataRefusal.field, MetadataTargetPolicy.MESSAGE)
        }
        validateProperties(datasource, errors, buildTestPool = metadataRefusal == null)

        return ValidationResult.of(errors)
    }

    /**
     * §3.4 — the per-kind credential rules, in one place because they are one contract.
     *
     * Three questions, in the order an operator would want them answered:
     *
     * 1. **Can this dialect authenticate this way at all?** Resolved from the DIALECT enum via
     *    the adapter's [DialectAdapter.supportedCredentialKinds]. `private_key` and
     *    `service_account_json` are in no shipped adapter's set — they are catalogued for the
     *    reference targets (Snowflake key-pair, BigQuery service accounts) and refused here
     *    until a dialect declares it can use them. Fail-closed beats a row whose kind the pool
     *    build would silently ignore.
     * 2. **Is `username` present exactly when the kind allows it?** REQUIRED for `password`,
     *    OPTIONAL for `token`, FORBIDDEN for the rest — the same rule V13's
     *    `chk_datasource_credential_username` enforces at the column, restated here so the
     *    caller gets a 400 with a field rather than a constraint violation.
     * 3. **Is the secret present exactly when the kind allows it?** Required on CREATE for every
     *    kind but `none` (an update that omits it keeps the stored one, §11); forbidden always
     *    for `none`, in both directions — sending a secret with `kind: none` means the caller
     *    believes something the row will not record, and a silent drop is how the dummy password
     *    of §8A.1 survived four rounds.
     *
     * The code for a missing secret stays [DatasourceErrorCodes.PASSWORD_MISSING]: the catalog
     * (pipeline-contract §13.8) is the authority for concrete codes and this round does not add
     * one, so the existing code carries the widened meaning and the docs say so. Everything else
     * is `properties_invalid`, the module's shape-error code.
     */
    private fun validateCredential(
        datasource: Datasource,
        isCreate: Boolean,
        storedKind: CredentialKind?,
        errors: MutableList<ValidationError>,
    ) {
        val kind = datasource.credentialKind
        val supported = adapters(datasource.dialect).supportedCredentialKinds
        if (kind !in supported) {
            errors +=
                propertiesError(
                    "credential.kind",
                    "dialect ${datasource.dialect.wire} cannot authenticate with credential kind '${kind.wire}'; " +
                        "it accepts ${supported.map { it.wire }.sorted()}.",
                )
            // The field rules below are stated per kind; reporting them for a kind this dialect
            // rejects outright would bury the one error that matters under two more.
            return
        }
        validateCredentialField(
            rule = kind.usernameRule,
            value = datasource.username,
            field = "username",
            kind = kind,
            required = true,
            errors = errors,
        )
        validateCredentialField(
            rule = kind.secretRule,
            value = datasource.secret,
            field = "credential.secret",
            kind = kind,
            // A secret is required on CREATE — and on an update that CHANGES the kind, because
            // keeping the stored one would relabel it as something it is not, and `none` → any
            // other kind would leave the column NULL against V13's present-CHECK (a constraint
            // violation where the caller deserves a catalogued 400).
            required = isCreate || (storedKind != null && storedKind != kind),
            errors = errors,
        )
    }

    /** One §3.4 field rule: present-when-required, absent-when-forbidden. */
    private fun validateCredentialField(
        rule: FieldRule,
        value: String?,
        field: String,
        kind: CredentialKind,
        required: Boolean,
        errors: MutableList<ValidationError>,
    ) {
        when (rule) {
            FieldRule.REQUIRED -> {
                if (required && value.isNullOrEmpty()) {
                    errors +=
                        if (field == "credential.secret") {
                            error(
                                DatasourceErrorCodes.PASSWORD_MISSING,
                                field,
                                "credential.secret is required on create for credential kind '${kind.wire}'.",
                            )
                        } else {
                            propertiesError(field, "$field is required for credential kind '${kind.wire}'.")
                        }
                }
            }

            FieldRule.FORBIDDEN -> {
                if (!value.isNullOrEmpty()) {
                    errors +=
                        propertiesError(
                            field,
                            "$field must be absent for credential kind '${kind.wire}' — " +
                                "nothing would authenticate with it, and storing it would misdescribe the datasource.",
                        )
                }
            }

            // OPTIONAL has nothing to check in either direction — present is fine, absent is
            // fine — and saying so with an empty branch is what makes the `when` exhaustive
            // over the enum rather than defaulted.
            FieldRule.OPTIONAL -> {
            }
        }
    }

    /**
     * The adapter's own URL check, plus the §5.6 **fail-closed backstop**, plus the #186 form
     * rules.
     *
     * The adapter is an injected dependency, so "the adapter validated it" is not a guarantee the
     * validator can rely on: a non-conforming implementation could wave a URL through. The second
     * pass therefore re-scans the URL against the union derived from the **dialect enum**
     * ([RefusedPropertyKeys.forDialect]), which no adapter can shrink. It is skipped when the
     * adapter already rejected the URL, so one bad key still yields exactly one error.
     *
     * The form rules (#186) run last and likewise only on a URL nothing else has faulted: an
     * in-process URL form this product does not support (H2's `zip:`/`nio:`/`async:` family,
     * SQLite's `:resource:`, DuckDB's `md:`) is refused outright, and a file-backed in-process
     * URL must resolve under a declared [fileRoots] root.
     */
    private fun validateJdbcUrl(
        datasource: Datasource,
        errors: MutableList<ValidationError>,
    ) {
        val adapter = adapters(datasource.dialect)
        val adapterErrors = adapter.validateJdbcUrl(datasource.jdbcUrl).errors
        errors += adapterErrors
        if (adapterErrors.isNotEmpty()) return
        val refused = JdbcUrlGuard.refusalErrors(datasource.jdbcUrl, RefusedPropertyKeys.forDialect(datasource.dialect, adapter))
        if (refused != null) {
            errors += refused
            return
        }
        validateInProcessForm(datasource, errors)
    }

    /**
     * #186: the in-process form rules. [JdbcUrlForm] classifies; here the verdicts land:
     * [JdbcUrlForm.Form.Unknown] is refused outright (fail-closed — a form nobody classified is
     * not one a rule can reason about), and [JdbcUrlForm.Form.InProcessFile] must sit under a
     * declared root. Both are `jdbc_url_malformed` — the §6.1 code for "the URL is not
     * acceptable" — with a message that names the form or the config key, never a secret.
     */
    private fun validateInProcessForm(
        datasource: Datasource,
        errors: MutableList<ValidationError>,
    ) {
        when (val form = JdbcUrlForm.classify(datasource.dialect, datasource.jdbcUrl)) {
            is JdbcUrlForm.Form.Unknown -> {
                errors +=
                    error(
                        DatasourceErrorCodes.JDBC_URL_MALFORMED,
                        "jdbc_url",
                        "the URL form '${form.prefix}' is not supported for dialect ${datasource.dialect.wire} — " +
                            "supported in-process forms are H2 mem:/file:/tcp:/ssl:, DuckDB :memory:/file, " +
                            "SQLite :memory:/file; unrecognised forms are refused rather than guessed.",
                    )
            }

            is JdbcUrlForm.Form.InProcessFile -> {
                fileRoots.refusalFor(form.rawPath)?.let { reason ->
                    errors += error(DatasourceErrorCodes.JDBC_URL_MALFORMED, "jdbc_url", reason)
                }
            }

            // Server and in-memory forms carry no file path to check — an empty branch is what
            // makes the `when` exhaustive over the sealed form type rather than defaulted.
            else -> {
            }
        }
    }

    /**
     * The §11.1 immutability guard for `PUT /datasources/{name}`: a body whose `name` differs
     * from the path segment is rejected with `name_invalid`, because renaming the primary key
     * would silently break every pipeline pointing at the old value. A REST-layer check, kept
     * here so it is unit-testable without a controller.
     */
    fun validateNameMatchesPath(
        pathName: String,
        body: Datasource,
    ): ValidationResult =
        if (pathName == body.name) {
            ValidationResult.ok()
        } else {
            ValidationResult.of(
                listOf(
                    error(
                        DatasourceErrorCodes.NAME_INVALID,
                        "name",
                        "name is immutable: the request body name '${body.name.truncateForError()}' " +
                            "must equal the path '${pathName.truncateForError()}'. Rename is delete + create (§11.1).",
                    ),
                ),
            )
        }

    private fun validateName(
        name: String,
        errors: MutableList<ValidationError>,
    ) {
        if (!DatasourceNameGrammar.matches(name)) {
            errors +=
                error(
                    DatasourceErrorCodes.NAME_INVALID,
                    "name",
                    "name '${name.truncateForError()}' must match [a-z0-9_-]+, length 1-$MAX_NAME_LENGTH.",
                )
        }
    }

    private fun validateQueryTimeout(
        seconds: Int?,
        errors: MutableList<ValidationError>,
    ) {
        if (seconds != null && seconds < 1) {
            errors +=
                error(
                    DatasourceErrorCodes.QUERY_TIMEOUT_INVALID,
                    "query_timeout_seconds",
                    "query_timeout_seconds, when set, must be an integer >= 1.",
                )
        }
    }

    /**
     * §3.3/§7A: `introspection_include_schemas` entries are exact schema names over the
     * **legal-identifier alphabet of the supported dialects** — lowercase letters, digits,
     * `_`, `$`, `#` (the union of what an unquoted identifier may contain: Postgres, MySQL,
     * H2 and DuckDB admit `_`/`$`; Oracle and SQL Server admit `_`/`$`/`#`; `_` stays legal
     * per the ratified 008 deviation — the documented use case exempts Oracle's
     * `APEX_REPORTING` via `apex_reporting`). Entries are lowercase post-normalization, so
     * uppercase sits outside the stored alphabet by construction.
     *
     * An ALLOWLIST, not the per-character wildcard denylist it replaces (R5 F7): the
     * denylist grew one character per review round (`*`, then `%`) while `?`, glob ranges
     * `[a-z]`, and pasted quoted identifiers still stored — each looking like it exempts a
     * family while exempting nothing, exactly the failure this rule exists to prevent. The
     * complement — "can match a real schema name" — closes the whole class at once. A blank
     * entry fails the alphabet too (empty matches `+` nothing), and normalization (which runs
     * before validation on every save/validate path) already dropped blank-after-trim entries,
     * so this branch fires only for direct raw-input callers.
     *
     * **Dotted entries are now legal (087).** `a1.sales` is a NAMESPACE, and on a dialect with
     * two browsable levels it is the only way to exempt one catalog's `sales` while leaving the
     * other's excluded. Before 087 the rule refused qualified entries on the grounds that they
     * "can never match a real schema as exact entries" — true while the matcher only ever saw a
     * bare schema name, and false now that it sees the whole namespace. A single segment still
     * matches the schema level on every dialect, so every stored entry keeps working.
     */
    private fun validateIntrospectionIncludeSchemas(
        datasource: Datasource,
        errors: MutableList<ValidationError>,
    ) {
        datasource.introspectionIncludeSchemas.forEach { entry ->
            if (!INCLUDE_SCHEMA_ENTRY_PATTERN.matches(entry)) {
                errors +=
                    propertiesError(
                        "introspection_include_schemas",
                        "introspection_include_schemas entries must be exact schema names — or dotted namespaces " +
                            "like 'catalog.schema' — over the legal-identifier alphabet of the supported dialects: " +
                            "letters, digits, `_`, `\$`, `#`, lowercase (normalized at save). " +
                            "'${entry.truncateForError()}' is not. Wildcards and quotes can never match a real " +
                            "schema as an exact entry.",
                    )
            }
        }
    }

    private fun validateProperties(
        datasource: Datasource,
        errors: MutableList<ValidationError>,
        buildTestPool: Boolean,
    ) {
        val props = datasource.properties
        // Per-key/structural property errors are collected separately so they can gate the full
        // test pool build: if a key is already known-bad, building the pool would only re-report
        // the same failure (buildHikariConfig throws on the same key), so the build runs only
        // when the individual checks passed — keeping the error list free of duplicates while
        // still catching the cross-field rules only HikariConfig.validate() knows.
        val propertyErrors = mutableListOf<ValidationError>()

        props.unknownNamespaces.forEach { ns ->
            propertyErrors +=
                propertiesError(
                    "properties.${ns.truncateForError()}",
                    "'${ns.truncateForError()}' is not a recognized properties namespace; " +
                        "only 'hikari', 'jdbc' and 'dialect' are allowed.",
                )
        }
        // Server-managed keys under either namespace are derived from the entity/adapter and
        // must never be supplied (§5). Under jdbc they are also an injection vector.
        serverManagedIn("hikari", props.hikari.keys, propertyErrors)
        serverManagedIn("jdbc", props.jdbc.keys, propertyErrors)
        // jdbc values are a flat string map; a nested map / list is not a driver property.
        props.jdbc.forEach { (key, value) ->
            if (value is Map<*, *> || value is Collection<*>) {
                propertyErrors +=
                    propertiesError(
                        "properties.jdbc.${key.truncateForError()}",
                        "jdbc property '${key.truncateForError()}' must be a scalar value, not a nested object.",
                    )
            }
        }
        // §5.6: properties.jdbc is validated against the SAME refusal union as the JDBC URL —
        // refusal sets, server-managed keys, credentials, AND the secret-valued suffix predicate.
        // Resolved from the dialect enum, so a non-conforming adapter cannot shrink it (fail
        // closed). Server-managed keys were already reported above with their own message;
        // excluded here to avoid a duplicate.
        //
        // Membership goes through RefusedPropertyKeys.isRefused, never a bare `in refused`: the
        // suffix predicate is unbounded over key names and so cannot be expressed as a set, and a
        // bare set test here is exactly how this carrier fell out of step with the URL guard —
        // `fooClientKey` was refused in the URL and accepted under properties.jdbc.
        val refused = RefusedPropertyKeys.forDialect(datasource.dialect, adapters(datasource.dialect))
        props.jdbc.keys
            .filter { RefusedPropertyKeys.isRefused(it, refused) && it.lowercase() !in RefusedPropertyKeys.SERVER_MANAGED }
            .forEach { key ->
                propertyErrors +=
                    propertiesError(
                        "properties.jdbc.${key.truncateForError()}",
                        "jdbc property '${key.truncateForError()}' is not permitted — it is a credential, or a " +
                            "code-execution / local-file / TLS-verification surface (§5.6).",
                    )
            }
        // §12.1 (087): `dialect.*` is TYPED, so the adapter validates it key by key instead of a
        // pool build discovering the problem. Resolved from the dialect enum like the refusal
        // union, and refusing the whole namespace by default — a dialect gains keys by declaring
        // them, never by an adapter forgetting to look. The 109 §B EMPTY rule runs first and
        // generically — see [emptyDialectPropertyErrors].
        propertyErrors += emptyDialectPropertyErrors(props.dialect)
        propertyErrors += adapters(datasource.dialect).validateDialectProperties(props.dialect).errors

        // Name each hikari key HikariCP rejects (unknown name / un-parseable value).
        props.hikari
            .filterKeys { it.lowercase() !in RefusedPropertyKeys.SERVER_MANAGED }
            .forEach { (key, value) -> probeHikariKey(key, value, propertyErrors) }
        // §5 RANGE rules over the catalogued pool keys (094). HikariCP enforces almost all of
        // its own floors by logging a WARN and OVERWRITING the value, so a row can store — and
        // a screen can show — a number the pool never uses. These refuse instead. Only keys the
        // per-key probe accepted are ranged: a non-numeric value is one problem, not two.
        val probeFailed = propertyErrors.mapTo(mutableSetOf()) { it.field }
        PoolSettings.validate(datasource, adapters(datasource.dialect)).forEach { violation ->
            val field = "properties.hikari.${violation.key.truncateForError()}"
            if (field !in probeFailed) propertyErrors += propertiesError(field, violation.message)
        }

        errors += propertyErrors

        // Driver presence gates the full test pool build (§10.3: checked before the build so a
        // missing driver reads as driver_not_loaded, not a confusing properties_invalid).
        if (!driverAvailable(datasource.dialect)) {
            errors +=
                error(
                    DatasourceErrorCodes.DRIVER_NOT_LOADED,
                    "dialect",
                    "The JDBC driver for dialect ${datasource.dialect.wire} is not on the classpath.",
                )
            return
        }
        if (propertyErrors.isEmpty() && buildTestPool) testPoolBuild(datasource, errors)
    }

    /**
     * 109 §B — the EMPTY rule, generic over every dialect and FIRST among the dialect checks:
     * a declared dialect property carrying an empty, whitespace-only or null value is refused
     * with its own catalogued code. An empty string is never a configuration — the incident was
     * `catalog.ref: ""` stored and read back as "not declared" everywhere downstream. Generic
     * on purpose: an adapter that forgets the check cannot reintroduce the hole, and a new
     * dialect inherits the rule at the boundary.
     */
    private fun emptyDialectPropertyErrors(dialect: Map<String, Any?>): List<ValidationError> =
        dialect
            .filterValues { it == null || (it is String && it.isBlank()) }
            .keys
            .map { key ->
                error(
                    DatasourceErrorCodes.PROPERTY_EMPTY,
                    "properties.dialect.${key.truncateForError()}",
                    "dialect property '${key.truncateForError()}' is declared with an empty value — " +
                        "remove the key to leave it unset; an empty string is never a configuration.",
                )
            }

    private fun serverManagedIn(
        namespace: String,
        keys: Set<String>,
        errors: MutableList<ValidationError>,
    ) {
        keys.filter { it.lowercase() in RefusedPropertyKeys.SERVER_MANAGED }.forEach { key ->
            errors +=
                propertiesError(
                    "properties.$namespace.${key.truncateForError()}",
                    "'${key.truncateForError()}' is server-managed and cannot be set under properties.$namespace.",
                )
        }
    }

    /**
     * Applies one hikari key in isolation so the failing key can be named (not just "invalid").
     *
     * `TooGenericExceptionCaught` is suppressed deliberately: HikariCP signals an unknown
     * property name and an un-parseable value both as bare `RuntimeException`s
     * (property-not-found, `NumberFormatException`, …), so catching the family IS the save-time
     * rejection signal (§5.4). The underlying message is surfaced in the error, not swallowed.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun probeHikariKey(
        key: String,
        value: Any?,
        errors: MutableList<ValidationError>,
    ) {
        try {
            HikariConfig(Properties().apply { setProperty(key, value?.toString() ?: "") })
        } catch (e: RuntimeException) {
            errors +=
                propertiesError(
                    "properties.hikari.${key.truncateForError()}",
                    "hikari property '${key.truncateForError()}' was rejected: " +
                        (e.message?.scrubbedForError() ?: "invalid"),
                )
        }
    }

    /**
     * Constructs the full pool with `initializationFailTimeout = -1` (§5.4 step 4): validates
     * cross-field `HikariConfig` rules and confirms a *constructible* pool without requiring a
     * reachable database. Closed immediately; nothing retained.
     *
     * `TooGenericExceptionCaught` is suppressed deliberately: `HikariConfig.validate()` and pool
     * construction throw bare `RuntimeException`s for every cross-field property defect, so
     * catching the family is the §5.4 constructibility gate. The underlying message is surfaced
     * in the error — scrubbed of credentials first (§6.1) — not swallowed.
     *
     * A `PUT` that omits the credential legitimately reaches here with `secret = null`, which
     * [AbstractDialectAdapter.buildHikariConfig] refuses (DS-SEC-10). The credential is never used
     * — `initializationFailTimeout = -1` means no connection is attempted — so an explicit,
     * obviously-synthetic [VALIDATION_ONLY_SECRET] is substituted rather than weakening the
     * pool-build contract with a silent empty string. [CredentialKind.NONE] is exempt: it has no
     * secret by definition, and substituting one would build a pool the runtime will not build.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun testPoolBuild(
        datasource: Datasource,
        errors: MutableList<ValidationError>,
    ) {
        val forBuild =
            if (datasource.secret == null && datasource.credentialKind != CredentialKind.NONE) {
                datasource.copy(secret = VALIDATION_ONLY_SECRET)
            } else {
                datasource
            }
        try {
            val config = adapters(datasource.dialect).buildHikariConfig(forBuild)
            config.initializationFailTimeout = TEST_POOL_NO_CONNECT
            HikariDataSource(config).close()
        } catch (e: RuntimeException) {
            errors +=
                propertiesError(
                    "properties",
                    "the connection pool could not be built: " +
                        (e.message?.scrubbedForError(datasource.secret) ?: "invalid properties"),
                )
        }
    }

    private fun error(
        code: String,
        field: String?,
        message: String,
    ) = ValidationError(code, field, message)

    private fun propertiesError(
        field: String,
        message: String,
    ) = ValidationError(DatasourceErrorCodes.PROPERTIES_INVALID, field, message)

    companion object {
        /** The grammar's bound ([DatasourceNameGrammar], #875): one definition, published for every caller. */
        const val MAX_NAME_LENGTH = DatasourceNameGrammar.MAX_LENGTH

        /**
         * The §3.3/§7A allowlist entry alphabet — legal unquoted-identifier characters across the
         * supported dialects, in the stored (lowercase, normalized) form, as one or more
         * dot-separated segments (087: a namespace, not just a schema). Every segment must be
         * non-empty, so `a.`, `.a` and `a..b` are still refused.
         */
        private val INCLUDE_SCHEMA_ENTRY_PATTERN = Regex("""^[a-z0-9_$#]+(\.[a-z0-9_$#]+)*$""")

        /** §5.4: negative initializationFailTimeout → pool constructs without connecting. */
        private const val TEST_POOL_NO_CONNECT = -1L

        /** The field a refused URL is reported under ([JdbcUrlGuard], the in-process form rules). */
        private const val JDBC_URL_FIELD = "jdbc_url"

        /**
         * Stand-in credential for the save-time pool build of a `PUT` that omits the credential.
         * Never reaches a socket (§5.4 builds with `initializationFailTimeout = -1`) and never
         * leaves this class; spelled so that any appearance in a log is unmistakably not a real
         * secret.
         */
        const val VALIDATION_ONLY_SECRET = "<validation-only-no-credential-supplied>"

        /**
         * Server-managed HikariCP keys (lowercased) — refused under both namespaces (§5, §5.6).
         *
         * Retained as the module's published name for the set; the single definition lives in
         * [RefusedPropertyKeys.SERVER_MANAGED], which the JDBC-URL guard shares.
         */
        val SERVER_MANAGED_KEYS: Set<String> get() = RefusedPropertyKeys.SERVER_MANAGED
    }
}
