package co.datapipelines.application.endpoints

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.RowCallbackHandler
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.ResultSet
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Persistence for `published_endpoints` (metadata-db §4.13, published-endpoints design §4).
 *
 * ## Why the ambiguity check takes a lock
 *
 * §4.1 refuses to publish a pattern that could match the same URL as an existing one on the same
 * METHOD (#1037: a route is a method+path pair, and the unique constraint is
 * `UNIQUE (path_pattern, method)`). The database can enforce EXACT duplication and nothing more:
 * "`/a/{x}` overlaps `/a/b`" is not expressible as a constraint over one row. So the check is a
 * read followed by a write, and two concurrent publishes of `/a/{x}` and `/a/b` could each read
 * before the other wrote and both land — leaving a URL with two meanings, which is precisely the
 * state the whole matcher design assumes is impossible.
 *
 * Rather than document that as a known race, [insert] takes a transaction-scoped Postgres
 * advisory lock ([REGISTRY_LOCK_KEY]) before it reads. Publishing is a rare, human-initiated
 * write — measured in publishes per day, not per second — so serialising it deployment-wide
 * costs nothing real and turns "almost always true" into an invariant the matcher can rely on.
 * The lock is released with the transaction, including on rollback, because it is `_xact_`.
 *
 * The `UNIQUE` constraint stays as the second line: it catches the exact-duplicate case even if
 * a future caller forgets the lock, and its violation is translated to the same
 * `endpoint.path_conflict` a lock-holding caller would have raised, so the two paths are
 * indistinguishable to a client.
 *
 * ## Why every read goes through [EndpointRow] (#274)
 *
 * The table holds rows a LATER grammar may refuse: an endpoint published before R-EP5 has a
 * two-segment path that [EndpointPath.parse] throws on. Every read used to map through
 * [PublishedEndpoint.of] directly, so ONE such row made [findAll] throw — and the demo seeder's
 * conflict check ran that at boot, refusing the whole application start. The mapper now parses
 * defensively: a row today's grammar refuses is an [EndpointRow.Legacy] value carrying the
 * refusal's reason, skipped by every valid-endpoint read and exposed only through [findLegacy].
 * Fail closed, never fatal — the same rule the reserved-category check already follows
 * ([EndpointPath.reservedCategory]'s KDoc).
 */
class PublishedEndpointRepository(
    private val jdbc: NamedParameterJdbcTemplate,
) {
    private val log = LoggerFactory.getLogger(PublishedEndpointRepository::class.java)

    /**
     * The once-per-boot guard behind [queryRows]' WARN. A repository is a singleton bean, but its
     * reads are per request — a counter per ROW or per READ would nag the serve path; ONE line
     * naming the legacy count is the fact an operator needs (#274).
     */
    private val legacyWarned = AtomicBoolean(false)

    /** Every valid endpoint on the deployment, disabled included. */
    fun findAll(): List<PublishedEndpoint> = queryRows(SELECT_COLUMNS, emptyMap()).validEndpoints()

    /** Every valid ENABLED endpoint — what the per-instance registry cache holds. */
    fun findAllEnabled(): List<PublishedEndpoint> = queryRows("$SELECT_COLUMNS WHERE e.is_enabled = TRUE", emptyMap()).validEndpoints()

    /** The valid endpoints of one workspace — the management listing (§6). */
    fun findByWorkspace(workspaceId: UUID): List<PublishedEndpoint> =
        queryRows("$SELECT_COLUMNS WHERE e.workspace_id = :workspaceId", mapOf("workspaceId" to workspaceId)).validEndpoints()

    /** One valid endpoint by its path and method — the single-form addressing `?path=&method=` the REST surface uses (§6). */
    fun findByPath(
        pathPattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): PublishedEndpoint? =
        queryRows(
            "$SELECT_COLUMNS WHERE e.path_pattern = :path AND e.method = :method",
            mapOf("path" to pathPattern, "method" to method.name),
        ).validEndpoints().singleOrNull()

    /**
     * The row at [pathPattern] for [method], valid or legacy — what unpublishing needs: the fix for a legacy
     * row IS an unpublish, so the write path must see the row every other read skips.
     */
    fun findRowByPath(
        pathPattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): EndpointRow? =
        queryRows(
            "$SELECT_COLUMNS WHERE e.path_pattern = :path AND e.method = :method",
            mapOf("path" to pathPattern, "method" to method.name),
        ).singleOrNull()

    /**
     * The legacy rows of one workspace. A legacy row is listed, flagged with its reason, and
     * unpublishable — never served, never a conflict partner. Workspace-scoped only (#286): the
     * deployment-wide `null` branch had no caller, and an unscoped read with none is one caller
     * away from listing every workspace's rows.
     */
    fun findLegacy(workspaceId: UUID): List<EndpointRow.Legacy> =
        queryRows("$SELECT_COLUMNS WHERE e.workspace_id = :workspaceId", mapOf("workspaceId" to workspaceId))
            .filterIsInstance<EndpointRow.Legacy>()

    /** One valid endpoint by id. */
    fun findById(id: UUID): PublishedEndpoint? =
        queryRows("$SELECT_COLUMNS WHERE e.id = :id", mapOf("id" to id)).validEndpoints().singleOrNull()

    /** One valid endpoint in the selected workspace; management reads filter before materializing its body. */
    fun findById(
        workspaceId: UUID,
        id: UUID,
    ): PublishedEndpoint? =
        queryRows(
            "$SELECT_COLUMNS WHERE e.workspace_id = :workspaceId AND e.id = :id",
            mapOf("workspaceId" to workspaceId, "id" to id),
        ).validEndpoints().singleOrNull()

    /**
     * The endpoints with a LIVE (DRAFT or RELEASED) version pinning any version of the pipeline [pipelineId] — the
     * pipeline page's usage evidence (#786: by the exact pins, by name in the entity's workspace, never by the legacy
     * `pipeline_id` column).
     */
    fun findByPipeline(pipelineId: UUID): List<PublishedEndpoint> =
        queryRows(
            """
            $SELECT_COLUMNS
             WHERE EXISTS (
                SELECT 1 FROM published_endpoint_versions pv
                  JOIN pipelines p ON p.workspace_id = e.workspace_id AND p.name = pv.pipeline_name
                 WHERE pv.endpoint_id = e.id AND pv.status IN ('DRAFT', 'RELEASED') AND p.id = :pipelineId)
            """.trimIndent(),
            mapOf("pipelineId" to pipelineId),
        ).validEndpoints()

    /**
     * level 2 — of the endpoints [findByPipeline] answers, the ids of those with a RELEASED version pinning any version of
     * the pipeline [pipelineId]: what a lensed reader's usage keeps (a draft is nothing a promoter reads).
     */
    fun findReleasedPinning(pipelineId: UUID): Set<UUID> =
        jdbc
            .query(
                """
                SELECT DISTINCT pv.endpoint_id FROM published_endpoint_versions pv
                  JOIN published_endpoints e ON e.id = pv.endpoint_id
                  JOIN pipelines p ON p.workspace_id = e.workspace_id AND p.name = pv.pipeline_name
                 WHERE pv.status = 'RELEASED' AND p.id = :pipelineId
                """.trimIndent(),
                mapOf("pipelineId" to pipelineId),
            ) { rs, _ -> rs.getObject("endpoint_id", UUID::class.java) }
            .toSet()

    /**
     * Publishes [endpoint], refusing a pattern that could match the same URL as an existing one on
     * the terms of the method era (#1037): the SAME method in the SAME workspace conflicts with a
     * refusal that may name the other path; ANY method in ANOTHER workspace conflicts with a
     * refusal that names NOTHING but the caller's own pattern (published-mutation-apis §2 — a
     * caller must not learn another workspace's routes).
     *
     * MUST be called inside a transaction — the advisory lock is transaction-scoped, and without
     * one it would be released the instant the `SELECT` returned, which is exactly when it is
     * needed. The service layer's `@Transactional` supplies it.
     *
     * @throws DatapipelinesException `endpoint.path_conflict` — named for a same-workspace
     *   same-method conflict, redacted for a cross-workspace one.
     */
    @Suppress("ThrowsCount") // the named, the redacted and the lock-bypass conflict are each their own refusal
    fun insert(
        endpoint: PublishedEndpoint,
        legacy: LegacyEndpointColumns,
    ): PublishedEndpoint {
        // `pg_advisory_xact_lock` returns void, so the row is consumed and discarded — the
        // point is the side effect, which lasts until this transaction ends (commit OR rollback).
        jdbc.query("SELECT pg_advisory_xact_lock(:key)", mapOf("key" to REGISTRY_LOCK_KEY), RowCallbackHandler { })
        when (val conflict = conflictWith(endpoint.parsed, endpoint.method, endpoint.workspaceId)) {
            is PathConflict.Named -> throw pathConflict(endpoint.pathPattern, conflict.otherPattern)
            is PathConflict.Redacted -> throw redactedPathConflict(endpoint.pathPattern)
            null -> Unit
        }
        try {
            jdbc.update(INSERT_SQL, params(endpoint, legacy))
        } catch (e: DuplicateKeyException) {
            // Only reachable if a caller published without the lock; classified by what is stored
            // NOW, so the client cannot tell the two paths apart.
            throw when (findByPath(endpoint.pathPattern, endpoint.method)?.workspaceId) {
                endpoint.workspaceId -> pathConflict(endpoint.pathPattern, endpoint.pathPattern, e)
                else -> redactedPathConflict(endpoint.pathPattern, e)
            }
        }
        return endpoint
    }

    /**
     * Checks path overlap for a staged promoted API release under the registry advisory lock without
     * mutating `published_endpoints`: an exact match on the same `(workspace, method, pathPattern)` is
     * allowed (a new staged version of an existing route), while a different overlapping pattern in the
     * same workspace or any overlapping pattern in another workspace refuses with `endpoint.path_conflict`.
     */
    fun checkPathConflictForStaging(
        workspaceId: UUID,
        candidate: EndpointPath.Parsed,
        method: EndpointMethod,
    ) {
        jdbc.query("SELECT pg_advisory_xact_lock(:key)", mapOf("key" to REGISTRY_LOCK_KEY), RowCallbackHandler { })
        val overlapping = findAll().filter { EndpointPath.overlaps(candidate, it.parsed) }
        val sameWorkspaceDifferentPath =
            overlapping.firstOrNull {
                it.workspaceId == workspaceId && it.method == method && it.pathPattern != candidate.pattern
            }
        val foreign = overlapping.firstOrNull { it.workspaceId != workspaceId }
        when {
            sameWorkspaceDifferentPath != null -> throw pathConflict(candidate.pattern, sameWorkspaceDifferentPath.pathPattern)
            foreign != null -> throw redactedPathConflict(candidate.pattern)
        }
    }

    /**
     * The already-published pattern whose overlap with [candidate] conflicts, and in which shape —
     * or null when every overlap is the legal kind (the same workspace publishing another METHOD
     * at an overlapping pattern, #1037).
     *
     * Reads the whole registry rather than filtering in SQL: overlap is a property of the parsed
     * segments (§4.1), not of the string, and the registry is small by construction — a
     * deployment has tens of endpoints, not millions. Doing it in Kotlin keeps ONE implementation
     * of the rule, shared with the publish-time check and the tests, instead of a second one
     * written in SQL that could disagree with it.
     */
    fun conflictWith(
        candidate: EndpointPath.Parsed,
        method: EndpointMethod,
        workspaceId: UUID,
    ): PathConflict? {
        val overlapping = findAll().filter { EndpointPath.overlaps(candidate, it.parsed) }
        val sameWorkspaceSameMethod = overlapping.firstOrNull { it.workspaceId == workspaceId && it.method == method }
        val foreign = overlapping.firstOrNull { it.workspaceId != workspaceId }
        return when {
            sameWorkspaceSameMethod != null -> PathConflict.Named(sameWorkspaceSameMethod.pathPattern)

            // A cross-workspace overlap conflicts for EVERY method (published-mutation-apis §2):
            // a URL's meaning is global per method, and a second workspace's route — whatever its
            // method — is not the caller's to learn about, hence the redacted shape.
            foreign != null -> PathConflict.Redacted

            else -> null
        }
    }

    /** Unpublishes by path and method. Returns whether a row was removed. */
    fun deleteByPath(
        pathPattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ): Boolean =
        jdbc.update(
            "DELETE FROM published_endpoints WHERE path_pattern = :path AND method = :method",
            mapOf("path" to pathPattern, "method" to method.name),
        ) > 0

    /** Deletes one entity by id (its versions cascade, and its mutation grants with them) — the sole-draft purge. */
    fun deleteById(id: UUID): Boolean = jdbc.update("DELETE FROM published_endpoints WHERE id = :id", mapOf("id" to id)) > 0

    /** Enables or disables one method's entity; a disabled one answers `404` exactly like an unknown path (§5.6). */
    fun setEnabled(
        pathPattern: String,
        enabled: Boolean,
        method: EndpointMethod = EndpointMethod.GET,
    ): Boolean =
        jdbc.update(
            "UPDATE published_endpoints SET is_enabled = :enabled, updated_at = NOW() WHERE path_pattern = :path AND method = :method",
            mapOf("path" to pathPattern, "enabled" to enabled, "method" to method.name),
        ) > 0

    private fun params(
        endpoint: PublishedEndpoint,
        legacy: LegacyEndpointColumns,
    ): Map<String, Any?> =
        mapOf(
            "id" to endpoint.id,
            "workspaceId" to endpoint.workspaceId,
            "path" to endpoint.pathPattern,
            "method" to endpoint.method.name,
            "pipelineId" to legacy.pipelineId,
            "timeoutSeconds" to legacy.timeoutSeconds,
            "description" to legacy.description,
            "isEnabled" to endpoint.isEnabled,
            "createdBy" to endpoint.createdBy,
        )

    private fun pathConflict(
        candidate: String,
        other: String,
        cause: Throwable? = null,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Endpoint.PATH_CONFLICT,
        message =
            "Path '$candidate' could match the same URL as the already-published '$other'. " +
                "Ambiguity is refused rather than resolved by precedence — pick a path that cannot collide.",
        details = mapOf("path_pattern" to candidate, "conflicting_path" to other),
        cause = cause,
    )

    /**
     * The cross-workspace conflict (#1037): the same status and code, and NOTHING a caller could
     * learn another workspace's routes from — no other path, no method, no workspace. The caller's
     * own pattern travels (they supplied it); the deployment's non-disclosure rule does the rest.
     */
    private fun redactedPathConflict(
        candidate: String,
        cause: Throwable? = null,
    ) = DatapipelinesException(
        code = PipelineErrorCodes.Endpoint.PATH_CONFLICT,
        message =
            "Path '$candidate' could match the same URL as an endpoint of another workspace on this deployment. " +
                "Ambiguity is refused rather than resolved by precedence — pick a path that cannot collide.",
        details = mapOf("path_pattern" to candidate),
        cause = cause,
    )

    private companion object {
        /**
         * The advisory-lock key the registry serialises publishes on. An arbitrary constant, but
         * a NAMED one: any other advisory lock this application takes must not reuse it. Shared
         * with the writer guard's class-3 acquisition (#841), so both name the same lock.
         */
        const val REGISTRY_LOCK_KEY = co.datapipelines.typesystem.guard.EndpointRegistryLock.KEY

        /**
         * The entity and the version its pointer names (LEFT JOIN: an entity may have no current version). The legacy
         * `pipeline_id` / `timeout_seconds` / `description` columns are not read (#786: they are the conversion's
         * source only).
         */
        val SELECT_COLUMNS =
            """
            SELECT e.id, e.workspace_id, e.path_pattern, e.method, e.is_enabled, e.created_by, e.created_at, e.updated_at,
                   e.current_version, v.status AS current_status, v.pipeline_name, v.pipeline_version,
                   v.timeout_seconds, v.description
              FROM published_endpoints e
              LEFT JOIN published_endpoint_versions v ON v.endpoint_id = e.id AND v.version = e.current_version
            """.trimIndent()

        val INSERT_SQL =
            """
            INSERT INTO published_endpoints
                (id, workspace_id, path_pattern, method, pipeline_id, timeout_seconds, description, is_enabled, created_by)
            VALUES (:id, :workspaceId, :path, :method, :pipelineId, :timeoutSeconds, :description, :isEnabled, :createdBy)
            """.trimIndent()

        /**
         * Maps one stored row to [EndpointRow]: a parseable path is a [EndpointRow.Valid]
         * endpoint, anything else is [EndpointRow.Legacy] with the grammar's own refusal as its
         * reason (bounded — the message is stored data's voice, never a stack trace), or the length
         * sentence when the stored path is longer than its echo shows ([EndpointPath.legacyReason], #298).
         */
        val MAPPER =
            RowMapper<EndpointRow> { rs: ResultSet, _: Int ->
                val pathPattern = rs.getString("path_pattern")
                val parsed =
                    EndpointPath
                        .parse(pathPattern)
                        .getOrElse { failure ->
                            return@RowMapper EndpointRow.Legacy(
                                id = rs.getObject("id", UUID::class.java),
                                workspaceId = rs.getObject("workspace_id", UUID::class.java),
                                pathPattern = pathPattern,
                                pipelineName = rs.getString("pipeline_name"),
                                reason =
                                    boundedReason(
                                        EndpointPath.legacyReason(pathPattern, failure.message ?: "path is not a legal path (§4.1)"),
                                    ),
                                enabled = rs.getBoolean("is_enabled"),
                            )
                        }
                EndpointRow.Valid(
                    PublishedEndpoint(
                        id = rs.getObject("id", UUID::class.java),
                        workspaceId = rs.getObject("workspace_id", UUID::class.java),
                        pathPattern = pathPattern,
                        isEnabled = rs.getBoolean("is_enabled"),
                        createdBy = rs.getObject("created_by", UUID::class.java),
                        createdAt = rs.getTimestamp("created_at").toInstant(),
                        updatedAt = rs.getTimestamp("updated_at").toInstant(),
                        parsed = parsed,
                        current = currentOf(rs),
                        // The CHECK constraint (V65) guarantees a value the enum names — the same
                        // posture as PipelineVersionStatus.valueOf above: fail loudly on a value
                        // the application cannot mean, rather than guessing one silently.
                        method = EndpointMethod.valueOf(rs.getString("method")),
                    ),
                )
            }

        /** The joined current version, or null when the pointer is NULL. */
        private fun currentOf(rs: ResultSet): CurrentVersion? {
            val version = rs.getInt("current_version").takeUnless { rs.wasNull() } ?: return null
            val status = rs.getString("current_status") ?: return null
            return CurrentVersion(
                version = version,
                status =
                    co.datapipelines.pipeline.PipelineVersionStatus
                        .valueOf(status),
                body =
                    EndpointVersionBody(
                        pipelineName = rs.getString("pipeline_name"),
                        pipelineVersion = rs.getInt("pipeline_version"),
                        timeoutSeconds = rs.getInt("timeout_seconds"),
                        description = rs.getString("description"),
                    ),
            )
        }

        /** The reason a legacy row carries: the grammar's own sentence, bounded to a label. */
        fun boundedReason(message: String): String = message.take(REASON_MAX_LENGTH)

        const val REASON_MAX_LENGTH = 300
    }

    /**
     * Every row of one query, mapped defensively (#274).
     *
     * The once-per-JVM WARN fires on the FIRST query that meets a legacy row, so its number is
     * that query's count — a floor, not the deployment's (#286): after V41 the registry warm-up
     * reads enabled rows only, so the first sighting is usually a workspace's listing or one
     * path's lookup. The line says `at_least` for exactly that reason; it carries a count,
     * never a path.
     */
    private fun queryRows(
        sql: String,
        params: Map<String, Any?>,
    ): List<EndpointRow> {
        val rows = jdbc.query(sql, params, MAPPER)
        val legacy = rows.count { it is EndpointRow.Legacy }
        if (legacy > 0 && legacyWarned.compareAndSet(false, true)) {
            log.warn(
                "event=endpoint.legacy_rows at_least={} message=\"at least this many rows (the first query that met one) " +
                    "hold a stored path that no longer meets today's grammar (R-EP5); they are retired: never served, " +
                    "never a conflict partner, listed flagged; unpublishing one is the fix (issue #274)\"",
                legacy,
            )
        }
        return rows
    }

    private fun List<EndpointRow>.validEndpoints(): List<PublishedEndpoint> = filterIsInstance<EndpointRow.Valid>().map { it.endpoint }
}

/**
 * One row of `published_endpoints` as STORED — the parse verdict, not the parse itself (#274).
 *
 * [Valid] carries the endpoint every consumer wants. [Legacy] carries the least a listing needs
 * to surface a row today's grammar refuses: who owns it, what it claims to serve, whether it is
 * enabled, and WHY it is refused — the grammar's own message, so the operator reads the rule the
 * row predates, not an exception. A legacy row is never served (the registry never sees it),
 * never a conflict partner ([conflictWith] sees valid rows only), and never repaired in place —
 * unpublishing it and republishing at a legal path is the fix.
 */
sealed interface EndpointRow {
    val id: UUID
    val workspaceId: UUID
    val pathPattern: String
    val enabled: Boolean

    /** A row whose path parses — the ordinary case. */
    data class Valid(
        val endpoint: PublishedEndpoint,
    ) : EndpointRow {
        override val id: UUID get() = endpoint.id
        override val workspaceId: UUID get() = endpoint.workspaceId
        override val pathPattern: String get() = endpoint.pathPattern
        override val enabled: Boolean get() = endpoint.isEnabled
    }

    /** A row saved before a later grammar; retired, never fatal (#274). [pipelineName] is the
     * current version's pin (#786), carried so the promoter lens can hide the row the same way it
     * hides a valid endpoint whose pipeline is out of view; null when it has no current version. */
    data class Legacy(
        override val id: UUID,
        override val workspaceId: UUID,
        override val pathPattern: String,
        val pipelineName: String?,
        val reason: String,
        override val enabled: Boolean,
    ) : EndpointRow
}

/**
 * A publish-time path overlap that must be refused, and WHAT the refusal may say (#1037,
 * published-mutation-apis §2). The two shapes carry the same status and error code; they differ
 * only in disclosure: a caller may learn about their OWN workspace's routes, never another's.
 */
sealed interface PathConflict {
    /** A same-workspace, same-method overlap — the refusal may name [otherPattern]. */
    data class Named(
        val otherPattern: String,
    ) : PathConflict

    /**
     * A cross-workspace overlap (any method) — the refusal carries the caller's own pattern and
     * nothing else: no other path, no method, no workspace. Constructed WITHOUT fields so a
     * future edit cannot accidentally widen what it discloses.
     */
    data object Redacted : PathConflict
}
