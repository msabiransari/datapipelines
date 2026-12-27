package co.datapipelines.auth.oauth

import java.time.Duration

/** One table's rows past their end by [keep], or by the evidence horizon when null, that nothing in [unless] needs. */
internal class OauthRetentionStep(
    val name: String,
    table: String,
    key: String,
    unless: List<String> = emptyList(),
    val keep: Duration? = null,
    /** When the row ended, where that is not its own expiry column. */
    endedAt: String = "x.expires_at",
) {
    val sql: String =
        """
        DELETE FROM $table WHERE ($key) IN (
            SELECT $key FROM $table x
             WHERE $endedAt <= pg_catalog.clock_timestamp() - make_interval(secs => :seconds)
             ${unless.joinToString(" ") { "AND NOT EXISTS ($it)" }}
             ORDER BY $endedAt LIMIT :limit FOR UPDATE OF x SKIP LOCKED)
        """.trimIndent()
}

/**
 * Sealed identities that outlived their use, erased while the row that held them stays for as long as something names it.
 * [erase] is the whole assignment, and [holding] selects the rows that still hold one.
 */
internal class OauthErasureStep(
    val name: String,
    table: String,
    erase: String,
    holding: String,
) {
    val sql: String =
        """
        UPDATE $table SET $erase WHERE id IN (
            SELECT x.id FROM $table x
             WHERE x.expires_at <= pg_catalog.clock_timestamp() AND $holding
             ORDER BY x.expires_at LIMIT :limit FOR UPDATE OF x SKIP LOCKED)
        """.trimIndent()
}

/** What the retention step deletes on each side, children before parents (metadata-db §8.8). */
internal object OauthRetentionSteps {
    /** How long a finished sign-in attempt, and what a browser held only for minutes, stays readable. */
    val ATTEMPT_EVIDENCE: Duration = Duration.ofDays(1)
    private const val FAMILY_KINDS = "'code_child', 'consent', 'service'"

    /** An unsettled receipt still names the row. */
    private fun waiting(
        schema: String,
        kinds: String,
        id: String,
    ) = "SELECT 1 FROM $schema.oauth_revocation_targets t WHERE t.target_kind IN ($kinds) AND t.target_id = $id::text " +
        "AND t.settled_at IS NULL"

    private fun assertionIds(schema: String) =
        OauthRetentionStep("assertion_ids", "$schema.oauth_assertion_ids", "client_id, jti_digest", keep = Duration.ZERO)

    val SYSTEM: List<OauthRetentionStep> =
        listOf(
            assertionIds("public"),
            OauthRetentionStep(
                "grants",
                "public.oauth_grants",
                "id",
                listOf(
                    "SELECT 1 FROM public.oauth_grants child WHERE child.parent_grant_id = x.id",
                    "SELECT 1 FROM public.oauth_write_provenance p WHERE p.grant_id = x.id",
                    waiting("public", FAMILY_KINDS, "x.family_id"),
                ),
            ),
            OauthRetentionStep("codes", "public.oauth_codes", "id", listOf("SELECT 1 FROM public.oauth_grants g WHERE g.code_id = x.id")),
            OauthRetentionStep(
                "attempts",
                "public.oauth_attempts",
                "id",
                listOf("SELECT 1 FROM public.oauth_codes c WHERE c.attempt_id = x.id"),
                ATTEMPT_EVIDENCE,
            ),
            OauthRetentionStep(
                "families",
                "public.oauth_families",
                "id",
                listOf(
                    "SELECT 1 FROM public.oauth_grants g WHERE g.family_id = x.id",
                    "SELECT 1 FROM public.oauth_codes c WHERE c.family_id = x.id OR c.minted_family_id = x.id",
                    waiting("public", FAMILY_KINDS, "x.id"),
                ),
            ),
            OauthRetentionStep(
                "origin_authorities",
                "public.oauth_system_origin_authorities",
                "id",
                listOf(
                    "SELECT 1 FROM public.oauth_families f WHERE f.authority_id = x.id",
                    "SELECT 1 FROM public.oauth_grant_authorities g WHERE g.authority_id = x.id",
                    waiting("public", "'origin_authority'", "x.id"),
                ),
            ),
            OauthRetentionStep(
                "sign_ins",
                "public.oauth_system_ceremonies",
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

    /** Nobody can use an expired proof or complete an expired attempt, so neither keeps whom it was about. */
    val BUSINESS_ERASURES: List<OauthErasureStep> =
        listOf(
            OauthErasureStep(
                "sign_in_proofs_closed",
                "business_auth.oauth_sign_in_proofs",
                "state = 'CLOSED', consumed_at = pg_catalog.clock_timestamp(), evidence_sealed = NULL",
                "x.state = 'ISSUED'",
            ),
            OauthErasureStep(
                "callback_records_erased",
                "business_auth.oauth_attempts",
                "verified_sealed = NULL, verified_key_version = NULL, revision = revision + 1",
                "x.verified_sealed IS NOT NULL",
            ),
        )

    /** Session rows themselves stay: they are the audit trail of who was signed in, and the login may not delete them. */
    val BUSINESS: List<OauthRetentionStep> =
        listOf(
            assertionIds("business_auth"),
            OauthRetentionStep("session_bearers", "business_auth.session_bearers", "id", keep = ATTEMPT_EVIDENCE),
            OauthRetentionStep(
                "page_proofs",
                "business_auth.page_proofs",
                "id",
                keep = ATTEMPT_EVIDENCE,
                endedAt = "COALESCE(x.closed_at, (SELECT s.expires_at FROM business_auth.sessions s WHERE s.sid = x.session_id))",
            ),
            OauthRetentionStep("opening_grants", "business_auth.opening_grants", "id", keep = ATTEMPT_EVIDENCE),
            OauthRetentionStep(
                "grants",
                "business_auth.oauth_grants",
                "id",
                listOf(
                    "SELECT 1 FROM business_auth.oauth_grants child WHERE child.parent_grant_id = x.id",
                    "SELECT 1 FROM business_auth.oauth_families f WHERE f.subject_token_id = x.id AND f.state = 'OPEN'",
                    "SELECT 1 FROM business_auth.oauth_write_provenance p WHERE p.grant_id = x.id",
                    waiting("business_auth", FAMILY_KINDS, "x.family_id"),
                ),
            ),
            OauthRetentionStep(
                "codes",
                "business_auth.oauth_codes",
                "id",
                listOf(
                    "SELECT 1 FROM business_auth.oauth_grants g WHERE g.code_id = x.id",
                    "SELECT 1 FROM business_auth.opening_grants o WHERE o.code_id = x.id",
                ),
            ),
            OauthRetentionStep(
                "sign_in_proofs",
                "business_auth.oauth_sign_in_proofs",
                "id",
                listOf(
                    "SELECT 1 FROM business_auth.oauth_codes c WHERE c.evidence_proof_id = x.id",
                    "SELECT 1 FROM business_auth.sessions s WHERE s.evidence_proof_id = x.id",
                ),
                ATTEMPT_EVIDENCE,
            ),
            OauthRetentionStep(
                "attempts",
                "business_auth.oauth_attempts",
                "id",
                listOf(
                    "SELECT 1 FROM business_auth.oauth_codes c WHERE c.attempt_id = x.id",
                    "SELECT 1 FROM business_auth.oauth_sign_in_proofs p WHERE p.attempt_id = x.id",
                ),
                ATTEMPT_EVIDENCE,
            ),
            OauthRetentionStep(
                "families",
                "business_auth.oauth_families",
                "id",
                listOf(
                    "SELECT 1 FROM business_auth.oauth_grants g WHERE g.family_id = x.id",
                    "SELECT 1 FROM business_auth.oauth_codes c WHERE c.minted_family_id = x.id",
                    "SELECT 1 FROM business_auth.opening_grants o WHERE o.family_id = x.id",
                    waiting("business_auth", FAMILY_KINDS, "x.id"),
                ),
            ),
        )
}
