package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.UpstreamSecrets
import java.util.UUID

/** The sealed parts of a Business attempt: the client's own state, and what this server sent to the provider. */
internal object AttemptSecrets {
    private const val SEPARATOR = "."

    fun stateContext(id: UUID): String = "business-attempt-state:$id"

    fun upstreamContext(id: UUID): String = "business-attempt-upstream:$id"

    /** All three values are base64url, so the separator never occurs in one. */
    fun encode(secrets: UpstreamSecrets): String = listOf(secrets.state, secrets.nonce, secrets.codeVerifier).joinToString(SEPARATOR)

    fun decode(opened: String): UpstreamSecrets {
        val (state, nonce, verifier) = opened.split(SEPARATOR).also { require(it.size == PARTS) { "Unsupported attempt secrets" } }
        return UpstreamSecrets(state, nonce, verifier)
    }

    private const val PARTS = 3
}
