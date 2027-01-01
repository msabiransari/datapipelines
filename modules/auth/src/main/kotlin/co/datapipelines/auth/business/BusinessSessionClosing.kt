package co.datapipelines.auth.business

/**
 * The one statement that closes Business sessions and everything issued from them (#1239, Business V7): the session
 * bearers, the page proof, the unspent evidence it was opened with, and the grant families with their tokens. It is a single
 * statement so no caller can close the session and leave a credential of it live, and no reader can observe one without the
 * other.
 */
internal object BusinessSessionClosing {
    /** Every state a session can still be used in. A closing statement that lists fewer leaves a session behind. */
    private const val LIVE_STATES = "'UNBOUND', 'NO_ACCESS', 'CHOOSING', 'ACTIVE', 'ACTING', 'PENDING_TRANSITION'"

    /**
     * Locks the matching sessions (alias `s`) in id order, ends them and their dependents, and returns how many sessions
     * ended. [condition] is always one of the repository's fixed fragments.
     */
    fun closing(condition: String): String =
        """
        WITH ended AS (
            UPDATE business_auth.sessions
               SET state = 'REVOKED', session_revision = session_revision + 1, updated_at = clock_timestamp(),
                   ended_at = CASE WHEN protocol THEN clock_timestamp() ELSE ended_at END
             WHERE sid IN (
                   SELECT s.sid FROM business_auth.sessions s
                    WHERE s.state IN ($LIVE_STATES) AND $condition
                    ORDER BY s.sid
                      FOR UPDATE
             )
            RETURNING sid, evidence_proof_id
        ),
        closed_evidence AS (
            UPDATE business_auth.oauth_sign_in_proofs
               SET state = 'CLOSED', consumed_at = clock_timestamp(), evidence_sealed = NULL
             WHERE state = 'ISSUED' AND id IN (SELECT evidence_proof_id FROM ended WHERE evidence_proof_id IS NOT NULL)
        ),
        closed_bearers AS (
            UPDATE business_auth.session_bearers SET state = 'CLOSED', closed_at = clock_timestamp()
             WHERE state = 'LIVE' AND session_id IN (SELECT sid FROM ended)
        ),
        closed_proofs AS (
            UPDATE business_auth.page_proofs SET state = 'CLOSED', closed_at = clock_timestamp()
             WHERE state = 'LIVE' AND session_id IN (SELECT sid FROM ended)
        ),
        closed_families AS (
            UPDATE business_auth.oauth_families
               SET state = 'CLOSED', closed_at = clock_timestamp(), close_cause = 'session_closed', revision = revision + 1
             WHERE state = 'OPEN' AND session_id IN (SELECT sid FROM ended)
        ),
        closed_grants AS (
            UPDATE business_auth.oauth_grants
               SET state = 'REVOKED', revoked_at = clock_timestamp(), revision = revision + 1
             WHERE state = 'ACTIVE' AND session_id IN (SELECT sid FROM ended)
        )
        SELECT count(*) FROM ended
        """.trimIndent()

    /**
     * Closes the unused opening grants a command withdraws before any session exists for them. [condition] names the
     * columns of the opening grant (alias `o`).
     */
    fun closingOpenings(condition: String): String =
        """
        UPDATE business_auth.opening_grants SET state = 'CLOSED', consumed_at = clock_timestamp()
         WHERE id IN (
               SELECT o.id FROM business_auth.opening_grants o
                WHERE o.state = 'ISSUED' AND $condition
                ORDER BY o.id
                  FOR UPDATE
         )
        """.trimIndent()
}
