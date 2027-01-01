package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.OauthError
import jakarta.servlet.http.HttpServletRequest
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import java.util.UUID

/** A protocol refusal on its way to the answer; [retryAfterSeconds] accompanies an exhausted budget. */
class OauthRefusal(
    val error: OauthError,
    val retryAfterSeconds: Long? = null,
) : OAuth2AuthenticationException(OAuth2Error(error.code))

internal fun refuseRequest(error: OauthError = OauthError.INVALID_REQUEST): Nothing = throw OauthRefusal(error)

/**
 * The parameters of one request, read against one closed form: every name is known and appears once. A parameter sent
 * without a value counts as omitted (RFC 6749 §3.1). No message repeats a value.
 */
class OauthForm private constructor(
    private val values: Map<String, String>,
) {
    val isEmpty: Boolean get() = values.isEmpty()

    fun optional(
        name: String,
        maxChars: Int,
    ): String? = values[name]?.also { if (it.length > maxChars) refuseRequest() }

    fun required(
        name: String,
        maxChars: Int,
    ): String = optional(name, maxChars) ?: refuseRequest()

    fun requireValue(
        name: String,
        expected: String,
        error: OauthError = OauthError.INVALID_REQUEST,
    ) {
        if (required(name, MAX_CONSTANT) != expected) refuseRequest(error)
    }

    /** The canonical UUID of [name], or null when omitted; any other text is [error]. */
    fun uuid(
        name: String,
        error: OauthError = OauthError.INVALID_REQUEST,
    ): UUID? {
        val text = optional(name, MAX_ID) ?: return null
        val parsed = runCatching { UUID.fromString(text) }.getOrNull()
        return parsed?.takeIf { it.toString() == text } ?: refuseRequest(error)
    }

    companion object {
        const val MAX_ID = 256
        const val MAX_URI = 2048
        const val MAX_SCOPE = 512
        const val MAX_STATE = 1024
        const val MAX_TOKEN = 8192
        const val MAX_CODE = 128
        private const val MAX_CONSTANT = 128

        fun of(
            request: HttpServletRequest,
            names: Set<String>,
        ): OauthForm {
            val sent = request.parameterMap
            if (sent.any { (name, values) -> name !in names || values.size != 1 }) refuseRequest()
            return OauthForm(sent.mapValues { it.value.single() }.filterValues { it.isNotEmpty() })
        }
    }
}
