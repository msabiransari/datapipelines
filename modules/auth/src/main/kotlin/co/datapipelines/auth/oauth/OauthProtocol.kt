package co.datapipelines.auth.oauth

import co.datapipelines.auth.AuthAdmissionLimiter
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import org.apache.hc.client5.http.psl.PublicSuffixMatcherLoader
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.Locale
import java.util.UUID

/** The OAuth error codes this issuer answers with; [status] is used when the error is not carried by a redirect. */
enum class OauthError(
    val code: String,
    val status: Int,
) {
    INVALID_REQUEST("invalid_request", STATUS_BAD_REQUEST),
    INVALID_CLIENT("invalid_client", STATUS_UNAUTHORIZED),
    INVALID_GRANT("invalid_grant", STATUS_BAD_REQUEST),
    INVALID_SCOPE("invalid_scope", STATUS_BAD_REQUEST),
    INVALID_TARGET("invalid_target", STATUS_BAD_REQUEST),
    UNAUTHORIZED_CLIENT("unauthorized_client", STATUS_BAD_REQUEST),
    UNSUPPORTED_GRANT_TYPE("unsupported_grant_type", STATUS_BAD_REQUEST),
    UNSUPPORTED_RESPONSE_TYPE("unsupported_response_type", STATUS_BAD_REQUEST),
    UNSUPPORTED_TOKEN_TYPE("unsupported_token_type", STATUS_BAD_REQUEST),
    ACCESS_DENIED("access_denied", STATUS_FORBIDDEN),
    RATE_LIMITED("rate_limited", STATUS_TOO_MANY),
    TEMPORARILY_UNAVAILABLE("temporarily_unavailable", STATUS_UNAVAILABLE),
}

private const val STATUS_BAD_REQUEST = 400
private const val STATUS_UNAUTHORIZED = 401
private const val STATUS_FORBIDDEN = 403
private const val STATUS_TOO_MANY = 429
private const val STATUS_UNAVAILABLE = 503

/** The exact endpoints and audiences of one issuer, all derived from the configured origin and never from a request. */
class IssuerEndpoints(
    origin: String,
) {
    /** The canonical issuer: scheme, host and optional port, no path and no trailing slash. */
    val issuer: String = origin.trimEnd('/')
    val authorize: String = issuer + OauthPaths.AUTHORIZE
    val token: String = issuer + OauthPaths.TOKEN
    val revoke: String = issuer + OauthPaths.REVOKE

    /** The System serving resource. */
    val systemResource: String = issuer + OauthPaths.SYSTEM_RESOURCE

    /** The Business serving resource. */
    val businessResource: String = issuer + OauthPaths.BUSINESS_RESOURCE

    private val host: String = hostOf(issuer).orEmpty()

    /**
     * True when a page at [origin] is on this issuer's site, so that its credentialed requests carry a `SameSite=Strict` cookie
     * of the issuer. Both are HTTPS and share one registrable domain; the port does not matter. A host without a registrable
     * domain (an address, a public suffix, a single label) shares its site with nobody but itself.
     */
    fun sameSite(origin: String): Boolean {
        val other = hostOf(origin) ?: return false
        return other == host || registrableDomain(other)?.let { it == registrableDomain(host) } == true
    }

    /** The one return the provider registered as [registrationId] may send a Business sign-in to. */
    fun businessCallback(registrationId: String): String = "$issuer${OauthPaths.BUSINESS_CALLBACK}/$registrationId"

    init {
        val uri = URI(issuer)
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.rawPath.isNullOrEmpty()) { "The issuer is an HTTPS origin" }
        require(uri.rawQuery == null && uri.rawFragment == null && uri.rawUserInfo == null) { "The issuer is an HTTPS origin" }
    }

    private companion object {
        /** A host whose last label is a number is an IPv4 address to a browser, however it is written. */
        val NUMERIC_END = Regex("(?:.*\\.)?(?:\\d+|0x[0-9a-f]*)")

        /** The lower-case host of an HTTPS origin; null for anything else. */
        fun hostOf(origin: String): String? =
            try {
                URI(origin).takeIf { it.scheme.equals("https", ignoreCase = true) }?.host?.lowercase(Locale.ROOT)
            } catch (_: URISyntaxException) {
                null
            }

        fun registrableDomain(host: String): String? =
            host
                .takeUnless { it.startsWith("[") || it.endsWith(".") || NUMERIC_END.matches(it) }
                ?.let(PublicSuffixMatcherLoader.getDefault()::getDomainRoot)
    }
}

/** The protocol routes (#1239 Roles). Each is mounted by its own conditional chain with an exact method. */
object OauthPaths {
    const val AUTHORIZE = "/oauth2/authorize"
    const val TOKEN = "/oauth2/token"
    const val REVOKE = "/oauth2/revoke"
    const val ISSUER_METADATA = "/.well-known/oauth-authorization-server"
    const val SYSTEM_RESOURCE = "/api/system/v1/"
    const val SYSTEM_RESOURCE_METADATA = "/.well-known/oauth-protected-resource/api/system/v1/"
    const val SYSTEM_KEYS = "/.well-known/system-jwks.json"
    const val BUSINESS_RESOURCE = "/api/business/v1/"
    const val BUSINESS_RESOURCE_METADATA = "/.well-known/oauth-protected-resource/api/business/v1/"
    const val BUSINESS_KEYS = "/.well-known/business-jwks.json"
    const val BUSINESS_PROVIDERS = "/api/business/v1/providers"
    const val BUSINESS_OPEN = "/api/business/v1/open"

    /** Followed by one path segment, the provider's registration id. */
    const val BUSINESS_CALLBACK = "/oauth2/business/callback"
}

/** Opaque protocol secrets: 256 random bits, stored only as a digest that names what the secret is for. */
object OpaqueSecrets {
    private const val BYTES = 32
    private val random = SecureRandom()

    fun generate(): String = ByteArray(BYTES).also(random::nextBytes).let(Base64.getUrlEncoder().withoutPadding()::encodeToString)

    fun locatorDigest(value: String): ByteArray = digest("oauth-attempt-locator", value)

    fun codeDigest(value: String): ByteArray = digest("oauth-code", value)

    fun assertionDigest(jti: String): ByteArray = digest("oauth-assertion-jti", jti)

    /** The state this issuer sends to an upstream provider; never the client's own. */
    fun upstreamStateDigest(value: String): ByteArray = digest("oauth-upstream-state", value)

    fun openingDigest(value: String): ByteArray = digest("business-opening-grant", value)

    fun sessionLocatorDigest(value: String): ByteArray = digest("business-session-locator", value)

    fun sessionBearerDigest(value: String): ByteArray = digest("business-session-bearer", value)

    fun pageProofDigest(value: String): ByteArray = digest("business-page-proof", value)

    fun signInProofDigest(value: String): ByteArray = digest("business-sign-in-proof", value)

    private fun digest(
        domain: String,
        value: String,
    ): ByteArray = MessageDigest.getInstance("SHA-256").digest("$domain\u0000$value".toByteArray(Charsets.UTF_8))
}

/** RFC 7636 S256, the only challenge method this issuer knows. */
object Pkce {
    private val CHALLENGE = Regex("[A-Za-z0-9_-]{43}")
    private val VERIFIER = Regex("[A-Za-z0-9._~-]{43,128}")

    fun isChallenge(value: String): Boolean = CHALLENGE.matches(value)

    fun isVerifier(value: String): Boolean = VERIFIER.matches(value)

    fun matches(
        verifier: String,
        challenge: String,
    ): Boolean {
        val computed = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val expected = Base64.getUrlEncoder().withoutPadding().encodeToString(computed)
        return MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), challenge.toByteArray(Charsets.US_ASCII))
    }
}

/**
 * The management session a browser presented, already verified by the management login path. The credential pins are the ones
 * that session proved; a password session has neither.
 */
data class PresentedSignIn(
    val pin: SignInPin,
    val loginMethod: LoginMethod,
    val providerPin: ProviderPin?,
    val bindingPin: LoginBindingPin?,
)

/** What the management cookie of a request turned out to be. */
sealed interface ManagementSession {
    data class Present(
        val signIn: PresentedSignIn,
    ) : ManagementSession

    /** None was presented, or the one that was presented is over and its cookie is cleared. */
    data object Absent : ManagementSession

    /** Nobody can say now; the cookie stays. */
    data object Unavailable : ManagementSession
}

/**
 * Reads, judges and where it is over clears the management session of one request (#1239 §A.1). Nothing of it happens before
 * [read]: a System step calls it once, after it verified the client, the resource and the return, and no Business step has it.
 */
fun interface ManagementSessionReader {
    fun read(): ManagementSession
}

/** Charges the allowance of the client a request authenticated, at most once per request. */
fun interface ClientCharge {
    fun charge(clientId: UUID): AuthAdmissionLimiter.Decision
}

/** A syntactically valid authorization request. Nothing in it is trusted yet. */
data class AuthorizeRequest(
    val clientId: UUID,
    val redirectUri: String,
    val state: String,
    val codeChallenge: String,
    val resource: String,
    val scope: String?,
    val workspaceId: UUID?,
    val providerId: UUID?,
    /** Present exactly for a System delegation pickup, which then has no scope, provider or optional workspace. */
    val pickup: DelegationSelectors? = null,
) {
    override fun toString(): String = "AuthorizeRequest(client=$clientId, resource=$resource, pickup=${pickup != null})"
}

/** What `GET /oauth2/authorize` does next. Only [Return] leaves this server, and only to a verified registered return. */
sealed interface AuthorizeOutcome {
    /** A single-use code for the exact registered return. [toString] never prints it. */
    class Code(
        val redirectUri: String,
        val code: String,
        val state: String,
    ) : AuthorizeOutcome {
        override fun toString(): String = "Code(redirectUri=$redirectUri)"
    }

    /** An error the verified return is told about, with its own state. */
    data class Return(
        val redirectUri: String,
        val error: OauthError,
        val state: String,
    ) : AuthorizeOutcome {
        override fun toString(): String = "Return(redirectUri=$redirectUri, error=${error.code})"
    }

    /** The request waits for a management login; the browser keeps [locator] in its attempt cookie. */
    class LoginRequired(
        val locator: String,
        val ttlSeconds: Long,
    ) : AuthorizeOutcome {
        override fun toString(): String = "LoginRequired(ttlSeconds=$ttlSeconds)"
    }

    /** A Business request that signs in at its provider first; the browser keeps [locator] in its Business attempt cookie. */
    class UpstreamRequired(
        val location: String,
        val locator: String,
        val ttlSeconds: Long,
    ) : AuthorizeOutcome {
        override fun toString(): String = "UpstreamRequired(ttlSeconds=$ttlSeconds)"
    }

    /** A finished link sign-in: the exact registered return learns only that it is over, and gets nothing it could redeem. */
    class LinkCompleted(
        val redirectUri: String,
        val state: String,
    ) : AuthorizeOutcome {
        override fun toString(): String = "LinkCompleted(redirectUri=$redirectUri)"
    }

    /** Nothing about the request is verified enough to leave this server. */
    data class Local(
        val error: OauthError,
    ) : AuthorizeOutcome

    /** A resume with no attempt of this browser and sign-in: the ordinary dashboard, and nothing is minted. */
    data object NothingToResume : AuthorizeOutcome
}

/** A syntactically valid token request of one closed form. No form prints its secrets. */
sealed interface TokenRequest {
    val resource: String

    class Code(
        val code: String,
        val clientId: UUID,
        val redirectUri: String,
        override val resource: String,
        val codeVerifier: String,
        /** The request's `Origin`, which a browser client must present exactly as registered. */
        val origin: String?,
    ) : TokenRequest {
        override fun toString(): String = "Code(client=$clientId, resource=$resource)"
    }

    class ClientCredentials(
        val clientId: UUID?,
        val assertion: String,
        override val resource: String,
        val scope: String?,
        val workspaceId: UUID?,
    ) : TokenRequest {
        override fun toString(): String = "ClientCredentials(resource=$resource)"
    }

    /** The redemption of a delegation pickup code. It is a form of its own, so an ordinary code never passes for one. */
    class Pickup(
        val code: String,
        val clientId: UUID,
        val redirectUri: String,
        override val resource: String,
        val codeVerifier: String,
        val origin: String?,
    ) : TokenRequest {
        override fun toString(): String = "Pickup(client=$clientId, resource=$resource)"
    }

    /** RFC 8693 by a confidential delegation backend, for the member whose [subjectToken] it was handed. */
    @Suppress("LongParameterList") // one closed form, read whole
    class Exchange(
        val clientId: UUID?,
        val assertion: String,
        val subjectToken: String,
        override val resource: String,
        val scope: String?,
        val workspaceId: UUID?,
    ) : TokenRequest {
        override fun toString(): String = "Exchange(resource=$resource)"
    }
}

/** The answer of `POST /oauth2/token`. */
sealed interface TokenOutcome {
    class Issued(
        val clientId: UUID,
        val accessToken: String,
        val expiresInSeconds: Long,
        val scope: String,
        /** RFC 8693 §2.2.1: an exchange also states which kind of token it returned. */
        val exchanged: Boolean = false,
    ) : TokenOutcome {
        override fun toString(): String = "Issued(client=$clientId, scope=$scope, expiresInSeconds=$expiresInSeconds)"
    }

    /** The exchange-only subject token of a redeemed pickup. It opens no resource, here or anywhere. */
    class Subject(
        val subjectToken: String,
        val expiresAt: Instant,
        val generation: Long,
    ) : TokenOutcome {
        override fun toString(): String = "Subject(generation=$generation, expiresAt=$expiresAt)"
    }

    data class Refused(
        val error: OauthError,
    ) : TokenOutcome
}

/** A syntactically valid RFC 7009 request. */
class RevokeRequest(
    val token: String,
    val clientId: UUID?,
    val assertion: String?,
) {
    override fun toString(): String = "RevokeRequest(client=$clientId, authenticated=${assertion != null})"
}

/** The answer of `POST /oauth2/revoke`. [Done] says nothing about whether the token was known. */
sealed interface RevokeOutcome {
    data object Done : RevokeOutcome

    data class Refused(
        val error: OauthError,
        val retryAfterSeconds: Long? = null,
    ) : RevokeOutcome
}

/** Who pays for a protocol request. An id that nothing verified never names a budget of its own. */
sealed interface ClientBudget {
    /** A registered client, whose own per-minute allowance applies; [origin] is a browser client's registered one. */
    data class Registered(
        val clientId: UUID,
        val origin: String?,
    ) : ClientBudget

    /** Unknown here: the caller's address pays instead. */
    data object Unknown : ClientBudget

    data object Unavailable : ClientBudget
}

/** The two routes a client authenticates at; each is the only audience of an assertion presented to it. */
enum class ClientEndpoint { TOKEN, REVOKE }

/** What either side of the issuer answers without a management session (#1239 §A.1 to §A.4). */
interface OauthSideBackend {
    /** Names the payer before any work: a public client by its registration, a confidential one only by a valid [assertion]. */
    fun clientBudget(
        clientId: UUID?,
        assertion: String?,
        endpoint: ClientEndpoint,
    ): ClientBudget

    fun token(
        request: TokenRequest,
        correlationId: String,
    ): TokenOutcome

    /** Asks [charge] once for a revocation that still has something of the client's own to end, before it ends anything. */
    fun revoke(
        request: RevokeRequest,
        charge: ClientCharge,
        correlationId: String,
    ): RevokeOutcome
}

/** The issuer behind the protocol routes; `application` implements it, one half per side. */
interface OauthBackend : OauthSideBackend {
    fun authorize(
        request: AuthorizeRequest,
        session: ManagementSessionReader,
    ): AuthorizeOutcome

    /** Continues the attempt whose [locator] this browser holds, for the sign-in that completed its login. */
    fun resume(
        locator: String?,
        session: ManagementSessionReader,
    ): AuthorizeOutcome
}
