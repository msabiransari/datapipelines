package co.datapipelines.datasources

import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.support.SqlArrayValue
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/**
 * A persisted `datasources` row (metadata-db §4.10). Carries the **encrypted** credential bytes
 * — [DatasourceRegistry] decrypts them only at pool build (§7.4), and no read path ever
 * surfaces them. `properties_json` is materialized back into [DatasourceProperties].
 *
 * [credentialEncrypted] is NULL exactly when [credentialKind] is [CredentialKind.NONE] (V13's
 * `chk_datasource_credential_present`): there is no credential, which is a different fact from
 * "we did not load it".
 *
 * `LongParameterList` is suppressed because the `datasources` table has 20 columns and this
 * object is its 1:1 row projection. Grouping them into sub-objects to satisfy the threshold
 * would put a shape in the code that does not exist in the schema, and the `RowMapper` would
 * then have to translate twice. The rule targets wide *behavioural* constructors; a table row
 * is the documented exception.
 */
@Suppress("LongParameterList")
class DatasourceRow(
    val name: String,
    val displayName: String,
    val description: String?,
    val dialect: Dialect,
    val jdbcUrl: String,
    val username: String?,
    /** §3.4 (V13): what [credentialEncrypted] holds. `password` for every pre-087 row. */
    val credentialKind: CredentialKind,
    /** The kind-agnostic encrypted blob (§7.1), or null for [CredentialKind.NONE]. */
    val credentialEncrypted: ByteArray?,
    val properties: DatasourceProperties,
    val queryTimeoutSeconds: Int?,
    val introspectionIncludeSchemas: List<String>,
    val isReadonly: Boolean,
    /** The OWNING workspace (V23 `owner_workspace_id`), or null for an instance datasource (D-R7). */
    val ownerWorkspaceId: UUID?,
    /** The owning workspace's name, joined at read time; null exactly when [ownerWorkspaceId] is null. */
    val workspaceName: String?,
    /**
     * The V9 last-connection-test outcome (§8.1B), or null when never probed — which is what
     * every pre-V9 row is, and the only reason this one row field carries a default: an
     * observation nobody has made yet has no value to state.
     */
    val lastTest: DatasourceTestOutcome? = null,
    val isDeleted: Boolean,
    val createdAt: Instant,
    val updatedAt: Instant,
    val createdBy: UUID,
) {
    /**
     * Projects to a [Datasource]; [secret] is the decrypted plaintext, or null for reads.
     *
     * **Normalize-on-read (050/R3, datasources.md §3.3):** every [RefusedPropertyKeys.SERVER_MANAGED]
     * key is stripped from `properties.hikari` HERE — the single boundary behind GET, PUT
     * revalidation and pool build (`loadWithCredential` reads through this mapper), so a row
     * written out of band (manual SQL, an older backup) can neither fail an unmodified
     * GET→PUT round-trip with a 400 nor flip the real pool flag at build time. The stored key
     * becomes inert everywhere at one point. Matching lowercases the candidate, exactly as
     * §5.6's refusal does — case is not a smuggling path here either.
     */
    fun toDatasource(secret: String? = null): Datasource =
        Datasource(
            name = name,
            displayName = displayName,
            description = description,
            dialect = dialect,
            jdbcUrl = jdbcUrl,
            username = username,
            credentialKind = credentialKind,
            secret = secret,
            queryTimeoutSeconds = queryTimeoutSeconds,
            properties = properties.copy(hikari = properties.hikari.filterKeys { it.lowercase() !in RefusedPropertyKeys.SERVER_MANAGED }),
            introspectionIncludeSchemas = introspectionIncludeSchemas,
            isReadonly = isReadonly,
            ownerWorkspaceId = ownerWorkspaceId,
            workspaceName = workspaceName,
            lastTest = lastTest,
        )
}

/**
 * #583 — one dialect's slice of the visible set ([DatasourceRepository.visibleCounts]): the
 * dialect's total and its partition into the three last-test outcomes. The three outcomes sum
 * to [total]; a dialect the workspace cannot see has no row at all.
 */
data class DatasourceDialectCounts(
    val dialect: Dialect,
    val total: Long,
    val testedOk: Long,
    val testedFailed: Long,
    val neverTested: Long,
)

/** #583 — one "recently added to this workspace" row: the grant that made a datasource visible, and when. */
data class DatasourceRecentGrant(
    val name: String,
    val grantedAt: Instant,
)

/**
 * `NamedParameterJdbcTemplate` access to `datasources` (metadata-db §4.10 / §6). No JPA, no
 * Hibernate (module-structure §8.1): every query is explicit, parameterized SQL — the
 * credential + metadata surface is fully parameterized, so there is no string-built SQL to
 * inject into. Schema creation belongs to `app`'s Flyway alone; nothing here alters a table.
 *
 * `updated_at` is application-maintained (metadata-db §2): every UPDATE sets it in its own SET
 * clause. `duplicate_name` is the primary-key violation translated to the catalog code — the
 * database is the only atomic authority on name uniqueness (same pattern as `PipelineRepository`).
 */
class DatasourceRepository(
    private val jdbc: NamedParameterJdbcTemplate,
    private val objectMapper: ObjectMapper = DEFAULT_MAPPER,
    /**
     * #841 (G0) — every definition write ([create], [update], [updateCredential], [softDelete]) runs under the
     * datasource's prerequisite key and its affected workspaces, in one metadata transaction (joined when the caller
     * has one: the registry's save holds it across its read, validation and write). [recordTestOutcome] stays
     * outside — an observation, not a consent fact. [DatasourceWriteGuarding.UNGUARDED] is the unit-test default.
     */
    val writes: DatasourceWriteGuarding = DatasourceWriteGuarding.UNGUARDED,
) {
    /** The live (non-deleted) row for [name], or null. */
    fun findByName(name: String): DatasourceRow? =
        jdbc.query("$SELECT_COLUMNS WHERE d.name = :name AND d.is_deleted = FALSE", mapOf("name" to name), mapper()).singleOrNull()

    /**
     * #1352 (P6 A3) — single-statement live, workspace-visible, incarnation-pinned lookup joined with
     * `public.pages_source_certifications` presence for `(d.incarnation_id, d.generation)`.
     *
     * Loads the full row (including `credential_encrypted` and connection properties) in the same statement so
     * the metadata connection is released before any customer pool build, acquisition, or query. Throws if the
     * certification register is absent, unreadable, or the query times out.
     */
    fun findCertifiedVisibleByIncarnation(
        name: String,
        workspaceId: UUID,
        expectedIncarnationId: UUID,
        timeoutSeconds: Int? = null,
    ): QualifiedDatasourceRow? {
        val sql =
            """
            SELECT $COLUMNS,
                   d.incarnation_id,
                   d.generation,
                   EXISTS (
                       SELECT 1
                         FROM public.pages_source_certifications c
                        WHERE c.incarnation_id = d.incarnation_id
                          AND c.generation = d.generation
                   ) AS is_certified
              FROM datasources d
              LEFT JOIN workspaces w ON w.id = d.owner_workspace_id
             WHERE d.name = ?
               AND d.is_deleted = FALSE
               AND EXISTS (
                   SELECT 1
                     FROM datasource_workspaces g
                    WHERE g.datasource_name = d.name
                      AND g.workspace_id = ?
               )
               AND d.incarnation_id = ?
            """.trimIndent()
        return jdbc.jdbcOperations.execute(
            org.springframework.jdbc.core.ConnectionCallback { conn ->
                conn.prepareStatement(sql).use { ps ->
                    if (timeoutSeconds != null && timeoutSeconds > 0) ps.queryTimeout = timeoutSeconds
                    ps.setString(1, name)
                    ps.setObject(2, workspaceId)
                    ps.setObject(3, expectedIncarnationId)
                    ps.executeQuery().use { rs ->
                        if (!rs.next()) {
                            null
                        } else {
                            QualifiedDatasourceRow(
                                row = mapper().mapRow(rs, 0),
                                incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                                generation = rs.getLong("generation"),
                                certified = rs.getBoolean("is_certified"),
                            )
                        }
                    }
                }
            },
        )
    }

    /**
     * #1352 (P6 A3) — single-statement batch lookup for scoped metadata certification checks (P7 sitemap &
     * P8 site status). Returns live workspace-visible rows among [names] with their current `(incarnation_id, generation)`
     * and certification presence. Skips the register completely when [names] is empty.
     */
    fun findLiveCertificationsVisible(
        workspaceId: UUID,
        names: Collection<String>,
        timeoutSeconds: Int? = null,
    ): List<LiveCertificationRow> {
        val distinctNames = names.distinct()
        if (distinctNames.isEmpty()) return emptyList()
        val sql =
            """
            SELECT d.name,
                   d.incarnation_id,
                   d.generation,
                   EXISTS (
                       SELECT 1
                         FROM public.pages_source_certifications c
                        WHERE c.incarnation_id = d.incarnation_id
                          AND c.generation = d.generation
                   ) AS is_certified
              FROM datasources d
             WHERE d.name = ANY(?)
               AND d.is_deleted = FALSE
               AND EXISTS (
                   SELECT 1
                     FROM datasource_workspaces g
                    WHERE g.datasource_name = d.name
                      AND g.workspace_id = ?
               )
            """.trimIndent()
        return jdbc.jdbcOperations.execute(
            org.springframework.jdbc.core.ConnectionCallback { conn ->
                conn.prepareStatement(sql).use { ps ->
                    if (timeoutSeconds != null && timeoutSeconds > 0) ps.queryTimeout = timeoutSeconds
                    val array = conn.createArrayOf("text", distinctNames.toTypedArray())
                    try {
                        ps.setArray(1, array)
                        ps.setObject(2, workspaceId)
                        ps.executeQuery().use { rs ->
                            val rows = mutableListOf<LiveCertificationRow>()
                            while (rs.next()) {
                                rows +=
                                    LiveCertificationRow(
                                        name = rs.getString("name"),
                                        incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                                        generation = rs.getLong("generation"),
                                        certified = rs.getBoolean("is_certified"),
                                    )
                            }
                            rows
                        }
                    } finally {
                        runCatching { array.free() }
                    }
                }
            },
        )
    }

    /**
     * The live (non-deleted) `is_readonly` flag under [name], or **null when no live row exists**
     * (020 F7). The executor's readonly backstop asks this question once per write-shaped node
     * execution, so it reads the flag and nothing else: no credential ciphertext crosses the
     * wire, and the two `properties_json` parses a full-row fetch would do never run. `null` is
     * unambiguous — `is_readonly` is `NOT NULL` (V4), so an absent row is the only null there is.
     */
    fun isReadonly(name: String): Boolean? =
        jdbc
            .queryForList(
                "SELECT d.is_readonly FROM datasources d WHERE d.name = :name AND d.is_deleted = FALSE",
                mapOf("name" to name),
                Boolean::class.java,
            ).singleOrNull()

    /** Whether a live datasource exists under [name]. */
    fun exists(name: String): Boolean =
        jdbc
            .queryForObject(
                "SELECT EXISTS(SELECT 1 FROM datasources WHERE name = :name AND is_deleted = FALSE)",
                mapOf("name" to name),
                Boolean::class.java,
            ) ?: false

    /**
     * Whether ANY row holds [name] — soft-deleted included. `name` is the primary key
     * (metadata-db §4.10), so a soft-deleted name is permanently taken; bootstrap registration
     * (datasources §8A) asks this rather than [exists] so it treats a soft-deleted row as
     * present and skips it, instead of taking the create branch into a PK violation.
     */
    fun existsIncludingDeleted(name: String): Boolean =
        jdbc
            .queryForObject(
                "SELECT EXISTS(SELECT 1 FROM datasources WHERE name = :name)",
                mapOf("name" to name),
                Boolean::class.java,
            ) ?: false

    /** Every live datasource, name order; optionally narrowed to one [dialect]. No workspace filter — see [findAllVisible]. */
    fun findAll(dialect: Dialect? = null): List<DatasourceRow> {
        val filter = if (dialect == null) "" else " AND d.dialect = :dialect"
        return jdbc.query(
            "$SELECT_COLUMNS WHERE d.is_deleted = FALSE$filter ORDER BY d.name",
            mapOf("dialect" to dialect?.wire),
            mapper(),
        )
    }

    /**
     * Every datasource GRANTED to [workspaceId] (RBAC design §4, D-R7), name order. The
     * predicate lives in the SQL — never a controller-side post-filter — so paging totals
     * count exactly what the principal can see (a post-filter leaks via paging counts).
     */
    fun findAllVisible(
        workspaceId: UUID,
        dialect: Dialect? = null,
    ): List<DatasourceRow> {
        val dialectFilter = if (dialect == null) "" else " AND d.dialect = :dialect"
        return jdbc.query(
            """
            $SELECT_COLUMNS
             WHERE d.is_deleted = FALSE AND $GRANTED_PREDICATE$dialectFilter
             ORDER BY d.name
            """.trimIndent(),
            MapSqlParameterSource().addValue("workspaceId", workspaceId).addValue("dialect", dialect?.wire),
            mapper(),
        )
    }

    /**
     * The live row for [name] when GRANTED to [workspaceId], else null — an UNGRANTED
     * datasource is invisible, not forbidden (D-R5/D-R7): by-name access behaves exactly as
     * not-found. [findByName] stays unfiltered for the name-keyed internal paths (save, pool
     * build, D10 live read), which run after authorization rather than instead of it.
     */
    fun findVisibleByName(
        name: String,
        workspaceId: UUID,
    ): DatasourceRow? =
        jdbc
            .query(
                """
                $SELECT_COLUMNS
                 WHERE d.is_deleted = FALSE AND d.name = :name AND $GRANTED_PREDICATE
                """.trimIndent(),
                MapSqlParameterSource().addValue("name", name).addValue("workspaceId", workspaceId),
                mapper(),
            ).singleOrNull()

    /**
     * #583 — the visible set's counts per dialect, ONE statement, the same predicate as
     * [findAllVisible]: a dialect absent from the result has no visible datasources, and the
     * three test outcomes partition each dialect's total (`FILTER` over the three-valued
     * `last_test_ok` — never probed is its own bucket, not a zero).
     */
    fun visibleCounts(workspaceId: UUID): List<DatasourceDialectCounts> =
        jdbc.query(
            """
            SELECT d.dialect,
                   COUNT(*) AS total,
                   COUNT(*) FILTER (WHERE d.last_test_ok IS TRUE) AS tested_ok,
                   COUNT(*) FILTER (WHERE d.last_test_ok IS FALSE) AS tested_failed,
                   COUNT(*) FILTER (WHERE d.last_test_ok IS NULL) AS never_tested
              FROM datasources d
             WHERE d.is_deleted = FALSE AND $GRANTED_PREDICATE
             GROUP BY d.dialect
             ORDER BY d.dialect
            """.trimIndent(),
            MapSqlParameterSource("workspaceId", workspaceId),
        ) { rs, _ ->
            DatasourceDialectCounts(
                dialect = Dialect.fromWire(rs.getString("dialect")),
                total = rs.getLong("total"),
                testedOk = rs.getLong("tested_ok"),
                testedFailed = rs.getLong("tested_failed"),
                neverTested = rs.getLong("never_tested"),
            )
        }

    /**
     * #583 — the datasources most recently GRANTED to [workspaceId], newest first, name order
     * breaking a same-instant tie. Reads the GRANT rows (that is what "added to this workspace"
     * means) joined to live datasources, so a soft-deleted datasource drops off the list; the
     * workspace index on `datasource_workspaces` carries the WHERE.
     */
    fun recentGrants(
        workspaceId: UUID,
        limit: Int = 5,
    ): List<DatasourceRecentGrant> =
        jdbc.query(
            """
            SELECT g.datasource_name AS name, g.granted_at
              FROM datasource_workspaces g
              JOIN datasources d ON d.name = g.datasource_name
             WHERE g.workspace_id = :workspaceId AND d.is_deleted = FALSE
             ORDER BY g.granted_at DESC, g.datasource_name ASC
             LIMIT :limit
            """.trimIndent(),
            MapSqlParameterSource().addValue("workspaceId", workspaceId).addValue("limit", limit),
        ) { rs, _ ->
            DatasourceRecentGrant(
                name = rs.getString("name"),
                grantedAt = rs.getObject("granted_at", OffsetDateTime::class.java).toInstant(),
            )
        }

    /** Inserts a new datasource, returning the stored row. Maps a PK collision to duplicate_name. */
    fun create(
        datasource: Datasource,
        credentialEncrypted: ByteArray?,
        createdBy: UUID,
    ): DatasourceRow =
        writes.definition(datasource.name, listOf(datasource.ownerWorkspaceId)) {
            mappingDuplicateName(datasource.name) {
                jdbc.query(INSERT_SQL, insertParams(datasource, credentialEncrypted, createdBy), mapper()).single()
            }
        }

    /**
     * Updates a live datasource in place, returning the stored row, or null when no live row has
     * this name. `name` is never updated (immutable, §11.1). When [credentialEncrypted] is null
     * the existing credential is KEPT (a PUT that omits it) — except for
     * [CredentialKind.NONE], where null is the credential and the column is cleared, which is
     * why the branch reads the KIND and not just the argument. `is_readonly`
     * and `owner_workspace_id` update to the entity's values — the D8-gated flag writes cross the
     * registry save boundary, which is what makes a flip reach the pool (see INSERT_SQL's note).
     */
    fun update(
        datasource: Datasource,
        credentialEncrypted: ByteArray?,
    ): DatasourceRow? {
        val params =
            MapSqlParameterSource()
                .addValue("name", datasource.name)
                .addValue("displayName", datasource.displayName)
                .addValue("description", datasource.description)
                .addValue("dialect", datasource.dialect.wire)
                .addValue("jdbcUrl", datasource.jdbcUrl)
                .addValue("username", datasource.username)
                .addValue("credentialKind", datasource.credentialKind.wire)
                .addValue("propertiesJson", propertiesJson(datasource.properties))
                .addValue("queryTimeoutSeconds", datasource.queryTimeoutSeconds)
                .addValue("introspectionIncludeSchemas", includeSchemasJson(datasource))
                .addValue("isReadonly", datasource.isReadonly)
                .addValue("ownerWorkspaceId", datasource.ownerWorkspaceId)
                .addValue("credentialEncrypted", credentialEncrypted)
        // NONE writes its NULL; every other kind keeps the stored blob when the caller sent none.
        val writesCredential = credentialEncrypted != null || datasource.credentialKind == CredentialKind.NONE
        val sql = if (writesCredential) UPDATE_WITH_CREDENTIAL_SQL else UPDATE_KEEP_CREDENTIAL_SQL
        return writes.definition(datasource.name, listOf(datasource.ownerWorkspaceId)) {
            jdbc.query(sql, params, mapper()).singleOrNull()
        }
    }

    /**
     * Records the outcome of a connection test on the live row (V9; §8.1B, 061/T84). False
     * when no live row has this name.
     *
     * **`updated_at` is deliberately NOT touched.** A test outcome is an observation ABOUT the
     * datasource, not a change TO it — and §8A.3 rule 1 promises an operator's row survives a
     * restart byte-untouched, a promise that stays mechanically checkable only while the
     * definition columns (`updated_at` among them) hold still when a probe runs. The three
     * `last_test_*` columns are the single, documented exception to "every UPDATE sets
     * updated_at" (metadata-db §2), for exactly that reason. For the same reason the V59 `generation` does not
     * advance here (#874, record §15.1: observations are excluded from the graph's fingerprint).
     *
     * Nothing here can leak a credential: [DatasourceTestOutcome.message] arrives already
     * scrubbed from the probe (`DefaultDatasourceRegistry.failedProbe`).
     */
    fun recordTestOutcome(
        name: String,
        outcome: DatasourceTestOutcome,
    ): Boolean =
        jdbc.update(
            """
            UPDATE datasources
               SET last_test_at = :testedAt, last_test_ok = :ok, last_test_message = :message
             WHERE name = :name AND is_deleted = FALSE
            """.trimIndent(),
            MapSqlParameterSource()
                .addValue("name", name)
                .addValue("testedAt", OffsetDateTime.ofInstant(outcome.testedAt, ZoneOffset.UTC))
                .addValue("ok", outcome.ok)
                .addValue("message", outcome.message),
        ) > 0

    /**
     * Replaces ONLY the stored credential of the live row (§8A.3 rule 3, 061/T84). False when
     * no live row has this name.
     *
     * The narrowness is the contract, not an optimization: rule 3 exists inside rule 1's
     * "never update" guarantee, so the one column whose staleness broke the demo is the one
     * column it may write. Display name, URL, username, properties, timeouts, the readonly
     * flag and the workspace binding are the operator's, and a resync does not get to have an
     * opinion about them. `updated_at` DOES move here — unlike [recordTestOutcome], this is a
     * real change to the datasource, so the V59 `generation` advances by one too (record §15.1: a credential change is
     * a protected local generation, never a credential-derived digest).
     */
    fun updateCredential(
        name: String,
        credentialEncrypted: ByteArray,
    ): Boolean =
        writes.definition(name) {
            jdbc.update(
                """
                UPDATE datasources
                   SET credential_encrypted = :credentialEncrypted, updated_at = NOW(), generation = generation + 1
                 WHERE name = :name AND is_deleted = FALSE
                """.trimIndent(),
                MapSqlParameterSource().addValue("name", name).addValue("credentialEncrypted", credentialEncrypted),
            ) > 0
        }

    /**
     * Every live datasource's name and `updated_at` — the §5.7 reconcile's whole input (094).
     *
     * Two columns, no credential, no JSONB: the reconcile asks one question ("did the row my
     * pool was built from move?") and this is the narrowest read that answers it, cheap enough
     * to run on every (re)subscription. A name ABSENT from the result is a soft-deleted or
     * vanished row, which retires its pool exactly like a changed one.
     */
    fun liveRowVersions(): Map<String, Instant> =
        jdbc
            .query(
                "SELECT name, updated_at FROM datasources WHERE is_deleted = FALSE",
                MapSqlParameterSource(),
            ) { rs, _ ->
                rs.getString("name") to rs.getObject("updated_at", OffsetDateTime::class.java).toInstant()
            }.toMap()

    /**
     * Soft-deletes [name]; false when nothing live existed. The row (and its name) survive, and so does its V59
     * incarnation; the generation advances by one (visibility ends — an identity fact, record §15.1).
     */
    fun softDelete(name: String): Boolean =
        writes.definition(name) {
            jdbc.update(
                "UPDATE datasources SET is_deleted = TRUE, updated_at = NOW(), generation = generation + 1 " +
                    "WHERE name = :name AND is_deleted = FALSE",
                mapOf("name" to name),
            ) > 0
        }

    /**
     * #874 (V59) — the identity facts of the row under [name], soft-deleted rows included, or null when no row holds
     * the name. For tests and diagnostics; the graph reads [findVisibleGraphFacts] / [findLiveGraphFacts].
     */
    fun findIncarnation(name: String): Incarnation? =
        jdbc
            .query(
                "SELECT incarnation_id, generation, is_deleted FROM datasources WHERE name = :name",
                mapOf("name" to name),
            ) { rs, _ ->
                Incarnation(
                    incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                    generation = rs.getLong("generation"),
                    isDeleted = rs.getBoolean("is_deleted"),
                )
            }.singleOrNull()

    /**
     * #874 G3 (record §7.1, §12) — the graph facts of the live datasources among [names] GRANTED to [workspaceId]: ONE
     * statement whatever the number of names, the list bound as one array parameter (`= ANY(:names)`), the same
     * visibility predicate as [findAllVisible]. A name that is absent, soft-deleted or not granted is simply not
     * returned — the caller cannot tell the three apart, by design (§12: hidden and missing are one outcome).
     *
     * #523 r16 (D68): the promotion planner's walk counts the preparation of the names — [name] is told each name before
     * it is placed in the bound array — and reads its clock with [check] after the array is built and immediately before
     * the statement, so an expired walk issues none. Null (every other caller) binds the names exactly as before.
     */
    fun findVisibleGraphFacts(
        names: Collection<String>,
        workspaceId: UUID,
        name: (() -> Unit)? = null,
        check: (() -> Unit)? = null,
        row: () -> Unit = {},
    ): List<DatasourceGraphFacts> =
        if (names.isEmpty()) {
            emptyList()
        } else {
            val bound = textArray(names, name)
            check?.invoke()
            jdbc.query(
                "$GRAPH_FACTS_SELECT WHERE d.is_deleted = FALSE AND d.name = ANY(:names) AND $GRANTED_PREDICATE",
                MapSqlParameterSource().addValue("names", bound).addValue("workspaceId", workspaceId),
                graphFactsMapper(row),
            )
        }

    /**
     * #874 G3 — [findVisibleGraphFacts] without the grant predicate: the live datasources among [names], for the
     * super-admin inventory authority (§12 "Super admin: Native READ"), asked only for the requested names — never
     * [findAll]'s whole inventory. ONE statement, the names bound as one array parameter. #523 r16: [name] and [check] as
     * [findVisibleGraphFacts] reads them.
     */
    fun findLiveGraphFacts(
        names: Collection<String>,
        name: (() -> Unit)? = null,
        check: (() -> Unit)? = null,
        row: () -> Unit = {},
    ): List<DatasourceGraphFacts> =
        if (names.isEmpty()) {
            emptyList()
        } else {
            val bound = textArray(names, name)
            check?.invoke()
            jdbc.query(
                "$GRAPH_FACTS_SELECT WHERE d.is_deleted = FALSE AND d.name = ANY(:names)",
                MapSqlParameterSource().addValue("names", bound),
                graphFactsMapper(row),
            )
        }

    /**
     * The names as one `text[]` parameter. With no [name] callback: `toTypedArray`, as before. With one (#523 r16 D68):
     * the array is filled in one pass that tells [name] each element before it is placed. Either way the vararg spread
     * then copies the filled array once (`SqlArrayValue` takes a vararg; the copy is one bounded batch of at most
     * `max-resolve-batch-size` names, ScheduleRepository precedent) — a D50.3 step between the pass's last unit and the
     * caller's [findVisibleGraphFacts] `check`.
     */
    @Suppress("SpreadOperator")
    private fun textArray(
        values: Collection<String>,
        name: (() -> Unit)? = null,
    ): SqlArrayValue {
        val filled =
            if (name == null) {
                values.toTypedArray()
            } else {
                val each = values.iterator()
                Array(values.size) {
                    name()
                    each.next()
                }
            }
        return SqlArrayValue("text", *filled)
    }

    /**
     * The ONE construction site of [DatasourceGraphFacts]: its identity facts come from the stored row only. #523 r12:
     * [row] is told each row before it is mapped (the promotion planner's walk counts it as one unit of its work); the
     * graph reads' callers pass nothing.
     */
    private fun graphFactsMapper(row: () -> Unit): RowMapper<DatasourceGraphFacts> =
        RowMapper { rs: ResultSet, _: Int ->
            row()
            DatasourceGraphFacts(
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                dialect = Dialect.fromWire(rs.getString("dialect")),
                isReadonly = rs.getBoolean("is_readonly"),
                incarnationId = rs.getObject("incarnation_id", UUID::class.java),
                generation = rs.getLong("generation"),
            )
        }

    private fun insertParams(
        datasource: Datasource,
        credentialEncrypted: ByteArray?,
        createdBy: UUID,
    ) = MapSqlParameterSource()
        .addValue("name", datasource.name)
        .addValue("displayName", datasource.displayName)
        .addValue("description", datasource.description)
        .addValue("dialect", datasource.dialect.wire)
        .addValue("jdbcUrl", datasource.jdbcUrl)
        .addValue("username", datasource.username)
        .addValue("credentialKind", datasource.credentialKind.wire)
        .addValue("credentialEncrypted", credentialEncrypted)
        .addValue("propertiesJson", propertiesJson(datasource.properties))
        .addValue("queryTimeoutSeconds", datasource.queryTimeoutSeconds)
        .addValue("introspectionIncludeSchemas", includeSchemasJson(datasource))
        .addValue("isReadonly", datasource.isReadonly)
        .addValue("ownerWorkspaceId", datasource.ownerWorkspaceId)
        .addValue("createdBy", createdBy)

    /**
     * The §5 `properties` object, verbatim — and **`{}` when both namespaces are empty**
     * (metadata-db §4.10 gives the column that default). Writing `{"hikari":{},"jdbc":{}}` for a
     * datasource that set no properties would make the stored document differ from both the
     * request body and the column default, so a `properties_json = '{}'` query would miss rows
     * that have no properties. Absent namespaces round-trip back through
     * [DatasourceProperties.fromRaw] as empty maps, so nothing is lost.
     */
    private fun propertiesJson(properties: DatasourceProperties): String {
        val namespaces =
            buildMap<String, Map<String, Any?>> {
                if (properties.hikari.isNotEmpty()) put("hikari", properties.hikari)
                if (properties.jdbc.isNotEmpty()) put("jdbc", properties.jdbc)
                if (properties.dialect.isNotEmpty()) put("dialect", properties.dialect)
            }
        return objectMapper.writeValueAsString(namespaces)
    }

    private fun mapper(): RowMapper<DatasourceRow> =
        RowMapper { rs: ResultSet, _: Int ->
            DatasourceRow(
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                description = rs.getString("description"),
                dialect = Dialect.fromWire(rs.getString("dialect")),
                jdbcUrl = rs.getString("jdbc_url"),
                username = rs.getString("username"),
                credentialKind = CredentialKind.fromWire(rs.getString("credential_kind")),
                credentialEncrypted = rs.getBytes("credential_encrypted"),
                properties = readProperties(rs.getString("properties_json")),
                queryTimeoutSeconds = rs.getObject("query_timeout_seconds") as? Int,
                introspectionIncludeSchemas = readIncludeSchemas(rs.getString("introspection_include_schemas_json")),
                isReadonly = rs.getBoolean("is_readonly"),
                ownerWorkspaceId = rs.getObject("owner_workspace_id", UUID::class.java),
                workspaceName = rs.getString("workspace_name"),
                lastTest = readLastTest(rs),
                isDeleted = rs.getBoolean("is_deleted"),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                createdBy = rs.getObject("created_by", UUID::class.java),
            )
        }

    /**
     * The V9 last-test triple as one value, or null when the datasource has never been probed
     * (§8.1B). `last_test_at` is the discriminator: the three columns are written together in
     * one statement, so a row with a timestamp has an outcome and a row without has none —
     * `last_test_message` is legitimately NULL on a success with no server version, which is
     * why it cannot be the discriminator.
     */
    private fun readLastTest(rs: ResultSet): DatasourceTestOutcome? {
        val testedAt = rs.getObject("last_test_at", OffsetDateTime::class.java) ?: return null
        return DatasourceTestOutcome(
            testedAt = testedAt.toInstant(),
            ok = rs.getBoolean("last_test_ok"),
            message = rs.getString("last_test_message"),
        )
    }

    /**
     * The §7A allowlist as stored: the `[]` column default (metadata-db §4.10) reads as the
     * empty list — absent and empty are the same behavior. Entries arrive already
     * normalized from the registry's save boundary; the save-time validator has already
     * rejected pattern entries.
     */
    private fun includeSchemasJson(datasource: Datasource): String = objectMapper.writeValueAsString(datasource.introspectionIncludeSchemas)

    private fun readIncludeSchemas(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        // The read-boundary normalization (§3.3): restore and manual JSONB edits write rows
        // without crossing the registry's save boundary, and an unnormalized entry silently
        // exempts nothing — normalize here so no row can sit inert.
        return Datasource.normalizeIncludeSchemas(objectMapper.readValue(json, List::class.java).filterIsInstance<String>())
    }

    private fun readProperties(json: String?): DatasourceProperties {
        if (json.isNullOrBlank()) return DatasourceProperties()
        val raw: Map<String, Any?> = objectMapper.readValue(json)
        return DatasourceProperties.fromRaw(raw)
    }

    private fun <T> mappingDuplicateName(
        name: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: DuplicateKeyException) {
            if (e.mostSpecificCause.message?.contains(NAME_CONSTRAINT) != true) throw e
            throw DatapipelinesException(
                code = DatasourceErrorCodes.DUPLICATE_NAME,
                message = "A datasource named '${name.truncateForError()}' already exists.",
                details = mapOf("name" to name.truncateForError()),
                cause = e,
            )
        }

    private companion object {
        val DEFAULT_MAPPER: ObjectMapper = jacksonObjectMapper()

        /** The implicit index behind the `name` primary key (metadata-db §4.10). */
        const val NAME_CONSTRAINT = "datasources_pkey"

        const val COLUMNS =
            "d.name, d.display_name, d.description, d.dialect, d.jdbc_url, d.username, " +
                "d.credential_kind, d.credential_encrypted, " +
                "d.properties_json, d.query_timeout_seconds, d.introspection_include_schemas_json, " +
                "d.is_readonly, d.owner_workspace_id, w.name AS workspace_name, " +
                "d.last_test_at, d.last_test_ok, d.last_test_message, " +
                "d.is_deleted, d.created_at, d.updated_at, d.created_by"

        /**
         * Every read joins `workspaces` for the additive `workspace` name — LEFT, because an
         * INSTANCE datasource (no owning workspace, D-R7) has NULL there.
         */
        const val SELECT_COLUMNS =
            "SELECT $COLUMNS FROM datasources d LEFT JOIN workspaces w ON w.id = d.owner_workspace_id"

        /** #874 — the graph facts' six columns: nothing of the connection, the owner or the grants. */
        const val GRAPH_FACTS_SELECT =
            "SELECT d.name, d.display_name, d.dialect, d.is_readonly, d.incarnation_id, d.generation FROM datasources d"

        /**
         * The visibility predicate (D-R7): a datasource is visible to a workspace exactly when
         * a GRANT row says so. "Global" is gone — the V23 backfill turned every former
         * `workspace_id IS NULL` row into one grant per existing workspace, so nothing that
         * was visible yesterday stopped being visible, and nothing is visible by default any
         * more.
         *
         * An `EXISTS` sub-select rather than a join: a datasource granted to N workspaces must
         * not multiply its own row N times in a listing, and `EXISTS` also lets the SQL keep
         * the predicate where paging counts it (a controller-side post-filter leaks the hidden
         * set through the totals).
         */
        const val GRANTED_PREDICATE =
            "EXISTS (SELECT 1 FROM datasource_workspaces g " +
                "WHERE g.datasource_name = d.name AND g.workspace_id = :workspaceId)"

        /**
         * `is_readonly` and `owner_workspace_id` are written on INSERT and UPDATE both — the
         * surfaces slice's flag writes (workspaces design §6/D8) cross the registry's save
         * boundary, which evicts the pool on every update so a `readonly` flip takes effect
         * at the next pool build. The D8 gates (who may flip what) live at the web surface;
         * this module persists what it is handed. Bootstrap registration names neither
         * global (NULL) nor readonly=true specially — its values flow through unchanged.
         *
         * INSERT is a data-modifying CTE (the `WorkspaceRepository.create` precedent): the
         * RETURNING row is re-read through the workspace join so the stored row carries the
         * additive `workspace_name` exactly like every other read.
         */
        val INSERT_SQL =
            """
            WITH inserted AS (
                INSERT INTO datasources
                    (name, display_name, description, dialect, jdbc_url, username,
                     credential_kind, credential_encrypted,
                     properties_json, query_timeout_seconds, introspection_include_schemas_json,
                     is_readonly, owner_workspace_id, created_by)
                VALUES
                    (:name, :displayName, :description, :dialect, :jdbcUrl, :username,
                     :credentialKind, :credentialEncrypted,
                     CAST(:propertiesJson AS jsonb), :queryTimeoutSeconds,
                     CAST(:introspectionIncludeSchemas AS jsonb), :isReadonly, :ownerWorkspaceId, :createdBy)
                RETURNING name, display_name, description, dialect, jdbc_url, username, credential_kind, credential_encrypted,
                    properties_json, query_timeout_seconds, introspection_include_schemas_json,
                    is_readonly, owner_workspace_id, last_test_at, last_test_ok, last_test_message,
                    is_deleted, created_at, updated_at, created_by
            )
            SELECT d.name, d.display_name, d.description, d.dialect, d.jdbc_url, d.username, d.credential_kind, d.credential_encrypted,
                   d.properties_json, d.query_timeout_seconds, d.introspection_include_schemas_json,
                   d.is_readonly, d.owner_workspace_id, w.name AS workspace_name,
                   d.last_test_at, d.last_test_ok, d.last_test_message,
                   d.is_deleted, d.created_at, d.updated_at, d.created_by
              FROM inserted d LEFT JOIN workspaces w ON w.id = d.owner_workspace_id
            """.trimIndent()

        val UPDATE_WITH_CREDENTIAL_SQL = updateSql(includeCredential = true)
        val UPDATE_KEEP_CREDENTIAL_SQL = updateSql(includeCredential = false)

        /**
         * The UPDATE is a data-modifying CTE for the same reason as [INSERT_SQL]: Postgres
         * `RETURNING` cannot join, so the CTE's row is re-read through the workspace join and
         * the stored row carries `workspace_name` exactly like every other read. (Postgres
         * also rejects `UPDATE datasources d` aliases — the alias lives on the CTE.)
         *
         * #874 — every definition update advances the V59 `generation` by one, inside the caller's G0-guarded section
         * (the `writes.definition` block [update] runs in); the RETURNING list does not carry it ([DatasourceRow] has
         * no identity field — only [findVisibleGraphFacts]/[findLiveGraphFacts] read it).
         */
        private fun updateSql(includeCredential: Boolean): String {
            val credentialClause =
                if (includeCredential) "credential_encrypted = :credentialEncrypted,\n                       " else ""
            return """
                WITH updated AS (
                    UPDATE datasources
                       SET display_name = :displayName,
                           description = :description,
                           dialect = :dialect,
                           jdbc_url = :jdbcUrl,
                           username = :username,
                           credential_kind = :credentialKind,
                           ${credentialClause}properties_json = CAST(:propertiesJson AS jsonb),
                           query_timeout_seconds = :queryTimeoutSeconds,
                           introspection_include_schemas_json = CAST(:introspectionIncludeSchemas AS jsonb),
                           is_readonly = :isReadonly,
                           owner_workspace_id = :ownerWorkspaceId,
                           updated_at = NOW(),
                           generation = generation + 1
                     WHERE name = :name AND is_deleted = FALSE
                    RETURNING name, display_name, description, dialect, jdbc_url, username, credential_kind, credential_encrypted,
                        properties_json, query_timeout_seconds, introspection_include_schemas_json,
                        is_readonly, owner_workspace_id, last_test_at, last_test_ok, last_test_message,
                        is_deleted, created_at, updated_at, created_by
                )
                SELECT d.name, d.display_name, d.description, d.dialect, d.jdbc_url, d.username, d.credential_kind, d.credential_encrypted,
                       d.properties_json, d.query_timeout_seconds, d.introspection_include_schemas_json,
                       d.is_readonly, d.owner_workspace_id, w.name AS workspace_name,
                       d.last_test_at, d.last_test_ok, d.last_test_message,
                       d.is_deleted, d.created_at, d.updated_at, d.created_by
                  FROM updated d LEFT JOIN workspaces w ON w.id = d.owner_workspace_id
                """.trimIndent()
        }
    }
}
