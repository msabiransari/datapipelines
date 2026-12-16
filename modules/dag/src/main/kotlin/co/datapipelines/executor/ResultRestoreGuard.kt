package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import org.slf4j.LoggerFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** Says under which restore epoch reusable results may be shared right now (#1289). */
fun interface ResultRestoreGuard {
    /**
     * The state to share under, confirmed against the Redis marker on this very call.
     *
     * @throws DatapipelinesException `result.storage_unavailable`, reason `authority_unavailable`, while the two stores
     *   cannot be proven to belong together.
     * @throws org.springframework.dao.DataAccessException when either store does not answer.
     */
    fun requireReady(): ResultRestoreState
}

/**
 * The restore authority (#1289): PostgreSQL's `result_restore_state` row, compared with Redis's [MARKER_KEY].
 *
 * A backup of either store can be restored without the other, or both can be rewound. Whenever the marker is missing
 * or names something else, nothing that was cached before is trusted again: the row is committed as `QUARANTINED`,
 * which stops every admission, renewal, publication and read, and then ONE transaction that holds the row advances
 * the epoch past both stores' values, takes a namespace id no attempt was ever made under, ends the old epoch's
 * computations, installs and reads back the marker, asks the sharing policy to reconcile, and reopens. A crash
 * anywhere in between leaves the row `QUARANTINED`, and the next call starts over with another new namespace.
 *
 * Matching markers do not prove that nothing was restored (both stores may be rewound together). For that case the
 * operator quarantines the row before reopening the service (docs/deployment.md), which takes the same path.
 */
class JdbcResultRestoreGuard(
    private val jdbc: NamedParameterJdbcTemplate,
    private val redis: StringRedisTemplate,
    timeoutSeconds: Int = 0,
    private val metrics: ExecutorMetrics = ExecutorMetrics.inMemory(),
    /** The sharing policy's word that its own state holds for the new epoch; asked inside the rotation. */
    private val reconcile: (ResultRestoreState) -> Boolean,
) : ResultRestoreGuard {
    private val writes = BoundedJdbc.bounded(jdbc, timeoutSeconds, "timeoutSeconds")
    private val transaction = requireNotNull(BoundedJdbc.readCommitted(jdbc, timeoutSeconds)) { "the restore guard needs a DataSource" }

    override fun requireReady(): ResultRestoreState {
        val state = read(lock = false)
        if (state != null && agrees(state)) return state
        return recover()
    }

    private fun agrees(state: ResultRestoreState) = state.mode == RestoreMode.READY && marker() == state.marker

    private fun marker(): String? = redis.opsForValue().get(MARKER_KEY)

    private fun recover(): ResultRestoreState {
        transaction.execute { quarantineUnlessAgreed() }?.let { return it }
        val reopened = transaction.execute { rotate() }
        return reopened?.takeIf { it.mode == RestoreMode.READY } ?: throw unavailable()
    }

    /** The state when another caller already settled it; null after committing the quarantine. */
    private fun quarantineUnlessAgreed(): ResultRestoreState? {
        lockSingleton()
        val state = read(lock = true) ?: return null
        if (agrees(state)) return state
        if (state.mode == RestoreMode.READY) {
            metrics.resultCoordination(ExecutorMetrics.FILL_QUARANTINED)
            LOG.error(
                "event=result.restore_quarantined epoch={} message=\"the cache marker does not match the metadata store\"",
                state.epoch,
            )
            writes.update("UPDATE result_restore_state SET mode = 'QUARANTINED' WHERE singleton", emptyMap<String, Any>())
        }
        return null
    }

    private fun rotate(): ResultRestoreState {
        lockSingleton()
        val known = read(lock = true)
        if (known != null && agrees(known)) return known
        val marker = marker()
        val next =
            ResultRestoreState(
                installationId = known?.installationId ?: UUID.randomUUID(),
                // Past both stores: a database rewound to an older epoch must not meet that epoch's cached results.
                epoch = maxOf(known?.epoch ?: 0, ResultRestoreState.epochOf(marker) ?: 0) + 1,
                namespaceId = UUID.randomUUID(),
                mode = RestoreMode.READY,
            )
        drain(next.epoch)
        redis.opsForValue().set(MARKER_KEY, next.marker)
        if (marker() != next.marker) throw unavailable()
        val empty = known == null && marker == null
        val installed = if (empty || reconcile(next)) next else next.copy(mode = RestoreMode.QUARANTINED)
        write(installed)
        metrics.resultCoordination(if (empty) ExecutorMetrics.FILL_INITIALIZED else ExecutorMetrics.FILL_ROTATED)
        LOG.info("event=result.restore_opened epoch={} mode={} initial={}", installed.epoch, installed.mode, empty)
        return installed
    }

    /** Ends every computation of an earlier epoch: its producer loses its lease and its waiters learn of it. */
    private fun drain(epoch: Long) {
        writes.update(
            """
            UPDATE result_fill_attempts SET state = 'FAILED', expires_at = NULL, failure_code = :failure
             WHERE restore_epoch < :epoch AND state IN ('PRODUCING', 'PUBLISHING')
            """.trimIndent(),
            mapOf("epoch" to epoch, "failure" to ResultFailure.AUTHORITY.stored),
        )
    }

    private fun write(state: ResultRestoreState) {
        writes.update(
            """
            INSERT INTO result_restore_state (singleton, installation_id, restore_epoch, namespace_id, mode)
            VALUES (TRUE, :installation, :epoch, :namespace, :mode)
            ON CONFLICT (singleton) DO UPDATE
               SET restore_epoch = EXCLUDED.restore_epoch, namespace_id = EXCLUDED.namespace_id, mode = EXCLUDED.mode
            """.trimIndent(),
            mapOf(
                "installation" to state.installationId,
                "epoch" to state.epoch,
                "namespace" to state.namespaceId,
                "mode" to state.mode.name,
            ),
        )
    }

    /** Serializes restart attempts even before the row exists. */
    private fun lockSingleton() {
        writes.query("SELECT pg_advisory_xact_lock(:key)", mapOf("key" to SINGLETON_LOCK)) { _ -> }
    }

    private fun read(lock: Boolean): ResultRestoreState? =
        writes
            .query(
                "SELECT installation_id, restore_epoch, namespace_id, mode FROM result_restore_state" + if (lock) " FOR UPDATE" else "",
            ) { row, _ ->
                ResultRestoreState(
                    row.getObject("installation_id", UUID::class.java),
                    row.getLong("restore_epoch"),
                    row.getObject("namespace_id", UUID::class.java),
                    RestoreMode.valueOf(row.getString("mode")),
                )
            }.singleOrNull()

    companion object {
        const val MARKER_KEY = "dp:cache:restore-state"

        private const val SINGLETON_LOCK = 1_289_000_001L
        private val LOG = LoggerFactory.getLogger(JdbcResultRestoreGuard::class.java)

        internal fun unavailable() =
            DatapipelinesException(
                code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
                message = "Reusable results are withheld until their origin is confirmed.",
                details = mapOf("reason" to "authority_unavailable"),
            )
    }
}
