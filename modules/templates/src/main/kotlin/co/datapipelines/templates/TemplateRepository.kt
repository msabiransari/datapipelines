package co.datapipelines.templates

import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.SearchNeedle
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.inverse.InverseRequest
import co.datapipelines.pipeline.inverse.InverseRow
import co.datapipelines.pipeline.inverse.InverseSql
import co.datapipelines.pipeline.inverse.PinNodeRules
import co.datapipelines.pipeline.release.RaceSavepoint
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.StepObject
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseSql
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.pipeline.release.countedKeyArrays
import co.datapipelines.typesystem.Dialect
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.time.OffsetDateTime
import java.util.UUID

/**
 * One **virtual folder** of the template tree (template-hierarchy-design §3.1, §9.2).
 *
 * A folder is a name prefix and nothing else: there is no table, no column, no id, and no
 * row anywhere that corresponds to one. It is derived, per request, from the names of the
 * live templates beneath it — which is why [templateCount] is always ≥ 1 and an *empty*
 * folder is unrepresentable rather than merely unrendered.
 *
 * [path] is the full prefix (`acme/finance`) — the value the next level's prefix query
 * takes; [segment] is its last element (`finance`), which is what the tree labels.
 */
data class TemplateFolder(
    val path: String,
    val segment: String,
    val templateCount: Int,
)

/**
 * One live template and the version its `current_version` pointer names — the promoter
 * lens's template input (178; versioning §10.2's rule, its template arm). The version's
 * status travels (#563): D60 lets a development-posture pointer name the DRAFT (the
 * discard/purge fallback or a manual switch), so "has a pointer" no longer implies
 * RELEASED — the consumer filters. [id] is the human id (the `name` column).
 */
data class CurrentTemplateVersion(
    val id: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val status: PipelineVersionStatus,
)

/** Version metadata, without the body — the `GET /templates/{id}/versions` projection (§9). */
data class TemplateVersionSummary(
    val id: String,
    val version: Int,
    val createdAt: java.time.Instant,
    val createdBy: UUID,
    /** The lifecycle status — 101's version verbs made the version list a lifecycle surface. */
    val status: PipelineVersionStatus = PipelineVersionStatus.RELEASED,
    /** Which surface created the row (V20, 102) — `'session' | 'api_key' | 'mcp'`. */
    val createdVia: String = co.datapipelines.pipeline.WriteSurface.SESSION.wire,
    /** Which surface made the last draft write (V20, 102) — what a DRAFT row should show. */
    val updatedVia: String = co.datapipelines.pipeline.WriteSurface.SESSION.wire,
)

/**
 * Persistence for `templates` and `template_versions` (metadata-db §4.8/§4.9, §6,
 * versioning §6).
 *
 * `NamedParameterJdbcTemplate` exclusively — no JPA (module-structure §8.1). The repository
 * lives in the module that owns the entity (§3.1 rule 1); the `DataSource` bean is app-level
 * and schema creation belongs to `app`'s Flyway alone (rule 2), so nothing here creates or
 * alters a table.
 *
 * ## The version lifecycle (versioning §3.1/§6, since V6)
 *
 * Same lifecycle as pipelines: [create] lands v1 RELEASED; [createDraft] copies the current
 * released version to a DRAFT (the partial unique index `uq_template_versions_one_draft`
 * makes concurrent first-writers race-safe, the loser surfacing as
 * `template.version.conflict`); [writeDraft] overwrites the draft in place; [releaseDraft]
 * flips it to RELEASED and bumps `templates.current_version`; [discardDraft] deletes the
 * draft — always a hard delete here, because unlike `pipeline_versions` no EXECUTION references
 * a `template_versions` row (pipeline pins are numbers in JSON, not constraints), so §3.4's
 * executed-draft branch cannot fire for templates. The one FK onto a version is
 * `template_implements`' (V36, 7e), and it cascades: a purged draft takes its citations.
 *
 * ## Citations are not content (7e)
 *
 * The projection ([SELECT_JOINED]) carries each version's cited facts and the retired ones
 * among them — `implements`, `needs_review` — computed by the row's own query from
 * [TemplateImplementsRepository]'s shared expressions, never stored on the version. They are
 * outside [TEMPLATE_HASH_EXPR]: a citation never opens a draft, and it is the one thing a
 * RELEASED version accepts after release (templates.md §5.1) — written by
 * [TemplateImplementsRepository], never by a statement here.
 *
 * ## Draft content vs. index metadata — a deliberate asymmetry
 *
 * A template draft versions the **content fields** (`engine`, `dialect`, `is_library`,
 * `imports`, `body`); `display_name` / `description` live on the index row `templates`
 * only and are NOT part of the versioned artifact, so they keep updating at save time —
 * there is no draft row that could stage them (versioning v1.3 documents the asymmetry;
 * §3.5's metadata-rides-the-release is a pipeline rule, where the metadata is part of the
 * portable body). Templates have no rename: `name` is the identity — and since #1158
 * neither have pipelines, whose draft write and release refuse a body naming another name.
 *
 * ## `body_hash` — one expression everywhere
 *
 * The canonical template body is the version-owned field object
 * `{engine, dialect, is_library, imports, body}` projected through
 * `jsonb_build_object(...)` (which normalizes key order deterministically) and hashed
 * `encode(sha256(convert_to(<jsonb>::text, 'UTF8')), 'hex')` BY THE DATABASE — the same expression V6's
 * backfill used, so writer and reader cannot disagree on a body's hash.
 *
 * `TooManyFunctions` is suppressed because the version-lifecycle round made this class the
 * single owner of every `template_versions` statement — lifecycle reads, the four write
 * paths, and both import modes — mirroring the `PipelineRepository` precedent.
 *
 * ## Surrogate key and workspace scoping (slice 2)
 *
 * Since V4 `templates` has a surrogate `id UUID` PK and the human id is the `name` column,
 * unique per workspace (metadata-db §4.8); `template_versions` references the surrogate.
 * Every method below keeps taking the human id as a `String` — pipeline-JSON and
 * `imports_json` `{id, version}` refs mean `name`, never the surrogate — and takes the
 * active workspace explicitly as `workspaceId` (design §5: resolution happens in the
 * request pipeline). **No default anywhere**: a missed caller is a compile error, never a
 * silent resolution in some default world.
 */
@Suppress("TooManyFunctions", "LargeClass")
class TemplateRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** Distinct-object inventory under the caller's workspace and version lens. */
    fun inventory(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
    ): co.datapipelines.pipeline.Inventory =
        co.datapipelines.pipeline.InventorySource
            .aggregate(jdbc, co.datapipelines.pipeline.NavigationFamily.TEMPLATES, workspaceId, lens)

    /**
     * #599 — the overview's lifecycle, release-history and activity charts from one statement, under the same
     * workspace and lens as [inventory] (`PipelineRepository.charts`'s shape): the activity counted at [now],
     * actively developed over the last [activeDays] days.
     */
    fun charts(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        now: java.time.Instant,
        activeDays: Int,
    ): co.datapipelines.pipeline.ChartInventory =
        co.datapipelines.pipeline.ChartInventorySource
            .aggregate(jdbc, co.datapipelines.pipeline.NavigationFamily.TEMPLATES, workspaceId, lens, now, activeDays)

    /** #579 — the overview's Recently updated list under the caller's workspace and version lens. */
    fun recent(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        limit: Int = co.datapipelines.pipeline.RecentSource.DEFAULT_LIMIT,
    ): List<co.datapipelines.pipeline.RecentRow> =
        co.datapipelines.pipeline.RecentSource
            .recent(jdbc, co.datapipelines.pipeline.NavigationFamily.TEMPLATES, workspaceId, lens, limit)

    /** Complete, body-free tree pages; authorization precedes folder derivation. */
    fun navigation(request: co.datapipelines.pipeline.NavigationRequest): List<co.datapipelines.pipeline.NavigationRow> =
        co.datapipelines.pipeline.NavigationSource
            .page(jdbc, co.datapipelines.pipeline.NavigationFamily.TEMPLATES, request)

    /** The current-version projection of a live template in [workspaceId], or null when absent/soft-deleted. */
    fun findLatest(
        workspaceId: UUID,
        id: String,
    ): Template? =
        jdbc
            .query(
                "$SELECT_JOINED WHERE t.name = :name AND t.workspace_id = :workspaceId" +
                    " AND $TEMPLATE_LIVE_T AND v.version = t.current_version",
                mapOf("name" to id, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /**
     * The **working version's** projection (versioning §7.1): the DRAFT when one exists, else the
     * current RELEASED version. Null only when the template is unknown or soft-deleted.
     *
     * [findLatest] answers "what is released"; this answers "what is the template right now", and
     * since D55 the two differ for every template between its creation and its first release —
     * where [findLatest] is null, so an authoring read built on it would 404 on a template the
     * caller had just created. Composed from two existing reads rather than a third SQL predicate:
     * the draft pointer is a single-row lookup and the exact-version read is already the honest one.
     */
    fun findWorking(
        workspaceId: UUID,
        id: String,
    ): Template? =
        findDraftDetail(workspaceId, id)
            ?.let { findVersion(workspaceId, id, it.version) }
            ?: findLatest(workspaceId, id)

    /**
     * #873 (dependency-graph record §7.1, brief R1-8) — the exact versions [keys] name, `(template id, version)` pairs, any
     * status, in ONE `IN`-list statement: the template dependency provider's batch read. Each row carries the entity's
     * surrogate id and its current pointer as [findCurrentVersions] reports it (live entities only, NULL never
     * released). A key with no stored row is absent. Empty [keys] issues nothing (`IN ()` would not prepare).
     */
    fun findReleaseVersions(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<TemplateReleaseRow> {
        if (keys.isEmpty()) return emptyList()
        return jdbc.query(
            "$SELECT_RELEASE_ROW WHERE t.workspace_id = :workspaceId AND (t.name, v.version) IN (:keys)",
            mapOf("workspaceId" to workspaceId, "keys" to countedKeyArrays(keys, progress)),
        ) { rs, rowNum ->
            // #523 r12 (owner ruling 2026-12-03): one unit per row; the stored template's columns (body, imports,
            // contract, invariants, tests, citations) are read and decoded as a unit, between two clock reads.
            progress.unit()
            val entityUuid = rs.getObject("entity_uuid", UUID::class.java)
            val currentVersion = rs.getObject("live_current_version") as Int?
            progress.check()
            val template = checkNotNull(MAPPER.mapRow(rs, rowNum))
            progress.check()
            TemplateReleaseRow(entityUuid = entityUuid, currentVersion = currentVersion, template = template)
        }
    }

    /** A specific stored version's full record, including of a soft-deleted template (§5.1). */
    fun findVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): Template? =
        jdbc
            .query(
                "$SELECT_JOINED WHERE t.name = :name AND t.workspace_id = :workspaceId AND v.version = :version",
                mapOf("name" to id, "workspaceId" to workspaceId, "version" to version),
                MAPPER,
            ).singleOrNull()

    /**
     * The version-table record the engine and validator resolve imports against.
     *
     * Not filtered by `is_deleted`: pipelines referencing a deleted template's version continue
     * to work (templates.md §5.1), so the registry must still resolve it.
     */
    fun lookupVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): TemplateVersion? =
        jdbc
            .query(
                "$SELECT_VERSION WHERE t.name = :name AND t.workspace_id = :workspaceId AND v.version = :version",
                mapOf("name" to id, "workspaceId" to workspaceId, "version" to version),
                VERSION_MAPPER,
            ).singleOrNull()

    /** True when any version of [id] exists in [workspaceId] — the `template_not_found` vs `version_not_found` split. */
    fun existsId(
        workspaceId: UUID,
        id: String,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS(SELECT 1 FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                " WHERE t.name = :name AND t.workspace_id = :workspaceId)",
            mapOf("name" to id, "workspaceId" to workspaceId),
            Boolean::class.java,
        ) == true

    /**
     * #883 — the template's **established type** (046 §5.3), read from its RETAINED versions: any status, DISCARDED
     * included, workspace-scoped. Null exactly when [existsId] is false — no version of [id] in [workspaceId]; another
     * workspace's template of the same name is not read.
     *
     * The working-version reads ([findWorking], [findLatest]) answer nothing for a template whose every version is
     * DISCARDED, yet that template is registered (versioning §3.2) and an import onto it versions it (§9.2, D60). The type
     * is identical across a template's versions by rule, so the highest-numbered row is as authoritative as any and
     * makes the answer one deterministic row. The unknown-wire fallback is the row mappers' own, so this read and
     * [findWorking] can never disagree on a template that has a working version.
     */
    fun findEstablishedType(
        workspaceId: UUID,
        id: String,
    ): TemplateType? =
        jdbc
            .query(
                "SELECT v.type FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                    " WHERE t.name = :name AND t.workspace_id = :workspaceId ORDER BY v.version DESC LIMIT 1",
                mapOf("name" to id, "workspaceId" to workspaceId),
            ) { rs, _ -> TemplateType.fromWire(rs.getString("type")) ?: TemplateType.SQL }
            .singleOrNull()

    /**
     * The `GET /templates?dialect=&q=&offset=&limit=` page (templates.md §9, rest-api §8.5).
     *
     * Returns each live template at its **current** version, `name`-ordered so paging is stable.
     * Both filters are optional and independent: [dialect] is an exact match on the version's
     * dialect, [q] a case-insensitive substring of `name`, `display_name`, `description` or the
     * version's `dialect` wire value (the list screen renders a dialect badge, and the 029 search
     * rule is that a screen's search covers every column it renders).
     *
     * `q` is bound as a parameter and its own LIKE metacharacters are escaped ([escapeLike]), so
     * a search for `100%_off` searches for that literal string instead of turning into a wildcard
     * that scans everything. The term is trimmed first and a blank (whitespace-only) `q` means NO
     * search — the pattern binds NULL (#504a), so the REST and MCP callers that pass it raw are
     * right too.
     *
     * [implements] (7e, transform-nodes design §8.3) keeps the templates whose LISTED version
     * cites that fact — a parameterised join on `template_implements`, the fact joined through
     * the template's own workspace so an id another workspace owns matches nothing (the
     * not-found semantics of the read floor).
     *
     * The `$TEMPLATE_LIVE_T` predicate is the derived entity status (versioning §3.2, 101) —
     * a DISCARDED template (every version discarded) leaves the listing exactly as the old
     * soft-delete predicate removed deleted rows.
     */
    fun list(
        workspaceId: UUID,
        dialect: Dialect? = null,
        type: TemplateType? = null,
        q: String? = null,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
        implements: UUID? = null,
        lifecycle: co.datapipelines.pipeline.LifecycleBucket? = null,
        releasedOnly: Boolean = false,
    ): List<Template> =
        jdbc.query(
            """
            $SELECT_JOINED
            ${listWhere(lifecycle, releasedOnly)}
             ORDER BY t.name
             LIMIT :limit OFFSET :offset
            """.trimIndent(),
            mapOf(
                // Every optional filter is CAST in the SQL: a bare `? IS NULL` gives Postgres no
                // type to infer and the statement will not even prepare.
                "dialect" to dialect?.wire,
                "type" to type?.wire,
                "pattern" to searchPattern(q),
                "implements" to implements,
                "workspaceId" to workspaceId,
                "limit" to limit.coerceIn(1, MAX_PAGE_LIMIT),
                "offset" to maxOf(0, offset),
            ),
            MAPPER,
        )

    /**
     * The truthful total of the [list] page — the same predicate, no paging (034 E3: the
     * list screen's pager used to report an estimate, "Showing 25 of 26" on a 100-row
     * workspace). The WHERE is the shared [LIST_WHERE], so the page and its total cannot
     * drift apart.
     */
    fun count(
        workspaceId: UUID,
        dialect: Dialect? = null,
        type: TemplateType? = null,
        q: String? = null,
        implements: UUID? = null,
        lifecycle: co.datapipelines.pipeline.LifecycleBucket? = null,
        releasedOnly: Boolean = false,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM templates t
                  JOIN template_versions v ON v.template_id = t.id
                ${listWhere(lifecycle, releasedOnly)}
                """.trimIndent(),
                mapOf(
                    "dialect" to dialect?.wire,
                    "type" to type?.wire,
                    "pattern" to searchPattern(q),
                    "implements" to implements,
                    "workspaceId" to workspaceId,
                ),
                Int::class.java,
            ),
        )

    /**
     * The **direct sub-folders** of [prefix] — one tree level, never a subtree
     * (template-hierarchy-design §8, §9.2).
     *
     * A folder is a name prefix (§3.1), so this is a `GROUP BY` over the first path segment
     * that follows `prefix/`, restricted to names that have *something* after it. A name with
     * nothing after that segment is a template, not a folder, and comes back from
     * [listChildTemplates] instead; `a/b` and `a/b/c` coexisting therefore yield both a leaf
     * `b` and a folder `b` at the same level, which is exactly what §4.3 describes.
     *
     * [prefix] `null` (or empty) is the tree's **root** level: the first segment of every
     * multi-segment name. Flat legacy names have no first-segment-plus-remainder, so they are
     * absent here and present as root leaves — §4.5 forbids renaming them into folders.
     *
     * The count is over LIVE templates matching the same [dialect]/[type] filters as the
     * level's leaves, so a folder whose entire subtree is filtered out does not come back at
     * all: an empty folder is unrepresentable, not merely unrendered (§9.1).
     *
     * **Index use.** `t.workspace_id = :workspaceId` is the leading column of
     * `uq_templates_workspace_name (workspace_id, name)`, so this is a bounded index range
     * scan over one workspace, not a full table scan — the whole point of §8's prefix form
     * over a `LIKE '%…%'` search. (The `name LIKE 'prefix/%'` predicate narrows further; on a
     * non-`C` database collation Postgres applies it as a filter rather than as a second
     * index bound, which is why the workspace equality carries the bound.)
     */
    fun listChildFolders(
        workspaceId: UUID,
        prefix: String? = null,
        dialect: Dialect? = null,
        type: TemplateType? = null,
        limit: Int = MAX_PAGE_LIMIT,
    ): List<TemplateFolder> =
        jdbc.query(
            """
            SELECT split_part(substring(t.name FROM CAST(:cutFrom AS INT)), '/', 1) AS segment,
                   COUNT(*) AS template_count
              FROM templates t
              JOIN template_versions v ON v.template_id = t.id
            $TREE_WHERE
              AND position('/' IN substring(t.name FROM CAST(:cutFrom AS INT))) > 0
             GROUP BY 1
             ORDER BY 1
             LIMIT :limit
            """.trimIndent(),
            treeParams(workspaceId, prefix, dialect, type) + mapOf("limit" to limit.coerceIn(1, MAX_PAGE_LIMIT + 1)),
        ) { rs, _ ->
            val segment = rs.getString("segment")
            TemplateFolder(
                path = if (prefix.isNullOrEmpty()) segment else "$prefix/$segment",
                segment = segment,
                templateCount = rs.getInt("template_count"),
            )
        }

    /**
     * The **direct template children** of [prefix] — the leaves of one tree level, at their
     * current version, `name`-ordered so paging is stable (§8, §9.2).
     *
     * "Direct" is the whole contract: a name whose remainder after `prefix/` still contains a
     * `/` belongs to a sub-folder and is NOT returned here. With [prefix] `null` the level is
     * the root and, since 077, it has no leaves at all: §4.1 requires a folder, so every
     * template name has a prefix and the root level is a list of folders.
     *
     * [q] is deliberately absent: browsing and searching are different presentations (§9.2),
     * and search is a flat list of full paths served by [list], not a pruned tree.
     */
    fun listChildTemplates(
        workspaceId: UUID,
        prefix: String? = null,
        dialect: Dialect? = null,
        type: TemplateType? = null,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): List<Template> =
        jdbc.query(
            """
            $SELECT_JOINED
            $TREE_WHERE
              AND position('/' IN substring(t.name FROM CAST(:cutFrom AS INT))) = 0
             ORDER BY t.name
             LIMIT :limit OFFSET :offset
            """.trimIndent(),
            treeParams(workspaceId, prefix, dialect, type) +
                mapOf(
                    "limit" to limit.coerceIn(1, MAX_PAGE_LIMIT + 1),
                    "offset" to maxOf(0, offset),
                ),
            MAPPER,
        )

    /**
     * The truthful total of one level's [listChildTemplates] page — the same predicate, no
     * paging, so the level and its pager cannot drift apart (the 034 E3 discipline [count]
     * follows for the flat list).
     */
    fun countChildTemplates(
        workspaceId: UUID,
        prefix: String? = null,
        dialect: Dialect? = null,
        type: TemplateType? = null,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                """
                SELECT COUNT(*)
                  FROM templates t
                  JOIN template_versions v ON v.template_id = t.id
                $TREE_WHERE
                  AND position('/' IN substring(t.name FROM CAST(:cutFrom AS INT))) = 0
                """.trimIndent(),
                treeParams(workspaceId, prefix, dialect, type),
                Int::class.java,
            ),
        )

    /**
     * The bind values every tree query shares.
     *
     * `namePattern` is the prefix scope — `acme/finance/%` for a folder, `%` for the root
     * (where every name is in scope by definition). The prefix's own LIKE metacharacters are
     * escaped ([escapeLike]) exactly as [list] escapes `q`, so a folder literally named
     * `100%_off` scopes to itself instead of to everything.
     *
     * `cutFrom` is the 1-based offset at which a name's remainder *below* the prefix begins:
     * `prefix.length + 2` skips the prefix and its `/`, and `1` at the root means the whole
     * name. Both tree queries then classify a row with one expression — a remainder that
     * still contains `/` is a folder, one that does not is a leaf.
     */
    private fun treeParams(
        workspaceId: UUID,
        prefix: String?,
        dialect: Dialect?,
        type: TemplateType?,
    ): Map<String, Any?> =
        mapOf(
            "workspaceId" to workspaceId,
            "namePattern" to if (prefix.isNullOrEmpty()) "%" else "${escapeLike(prefix)}/%",
            "cutFrom" to if (prefix.isNullOrEmpty()) 1 else prefix.length + 2,
            "dialect" to dialect?.wire,
            "type" to type?.wire,
        )

    /**
     * `current_version` for each of [ids] live in [workspaceId] — the used-by service's
     * latest-RELEASED lookup (040 D5). By the version lifecycle's invariant `current_version`
     * IS the latest released version (a draft never moves it), so this read needs no status
     * filter; soft-deleted templates are absent, which the upgrade signal reads as "nothing to
     * upgrade to". Since D55 a NEVER-RELEASED template is absent too (its pointer is NULL) —
     * there is no latest-released version to report, and reporting `getInt`'s 0 would name a
     * version that cannot exist. Empty [ids] short-circuits — an `IN ()` list would not even prepare.
     */
    fun findCurrentVersions(
        workspaceId: UUID,
        ids: Collection<String>,
    ): Map<String, Int> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .query(
                """
                SELECT t.name, t.current_version
                  FROM templates t
                 WHERE t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T AND t.name IN (:names)
                   -- D55/V18: NULL means never released. A never-released template has no
                   -- latest-RELEASED version to report, and reporting 0 (getInt's answer for
                   -- NULL) would name a version that cannot exist.
                   AND t.current_version IS NOT NULL
                """.trimIndent(),
                mapOf("workspaceId" to workspaceId, "names" to ids),
            ) { rs, _ -> rs.getString("name") to rs.getInt("current_version") }
            .toMap()
    }

    /**
     * Every live template of the workspace that HAS a current version, with that version's
     * number, hash and STATUS — versioning §10.2's template input in one read (178, the
     * promoter lens). A never-released template (NULL pointer, D55) is absent, which is "not
     * a candidate"; the same rule [findCurrentVersions] relies on. Unlike [list] this does
     * NOT fall back to a draft: a draft is never promotable. No status filter HERE (#563):
     * D60 lets a development-posture pointer name the DRAFT, and the row's status travels so
     * the consumer (the promoter lens) applies the RELEASED rule itself.
     */
    fun findCurrentVersions(workspaceId: UUID): List<CurrentTemplateVersion> =
        jdbc.query(
            """
            SELECT t.name, t.display_name, v.version, v.body_hash, v.status
              FROM templates t
              JOIN template_versions v ON v.template_id = t.id AND v.version = t.current_version
             WHERE t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T
             ORDER BY t.name
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId),
        ) { rs, _ ->
            CurrentTemplateVersion(
                id = rs.getString("name"),
                displayName = rs.getString("display_name"),
                version = rs.getInt("version"),
                bodyHash = rs.getString("body_hash"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
            )
        }

    /**
     * #523 (promotion-tree-walk R10, §A) — the stored-release read: one row per template (identity: its NAME) with at least
     * one RELEASED version (identity, name, display name, the highest RELEASED number and hash, the pointer word), ONE
     * statement whatever the number of objects. On a target it fills the inventory's `stored_releases`; on a source it is
     * the source projection.
     */
    fun findStoredReleases(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> =
        StoredReleaseSql.rows(
            jdbc.query(STORED_RELEASES.grouped, mapOf("workspaceId" to workspaceId)) { rs, _ -> StoredReleaseSql.row(rs, progress) },
            progress,
        )

    /**
     * #523 — the RELEASED numbers of one template (identity: its NAME), ascending, each with its stored hash and the name
     * it bears (§B).
     */
    fun findReleasedVersions(
        workspaceId: UUID,
        id: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> =
        jdbc.query(
            STORED_RELEASES.releasesOfOne,
            mapOf("workspaceId" to workspaceId, "id" to id),
        ) { rs, _ -> StoredReleaseSql.release(rs, progress) }

    /** Version metadata, newest first (§9 list-versions). */
    fun listVersions(
        workspaceId: UUID,
        id: String,
    ): List<TemplateVersionSummary> =
        jdbc.query(
            """
            SELECT t.name AS template_id, v.version, v.status, v.created_at, v.created_by,
                   v.created_via, v.updated_via
              FROM template_versions v
              JOIN templates t ON t.id = v.template_id
             WHERE t.name = :name AND t.workspace_id = :workspaceId
             ORDER BY v.version DESC
            """.trimIndent(),
            mapOf("name" to id, "workspaceId" to workspaceId),
        ) { rs, _ ->
            TemplateVersionSummary(
                id = rs.getString("template_id"),
                version = rs.getInt("version"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                createdBy = rs.getObject("created_by", UUID::class.java),
                createdVia = rs.getString("created_via"),
                updatedVia = rs.getString("updated_via"),
            )
        }

    /**
     * Inserts the template and its version 1 together in [workspaceId], returning what the
     * database stored.
     *
     * [lifecycle] says which of §3.2's two create paths this is, and it is required: authoring
     * (`POST /templates`, `templates_create`, the editor) lands version 1 **DRAFT** with
     * `current_version` NULL (D55 — a human releases), while a promotion or seed import lands it
     * RELEASED. A pipeline may pin a DRAFT template version while iterating; that pin only
     * becomes an error when the PIPELINE is released (versioning §6, templates lock first).
     *
     * [draft] `id` is auto-generated when omitted (templates.md §3.2). The final `SELECT` reads
     * back server-assigned `created_at` / `updated_at`, never a hand-built value (metadata-db
     * §6.1).
     */
    fun create(
        workspaceId: UUID,
        draft: TemplateDraft,
        createdBy: UUID,
        lifecycle: CreateLifecycle,
        via: WriteSurface,
    ): Template {
        val id = draft.id ?: generateId()
        // §5.3 (046): creation is where a null payload type becomes the explicit `sql` default,
        // so every caller of the create path stores a resolved type without knowing the rule.
        val resolved = TemplateTypeRule.forCreate(draft)
        return mappingDuplicateName(id) {
            jdbc
                .query(
                    if (lifecycle == CreateLifecycle.DRAFT) INSERT_DRAFT_SQL else INSERT_SQL,
                    params(workspaceId, id, resolved, createdBy) +
                        // Referenced by the DRAFT arm only; the RELEASED arm keeps the default.
                        mapOf("via" to via.wire),
                    MAPPER,
                ).single()
        }
    }

    /**
     * Translates a `templates` name-UNIQUE violation into §13.9's
     * `template.validation.duplicate_name` (HTTP 409) — the exact `PipelineRepository`
     * precedent (same reasoning: the constraint is the only atomic authority, and the
     * constraint name is matched so a surrogate-PK collision on import cannot masquerade
     * as a name conflict). Before this mapping the violation surfaced as a raw
     * `DuplicateKeyException` 500.
     */
    private fun <T> mappingDuplicateName(
        name: String,
        block: () -> T,
    ): T =
        try {
            // #841 (G0): inside the writer guard's transaction the losing statement rolls back to a savepoint only.
            RaceSavepoint.attempt(jdbc.jdbcTemplate, block)
        } catch (e: org.springframework.dao.DuplicateKeyException) {
            if (e.mostSpecificCause.message?.contains(NAME_CONSTRAINT) != true) throw e
            throw co.datapipelines.typesystem.DatapipelinesException(
                code = PipelineErrorCodes.Template.DUPLICATE_NAME,
                message = "A template named '$name' already exists in this workspace.",
                details = mapOf("name" to name),
                cause = e,
            )
        }

    /**
     * Translates the draft race into §13.9's `template.version.conflict` carrying the WINNER's
     * draft state (versioning §3.3/§6): the loser of two simultaneous first-writes must re-read
     * and rebase.
     *
     * Two constraints, one race (#276): both writers allocate `MAX(version) + 1` from the same
     * committed rows, so the loser collides on the version PRIMARY KEY ([DRAFT_PK], V4) before it
     * reaches the one-draft index ([DRAFT_INDEX], V6) — Postgres checks unique indexes in creation
     * order. Measured by the forced race in `TemplateRepositoryIntegrationTest`; the index-only
     * mapping answered it with a raw `DuplicateKeyException`. `PipelineRepository` and
     * `ParameterSetRepository` map the same pair.
     *
     * Inside the writer guard's transaction (#841 G0, the #517 precedent) the statement runs under a savepoint, so the
     * winner read below still answers instead of failing on an aborted transaction.
     */
    private fun <T> mappingDraftRace(
        workspaceId: UUID,
        templateId: String,
        block: () -> T,
    ): T =
        try {
            RaceSavepoint.attempt(jdbc.jdbcTemplate, block)
        } catch (e: org.springframework.dao.DuplicateKeyException) {
            val violated = e.mostSpecificCause.message.orEmpty()
            if (DRAFT_INDEX !in violated && DRAFT_PK !in violated) throw e
            // The winner is read in the CALLER's workspace (#276): a template name is unique per
            // workspace only, and a by-name read saw another workspace's same-named draft too —
            // two rows, no winner, a conflict with no hash to rebase on.
            val winner = findDraftDetail(workspaceId, templateId)
            throw co.datapipelines.typesystem.DatapipelinesException(
                code = PipelineErrorCodes.Template.VERSION_CONFLICT,
                message = "Template was modified by someone else after you loaded it.",
                details =
                    mapOf(
                        "current_body_hash" to (winner?.bodyHash ?: ""),
                        "current_status" to (winner?.status?.name ?: "DRAFT"),
                        "updated_by" to (winner?.updatedBy?.toString() ?: ""),
                        "updated_at" to (winner?.updatedAt?.toString() ?: ""),
                    ),
                cause = e,
            )
        }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle reads (versioning §4/§7)
    // ---------------------------------------------------------------------------------------------

    /** The resolved surrogate identity of a workspace-local template name. */
    fun findEntityUuid(
        workspaceId: UUID,
        name: String,
    ): UUID? =
        jdbc
            .query(
                "SELECT id FROM templates WHERE workspace_id = :workspaceId AND name = :name",
                mapOf("workspaceId" to workspaceId, "name" to name),
            ) { rs, _ -> rs.getObject("id", UUID::class.java) }
            .singleOrNull()

    /**
     * The template name (its authored id) behind surrogate [entityUuid] in [workspaceId] — the inverse of [findEntityUuid],
     * for a release root named by its entity id (#873 §C.1, `RootReleaseRequest`). Null when no such template is here.
     */
    fun findNameByEntityUuid(
        workspaceId: UUID,
        entityUuid: UUID,
    ): String? =
        jdbc
            .query(
                "SELECT name FROM templates WHERE workspace_id = :workspaceId AND id = :id",
                mapOf("workspaceId" to workspaceId, "id" to entityUuid),
            ) { rs, _ -> rs.getString("name") }
            .singleOrNull()

    /** One version's lifecycle detail, or null when the template/version does not exist in the workspace. */
    fun findVersionDetail(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                DETAIL_WHERE + " AND t.name = :name AND v.version = :version",
                mapOf("name" to id, "version" to version, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** The template's DRAFT, or null when none exists — the draft pointer of §7's read shape. */
    fun findDraftDetail(
        workspaceId: UUID,
        id: String,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                DETAIL_WHERE + " AND t.name = :name AND v.status = 'DRAFT'",
                mapOf("name" to id, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** The DRAFT detail of each of [ids] that has one — the list screens' pending-release badge (§7). */
    fun findDrafts(
        workspaceId: UUID,
        ids: Collection<String>,
    ): Map<String, TemplateVersionDetail> {
        if (ids.isEmpty()) return emptyMap()
        return jdbc
            .query(
                DETAIL_WHERE + " AND v.status = 'DRAFT' AND t.name IN (:names)",
                mapOf("names" to ids, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).associateBy { it.templateId }
    }

    /**
     * Every template name holding a DRAFT, across ALL workspaces (soft-deleted parents
     * included). The authoring-disabled boot check's evidence (versioning §5.5).
     */
    fun findAllDraftTemplateNames(): List<String> =
        jdbc
            .query(
                """
                SELECT t.name
                  FROM template_versions v
                  JOIN templates t ON t.id = v.template_id
                 WHERE v.status = 'DRAFT'
                 ORDER BY t.name
                """.trimIndent(),
                emptyMap<String, Any>(),
            ) { rs, _ -> rs.getString("name") }

    /**
     * One template version's lifecycle status, or null when it does not exist — what the
     * pipeline-release pin check reads (versioning §6: a pipeline may be released only when
     * every template version its body pins is RELEASED).
     */
    fun findVersionStatus(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): co.datapipelines.pipeline.PipelineVersionStatus? =
        jdbc
            .query(
                """
                SELECT v.status
                  FROM template_versions v JOIN templates t ON t.id = v.template_id
                 WHERE t.name = :name AND t.workspace_id = :workspaceId AND v.version = :version
                """.trimIndent(),
                mapOf("name" to id, "version" to version, "workspaceId" to workspaceId),
            ) { rs, _ -> PipelineVersionStatus.fromWire(rs.getString("status")) }
            .singleOrNull()

    /**
     * The content hash of a candidate template version, computed by the SAME database
     * expression every write and the V6 backfill use — what §9.2's import hash-recompute
     * guard reads. Never recomputed in Kotlin: a second implementation of the canonical
     * form is where the writer's and the reader's hashes would silently diverge.
     *
     * [dialect] is the wire value or null (an `html` template, since 046) — the expression
     * hashes it as JSON `null`, deterministically, exactly as the write path does.
     */
    fun computeBodyHash(
        engine: String,
        dialect: String?,
        isLibrary: Boolean,
        importsJson: String,
        body: String,
        contractJson: String? = null,
        invariantsJson: String? = null,
        testsJson: String? = null,
    ): String =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT encode(sha256(convert_to((jsonb_build_object('engine', :engine, 'dialect', CAST(:dialect AS TEXT)," +
                    " 'is_library', :isLibrary, 'imports', CAST(:importsJson AS jsonb), 'body', :body)" +
                    " || CASE WHEN CAST(:contractJson AS jsonb) IS NOT NULL" +
                    " THEN jsonb_build_object('contract', CAST(:contractJson AS jsonb)," +
                    " 'invariants', CAST(:invariantsJson AS jsonb), 'tests', CAST(:testsJson AS jsonb))" +
                    " ELSE '{}'::jsonb END)::text, 'UTF8')), 'hex')",
                mapOf(
                    "engine" to engine,
                    "dialect" to dialect,
                    "isLibrary" to isLibrary,
                    "importsJson" to importsJson,
                    "body" to body,
                    "contractJson" to contractJson,
                    "invariantsJson" to invariantsJson,
                    "testsJson" to testsJson,
                ),
                String::class.java,
            ),
        )

    // ---------------------------------------------------------------------------------------------
    // Lifecycle writes (versioning §5/§6)
    // ---------------------------------------------------------------------------------------------

    /**
     * Draft create — copy-on-write from the current released version (versioning §5.1).
     * The draft pre-allocates `current_version + 1` (§3.4); index metadata
     * (`display_name`/`description`) moves at save time — the documented template asymmetry.
     *
     * ## A no-op write returns the RELEASED state, not a draft (versioning §5.1)
     *
     * The draft insert is suppressed when the incoming CONTENT hash equals the released
     * content's — compared in the statement by the same [TEMPLATE_HASH_EXPR] the INSERT
     * would store. A returned detail with `status = RELEASED` is the no-op signal: no
     * draft, no burned version number, and the row returned is the current released
     * version. Index metadata still moves in that case: `display_name`/`description` are
     * NOT part of the hashed artifact (the §6 asymmetry), so a save that changes only them
     * is a real save of the index row, not a no-op.
     *
     * Null when the guard failed (stale hash, unknown template, no released version); the
     * race loser gets `template.version.conflict` carrying the winner's hash.
     */
    fun createDraft(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): TemplateVersionDetail? =
        mappingDraftRace(workspaceId, id) {
            jdbc
                .query(
                    CREATE_DRAFT_SQL,
                    params(workspaceId, id, draft, actor) + mapOf("expectedHash" to expectedHash, "via" to via.wire),
                    DETAIL_MAPPER,
                ).singleOrNull()
        }

    /**
     * Draft write — in-place overwrite of the DRAFT (versioning §5.2), metadata moving at save
     * time. A draft edited back to content identical to its RELEASED parent is **left alone**
     * (written in place, never auto-discarded) — discard stays explicit (§5.4). Do not "fix" this.
     */
    fun writeDraft(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                WRITE_DRAFT_SQL,
                params(workspaceId, id, draft, actor) + mapOf("expectedHash" to expectedHash, "via" to via.wire),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * Release (versioning §5.3): the DRAFT flips to RELEASED with a database-generated
     * `released_at`, and `templates.current_version` moves to it. Null when no DRAFT
     * matched [expectedHash].
     */
    fun releaseDraft(
        workspaceId: UUID,
        id: String,
        expectedHash: String,
        actor: UUID,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                RELEASE_DRAFT_SQL,
                mapOf("name" to id, "workspaceId" to workspaceId, "expectedHash" to expectedHash, "actor" to actor),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * Purge the draft (versioning §5.4, 101): the version row is hard-deleted — no execution
     * references a `template_versions` row, so there are none to take with it; its citations
     * (`template_implements`, V36) cascade with it. When the draft was the sole version the ENTITY row goes too (D57's twin: an
     * entity holds >= 1 version or does not exist); when the draft had become
     * `current_version` (the development fallback) the pointer recomputes.
     *
     * [expectedHash] is the §4.2 precondition; null targets the draft without a hash (the
     * 101 admin verb). Returns null when no DRAFT matched; the caller re-reads.
     */
    fun purgeDraft(
        workspaceId: UUID,
        id: String,
        expectedHash: String?,
        draftEligible: Boolean,
    ): Boolean {
        val hashGuard = if (expectedHash == null) "" else " AND v.body_hash = :expectedHash"
        val params =
            mutableMapOf<String, Any?>(
                "name" to id,
                "workspaceId" to workspaceId,
                "draftEligible" to draftEligible,
            )
        if (expectedHash != null) params["expectedHash"] = expectedHash

        val purged =
            jdbc
                .query(
                    "DELETE FROM template_versions v" +
                        " USING templates t" +
                        " WHERE t.name = :name AND t.workspace_id = :workspaceId" +
                        " AND v.template_id = t.id AND v.status = 'DRAFT'$hashGuard" +
                        " RETURNING v.version",
                    params,
                ) { rs, _ -> rs.getInt("version") }
                .singleOrNull() ?: return false

        val remaining =
            checkNotNull(
                jdbc.queryForObject(
                    """
                    SELECT COUNT(*) FROM template_versions v JOIN templates t ON t.id = v.template_id
                     WHERE t.name = :name AND t.workspace_id = :workspaceId
                    """.trimIndent(),
                    mapOf("name" to id, "workspaceId" to workspaceId),
                    Int::class.java,
                ),
            )
        if (remaining == 0) {
            // Sole version ⇒ entity purge (D57's twin): versions cascade on the entity delete.
            jdbc.update(
                "DELETE FROM templates WHERE name = :name AND workspace_id = :workspaceId",
                mapOf("name" to id, "workspaceId" to workspaceId),
            )
            return true
        }
        jdbc.update(T_POINTER_FALLBACK_SQL, params + ("version" to purged) + ("name" to id))
        return true
    }

    /**
     * Discard a RELEASED template version (§3.1, 101): status flips to DISCARDED with the
     * stamps, pointer recomputes only when this version WAS the pointer. Graph rule 1's
     * guard rides the statement: a LIVE pipeline version pinning `name@version` (the same
     * lateral [PipelineRepository.findLiveVersionsPinningTemplateVersion] runs — kept in
     * step by the model test's pin invariant) refuses the flip by returning zero rows.
     * Returns null when the target was not RELEASED or is pinned.
     */
    fun discardVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
        actor: UUID,
        draftEligible: Boolean,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                T_DISCARD_VERSION_SQL,
                mapOf(
                    "name" to id,
                    "workspaceId" to workspaceId,
                    "version" to version,
                    "actor" to actor,
                    "draftEligible" to draftEligible,
                ),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * Restore a DISCARDED template version (§3.1, 101) — stamps back to RELEASED, discard
     * stamps cleared, `released_at`/`released_by` untouched; pointer moves only
     * above-current-or-NULL. No live predicate: restoring the first version of a DISCARDED
     * template is the one way back. Returns null when the target was not DISCARDED.
     */
    fun restoreVersion(
        workspaceId: UUID,
        id: String,
        version: Int,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                T_RESTORE_VERSION_SQL,
                mapOf("name" to id, "workspaceId" to workspaceId, "version" to version),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * Manual switch (§3.4, 101): `current = version`, which must be LIVE and
     * posture-eligible — eligibility rides the statement's EXISTS. Returns the new current
     * version, or null when not eligible.
     */
    fun switchCurrent(
        workspaceId: UUID,
        id: String,
        version: Int,
        draftEligible: Boolean,
    ): Int? =
        jdbc
            .query(
                T_SWITCH_CURRENT_SQL,
                mapOf("name" to id, "workspaceId" to workspaceId, "version" to version, "draftEligible" to draftEligible),
            ) { rs, _ -> rs.getInt("current_version") }
            .singleOrNull()

    /**
     * The entity purge's offer (versioning §3.5, 101): the DRAFT-ONLY templates whose only
     * pinner among LIVE pipeline versions is [pipelineId] — this pipeline's private
     * work-in-progress, orphaned by its purge. Name-addressed by the pipeline's id.
     */
    fun exclusiveDraftTemplateIds(
        workspaceId: UUID,
        pipelineId: java.util.UUID,
    ): List<String> =
        jdbc
            .query(
                EXCLUSIVE_DRAFT_TEMPLATES_SQL,
                mapOf("workspaceId" to workspaceId, "pipelineId" to pipelineId),
            ) { rs, _ -> rs.getString("name") }

    /** Deletes the template entity row; versions cascade (V1's `ON DELETE CASCADE`). True when the row went. */
    fun deleteTemplateRow(
        workspaceId: UUID,
        id: String,
    ): Boolean =
        jdbc.update(
            "DELETE FROM templates WHERE name = :name AND workspace_id = :workspaceId",
            mapOf("name" to id, "workspaceId" to workspaceId),
        ) > 0

    /**
     * #877 §B.2 — ONE page of the stored IMPORT pins (`imports[i]`, the `imports_json` `{id, version, alias}` array) of
     * this workspace's template versions the [InverseRequest.scope] selects, naming template [InverseRequest.targetKey] at
     * [InverseRequest.targetVersion] or at any version: at most `limit + 1` rows, ONE statement, in the inverse total
     * order. The same stored field `TemplateReleaseProvider.importsOf` extracts; the row's element id is the import's
     * declared alias. The template family's importer arm reads it.
     */
    fun findImportPinOccurrences(request: InverseRequest): List<InverseRow> {
        val stored = InverseSql.jsonInt("i.ref->'version'")
        val exact = if (request.targetVersion == null) "" else "AND $stored = :targetVersion"
        val occurrences =
            """
            SELECT t.id::text AS dependent_id, t.name AS dependent_name, v.version AS dependent_version,
                   v.status AS dependent_status, 'imports[' || (i.ord - 1) || ']' AS source_path,
                   $stored AS stored_version, i.ref->>'alias' AS element_id
              FROM templates t
              JOIN template_versions v ON v.template_id = t.id
             CROSS JOIN LATERAL jsonb_array_elements(COALESCE(v.imports_json, '[]'::jsonb)) WITH ORDINALITY AS i(ref, ord)
             WHERE t.workspace_id = :workspaceId AND ${InverseSql.scope(request.scope, "template_versions", "template_id", entity = "t")}
               AND i.ref->>'id' = :targetKey
               $exact
            """.trimIndent()
        val binds = mapOf("workspaceId" to request.workspaceId, "targetKey" to request.targetKey, "targetVersion" to request.targetVersion)
        return InverseSql.page(jdbc, occurrences, binds, request)
    }

    /** True when the template entity is LIVE (ACTIVE) — the §3.2 derivation read directly. */
    fun hasLiveVersion(
        workspaceId: UUID,
        id: String,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS (
                SELECT 1 FROM template_versions lv JOIN templates t ON t.id = lv.template_id
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND lv.status IN ('DRAFT','RELEASED')
            )
            """.trimIndent(),
            mapOf("name" to id, "workspaceId" to workspaceId),
            Boolean::class.java,
        ) == true

    /**
     * Appends the next version directly as RELEASED and bumps `current_version` — the
     * version-LESS import path (§9.2: allocate-next-local when the payload carries no
     * version). Not the PUT path: HTTP writes go through [createDraft]/[writeDraft].
     *
     * Returns null when no live template has this id in [workspaceId]; the caller decides
     * whether that is a 404.
     */
    fun appendReleasedVersion(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        updatedBy: UUID,
    ): Template? =
        jdbc
            .query(
                APPEND_RELEASED_SQL,
                params(workspaceId, id, draft, updatedBy),
                MAPPER,
            ).singleOrNull()

    /**
     * Preserved-version import onto a NEW template (§9.2): the template row and its version
     * at the payload's EXACT version land together as RELEASED, `released_at` from the
     * source, `body_hash` the source declared (the caller has recomputed it from the
     * payload body). Constraint violations raise for the caller to classify.
     */
    fun importTemplateVersion(
        workspaceId: UUID,
        draft: TemplateDraft,
        version: Int,
        bodyHash: String,
        releasedAt: java.time.Instant?,
        actor: UUID,
    ): Template {
        val id = draft.id ?: error("preserved-version import requires an id")
        val resolved = TemplateTypeRule.forCreate(draft)
        return mappingDuplicateName(id) {
            jdbc
                .query(
                    IMPORT_NEW_TEMPLATE_SQL,
                    params(workspaceId, id, resolved, actor) +
                        mapOf(
                            "version" to version,
                            "bodyHash" to bodyHash,
                            "releasedAt" to releasedAt?.let(java.sql.Timestamp::from),
                        ),
                    MAPPER,
                ).single()
        }
    }

    /**
     * Preserved-version import onto an EXISTING template (§9.2): inserts the version at the
     * payload's EXACT number as RELEASED, bumping `current_version` (and index metadata)
     * only when it is the new latest. Null when the number is already taken (the
     * `NOT EXISTS` guard suppressed the insert) — the caller re-reads via
     * [findVersionDetail] and classifies per §9.2's table.
     */
    fun insertReleasedVersion(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        version: Int,
        bodyHash: String,
        releasedAt: java.time.Instant?,
        actor: UUID,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                INSERT_RELEASED_VERSION_SQL,
                params(workspaceId, id, draft, actor) +
                    mapOf(
                        "version" to version,
                        "bodyHash" to bodyHash,
                        "releasedAt" to releasedAt?.let(java.sql.Timestamp::from),
                    ),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * #523 (promotion-tree-walk R7.4, O13) — the template row named [id] as the step's transaction reads it, deleted or not
     * (the name is the row's key): null when there is none, else the release it serves.
     */
    fun findStepObject(
        workspaceId: UUID,
        id: String,
    ): StepObject? =
        jdbc
            .query(
                "SELECT current_version FROM templates WHERE name = :name AND workspace_id = :workspaceId",
                mapOf("name" to id, "workspaceId" to workspaceId),
            ) { rs, _ -> StepObject(rs.getObject("current_version") as Int?) }
            .singleOrNull()

    /**
     * #523 (promotion-tree-walk R7.4, O13) — a step's NEW template row: no pointer, no version yet; the step's version rows
     * and its pointer follow. The import ROUTE keeps [importTemplateVersion] and [insertReleasedVersion] byte for byte.
     */
    fun createStepTemplate(
        workspaceId: UUID,
        id: String,
        displayName: String,
        description: String,
        actor: UUID,
    ) {
        mappingDuplicateName(id) {
            jdbc.update(
                STEP_NEW_TEMPLATE_SQL,
                mapOf(
                    "name" to id,
                    "displayName" to displayName,
                    "description" to description,
                    "workspaceId" to workspaceId,
                    "actor" to actor,
                ),
            )
        }
    }

    /** #523 (R7.4 (iii)) — one RELEASED version row at its exact number and nothing else. Null when the number is taken. */
    fun insertStepVersion(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        version: Int,
        bodyHash: String,
        releasedAt: java.time.Instant?,
        actor: UUID,
    ): TemplateVersionDetail? =
        jdbc
            .query(
                STEP_INSERT_VERSION_SQL,
                params(workspaceId, id, draft, actor) +
                    mapOf(
                        "version" to version,
                        "bodyHash" to bodyHash,
                        "releasedAt" to releasedAt?.let(java.sql.Timestamp::from),
                    ),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** #523 (O13) — the step's pointer: set to [version] only when the template has none, adopting that release's metadata. */
    fun setStepPointer(
        workspaceId: UUID,
        id: String,
        version: Int,
        displayName: String,
        description: String,
    ): Boolean =
        jdbc.update(
            STEP_POINTER_SQL,
            mapOf(
                "name" to id,
                "workspaceId" to workspaceId,
                "version" to version,
                "displayName" to displayName,
                "description" to description,
            ),
        ) == 1

    /** Soft-deletes the template (§9). Returns false when nothing live was there to delete in [workspaceId]. */
    private fun params(
        workspaceId: UUID,
        id: String,
        draft: TemplateDraft,
        actor: UUID,
    ): Map<String, Any?> =
        mapOf(
            "name" to id,
            "workspaceId" to workspaceId,
            "displayName" to draft.displayName,
            "description" to draft.description,
            "engine" to draft.engine,
            // The type every write path resolved before calling in (create's `sql` default or
            // the template's established value, [TemplateTypeRule]); the elvis is the belt
            // behind that — it can only fire on a path that skipped the rule, and the
            // chk_type_dialect invariant then refuses the row rather than storing a lie.
            "type" to (draft.type ?: TemplateType.SQL).wire,
            "dialect" to draft.dialect?.wire,
            "isLibrary" to draft.isLibrary,
            "importsJson" to TemplateJson.writeImports(draft.imports),
            "body" to draft.body,
            // 7b: the three script blocks (script-nodes §2.2) — null on sql/html, which
            // is exactly what keeps the hash's CASE arm off those rows (chk_script_blocks).
            "contractJson" to ScriptBlocks.writeContract(draft.contract),
            "invariantsJson" to ScriptBlocks.writeInvariants(draft.invariants),
            "testsJson" to ScriptBlocks.writeTests(draft.tests, draft.contract),
            "actor" to actor,
        )

    companion object {
        /** #523 — the stored-release read of the template family: identity AND release name are the template's name. */
        private val STORED_RELEASES =
            StoredReleaseSql(
                index = "templates",
                versions = "template_versions",
                fk = "template_id",
                idExpr = "s.name",
                releaseNameExpr = "s.name",
                idPredicate = "s.name = :id",
            )

        /** The per-workspace name constraint behind `UNIQUE (workspace_id, name)` (metadata-db §4.8, V4). */
        private const val NAME_CONSTRAINT = "uq_templates_workspace_name"

        /** Page size when the caller names none (rest-api §8.5 shows `limit=50`). */
        const val DEFAULT_PAGE_LIMIT = 50

        /** Largest page a caller may ask for — an unbounded `limit` is an unbounded response. */
        const val MAX_PAGE_LIMIT = 200

        /** Hex characters of the random suffix on an auto-generated id. */
        private const val GENERATED_ID_HEX_LENGTH = 16

        /**
         * Escapes `\`, `%` and `_` so a search term is matched **literally** by `ILIKE … ESCAPE
         * '\'`. Without it a `q` of `%` matches every row and a `q` of `_` matches every single
         * character — a search box that silently becomes a full scan.
         */
        private fun escapeLike(term: String): String =
            term
                .replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_")

        /**
         * The `q` of [list] and [count], normalised once for every caller (#504a, the shared
         * [SearchNeedle] rule since #504b): trimmed, a blank term bound as NULL (the SQL's
         * `CAST(:pattern AS TEXT) IS NULL` arm — no search), otherwise the escaped `%needle%`
         * the house LIKE binds. A term over [SearchNeedle.MAX_LENGTH] after the trim is refused
         * with [SearchQueryTooLongException] — the same rule, code and bound as every other
         * surface's search. Before the trim a whitespace-only `q` matched only the rows with a
         * space in a searched column, and `q=""` bound `%%`.
         */
        private fun searchPattern(q: String?): String? = SearchNeedle.of(q)?.let { "%${escapeLike(it)}%" }

        /**
         * A generated name for a create that omitted one (templates.md §3.2). A hex suffix
         * keeps it inside the §4.1 grammar and collision-free.
         *
         * The `test/` prefix is not decoration: §4.1 has required a folder since 077, and this
         * path RUNS AFTER validation — the validator only sees an id the caller supplied — so
         * a flat `template_1a2b…` here would write a name the next save, the tree UI and the
         * `V12` deploy gate all refuse. `test/` is the sanctioned scratch folder (§15.2), and
         * a template whose author did not name it is scratch by definition. Pinned by
         * `TemplateRepositoryIntegrationTest`, which asserts the generated id against the
         * grammar object rather than against a literal shape.
         */
        private fun generateId(): String =
            "test/template_" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(GENERATED_ID_HEX_LENGTH)

        /**
         * `created_by` comes from `template_versions`, never from `templates` (TPL-API-2).
         *
         * The two are genuinely different people: `templates.created_by` is whoever first
         * created the template, `template_versions.created_by` is whoever wrote *this* version.
         * Reading the former made a version updated by B report A as its author — and disagree
         * with [listVersions], which reads the version row, about the very same version.
         *
         * `t.name AS id`: since V4 the human id is the `name` column (the PK is a surrogate
         * UUID, metadata-db §4.8); the alias keeps the record types name-based, which is what
         * pipeline-JSON and `imports_json` `{id, version}` refs mean.
         */
        private val SELECT_JOINED =
            """
            SELECT t.name AS id, t.display_name, t.description,
                   v.version, v.engine, v.type, v.dialect, v.is_library, v.imports_json::TEXT AS imports_json,
                   v.body, v.contract_json::TEXT AS contract_json, v.invariants_json::TEXT AS invariants_json,
                   v.tests_json::TEXT AS tests_json,
                   v.created_at, v.created_by AS version_created_by, v.status, v.body_hash,
                   ${TemplateImplementsRepository.IMPLEMENTS_JSON_SQL} AS implements_json,
                   ${TemplateImplementsRepository.RETIRED_FACTS_JSON_SQL} AS retired_facts_json
              FROM templates t
              JOIN template_versions v ON v.template_id = t.id
            """.trimIndent()

        /** [SELECT_JOINED] plus the entity's surrogate id and its live current pointer — [findReleaseVersions]' row. */
        private val SELECT_RELEASE_ROW =
            SELECT_JOINED.replaceFirst(
                "SELECT ",
                "SELECT t.id AS entity_uuid, CASE WHEN $TEMPLATE_LIVE_T THEN t.current_version END AS live_current_version, ",
            )

        /**
         * The working-version page predicate of [list], shared with [count] (034 E3)
         *
         * **The COALESCE is D55.** Without [lifecycle] or [releasedOnly], the pointer row wins;
         * it may name a development-posture draft. A null pointer falls back to the newest draft,
         * keeping a never-released template visible in authoring lists and their counts.
         * With [releasedOnly] and no lifecycle bucket, #575 instead requires the pointer row
         * itself to be RELEASED, with no draft fallback. Both [list] and [count] use this rule,
         * so the page and its total cannot disagree. Every optional filter is CAST in the
         * SQL: a bare `? IS NULL` gives Postgres no type to infer and the statement will not
         * even prepare.
         *
         * #579: with a [lifecycle] the bucket's membership REPLACES the liveness predicate
         * ([co.datapipelines.pipeline.InventorySource.membership] — the INVENTORY's rule, so a
         * filtered catalog's count is the number the overview's bar shows), over RELEASED
         * versions only when [releasedOnly] (a narrowed lens). The joined row is then the
         * template's LATEST version, whatever its status — a discarded-only template has no
         * working version (D55's COALESCE is empty for it), and the bucket's semantics live
         * entirely in the membership subquery. This bucket branch retains its existing rule.
         */
        private fun listWhere(
            lifecycle: co.datapipelines.pipeline.LifecycleBucket?,
            releasedOnly: Boolean,
        ): String {
            val live =
                lifecycle
                    ?.let {
                        co.datapipelines.pipeline.InventorySource
                            .membership(co.datapipelines.pipeline.NavigationFamily.TEMPLATES, "t", it, releasedOnly)
                    }
                    ?: TEMPLATE_LIVE_T
            val version =
                if (lifecycle == null && releasedOnly) {
                    "v.version = t.current_version AND v.status = 'RELEASED'"
                } else if (lifecycle == null) {
                    """
                    v.version = COALESCE(
                          t.current_version,
                          (SELECT MAX(d.version) FROM template_versions d
                            WHERE d.template_id = t.id AND d.status = 'DRAFT')
                        )
                    """.trimIndent()
                } else {
                    "v.version = (SELECT MAX(x.version) FROM template_versions x WHERE x.template_id = t.id)"
                }
            return """
                WHERE $live
                  AND t.workspace_id = :workspaceId
                  AND $version
                  AND (CAST(:dialect AS TEXT) IS NULL OR v.dialect = CAST(:dialect AS TEXT))
                  AND (CAST(:type AS TEXT) IS NULL OR v.type = CAST(:type AS TEXT))
                  AND (
                        CAST(:implements AS UUID) IS NULL
                        OR EXISTS (SELECT 1 FROM template_implements ti JOIN learned_facts f ON f.id = ti.fact_id
                                    WHERE ti.template_id = v.template_id AND ti.version = v.version
                                      AND ti.fact_id = CAST(:implements AS UUID) AND f.workspace_id = t.workspace_id)
                      )
                  AND (
                        CAST(:pattern AS TEXT) IS NULL
                        OR t.name ILIKE CAST(:pattern AS TEXT) ESCAPE '\'
                        OR t.display_name ILIKE CAST(:pattern AS TEXT) ESCAPE '\'
                        OR t.description ILIKE CAST(:pattern AS TEXT) ESCAPE '\'
                        OR v.dialect ILIKE CAST(:pattern AS TEXT) ESCAPE '\'
                      )
                """.trimIndent()
        }

        /**
         * The working-version predicate of ONE tree level, shared by [listChildFolders],
         * [listChildTemplates] and [countChildTemplates] so a level, its folders and its total can
         * never disagree. It carries [listWhere]'s D55 COALESCE for the same reason: a
         * never-released template must still have a row in the tree.
         *
         * It is the unfiltered [listWhere] minus the `q` clause (browse and search are different
         * presentations, §9.2) plus the prefix scope. Every optional filter is CAST in the
         * SQL for the same reason as [listWhere]: a bare `? IS NULL` gives Postgres no type
         * to infer and the statement will not even prepare.
         */
        private val TREE_WHERE =
            """
            WHERE $TEMPLATE_LIVE_T
              AND t.workspace_id = :workspaceId
              AND v.version = COALESCE(
                    t.current_version,
                    (SELECT MAX(d.version) FROM template_versions d
                      WHERE d.template_id = t.id AND d.status = 'DRAFT')
                  )
              AND t.name LIKE CAST(:namePattern AS TEXT) ESCAPE '\'
              AND (CAST(:dialect AS TEXT) IS NULL OR v.dialect = CAST(:dialect AS TEXT))
              AND (CAST(:type AS TEXT) IS NULL OR v.type = CAST(:type AS TEXT))
            """.trimIndent()

        /**
         * The engine's record. `status`, `body_hash` and `updated_at` ride along since 132:
         * the registry caches by status (a DRAFT is re-read), the parsed-template cache keys
         * on the hash, and the loader reports the stamp as last-modified.
         */
        private const val SELECT_VERSION =
            "SELECT t.name AS template_id, v.version, v.engine, v.type, v.dialect, v.is_library, " +
                "v.imports_json::TEXT AS imports_json, v.body, v.contract_json::TEXT AS contract_json, " +
                "v.invariants_json::TEXT AS invariants_json, v.tests_json::TEXT AS tests_json, v.created_at, v.created_by, " +
                "v.status, v.body_hash, v.updated_at " +
                "FROM template_versions v JOIN templates t ON t.id = v.template_id"

        /** The one-draft partial unique index (versioning §3.3, V6). */
        private const val DRAFT_INDEX = "uq_template_versions_one_draft"

        /** The version table's primary key — a concurrent draft-create computing the same next number (#276). */
        private const val DRAFT_PK = "template_versions_pkey"

        /**
         * The canonical-hash SQL expression over a template's version-owned fields — the SAME
         * one V6's backfill used, built from the write's own parameters so the hash can never
         * disagree with the row being stored. `jsonb_build_object` normalizes key order, so
         * parameter order is irrelevant to the result.
         *
         * `dialect` is CAST for the reason every optional filter in this file is: since 046 it
         * is **nullable** (null exactly when `type = 'html'`, §5.1's `chk_type_dialect`), and a
         * bare parameter in `jsonb_build_object` gives Postgres no type to infer — the whole
         * statement then fails to prepare with `could not determine data type of parameter`,
         * so creating an html template was impossible on every write path this expression
         * serves. The cast does not change the hash: a text parameter and a `CAST(… AS TEXT)`
         * parameter both build a JSON string, and both build JSON null from null.
         */
        private const val TEMPLATE_HASH_EXPR =
            "encode(sha256(convert_to((jsonb_build_object('engine', :engine, 'dialect', CAST(:dialect AS TEXT)," +
                " 'is_library', :isLibrary, 'imports', CAST(:importsJson AS jsonb), 'body', :body)" +
                " || CASE WHEN CAST(:contractJson AS jsonb) IS NOT NULL" +
                " THEN jsonb_build_object('contract', CAST(:contractJson AS jsonb)," +
                " 'invariants', CAST(:invariantsJson AS jsonb), 'tests', CAST(:testsJson AS jsonb))" +
                " ELSE '{}'::jsonb END)::text, 'UTF8')), 'hex')"

        /** The version-detail column list, `t.name AS template_id` for the human id. */
        private const val DETAIL_COLS_PLAIN =
            "template_id, version, status, body_hash, created_at, created_by," +
                " released_at, released_by, discarded_at, discarded_by, updated_by, updated_at," +
                " created_via, updated_via"

        // Workspace-scoped only, deliberately WITHOUT an entity-live filter (101): a
        // DISCARDED template entity's version details are exactly what restore and §9.2's
        // import classification must read.
        private const val DETAIL_WHERE =
            "SELECT t.name AS template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by," +
                " v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at," +
                " v.created_via, v.updated_via" +
                " FROM template_versions v JOIN templates t ON t.id = v.template_id" +
                " WHERE t.workspace_id = :workspaceId"

        /**
         * #877 §B.1 — the pipeline node-type rule for a template pin ([PinNodeRules.TEMPLATE], shared with the pipeline
         * family's inverse and its outgoing extractor) over a lateral node alias `pnode`: the statements below that embed
         * a pin predicate read it, never a copy.
         */
        private val TEMPLATE_PIN_NODE_P = PinNodeRules.typeIn("pnode", PinNodeRules.TEMPLATE)

        /** The discard statement's embedded pin guard: a template-bearing node pinning `:name@:version`. */
        private val DISCARD_TEMPLATE_PIN_P =
            "$TEMPLATE_PIN_NODE_P AND pnode->'template'->>'id' = :name" +
                " AND ${InverseSql.jsonInt("pnode->'template'->'version'")} = :version"

        /**
         * The derived entity status (versioning §3.2, since V19 retired `is_deleted`): a
         * template is LIVE while it holds >= 1 DRAFT or RELEASED version. `t`-aliased probe.
         */
        private const val TEMPLATE_LIVE_T =
            "EXISTS (SELECT 1 FROM template_versions lv" +
                " WHERE lv.template_id = t.id AND lv.status IN ('DRAFT','RELEASED'))"

        /** [TEMPLATE_LIVE_T] for unaliased `UPDATE templates` contexts. */
        private const val TEMPLATE_LIVE =
            "EXISTS (SELECT 1 FROM template_versions lv" +
                " WHERE lv.template_id = templates.id AND lv.status IN ('DRAFT','RELEASED'))"

        /**
         * §3.2 as ruled by D55 — the authoring create: version 1 lands DRAFT,
         * `templates.current_version` stays NULL, and `updated_by`/`updated_at` are stamped the
         * way a draft WRITE stamps them (V6) so the 409's `details` are honest from the start.
         *
         * [INSERT_SQL] is its RELEASED twin and is NOT dead code: `TemplateImportService`'s
         * version-less path (promotion, the example/lake seeders) lands released content.
         */
        private val INSERT_DRAFT_SQL =
            """
            WITH new_template AS (
                INSERT INTO templates (name, display_name, description, current_version, workspace_id, created_by)
                VALUES (:name, :displayName, :description, NULL, :workspaceId, :actor)
                RETURNING id, name, display_name, description
            ), new_version AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, updated_by, updated_at, created_via, updated_via)
                SELECT id, 1, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'DRAFT', $TEMPLATE_HASH_EXPR, :actor, :actor, NOW(), :via, :via
                  FROM new_template
                RETURNING template_id, version, engine, type, dialect, is_library, imports_json::TEXT AS imports_json,
                          body, contract_json::TEXT AS contract_json, invariants_json::TEXT AS invariants_json,
                          tests_json::TEXT AS tests_json, created_at, created_by
            )
            SELECT t.name AS id, t.display_name, t.description,
                   v.version, v.engine, v.type, v.dialect, v.is_library, v.imports_json, v.body,
                   v.contract_json, v.invariants_json, v.tests_json, v.created_at,
                   v.created_by AS version_created_by, 'DRAFT' AS status, $TEMPLATE_HASH_EXPR AS body_hash,
                   ${TemplateImplementsRepository.NO_CITATIONS_COLUMNS}
              FROM new_template t
              JOIN new_version v ON v.template_id = t.id
            """.trimIndent()

        private val INSERT_SQL =
            """
            WITH new_template AS (
                INSERT INTO templates (name, display_name, description, current_version, workspace_id, created_by)
                VALUES (:name, :displayName, :description, 1, :workspaceId, :actor)
                RETURNING id, name, display_name, description
            ), new_version AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, released_by, released_at)
                SELECT id, 1, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'RELEASED', $TEMPLATE_HASH_EXPR, :actor, :actor, NOW()
                  FROM new_template
                RETURNING template_id, version, engine, type, dialect, is_library, imports_json::TEXT AS imports_json,
                          body, contract_json::TEXT AS contract_json, invariants_json::TEXT AS invariants_json,
                          tests_json::TEXT AS tests_json, created_at, created_by
            )
            SELECT t.name AS id, t.display_name, t.description,
                   v.version, v.engine, v.type, v.dialect, v.is_library, v.imports_json, v.body,
                   v.contract_json, v.invariants_json, v.tests_json, v.created_at,
                   v.created_by AS version_created_by, 'RELEASED' AS status, $TEMPLATE_HASH_EXPR AS body_hash,
                   ${TemplateImplementsRepository.NO_CITATIONS_COLUMNS}
              FROM new_template t
              JOIN new_version v ON v.template_id = t.id
            """.trimIndent()

        /** versioning §5.1 — copy-on-write draft create; index metadata moves at save time.
         *
         * The pre-allocated number is `max(existing version) + 1` — the pointer-plus-one in
         * §3.4's prose, made safe against any preserved-version import that landed a higher
         * number; the CONTENT still copies from the current released version.
         *
         * The `<> v.body_hash` predicate is the NO-OP guard (versioning §5.1, the pipeline
         * mirror): identical content must not burn a version number. The `noop` arm returns
         * the RELEASED detail in that case (status RELEASED is the no-op signal). `meta`
         * fires when EITHER arm matched — index metadata is not part of the hashed artifact,
         * so a content-identical save that renames `display_name`/`description` still moves
         * it (§6's asymmetry). Both arms join `guard`, so a stale precondition still yields
         * zero rows ⇒ 409. A draft edited back to its released parent is left alone (never
         * auto-discarded) — see [writeDraft]. */
        private val CREATE_DRAFT_SQL =
            """
            WITH guard AS (
                SELECT 1
                  FROM template_versions v JOIN templates t ON t.id = v.template_id
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND v.version = t.current_version AND v.status = 'RELEASED' AND v.body_hash = :expectedHash
            ), draft AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, updated_by, updated_at, created_via, updated_via)
                SELECT v.template_id,
                       (SELECT COALESCE(MAX(d2.version), 0) + 1 FROM template_versions d2 WHERE d2.template_id = v.template_id),
                       :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary,
                       CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'DRAFT', $TEMPLATE_HASH_EXPR, :actor, :actor, NOW(), :via, :via
                  FROM template_versions v JOIN templates t ON t.id = v.template_id
                 WHERE t.name = :name AND t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T
                   AND v.version = t.current_version AND v.status = 'RELEASED'
                   AND $TEMPLATE_HASH_EXPR <> v.body_hash
                   AND NOT EXISTS (SELECT 1 FROM template_versions d
                                   WHERE d.template_id = v.template_id AND d.status = 'DRAFT')
                RETURNING $DETAIL_COLS_PLAIN
            ), noop AS (
                SELECT v.template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                       v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at,
                       v.created_via, v.updated_via
                  FROM template_versions v JOIN templates t ON t.id = v.template_id
                  JOIN guard ON TRUE
                 WHERE t.name = :name AND t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T
                   AND v.version = t.current_version AND v.status = 'RELEASED'
                   AND $TEMPLATE_HASH_EXPR = v.body_hash
                   -- A draft that raced in owns the working state: identical content is then
                   -- a stale base (409), never a no-op (the pipeline mirror's reason).
                   AND NOT EXISTS (SELECT 1 FROM template_versions d
                                   WHERE d.template_id = v.template_id AND d.status = 'DRAFT')
            ), meta AS (
                UPDATE templates
                   SET display_name = :displayName, description = :description, updated_at = NOW()
                 WHERE name = :name AND workspace_id = :workspaceId AND $TEMPLATE_LIVE
                   AND (EXISTS (SELECT 1 FROM draft) OR EXISTS (SELECT 1 FROM noop))
                RETURNING 1
            )
            SELECT t.name AS template_id, draft.version, draft.status, draft.body_hash,
                   draft.created_at, draft.created_by, draft.released_at, draft.released_by, draft.discarded_at, draft.discarded_by,
                   draft.updated_by, draft.updated_at, draft.created_via, draft.updated_via
              FROM draft, guard, meta
              JOIN templates t ON t.name = :name AND t.workspace_id = :workspaceId
            UNION ALL
            SELECT t.name AS template_id, noop.version, noop.status, noop.body_hash,
                   noop.created_at, noop.created_by, noop.released_at, noop.released_by, noop.discarded_at, noop.discarded_by,
                   noop.updated_by, noop.updated_at, noop.created_via, noop.updated_via
              FROM noop, meta
              JOIN templates t ON t.name = :name AND t.workspace_id = :workspaceId
            """.trimIndent()

        /** versioning §5.2 — in-place draft write; index metadata moves at save time. */
        private val WRITE_DRAFT_SQL =
            """
            WITH written AS (
                UPDATE template_versions v
                   SET engine = :engine, type = CAST(:type AS TEXT), dialect = CAST(:dialect AS TEXT),
                       is_library = :isLibrary,
                       imports_json = CAST(:importsJson AS jsonb), body = :body,
                       contract_json = CAST(:contractJson AS jsonb), invariants_json = CAST(:invariantsJson AS jsonb),
                       tests_json = CAST(:testsJson AS jsonb),
                       body_hash = $TEMPLATE_HASH_EXPR,
                       updated_by = :actor, updated_at = NOW(), updated_via = :via
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T
                   AND v.template_id = t.id AND v.status = 'DRAFT' AND v.body_hash = :expectedHash
                RETURNING v.template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                          v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at,
                          v.created_via, v.updated_via
            ), meta AS (
                UPDATE templates
                   SET display_name = :displayName, description = :description, updated_at = NOW()
                 WHERE name = :name AND workspace_id = :workspaceId AND $TEMPLATE_LIVE
                   AND EXISTS (SELECT 1 FROM written)
                RETURNING 1
            )
            SELECT t.name AS template_id, w.version, w.status, w.body_hash, w.created_at, w.created_by,
                   w.released_at, w.released_by, w.discarded_at, w.discarded_by, w.updated_by, w.updated_at,
                   w.created_via, w.updated_via
              FROM written w
              JOIN templates t ON t.id = w.template_id, meta
            """.trimIndent()

        /** versioning §5.3 — release: flip + pointer bump, one statement. */
        private val RELEASE_DRAFT_SQL =
            """
            WITH locked AS (
                UPDATE template_versions v
                   SET status = 'RELEASED', released_at = NOW(), released_by = :actor
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId AND $TEMPLATE_LIVE_T
                   AND v.template_id = t.id AND v.status = 'DRAFT' AND v.body_hash = :expectedHash
                RETURNING v.template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                          v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at,
                          v.created_via, v.updated_via
            ), bumped AS (
                UPDATE templates
                   SET current_version = (SELECT version FROM locked), updated_at = NOW()
                 WHERE name = :name AND workspace_id = :workspaceId AND $TEMPLATE_LIVE
                   AND EXISTS (SELECT 1 FROM locked)
                RETURNING id
            )
            SELECT t.name AS template_id, l.version, l.status, l.body_hash, l.created_at, l.created_by,
                   l.released_at, l.released_by, l.discarded_at, l.discarded_by, l.updated_by, l.updated_at,
                   l.created_via, l.updated_via
              FROM locked l
              JOIN templates t ON t.id = l.template_id, bumped b
            """.trimIndent()

        /**
         * versioning §9.2 + D60 (101) — the version-less import: allocation is
         * `max(version) + 1` (this rewrite also closes the latent V18 defect where
         * `current_version + 1` computed NULL on a never-released template — the pipeline
         * twin had the COALESCE, this side did not), and the pointer moves ONLY when the
         * entity has no current at all. Index metadata rides that move, and nothing else.
         */
        private val APPEND_RELEASED_SQL =
            """
            WITH alloc AS (
                SELECT COALESCE(MAX(v.version), 0) + 1 AS next
                  FROM template_versions v JOIN templates t ON t.id = v.template_id
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
            ), new_version AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, released_by, released_at)
                SELECT t.id, alloc.next, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'RELEASED', $TEMPLATE_HASH_EXPR, :actor, :actor, NOW()
                  FROM templates t, alloc
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                RETURNING template_id, version, engine, type, dialect, is_library, imports_json::TEXT AS imports_json,
                          body, contract_json::TEXT AS contract_json, invariants_json::TEXT AS invariants_json,
                          tests_json::TEXT AS tests_json, created_at, created_by
            ), bumped AS (
                UPDATE templates
                   SET current_version = COALESCE(current_version, (SELECT version FROM new_version)),
                       display_name = CASE WHEN current_version IS NULL THEN :displayName ELSE display_name END,
                       description = CASE WHEN current_version IS NULL THEN :description ELSE description END,
                       updated_at = NOW()
                  WHERE name = :name AND workspace_id = :workspaceId
                    AND EXISTS (SELECT 1 FROM new_version)
                RETURNING id, name, display_name, description, current_version
            )
            SELECT t.name AS id, t.display_name, t.description,
                   v.version, v.engine, v.type, v.dialect, v.is_library, v.imports_json, v.body,
                   v.contract_json, v.invariants_json, v.tests_json, v.created_at,
                   v.created_by AS version_created_by, 'RELEASED' AS status, $TEMPLATE_HASH_EXPR AS body_hash,
                   ${TemplateImplementsRepository.NO_CITATIONS_COLUMNS}
              FROM bumped t
              JOIN new_version v ON v.template_id = t.id
            """.trimIndent()

        /** versioning §9.2 — new template at the source's exact version number. */
        private val IMPORT_NEW_TEMPLATE_SQL =
            """
            WITH new_template AS (
                INSERT INTO templates (name, display_name, description, current_version, workspace_id, created_by)
                VALUES (:name, :displayName, :description, :version, :workspaceId, :actor)
                RETURNING id, name, display_name, description, current_version
            ), new_version AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, released_by, released_at)
                SELECT id, :version, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'RELEASED', :bodyHash, :actor, :actor, COALESCE(:releasedAt, NOW())
                  FROM new_template
                RETURNING template_id, version, engine, type, dialect, is_library, imports_json::TEXT AS imports_json,
                          body, contract_json::TEXT AS contract_json, invariants_json::TEXT AS invariants_json,
                          tests_json::TEXT AS tests_json, created_at, created_by
            )
            SELECT t.name AS id, t.display_name, t.description,
                   v.version, v.engine, v.type, v.dialect, v.is_library, v.imports_json, v.body,
                   v.contract_json, v.invariants_json, v.tests_json, v.created_at,
                   v.created_by AS version_created_by, 'RELEASED' AS status, :bodyHash AS body_hash,
                   ${TemplateImplementsRepository.NO_CITATIONS_COLUMNS}
              FROM new_template t
              JOIN new_version v ON v.template_id = t.id
            """.trimIndent()

        /** #523 — a step's new template row: no pointer (R7.4). */
        private val STEP_NEW_TEMPLATE_SQL =
            """
            INSERT INTO templates (name, display_name, description, current_version, workspace_id, created_by)
            VALUES (:name, :displayName, :description, NULL, :workspaceId, :actor)
            """.trimIndent()

        /** #523 — a step's version row alone: RELEASED at its exact number, the pointer untouched. */
        private val STEP_INSERT_VERSION_SQL =
            """
            WITH ins AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, released_by, released_at)
                SELECT t.id, :version, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'RELEASED', :bodyHash, :actor, :actor, COALESCE(:releasedAt, NOW())
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND NOT EXISTS (SELECT 1 FROM template_versions v
                                    WHERE v.template_id = t.id AND v.version = :version)
                RETURNING template_id, version, status, body_hash, created_at, created_by,
                          released_at, released_by, discarded_at, discarded_by, updated_by, updated_at,
                          created_via, updated_via
            )
            SELECT t.name AS template_id, i.version, i.status, i.body_hash, i.created_at, i.created_by,
                   i.released_at, i.released_by, i.discarded_at, i.discarded_by, i.updated_by, i.updated_at,
                   i.created_via, i.updated_via
              FROM ins i
              JOIN templates t ON t.id = i.template_id
            """.trimIndent()

        /** #523 (O13) — the step's pointer, set only when there is none. */
        private val STEP_POINTER_SQL =
            """
            UPDATE templates
               SET current_version = :version, display_name = :displayName, description = :description, updated_at = NOW()
             WHERE name = :name AND workspace_id = :workspaceId AND current_version IS NULL
            """.trimIndent()

        /**
         * versioning §9.2 + D60 (101) — exact-version insert onto an existing template.
         * The pointer moves ONLY when it is NULL (first import onto a current-less entity);
         * index metadata rides that same move. No live predicate: the import classification
         * must reach DISCARDED entities too (§9.2's present-DISCARDED row).
         */
        private val INSERT_RELEASED_VERSION_SQL =
            """
            WITH ins AS (
                INSERT INTO template_versions
                    (template_id, version, engine, type, dialect, is_library, imports_json, body,
                     contract_json, invariants_json, tests_json,
                     status, body_hash, created_by, released_by, released_at)
                SELECT t.id, :version, :engine, CAST(:type AS TEXT), CAST(:dialect AS TEXT), :isLibrary, CAST(:importsJson AS jsonb), :body,
                       CAST(:contractJson AS jsonb), CAST(:invariantsJson AS jsonb), CAST(:testsJson AS jsonb),
                       'RELEASED', :bodyHash, :actor, :actor, COALESCE(:releasedAt, NOW())
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND NOT EXISTS (SELECT 1 FROM template_versions v
                                    WHERE v.template_id = t.id AND v.version = :version)
                RETURNING template_id, version, status, body_hash, created_at, created_by,
                          released_at, released_by, discarded_at, discarded_by, updated_by, updated_at,
                          created_via, updated_via
            ), bumped AS (
                UPDATE templates
                   SET current_version = COALESCE(current_version, :version),
                       display_name = CASE WHEN current_version IS NULL THEN :displayName ELSE display_name END,
                       description = CASE WHEN current_version IS NULL THEN :description ELSE description END,
                       updated_at = NOW()
                 WHERE name = :name AND workspace_id = :workspaceId
                   AND EXISTS (SELECT 1 FROM ins)
                RETURNING 1
            )
            SELECT t.name AS template_id, i.version, i.status, i.body_hash, i.created_at, i.created_by,
                   i.released_at, i.released_by, i.discarded_at, i.discarded_by, i.updated_by, i.updated_at,
                   i.created_via, i.updated_via
              FROM ins i
              JOIN templates t ON t.id = i.template_id, bumped
            """.trimIndent()

        /** §3.4 (101) — the template pointer fallback; the twin of the pipeline statement. */
        private val T_POINTER_FALLBACK_SQL =
            """
            UPDATE templates
               SET current_version = (
                       SELECT MAX(lv.version) FROM template_versions lv JOIN templates t ON t.id = lv.template_id
                        WHERE t.name = :name AND t.workspace_id = :workspaceId
                          AND (lv.status = 'RELEASED' OR (:draftEligible AND lv.status = 'DRAFT'))
                   ),
                   updated_at = NOW()
             WHERE name = :name AND workspace_id = :workspaceId
               AND current_version = :version
            """.trimIndent()

        /**
         * §3.1 (101) — discard a RELEASED template version: flip + stamps + pointer
         * recompute in one statement, with graph rule 1's pin guard riding the flip (the
         * same lateral [PipelineRepository.findLiveVersionsPinningTemplateVersion] runs —
         * one expression in two files, tied together by the model test's pin invariant).
         */
        private val T_DISCARD_VERSION_SQL =
            """
            WITH flipped AS (
                UPDATE template_versions v
                   SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = :actor
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND v.template_id = t.id AND v.version = :version AND v.status = 'RELEASED'
                   AND NOT EXISTS (
                       SELECT 1 FROM pipelines pp
                       JOIN pipeline_versions pv ON pv.pipeline_id = pp.id
                       CROSS JOIN LATERAL jsonb_array_elements(pv.body_json->'nodes') AS pnode
                        WHERE pp.workspace_id = :workspaceId
                          AND pv.status IN ('DRAFT','RELEASED')
                          AND $DISCARD_TEMPLATE_PIN_P
                   )
                RETURNING v.template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                          v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at,
                          v.created_via, v.updated_via
            ), bumped AS (
                UPDATE templates t
                   SET current_version = CASE
                           WHEN t.current_version = :version THEN (
                               -- EXCLUDE the version being discarded: same-statement CTEs
                               -- cannot see flipped's write (the pipeline twin's comment).
                               SELECT MAX(lv.version) FROM template_versions lv
                                WHERE lv.template_id = t.id AND lv.version <> :version
                                  AND (lv.status = 'RELEASED' OR (:draftEligible AND lv.status = 'DRAFT'))
                           )
                           ELSE t.current_version
                       END,
                       updated_at = NOW()
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND EXISTS (SELECT 1 FROM flipped)
                RETURNING 1
            )
            SELECT t.name AS template_id, f.version, f.status, f.body_hash, f.created_at, f.created_by,
                   f.released_at, f.released_by, f.discarded_at, f.discarded_by, f.updated_by, f.updated_at,
                   f.created_via, f.updated_via
              FROM flipped f
              JOIN templates t ON t.id = f.template_id, bumped
            """.trimIndent()

        /** §3.1 (101) — restore a DISCARDED template version; `GREATEST(COALESCE(cur,0), v)` is D60's restore rule. */
        private val T_RESTORE_VERSION_SQL =
            """
            WITH restored AS (
                UPDATE template_versions v
                   SET status = 'RELEASED', discarded_at = NULL, discarded_by = NULL
                  FROM templates t
                 WHERE t.name = :name AND t.workspace_id = :workspaceId
                   AND v.template_id = t.id AND v.version = :version AND v.status = 'DISCARDED'
                RETURNING v.template_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                          v.released_at, v.released_by, v.discarded_at, v.discarded_by, v.updated_by, v.updated_at,
                          v.created_via, v.updated_via
            ), bumped AS (
                UPDATE templates
                   SET current_version = GREATEST(COALESCE(current_version, 0), (SELECT version FROM restored)),
                       updated_at = NOW()
                 WHERE name = :name AND workspace_id = :workspaceId
                   AND EXISTS (SELECT 1 FROM restored)
                RETURNING 1
            )
            SELECT t.name AS template_id, r.version, r.status, r.body_hash, r.created_at, r.created_by,
                   r.released_at, r.released_by, r.discarded_at, r.discarded_by, r.updated_by, r.updated_at,
                   r.created_via, r.updated_via
              FROM restored r
              JOIN templates t ON t.id = r.template_id, bumped
            """.trimIndent()

        /** §3.4 (101) — the template manual switch; eligibility rides the EXISTS. */
        private val T_SWITCH_CURRENT_SQL =
            """
            UPDATE templates t
               SET current_version = :version, updated_at = NOW()
             WHERE t.name = :name AND t.workspace_id = :workspaceId
               AND EXISTS (
                   SELECT 1 FROM template_versions v
                    WHERE v.template_id = t.id AND v.version = :version
                      AND (v.status = 'RELEASED' OR (:draftEligible AND v.status = 'DRAFT'))
               )
            RETURNING t.current_version
            """.trimIndent()

        /**
         * §3.5 (101) — the entity purge's offer: DRAFT-ONLY templates whose only pinner
         * among pipeline versions is the pipeline being purged. "Only pinner" counts EVERY
         * stored version of every other pipeline — DRAFT, RELEASED and DISCARDED alike
         * (owner ruling R12, 2026-09-13): a discarded version can be restored, and restore
         * would lose its meaning if the templates it runs could be purged out from under it.
         * A purged version has no row, so it cannot pin. The pin probes walk the nodes
         * laterally and match the template pin exactly — a text LIKE over the body would
         * false-positive on a name that merely appears in prose.
         */
        private val EXCLUSIVE_DRAFT_TEMPLATES_SQL =
            """
            SELECT t.name
              FROM templates t
             WHERE t.workspace_id = :workspaceId
               AND EXISTS (SELECT 1 FROM template_versions v WHERE v.template_id = t.id AND v.status = 'DRAFT')
               AND NOT EXISTS (SELECT 1 FROM template_versions v WHERE v.template_id = t.id AND v.status <> 'DRAFT')
               AND EXISTS (
                   SELECT 1 FROM pipeline_versions pv
                   CROSS JOIN LATERAL jsonb_array_elements(pv.body_json->'nodes') AS pnode
                    WHERE pv.pipeline_id = :pipelineId AND pv.status IN ('DRAFT','RELEASED')
                      AND $TEMPLATE_PIN_NODE_P AND pnode->'template'->>'id' = t.name
               )
               AND NOT EXISTS (
                   SELECT 1 FROM pipeline_versions pv JOIN pipelines pp ON pp.id = pv.pipeline_id
                   CROSS JOIN LATERAL jsonb_array_elements(pv.body_json->'nodes') AS pnode
                    WHERE pv.pipeline_id <> :pipelineId
                      AND pp.workspace_id = :workspaceId
                      AND $TEMPLATE_PIN_NODE_P AND pnode->'template'->>'id' = t.name
               )
             ORDER BY t.name
            """.trimIndent()

        private val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                Template(
                    id = rs.getString("id"),
                    version = rs.getInt("version"),
                    engine = rs.getString("engine"),
                    type = TemplateType.fromWire(rs.getString("type")) ?: TemplateType.SQL,
                    dialect = rs.getString("dialect")?.let(Dialect::fromWire),
                    displayName = rs.getString("display_name"),
                    description = rs.getString("description"),
                    imports = TemplateJson.readImports(rs.getString("imports_json")),
                    body = rs.getString("body"),
                    contract = ScriptBlocks.readContract(rs.getString("contract_json")),
                    invariants = ScriptBlocks.readInvariants(rs.getString("invariants_json")),
                    tests = ScriptBlocks.readTests(rs.getString("tests_json")),
                    isLibrary = rs.getBoolean("is_library"),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    createdBy = rs.getObject("version_created_by", UUID::class.java),
                    status = PipelineVersionStatus.fromWire(rs.getString("status")),
                    bodyHash = rs.getString("body_hash"),
                ).let { template ->
                    // 7e (script-nodes §2.3/§8.2): the citations and the retired ones among
                    // them, computed by this row's own query. `implements` belongs to the
                    // script types (null on sql/html, like the blocks).
                    template.copy(
                        implements =
                            if (template.type.isScript) TemplateImplementsRepository.readIds(rs.getString("implements_json")) else null,
                        retiredFacts = TemplateImplementsRepository.readRetired(rs.getString("retired_facts_json")),
                    )
                }
            }

        private val DETAIL_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                TemplateVersionDetail(
                    templateId = rs.getString("template_id"),
                    version = rs.getInt("version"),
                    status = PipelineVersionStatus.fromWire(rs.getString("status")),
                    bodyHash = rs.getString("body_hash"),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    createdBy = rs.getObject("created_by", UUID::class.java),
                    releasedAt = rs.getObject("released_at", OffsetDateTime::class.java)?.toInstant(),
                    releasedBy = rs.getObject("released_by", UUID::class.java),
                    discardedAt = rs.getObject("discarded_at", OffsetDateTime::class.java)?.toInstant(),
                    discardedBy = rs.getObject("discarded_by", UUID::class.java),
                    updatedBy = rs.getObject("updated_by", UUID::class.java),
                    updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java)?.toInstant(),
                    createdVia = rs.getString("created_via"),
                    updatedVia = rs.getString("updated_via"),
                )
            }

        private val VERSION_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                TemplateVersion(
                    id = rs.getString("template_id"),
                    version = rs.getInt("version"),
                    engine = rs.getString("engine"),
                    type = TemplateType.fromWire(rs.getString("type")) ?: TemplateType.SQL,
                    dialect = rs.getString("dialect")?.let(Dialect::fromWire),
                    isLibrary = rs.getBoolean("is_library"),
                    imports = TemplateJson.readImports(rs.getString("imports_json")),
                    body = rs.getString("body"),
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    createdBy = rs.getObject("created_by", UUID::class.java),
                    status = PipelineVersionStatus.fromWire(rs.getString("status")),
                    bodyHash = rs.getString("body_hash"),
                    updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java)?.toInstant(),
                    contractJson = rs.getString("contract_json"),
                    invariantsJson = rs.getString("invariants_json"),
                    testsJson = rs.getString("tests_json"),
                )
            }
    }
}

/**
 * One stored template version as the dependency provider reads it (#873, [TemplateRepository.findReleaseVersions]): the
 * full version, the entity's surrogate id, and its current pointer — null when never released or no longer live.
 */
data class TemplateReleaseRow(
    val entityUuid: UUID,
    val currentVersion: Int?,
    val template: Template,
)
