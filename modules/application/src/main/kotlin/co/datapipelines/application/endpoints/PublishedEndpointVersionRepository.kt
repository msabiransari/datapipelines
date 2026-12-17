package co.datapipelines.application.endpoints

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.inverse.InverseRequest
import co.datapipelines.pipeline.inverse.InverseRow
import co.datapipelines.pipeline.inverse.InverseScope
import co.datapipelines.pipeline.inverse.InverseSql
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.pipeline.release.StoredReleaseVersion
import co.datapipelines.pipeline.release.Utf8Bytes
import co.datapipelines.typesystem.DatapipelinesException
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.util.UUID

/**
 * Persistence for `published_endpoint_versions` and the entity's `current_version` pointer (V58, metadata-db §4.13a,
 * dependency-graph record §24). Every statement is parameterised; no table or column name comes from input.
 *
 * Every write runs inside the caller's metadata transaction, AFTER the caller acquired the G0 writer protocol's
 * workspace guard (and the registry key when path absence matters) — this class takes only the class-4 entity row
 * lock ([lockEntity]) and never an advisory key of its own (#841 ledger premise 3: keys only through G0's entry).
 *
 * The body hash is computed by the DATABASE with [API_BODY_HASH_EXPR] on every write — a native save, the in-place
 * conversion and the receiver's import alike — so two writers can never hash one body two ways (record §5.3, A44).
 */
@Suppress("TooManyFunctions") // one statement per read or write of the version table; the promotion reads are its own six
class PublishedEndpointVersionRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    /** One version, or null. */
    fun find(
        endpointId: UUID,
        version: Int,
    ): PublishedEndpointVersion? =
        jdbc
            .query(
                "$SELECT_VERSION WHERE endpoint_id = :id AND version = :version",
                mapOf("id" to endpointId, "version" to version),
                MAPPER,
            ).singleOrNull()

    /** Every version of one API, newest first. */
    fun list(endpointId: UUID): List<PublishedEndpointVersion> =
        jdbc.query("$SELECT_VERSION WHERE endpoint_id = :id ORDER BY version DESC", mapOf("id" to endpointId), MAPPER)

    /** The working DRAFT, or null. */
    fun findDraft(endpointId: UUID): PublishedEndpointVersion? =
        jdbc.query("$SELECT_VERSION WHERE endpoint_id = :id AND status = 'DRAFT'", mapOf("id" to endpointId), MAPPER).singleOrNull()

    /**
     * The version the entity's `current_version` names — the ONE statement the serve path reads its pin with. It reads
     * the entity's new pointer column and the version row only, never the legacy `pipeline_id` / `timeout_seconds` /
     * `description` columns (record §24: serving never reads pipeline CURRENT, and nothing serves from the legacy
     * columns).
     */
    fun findCurrent(endpointId: UUID): PublishedEndpointVersion? =
        jdbc
            .query(
                """
                SELECT v.endpoint_id, v.version, v.status, v.pipeline_name, v.pipeline_version, v.timeout_seconds,
                       v.description, v.body_hash, v.created_at, v.created_by, v.released_at, v.released_by
                  FROM published_endpoints e
                  JOIN published_endpoint_versions v ON v.endpoint_id = e.id AND v.version = e.current_version
                 WHERE e.id = :id
                """.trimIndent(),
                mapOf("id" to endpointId),
                MAPPER,
            ).singleOrNull()

    /**
     * The version addressed by the API's immutable ROUTE — method and path, the release family's lookup key
     * ([EndpointRouteKey]) — workspace-scoped. ONE statement answers the version row and the entity's id, current
     * pointer and `is_enabled` (#902: the API node's operational fact rides this read, never a second statement). The
     * method is part of the predicate: sibling methods at one path are separate entities whose version numbers overlap,
     * so a path-only read would match several rows (#1037).
     */
    fun findByPath(
        workspaceId: UUID,
        pathPattern: String,
        version: Int,
        method: EndpointMethod = EndpointMethod.GET,
    ): Pair<EntityRead, PublishedEndpointVersion>? =
        jdbc
            .query(
                """
                SELECT e.id AS entity_id, e.current_version AS entity_current, e.is_enabled AS entity_enabled,
                       v.endpoint_id, v.version, v.status,
                       v.pipeline_name, v.pipeline_version, v.timeout_seconds, v.description, v.body_hash, v.created_at,
                       v.created_by, v.released_at, v.released_by
                  FROM published_endpoints e
                  JOIN published_endpoint_versions v ON v.endpoint_id = e.id
                 WHERE e.workspace_id = :ws AND e.path_pattern = :path AND e.method = :method AND v.version = :version
                """.trimIndent(),
                mapOf("ws" to workspaceId, "path" to pathPattern, "method" to method.name, "version" to version),
            ) { rs, n ->
                val entity =
                    EntityRead(
                        endpointId = rs.getObject("entity_id", UUID::class.java),
                        currentVersion = rs.getInt("entity_current").takeUnless { rs.wasNull() },
                        enabled = rs.getBoolean("entity_enabled"),
                    )
                entity to requireNotNull(MAPPER.mapRow(rs, n)) { "the version mapper answers a row" }
            }.singleOrNull()

    /** The entity as [findByPath] reads it for a release node: its id, current pointer and `is_enabled` (#902). */
    data class EntityRead(
        val endpointId: UUID,
        val currentVersion: Int?,
        val enabled: Boolean,
    )

    /** An entity's id and its current pointer, as read for a release node. */
    data class EntityPointer(
        val endpointId: UUID,
        val currentVersion: Int?,
    )

    /**
     * Class-4 lock (record §15.1): the entity row `FOR UPDATE`, after the workspace guard; answers its current pointer,
     * or null when the entity does not exist (the caller's not-found).
     */
    fun lockEntity(endpointId: UUID): EntityPointer? =
        jdbc
            .query(
                "SELECT id, current_version FROM published_endpoints WHERE id = :id FOR UPDATE",
                mapOf("id" to endpointId),
            ) { rs, _ -> EntityPointer(rs.getObject("id", UUID::class.java), rs.getInt("current_version").takeUnless { rs.wasNull() }) }
            .singleOrNull()

    /** The management lock: only a row in the selected workspace can be locked. */
    fun lockEntity(
        workspaceId: UUID,
        endpointId: UUID,
    ): EntityPointer? =
        jdbc
            .query(
                "SELECT id, current_version FROM published_endpoints WHERE workspace_id = :ws AND id = :id FOR UPDATE",
                mapOf("ws" to workspaceId, "id" to endpointId),
            ) { rs, _ -> EntityPointer(rs.getObject("id", UUID::class.java), rs.getInt("current_version").takeUnless { rs.wasNull() }) }
            .singleOrNull()

    /**
     * A new working DRAFT at `max(existing) + 1` (DISCARDED and purged numbers stay consumed only while their rows
     * exist; a purged draft's number is reused, the pipeline rule). The one-draft index turns a second draft into
     * `endpoint.version.draft_exists`.
     */
    fun insertDraft(
        endpointId: UUID,
        body: EndpointVersionBody,
        actor: UUID,
    ): PublishedEndpointVersion {
        val next =
            jdbc.queryForObject(
                "SELECT COALESCE(MAX(version), 0) + 1 FROM published_endpoint_versions WHERE endpoint_id = :id",
                mapOf("id" to endpointId),
                Int::class.java,
            ) ?: 1
        insert(endpointId, next, PipelineVersionStatus.DRAFT, body, actor)
        return requireNotNull(find(endpointId, next)) { "the draft just inserted is not readable" }
    }

    /**
     * Inserts an exact [version] with [status] DRAFT or RELEASED — the in-place conversion's and the receiver import's
     * write (record §24/§E.1: v1 keeps the number reserved for the entity). A RELEASED row is stamped released now, by
     * [actor].
     */
    fun insert(
        endpointId: UUID,
        version: Int,
        status: PipelineVersionStatus,
        body: EndpointVersionBody,
        actor: UUID,
    ) {
        require(status != PipelineVersionStatus.DISCARDED) { "a version is never born DISCARDED" }
        try {
            jdbc.update(
                """
                INSERT INTO published_endpoint_versions
                    (endpoint_id, version, status, pipeline_name, pipeline_version, timeout_seconds, description, body_hash,
                     released_at, released_by, created_by)
                VALUES (:id, :version, :status, :pipelineName, :pipelineVersion, :timeoutSeconds, :description, $API_BODY_HASH_EXPR,
                        CASE WHEN :status = 'RELEASED' THEN NOW() END, CASE WHEN :status = 'RELEASED' THEN CAST(:actor AS UUID) END,
                        :actor)
                """.trimIndent(),
                bodyParams(body) + mapOf("id" to endpointId, "version" to version, "status" to status.name, "actor" to actor),
            )
        } catch (e: DuplicateKeyException) {
            throw draftExists(endpointId, e)
        }
    }

    /** The working draft's new body, at the same number, iff its stored hash is [expectedHash]; null on a CAS miss. */
    fun updateDraft(
        endpointId: UUID,
        version: Int,
        body: EndpointVersionBody,
        expectedHash: String,
        actor: UUID,
    ): PublishedEndpointVersion? {
        val updated =
            jdbc.update(
                """
                UPDATE published_endpoint_versions
                   SET pipeline_name = :pipelineName, pipeline_version = :pipelineVersion, timeout_seconds = :timeoutSeconds,
                       description = :description, body_hash = $API_BODY_HASH_EXPR, updated_at = NOW(), updated_by = :actor
                 WHERE endpoint_id = :id AND version = :version AND status = 'DRAFT' AND body_hash = :expected
                """.trimIndent(),
                bodyParams(body) + mapOf("id" to endpointId, "version" to version, "expected" to expectedHash, "actor" to actor),
            )
        return if (updated == 1) find(endpointId, version) else null
    }

    /**
     * Flips DRAFT [version] to RELEASED iff its stored hash is [expectedHash] and moves the entity's pointer to it (the
     * pipeline rule: a release becomes current). Null on a CAS miss — the coordinator's `plan_conflict`.
     */
    fun release(
        endpointId: UUID,
        version: Int,
        expectedHash: String,
        actor: UUID,
    ): PublishedEndpointVersion? {
        val flipped =
            jdbc.update(
                """
                UPDATE published_endpoint_versions
                   SET status = 'RELEASED', released_at = NOW(), released_by = :actor
                 WHERE endpoint_id = :id AND version = :version AND status = 'DRAFT' AND body_hash = :expected
                """.trimIndent(),
                mapOf("id" to endpointId, "version" to version, "expected" to expectedHash, "actor" to actor),
            )
        if (flipped != 1) return null
        setCurrent(endpointId, version)
        return find(endpointId, version)
    }

    /** RELEASED → DISCARDED; when it was current the pointer recomputes ([recomputePointer]). Whether it flipped. */
    fun discard(
        endpointId: UUID,
        version: Int,
        actor: UUID,
        draftEligible: Boolean,
    ): Boolean {
        val flipped =
            jdbc.update(
                """
                UPDATE published_endpoint_versions SET status = 'DISCARDED', discarded_at = NOW(), discarded_by = :actor
                 WHERE endpoint_id = :id AND version = :version AND status = 'RELEASED'
                """.trimIndent(),
                mapOf("id" to endpointId, "version" to version, "actor" to actor),
            )
        if (flipped == 1) recomputePointer(endpointId, version, draftEligible)
        return flipped == 1
    }

    /**
     * DISCARDED → RELEASED, the original release stamps untouched; the pointer moves to it only when it is above the
     * current one or there is none (the pipeline's D60 rule). Whether it flipped.
     */
    fun restore(
        endpointId: UUID,
        version: Int,
    ): Boolean {
        val flipped =
            jdbc.update(
                """
                UPDATE published_endpoint_versions SET status = 'RELEASED', discarded_at = NULL, discarded_by = NULL
                 WHERE endpoint_id = :id AND version = :version AND status = 'DISCARDED'
                """.trimIndent(),
                mapOf("id" to endpointId, "version" to version),
            )
        if (flipped != 1) return false
        jdbc.update(
            """
            UPDATE published_endpoints SET current_version = :version, updated_at = NOW()
             WHERE id = :id AND (current_version IS NULL OR current_version < :version)
            """.trimIndent(),
            mapOf("id" to endpointId, "version" to version),
        )
        return true
    }

    /** Deletes DRAFT [version]; when it was current the pointer recomputes. Whether a row was deleted. */
    fun purgeDraft(
        endpointId: UUID,
        version: Int,
        draftEligible: Boolean,
    ): Boolean {
        val deleted =
            jdbc.update(
                "DELETE FROM published_endpoint_versions WHERE endpoint_id = :id AND version = :version AND status = 'DRAFT'",
                mapOf("id" to endpointId, "version" to version),
            )
        if (deleted == 1) recomputePointer(endpointId, version, draftEligible)
        return deleted == 1
    }

    /** Points the entity at [version] (the explicit current switch, a release, the conversion and creation). */
    fun setCurrent(
        endpointId: UUID,
        version: Int,
    ) {
        jdbc.update(
            "UPDATE published_endpoints SET current_version = :version, updated_at = NOW() WHERE id = :id",
            mapOf("id" to endpointId, "version" to version),
        )
    }

    /**
     * After [removed] stopped being eligible: when it WAS current, the pointer becomes the latest RELEASED version, else
     * (only where drafts are eligible) the working DRAFT, else NULL — never an older body silently chosen by anything
     * but this documented rule, the pipeline's §3.4 recompute.
     */
    private fun recomputePointer(
        endpointId: UUID,
        removed: Int,
        draftEligible: Boolean,
    ) {
        jdbc.update(
            """
            UPDATE published_endpoints e
               SET current_version = COALESCE(
                       (SELECT MAX(v.version) FROM published_endpoint_versions v WHERE v.endpoint_id = e.id AND v.status = 'RELEASED'),
                       CASE WHEN :draftEligible THEN
                           (SELECT v.version FROM published_endpoint_versions v WHERE v.endpoint_id = e.id AND v.status = 'DRAFT')
                       END),
                   updated_at = NOW()
             WHERE e.id = :id AND e.current_version = :removed
            """.trimIndent(),
            mapOf("id" to endpointId, "removed" to removed, "draftEligible" to draftEligible),
        )
    }

    /**
     * #877 §B — the bounded inverse arm pipeline ← API: one page of the API versions of [InverseRequest.workspaceId] whose
     * stored `pipeline_name` is [InverseRequest.targetKey] (and `pipeline_version` the target version when given), ONE
     * occurrence per version at [PIN_PATH], in the inverse total order (the entity id, the version), `limit + 1`
     * rows. The dependent is named by its route key (`path_pattern` for GET, `METHOD path_pattern` otherwise,
     * [EndpointRouteKey]). The API family's history rule makes ANY the LIVE set: a
     * DISCARDED API version protects nothing, because its restore revalidates its pin (record §14, A39) — so the
     * entity purge (`EndpointVersionPipelineConsumers.anyVersionPins`) reads this arm at LIVE. WORKING is the draft, else
     * the pointer.
     */
    fun findPipelinePinOccurrences(request: InverseRequest): List<InverseRow> {
        val scope = if (request.scope == InverseScope.ANY) InverseScope.LIVE else request.scope
        val exact = if (request.targetVersion == null) "" else "AND v.pipeline_version = :targetVersion"
        val occurrences =
            """
            SELECT e.id::text AS dependent_id, $ROUTE_KEY_SQL AS dependent_name, v.version AS dependent_version,
                   v.status AS dependent_status, '$PIN_PATH' AS source_path,
                   v.pipeline_version AS stored_version, NULL::text AS element_id
              FROM published_endpoint_versions v
              JOIN published_endpoints e ON e.id = v.endpoint_id
             WHERE e.workspace_id = :workspaceId AND v.pipeline_name = :targetKey
               AND ${InverseSql.scope(scope, "published_endpoint_versions", "endpoint_id", entity = "e")}
               $exact
            """.trimIndent()
        val binds = mapOf("workspaceId" to request.workspaceId, "targetKey" to request.targetKey, "targetVersion" to request.targetVersion)
        return InverseSql.page(jdbc, occurrences, binds, request)
    }

    /**
     * level 2 (promotion-tree-walk R10, §A) — the API family's stored-release read: ONE statement whatever the number of
     * routes, one row per route of [workspaceId] with at least one RELEASED version — a LEGACY route included (a server
     * says what it stores) — with the route as STORED, T (the highest RELEASED number) and its hash, and the pointer word.
     * A route with drafts only, or with no version row, has none. The rows are ordered by [ApiRoute.ORDER] over the two
     * stored fields (never a route key): each row mapped and each comparison of the sort one unit of [progress] (the
     * press's deadline); every other caller keeps [ReadProgress.NONE].
     */
    fun findStoredReleases(
        workspaceId: UUID,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredEndpointReleaseRow> {
        val unordered =
            jdbc.query(STORED_RELEASES, mapOf("workspaceId" to workspaceId)) { rs, _ ->
                progress.unit()
                val current = rs.getObject("current_version") as Number?
                val status = rs.getString("current_status")
                val pointer =
                    when {
                        current == null -> StoredReleaseRow.POINTER_NONE
                        status == PipelineVersionStatus.RELEASED.name -> StoredReleaseRow.POINTER_RELEASE
                        else -> StoredReleaseRow.POINTER_OTHER
                    }
                val path = rs.getString("path_pattern")
                StoredEndpointReleaseRow(
                    path = path,
                    method = rs.getString("method"),
                    // The repository's own parse verdict, the one PublishedEndpointRepository's mapper reads (#274).
                    legacy = EndpointPath.parse(path).isFailure,
                    newestVersion = rs.getInt("newest_version"),
                    newestHash = rs.getString("newest_hash"),
                    pointer = pointer,
                    currentVersion = if (pointer == StoredReleaseRow.POINTER_RELEASE) current?.toInt() else null,
                )
            }
        progress.check()
        val sorted =
            unordered.sortedWith { a, b ->
                progress.unit()
                ApiRoute.ORDER.compare(a.route, b.route)
            }
        progress.check()
        return sorted
    }

    /**
     * level 2 — the RELEASED versions of the route ([method], [pathPattern]) of [workspaceId], ascending, each with its stored
     * body and hash: the planner's list of an API's numbers and the sender's source of a step's entries. Each row mapped is
     * one unit of [progress].
     */
    fun findReleasedVersions(
        workspaceId: UUID,
        method: EndpointMethod,
        pathPattern: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<PublishedEndpointVersion> =
        jdbc.query(
            """
            SELECT v.endpoint_id, v.version, v.status, v.pipeline_name, v.pipeline_version, v.timeout_seconds, v.description,
                   v.body_hash, v.created_at, v.created_by, v.released_at, v.released_by
              FROM published_endpoint_versions v
              JOIN published_endpoints e ON e.id = v.endpoint_id
             WHERE e.workspace_id = :ws AND e.path_pattern = :path AND e.method = :method AND v.status = 'RELEASED'
             ORDER BY v.version
            """.trimIndent(),
            mapOf("ws" to workspaceId, "path" to pathPattern, "method" to method.name),
        ) { rs, n ->
            progress.unit()
            requireNotNull(MAPPER.mapRow(rs, n)) { "the version mapper answers a row" }
        }

    /** level 2 — [findReleasedVersions] as the planner's rows: the number, the stored hash and the route key as the name. */
    fun findReleasedNumbers(
        workspaceId: UUID,
        method: EndpointMethod,
        pathPattern: String,
        progress: ReadProgress = ReadProgress.NONE,
    ): List<StoredReleaseVersion> =
        findReleasedVersions(workspaceId, method, pathPattern, progress).map {
            StoredReleaseVersion(it.version, it.bodyHash, EndpointRouteKey.of(method, pathPattern))
        }

    /**
     * level 2 (R8 (a)) — the hash of a body that is NOT stored, by the ONE expression every write uses
     * ([API_BODY_HASH_EXPR], the same constant, never a second spelling): what a received release's `body_hash` must be.
     */
    fun hashOf(body: EndpointVersionBody): String =
        requireNotNull(jdbc.queryForObject("SELECT $API_BODY_HASH_EXPR", bodyParams(body), String::class.java)) {
            "the hash expression answers a value"
        }

    /** level 2 — the entity of the route ([method], [pathPattern]) of [workspaceId] and its pointer; null when absent. */
    fun findEntity(
        workspaceId: UUID,
        method: EndpointMethod,
        pathPattern: String,
    ): EntityPointer? =
        jdbc
            .query(
                """
                SELECT id, current_version FROM published_endpoints
                 WHERE workspace_id = :ws AND path_pattern = :path AND method = :method
                """.trimIndent(),
                mapOf("ws" to workspaceId, "path" to pathPattern, "method" to method.name),
            ) { rs, _ -> EntityPointer(rs.getObject("id", UUID::class.java), rs.getInt("current_version").takeUnless { rs.wasNull() }) }
            .singleOrNull()

    /**
     * The entities with NO version row — the in-place conversion's selector, which is legacy-only by construction:
     * every creation path writes v1 in the creating transaction (record §24, brief E.2).
     */
    fun countVersionless(): Int =
        jdbc.queryForObject(
            """
            SELECT COUNT(*) FROM published_endpoints e
             WHERE NOT EXISTS (SELECT 1 FROM published_endpoint_versions v WHERE v.endpoint_id = e.id)
            """.trimIndent(),
            emptyMap<String, Any>(),
            Int::class.java,
        ) ?: 0

    private fun draftExists(
        endpointId: UUID,
        cause: Throwable,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Endpoint.VERSION_DRAFT_EXISTS,
        message = "This API already has a working draft; edit that draft instead of starting another.",
        details = mapOf("endpoint_id" to endpointId.toString()),
        cause = cause,
    )

    companion object {
        /** The field path of an API version's one pin, `pipeline_version` — the outgoing and the inverse spell it alike. */
        const val PIN_PATH = "pipeline_version"

        /** [EndpointRouteKey.of] in SQL over the entity alias `e`: the bare path for GET, `METHOD path` otherwise. */
        const val ROUTE_KEY_SQL = "(CASE WHEN e.method = 'GET' THEN e.path_pattern ELSE e.method || ' ' || e.path_pattern END)"

        /**
         * THE body hash (record §5.3, A44) — byte-equal to the expression quoted in V58's header (a drift test reads
         * both). The four casts are what lets PostgreSQL type the `jsonb_build_object` arguments from JDBC parameters.
         */
        const val API_BODY_HASH_EXPR =
            "encode(sha256(convert_to((jsonb_build_object('pipeline', CAST(:pipelineName AS TEXT), " +
                "'pipeline_version', CAST(:pipelineVersion AS INTEGER), 'timeout_seconds', CAST(:timeoutSeconds AS INTEGER), " +
                "'description', CAST(:description AS TEXT)))::text, 'UTF8')), 'hex')"

        /** The named parameters [API_BODY_HASH_EXPR] and the body columns read. */
        fun bodyParams(body: EndpointVersionBody): Map<String, Any?> =
            mapOf(
                "pipelineName" to body.pipelineName,
                "pipelineVersion" to body.pipelineVersion,
                "timeoutSeconds" to body.timeoutSeconds,
                "description" to body.description,
            )

        /** level 2 — [findStoredReleases]' one statement: a lateral pick of the highest RELEASED version, the pointer joined. */
        private val STORED_RELEASES =
            """
            SELECT e.path_pattern, e.method, r.version AS newest_version, r.body_hash AS newest_hash,
                   e.current_version, c.status AS current_status
              FROM published_endpoints e
              JOIN LATERAL (SELECT v.version, v.body_hash
                              FROM published_endpoint_versions v
                             WHERE v.endpoint_id = e.id AND v.status = 'RELEASED'
                             ORDER BY v.version DESC
                             LIMIT 1) r ON TRUE
              LEFT JOIN published_endpoint_versions c ON c.endpoint_id = e.id AND c.version = e.current_version
             WHERE e.workspace_id = :workspaceId
            """.trimIndent()

        private val SELECT_VERSION =
            """
            SELECT endpoint_id, version, status, pipeline_name, pipeline_version, timeout_seconds, description, body_hash,
                   created_at, created_by, released_at, released_by
              FROM published_endpoint_versions
            """.trimIndent()

        private val MAPPER =
            RowMapper { rs: ResultSet, _: Int ->
                PublishedEndpointVersion(
                    endpointId = rs.getObject("endpoint_id", UUID::class.java),
                    version = rs.getInt("version"),
                    status = PipelineVersionStatus.valueOf(rs.getString("status")),
                    body =
                        EndpointVersionBody(
                            pipelineName = rs.getString("pipeline_name"),
                            pipelineVersion = rs.getInt("pipeline_version"),
                            timeoutSeconds = rs.getInt("timeout_seconds"),
                            description = rs.getString("description"),
                        ),
                    bodyHash = rs.getString("body_hash"),
                    createdAt = rs.getTimestamp("created_at").toInstant(),
                    createdBy = rs.getObject("created_by", UUID::class.java),
                    releasedAt = rs.getTimestamp("released_at")?.toInstant(),
                    releasedBy = rs.getObject("released_by", UUID::class.java),
                )
            }
    }
}

/**
 * level 2 (promotion-tree-walk R3, §A) — an API's route as TWO typed fields, the path and the method word, and THE one order
 * of APIs: the path as UTF-8 bytes, then the method as UTF-8 bytes. A route key is never compared or sorted (it puts a
 * mutation's method first); every caller hands the two fields as it holds them (a stored row's columns, a resolved
 * route), and nothing here parses.
 */
data class ApiRoute(
    val path: String,
    val method: String,
) {
    companion object {
        val ORDER: Comparator<ApiRoute> =
            Comparator { a, b ->
                val byPath = Utf8Bytes.compare(a.path, b.path)
                if (byPath != 0) byPath else Utf8Bytes.compare(a.method, b.method)
            }
    }
}

/**
 * level 2 — one API row of the stored-release read: the route as STORED ([path], [method]), whether the stored path is a
 * [legacy] one today's grammar refuses (it is reported by the inventory, never a promotion row), T and its hash, the
 * pointer word and the served release ([currentVersion], set only when the pointer names a RELEASED version).
 */
data class StoredEndpointReleaseRow(
    val path: String,
    val method: String,
    val legacy: Boolean,
    val newestVersion: Int,
    val newestHash: String,
    val pointer: String,
    val currentVersion: Int?,
) {
    val route: ApiRoute get() = ApiRoute(path, method)

    /** The route key ([EndpointRouteKey.of]) — a reference, never a sort key. */
    val routeKey: String get() = EndpointRouteKey.of(EndpointMethod.valueOf(method), path)

    /**
     * The row as the five families' projection row: the route key as its id and its name (an API's id and name are the
     * same string), no display name. For a canonical route only: a legacy row is never a promotion row.
     */
    fun asReleaseRow(): StoredReleaseRow =
        StoredReleaseRow(
            routeKey,
            routeKey,
            null,
            newestVersion,
            newestHash,
            pointer,
            currentVersion,
            keyComponents = listOf(path, method),
        )
}
