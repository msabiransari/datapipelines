package co.datapipelines.auth

import co.datapipelines.auth.oauth.NewSystemCeremony
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** The server-side sign-in a session cookie names and the absolute expiry both share. */
data class SessionSignIn(
    val id: UUID,
    val expiresAtMillis: Long,
) {
    companion object {
        /** The sign-in [principal]'s session already belongs to, null when it names none. */
        fun of(principal: AuthenticatedPrincipal?): SessionSignIn? {
            val id = principal?.ceremonyId ?: return null
            return SessionSignIn(id, requireNotNull(principal.sessionExpiresAtMillis) { "a session under a sign-in has an expiry" })
        }
    }
}

/**
 * Records one server-side sign-in per completed management sign-in (#1239 §A.1), in the caller's transaction. Its expiry is
 * the session cookie's `exp`, at the same second, and nothing extends it. The record holds what the sign-in proved, as the
 * cookie does: a verified factor epoch ([open]) or, where MFA is not required, the member's revocation epoch
 * ([openWithoutFactor], #1417).
 */
class SystemSignInOpener(
    private val ceremonies: SystemCeremonyRepository,
    private val origin: String,
    private val lifetime: Duration,
) {
    /** A sign-in that verified the member's factor at [factorEpoch]; refused when that factor is no longer active there. */
    fun open(
        memberId: UUID,
        loginMethod: LoginMethod,
        providerPin: ProviderPin?,
        factorEpoch: Int,
        now: Instant,
    ): SessionSignIn = record(memberId, loginMethod, providerPin, factorEpoch, revocationEpoch = null, now)

    /**
     * A sign-in that verified no authenticator, recorded at the member's [revocationEpoch]. The caller has decided, holding
     * the member's factor row, that no reset or replacement has committed since that epoch was read.
     */
    fun openWithoutFactor(
        memberId: UUID,
        loginMethod: LoginMethod,
        providerPin: ProviderPin?,
        revocationEpoch: Int,
        now: Instant,
    ): SessionSignIn = record(memberId, loginMethod, providerPin, factorEpoch = null, revocationEpoch, now)

    @Suppress("LongParameterList")
    private fun record(
        memberId: UUID,
        loginMethod: LoginMethod,
        providerPin: ProviderPin?,
        factorEpoch: Int?,
        revocationEpoch: Int?,
        now: Instant,
    ): SessionSignIn {
        val created = Instant.ofEpochSecond(now.epochSecond)
        val expires = created.plus(lifetime)
        val id = UUID.randomUUID()
        val opened =
            ceremonies.open(
                NewSystemCeremony(
                    id = id,
                    memberId = memberId,
                    origin = origin,
                    loginMethod = loginMethod,
                    providerPin = providerPin,
                    factorEpoch = factorEpoch,
                    revocationEpoch = revocationEpoch,
                    createdAt = created,
                    expiresAt = expires,
                ),
            )
        if (!opened) throw SessionInvalidException("The authenticator of this sign-in is no longer active")
        return SessionSignIn(id, expires.toEpochMilli())
    }

    companion object {
        /** Recorded when no `datapipelines.auth.base-url` is set; it equals no client origin, so nothing can be matched to it. */
        const val NO_ORIGIN = "unconfigured"
    }
}
