package co.datapipelines.pipeline

import co.datapipelines.pipeline.inverse.InverseRequest
import co.datapipelines.pipeline.inverse.InverseRow
import co.datapipelines.pipeline.inverse.InverseScope
import co.datapipelines.pipeline.inverse.InverseSql
import co.datapipelines.pipeline.inverse.PipelinePinRows
import co.datapipelines.pipeline.release.RaceSavepoint
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseSql
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.pipeline.release.countedKeyArrays
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** What a draft purge did (versioning §3.1/§5.4, 101) — the row is always gone. */
sealed interface PurgeOutcome {
    /** The draft went; other versions remain, so the entity stays. */
    data class VersionPurged(
        val executionsDeleted: Int,
        val record: PipelineRecord,
    ) : PurgeOutcome

    /** The draft was the ONLY version: the entity row went with it (§3.2's entity purge). */
    data class EntityPurged(
        val executionsDeleted: Int,
    ) : PurgeOutcome
}

/**
 * One pipeline node's pin of a template version — the template used-by reverse arrow (040).
 *
 * Enough to act on (040 D3), not just to count: the pipeline (id + machine name), the node id
 * within it, and the pipeline version whose body carries the pin. `pinnedVersion` is redundant
 * for the per-version scans (they filter on it) and load-bearing for the any-version scan,
 * where each row may pin a different version of the same template.
 */
data class TemplatePin(
    val pipelineId: UUID,
    val pipelineName: String,
    val pipelineVersion: Int,
    val versionStatus: PipelineVersionStatus,
    val nodeId: String,
    val pinnedVersion: Int,
)

/**
 * One pipeline node's reference to a datasource, from ONE stored pipeline version (061/T79) —
 * the datasource twin of [TemplatePin], and deliberately the same shape.
 *
 * `pipelineVersion` is the load-bearing field: it says WHICH stored body carries the
 * reference, which is the whole difference between the delete guard that shipped and the one
 * that works. A pipeline released at v1 against datasource `X` and re-released at v2 without
 * it still executes v1 on demand, so v1's reference is live.
 */
data class DatasourceRef(
    val pipelineId: UUID,
    val pipelineName: String,
    val pipelineVersion: Int,
    val versionStatus: PipelineVersionStatus,
    val nodeId: String,
)

/**
 * One DRAFT or RELEASED pipeline version's stored body, keyed by the pipeline's [name] and the [version] number — a row
 * of [PipelineRepository.findLiveVersionBodiesByName], the bulk read the release's apply-time prerequisite check feeds
 * to its datasource extractor (#873 R1). [bodyJson] is the stored `body_json::TEXT`, exactly as [PipelineRepository.findVersionBody]
 * returns it.
 */
data class PipelineVersionBody(
    val name: String,
    val version: Int,
    val bodyJson: String,
)

/**
 * One pipeline version of ANY status, keyed by the pipeline's [name] and the matched [version] number — a row of
 * [PipelineRepository.findVersionNodesByName], the bulk read the dependency graph's pipeline provider resolves a batch
 * from (#887). It carries what [PipelineRepository.findByNameAnyStatus], [PipelineRepository.findVersionDetail] and
 * [PipelineRepository.findVersionBody] answer together for that key: the pipeline's [pipelineId] and [currentVersion]
 * (the entity's pointer, NOT the matched [version]), the version's [status] and [bodyHash], and [bodyJson] — the stored
 * `body_json::TEXT`, exactly as [PipelineRepository.findVersionBody] returns it, or null for a DISCARDED version, whose
 * body is never read.
 */
data class PipelineVersionNode(
    val pipelineId: UUID,
    val name: String,
    val version: Int,
    val currentVersion: Int?,
    val status: PipelineVersionStatus,
    val bodyHash: String,
    val bodyJson: String?,
)

/**
 * Persistence for `pipelines` and `pipeline_versions` (metadata-db §4.4/§4.5/§6,
 * versioning §5/§9).
 *
 * `NamedParameterJdbcTemplate` exclusively — no JPA, no Hibernate, no Exposed
 * (module-structure §8.1): every query is explicit SQL, so there is no generated SQL to
 * reverse-engineer and no lazy-loading trap. The repository lives in the module that owns
 * the entity (§3.1 persistence-ownership rule 1); the `DataSource` bean is app-level and
 * schema creation belongs to `app`'s Flyway alone (rule 2) — nothing here creates or alters
 * a table.
 *
 * ## The version lifecycle (versioning §3, since V6; rewritten 101)
 *
 * The immutability discipline of metadata-db §4.5, amended: **RELEASED and DISCARDED rows
 * are never UPDATEd; DRAFT rows may be; only the DB predicate `status = 'DRAFT'` permits
 * mutation.** One bounded, checkable exception replaces "append-only forever" — and 101
 * adds the second bounded one: **discard/restore flip a RELEASED↔DISCARDED row's status
 * and discard stamps, nothing else** (§3.1).
 *
 *  - [create] lands version 1 as DRAFT (D55) or RELEASED (import/seeder paths only).
 *  - [createDraft] copies the current released version to a DRAFT (copy-on-write, §5.1) —
 *    the partial unique index `uq_pipeline_versions_one_draft` makes two simultaneous
 *    first-writers race-safe: the loser violates the index and surfaces as
 *    `pipeline.version.conflict` carrying the winner's hash.
 *  - [writeDraft] overwrites the DRAFT in place (§5.2). There is no third write branch.
 *  - [releaseDraft] flips the DRAFT to RELEASED and sets `pipelines.current_version`
 *    (§5.3) — release(v) ⇒ current = v, the first of D60's four pointer events.
 *  - [discardVersion] flips a RELEASED version to DISCARDED and recomputes the pointer
 *    only when that version WAS the pointer (§3.4); [restoreVersion] flips it back and
 *    moves the pointer only above-current-or-NULL; [switchCurrent] is the manual switch.
 *  - [purgeDraft] deletes a DRAFT row **together with its executions** (§5.4) — the
 *    pre-101 flip-to-DISCARDED branch is withdrawn; when it was the sole version the
 *    entity row goes too.
 *  - [purgeEntity] deletes an only-draft entity and its row (§3.2).
 *
 * Every mutation carries its caller's content-hash precondition in the statement's own
 * `WHERE` clause where one applies (§4.2): zero rows affected ⇒ stale base ⇒ the caller
 * maps the 409. Single-statement writes stay single (data-modifying CTE where two tables
 * move together), atomic without an enclosing transaction — `@Transactional` belongs on
 * the service layer (metadata-db §6.3), and a repository that quietly depends on a caller
 * remembering to open one is a repository with a corruption path.
 *
 * ## `body_hash` — one expression everywhere
 *
 * The canonical body is the database's JSONB text projection, hashed
 * `encode(sha256(convert_to(<jsonb>::text, 'UTF8')), 'hex')` BY THE DATABASE. The backfill (V6) and
 * every write statement below share that one expression, so a body's hash cannot differ
 * between the writer and the reader (versioning §4.1's canonicalization rule, spelled
 * mechanically; a JSONB column does not preserve the writer's key order, so the
 * serializer string itself would be a drifting anchor).
 *
 * ## Workspace scoping (slice 2)
 *
 * Since V4 every pipeline belongs to a workspace and `name` is unique per workspace
 * (metadata-db §4.4). Every method below takes the active workspace explicitly as
 * `workspaceId` — **no default anywhere** (design §5: all authored-content operations are
 * scoped to the request's resolved workspace). A missing caller is a compile error, never
 * a silent resolution in some default world.
 *
 * ## `updated_at`
 *
 * metadata-db §2: there are no triggers in this schema; every `UPDATE` on `pipelines`
 * sets `updated_at = NOW()` in its own `SET` clause. `pipeline_versions.updated_at` (V6)
 * belongs to the DRAFT write path only — a release or discard flip does not restamp it
 * (versioning §11: the column is draft-write metadata, not a row-modification clock).
 *
 * `TooManyFunctions` is suppressed because the version-lifecycle round made this class the
 * single owner of every `pipeline_versions` statement — lifecycle reads, the four write
 * paths, and both import modes — and splitting it would scatter one table's invariants
 * across files (the `DatasourceRepository` precedent for the same shape).
 */
@Suppress("TooManyFunctions", "LargeClass") // see the KDoc above
class PipelineRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** Distinct-object inventory under the caller's workspace and version lens. */
    fun inventory(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
    ): co.datapipelines.pipeline.Inventory =
        co.datapipelines.pipeline.InventorySource
            .aggregate(jdbc, co.datapipelines.pipeline.NavigationFamily.PIPELINES, workspaceId, lens)

    /**
     * #598a — the overview's lifecycle and maturity charts from one statement, under the same workspace and lens;
     * #598b — and the activity chart at [now], actively developed over the last [activeDays] days.
     */
    fun charts(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        now: Instant,
        activeDays: Int,
    ): co.datapipelines.pipeline.ChartInventory =
        co.datapipelines.pipeline.ChartInventorySource
            .aggregate(jdbc, co.datapipelines.pipeline.NavigationFamily.PIPELINES, workspaceId, lens, now, activeDays)

    /** #556 — the overview's Recently updated list under the caller's workspace and version lens. */
    fun recent(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        limit: Int = co.datapipelines.pipeline.RecentSource.DEFAULT_LIMIT,
    ): List<co.datapipelines.pipeline.RecentRow> =
        co.datapipelines.pipeline.RecentSource
            .recent(jdbc, co.datapipelines.pipeline.NavigationFamily.PIPELINES, workspaceId, lens, limit)

    /** Complete, body-free tree pages; authorization precedes folder derivation. */
    fun navigation(request: co.datapipelines.pipeline.NavigationRequest): List<co.datapipelines.pipeline.NavigationRow> =
        co.datapipelines.pipeline.NavigationSource
            .page(jdbc, co.datapipelines.pipeline.NavigationFamily.PIPELINES, request)

    /**
     * The 067 tree read (see [listFolder]) — constructed here, so nothing else has to wire it,
     * and HANDED this class's own row projection and mapper rather than owning a second copy
     * of the `pipelines` column list. The companion stays private; the collaborator gets the
     * two values it needs and nothing else.
     */
    private val tree = PipelineTreeQueries(jdbc, SELECT_COLUMNS, MAPPER)

    /** The family's native bounded inverse statements (#877 §B.1) — every reverse-arrow scan below pages them. */
    private val inverse = PipelineInverseQueries(jdbc)

    /** The pipeline's metadata row, or null when it does not exist, is soft-deleted, or lives in another workspace. */
    fun findById(
        workspaceId: UUID,
        id: UUID,
    ): PipelineRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS WHERE id = :id AND workspace_id = :workspaceId AND $ENTITY_LIVE",
                mapOf("id" to id, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /**
     * As [findById], but **including DISCARDED entities** — restore is the one way back for
     * an entity whose every version was discarded, so its pre-reads must not filter on the
     * derived live status (§3.5's `{X,X}` rows).
     */
    fun findByIdAnyStatus(
        workspaceId: UUID,
        id: UUID,
    ): PipelineRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS WHERE id = :id AND workspace_id = :workspaceId",
                mapOf("id" to id, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /** As [findById], by machine name — the identifier MCP and cross-pipeline references use (§3.2). */
    fun findByName(
        workspaceId: UUID,
        name: String,
    ): PipelineRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS WHERE name = :name AND workspace_id = :workspaceId AND $ENTITY_LIVE",
                mapOf("name" to name, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /**
     * As [findByName], but **including DISCARDED entities** — the read composition needs
     * (versioning §3.2, since 101 replaced soft delete with the derived entity status).
     *
     * Discarding does not affect existing pinned references (design
     * 2026-08-13-pipeline-node-type D7, mirroring templates): a saved PIPELINE node keeps
     * resolving its pinned child after the child's entity is discarded. The save-time
     * resolver reads the entity's derived status ([hasLiveVersion]) to block only NEW
     * references, and the runtime runner reads the pinned body either way. Callers that
     * list or look up live pipelines use [findByName].
     */
    fun findByNameAnyStatus(
        workspaceId: UUID,
        name: String,
    ): PipelineRecord? =
        jdbc
            .query(
                "$SELECT_COLUMNS WHERE name = :name AND workspace_id = :workspaceId",
                mapOf("name" to name, "workspaceId" to workspaceId),
                MAPPER,
            ).singleOrNull()

    /**
     * Every live pipeline in the workspace, newest first; optionally narrowed to one owner (§14 `GET /pipelines`).
     *
     * #556: with a [lifecycle] the bucket's membership REPLACES the liveness predicate
     * ([InventorySource.membership]), over RELEASED versions only when [releasedOnly] (a narrowed
     * lens) — the rows are then exactly the objects the inventory counts in that bucket.
     */
    fun findAll(
        workspaceId: UUID,
        ownerId: UUID? = null,
        limit: Int? = null,
        offset: Int = 0,
        lifecycle: LifecycleBucket? = null,
        releasedOnly: Boolean = false,
    ): List<PipelineRecord> {
        val ownerFilter = if (ownerId == null) "" else " AND owner_id = :ownerId"
        val limitClause = if (limit != null) " LIMIT :limit OFFSET :offset" else ""
        val params = mutableMapOf<String, Any?>("workspaceId" to workspaceId)
        if (ownerId != null) params["ownerId"] = ownerId
        if (limit != null) {
            params["limit"] = limit
            params["offset"] = offset
        }
        return jdbc.query(
            "$SELECT_COLUMNS WHERE ${liveness(lifecycle, releasedOnly)} AND workspace_id = :workspaceId$ownerFilter" +
                " ORDER BY created_at DESC$limitClause",
            params,
            MAPPER,
        )
    }

    /** Live pipelines in the workspace whose current body references [datasourceName] in any node; newest first. */
    fun findAllByDatasource(
        workspaceId: UUID,
        datasourceName: String,
        ownerId: UUID? = null,
        limit: Int? = null,
        offset: Int = 0,
    ): List<PipelineRecord> {
        val ownerFilter = if (ownerId == null) "" else " AND p.owner_id = :ownerId"
        val limitClause = if (limit == null) "" else " LIMIT :limit OFFSET :offset"
        val params = mutableMapOf<String, Any?>()
        params["datasourceName"] = datasourceName
        params["workspaceId"] = workspaceId
        if (ownerId != null) params["ownerId"] = ownerId
        if (limit != null) {
            params["limit"] = limit
            params["offset"] = offset
        }
        return jdbc.query(
            """
            SELECT p.*
              FROM pipelines p
              JOIN pipeline_versions v ON v.pipeline_id = p.id AND v.version = p.current_version
             WHERE $ENTITY_LIVE_P AND p.workspace_id = :workspaceId$ownerFilter
               AND (v.body_json @> jsonb_build_object('nodes', jsonb_build_array(jsonb_build_object('source', :datasourceName)))
                    OR v.body_json @> jsonb_build_object('nodes', jsonb_build_array(jsonb_build_object('output', jsonb_build_object('datasource', :datasourceName)))))
             ORDER BY p.created_at DESC
             $limitClause
            """.trimIndent(),
            params,
            MAPPER,
        )
    }

    /**
     * **Is it safe to remove datasource [datasourceName]?** (061/T79 — the datasource half of
     * the two-scan split 040 made for templates.)
     *
     * Scans **every version, ever** — DRAFT, RELEASED and DISCARDED alike — of every live
     * pipeline in the workspace, and returns one [DatasourceRef] per node whose `source` or
     * whose `output.datasource` names it. This is what the `datasource.in_use` delete guard
     * must read.
     *
     * [findAllByDatasource] answers the OTHER question — "which pipelines am I looking at
     * right now?" — and joins `current_version` only, which is correct for a listing and
     * wrong for a delete: a pipeline released at v1 pinning `X` and re-released at v2 without
     * it is invisible to that join, so the delete succeeded and v1's next execution failed at
     * connect. That defect was reported as a 040 finding (see [findAnyVersionTemplatePins]'s
     * KDoc, which names it) and is closed here. Two scans, two questions — never one.
     *
     * Soft-deleted pipelines are excluded, the same predicate and the same reason as both
     * neighbours: they can no longer be executed, so their references are inert.
     */
    fun findAnyVersionDatasourceRefs(
        workspaceId: UUID,
        datasourceName: String,
    ): List<DatasourceRef> =
        exhaust(workspaceId, datasourceName, null, InverseScope.ANY, inverse::datasourceRefs)
            .let(PipelinePinRows::datasourceRefs)

    /**
     * **One level** of the pipeline tree under [prefix] — its direct sub-folders and its
     * direct pipeline children, never a subtree (067; template-hierarchy-design §8, §9.2).
     *
     * The public entry point stays here, on the repository every caller already holds; the
     * three SQL statements it composes live in [PipelineTreeQueries], which owns them
     * together because they share one predicate and must never disagree. That split is
     * deliberate and is NOT the one this class's KDoc argues against: the version-lifecycle
     * statements are inseparable because they carry write invariants between them, while the
     * tree read is three read-only queries over `pipelines` that participate in no invariant
     * outside themselves.
     */
    fun listFolder(
        workspaceId: UUID,
        prefix: String? = null,
        offset: Int = 0,
        limit: Int = PipelineFolderLevel.DEFAULT_PAGE_LIMIT,
        folderLimit: Int = PipelineFolderLevel.MAX_PAGE_LIMIT,
    ): PipelineFolderLevel = tree.level(workspaceId, prefix, offset, limit, folderLimit)

    /** Count of live pipelines in the workspace — or, #556, of the [lifecycle] bucket's members ([findAll]'s rule). */
    fun countAll(
        workspaceId: UUID,
        lifecycle: LifecycleBucket? = null,
        releasedOnly: Boolean = false,
    ): Int =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM pipelines WHERE ${liveness(lifecycle, releasedOnly)} AND workspace_id = :workspaceId",
                mapOf("workspaceId" to workspaceId),
                Int::class.java,
            ),
        )

    /** The catalog's row predicate: liveness, or a lifecycle bucket's membership in its place (#556). */
    private fun liveness(
        lifecycle: LifecycleBucket?,
        releasedOnly: Boolean,
    ): String =
        lifecycle?.let { InventorySource.membership(NavigationFamily.PIPELINES, "pipelines", it, releasedOnly) }
            ?: ENTITY_LIVE

    /** Body and its database-computed hash from ONE statement, bound to the exact draft version. */
    data class DraftBodySnapshot(
        val bodyJson: String,
        val bodyHash: String,
    )

    /** Reads the bytes checked at release and their hash together; no separate metadata/body race. */
    fun findDraftBodySnapshot(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
    ): DraftBodySnapshot? =
        jdbc
            .query(
                """
                SELECT v.body_json::TEXT AS body_json, v.body_hash
                  FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE p.workspace_id = :workspaceId AND p.id = :pipelineId
                   AND v.version = :version AND v.status = 'DRAFT'
                """.trimIndent(),
                mapOf("workspaceId" to workspaceId, "pipelineId" to pipelineId, "version" to version),
            ) { rs, _ -> DraftBodySnapshot(rs.getString("body_json"), rs.getString("body_hash")) }
            .singleOrNull()

    /**
     * The stored body JSON of one version, or null when that version does not exist or the
     * pipeline lives in another workspace.
     *
     * Read as `body_json::TEXT` and deserialized by Jackson (metadata-db §6.2): binding a
     * `JsonNode` or a `PGobject` directly would move serialization into the driver and make
     * the code Postgres-specific for no gain.
     */
    fun findVersionBody(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
    ): String? =
        jdbc
            .query(
                """
                SELECT v.body_json::TEXT AS body_json
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE v.pipeline_id = :pipelineId AND v.version = :version AND p.workspace_id = :workspaceId
                """.trimIndent(),
                mapOf("pipelineId" to pipelineId, "version" to version, "workspaceId" to workspaceId),
            ) { rs, _ -> rs.getString("body_json") }
            .singleOrNull()

    /**
     * #873 R1 — the stored bodies of the DRAFT and RELEASED versions [keys] (pipeline name, version number) name in
     * [workspaceId], in ONE parameterized statement whatever the number of keys; no statement for no key. A key naming a
     * version that does not exist, is DISCARDED, or belongs to a pipeline of another workspace is absent from the
     * result — one outcome, never distinguished. Rows come back in no particular order; a caller keys them by
     * `(name, version)`. Read-only; the caller bounds the batch size and the statement's time (the dependency-graph
     * reads do so through their bounded batch read), as for every other bulk graph read.
     */
    fun findLiveVersionBodiesByName(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
    ): List<PipelineVersionBody> {
        if (keys.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT p.name, v.version, v.body_json::TEXT AS body_json
              FROM pipeline_versions v
              JOIN pipelines p ON p.id = v.pipeline_id
             WHERE p.workspace_id = :workspaceId AND v.status IN ('DRAFT', 'RELEASED') AND (p.name, v.version) IN (:keys)
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "keys" to keys.map { (name, version) -> arrayOf<Any>(name, version) }),
        ) { rs, _ -> PipelineVersionBody(rs.getString("name"), rs.getInt("version"), rs.getString("body_json")) }
    }

    /**
     * #887 — the versions of ANY status [keys] (pipeline name, version number) name in [workspaceId], in ONE parameterized
     * statement whatever the number of keys; no statement for no key. Per key, the row is what [findByNameAnyStatus],
     * [findVersionDetail] and [findVersionBody] answer one by one — their predicates' conjunction: the pipeline by name in
     * the workspace whatever its derived entity status, the version by number under it whatever its status — and a
     * DISCARDED version's body is not read (NULL in SQL). A key naming an absent pipeline, an absent version, or a
     * pipeline of another workspace is absent from the result — one outcome, never distinguished. Rows come back in no
     * particular order, and one call may name several versions of one pipeline: a caller keys them by `(name, version)`.
     * Read-only; the caller bounds the batch size and the statement's time (the dependency-graph reads do so through their
     * bounded batch read).
     */
    fun findVersionNodesByName(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<PipelineVersionNode> {
        if (keys.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT p.id AS pipeline_id, p.name, v.version, p.current_version, v.status, v.body_hash,
                   CASE WHEN v.status = 'DISCARDED' THEN NULL ELSE v.body_json::TEXT END AS body_json
              FROM pipeline_versions v
              JOIN pipelines p ON p.id = v.pipeline_id
             WHERE p.workspace_id = :workspaceId AND (p.name, v.version) IN (:keys)
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "keys" to countedKeyArrays(keys, progress)),
        ) { rs, _ ->
            // #523 r12: one unit per row; the body's column read finishes as a unit, between two clock reads.
            progress.unit()
            val pipelineId = rs.getObject("pipeline_id", UUID::class.java)
            val name = rs.getString("name")
            val version = rs.getInt("version")
            val currentVersion = rs.getInt("current_version").takeUnless { rs.wasNull() }
            val status = PipelineVersionStatus.fromWire(rs.getString("status"))
            val bodyHash = rs.getString("body_hash")
            progress.check()
            val bodyJson = rs.getString("body_json")
            progress.check()
            PipelineVersionNode(pipelineId, name, version, currentVersion, status, bodyHash, bodyJson)
        }
    }

    /** The execute path reads body, lifecycle, hash and derived write metadata in one database snapshot. */
    fun findExecutionSnapshot(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
    ): PipelineExecutionSnapshot? =
        jdbc
            .query(
                "SELECT v.body_json::text AS body_json, v.body_hash, v.status, v.writes_managed_lake " +
                    "FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id " +
                    "WHERE p.workspace_id = :workspaceId AND v.pipeline_id = :pipelineId AND v.version = :version",
                mapOf("workspaceId" to workspaceId, "pipelineId" to pipelineId, "version" to version),
            ) { rs, _ ->
                PipelineExecutionSnapshot(
                    rs.getString("body_json"),
                    rs.getString("body_hash"),
                    PipelineVersionStatus.fromWire(rs.getString("status")),
                    rs.getBoolean("writes_managed_lake"),
                )
            }.singleOrNull()

    /**
     * Records a derived cache in the caller's save/import transaction, after its body write.
     * Hash comparison prevents stamping a different body. This metadata is outside body_hash;
     * execution rechecks mutable child references instead of trusting an older parent cache.
     */
    fun recordManagedLakeWrites(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        bodyJson: String,
        writesManagedLake: Boolean,
    ): Int =
        jdbc.update(
            "UPDATE pipeline_versions v SET writes_managed_lake = :writes FROM pipelines p " +
                "WHERE p.id = v.pipeline_id AND p.workspace_id = :workspaceId AND v.pipeline_id = :pipelineId " +
                "AND v.version = :version AND v.body_hash = $BODY_HASH_EXPR",
            mapOf(
                "workspaceId" to workspaceId,
                "pipelineId" to pipelineId,
                "version" to version,
                "bodyJson" to bodyJson,
                "writes" to writesManagedLake,
            ),
        )

    /**
     * The body of the pipeline's current RELEASED version, or null when the pipeline is unknown
     * **or has never been released** (D55: creation lands a DRAFT, so `current_version` is null
     * until a human releases). An authoring read wants [PipelineService.findWorking] instead.
     */
    fun findLatestBody(
        workspaceId: UUID,
        pipelineId: UUID,
    ): String? =
        findById(workspaceId, pipelineId)?.currentVersion?.let { version ->
            findVersionBody(workspaceId, pipelineId, version)
        }

    /** Version metadata, newest first — `GET /pipelines/{id}/versions` (§14; lifecycle fields since V6). */
    fun listVersions(
        workspaceId: UUID,
        pipelineId: UUID,
    ): List<PipelineVersionRecord> =
        jdbc.query(
            """
            SELECT v.pipeline_id, v.version, v.status, v.body_hash, v.created_at, v.created_by, v.released_at,
                   v.created_via, v.updated_via
              FROM pipeline_versions v
              JOIN pipelines p ON p.id = v.pipeline_id
             WHERE v.pipeline_id = :pipelineId AND p.workspace_id = :workspaceId
             ORDER BY v.version DESC
            """.trimIndent(),
            mapOf("pipelineId" to pipelineId, "workspaceId" to workspaceId),
        ) { rs, _ ->
            PipelineVersionRecord(
                pipelineId = rs.getObject("pipeline_id", UUID::class.java),
                version = rs.getInt("version"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
                bodyHash = rs.getString("body_hash"),
                createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                createdBy = rs.getObject("created_by", UUID::class.java),
                releasedAt = rs.getObject("released_at", OffsetDateTime::class.java)?.toInstant(),
                createdVia = rs.getString("created_via"),
                updatedVia = rs.getString("updated_via"),
            )
        }

    // ---------------------------------------------------------------------------------------------
    // Lifecycle reads (versioning §4/§7)
    // ---------------------------------------------------------------------------------------------

    /** One version's lifecycle detail, or null when it does not exist or lives in another workspace. */
    fun findVersionDetail(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
    ): PipelineVersionDetail? =
        jdbc
            .query(
                DETAIL_WHERE + " AND v.pipeline_id = :pipelineId AND v.version = :version",
                mapOf("pipelineId" to pipelineId, "version" to version, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** The version `pipelines.current_version` names — by invariant the latest RELEASED version. */
    fun findCurrentVersionDetail(
        workspaceId: UUID,
        pipelineId: UUID,
    ): PipelineVersionDetail? =
        jdbc
            .query(
                DETAIL_WHERE + " AND v.pipeline_id = :pipelineId AND v.version = p.current_version",
                mapOf("pipelineId" to pipelineId, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).singleOrNull()

    /**
     * Every live pipeline of the workspace that HAS a current version, with that version's
     * number, hash and STATUS — versioning §10.2's whole input in ONE join, ordered by name.
     *
     * 178: the promoter lens evaluates §10.2 on every read a lensed principal makes, so the
     * per-pipeline [findCurrentVersionDetail] loop `PromotionService.plan` used to run (N + 1
     * queries per screen) became a cost paid per request. This is the same predicate — a
     * pipeline with a NULL pointer is absent — as one statement. No status filter HERE
     * (#563): D60 lets a development-posture pointer name the DRAFT, and the row's status
     * travels so the consumer (the promoter lens) applies the RELEASED rule itself.
     */
    fun findCurrentVersions(workspaceId: UUID): List<CurrentPipelineVersion> =
        jdbc.query(
            """
            SELECT p.id, p.name, p.display_name, v.version, v.body_hash, v.status
              FROM pipelines p
              JOIN pipeline_versions v ON v.pipeline_id = p.id AND v.version = p.current_version
             WHERE p.workspace_id = :workspaceId AND $ENTITY_LIVE_P
             ORDER BY p.name
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId),
        ) { rs, _ ->
            CurrentPipelineVersion(
                id = rs.getObject("id", UUID::class.java),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                version = rs.getInt("version"),
                bodyHash = rs.getString("body_hash"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
            )
        }

    /**
     * #523 (promotion-tree-walk R10, §A) — the stored-release read: one row per pipeline with at least one RELEASED version
     * (identity, name, display name, the highest RELEASED number and hash, the pointer word), ONE statement whatever the
     * number of objects. On a target it fills the inventory's `stored_releases`; on a source it is the source projection.
     */
    fun findStoredReleases(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> =
        StoredReleaseSql.rows(
            jdbc.query(STORED_RELEASES.grouped, mapOf("workspaceId" to workspaceId)) { rs, _ -> StoredReleaseSql.row(rs, progress) },
            progress,
        )

    /** #523 — the RELEASED numbers of one pipeline, ascending, each with its stored hash and the name it bears (§B). */
    fun findReleasedVersions(
        workspaceId: UUID,
        id: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> =
        jdbc.query(
            STORED_RELEASES.releasesOfOne,
            mapOf("workspaceId" to workspaceId, "id" to id),
        ) { rs, _ -> StoredReleaseSql.release(rs, progress) }

    /** The pipeline's DRAFT, or null when none exists — the draft pointer of §7's read shape. */
    fun findDraftDetail(
        workspaceId: UUID,
        pipelineId: UUID,
    ): PipelineVersionDetail? =
        jdbc
            .query(
                DETAIL_WHERE + " AND v.pipeline_id = :pipelineId AND v.status = 'DRAFT'",
                mapOf("pipelineId" to pipelineId, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** The DRAFT detail of each of [pipelineIds] that has one — the list screens' pending-release badge (§7). */
    fun findDrafts(
        workspaceId: UUID,
        pipelineIds: Collection<UUID>,
    ): Map<UUID, PipelineVersionDetail> {
        if (pipelineIds.isEmpty()) return emptyMap()
        return jdbc
            .query(
                DETAIL_WHERE +
                    " AND v.status = 'DRAFT' AND v.pipeline_id IN (:pipelineIds)",
                mapOf("pipelineIds" to pipelineIds, "workspaceId" to workspaceId),
                DETAIL_MAPPER,
            ).associateBy { it.pipelineId }
    }

    /**
     * Every pipeline name holding a DRAFT, across ALL workspaces (soft-deleted parents
     * included — a draft under a deleted pipeline still blocks a same-number promotion
     * import, §9.2). The authoring-disabled boot check's evidence (versioning §5.5).
     */
    fun findAllDraftPipelineNames(): List<String> =
        jdbc
            .query(
                """
                SELECT p.name
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE v.status = 'DRAFT'
                 ORDER BY p.name
                """.trimIndent(),
                emptyMap<String, Any>(),
            ) { rs, _ -> rs.getString("name") }

    /**
     * `released_at` for each `(pipelineId, version)` pair — §8's draft-run derivation, read
     * for the execution history's informational draft markers. Null values are kept: a
     * version with no `released_at` (still DRAFT, or DISCARDED) makes every execution of it
     * a draft run.
     */
    fun releasedAtFor(
        workspaceId: UUID,
        versions: Collection<Pair<UUID, Int>>,
    ): Map<Pair<UUID, Int>, Instant?> {
        if (versions.isEmpty()) return emptyMap()
        val params = mutableMapOf<String, Any>("workspaceId" to workspaceId)
        val disjunction =
            versions
                .mapIndexed { index, (pipelineId, version) ->
                    params["p$index"] = pipelineId
                    params["v$index"] = version
                    "(v.pipeline_id = :p$index AND v.version = :v$index)"
                }.joinToString(" OR ")
        return jdbc
            .query(
                """
                SELECT v.pipeline_id, v.version, v.released_at
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE p.workspace_id = :workspaceId AND ($disjunction)
                """.trimIndent(),
                params,
            ) { rs, _ ->
                rs.getObject("pipeline_id", UUID::class.java) to rs.getInt("version") to
                    rs.getObject("released_at", OffsetDateTime::class.java)?.toInstant()
            }.toMap()
    }

    /** §3.5's draft-write-time name check: is [name] taken by a DIFFERENT pipeline in the workspace? */
    fun nameTakenByAnother(
        workspaceId: UUID,
        name: String,
        excludePipelineId: UUID,
    ): Boolean =
        jdbc.queryForObject(
            """
            SELECT EXISTS(
                SELECT 1 FROM pipelines
                 WHERE name = :name AND workspace_id = :workspaceId AND id <> :excludePipelineId
            )
            """.trimIndent(),
            mapOf("name" to name, "workspaceId" to workspaceId, "excludePipelineId" to excludePipelineId),
            Boolean::class.java,
        ) == true

    // ---------------------------------------------------------------------------------------------
    // The template reverse scan (040) — two questions, two scans; they are NOT one query
    // ---------------------------------------------------------------------------------------------

    /**
     * **Who is using `templateId@version` right now?** (040 D1, question 1.)
     *
     * Scans each live pipeline's **working version** — the DRAFT when one exists, else
     * `current_version` (versioning §7, 039's rule) — and returns one [TemplatePin] per node
     * pinning exactly that template version. This is the scan behind the used-by listing, the
     * "who do I notify" answer and the upgrade-available signal: it must see a draft that just
     * adopted the pin, which a released-only scan would silently miss.
     *
     * Soft-deleted pipelines are excluded: they can no longer be edited or executed, so their
     * pins are inert (the same predicate [findAllByDatasource] uses, for the same reason).
     */
    fun findWorkingVersionTemplatePins(
        workspaceId: UUID,
        templateId: String,
        version: Int,
    ): List<TemplatePin> =
        exhaust(workspaceId, templateId, version, InverseScope.WORKING, inverse::templatePins)
            .map(PipelinePinRows::templatePin)
            .sortedWith(PipelinePinRows.BY_NAME_THEN_NODE)

    /**
     * **Is it safe to remove `templateId` (any version of it)?** (040 D1, question 2.)
     *
     * Scans **every version, ever** — DRAFT, RELEASED and DISCARDED alike — of every live
     * pipeline, and returns one [TemplatePin] per node pinning ANY version of the template
     * (each row's `pinnedVersion` says which). Pipeline versions are immutable and executable
     * (an explicit-version execution reads any stored body), so a reference from a historical
     * version is a real reference; conflating this with the working-version scan is how a
     * delete guard under-reports and lets a still-pinned version be removed.
     *
     * Deliberately NOT the [findAllByDatasource] shape: that scan joins `current_version`
     * only, so a reference living solely in a historical version is invisible to it — which
     * was a live defect in the datasource delete path, reported as a 040 finding and out of
     * that round's fence. It is closed by [findAnyVersionDatasourceRefs] (061/T79), the
     * datasource sibling of this method. Do not copy that join into a delete guard.
     */
    fun findAnyVersionTemplatePins(
        workspaceId: UUID,
        templateId: String,
    ): List<TemplatePin> =
        exhaust(workspaceId, templateId, null, InverseScope.ANY, inverse::templatePins)
            .map(PipelinePinRows::templatePin)
            .sortedWith(PipelinePinRows.BY_NAME_NEWEST_THEN_NODE)

    /**
     * Distinct live pipelines pinning each version of [templateId], counted over the
     * **working version** — the template screen's per-version in-use count (040 D6).
     *
     * The unit is the PIPELINE, not the node: two nodes of one pipeline pinning the same
     * version is one pipeline using it, which is the number a template author acts on. A
     * version no working version pins is simply absent from the map (renders as zero).
     */
    fun countWorkingTemplatePinsByPinnedVersion(
        workspaceId: UUID,
        templateId: String,
    ): Map<Int, Int> =
        exhaust(workspaceId, templateId, null, InverseScope.WORKING, inverse::templatePins)
            .let(PipelinePinRows::countByPinnedVersion)

    /**
     * The content hash of a candidate body, computed by the SAME database expression every
     * write and the V6 backfill use — what §9.2's import hash-recompute guard reads. Never
     * recomputed in Kotlin: a second implementation of the canonical form is where the
     * writer's and the reader's hashes would silently diverge.
     */
    fun computeBodyHash(bodyJson: String): String =
        checkNotNull(
            jdbc.queryForObject(
                "SELECT $BODY_HASH_EXPR",
                mapOf("bodyJson" to bodyJson),
                String::class.java,
            ),
        )

    // ---------------------------------------------------------------------------------------------
    // Writes
    // ---------------------------------------------------------------------------------------------

    /**
     * Inserts the pipeline and its version 1 — RELEASED on creation (§3.2) — returning the
     * row the database actually stored.
     *
     * The final `SELECT` reads back server-generated `created_at` / `updated_at` rather than
     * asserting what they should be — a hand-built return value is how a default, trigger or
     * CHECK becomes invisible to the caller (metadata-db §6.1's "why this shape").
     */
    fun create(
        workspaceId: UUID,
        pipeline: NewPipeline,
        bodyJson: String,
        createdBy: UUID,
        lifecycle: CreateLifecycle,
        via: WriteSurface,
    ): PipelineRecord =
        mappingDuplicateName(pipeline.name) {
            jdbc
                .query(
                    if (lifecycle == CreateLifecycle.DRAFT) INSERT_PIPELINE_DRAFT_SQL else INSERT_PIPELINE_SQL,
                    mapOf(
                        "id" to pipeline.id,
                        "name" to pipeline.name,
                        "displayName" to pipeline.displayName,
                        "description" to pipeline.description,
                        "ownerId" to pipeline.ownerId,
                        "workspaceId" to workspaceId,
                        "bodyJson" to bodyJson,
                        "createdBy" to createdBy,
                        // Referenced by the DRAFT arm only; the RELEASED arm leaves the columns
                        // at their default (versioning §3.7 — imports are not a keyed surface).
                        "via" to via.wire,
                    ),
                    MAPPER,
                ).single()
        }

    /**
     * Draft create — the copy-on-write first write after a release (versioning §5.1).
     *
     * The guard CTE requires the caller's [expectedHash] to equal the current RELEASED
     * version's stored hash; the `NOT EXISTS` and the partial unique index keep the insert
     * single even under a concurrent first-write. Returns null when the guard found nothing
     * (stale base, no released version, unknown pipeline) — the caller re-reads to build the
     * 409. A loser of the index race gets `pipeline.version.conflict` carrying the WINNER's
     * draft hash, thrown here because the constraint violation already names the outcome.
     *
     * ## A no-op write returns the RELEASED state, not a draft (versioning §5.1)
     *
     * The draft insert is suppressed when the incoming body's hash **equals** the released
     * body's — the comparison is hash-to-hash, IN the statement, by the same
     * [BODY_HASH_EXPR] the INSERT would store. A returned detail with
     * `status = RELEASED` is therefore the no-op signal: nothing was written, no version
     * number was consumed, and the row returned is the current released version — the
     * caller shows it as the current state rather than inferring the no-op from an absence.
     * Only a body that genuinely differs opens a draft, which is what makes draft-existence
     * a truthful "unreleased changes exist" signal (versioning §7).
     */
    fun createDraft(
        workspaceId: UUID,
        pipelineId: UUID,
        bodyJson: String,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): PipelineVersionDetail? =
        mappingDraftRace(pipelineId) {
            jdbc
                .query(
                    CREATE_DRAFT_SQL,
                    mapOf(
                        "pipelineId" to pipelineId,
                        "workspaceId" to workspaceId,
                        "bodyJson" to bodyJson,
                        "expectedHash" to expectedHash,
                        "actor" to actor,
                        "via" to via.wire,
                    ),
                    DETAIL_MAPPER,
                ).singleOrNull()
        }

    /**
     * Draft write — in-place overwrite of the DRAFT (versioning §5.2). There is no third
     * write branch: a PUT never appends a released version and never touches a RELEASED or
     * DISCARDED row.
     *
     * A draft edited back to content identical to its RELEASED parent is **left alone** —
     * this method writes it in place (same content, restamped) and nothing auto-discards
     * it. Silently deleting a draft row, its version number and its `updated_by` history
     * because someone reverted would be surprising; discard stays explicit (§5.4). Do not
     * "fix" this.
     *
     * Returns null when no DRAFT matched the [expectedHash] — stale base or no draft; the
     * caller re-reads and maps the 409 (or takes the create branch when no draft exists).
     */
    fun writeDraft(
        workspaceId: UUID,
        pipelineId: UUID,
        bodyJson: String,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): PipelineVersionDetail? =
        jdbc
            .query(
                WRITE_DRAFT_SQL,
                mapOf(
                    "pipelineId" to pipelineId,
                    "workspaceId" to workspaceId,
                    "bodyJson" to bodyJson,
                    "expectedHash" to expectedHash,
                    "actor" to actor,
                    "via" to via.wire,
                ),
                DETAIL_MAPPER,
            ).singleOrNull()

    /** The pipeline record and released detail [releaseDraft] produced. */
    data class Released(
        val record: PipelineRecord,
        val version: PipelineVersionDetail,
    )

    /**
     * Release — one statement, three effects (versioning §5.3): the DRAFT flips to RELEASED
     * with a database-generated `released_at` (§8's precondition: at most one of the two
     * timestamps in the draft-run comparison may span a clock), `pipelines.current_version`
     * moves to it, and the index row's metadata (name/display_name/description) adopts the
     * released body's values — §3.5: metadata rides the release.
     *
     * Returns null when no DRAFT matched [expectedHash]. The `pipelines` name constraint
     * stays the authority on uniqueness and maps to `pipeline.validation.duplicate_name` —
     * the draft-write-time check (§3.5) is the courtesy, this is the backstop.
     */
    fun releaseDraft(
        workspaceId: UUID,
        pipelineId: UUID,
        name: String,
        displayName: String,
        description: String,
        expectedHash: String,
        actor: UUID,
        expectedVersion: Int? = null,
    ): Released? =
        mappingDuplicateName(name) {
            jdbc
                .query(
                    RELEASE_DRAFT_SQL,
                    mapOf(
                        "pipelineId" to pipelineId,
                        "workspaceId" to workspaceId,
                        "name" to name,
                        "displayName" to displayName,
                        "description" to description,
                        "expectedHash" to expectedHash,
                        "expectedVersion" to expectedVersion,
                        "actor" to actor,
                    ),
                    RELEASE_MAPPER,
                ).singleOrNull()
        }

    /**
     * Purge the draft (versioning §5.4, 101): the version row is hard-deleted **together
     * with its executions** — development runs of a thing that never shipped are not
     * history, and the executions FK must never force a tombstone. When the draft was the
     * sole version the entity row goes too (§3.2's entity purge); when the draft had become
     * `current_version` (the development fallback of §3.4) the pointer recomputes.
     *
     * [expectedHash] is the §4.2 precondition; null targets the draft by number without a
     * hash (the 101 admin verb, which names an explicit version and needs no two-writer
     * protocol). Returns null when no DRAFT matched — the caller re-reads and classifies.
     *
     * Multi-statement by necessity (executions, version, maybe entity, maybe pointer) —
     * the SERVICE wraps this in one transaction; each statement is guarded so a lost race
     * leaves everything untouched.
     */
    fun purgeDraft(
        workspaceId: UUID,
        pipelineId: UUID,
        expectedHash: String?,
        draftEligible: Boolean,
    ): PurgeOutcome? {
        val hashGuard = if (expectedHash == null) "" else " AND v.body_hash = :expectedHash"
        val params =
            mutableMapOf<String, Any?>(
                "pipelineId" to pipelineId,
                "workspaceId" to workspaceId,
                "draftEligible" to draftEligible,
            )
        if (expectedHash != null) params["expectedHash"] = expectedHash

        // The draft's executions go WITH it (§5.4) — BEFORE the version row: the composite
        // FK references the version, so deleting the row first would violate it. Redis
        // result keys are not deleted; they expire on their own TTL, and an expired key is
        // not a reference.
        // jdbc.update, not queryForObject: a DELETE without RETURNING yields an update count,
        // not a result set — and the count IS the audit detail.
        val executionsDeleted =
            jdbc.update(
                "DELETE FROM pipeline_executions WHERE pipeline_id = :pipelineId AND pipeline_version IN" +
                    " (SELECT v.version FROM pipeline_versions v" +
                    "  WHERE v.pipeline_id = :pipelineId AND v.status = 'DRAFT'$hashGuard)",
                params,
            )

        val purged =
            jdbc
                .query(
                    // The target must be a DRAFT of this workspace's pipeline; RETURNING names it.
                    "DELETE FROM pipeline_versions v" +
                        " USING pipelines p" +
                        " WHERE v.pipeline_id = :pipelineId AND v.status = 'DRAFT'$hashGuard" +
                        " AND p.id = v.pipeline_id AND p.workspace_id = :workspaceId" +
                        " RETURNING v.version",
                    params,
                ) { rs, _ -> rs.getInt("version") }
                .singleOrNull() ?: return null

        val remaining =
            checkNotNull(
                jdbc.queryForObject(
                    "SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = :pipelineId",
                    mapOf("pipelineId" to pipelineId),
                    Int::class.java,
                ),
            )
        if (remaining == 0) {
            // Sole version ⇒ entity purge (§3.2): the entity row goes, versions cascade.
            jdbc.update(
                "DELETE FROM pipelines WHERE id = :id AND workspace_id = :workspaceId",
                mapOf("id" to pipelineId, "workspaceId" to workspaceId),
            )
            return PurgeOutcome.EntityPurged(executionsDeleted)
        }

        // Pointer fallback (§3.4): only moves if the purged draft WAS the pointer.
        jdbc.update(
            POINTER_FALLBACK_SQL,
            params + ("version" to purged),
        )
        val record = findById(workspaceId, pipelineId) ?: return PurgeOutcome.EntityPurged(executionsDeleted)
        return PurgeOutcome.VersionPurged(executionsDeleted, record)
    }

    /**
     * Discard a RELEASED version (§3.1): status flips to DISCARDED with the discard stamps,
     * and the pointer recomputes ONLY when this version was the pointer (D60). The pin
     * guard rides the statement (graph rule 1): a LIVE parent version pinning
     * `pipeline.name@version` refuses the flip by returning zero rows — no read-then-act
     * window. Returns null when the target was not RELEASED (or is pinned); the caller
     * re-reads and classifies. On success returns the bumped record beside the flipped
     * version's detail ([DISCARD_MAPPER]).
     */
    fun discardVersion(
        workspaceId: UUID,
        pipelineId: UUID,
        pipelineName: String,
        version: Int,
        actor: UUID,
        draftEligible: Boolean,
    ): Pair<PipelineRecord, PipelineVersionDetail>? =
        jdbc
            .query(
                DISCARD_VERSION_SQL,
                mapOf(
                    "pipelineId" to pipelineId,
                    "workspaceId" to workspaceId,
                    "pipelineName" to pipelineName,
                    "version" to version,
                    "actor" to actor,
                    "draftEligible" to draftEligible,
                ),
                DISCARD_MAPPER,
            ).singleOrNull()

    /**
     * Restore a DISCARDED version (§3.1): status returns to RELEASED, the discard stamps
     * clear, and `released_at`/`released_by` are UNTOUCHED — a restored version keeps the
     * stamps of its one true release, which §8's draft-run derivation depends on. The
     * pointer moves only above-current-or-NULL (D60) — `GREATEST(COALESCE(cur, 0), x)` is
     * exactly that rule. Returns null when the target was not DISCARDED.
     *
     * The row answers the pointer pair (#379): `current_version_before` is read by the
     * `prev` CTE on the statement's own snapshot — every CTE of one statement sees the
     * tables as of statement start, so it cannot observe `bumped`'s write — and the after
     * is the bumped record's `current_version`. Statement-snapshot before semantics, the
     * artifact-family exemplar's shape; never a separate re-read.
     *
     * Deliberately NO entity-live predicate: restoring the first version of a DISCARDED
     * entity is the one way back (§3.5's `{X,X}` rows).
     */
    fun restoreVersion(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        draftEligible: Boolean,
    ): PipelineRestoreResult? =
        jdbc
            .query(
                RESTORE_VERSION_SQL,
                mapOf(
                    "pipelineId" to pipelineId,
                    "workspaceId" to workspaceId,
                    "version" to version,
                    "draftEligible" to draftEligible,
                ),
            ) { rs, _ ->
                PipelineRestoreResult(
                    record = requireNotNull(MAPPER.mapRow(rs, 0)),
                    currentVersionBefore = rs.getInt("current_version_before").takeUnless { rs.wasNull() },
                )
            }.singleOrNull()

    /**
     * Manual switch (§3.4, D60): `current = v` where v must be a LIVE, posture-eligible
     * version — the eligibility rides the statement's own EXISTS. Returns null when v is
     * not eligible (or absent); the caller re-reads to tell `not_eligible` from 404.
     */
    fun switchCurrent(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        draftEligible: Boolean,
    ): PipelineRecord? =
        jdbc
            .query(
                SWITCH_CURRENT_SQL,
                mapOf(
                    "pipelineId" to pipelineId,
                    "workspaceId" to workspaceId,
                    "version" to version,
                    "draftEligible" to draftEligible,
                ),
                MAPPER,
            ).singleOrNull()

    /**
     * The entity purge (§3.2): deletes the pipeline row; `pipeline_versions` cascade
     * (V1's `ON DELETE CASCADE`), so the caller must have already deleted the executions
     * of every version this entity holds (an only-draft entity has exactly one version's
     * worth — [purgeDraft] does both). True when the row went.
     */
    fun deletePipelineRow(
        workspaceId: UUID,
        pipelineId: UUID,
    ): Boolean =
        jdbc.update(
            "DELETE FROM pipelines WHERE id = :id AND workspace_id = :workspaceId",
            mapOf("id" to pipelineId, "workspaceId" to workspaceId),
        ) > 0

    /**
     * #877 §B.1 — ONE page of the stored template pins (`nodes[i].template`) of this workspace's pipeline versions the
     * [InverseRequest.scope] selects, at [InverseRequest.targetVersion] or entity-wide, after the cursor: at most
     * `limit + 1` rows, ONE statement, in the inverse total order. The template family's provider arm and every
     * template-pin scan of this repository read it.
     */
    fun findTemplatePinOccurrences(request: InverseRequest): List<InverseRow> = inverse.templatePins(request)

    /** #877 §B.1 — ONE page of the stored child-pipeline pins (`nodes[i].pipeline`); see [findTemplatePinOccurrences]. */
    fun findChildPinOccurrences(request: InverseRequest): List<InverseRow> = inverse.childPins(request)

    /**
     * #877 §B.1 — ONE page of the stored datasource references (`nodes[i].source`, `nodes[i].output.datasource`) by
     * datasource NAME (an entity-wide request only); see [findTemplatePinOccurrences].
     */
    fun findDatasourceOccurrences(request: InverseRequest): List<InverseRow> = inverse.datasourceRefs(request)

    private fun exhaust(
        workspaceId: UUID,
        key: String,
        version: Int?,
        scope: InverseScope,
        read: (InverseRequest) -> List<InverseRow>,
    ): List<InverseRow> =
        InverseSql.exhaust(InverseSql.EXHAUST_PAGE) { after ->
            read(InverseRequest(workspaceId, key, version, scope, after, InverseSql.EXHAUST_PAGE))
        }

    /**
     * LIVE parent versions pinning `pipelineName@version` — graph rule 1's evidence (the
     * `pipeline.version.pinned` refusal names them). A parent version is LIVE when its own
     * status is DRAFT or RELEASED; a DISCARDED parent version's pin is inert and does not
     * block (it can be restored later, and restoring does not move the pin).
     */
    fun findLiveParentsPinningVersion(
        workspaceId: UUID,
        pipelineName: String,
        version: Int,
    ): List<TemplatePin> =
        exhaust(workspaceId, pipelineName, version, InverseScope.LIVE, inverse::childPins)
            // A pipeline's own versions never count as its parents (the native scan excluded the target's id).
            .let { rows -> PipelinePinRows.parents(rows, pipelineName) }

    /**
     * LIVE pipeline versions pinning `templateId@version` — the template-side twin of graph
     * rule 1, the evidence behind `template.in_use` when a template VERSION is discarded or
     * purged. Lives here (not in `templates`) because the pins are rows of `pipeline_versions`.
     */
    fun findLiveVersionsPinningTemplateVersion(
        workspaceId: UUID,
        templateId: String,
        version: Int,
    ): List<TemplatePin> =
        exhaust(workspaceId, templateId, version, InverseScope.LIVE, inverse::templatePins)
            .map(PipelinePinRows::templatePin)
            .sortedWith(PipelinePinRows.BY_NAME_THEN_NODE)

    /**
     * **Is the entity LIVE (ACTIVE)?** — the §3.2 derivation, read directly. The
     * composition resolver's flag ([findByNameAnyStatus] + this) and any listing that
     * needs the status ask this; there is no stored column to read instead (V19).
     */
    @Suppress("UnusedParameter") // signature symmetry with the other reads; the id alone decides
    fun hasLiveVersion(
        workspaceId: UUID,
        pipelineId: UUID,
    ): Boolean =
        jdbc.queryForObject(
            "SELECT EXISTS (SELECT 1 FROM pipeline_versions lv" +
                " WHERE lv.pipeline_id = :id AND lv.status IN ('DRAFT','RELEASED'))",
            mapOf("id" to pipelineId),
            Boolean::class.java,
        ) == true

    /**
     * Appends the next version directly as RELEASED — the version-LESS import path (§9.2)
     * and the seeder. Not the PUT path: HTTP and MCP writes go through
     * [createDraft]/[writeDraft].
     *
     * **The pointer rule on import (D60, 101):** the pointer moves only when the entity has
     * NO current at all (a never-released entity, or one whose every release was
     * discarded); otherwise the human switches. Allocation is `max(version) + 1`, never
     * `current_version + 1` — the pointer can be NULL or stale. Index metadata
     * (name/display_name/description) adopts the imported body's values exactly when the
     * import moved the pointer (§3.7's row-indexes-the-current-release rule).
     *
     * Returns null when no pipeline has this id in [workspaceId]; the caller decides
     * whether that is a 404.
     */
    fun appendReleasedVersion(
        workspaceId: UUID,
        id: UUID,
        pipeline: Pipeline,
        bodyJson: String,
        actor: UUID,
    ): PipelineRecord? =
        mappingDuplicateName(pipeline.name) {
            jdbc
                .query(
                    APPEND_RELEASED_SQL,
                    mapOf(
                        "id" to id,
                        "workspaceId" to workspaceId,
                        "name" to pipeline.name,
                        "displayName" to pipeline.displayName,
                        "description" to pipeline.description,
                        "bodyJson" to bodyJson,
                        "actor" to actor,
                    ),
                    MAPPER,
                ).singleOrNull()
        }

    /**
     * Preserved-version import onto a NEW pipeline (§9.2, first row): the pipeline row and
     * its version at the payload's EXACT version land together as RELEASED, `released_at`
     * from the source, `body_hash` the source declared (the caller has already recomputed
     * it from the payload body). Gaps below [version] are expected and harmless.
     *
     * A name or id collision raises the constraint violation for the caller to classify.
     */
    fun importPipelineVersion(
        workspaceId: UUID,
        pipeline: NewPipeline,
        version: Int,
        bodyJson: String,
        bodyHash: String,
        releasedAt: Instant?,
        actor: UUID,
        callerOutputJson: String? = null,
    ): PipelineRecord =
        mappingDuplicateName(pipeline.name) {
            jdbc
                .query(
                    IMPORT_NEW_PIPELINE_SQL,
                    mapOf(
                        "id" to pipeline.id,
                        "name" to pipeline.name,
                        "displayName" to pipeline.displayName,
                        "description" to pipeline.description,
                        "ownerId" to pipeline.ownerId,
                        "workspaceId" to workspaceId,
                        "version" to version,
                        "bodyJson" to bodyJson,
                        "bodyHash" to bodyHash,
                        "releasedAt" to releasedAt?.let(Timestamp::from),
                        "actor" to actor,
                        // #328 — the pushed release's caller-output record (§9.2/§10.4), validated
                        // by the importer's caller; null keeps today's import shapes unchanged.
                        "callerOutputJson" to callerOutputJson,
                    ),
                    MAPPER,
                ).single()
        }

    /**
     * Preserved-version import onto an EXISTING pipeline (§9.2): inserts the version at the
     * payload's EXACT number as RELEASED and bumps `current_version` (and the index row's
     * metadata, from [name]/[displayName]/[description]) only when the imported version is
     * the new latest.
     *
     * Null when that number is already taken (the sequential case: the `NOT EXISTS` guard
     * suppresses the insert) — the caller re-reads via [findVersionDetail] and classifies
     * per §9.2's table. A TRUE concurrent same-version insert still loses on the PK and
     * raises the DuplicateKeyException for the same classification — under a savepoint inside the
     * writer guard's transaction (#517), so the caller's classification read still answers.
     */
    @Suppress("LongParameterList") // the row's whole shape; a parameter object would just rename these ten
    fun insertReleasedVersion(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        name: String,
        displayName: String,
        description: String,
        bodyJson: String,
        bodyHash: String,
        releasedAt: Instant?,
        actor: UUID,
        callerOutputJson: String? = null,
    ): PipelineVersionDetail? =
        RaceSavepoint.attempt(jdbc.jdbcTemplate) {
            jdbc
                .query(
                    INSERT_RELEASED_VERSION_SQL,
                    mapOf(
                        "pipelineId" to pipelineId,
                        "workspaceId" to workspaceId,
                        "version" to version,
                        "name" to name,
                        "displayName" to displayName,
                        "description" to description,
                        "bodyJson" to bodyJson,
                        "bodyHash" to bodyHash,
                        "releasedAt" to releasedAt?.let(Timestamp::from),
                        "actor" to actor,
                        // #328 — the pushed release's caller-output record; see importPipelineVersion.
                        "callerOutputJson" to callerOutputJson,
                    ),
                    DETAIL_MAPPER,
                ).singleOrNull()
        }

    // ---------------------------------------------------------------------------------------------
    // #523 — the promotion STEP's three statements (promotion-tree-walk R7.4, O13). The import ROUTE keeps
    // importPipelineVersion and insertReleasedVersion (COALESCE on its own path) byte for byte; a step writes the
    // registry row first, then version rows only, then the pointer once.
    // ---------------------------------------------------------------------------------------------

    /**
     * #523 (R7.4 (ii-a)) — a NEW pipeline's registry row for a step, with NO pointer, under the name of the highest
     * release the step adds for it. Under a savepoint and through the name constraint's mapper: a name another pipeline
     * holds is `pipeline.validation.duplicate_name`; any other duplicate key (the id) is rethrown for the caller.
     */
    fun createStepPipeline(
        workspaceId: UUID,
        pipeline: NewPipeline,
    ) {
        mappingDuplicateName(pipeline.name) {
            RaceSavepoint.attempt(jdbc.jdbcTemplate) {
                jdbc.update(
                    STEP_NEW_PIPELINE_SQL,
                    mapOf(
                        "id" to pipeline.id,
                        "name" to pipeline.name,
                        "displayName" to pipeline.displayName,
                        "description" to pipeline.description,
                        "ownerId" to pipeline.ownerId,
                        "workspaceId" to workspaceId,
                    ),
                )
            }
        }
    }

    /**
     * #523 (R7.4 (ii-a)) — a STORED pipeline without a pointer takes the name of the release the step will serve, before
     * any entry is validated. Only while it has no pointer; under a savepoint and through the name constraint's mapper.
     * True when the row was renamed.
     */
    fun renameStepPipeline(
        workspaceId: UUID,
        pipelineId: UUID,
        name: String,
    ): Boolean =
        mappingDuplicateName(name) {
            RaceSavepoint.attempt(jdbc.jdbcTemplate) {
                jdbc.update(
                    STEP_RENAME_PIPELINE_SQL,
                    mapOf("id" to pipelineId, "workspaceId" to workspaceId, "name" to name),
                ) == 1
            }
        }

    /**
     * #523 (R7.4 (iii)) — one RELEASED version row at its exact number, and nothing else: no pointer, no name. Null when the
     * number is taken (the `NOT EXISTS` guard); a concurrent insert loses on the key under a savepoint.
     */
    @Suppress("LongParameterList") // the version row's whole shape
    fun insertStepVersion(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        bodyJson: String,
        bodyHash: String,
        releasedAt: Instant?,
        actor: UUID,
        callerOutputJson: String?,
    ): PipelineVersionDetail? =
        RaceSavepoint.attempt(jdbc.jdbcTemplate) {
            jdbc
                .query(
                    STEP_INSERT_VERSION_SQL,
                    mapOf(
                        "pipelineId" to pipelineId,
                        "workspaceId" to workspaceId,
                        "version" to version,
                        "bodyJson" to bodyJson,
                        "bodyHash" to bodyHash,
                        "releasedAt" to releasedAt?.let(Timestamp::from),
                        "actor" to actor,
                        "callerOutputJson" to callerOutputJson,
                    ),
                    DETAIL_MAPPER,
                ).singleOrNull()
        }

    /**
     * #523 (O13) — the pointer of a step: set to [version] (the highest release the step added) only when the pipeline has
     * none, its display name and description adopting that release's. True when it was set.
     */
    fun setStepPointer(
        workspaceId: UUID,
        pipelineId: UUID,
        version: Int,
        displayName: String,
        description: String,
    ): Boolean =
        jdbc.update(
            STEP_POINTER_SQL,
            mapOf(
                "id" to pipelineId,
                "workspaceId" to workspaceId,
                "version" to version,
                "displayName" to displayName,
                "description" to description,
            ),
        ) == 1

    // ---------------------------------------------------------------------------------------------
    // Constraint translation
    // ---------------------------------------------------------------------------------------------

    /**
     * Translates a `pipelines.name` UNIQUE violation into §12.1's
     * `pipeline.validation.duplicate_name` (HTTP 409).
     *
     * ## Why the constraint, and not a read-then-write pre-check
     *
     * A `SELECT … WHERE name = ?` before the insert is a check two concurrent creates both
     * pass, after which one of them still violates the constraint and surfaces a raw
     * `DataIntegrityViolationException` — a 500 for what is a 409. The database is the only
     * thing that can answer this question atomically, so the constraint stays the authority and
     * this is its translation into the error catalog.
     *
     * ## Why the constraint name is matched
     *
     * These statements can violate more than one unique constraint: `pipelines_pkey` when an
     * import re-uses an id (§11.3), and `pipeline_versions_pkey` on a concurrent update of the
     * same pipeline. Mapping every `DuplicateKeyException` to `duplicate_name` would report
     * "that name is taken" for both, sending the caller to rename something that is not the
     * problem. `uq_pipelines_workspace_name` is the per-workspace constraint metadata-db §4.4
     * names explicitly; anything else is rethrown untouched.
     */
    private fun <T> mappingDuplicateName(
        name: String,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: DuplicateKeyException) {
            if (e.mostSpecificCause.message?.contains(NAME_CONSTRAINT) != true) throw e
            throw DatapipelinesException(
                code = PipelineErrorCodes.Validation.DUPLICATE_NAME,
                message = "A pipeline named '${name.truncateForError()}' already exists.",
                details = mapOf("name" to name.truncateForError()),
                cause = e,
            )
        }

    /**
     * Translates the two constraints a concurrent draft-create can violate into §13.13's
     * `pipeline.version.conflict` carrying the WINNER's draft state (versioning §3.3):
     * `uq_pipeline_versions_one_draft` when the loser inserted a different version number,
     * and `pipeline_versions_pkey` when both computed the same next number — the loser of
     * two simultaneous first-writes must re-read and rebase either way, and the response's
     * job is to point it at what it lost to.
     *
     * Inside the writer guard's transaction (#517) the statement runs under a savepoint, so the
     * winner read still answers (guarded writers never race here; an unguarded one still can).
     */
    private fun <T> mappingDraftRace(
        pipelineId: UUID,
        block: () -> T,
    ): T =
        try {
            RaceSavepoint.attempt(jdbc.jdbcTemplate, block)
        } catch (e: DuplicateKeyException) {
            val message = e.mostSpecificCause.message
            if (message?.contains(DRAFT_INDEX) != true && message?.contains(DRAFT_PK) != true) throw e
            val winner = findDraftDetailUnchecked(pipelineId)
            throw DatapipelinesException(
                code = PipelineErrorCodes.Versioning.VERSION_CONFLICT,
                message = "Pipeline was modified by someone else after you loaded it.",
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

    /** The race-loser's read of the winner — workspace unchecked because the INSERT already established the caller's scope. */
    private fun findDraftDetailUnchecked(pipelineId: UUID): PipelineVersionDetail? =
        jdbc
            .query(
                """
                SELECT v.pipeline_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                       v.released_at, v.released_by, v.discarded_at, v.discarded_by,
                       v.updated_by, v.updated_at, v.created_via, v.updated_via, v.caller_output_json
                  FROM pipeline_versions v
                 WHERE v.pipeline_id = :pipelineId AND v.status = 'DRAFT'
                """.trimIndent(),
                mapOf("pipelineId" to pipelineId),
                DETAIL_MAPPER,
            ).singleOrNull()

    private companion object {
        /** #523 — the stored-release read of the pipeline family: identity the UUID, a release's name the one in its body. */
        val STORED_RELEASES =
            StoredReleaseSql(
                index = "pipelines",
                versions = "pipeline_versions",
                fk = "pipeline_id",
                idExpr = "s.id::text",
                releaseNameExpr = "v.body_json->>'name'",
                idPredicate = "s.id = :id",
            )

        /**
         * The per-workspace name constraint behind `UNIQUE (workspace_id, name)` (metadata-db
         * §4.4, V4). Since D59 names are unique FOREVER: a discarded pipeline keeps its name
         * (restore must always work) and no second entity may take it — which is exactly what
         * this plain UNIQUE constraint already provided; the 101 round added nothing here.
         */
        const val NAME_CONSTRAINT = "uq_pipelines_workspace_name"

        /** The one-draft partial unique index (versioning §3.3, V6). */
        const val DRAFT_INDEX = "uq_pipeline_versions_one_draft"

        /** The version-table PK — a concurrent draft-create computing the same next number. */
        const val DRAFT_PK = "pipeline_versions_pkey"

        /**
         * The derived entity status (versioning §3.2, since V19 retired `is_deleted`): a
         * pipeline is LIVE — ACTIVE — while it holds ≥ 1 DRAFT or RELEASED version.
         * Unaliased form (contexts that say `FROM pipelines` bare).
         */
        const val ENTITY_LIVE =
            "EXISTS (SELECT 1 FROM pipeline_versions lv" +
                " WHERE lv.pipeline_id = pipelines.id AND lv.status IN ('DRAFT','RELEASED'))"

        /** [ENTITY_LIVE] for contexts that alias the table `p`. */
        const val ENTITY_LIVE_P =
            "EXISTS (SELECT 1 FROM pipeline_versions lv" +
                " WHERE lv.pipeline_id = p.id AND lv.status IN ('DRAFT','RELEASED'))"

        const val COLUMNS =
            "id, name, display_name, description, owner_id, current_version, created_at, updated_at"

        const val SELECT_COLUMNS = "SELECT $COLUMNS FROM pipelines"

        /**
         * The canonical-hash SQL expression — the SAME one V6's backfill used, so a
         * pre-migration row's stored hash is by construction the hash this repository would
         * compute (the class KDoc's "one expression everywhere" rule).
         */
        const val BODY_HASH_EXPR = "encode(sha256(convert_to(CAST(:bodyJson AS jsonb)::text, 'UTF8')), 'hex')"

        /**
         * The version-detail column list. Plain (unqualified) — `INSERT … RETURNING` cannot
         * reference the target through an alias, so every context that needs `v.`-qualified
         * columns derives it from this list.
         */
        const val DETAIL_COLS_PLAIN =
            "pipeline_id, version, status, body_hash, created_at, created_by," +
                " released_at, released_by, discarded_at, discarded_by, updated_by, updated_at," +
                " created_via, updated_via, caller_output_json"

        /** The `v.`-qualified detail list for SELECT/UPDATE-RETURNING contexts. */
        val DETAIL_COLUMNS =
            DETAIL_COLS_PLAIN.split(", ").joinToString(", ") { "v.$it" }

        // Workspace-scoped only, deliberately WITHOUT an entity-live filter (101): a
        // DISCARDED entity's version details are exactly what restore and §9.2's import
        // classification must read; every LIVE-only reader filters in its own predicate.
        val DETAIL_WHERE =
            "SELECT $DETAIL_COLUMNS FROM pipeline_versions v JOIN pipelines p ON p.id = v.pipeline_id" +
                " WHERE p.workspace_id = :workspaceId"

        /**
         * versioning §5.1 — the DRAFT-first create (D55, 099): version 1 lands DRAFT and
         * `current_version` stays NULL, because nothing is released until a human releases it.
         *
         * `updated_by`/`updated_at` are stamped exactly as a draft WRITE stamps them (V6: they
         * are the last draft writer, and they power the 409's `details`), and `released_at` /
         * `released_by` stay NULL — a draft has not been released by anyone. The `*_via`
         * columns (V20) name the entry surface the create arrived on.
         *
         * [INSERT_PIPELINE_SQL] is the other half of the pair and is NOT dead: promotion and
         * seed imports land RELEASED through it (§9.2, "the not-an-agent path") and keep the
         * columns' database default.
         */
        val INSERT_PIPELINE_DRAFT_SQL =
            """
            WITH new_pipeline AS (
                INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)
                VALUES (:id, :name, :displayName, :description, :ownerId, :workspaceId, NULL)
                RETURNING $COLUMNS
            ), new_version AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, updated_by, updated_at,
                     created_via, updated_via)
                SELECT id, 1, CAST(:bodyJson AS jsonb), $BODY_HASH_EXPR, 'DRAFT', :createdBy, :createdBy, NOW(),
                       :via, :via
                  FROM new_pipeline
                RETURNING pipeline_id
            )
            SELECT p.id, p.name, p.display_name, p.description, p.owner_id,
                   p.current_version, p.created_at, p.updated_at
              FROM new_pipeline p
              JOIN new_version v ON v.pipeline_id = p.id
            """.trimIndent()

        /**
         * versioning §9.2 — the RELEASED create: version 1 lands RELEASED and executable, for
         * the paths that are not authoring (promotion import, the seeders' import).
         */
        val INSERT_PIPELINE_SQL =
            """
            WITH new_pipeline AS (
                INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)
                VALUES (:id, :name, :displayName, :description, :ownerId, :workspaceId, 1)
                RETURNING $COLUMNS
            ), new_version AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)
                SELECT id, 1, CAST(:bodyJson AS jsonb), $BODY_HASH_EXPR, 'RELEASED', :createdBy, :createdBy, NOW()
                  FROM new_pipeline
                RETURNING pipeline_id
            )
            SELECT p.id, p.name, p.display_name, p.description, p.owner_id,
                   p.current_version, p.created_at, p.updated_at
              FROM new_pipeline p
              JOIN new_version v ON v.pipeline_id = p.id
            """.trimIndent()

        /** versioning §5.1 — copy-on-write draft create, guard and insert in one statement.
         *
         * The pre-allocated number is `max(existing version) + 1` — normally
         * `current_version + 1`, but a DISCARDED row keeps its number consumed (§3.4:
         * "never reused once any execution has referenced them"), so allocation reads the
         * MAX, not the pointer. The BODY still copies from the current released version:
         * a discard does not change what the released content is.
         *
         * The `<> v.body_hash` predicate is the NO-OP guard (versioning §5.1): a PUT whose
         * body already equals the released one must not burn a version number or light the
         * pending-release badge. Hash-to-hash in the database — comparing in Kotlin would
         * re-derive the canonical form a second time, exactly the defect 035 found live.
         * The `noop` arm returns the RELEASED detail in that case (status RELEASED is the
         * no-op signal); `draft` and `noop` are mutually exclusive on the same parameters,
         * and both join `guard`, so a stale precondition still yields zero rows ⇒ 409. */
        val CREATE_DRAFT_SQL =
            """
            WITH guard AS (
                SELECT 1
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE v.pipeline_id = :pipelineId AND p.workspace_id = :workspaceId
                   AND $ENTITY_LIVE_P AND v.version = p.current_version
                   AND v.status = 'RELEASED' AND v.body_hash = :expectedHash
            ), draft AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, updated_by, updated_at,
                     created_via, updated_via)
                SELECT v.pipeline_id,
                       (SELECT COALESCE(MAX(d2.version), 0) + 1 FROM pipeline_versions d2 WHERE d2.pipeline_id = v.pipeline_id),
                       CAST(:bodyJson AS jsonb), $BODY_HASH_EXPR,
                       'DRAFT', :actor, :actor, NOW(), :via, :via
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                 WHERE v.pipeline_id = :pipelineId AND p.workspace_id = :workspaceId
                   AND $ENTITY_LIVE_P AND v.version = p.current_version AND v.status = 'RELEASED'
                   AND $BODY_HASH_EXPR <> v.body_hash
                   AND NOT EXISTS (SELECT 1 FROM pipeline_versions d
                                   WHERE d.pipeline_id = :pipelineId AND d.status = 'DRAFT')
                RETURNING $DETAIL_COLS_PLAIN
            ), noop AS (
                SELECT v.pipeline_id, v.version, v.status, v.body_hash, v.created_at, v.created_by,
                       v.released_at, v.released_by, v.discarded_at, v.discarded_by,
                       v.updated_by, v.updated_at, v.created_via, v.updated_via, v.caller_output_json
                  FROM pipeline_versions v
                  JOIN pipelines p ON p.id = v.pipeline_id
                  JOIN guard ON TRUE
                 WHERE v.pipeline_id = :pipelineId AND p.workspace_id = :workspaceId
                   AND $ENTITY_LIVE_P AND v.version = p.current_version AND v.status = 'RELEASED'
                   AND $BODY_HASH_EXPR = v.body_hash
                   -- A draft that raced in owns the pipeline's working state: the caller's
                   -- "identical to released" write is then a stale base (409), not a no-op —
                   -- answering RELEASED/no-draft while a draft exists would be a lie.
                   AND NOT EXISTS (SELECT 1 FROM pipeline_versions d
                                   WHERE d.pipeline_id = :pipelineId AND d.status = 'DRAFT')
            )
            SELECT $DETAIL_COLS_PLAIN FROM draft, guard
            UNION ALL
            SELECT $DETAIL_COLS_PLAIN FROM noop
            """.trimIndent()

        /** versioning §5.2 — in-place draft write. `updated_via` (V20) moves with the write:
         * the row's last-writer facts are one unit, and splitting them would let the surface
         * drift from the person. */
        val WRITE_DRAFT_SQL =
            """
            UPDATE pipeline_versions v
               SET body_json = CAST(:bodyJson AS jsonb),
                   body_hash = $BODY_HASH_EXPR,
                   updated_by = :actor, updated_at = NOW(), updated_via = :via
              FROM pipelines p
             WHERE v.pipeline_id = :pipelineId AND v.status = 'DRAFT' AND v.body_hash = :expectedHash
               AND p.id = v.pipeline_id AND p.workspace_id = :workspaceId AND $ENTITY_LIVE_P
            RETURNING $DETAIL_COLUMNS
            """.trimIndent()

        /**
         * versioning §5.3 — release: flip, pointer set (release(v) ⇒ current = v, D60's
         * first event), metadata ride, one statement. The bumped arm needs no live
         * predicate: `locked` already proved this workspace holds the pipeline's DRAFT, and
         * an entity with a draft is live by derivation.
         *
         * #328 — the flip also records `caller_output_json` (D1, in the SAME statement): the
         * `result_schema_json` of the most recent SUCCESS root execution of THIS version that
         * started after the version's last draft write — `updated_at` moves on every draft
         * write and never at release (metadata-db §4.5), so the predicate reads exactly "an
         * execution that ran this body". Child executions (`parent_execution_id` non-null)
         * never qualify; a script caller's contract outranks the record (the reader's
         * precedence, §3.3.1); a version with no qualifying execution records NULL and still
         * releases. Keyed by `:pipelineId` + `v.version` inside the flip's own
         * workspace-checked WHERE — it cannot cross a workspace.
         */
        val RELEASE_DRAFT_SQL =
            """
            WITH locked AS (
                UPDATE pipeline_versions v
                   SET status = 'RELEASED', released_at = NOW(), released_by = :actor,
                       caller_output_json = (
                           SELECT e.result_schema_json
                             FROM pipeline_executions e
                            WHERE e.pipeline_id = :pipelineId
                              AND e.pipeline_version = v.version
                              AND e.status = 'SUCCESS'
                              AND e.parent_execution_id IS NULL
                              AND e.result_schema_json IS NOT NULL
                              AND e.started_at > COALESCE(v.updated_at, v.created_at)
                            ORDER BY e.started_at DESC
                            LIMIT 1
                       )
                  FROM pipelines p
                 WHERE v.pipeline_id = :pipelineId AND v.status = 'DRAFT' AND v.body_hash = :expectedHash
                   AND (CAST(:expectedVersion AS integer) IS NULL OR v.version = :expectedVersion)
                   AND p.id = v.pipeline_id AND p.workspace_id = :workspaceId
                RETURNING $DETAIL_COLUMNS
            ), bumped AS (
                UPDATE pipelines
                   SET current_version = (SELECT version FROM locked),
                       name = :name, display_name = :displayName, description = :description,
                       updated_at = NOW()
                  WHERE id = :pipelineId AND workspace_id = :workspaceId
                    AND EXISTS (SELECT 1 FROM locked)
                RETURNING $COLUMNS
            )
            SELECT ${COLUMNS.split(", ").joinToString(", ") { "b.$it AS b_$it" }},
                   ${DETAIL_COLS_PLAIN.split(", ").joinToString(", ") { "l.$it AS l_$it" }}
              FROM bumped b, locked l
            """.trimIndent()

        /**
         * versioning §9.2 + D60 (101) — the version-less import: allocation is
         * `max(version) + 1` (the pointer can be NULL or stale, never an allocator), and the
         * pointer moves ONLY when the entity has no current at all — the first import onto a
         * current-less entity sets it, every subsequent import leaves it for the human to
         * switch. Index metadata adopts the imported body exactly when the pointer moved
         * (the §3.7 row-indexes-the-current-release rule; a SET expression sees the OLD row,
         * so `current_version IS NULL` is evaluated before the COALESCE sets it).
         */
        val APPEND_RELEASED_SQL =
            """
            WITH alloc AS (
                SELECT COALESCE(MAX(v.version), 0) + 1 AS next
                  FROM pipeline_versions v
                 WHERE v.pipeline_id = :id
            ), new_version AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)
                SELECT p.id, alloc.next, CAST(:bodyJson AS jsonb), $BODY_HASH_EXPR,
                       'RELEASED', :actor, :actor, NOW()
                  FROM pipelines p, alloc
                 WHERE p.id = :id AND p.workspace_id = :workspaceId
                RETURNING pipeline_id, version
            ), bumped AS (
                UPDATE pipelines
                   SET current_version = COALESCE(current_version, (SELECT version FROM new_version)),
                       name = CASE WHEN current_version IS NULL THEN :name ELSE name END,
                       display_name = CASE WHEN current_version IS NULL THEN :displayName ELSE display_name END,
                       description = CASE WHEN current_version IS NULL THEN :description ELSE description END,
                       updated_at = NOW()
                  WHERE id = :id AND workspace_id = :workspaceId
                    AND EXISTS (SELECT 1 FROM new_version)
                RETURNING $COLUMNS
            )
            SELECT b.id, b.name, b.display_name, b.description, b.owner_id,
                   b.current_version, b.created_at, b.updated_at
              FROM bumped b
              JOIN new_version v ON v.pipeline_id = b.id
            """.trimIndent()

        /** versioning §9.2 — new pipeline at the source's exact version number. */
        val IMPORT_NEW_PIPELINE_SQL =
            """
            WITH new_pipeline AS (
                INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)
                VALUES (:id, :name, :displayName, :description, :ownerId, :workspaceId, :version)
                RETURNING $COLUMNS
            ), new_version AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at,
                     caller_output_json)
                SELECT id, :version, CAST(:bodyJson AS jsonb), :bodyHash, 'RELEASED', :actor, :actor,
                       COALESCE(:releasedAt, NOW()), CAST(:callerOutputJson AS jsonb)
                  FROM new_pipeline
                RETURNING pipeline_id
            )
            SELECT p.id, p.name, p.display_name, p.description, p.owner_id,
                   p.current_version, p.created_at, p.updated_at
              FROM new_pipeline p
              JOIN new_version v ON v.pipeline_id = p.id
            """.trimIndent()

        /** #523 — a step's new registry row: no pointer (R7.4 (ii-a)). */
        val STEP_NEW_PIPELINE_SQL =
            """
            INSERT INTO pipelines (id, name, display_name, description, owner_id, workspace_id, current_version)
            VALUES (:id, :name, :displayName, :description, :ownerId, :workspaceId, NULL)
            """.trimIndent()

        /** #523 — a stored pipeline without a pointer takes the name the step will serve (R7.4 (ii-a)). */
        val STEP_RENAME_PIPELINE_SQL =
            """
            UPDATE pipelines SET name = :name, updated_at = NOW()
             WHERE id = :id AND workspace_id = :workspaceId AND current_version IS NULL
            """.trimIndent()

        /** #523 — a step's version row alone: RELEASED at its exact number, the pointer and the name untouched. */
        val STEP_INSERT_VERSION_SQL =
            """
            INSERT INTO pipeline_versions
                (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at,
                 caller_output_json)
            SELECT p.id, :version, CAST(:bodyJson AS jsonb), :bodyHash, 'RELEASED', :actor, :actor,
                   COALESCE(:releasedAt, NOW()), CAST(:callerOutputJson AS jsonb)
              FROM pipelines p
             WHERE p.id = :pipelineId AND p.workspace_id = :workspaceId
               AND NOT EXISTS (SELECT 1 FROM pipeline_versions v
                               WHERE v.pipeline_id = p.id AND v.version = :version)
            RETURNING $DETAIL_COLS_PLAIN
            """.trimIndent()

        /** #523 (O13) — the step's pointer, set only when there is none. */
        val STEP_POINTER_SQL =
            """
            UPDATE pipelines
               SET current_version = :version, display_name = :displayName, description = :description, updated_at = NOW()
             WHERE id = :id AND workspace_id = :workspaceId AND current_version IS NULL
            """.trimIndent()

        /**
         * versioning §9.2 + D60 (101) — exact-version insert onto an existing pipeline.
         * The pointer moves ONLY when it is NULL (first import onto a current-less entity);
         * index metadata rides that same move, so the entity's displayed metadata still
         * describes whatever its pointer actually names. The `NOT EXISTS` guard suppresses
         * the insert when the number is taken — the caller re-reads and classifies per
         * §9.2's table (including the DISCARDED-present row, which is why the statement
         * carries no live predicate).
         */
        val INSERT_RELEASED_VERSION_SQL =
            """
            WITH ins AS (
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at,
                     caller_output_json)
                SELECT p.id, :version, CAST(:bodyJson AS jsonb), :bodyHash, 'RELEASED', :actor, :actor,
                       COALESCE(:releasedAt, NOW()), CAST(:callerOutputJson AS jsonb)
                  FROM pipelines p
                 WHERE p.id = :pipelineId AND p.workspace_id = :workspaceId
                   AND NOT EXISTS (SELECT 1 FROM pipeline_versions v
                                   WHERE v.pipeline_id = p.id AND v.version = :version)
                RETURNING $DETAIL_COLS_PLAIN
            ), bumped AS (
                UPDATE pipelines
                   SET current_version = COALESCE(current_version, :version),
                       name = CASE WHEN current_version IS NULL THEN :name ELSE name END,
                       display_name = CASE WHEN current_version IS NULL THEN :displayName ELSE display_name END,
                       description = CASE WHEN current_version IS NULL THEN :description ELSE description END,
                       updated_at = NOW()
                  WHERE id = :pipelineId AND workspace_id = :workspaceId
                    AND EXISTS (SELECT 1 FROM ins)
                RETURNING 1
            )
            SELECT $DETAIL_COLS_PLAIN FROM ins, bumped
            """.trimIndent()

        /**
         * versioning §3.4 (101) — the pointer recompute that fires when a discard or a
         * draft purge removed the version the pointer named: highest eligible live version,
         * else NULL (MAX over an empty set IS null — the "else NULL" is free). Eligibility
         * rides [draftEligible]: RELEASED always, DRAFT only under development posture.
         * The `current_version = :version` guard is the "x = current" arm of D60's rule —
         * a pointer that named something else does not move.
         */
        val POINTER_FALLBACK_SQL =
            """
            UPDATE pipelines
               SET current_version = (
                       SELECT MAX(lv.version) FROM pipeline_versions lv
                        WHERE lv.pipeline_id = :pipelineId
                          AND (lv.status = 'RELEASED' OR (:draftEligible AND lv.status = 'DRAFT'))
                   ),
                   updated_at = NOW()
             WHERE id = :pipelineId AND workspace_id = :workspaceId
               AND current_version = :version
            """.trimIndent()

        /**
         * versioning §3.1/§3.4 (101) — discard a RELEASED version: status flip + discard
         * stamps + the pointer recompute in ONE statement. The graph-rule-1 pin guard rides
         * the flip (`NOT EXISTS` over LIVE parent versions pinning this exact version), so
         * there is no read-then-act window between the guard and the flip. Zero rows ⇒ the
         * target was not RELEASED, or it is pinned — the service re-reads and classifies.
         */
        val DISCARD_VERSION_SQL =
            """
            WITH flipped AS (
                UPDATE pipeline_versions v
                   SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = :actor
                  FROM pipelines p
                 WHERE v.pipeline_id = :pipelineId AND v.version = :version AND v.status = 'RELEASED'
                   AND p.id = v.pipeline_id AND p.workspace_id = :workspaceId
                   AND NOT EXISTS (
                       SELECT 1 FROM pipelines pp
                       JOIN pipeline_versions pv ON pv.pipeline_id = pp.id
                       CROSS JOIN LATERAL jsonb_array_elements(pv.body_json->'nodes') AS pnode
                        WHERE pp.workspace_id = :workspaceId
                          AND pv.status IN ('DRAFT','RELEASED')
                          AND pv.pipeline_id <> :pipelineId
                          AND ${PipelineInverseQueries.DISCARD_CHILD_PIN_P}
                   )
                RETURNING $DETAIL_COLUMNS
            ), bumped AS (
                UPDATE pipelines p
                   SET current_version = CASE
                           WHEN p.current_version = :version THEN (
                               -- EXCLUDE the version being discarded: data-modifying CTEs
                               -- cannot see each other's writes, so `flipped`'s change is
                               -- invisible here and the un-excluded MAX would name the row
                               -- we just retired.
                               SELECT MAX(lv.version) FROM pipeline_versions lv
                                WHERE lv.pipeline_id = p.id AND lv.version <> :version
                                  AND (lv.status = 'RELEASED' OR (:draftEligible AND lv.status = 'DRAFT'))
                           )
                           ELSE p.current_version
                       END,
                       updated_at = NOW()
                 WHERE p.id = :pipelineId AND p.workspace_id = :workspaceId
                   AND EXISTS (SELECT 1 FROM flipped)
                RETURNING $COLUMNS
            )
            SELECT ${COLUMNS.split(", ").joinToString(", ") { "b.$it AS b_$it" }},
                   ${DETAIL_COLS_PLAIN.split(", ").joinToString(", ") { "f.$it AS f_$it" }}
              FROM bumped b, flipped f
            """.trimIndent()

        /**
         * versioning §3.1 (101) — restore a DISCARDED version: status back to RELEASED,
         * discard stamps cleared, `released_at`/`released_by` UNTOUCHED (§8's derivation
         * depends on one release stamp per version, forever). The pointer moves only
         * above-current-or-NULL — `GREATEST(COALESCE(current_version, 0), :version)` is
         * exactly D60's restore rule, evaluated on the OLD row by the same-statement SET.
         * No live predicate: restoring the first version of a DISCARDED entity is the one
         * way back.
         *
         * The row answers the pointer pair (#379): `prev` reads `current_version` on the
         * statement's snapshot — before `bumped`'s write, which no CTE of the same
         * statement can see — and the after rides `bumped`'s RETURNING. The artifact
         * families' restore statement is the exemplar.
         */
        val RESTORE_VERSION_SQL =
            """
            WITH restored AS (
                UPDATE pipeline_versions v
                   SET status = 'RELEASED', discarded_at = NULL, discarded_by = NULL
                  FROM pipelines p
                 WHERE v.pipeline_id = :pipelineId AND v.version = :version AND v.status = 'DISCARDED'
                   AND p.id = v.pipeline_id AND p.workspace_id = :workspaceId
                RETURNING v.version
            ), prev AS (
                SELECT current_version
                  FROM pipelines
                 WHERE id = :pipelineId AND workspace_id = :workspaceId
            ), bumped AS (
                UPDATE pipelines
                   SET current_version = GREATEST(COALESCE(current_version, 0), (SELECT version FROM restored)),
                       updated_at = NOW()
                  WHERE id = :pipelineId AND workspace_id = :workspaceId
                    AND EXISTS (SELECT 1 FROM restored)
                RETURNING $COLUMNS
            )
            SELECT b.id, b.name, b.display_name, b.description, b.owner_id,
                   b.current_version, b.created_at, b.updated_at,
                   prev.current_version AS current_version_before
              FROM bumped b, prev
            """.trimIndent()

        /**
         * versioning §3.4 (101) — the manual switch: `current = v`, v LIVE and
         * posture-eligible, eligibility riding the statement's EXISTS. Zero rows ⇒ not
         * eligible (or absent) — the service re-reads to tell `not_eligible` from a 404.
         */
        val SWITCH_CURRENT_SQL =
            """
            UPDATE pipelines p
               SET current_version = :version, updated_at = NOW()
             WHERE p.id = :pipelineId AND p.workspace_id = :workspaceId
               AND EXISTS (
                   SELECT 1 FROM pipeline_versions v
                    WHERE v.pipeline_id = p.id AND v.version = :version
                      AND (v.status = 'RELEASED' OR (:draftEligible AND v.status = 'DRAFT'))
               )
            RETURNING p.id, p.name, p.display_name, p.description, p.owner_id,
                      p.current_version, p.created_at, p.updated_at
            """.trimIndent()

        val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                PipelineRecord(
                    id = rs.getObject("id", UUID::class.java),
                    name = rs.getString("name"),
                    displayName = rs.getString("display_name"),
                    description = rs.getString("description"),
                    ownerId = rs.getObject("owner_id", UUID::class.java),
                    // NULL since V18 = nothing released yet (D55); a sentinel Int would make
                    // every reader responsible for knowing which number means "no release".
                    currentVersion = rs.getInt("current_version").takeUnless { rs.wasNull() },
                    // TIMESTAMPTZ → OffsetDateTime is exact regardless of the JVM zone;
                    // getTimestamp() without a Calendar reads it in the default zone
                    // (metadata-db §6.1 "timestamp reads").
                    createdAt = rs.getObject("created_at", OffsetDateTime::class.java).toInstant(),
                    updatedAt = rs.getObject("updated_at", OffsetDateTime::class.java).toInstant(),
                )
            }

        val DETAIL_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                PipelineVersionDetail(
                    pipelineId = rs.getObject("pipeline_id", UUID::class.java),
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
                    callerOutputJson = rs.getString("caller_output_json"),
                )
            }

        /**
         * [DISCARD_VERSION_SQL]'s joined projection: the bumped record (b_) beside the
         * flipped version (f_) — the pair [discardVersion] returns so the caller sees both
         * the pointer move and the flip in one read.
         */
        val DISCARD_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                PipelineRecord(
                    id = rs.getObject("b_id", UUID::class.java),
                    name = rs.getString("b_name"),
                    displayName = rs.getString("b_display_name"),
                    description = rs.getString("b_description"),
                    ownerId = rs.getObject("b_owner_id", UUID::class.java),
                    currentVersion = rs.getInt("b_current_version").takeUnless { rs.wasNull() },
                    createdAt = rs.getObject("b_created_at", OffsetDateTime::class.java).toInstant(),
                    updatedAt = rs.getObject("b_updated_at", OffsetDateTime::class.java).toInstant(),
                ) to
                    PipelineVersionDetail(
                        pipelineId = rs.getObject("f_pipeline_id", UUID::class.java),
                        version = rs.getInt("f_version"),
                        status = PipelineVersionStatus.fromWire(rs.getString("f_status")),
                        bodyHash = rs.getString("f_body_hash"),
                        createdAt = rs.getObject("f_created_at", OffsetDateTime::class.java).toInstant(),
                        createdBy = rs.getObject("f_created_by", UUID::class.java),
                        releasedAt = rs.getObject("f_released_at", OffsetDateTime::class.java)?.toInstant(),
                        releasedBy = rs.getObject("f_released_by", UUID::class.java),
                        discardedAt = rs.getObject("f_discarded_at", OffsetDateTime::class.java)?.toInstant(),
                        discardedBy = rs.getObject("f_discarded_by", UUID::class.java),
                        updatedBy = rs.getObject("f_updated_by", UUID::class.java),
                        updatedAt = rs.getObject("f_updated_at", OffsetDateTime::class.java)?.toInstant(),
                        createdVia = rs.getString("f_created_via"),
                        updatedVia = rs.getString("f_updated_via"),
                        callerOutputJson = rs.getString("f_caller_output_json"),
                    )
            }

        /** [RELEASE_DRAFT_SQL]'s joined projection: the bumped record (b_) beside the released version (l_). */
        val RELEASE_MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                Released(
                    record =
                        PipelineRecord(
                            id = rs.getObject("b_id", UUID::class.java),
                            name = rs.getString("b_name"),
                            displayName = rs.getString("b_display_name"),
                            description = rs.getString("b_description"),
                            ownerId = rs.getObject("b_owner_id", UUID::class.java),
                            currentVersion = rs.getInt("b_current_version").takeUnless { rs.wasNull() },
                            createdAt = rs.getObject("b_created_at", OffsetDateTime::class.java).toInstant(),
                            updatedAt = rs.getObject("b_updated_at", OffsetDateTime::class.java).toInstant(),
                        ),
                    version =
                        PipelineVersionDetail(
                            pipelineId = rs.getObject("l_pipeline_id", UUID::class.java),
                            version = rs.getInt("l_version"),
                            status = PipelineVersionStatus.fromWire(rs.getString("l_status")),
                            bodyHash = rs.getString("l_body_hash"),
                            createdAt = rs.getObject("l_created_at", OffsetDateTime::class.java).toInstant(),
                            createdBy = rs.getObject("l_created_by", UUID::class.java),
                            releasedAt = rs.getObject("l_released_at", OffsetDateTime::class.java)?.toInstant(),
                            releasedBy = rs.getObject("l_released_by", UUID::class.java),
                            discardedAt = rs.getObject("l_discarded_at", OffsetDateTime::class.java)?.toInstant(),
                            discardedBy = rs.getObject("l_discarded_by", UUID::class.java),
                            updatedBy = rs.getObject("l_updated_by", UUID::class.java),
                            updatedAt = rs.getObject("l_updated_at", OffsetDateTime::class.java)?.toInstant(),
                            // Release stamps nothing new (D4): the released row keeps the
                            // draft's surface stamps, which is the assertion, not an omission.
                            createdVia = rs.getString("l_created_via"),
                            updatedVia = rs.getString("l_updated_via"),
                            // #328 — the D1 subselect's answer, copied onto the row in the flip.
                            callerOutputJson = rs.getString("l_caller_output_json"),
                        ),
                )
            }
    }
}
