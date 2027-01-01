package co.datapipelines.integration

/**
 * One `write_transitions` row of a private OAuth closure as its two real writers store it (#1239, metadata-db §4.104), held
 * as SQL expressions so that a test varies exactly one column. The nine exact shapes are written out here on purpose: this
 * table is the oracle, not a call into the code it judges.
 */
internal data class OauthInternalRow(
    private val columns: Map<String, String>,
) {
    /** The same row with [column] holding the SQL expression [sql]. */
    fun with(
        column: String,
        sql: String,
    ): OauthInternalRow {
        require(column in columns) { "no such column: $column" }
        return OauthInternalRow(columns + (column to sql))
    }

    fun withText(
        column: String,
        value: String,
    ): OauthInternalRow = with(column, "'$value'")

    /** The SQL expression of the stored authority id. */
    fun authorityId(): String = columns.getValue("authority_id")

    /** The closure of another executor: a maintenance row names its executor as caller, client and subject. */
    fun executedBy(executor: String): OauthInternalRow =
        listOf("caller_id", "client_id", "subject_id").fold(this) { row, column -> row.withText(column, executor) }

    fun insert(table: String = "public.write_transitions"): String =
        "INSERT INTO $table (${columns.keys.joinToString()}) VALUES (${columns.values.joinToString()})"

    companion object {
        const val ID = "8f1c2d3e-0000-4000-8000-000000000001"
        const val OTHER_ID = "8f1c2d3e-0000-4000-8000-000000000002"

        /** The nine shapes, by a safe label. */
        val EXACT: Map<String, OauthInternalRow> =
            mapOf(
                "system code child" to family("system", "code_child", "oauth-family"),
                "system consent" to family("system", "consent", "oauth-consent"),
                "system service" to family("system", "service", "oauth-service"),
                "system originating action" to family("system", "origin_authority", "oauth-action"),
                "system signing key" to key("system", "18:issuer-signing-key|13:dp-system+jwt|43:system-$ID"),
                "business code child" to family("business", "code_child", "oauth-family"),
                "business consent" to family("business", "consent", "oauth-consent"),
                "business service" to family("business", "service", "oauth-service"),
                "business signing key" to key("business", "18:issuer-signing-key|15:dp-business+jwt|45:business-$ID"),
            )

        fun family(
            side: String,
            kind: String,
            authority: String,
        ): OauthInternalRow = row(side, "grant.remove", "oauth:$kind:$ID", "grant", "$authority:$ID")

        fun key(
            side: String,
            authority: String,
        ): OauthInternalRow = row(side, "authority.invalidate", "oauth:signing_key:$side-$ID", "binding", authority)

        private fun row(
            side: String,
            action: String,
            targetRef: String,
            authorityKind: String,
            authorityId: String,
        ): OauthInternalRow {
            val digest = "sha256(gen_random_uuid()::text::bytea)"
            return OauthInternalRow(
                mapOf(
                    "transition_id" to "gen_random_uuid()",
                    "command_id" to digest,
                    "command_digest" to digest,
                    "original_proof_digest" to digest,
                    "caller_kind" to "'maintenance'",
                    "caller_id" to "'oauth-closure-$side'",
                    "client_id" to "'oauth-closure-$side'",
                    "subject_id" to "'oauth-closure-$side'",
                    "actor_id" to "NULL",
                    "sid" to "NULL",
                    "tenant_id" to "NULL",
                    "workspace_id" to "NULL",
                    "action" to "'$action'",
                    "namespace" to "'$side'",
                    "scope" to "'$side'",
                    "target_ref" to "'$targetRef'",
                    "target_pins_json" to "jsonb_build_object('v', '1', 'action', '$action')",
                    "proof_kind" to "'oauth_internal'",
                    "proof_digest" to "NULL",
                    "proof_expires_at" to "NULL",
                    "expected_revision" to "1",
                    "pending_revision" to "2",
                    "active_revision" to "1",
                    "state" to "'pending'",
                    "created_at" to "now()",
                    "authority_namespace" to "'$side'",
                    "authority_kind" to "'$authorityKind'",
                    "authority_id" to "'$authorityId'",
                ),
            )
        }
    }
}
