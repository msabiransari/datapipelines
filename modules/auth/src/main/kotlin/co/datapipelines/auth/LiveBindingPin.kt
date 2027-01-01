package co.datapipelines.auth

import java.util.UUID

/** One answer of [LiveBindingPin.judge]: whether a session may still use the directory credential it was signed in with. */
enum class BindingPinVerdict(
    /** True when the session passes this check; a caller refuses on false with its own answer. */
    val admits: Boolean,
) {
    /** A password session, an unknown login method, or no directory wired (slice tests only): nothing to check. */
    NOT_CHECKED(admits = true),

    /** The pinned binding is still the account's ACTIVE credential at the pinned revision. */
    LIVE(admits = true),

    /** A provider session that carries no complete binding pin (issued before the pin existed). */
    PIN_MISSING(admits = false),

    /** The pinned binding is gone, no longer ACTIVE, at another revision or held by another account. */
    BINDING_INACTIVE(admits = false),
}

/**
 * The ONE credential-pin rule of a System provider session (#1337, #1338 r6 S1). A session whose login method is `OIDC` is
 * good only while the shared login directory binding it was signed in with is still ACTIVE, at the pinned revision, for
 * the same account; a password session carries no pin and is not checked.
 *
 * Every place that judges a session asks this: [JwtAuthenticationFilter] on every request, the System registry's caller
 * check (under the registry lock and without it), the three open-stream authorities before every write and heartbeat,
 * [OidcSignedInBounceFilter], and the System OAuth issuer (`SystemMintChecks` in `application`, #1239) before it gives a
 * code or a grant and at every use of one, for the credential pinned at the sign-in that code or grant came from. So an
 * identity reset (record §2.2: it "closes its derived sessions") ends the session at each of them, not only at the next
 * request.
 *
 * The directory is read on primary PostgreSQL and is never cached. A read failure propagates as the caller's
 * [org.springframework.dao.DataAccessException]; each caller answers it by its own rule (the filter and the registry:
 * unavailable; a stream: revoked). Inside a writing transaction that already holds the account's directory identity
 * `FOR SHARE` ([MfaRepository.readLiveSessionAuthorityForShare]), the read runs after that lock, so a reset in flight is
 * waited for and then seen.
 */
object LiveBindingPin {
    /** The rule for [principal]: its login method and the pin the request filter accepted. */
    fun judge(
        principal: AuthenticatedPrincipal,
        directory: SharedLoginDirectoryPort?,
    ): BindingPinVerdict = judge(principal.userId, principal.loginMethod, principal.bindingPin, directory)

    /** The rule for a session of [accountId] signed in by [loginMethod] that carries [pin]. */
    fun judge(
        accountId: UUID,
        loginMethod: LoginMethod?,
        pin: LoginBindingPin?,
        directory: SharedLoginDirectoryPort?,
    ): BindingPinVerdict =
        when {
            loginMethod != LoginMethod.OIDC || directory == null -> BindingPinVerdict.NOT_CHECKED
            pin == null -> BindingPinVerdict.PIN_MISSING
            pin.matches(directory.findBindingForSide(pin.id, LoginSide.SYSTEM), accountId) -> BindingPinVerdict.LIVE
            else -> BindingPinVerdict.BINDING_INACTIVE
        }

    /** The session claims' binding pin; null when either part is absent or the id is not a UUID. */
    fun fromClaims(claims: SessionClaims): LoginBindingPin? =
        LoginBindingPin.of(
            (claims[JwtService.BINDING_ID_CLAIM] as? String)?.let { runCatching { UUID.fromString(it) }.getOrNull() },
            claims[JwtService.BINDING_REV_CLAIM] as? Number,
        )
}
