package co.datapipelines.application.transition

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.springframework.jdbc.core.JdbcTemplate

/**
 * Reads the transition a real closure stored and compares it with the shapes metadata-db §4.104 lists (#1239). The expected
 * values are written out here on purpose: this is the oracle of the writer, the constraint and the recogniser alike.
 */
internal object StoredOauthClosures {
    fun systemFamily(
        jdbc: JdbcTemplate,
        kind: String,
        id: String,
    ) = assertExact(jdbc, "system", "grant.remove", "oauth:$kind:$id", "grant", "${AUTHORITY.getValue(kind)}:$id")

    fun businessFamily(
        jdbc: JdbcTemplate,
        kind: String,
        id: String,
    ) = assertExact(jdbc, "business", "grant.remove", "oauth:$kind:$id", "grant", "${AUTHORITY.getValue(kind)}:$id")

    fun systemKey(
        jdbc: JdbcTemplate,
        kid: String,
    ) = assertExact(jdbc, "system", KEY_ACTION, "oauth:signing_key:$kid", "binding", "18:issuer-signing-key|13:dp-system+jwt|43:$kid")

    fun businessKey(
        jdbc: JdbcTemplate,
        kid: String,
    ) = assertExact(jdbc, "business", KEY_ACTION, "oauth:signing_key:$kid", "binding", "18:issuer-signing-key|15:dp-business+jwt|45:$kid")

    /** The one completed row of [targetRef], column by column, and its only fence at the epoch it advanced it to. */
    private fun assertExact(
        jdbc: JdbcTemplate,
        side: String,
        action: String,
        targetRef: String,
        authorityKind: String,
        authorityId: String,
    ) = withClue("the closure of $side ${targetRef.substringBeforeLast(':')}") {
        val executor = "oauth-closure-$side"
        jdbc.queryForList("SELECT $COLUMNS FROM public.write_transitions WHERE target_ref = ?", targetRef) shouldBe
            listOf(
                mapOf(
                    "action" to action,
                    "namespace" to side,
                    "scope" to side,
                    "caller_kind" to "maintenance",
                    "caller_id" to executor,
                    "client_id" to executor,
                    "subject_id" to executor,
                    "actor_id" to null,
                    "sid" to null,
                    "tenant_id" to null,
                    "workspace_id" to null,
                    "authority_namespace" to side,
                    "authority_kind" to authorityKind,
                    "authority_id" to authorityId,
                    "proof_kind" to "oauth_internal",
                    "proof_digest" to null,
                    "proof_expires_at" to null,
                    "state" to "completed",
                ),
            )
        jdbc.queryForList(
            "SELECT f.closed, f.epoch = a.advanced_epoch AND f.epoch > 1 AS advanced FROM public.write_transition_fences a " +
                "JOIN public.write_transitions t USING (transition_id) JOIN public.write_fences f USING (fence_key) WHERE t.target_ref = ?",
            targetRef,
        ) shouldBe listOf(mapOf("closed" to true, "advanced" to true))
    }

    private const val KEY_ACTION = "authority.invalidate"
    private const val COLUMNS =
        "action, namespace, scope, caller_kind, caller_id, client_id, subject_id, actor_id, sid, tenant_id, workspace_id, " +
            "authority_namespace, authority_kind, authority_id, proof_kind, proof_digest, proof_expires_at, state"
    private val AUTHORITY =
        mapOf(
            "code_child" to "oauth-family",
            "consent" to "oauth-consent",
            "service" to "oauth-service",
            "origin_authority" to "oauth-action",
        )
}
