package co.datapipelines.auth.oauth

import jakarta.servlet.http.Cookie
import jakarta.servlet.http.HttpServletRequest
import java.util.UUID

/**
 * Carries a waiting authorization request through the management login (#1239 §A.1).
 *
 * The browser holds only the attempt's random locator. The login binds that attempt to its own MFA pre-session, and the
 * verified second factor gives it the member and the sign-in it may continue for. Only then does the login return to
 * [OauthPaths.AUTHORIZE]; every other login keeps its ordinary destination. No caller names a return path here.
 */
interface SignInResumption {
    /** Binds the pending attempt of [locator] to the pre-session [challengeId]; an unknown or spent locator binds nothing. */
    fun bind(
        locator: String,
        challengeId: UUID,
    )

    /** The pre-session [from] was replaced by [to] within one login (the forced password change). */
    fun move(
        from: UUID,
        to: UUID,
    )

    /** Joins the transaction that issues the session of [signIn]; true when an attempt was waiting for [challengeId]. */
    fun complete(
        challengeId: UUID,
        signIn: SignInPin,
    ): Boolean

    /** The issuer is off: no attempt exists and no login resumes one. */
    object None : SignInResumption {
        override fun bind(
            locator: String,
            challengeId: UUID,
        ) = Unit

        override fun move(
            from: UUID,
            to: UUID,
        ) = Unit

        override fun complete(
            challengeId: UUID,
            signIn: SignInPin,
        ): Boolean = false
    }
}

/** The System attempts of this deployment. */
class SystemSignInResumption(
    private val attempts: SystemAttemptRepository,
) : SignInResumption {
    override fun bind(
        locator: String,
        challengeId: UUID,
    ) {
        attempts.bindLogin(OpaqueSecrets.locatorDigest(locator), challengeId)
    }

    override fun move(
        from: UUID,
        to: UUID,
    ) {
        attempts.moveLogin(from, to)
    }

    override fun complete(
        challengeId: UUID,
        signIn: SignInPin,
    ): Boolean = attempts.completeLogin(challengeId, signIn)
}

/**
 * The cookie that holds a browser's attempt locator. It is host-only and `Secure` by its prefix, unreadable to script, and
 * `Lax` because the return from an identity provider is a cross-site navigation. It authenticates nothing.
 */
object AttemptCookie {
    const val NAME = "__Host-dp_oauth_attempt"
    private val LOCATOR = Regex("[A-Za-z0-9_-]{43}")

    /** The locator this browser presents, or null when it holds none or more than one. */
    fun read(request: HttpServletRequest): String? =
        request.cookies
            ?.filter { it.name == NAME }
            ?.singleOrNull()
            ?.value
            ?.takeIf(LOCATOR::matches)

    fun of(
        locator: String,
        ttlSeconds: Long,
    ): Cookie = cookie(locator, Math.toIntExact(ttlSeconds))

    fun cleared(): Cookie = cookie("", 0)

    private fun cookie(
        value: String,
        maxAgeSeconds: Int,
    ): Cookie =
        Cookie(NAME, value).apply {
            isHttpOnly = true
            secure = true
            path = "/"
            maxAge = maxAgeSeconds
            setAttribute("SameSite", "Lax")
        }
}
