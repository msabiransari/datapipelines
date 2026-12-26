package co.datapipelines.auth.oauth

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Duration

/**
 * Bounded, repeatable purge of expired System OAuth evidence (#1239 §A.4, metadata-db §8.8).
 *
 * Children go before the rows they name, so a parent is deleted only once nothing refers to it: a grant that admitted a
 * write keeps its provenance, its family, its sign-in and its originating action for good. A row an unsettled receipt still
 * waits for is never touched, and receipts themselves are kept (the runtime login may not delete them). Every cutoff is
 * read from the primary's clock. Signing keys are never deleted; those whose last token has expired are marked retired. A
 * failed statement is the retention step's failure; the next tick starts again.
 */
class OauthRetentionPurge(
    private val jdbc: NamedParameterJdbcTemplate,
    private val evidence: Duration = DEFAULT_EVIDENCE,
    private val batchSize: Int = DEFAULT_BATCH_SIZE,
    private val maxBatchesPerTick: Int = DEFAULT_MAX_BATCHES,
) {
    init {
        require(evidence > ATTEMPT_EVIDENCE) { "OAuth evidence outlives its attempts" }
        require(batchSize > 0 && maxBatchesPerTick > 0) { "a purge is bounded" }
    }

    /** Runs every step once and returns how many rows each deleted, in deletion order, and the signing keys it retired. */
    fun purgeOnce(): Map<String, Int> {
        val retired = IssuerSigningKeyRepository(jdbc, OauthSide.SYSTEM).retireSpentVerifiers(batchSize)
        val deleted = STEPS.associate { step -> step.name to drain(step) } + (KEYS_RETIRED to retired)
        if (deleted.values.any { it > 0 }) {
            LOG.info("event=auth.oauth_purged {}", deleted.entries.joinToString(" ") { "${it.key}=${it.value}" })
        }
        return deleted
    }

    private fun drain(step: Step): Int {
        val params =
            mapOf(
                "seconds" to (step.keep ?: evidence).toSeconds(),
                "limit" to batchSize,
            )
        var total = 0
        repeat(maxBatchesPerTick) {
            val removed = jdbc.update(step.sql, params)
            total += removed
            if (removed < batchSize) return total
        }
        return total
    }

    /** One table's rows past their expiry by [keep], or by the evidence horizon when null, that nothing in [unless] needs. */
    private class Step(
        val name: String,
        table: String,
        key: String,
        unless: List<String>,
        val keep: Duration? = null,
    ) {
        val sql: String =
            """
            DELETE FROM public.$table WHERE ($key) IN (
                SELECT $key FROM public.$table x
                 WHERE x.expires_at <= pg_catalog.clock_timestamp() - make_interval(secs => :seconds)
                 ${unless.joinToString(" ") { "AND NOT EXISTS ($it)" }}
                 ORDER BY x.expires_at LIMIT :limit FOR UPDATE SKIP LOCKED)
            """.trimIndent()
    }

    companion object {
        /** How long a finished grant, code, family, originating action or sign-in stays readable after it expired. */
        val DEFAULT_EVIDENCE: Duration = Duration.ofDays(30)
        const val KEYS_RETIRED = "signing_keys_retired"
        const val DEFAULT_BATCH_SIZE = 500
        const val DEFAULT_MAX_BATCHES = 20
        private val ATTEMPT_EVIDENCE: Duration = Duration.ofDays(1)
        private val LOG = LoggerFactory.getLogger(OauthRetentionPurge::class.java)

        private fun waiting(
            kinds: String,
            id: String,
        ) = "SELECT 1 FROM public.oauth_revocation_targets t WHERE t.target_kind IN ($kinds) AND t.target_id = $id::text " +
            "AND t.settled_at IS NULL"

        private val STEPS =
            listOf(
                Step("assertion_ids", "oauth_assertion_ids", "client_id, jti_digest", emptyList(), Duration.ZERO),
                Step(
                    "grants",
                    "oauth_grants",
                    "id",
                    listOf(
                        "SELECT 1 FROM public.oauth_grants child WHERE child.parent_grant_id = x.id",
                        "SELECT 1 FROM public.oauth_write_provenance p WHERE p.grant_id = x.id",
                        waiting("'code_child', 'consent', 'service'", "x.family_id"),
                    ),
                ),
                Step("codes", "oauth_codes", "id", listOf("SELECT 1 FROM public.oauth_grants g WHERE g.code_id = x.id")),
                Step(
                    "attempts",
                    "oauth_attempts",
                    "id",
                    listOf("SELECT 1 FROM public.oauth_codes c WHERE c.attempt_id = x.id"),
                    ATTEMPT_EVIDENCE,
                ),
                Step(
                    "families",
                    "oauth_families",
                    "id",
                    listOf(
                        "SELECT 1 FROM public.oauth_grants g WHERE g.family_id = x.id",
                        "SELECT 1 FROM public.oauth_codes c WHERE c.family_id = x.id OR c.minted_family_id = x.id",
                        waiting("'code_child', 'consent', 'service'", "x.id"),
                    ),
                ),
                Step(
                    "origin_authorities",
                    "oauth_system_origin_authorities",
                    "id",
                    listOf(
                        "SELECT 1 FROM public.oauth_families f WHERE f.authority_id = x.id",
                        "SELECT 1 FROM public.oauth_grant_authorities g WHERE g.authority_id = x.id",
                        waiting("'origin_authority'", "x.id"),
                    ),
                ),
                Step(
                    "sign_ins",
                    "oauth_system_ceremonies",
                    "id",
                    listOf(
                        "SELECT 1 FROM public.oauth_attempts a WHERE a.member_id = x.member_id AND a.ceremony_id = x.id",
                        "SELECT 1 FROM public.oauth_codes c WHERE c.ceremony_id = x.id",
                        "SELECT 1 FROM public.oauth_families f WHERE f.ceremony_id = x.id",
                        "SELECT 1 FROM public.oauth_grants g WHERE g.ceremony_id = x.id",
                        "SELECT 1 FROM public.oauth_system_origin_authorities o WHERE o.ceremony_id = x.id",
                        "SELECT 1 FROM public.oauth_revocations r WHERE r.id = x.receipt_id AND r.state = 'PENDING'",
                    ),
                ),
            )
    }
}
