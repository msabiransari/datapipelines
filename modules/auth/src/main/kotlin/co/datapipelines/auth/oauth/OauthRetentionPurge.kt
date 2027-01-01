package co.datapipelines.auth.oauth

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration

/**
 * Bounded, repeatable purge of one side's expired OAuth evidence (#1239 §A.4, metadata-db §8.8).
 *
 * Children go before the rows they name, so a parent is deleted only once nothing refers to it: a grant that admitted a
 * write keeps its provenance, its family, its sign-in and its originating action for good. A row an unsettled receipt still
 * waits for is never touched, and receipts themselves are kept (the runtime login may not delete them). Every cutoff is
 * read from the primary's clock. On the Business side an identity sealed in an expired proof or attempt is erased first, as
 * soon as it is over. Signing keys are never deleted; those whose last token has expired are marked retired. A
 * failed statement is the retention step's failure; the next tick starts again.
 */
class OauthRetentionPurge(
    private val jdbc: NamedParameterJdbcTemplate,
    private val side: OauthSide = OauthSide.SYSTEM,
    private val evidence: Duration = DEFAULT_EVIDENCE,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxBatchesPerTick: Int = DEFAULT_MAX_BATCHES,
) {
    private val steps = if (side == OauthSide.SYSTEM) OauthRetentionSteps.SYSTEM else OauthRetentionSteps.BUSINESS
    private val erasures = if (side == OauthSide.SYSTEM) emptyList() else OauthRetentionSteps.BUSINESS_ERASURES

    init {
        require(evidence > OauthRetentionSteps.ATTEMPT_EVIDENCE) { "OAuth evidence outlives its attempts" }
        require(batchSize > 0 && maxBatchesPerTick > 0) { "a purge is bounded" }
    }

    /** Runs every step once and returns how many rows each erased or deleted, in that order, and the signing keys it retired. */
    fun purgeOnce(): Map<String, Int> {
        val retired = IssuerSigningKeyRepository(jdbc, side).retireSpentVerifiers(batchSize)
        val erased = erasures.associate { step -> step.name to drain(step.sql, mapOf("limit" to batchSize)) }
        val deleted = erased + steps.associate { step -> step.name to drain(step) } + (KEYS_RETIRED to retired)
        if (deleted.values.any { it > 0 }) {
            LOG.info("event=auth.oauth_purged side={} {}", side.namespace, deleted.entries.joinToString(" ") { "${it.key}=${it.value}" })
        }
        return deleted
    }

    private fun drain(step: OauthRetentionStep): Int =
        drain(step.sql, mapOf("seconds" to (step.keep ?: evidence).toSeconds(), "limit" to batchSize))

    private fun drain(
        sql: String,
        params: Map<String, Any>,
    ): Int {
        var total = 0
        repeat(maxBatchesPerTick) {
            val removed = jdbc.update(sql, params)
            total += removed
            if (removed < batchSize) return total
        }
        return total
    }

    companion object {
        /** How long a finished grant, code, family, originating action or sign-in stays readable after it expired. */
        val DEFAULT_EVIDENCE: Duration = Duration.ofDays(30)
        const val KEYS_RETIRED = "signing_keys_retired"
        const val DEFAULT_BATCH_SIZE = 500
        const val DEFAULT_MAX_BATCHES = 20
        private val LOG = LoggerFactory.getLogger(OauthRetentionPurge::class.java)
    }
}
