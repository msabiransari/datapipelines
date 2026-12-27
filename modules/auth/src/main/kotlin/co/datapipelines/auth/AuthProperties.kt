package co.datapipelines.auth

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * The internal-JWT signing secret, bound from `datapipelines.jwt.secret`
 * (Configuration §2 — a top-level required key, NOT under `datapipelines.auth`).
 * Kept separate from [AuthProperties] because its YAML home differs.
 */
@ConfigurationProperties(prefix = "datapipelines.jwt")
data class JwtProperties(
    val secret: String = "",
)

/**
 * All `datapipelines.auth.*` keys (Configuration §3.4, auth.md §11).
 *
 * `client-id` → `clientId` etc. is Spring's relaxed binding. `allowlist.domains`
 * binds a comma-separated string to `List<String>` (empty = open provisioning).
 */
@ConfigurationProperties(prefix = "datapipelines.auth")
data class AuthProperties(
    /**
     * `datapipelines.auth.base-url` (Configuration §3.4, auth.md §5.2): the
     * deployment's exact external origin, e.g. `https://dp.example.com` — scheme +
     * host [+ port], no trailing slash. OIDC redirect URIs are built **absolutely**
     * from it, never from request headers, so a hostile `Host`/`X-Forwarded-Host`
     * cannot choose the `redirect_uri` sent to the IdP. Startup fails when it is
     * unset while any OIDC provider is configured ([OidcConfig]).
     */
    val baseUrl: String? = null,
    val oidc: Oidc = Oidc(),
    val jwt: Jwt = Jwt(),
    val allowlist: Allowlist = Allowlist(),
    val apiKeys: ApiKeys = ApiKeys(),
    val rateLimit: RateLimit = RateLimit(),
    val local: Local = Local(),
    /**
     * `datapipelines.auth.trusted-proxies` (Configuration §3.4, deployment.md §6.2): CIDRs of
     * proxies whose `X-Forwarded-For` may be trusted to name the real client. **Shipped
     * default: empty** — the header is then ignored entirely and every client-address key
     * (the login limiter, audit `source_ip`) uses the direct peer, exactly as before the
     * key existed. Each entry must parse as a CIDR (a bare IP is a host CIDR); anything
     * else refuses STARTUP at [ClientAddressResolver] construction — a typo'd range must
     * not silently widen proxy trust.
     */
    val trustedProxies: List<String> = emptyList(),
    /** Configuration §3.4 / auth.md §4.4. `null` = no bootstrap admin. */
    val bootstrapAdminEmail: String? = null,
    /**
     * `datapipelines.auth.cookie-secure` (Configuration §3.4, 075): the `Secure` flag on the
     * cookies this module mints, as a THREE-valued setting. `null`/blank — the shipped
     * default — keeps the historical derivation from [baseUrl]'s scheme (see
     * [secureCookies]); `true`/`false` pin it. `application-hardened.yml` defaults it to
     * `true`, which is the posture table's row: a hardened deployment runs https, and a
     * dropped Secure flag there puts the session cookie on the wire.
     *
     * A String, not a Boolean: "unset" and "false" must stay distinguishable, and a
     * `Boolean?` bound from an empty environment variable is a binder failure, not a null.
     */
    val cookieSecure: String? = null,
    /** Configuration §3.4 (#1417): the raw setting; [ManagementMfaMode] is the decision the application acts on. */
    val mfa: Mfa = Mfa(),
    /**
     * `datapipelines.auth.allow-local-only` (Configuration §3.4, 075): the operator's
     * explicit acknowledgement that a HARDENED deployment runs on local password accounts
     * with no OIDC provider configured. Inert under `development`; under `hardened` the §7
     * rule requires either a configured provider or this flag, and logs the acknowledgement.
     */
    val allowLocalOnly: Boolean = false,
    /**
     * `datapipelines.auth.oauth.*` (dp-auth-spec §4, configuration.md §3.4, #1237): OAuth toggle
     * (defaults false; management MFA runs independently) and shared per-account MFA admission budget.
     */
    val oauth: OAuth = OAuth(),
) {
    data class Oidc(
        val providers: List<Provider> = emptyList(),
        /**
         * Connect and read timeout for the token exchange (both protocols), OAuth2 user-info,
         * emails, OIDC user-info and the ID-token decoder's JWKS fetch — the latter bounded by
         * the same key through the JwtDecoderFactory bean (#686). Startup discovery keeps
         * Spring's separate 30 s bound. Must be 1..2147483 seconds: zero means infinite in
         * SimpleClientHttpRequestFactory, and larger values overflow its signed 32-bit
         * millisecond fields.
         */
        val providerReadTimeoutSeconds: Long = 10,
    )

    /**
     * One `datapipelines.auth.oidc.providers[]` entry (auth.md §5.1, §11.1). Two protocols
     * (#655): an `oidc` entry names only its `issuer-uri` and is discovered; an `oauth2` entry
     * — a provider that speaks OAuth 2.0 without OpenID Connect, GitHub being the shipped one —
     * names its endpoints explicitly, and its identity comes from the user-info endpoint and,
     * when [emailsUri] is set, the verified primary address of the emails endpoint.
     */
    data class Provider(
        val name: String = "",
        val clientId: String = "",
        val clientSecret: String = "",
        /**
         * `protocol` (#655): `oidc` (the default — discovery from [issuerUri], an ID token, the
         * `openid profile email` scopes) or `oauth2` (no discovery: [authorizationUri],
         * [tokenUri], [userInfoUri], [userNameAttribute] and [scopes] are required and
         * [issuerUri] must be empty). Any other value refuses startup (ConfigValidator §7).
         */
        val protocol: String = PROTOCOL_OIDC,
        /** `issuer-uri`: an `oidc` entry's discovery root. Must be EMPTY on an `oauth2` entry. */
        val issuerUri: String = "",
        /** `authorization-uri` (`oauth2` only): where the browser is sent to authorize. */
        val authorizationUri: String = "",
        /** `token-uri` (`oauth2` only): the server-side code-for-token exchange. */
        val tokenUri: String = "",
        /** `user-info-uri` (`oauth2` only): the identity endpoint, read once with the access token. */
        val userInfoUri: String = "",
        /**
         * `user-name-attribute` (`oauth2` only): the user-info attribute whose value becomes
         * `users.provider_subject` — a STABLE, provider-assigned id (GitHub: `id`, never the
         * renameable `login`).
         */
        val userNameAttribute: String = "",
        /** `scopes` (`oauth2` only; an `oidc` entry always asks for `openid profile email`). */
        val scopes: List<String> = emptyList(),
        /**
         * `emails-uri` (`oauth2` only, optional): an endpoint answering a list of
         * `{email, primary, verified}` rows (GitHub's `/user/emails`). When set, the login's
         * address is the `primary` row and it counts as verified only when that row says
         * `verified: true` — the user-info `email` attribute is never read, and
         * [trustEmailWithoutVerifiedClaim] has no effect. Unset, the user-info attributes
         * `email`/`email_verified` are judged under the OIDC rules.
         */
        val emailsUri: String? = null,
        val displayName: String? = null,
        /**
         * `trust-email-without-verified-claim` (auth.md §5.1, #187). Still accepted and stored, but since #1337 (A13) it
         * opens no sign-in: the first claim of a login address needs a boolean `email_verified: true` from the provider,
         * and a returning credential is found by its subject without reading the claim.
         */
        val trustEmailWithoutVerifiedClaim: Boolean = false,
        /**
         * `picture-hosts` (auth.md §11.1, #197): the hosts this provider's `picture` claims
         * live on — the allowlist the avatar proxy (`GET /avatar`) may fetch from. Binds a
         * comma-separated string to `List<String>` (empty = no fetch, the avatar falls back
         * to initials). Measured, NOT derivable from `issuerUri`: Google issues from
         * `accounts.google.com` but serves pictures from `lh3.googleusercontent.com`; Entra's
         * pictures live on Microsoft Graph; a self-hosted Keycloak's pictures sit wherever
         * its operator mapped them. The operator names the hosts the deployment trusts;
         * entries are bare hostnames and are validated where the allowlist is built.
         */
        val pictureHosts: List<String> = emptyList(),
        /** Extra exact origins trusted alongside the issuer for OIDC discovery endpoints at first import. */
        val approvedOrigins: List<String> = emptyList(),
    ) {
        /** A provider may appear inside its parent configuration's diagnostic string. */
        override fun toString(): String = "Provider(name=$name, protocol=$protocol, clientSecret=[REDACTED])"

        /**
         * The one definition of an enabled provider: sign-in registration and the avatar
         * allowlist both read it (#651). A blank client-id leaves the entry dormant.
         */
        val isEnabled: Boolean get() = clientId.isNotBlank()

        /** True for an OAuth 2.0 (non-OIDC) entry — registered with explicit endpoints, no ID token. */
        val isOAuth2: Boolean get() = protocol == PROTOCOL_OAUTH2

        companion object {
            /** The OpenID Connect protocol: discovery, ID token, `openid` scope. The default. */
            const val PROTOCOL_OIDC = "oidc"

            /** OAuth 2.0 without OpenID Connect (#655): explicit endpoints, a user-info identity. */
            const val PROTOCOL_OAUTH2 = "oauth2"
        }
    }

    /**
     * There is deliberately **no** `algorithm` key (AU-API-7): Configuration §3.4
     * does not define one, and HS256 is pinned in [JwtService] code. A configurable
     * signing algorithm is a downgrade lever, not a feature.
     */
    data class Jwt(
        val ttlHours: Long = 8,
    )

    data class Allowlist(
        val domains: List<String> = emptyList(),
    )

    data class ApiKeys(
        val cacheTtlSeconds: Long = 60,
    )

    data class RateLimit(
        val loginPerMinute: Int = 10,
    )

    /**
     * Optional local username/password accounts (Configuration §3.4, auth.md §5A).
     * Disabled by default: an OIDC-only deployment behaves exactly as before.
     *
     * [bootstrapPasswordHash] / [bootstrapPassword] seed the FIRST ADMIN ONLY (the
     * `bootstrap-admin-email` user) — never ordinary users; passwords are not a
     * config medium, so every other credential lives hashed in the database. The
     * pre-computed Argon2id hash is the preferred form; the plaintext variant
     * exists for zero-setup demos and always forces a first-login change.
     */
    data class Local(
        val enabled: Boolean = false,
        val bootstrapPasswordHash: String? = null,
        val bootstrapPassword: String? = null,
        val lockout: Lockout = Lockout(),
    )

    /**
     * Per-account lockout (auth.md §5A.3) — distinct from the per-IP/route
     * [RateLimit], which cannot stop a slow spray against one account.
     */
    data class Lockout(
        val maxFailures: Int = 5,
        val durationMinutes: Long = 15,
    )

    data class Mfa(
        /** `true`, `false` or blank for the derived default: a String for the reason [cookieSecure] is one. */
        val required: String? = null,
    )

    /**
     * `datapipelines.auth.oauth.*` (#1237, dp-auth-spec §4): OAuth feature toggle and shared MFA
     * per-account rate limit (5/min, range 1–10000). [Mfa] is independent of
     * [enabled]; only enabling OAuth requires an HTTPS [baseUrl] origin. The attempt and code lifetimes and the two
     * minute budgets of the protocol routes are #1239's.
     */
    data class OAuth(
        val enabled: Boolean = false,
        val mfaPerAccount: Int = 5,
        /** An authorization attempt's lifetime, 60..900 seconds. */
        val transactionTtlSeconds: Long = 600,
        /** A single-use authorization code's lifetime, 30..600 seconds. */
        val codeTtlSeconds: Long = 300,
        /** The shared per-address budget of the sign-in side of the protocol, per minute. */
        val authorizePerIp: Int = 10,
        /** The shared per-client budget of the token side of the protocol, per minute. */
        val tokenPerClient: Int = 60,
    )

    /**
     * Email domain allowlist check (auth.md §4.3). Empty allowlist = open. The
     * comparison is case-insensitive on the domain part after the last `@`.
     */
    fun isDomainAllowed(email: String): Boolean {
        val domains = allowlist.domains.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (domains.isEmpty()) return true
        val domain = email.substringAfterLast('@', missingDelimiterValue = "").lowercase()
        return domain.isNotEmpty() && domain in domains
    }

    /** The configured OIDC provider with this registration id, or null (#187's per-provider knobs). */
    fun oidcProvider(registrationId: String): Provider? = oidc.providers.firstOrNull { it.name == registrationId }

    /**
     * Whether the cookies this module mints (`dp_session`, `dp_oauth2_authz`, `dp_csrf`)
     * carry the `Secure` flag (T33, auth.md §5.4/§8.4): keyed off [baseUrl]'s scheme. An
     * explicit `http://` base-url (local development) turns the flag off so login works
     * over plain HTTP; everything else — `https://`, or no base-url at all (no OIDC
     * configured, e.g. module test slices) — stays `Secure`. Fail-secure: production
     * MUST run https (auth.md §8.4 note), and the wrong default would silently drop
     * sessions there, while the wrong non-default only inconveniences a dev who can see
     * the base-url they set.
     *
     * 075: [cookieSecure] now overrides that derivation when it is set. The posture files
     * are its two columns — `hardened` ships `true`, `development` ships empty (the
     * derivation) — and an operator may pin either value in either posture.
     */
    fun secureCookies(): Boolean =
        cookieSecure?.trim()?.takeIf { it.isNotEmpty() }?.toBooleanStrictOrNull()
            ?: (baseUrl?.startsWith("http://") != true)
}
