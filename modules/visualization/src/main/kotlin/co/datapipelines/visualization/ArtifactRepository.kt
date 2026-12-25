package co.datapipelines.visualization

import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.LifecycleBucket
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.inverse.InverseRequest
import co.datapipelines.pipeline.inverse.InverseRow
import co.datapipelines.pipeline.inverse.InverseScope
import co.datapipelines.pipeline.inverse.InverseSql
import co.datapipelines.pipeline.release.RaceSavepoint
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseSql
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.pipeline.release.countedKeyArrays
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/**
 * Persistence for one artifact family's two tables (V42; metadata-db §4.28–§4.31) — `ParameterSetRepository`'s
 * API, ONE implementation over both families ([VisualizationRepository], [DashboardRepository]).
 *
 * `NamedParameterJdbcTemplate` exclusively (module-structure §8.1); `app` owns the schema. **Every statement
 * takes the workspace and filters by it** — no method without a `workspaceId`, no default: an artifact of another
 * workspace is ABSENT to every read and unreachable by every write. Names travel as binds, never as SQL text.
 *
 * ## `body_hash` — one expression, computed by the database
 * The stored body is the codec's canonical form; its hash is `ArtifactSql.HASH_EXPR` over the JSONB projection,
 * computed IN the writing statement (versioning §4.1's pipeline rule), so key order and whitespace never move a
 * hash and the writer and every reader agree by construction.
 *
 * ## The lifecycle statements (versioning §3.5, §5)
 * Draft create is copy-on-write with the NO-OP arm (identical content answers the RELEASED detail and burns no
 * number); the draft write and the release carry the hash precondition in their `WHERE` (zero rows ⇒ the caller's
 * base is stale); the one-draft partial index makes two simultaneous first writers race-safe ([mappingDraftRace]).
 * The pointer follows D60 and the index metadata follows the pointer ([ArtifactSql.reindex]).
 */
@Suppress("TooManyFunctions") // the single owner of every statement of the family, as ParameterSetRepository is
open class ArtifactRepository<B : Any>(
    protected val jdbc: NamedParameterJdbcTemplate,
    val kind: ArtifactKind,
    private val codec: BodyCodec<B>,
) {
    /** Distinct-object inventory for this artifact family under the caller's lens. */
    fun inventory(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
    ): co.datapipelines.pipeline.Inventory =
        co.datapipelines.pipeline.InventorySource
            .aggregate(jdbc, family, workspaceId, lens)

    /**
     * #599 — this artifact family's overview charts (lifecycle, release history, activity) from one statement, under
     * the same workspace and lens as [inventory] (`PipelineRepository.charts`'s shape): the activity counted at [now],
     * actively developed over the last [activeDays] days. The family is this repository's [kind]'s, never the other's.
     */
    fun charts(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        now: Instant,
        activeDays: Int,
    ): co.datapipelines.pipeline.ChartInventory =
        co.datapipelines.pipeline.ChartInventorySource
            .aggregate(jdbc, family, workspaceId, lens, now, activeDays)

    /** Complete navigation projection, shared by both artifact families. */
    fun navigation(request: co.datapipelines.pipeline.NavigationRequest): List<co.datapipelines.pipeline.NavigationRow> =
        co.datapipelines.pipeline.NavigationSource
            .page(jdbc, family, request)

    /** The storage descriptor of this repository's [kind]: the one place the two artifact families part. */
    private val family: co.datapipelines.pipeline.NavigationFamily =
        when (kind) {
            ArtifactKind.VISUALIZATION -> co.datapipelines.pipeline.NavigationFamily.VISUALIZATIONS
            ArtifactKind.DASHBOARD -> co.datapipelines.pipeline.NavigationFamily.DASHBOARDS
        }

    private val sql = ArtifactSql(kind)
    private val codes = kind.codes

    // ---- reads ----------------------------------------------------------------------------------------

    /** The index row, live or discarded, or null when the workspace holds no such artifact. */
    fun findRecord(
        workspaceId: UUID,
        id: UUID,
    ): ArtifactRecord? =
        jdbc.query("${sql.selectRecord} WHERE s.id = :id AND s.workspace_id = :workspaceId", ids(workspaceId, id), record).singleOrNull()

    /** The index row by name (import, promotion, a pin — all by name), live or discarded. */
    fun findRecordByName(
        workspaceId: UUID,
        name: String,
    ): ArtifactRecord? =
        jdbc
            .query(
                "${sql.selectRecord} WHERE s.name = :name AND s.workspace_id = :workspaceId",
                mapOf(
                    "name" to name,
                    "workspaceId" to workspaceId,
                ),
                record,
            ).singleOrNull()

    /** One stored version with its body, any status. */
    fun findVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): ArtifactVersion<B>? =
        jdbc
            .query(
                "${sql.selectVersion} WHERE s.id = :id AND s.workspace_id = :workspaceId AND v.version = :version",
                ids(workspaceId, id) + ("version" to version),
                versionMapper,
            ).singleOrNull()

    /**
     * #873 (dependency-graph record §7.1, brief R1-8) — the exact versions [keys] name, `(artifact name, version)` pairs,
     * any status, in ONE `IN`-list statement: the visualization and dashboard dependency providers' batch read. A key with
     * no stored row is absent from the answer. Empty [keys] issues nothing (`IN ()` would not prepare).
     */
    fun findVersionsByName(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<ArtifactVersion<B>> {
        if (keys.isEmpty()) return emptyList()
        return jdbc.query(
            "${sql.selectVersion} WHERE s.workspace_id = :workspaceId AND (s.name, v.version) IN (:keys)",
            mapOf("workspaceId" to workspaceId, "keys" to countedKeyArrays(keys, progress)),
        ) { rs, _ -> versionOf(rs, progress) }
    }

    /**
     * [findVersionsByName]'s ONE statement with a per-row LATERAL join (#873 R1): the version rows are the subquery `x`,
     * [lateral] joins one family fact to each (it may read `x.id` and `x.version`), [columns] selects it and [extra]
     * maps it beside the version. Still one `IN`-list statement, never one per key.
     */
    protected fun <E> findVersionsByNameJoined(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
        columns: String,
        lateral: String,
        progress: ReadProgress = ReadProgress.NONE,
        extra: (ResultSet) -> E,
    ): List<Pair<ArtifactVersion<B>, E>> {
        if (keys.isEmpty()) return emptyList()
        return jdbc.query(
            "SELECT x.*, $columns FROM (${sql.selectVersion} WHERE s.workspace_id = :workspaceId AND (s.name, v.version) IN (:keys)) x" +
                " $lateral",
            mapOf("workspaceId" to workspaceId, "keys" to countedKeyArrays(keys, progress)),
        ) { rs, _ -> versionOf(rs, progress) to extra(rs) }
    }

    /** The version the pointer names, or null (never released, or every release discarded). */
    fun findCurrent(
        workspaceId: UUID,
        id: UUID,
    ): ArtifactVersion<B>? =
        jdbc
            .query(
                "${sql.selectVersion} WHERE s.id = :id AND s.workspace_id = :workspaceId AND v.version = s.current_version",
                ids(workspaceId, id),
                versionMapper,
            ).singleOrNull()

    /** The DRAFT's detail, or null when none exists. */
    fun findDraft(
        workspaceId: UUID,
        id: UUID,
    ): ArtifactVersionDetail? =
        jdbc.query("${sql.selectDetail} AND s.id = :id AND v.status = 'DRAFT'", ids(workspaceId, id), detail).singleOrNull()

    /** One version's detail (no body), any status. */
    fun findVersionDetail(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): ArtifactVersionDetail? =
        jdbc
            .query(
                "${sql.selectDetail} AND s.id = :id AND v.version = :version",
                ids(workspaceId, id) + ("version" to version),
                detail,
            ).singleOrNull()

    /** The WORKING version (versioning §7.1): the DRAFT when one exists, else the current version. */
    fun findWorking(
        workspaceId: UUID,
        id: UUID,
    ): ArtifactVersion<B>? = findDraft(workspaceId, id)?.let { findVersion(workspaceId, id, it.version) } ?: findCurrent(workspaceId, id)

    /** Every version's detail, newest first. */
    fun listVersions(
        workspaceId: UUID,
        id: UUID,
    ): List<ArtifactVersionDetail> = jdbc.query("${sql.selectDetail} AND s.id = :id ORDER BY v.version DESC", ids(workspaceId, id), detail)

    /** True while the artifact holds a DRAFT or a RELEASED version — the derived ACTIVE status (versioning §3.2). */
    fun isLive(
        workspaceId: UUID,
        id: UUID,
    ): Boolean = jdbc.queryForObject(sql.isLive, ids(workspaceId, id), Boolean::class.java) == true

    /**
     * Every name holding a DRAFT, across ALL workspaces — the authoring-disabled boot check's evidence (versioning
     * §5.5; `AuthoringStartupCheck` gains the two families in L1b), the parameter-set twin.
     */
    fun findAllDraftNames(): List<String> = jdbc.query(sql.allDraftNames, emptyMap<String, Any>()) { rs, _ -> rs.getString("name") }

    /** One tree level's direct sub-folders — a bounded range scan led by the per-workspace name uniqueness. */
    fun listChildFolders(
        workspaceId: UUID,
        prefix: String?,
        limit: Int = MAX_PAGE_LIMIT,
    ): List<ArtifactFolder> =
        jdbc.query(sql.childFolders, treeParams(workspaceId, prefix) + ("limit" to limit.coerceIn(1, MAX_PAGE_LIMIT + 1))) { rs, _ ->
            val segment = rs.getString("segment")
            ArtifactFolder(if (prefix.isNullOrEmpty()) segment else "$prefix/$segment", segment, rs.getInt("artifact_count"))
        }

    /** One tree level's direct artifacts, at their WORKING-OR-CURRENT listing version (D55). */
    fun listChildren(
        workspaceId: UUID,
        prefix: String?,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): List<ArtifactVersion<B>> = jdbc.query(sql.childArtifacts, treeParams(workspaceId, prefix) + paging(offset, limit), versionMapper)

    /** The truthful total of [listChildren] — the same predicate, no paging. */
    fun countChildren(
        workspaceId: UUID,
        prefix: String?,
    ): Int = checkNotNull(jdbc.queryForObject(sql.countChildren, treeParams(workspaceId, prefix), Int::class.java))

    /** The FLAT listing (#312's shape): every live artifact at its LISTED version, no level clause. */
    fun listAll(
        workspaceId: UUID,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): List<ArtifactVersion<B>> = jdbc.query(sql.listAll, mapOf("workspaceId" to workspaceId) + paging(offset, limit), versionMapper)

    /** The truthful total of [listAll]. */
    fun countAll(workspaceId: UUID): Int =
        checkNotNull(jdbc.queryForObject(sql.countAll, mapOf("workspaceId" to workspaceId), Int::class.java))

    /**
     * The name search (#399): every live artifact whose name, display name or description contains [query] — literally
     * (its `\`, `%` and `_` escaped) and case-insensitively — at its LISTED version, by name.
     */
    fun search(
        workspaceId: UUID,
        query: String,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): List<ArtifactVersion<B>> = jdbc.query(sql.search, searchParams(workspaceId, query) + paging(offset, limit), versionMapper)

    /** The truthful total of [search]. */
    fun countSearch(
        workspaceId: UUID,
        query: String,
    ): Int = checkNotNull(jdbc.queryForObject(sql.countSearch, searchParams(workspaceId, query), Int::class.java))

    /**
     * #580 + #581, ONE filtered read (#597) — the catalog `lifecycle` filter for both kinds: [bucket]'s members, the
     * inventory's rule in place of the live artifacts ([ArtifactSql.listIn]), matching [query] when given — literally,
     * as [search] — each row at [ArtifactSql.bucketListedVersion], rows and truthful total from the same scope.
     * [names] non-null is a narrowed lens: those names only, over RELEASED versions only, each row at a RELEASED
     * version, the search reading the selected version's own metadata rather than the index row's (#581's rule);
     * empty reads nothing.
     */
    fun listIn(
        workspaceId: UUID,
        bucket: LifecycleBucket,
        names: Set<String>?,
        query: String?,
        offset: Int = 0,
        limit: Int = DEFAULT_PAGE_LIMIT,
    ): ArtifactPage<B> {
        if (names?.isEmpty() == true) return ArtifactPage(emptyList(), 0)
        val narrowed = names != null
        val searching = query != null
        val params = bucketParams(workspaceId, names, query)
        val rows =
            jdbc.query(
                sql.listIn(bucket, narrowed = narrowed, searching = searching),
                params + paging(offset, limit),
                versionMapper,
            )
        val total =
            checkNotNull(
                jdbc.queryForObject(sql.countIn(bucket, narrowed = narrowed, searching = searching), params, Int::class.java),
            )
        return ArtifactPage(rows, total)
    }

    /** Every [search] match's id, unpaged — the narrowing lens's input. */
    fun searchIds(
        workspaceId: UUID,
        query: String,
    ): Set<UUID> =
        jdbc
            .queryForList(sql.searchIds, searchParams(workspaceId, query), UUID::class.java)
            .map { requireNotNull(it) { "artifacts.id is the primary key" } }
            .toSet()

    /**
     * Every live artifact that HAS a current RELEASED version — the promoter lens's input
     * (versioning §10.2); the status travels (#563).
     */
    fun findCurrentVersions(workspaceId: UUID): List<CurrentArtifactVersion> =
        jdbc.query(sql.currentVersions, mapOf("workspaceId" to workspaceId)) { rs, _ ->
            CurrentArtifactVersion(
                id = rs.getObject("id", UUID::class.java),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                version = rs.getInt("version"),
                bodyHash = rs.getString("body_hash"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
            )
        }

    /**
     * #523 (promotion-tree-walk R10, §A) — the stored-release read: one row per artifact of this kind with at least one RELEASED version
     * (identity, name, display name, the highest RELEASED number and hash, the pointer word), ONE statement whatever the
     * number of objects. On a target it fills the inventory's `stored_releases`; on a source it is the source projection.
     */
    fun findStoredReleases(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseRow> =
        StoredReleaseSql.rows(
            jdbc.query(sql.storedReleases.grouped, mapOf("workspaceId" to workspaceId)) { rs, _ -> StoredReleaseSql.row(rs, progress) },
            progress,
        )

    /** #523 — the RELEASED numbers of one artifact of this kind, ascending, each with its stored hash and the name it bears (§B). */
    fun findReleasedVersions(
        workspaceId: UUID,
        id: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> =
        jdbc.query(
            sql.storedReleases.releasesOfOne,
            mapOf("workspaceId" to workspaceId, "id" to id),
        ) { rs, _ -> StoredReleaseSql.release(rs, progress) }

    /** The hash the database would store for [body] — the import's recompute guard (versioning §9.2). */
    fun computeBodyHash(body: B): String =
        checkNotNull(jdbc.queryForObject("SELECT ${ArtifactSql.HASH_EXPR}", mapOf("bodyJson" to codec.write(body)), String::class.java))

    // ---- writes ---------------------------------------------------------------------------------------

    /**
     * Creates [id] and its version 1 — DRAFT with a NULL pointer for an authoring create (D55), RELEASED with the
     * pointer at 1 for a seed ([lifecycle] is required: a missed create path is a compile error).
     *
     * @throws DatapipelinesException `*.validation.name_taken` (409) for a name the workspace holds; `*.import.id_taken`
     *   for an id the server holds (C29).
     */
    @Suppress("LongParameterList") // the artifact's identity, its body and the three stamps of a create
    fun create(
        workspaceId: UUID,
        id: UUID,
        name: String,
        body: B,
        actor: UUID,
        lifecycle: CreateLifecycle,
        via: WriteSurface,
    ): ArtifactVersionDetail =
        mappingUniqueViolations(name, id) {
            jdbc
                .query(
                    if (lifecycle == CreateLifecycle.DRAFT) sql.insertDraft else sql.insertReleased,
                    writeParams(workspaceId, id, body, actor) +
                        mapOf("name" to name, "via" to via.wire, "version" to 1, "releasedAt" to null),
                    detail,
                ).single()
        }

    /**
     * Draft create — copy-on-write from the CURRENT RELEASED version (versioning §5.1). Answers the RELEASED detail
     * when the content is identical (the no-op arm); null when the precondition failed.
     */
    @Suppress("LongParameterList") // the draft's identity, body, precondition and two stamps
    fun createDraft(
        workspaceId: UUID,
        id: UUID,
        body: B,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): ArtifactVersionDetail? =
        mappingDraftRace(workspaceId, id) {
            jdbc
                .query(
                    sql.createDraft,
                    writeParams(workspaceId, id, body, actor) + mapOf("expectedHash" to expectedHash, "via" to via.wire),
                    detail,
                ).singleOrNull()
        }

    /** Draft write in place (versioning §5.2), hash-preconditioned; null when no DRAFT matched [expectedHash]. */
    @Suppress("LongParameterList") // the draft's identity, body, precondition and two stamps
    fun writeDraft(
        workspaceId: UUID,
        id: UUID,
        body: B,
        expectedHash: String,
        actor: UUID,
        via: WriteSurface,
    ): ArtifactVersionDetail? =
        jdbc
            .query(
                sql.writeDraft,
                writeParams(workspaceId, id, body, actor) + mapOf("expectedHash" to expectedHash, "via" to via.wire),
                detail,
            ).singleOrNull()

    /** Release (versioning §5.3): the DRAFT at [expectedHash] flips, the pointer moves, the index adopts its metadata. */
    fun releaseDraft(
        workspaceId: UUID,
        id: UUID,
        expectedHash: String,
        actor: UUID,
    ): ArtifactVersionDetail? =
        jdbc.query(sql.release, ids(workspaceId, id) + mapOf("expectedHash" to expectedHash, "actor" to actor), detail).singleOrNull()

    /**
     * Purge the DRAFT (versioning §5.4): hard-deleted (the only row that references a version — test evidence —
     * cascades). The sole version takes the entity; a draft that had become the pointer moves it. The answer is
     * the purge's scope (#372): [Purged.Entity] when the version count hit zero, [Purged.Version] otherwise.
     * Null when no DRAFT matched.
     */
    fun purgeDraft(
        workspaceId: UUID,
        id: UUID,
        expectedHash: String?,
        draftEligible: Boolean,
    ): Purged? {
        val params = ids(workspaceId, id) + mapOf("expectedHash" to expectedHash, "draftEligible" to draftEligible)
        val purged =
            jdbc.query(sql.purgeDraft(expectedHash != null), params) { rs, _ -> rs.getInt("version") }.singleOrNull() ?: return null
        if (checkNotNull(jdbc.queryForObject(sql.versionCount, ids(workspaceId, id), Int::class.java)) == 0) {
            deleteEntity(workspaceId, id)
            return Purged.Entity
        }
        jdbc.update(sql.pointerFallback, params + ("version" to purged))
        jdbc.update(sql.reindex, params)
        return Purged.Version
    }

    /** Discard a RELEASED version (versioning §3.1): stamps, pointer fallback when it WAS the pointer. Null when it was not RELEASED. */
    fun discardVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        actor: UUID,
        draftEligible: Boolean,
    ): VersionMoved? {
        val params = ids(workspaceId, id) + mapOf("version" to version, "actor" to actor, "draftEligible" to draftEligible)
        return jdbc.query(sql.discard, params, moved).singleOrNull()?.also { jdbc.update(sql.reindex, params) }
    }

    /** Restore a DISCARDED version to RELEASED; the pointer moves only above-current-or-NULL (D60). */
    fun restoreVersion(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): VersionMoved? {
        val params = ids(workspaceId, id) + ("version" to version)
        return jdbc.query(sql.restore, params, moved).singleOrNull()?.also { jdbc.update(sql.reindex, params) }
    }

    /** Manual switch (D60): the pointer names [version] when it is live and posture-eligible; the pair otherwise null. */
    fun switchCurrent(
        workspaceId: UUID,
        id: UUID,
        version: Int,
        draftEligible: Boolean,
    ): PointerMove? {
        val params = ids(workspaceId, id) + mapOf("version" to version, "draftEligible" to draftEligible)
        return jdbc
            .query(
                sql.switch,
                params,
            ) { rs, _ -> pointerOf(rs) }
            .singleOrNull()
            ?.also { jdbc.update(sql.reindex, params) }
    }

    /** Deletes the index row (versions cascade). True when a row went. */
    fun deleteEntity(
        workspaceId: UUID,
        id: UUID,
    ): Boolean = jdbc.update(sql.deleteEntity, ids(workspaceId, id)) > 0

    /** Import onto a NEW artifact (versioning §9.2): the exported [id] kept, the version RELEASED at its EXACT number. */
    @Suppress("LongParameterList") // the exported identity, the version and the three stamps of an import
    fun importNew(
        workspaceId: UUID,
        id: UUID,
        name: String,
        body: B,
        version: Int,
        releasedAt: Instant?,
        actor: UUID,
    ): ArtifactVersionDetail =
        mappingUniqueViolations(name, id) {
            jdbc
                .query(
                    sql.insertReleased,
                    writeParams(workspaceId, id, body, actor) +
                        mapOf(
                            "name" to name,
                            "via" to WriteSurface.SESSION.wire,
                            "version" to version,
                            "releasedAt" to releasedAt?.let(Timestamp::from),
                        ),
                    detail,
                ).single()
        }

    /** Import onto an EXISTING artifact: RELEASED at [version] (or `max + 1`); the pointer moves ONLY when NULL. Null when taken. */
    @Suppress("LongParameterList") // the target, the version and the three stamps of an import
    fun insertReleased(
        workspaceId: UUID,
        id: UUID,
        body: B,
        version: Int?,
        releasedAt: Instant?,
        actor: UUID,
    ): ArtifactVersionDetail? {
        val params =
            writeParams(workspaceId, id, body, actor) + mapOf("version" to version, "releasedAt" to releasedAt?.let(Timestamp::from))
        return jdbc.query(sql.insertReleasedVersion, params, detail).singleOrNull()?.also { jdbc.update(sql.reindex, params) }
    }

    /**
     * #523 (promotion-tree-walk R7.4, O13) — a step's NEW artifact row: the exported [id] kept, no pointer, no version yet;
     * the step's version rows and its pointer follow. The import ROUTE keeps `importNew` and `insertReleased` byte for byte.
     */
    fun createStepObject(
        workspaceId: UUID,
        id: UUID,
        name: String,
        body: B,
        actor: UUID,
    ) {
        mappingUniqueViolations(name, id) {
            jdbc.update(sql.stepNew, writeParams(workspaceId, id, body, actor) + mapOf("name" to name))
        }
    }

    /** #523 (R7.4 (iii)) — one RELEASED version row at its exact number and nothing else. Null when the number is taken. */
    fun insertStepVersion(
        workspaceId: UUID,
        id: UUID,
        body: B,
        version: Int,
        releasedAt: Instant?,
        actor: UUID,
    ): ArtifactVersionDetail? =
        jdbc
            .query(
                sql.stepInsertVersion,
                writeParams(workspaceId, id, body, actor) + mapOf("version" to version, "releasedAt" to releasedAt?.let(Timestamp::from)),
                detail,
            ).singleOrNull()

    /** #523 (O13) — the step's pointer: set to [version] only when there is none; the index row then adopts that body. */
    fun setStepPointer(
        workspaceId: UUID,
        id: UUID,
        version: Int,
    ): Boolean {
        val params = mapOf("id" to id, "workspaceId" to workspaceId, "version" to version)
        val set = jdbc.update(sql.stepPointer, params) == 1
        if (set) jdbc.update(sql.reindex, params)
        return set
    }

    /** The §4.2 conflict `details`: the current hash, status and author — what the caller rebases on. */
    fun conflictDetails(current: ArtifactVersionDetail?): Map<String, Any?> =
        mapOf(
            "current_body_hash" to (current?.bodyHash ?: ""),
            "current_status" to (current?.status?.name ?: "UNKNOWN"),
            "updated_by" to (current?.updatedBy?.toString() ?: ""),
            "updated_at" to (current?.updatedAt?.toString() ?: ""),
        )

    // ---- plumbing -------------------------------------------------------------------------------------

    private fun ids(
        workspaceId: UUID,
        id: UUID,
    ): Map<String, Any?> = mapOf("id" to id, "workspaceId" to workspaceId)

    private fun paging(
        offset: Int,
        limit: Int,
    ): Map<String, Any?> = mapOf("limit" to limit.coerceIn(1, MAX_PAGE_LIMIT + 1), "offset" to maxOf(0, offset))

    private fun searchParams(
        workspaceId: UUID,
        query: String,
    ): Map<String, Any?> = mapOf("workspaceId" to workspaceId, "pattern" to "%${escapeLike(query)}%")

    private fun bucketParams(
        workspaceId: UUID,
        names: Set<String>?,
        query: String?,
    ): Map<String, Any?> =
        buildMap {
            put("workspaceId", workspaceId)
            names?.let { put("names", it) }
            query?.let { put("pattern", "%${escapeLike(it)}%") }
        }

    private fun writeParams(
        workspaceId: UUID,
        id: UUID,
        body: B,
        actor: UUID,
    ): Map<String, Any?> =
        ids(workspaceId, id) +
            mapOf(
                "bodyJson" to codec.write(body),
                "displayName" to codec.displayName(body),
                "description" to codec.description(body).orEmpty(),
                "actor" to actor,
            )

    private fun treeParams(
        workspaceId: UUID,
        prefix: String?,
    ): Map<String, Any?> =
        mapOf(
            "workspaceId" to workspaceId,
            "namePattern" to if (prefix.isNullOrEmpty()) "%" else "${escapeLike(prefix)}/%",
            "cutFrom" to if (prefix.isNullOrEmpty()) 1 else prefix.length + 2,
        )

    /** The name UNIQUE → `name_taken` (409); the id PK → `import.id_taken` (C29) — the constraint is the only atomic authority. */
    private fun <T> mappingUniqueViolations(
        name: String,
        id: UUID,
        block: () -> T,
    ): T =
        try {
            block()
        } catch (e: DuplicateKeyException) {
            val cause = e.mostSpecificCause.message.orEmpty()
            when {
                kind.nameConstraint in cause -> {
                    throw DatapipelinesException(
                        codes.nameTaken,
                        "A ${kind.noun} named '${name.safeEcho()}' already exists in this workspace.",
                        mapOf("name" to name.safeEcho()),
                        e,
                    )
                }

                kind.idConstraint in cause -> {
                    throw DatapipelinesException(
                        codes.idTaken,
                        "A ${kind.noun} with id $id already exists on this server — ids are never re-issued (C29).",
                        mapOf("reason" to "id_taken", "id" to id.toString()),
                        e,
                    )
                }

                else -> {
                    throw e
                }
            }
        }

    /**
     * The first-writer race → `version.conflict` carrying the WINNER's state (versioning §3.3). Both writers allocate
     * `max(version) + 1`, so the loser usually collides on the version PRIMARY KEY before the one-draft index — either
     * constraint is the same race (the parameter-set forced race's finding).
     *
     * Inside the writer guard's transaction (#517) the statement runs under a savepoint, so the winner read still answers.
     */
    private fun <T> mappingDraftRace(
        workspaceId: UUID,
        id: UUID,
        block: () -> T,
    ): T =
        try {
            RaceSavepoint.attempt(jdbc.jdbcTemplate, block)
        } catch (e: DuplicateKeyException) {
            val cause = e.mostSpecificCause.message.orEmpty()
            if (kind.draftIndex !in cause && kind.versionKey !in cause) throw e
            throw DatapipelinesException(
                codes.versionConflict,
                "The ${kind.noun} was modified by someone else after you loaded it.",
                conflictDetails(findDraft(workspaceId, id)),
                e,
            )
        }

    private val record =
        RowMapper { rs: ResultSet, _: Int ->
            ArtifactRecord(
                id = rs.getObject("id", UUID::class.java),
                workspaceId = rs.getObject("workspace_id", UUID::class.java),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                description = rs.getString("description"),
                currentVersion = rs.getObject("current_version") as Int?,
                createdAt = checkNotNull(rs.instant("created_at")),
                updatedAt = checkNotNull(rs.instant("updated_at")),
                createdBy = rs.getObject("created_by", UUID::class.java),
            )
        }

    private val detail = RowMapper { rs: ResultSet, _: Int -> detailOf(rs) }

    /** A discard/restore row: the touched version's detail beside the pointer pair its statement answered (#372). */
    private val moved = RowMapper { rs: ResultSet, _: Int -> movedOf(rs) }

    private val versionMapper = RowMapper { rs: ResultSet, _: Int -> versionOf(rs, ReadProgress.NONE) }

    /**
     * One version row. #523 r12 (owner ruling 2026-12-03): one unit of [progress] per row, and the body's column read and
     * decode finish as a unit between two clock reads ([ReadProgress.check]); [ReadProgress.NONE] for every other read.
     */
    private fun versionOf(
        rs: ResultSet,
        progress: ReadProgress,
    ): ArtifactVersion<B> {
        progress.unit()
        val record =
            ArtifactRecord(
                id = rs.getObject("id", UUID::class.java),
                workspaceId = rs.getObject("workspace_id", UUID::class.java),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                description = rs.getString("description"),
                currentVersion = rs.getObject("current_version") as Int?,
                createdAt = checkNotNull(rs.instant("set_created_at")),
                updatedAt = checkNotNull(rs.instant("set_updated_at")),
                createdBy = rs.getObject("set_created_by", UUID::class.java),
            )
        val detail = detailOf(rs)
        progress.check()
        val body = codec.read(rs.getString("body_json"))
        progress.check()
        return ArtifactVersion(record = record, detail = detail, body = body)
    }

    private fun detailOf(rs: ResultSet) =
        ArtifactVersionDetail(
            artifactId = rs.getObject("artifact_id", UUID::class.java),
            version = rs.getInt("version"),
            status = PipelineVersionStatus.fromWire(rs.getString("status")),
            bodyHash = rs.getString("body_hash"),
            createdAt = checkNotNull(rs.instant("created_at")),
            createdBy = rs.getObject("created_by", UUID::class.java),
            releasedAt = rs.instant("released_at"),
            releasedBy = rs.getObject("released_by", UUID::class.java),
            discardedAt = rs.instant("discarded_at"),
            discardedBy = rs.getObject("discarded_by", UUID::class.java),
            updatedBy = rs.getObject("updated_by", UUID::class.java),
            updatedAt = rs.instant("updated_at"),
            createdVia = rs.getString("created_via"),
            updatedVia = rs.getString("updated_via"),
        )

    /** The pointer pair the discard/restore/switch statements return; NULL reads as null (D60's ∅). */
    private fun pointerOf(rs: ResultSet) = PointerMove(rs.getObject("pointer_before") as Int?, rs.getObject("pointer_after") as Int?)

    private fun movedOf(rs: ResultSet) = VersionMoved(detailOf(rs), pointerOf(rs))

    private fun ResultSet.instant(column: String): Instant? = getObject(column, OffsetDateTime::class.java)?.toInstant()

    companion object {
        const val DEFAULT_PAGE_LIMIT = 50
        const val MAX_PAGE_LIMIT = 200

        private fun escapeLike(term: String): String = term.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
    }
}

/** `visualizations` / `visualization_versions` (V42) — and the [VisualizationPins] the dashboard validator reads. */
class VisualizationRepository(
    jdbc: NamedParameterJdbcTemplate,
) : ArtifactRepository<VisualizationBody>(jdbc, ArtifactKind.VISUALIZATION, BodyCodec.Visualization) {
    private val inverse = ArtifactInverseQueries(jdbc, ArtifactKind.VISUALIZATION)

    /**
     * #877 §B — the bounded inverse arm template ← visualization: one page of the stored `transform.template` pins naming
     * template [InverseRequest.targetKey] (at [InverseRequest.targetVersion] when given), in the inverse total order,
     * `limit + 1` rows. The ONE definition [ArtifactDependents.visualizationsPinningTemplate] and the provider arm share.
     */
    fun findTemplatePinOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.objectPin(request, ArtifactInverseQueries.TRANSFORM_TEMPLATE, ArtifactInverseQueries.TRANSFORM_TEMPLATE_PATH)

    /**
     * Recently updated over admitted versions. RecentSource's GREATEST covers draft-only writes,
     * restore's parent-only clock and imports with historic release stamps; a narrowed lens uses
     * RELEASED rows and their release clock alone, so hidden drafts cannot reorder the list.
     */
    fun recent(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
    ): List<co.datapipelines.pipeline.RecentRow> =
        co.datapipelines.pipeline.RecentSource
            .recent(jdbc, co.datapipelines.pipeline.NavigationFamily.VISUALIZATIONS, workspaceId, lens)

    /**
     * #873 R1 — the provider's batch read: the exact versions [keys] name (any status) each with its LATEST test run's
     * stored facts ([LatestRunFacts], null when it has none; the order of `TestRunRepository.latestRun`), in ONE
     * statement — the graph's `evidence_ready` is classified from stored evidence, never by running anything.
     */
    fun findVersionsWithLatestRun(
        workspaceId: UUID,
        keys: Collection<Pair<String, Int>>,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<Pair<ArtifactVersion<VisualizationBody>, LatestRunFacts?>> =
        findVersionsByNameJoined(
            workspaceId,
            keys,
            columns = "lr.status AS latest_run_status, lr.body_hash AS latest_run_body_hash, lr.expires_at AS latest_run_expires_at",
            progress = progress,
            lateral =
                "LEFT JOIN LATERAL (SELECT r.status, r.body_hash, r.expires_at FROM visualization_test_runs r" +
                    " WHERE r.visualization_id = x.id AND r.version = x.version ORDER BY r.started_at DESC, r.id DESC LIMIT 1) lr ON TRUE",
        ) { rs ->
            rs.getString("latest_run_status")?.let { status ->
                LatestRunFacts(
                    TestRunStatus.valueOf(status),
                    rs.getString("latest_run_body_hash"),
                    rs.getObject("latest_run_expires_at", OffsetDateTime::class.java).toInstant(),
                )
            }
        }

    /** The pinned visualization version a dashboard names, by name within the workspace; null when absent. */
    val pins: VisualizationPins =
        VisualizationPins { workspaceId, ref ->
            findRecordByName(workspaceId, ref.name)?.let { record ->
                findVersion(workspaceId, record.id, ref.version)?.let { PinnedVisualization(it.detail.status, it.body) }
            }
        }
}

/** `dashboards` / `dashboard_versions` (V42) — and the pin scan the visualization lifecycle's purge and discard guards read. */
class DashboardRepository(
    jdbc: NamedParameterJdbcTemplate,
) : ArtifactRepository<DashboardBody>(jdbc, ArtifactKind.DASHBOARD, BodyCodec.Dashboard) {
    private val inverse = ArtifactInverseQueries(jdbc, ArtifactKind.DASHBOARD)

    /**
     * #877 §B — the bounded inverse arm pipeline ← dashboard: one page of the stored `sources[i].pipeline` pins naming
     * pipeline [InverseRequest.targetKey], `limit + 1` rows. [ArtifactDependents.dashboardsPinningPipeline] pages it.
     */
    fun findPipelinePinOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.arrayPin(request, ArtifactInverseQueries.SOURCES, ArtifactInverseQueries.SOURCE_PIPELINE)

    /**
     * #877 §B — the bounded inverse arm parameter set ← dashboard: one page of the stored `parameter_set` pins naming
     * set [InverseRequest.targetKey], `limit + 1` rows. [ArtifactDependents.dashboardsPinningParameterSet] pages it.
     */
    fun findParameterSetPinOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.objectPin(request, ArtifactInverseQueries.PARAMETER_SET, ArtifactInverseQueries.PARAMETER_SET_PATH)

    /**
     * #877 §B — the bounded inverse arm visualization ← dashboard: one page of the stored
     * `visualizations[i].visualization` pins naming visualization [InverseRequest.targetKey], `limit + 1` rows.
     * [livePinsOf] pages it.
     */
    fun findVisualizationPinOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.arrayPin(request, ArtifactInverseQueries.VISUALIZATIONS, ArtifactInverseQueries.VISUALIZATION)

    /** One bounded page of dashboard versions pinning an exact template, or any version of its entity. */
    fun findLookupTemplateOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.objectPin(
            request,
            ArtifactInverseQueries.END_USER_LOOKUP_TEMPLATE,
            ArtifactInverseQueries.END_USER_LOOKUP_TEMPLATE_PATH,
            keyField = "id",
        )

    /** One bounded page of dashboard versions naming the datasource. */
    fun findLookupDatasourceOccurrences(request: InverseRequest): List<InverseRow> =
        inverse.namePin(request, ArtifactInverseQueries.END_USER_LOOKUP_DATASOURCE, ArtifactInverseQueries.END_USER_LOOKUP_DATASOURCE_PATH)

    /** #580 — the Dashboards overview's Recently updated list under the caller's workspace and version lens. */
    fun recent(
        workspaceId: UUID,
        lens: co.datapipelines.pipeline.ReadLens,
        limit: Int = co.datapipelines.pipeline.RecentSource.DEFAULT_LIMIT,
    ): List<co.datapipelines.pipeline.RecentRow> =
        co.datapipelines.pipeline.RecentSource
            .recent(jdbc, co.datapipelines.pipeline.NavigationFamily.DASHBOARDS, workspaceId, lens, limit)

    /**
     * The LIVE (DRAFT or RELEASED) dashboard versions that pin visualization [name] — at [version], or at any
     * version when null — as `name@version` (the design record §4.2: purge and discard guards keep referenced
     * releases). #877: paged to exhaustion over [findVisualizationPinOccurrences] — the arm's one definition — and
     * collapsed per dashboard version (two placements of one pin answer once, as the containment probe did), sorted.
     */
    fun livePinsOf(
        workspaceId: UUID,
        name: String,
        version: Int?,
    ): List<String> =
        InverseSql
            .exhaust(InverseSql.EXHAUST_PAGE) { after ->
                findVisualizationPinOccurrences(
                    InverseRequest(workspaceId, name, version, InverseScope.LIVE, after, InverseSql.EXHAUST_PAGE),
                )
            }.map { "${it.dependentName}@${it.dependentVersion}" }
            .distinct()
            .sorted()

    /**
     * [livePinsOf] for MANY visualization names in ONE statement (#331): every LIVE version's pin
     * occurrences naming one of [names], as `pinned visualization name -> pinning `name@version``.
     * The names are a bind list (`IN`), never concatenated; the DISTINCT collapses a dashboard that
     * places the same pin twice — the containment probe answered it once, so does this.
     */
    fun livePinsOfAll(
        workspaceId: UUID,
        names: Collection<String>,
    ): Map<String, List<String>> {
        if (names.isEmpty()) return emptyMap()
        val rows =
            jdbc.query(
                """
                SELECT DISTINCT pin -> 'visualization' ->> 'name' AS pinned_name,
                       s.name || '@' || v.version AS pinned_by
                  FROM dashboard_versions v JOIN dashboards s ON s.id = v.dashboard_id
                 CROSS JOIN LATERAL jsonb_array_elements(v.body_json -> 'visualizations') pin
                 WHERE s.workspace_id = :workspaceId AND v.status IN ('DRAFT', 'RELEASED')
                   AND pin -> 'visualization' ->> 'name' IN (:names)
                 ORDER BY 2
                """.trimIndent(),
                mapOf("workspaceId" to workspaceId, "names" to names),
            ) { rs, _ -> rs.getString("pinned_name") to rs.getString("pinned_by") }
        return rows.groupBy({ it.first }, { it.second })
    }

    /**
     * The page's pins under a NARROWING lens' source query (#331): the current RELEASED dashboards'
     * pin occurrences naming one of [names], as plain rows — the LENS filters the dashboard names
     * afterwards (in memory, the house `through` shape), so the statement count stays ONE whatever
     * the lens admits.
     */
    fun currentPinsOfAll(
        workspaceId: UUID,
        names: Collection<String>,
    ): List<CurrentPinRow> {
        if (names.isEmpty()) return emptyList()
        return jdbc.query(
            """
            SELECT DISTINCT s.name AS dashboard_name, v.version AS dashboard_version,
                   pin -> 'visualization' ->> 'name' AS pinned_name
              FROM dashboards s
              JOIN dashboard_versions v ON v.dashboard_id = s.id AND v.version = s.current_version
              CROSS JOIN LATERAL jsonb_array_elements(v.body_json -> 'visualizations') pin
             WHERE s.workspace_id = :workspaceId AND v.status = 'RELEASED'
               AND pin -> 'visualization' ->> 'name' IN (:names)
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId, "names" to names),
        ) { rs, _ ->
            CurrentPinRow(rs.getString("dashboard_name"), rs.getInt("dashboard_version"), rs.getString("pinned_name"))
        }
    }

    /**
     * The current RELEASED dashboards' promotion projection (#330), ONE statement: the identity
     * [CurrentArtifactVersion] carries plus the two NAME lists the lens derivation reads out of the
     * body — the pinned visualization names and the source pipeline names. The body itself is never
     * loaded; the JSON paths are read inside the statement and parsed off the returned jsonb text.
     */
    fun findCurrentPinsAndSources(workspaceId: UUID): List<DashboardCurrentPins> =
        jdbc.query(
            """
            SELECT s.id, s.name, s.display_name, v.version, v.body_hash, v.status,
                   COALESCE(v.body_json -> 'sources', '[]'::jsonb)::TEXT AS sources,
                   COALESCE(v.body_json -> 'visualizations', '[]'::jsonb)::TEXT AS pins
              FROM dashboards s
              JOIN dashboard_versions v ON v.dashboard_id = s.id AND v.version = s.current_version
             WHERE s.workspace_id = :workspaceId AND v.status = 'RELEASED'
             ORDER BY s.name
            """.trimIndent(),
            mapOf("workspaceId" to workspaceId),
        ) { rs, _ ->
            DashboardCurrentPins(
                id = rs.getObject("id", UUID::class.java),
                name = rs.getString("name"),
                displayName = rs.getString("display_name"),
                version = rs.getInt("version"),
                bodyHash = rs.getString("body_hash"),
                status = PipelineVersionStatus.fromWire(rs.getString("status")),
                sourcePipelineNames = namesOf(rs.getString("sources")) { it.path("pipeline").path("name") },
                pinnedVisualizationNames = namesOf(rs.getString("pins")) { it.path("visualization").path("name") },
            )
        }

    /**
     * Every dashboard of every workspace not deleted (a deactivated one may come back) at its LISTED version (the
     * pointer, else — never released — the draft), with its body — the boot scan's evidence (#762:
     * `AuthoringStartupCheck` warns of a saved dashboard needing more distinct executions than this instance can ever
     * admit). Cross-workspace by design, like [findAllDraftNames]: it feeds a SERVER log line, never a response. A
     * stored body the codec cannot read is listed with a null body.
     */
    fun findAllListed(): List<ListedDashboard> =
        jdbc.query(
            """
            SELECT w.name AS workspace_name, s.name, v.version, v.body_json::TEXT AS body_json
              FROM dashboards s
              JOIN workspaces w ON w.id = s.workspace_id
              JOIN dashboard_versions v ON v.dashboard_id = s.id
               AND v.version = COALESCE(
                       s.current_version,
                       (SELECT MAX(d.version) FROM dashboard_versions d WHERE d.dashboard_id = s.id AND d.status = 'DRAFT'))
             WHERE w.is_deleted = FALSE
             ORDER BY w.name, s.name
            """.trimIndent(),
            emptyMap<String, Any>(),
        ) { rs, _ ->
            ListedDashboard(
                workspaceName = rs.getString("workspace_name"),
                name = rs.getString("name"),
                version = rs.getInt("version"),
                body = runCatching { BodyCodec.Dashboard.read(rs.getString("body_json")) }.getOrNull(),
            )
        }

    /** The `name` strings of [json]'s array elements, read at [at]; a malformed stored array reads as none. */
    private fun namesOf(
        json: String,
        at: (JsonNode) -> JsonNode,
    ): List<String> =
        runCatching { ArtifactJson.mapper.readTree(json) }
            .getOrNull()
            ?.takeIf(JsonNode::isArray)
            ?.mapNotNull { element -> at(element).asText(null) }
            ?: emptyList()

    /** One [currentPinsOfAll] row: the pinning dashboard by name and CURRENT version, and the pin it holds. */
    data class CurrentPinRow(
        val dashboardName: String,
        val dashboardVersion: Int,
        val pinnedName: String,
    )
}

/** One [DashboardRepository.findAllListed] row: a dashboard by workspace and name, at its listed version. */
data class ListedDashboard(
    val workspaceName: String,
    val name: String,
    val version: Int,
    /** Null when the stored body no longer reads — the scan skips it rather than refusing to boot. */
    val body: DashboardBody?,
)

/**
 * One current RELEASED dashboard's promotion projection (#330) — the identity fields of
 * [CurrentArtifactVersion] plus the two name lists the promoter-lens derivation reads out of the
 * body: which pipelines it sources and which visualizations it pins. The body is NOT loaded.
 */
data class DashboardCurrentPins(
    val id: UUID,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val status: PipelineVersionStatus,
    val sourcePipelineNames: List<String>,
    val pinnedVisualizationNames: List<String>,
) {
    /** The identity half, for the promotion page's dashboard rows (the shape `currentVersions` answered). */
    fun toCurrentVersion(): CurrentArtifactVersion =
        CurrentArtifactVersion(
            id = id,
            name = name,
            displayName = displayName,
            version = version,
            bodyHash = bodyHash,
            status = status,
        )
}
