package co.datapipelines.auth

import java.util.UUID

/** Outcome of checking a human session's live MFA authority against primary PostgreSQL (#1237 r9 D1). */
sealed interface LiveSessionAuthorityOutcome {
    data class Valid(
        val authority: LiveSessionAuthority,
    ) : LiveSessionAuthorityOutcome

    data object UserMissing : LiveSessionAuthorityOutcome

    data object NotHuman : LiveSessionAuthorityOutcome

    data object UserInactive : LiveSessionAuthorityOutcome

    /** The account no longer holds its System login in the shared directory: disputed, disabled or remapped (#1337 D5). */
    data object LoginIdentityInactive : LiveSessionAuthorityOutcome

    data object MfaInvalid : LiveSessionAuthorityOutcome

    /** The sign-in this session belongs to is closed, expired or not this member's at this factor epoch (#1239). */
    data object SignInEnded : LiveSessionAuthorityOutcome

    /** The session names no server-side sign-in: it was issued before they were recorded, so its person proves again (#1239). */
    data object SignInMissing : LiveSessionAuthorityOutcome
}

/**
 * The ONE live MFA session authority rule shared by [JwtAuthenticationFilter] on every HTTP request
 * and the three open-stream authorities (`ExecutionStreamAuthority`,
 * `ParameterEvaluationStreamAuthority`, `RefreshStreamAuthority`) on every write and heartbeat
 * (#1237 r9 D1): active human account, its System directory identity ACTIVE at the stored email (#1337 D5),
 * ACTIVE factor, and stored `epoch == tokenEpoch` (>= 1), read uncached from primary PostgreSQL via
 * [MfaRepository.readLiveSessionAuthority]. The session's server-side sign-in (`ceremonyId`, #1239) must be live too, so a
 * logout ends every copy of its cookie, and recorded with the very account the session presents (#1239 r3): a verified
 * factor epoch or a revocation epoch, never one read as the other. A session issued before sign-ins were recorded names
 * none and is refused.
 *
 * A session that verified no authenticator has no `tokenEpoch` and carries a `revocationEpoch` instead (#1417). It is
 * refused as [LiveSessionAuthorityOutcome.MfaInvalid] while MFA is required ([MfaRepository.mode]). While it is not, the
 * account checks are the same and only the factor check differs: no recovery, host bootstrap or replacement since the
 * session was issued ([LiveSessionAuthority.unrevokedSince]). A session with a `tokenEpoch` is judged by it in every mode.
 *
 * Every caller passes all three values of the session explicitly; none has a default, so a call that drops one does not compile.
 */
object LiveSessionAssurance {
    fun check(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        revocationEpoch: Int?,
        ceremonyId: UUID?,
    ): LiveSessionAuthorityOutcome =
        decide(mfaRepository, tokenEpoch, revocationEpoch, ceremonyId) {
            it.readLiveSessionAuthority(userId, ceremonyId, tokenEpoch, revocationEpoch)
        }

    /** The same rule inside a writing transaction, read under share locks (#1293 round 2, R2-D9). */
    fun checkForShare(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        revocationEpoch: Int?,
        ceremonyId: UUID?,
    ): LiveSessionAuthorityOutcome =
        decide(mfaRepository, tokenEpoch, revocationEpoch, ceremonyId) {
            it.readLiveSessionAuthorityForShare(userId, ceremonyId, tokenEpoch, revocationEpoch)
        }

    private fun decide(
        mfaRepository: MfaRepository,
        tokenEpoch: Int?,
        revocationEpoch: Int?,
        ceremonyId: UUID?,
        read: (MfaRepository) -> LiveSessionAuthority?,
    ): LiveSessionAuthorityOutcome {
        val factorHolds = accountRule(mfaRepository, tokenEpoch, revocationEpoch) ?: return LiveSessionAuthorityOutcome.MfaInvalid
        val authority = read(mfaRepository) ?: return LiveSessionAuthorityOutcome.UserMissing
        return when {
            !authority.isHuman -> LiveSessionAuthorityOutcome.NotHuman
            !authority.isActive -> LiveSessionAuthorityOutcome.UserInactive
            !authority.holdsDirectoryLogin -> LiveSessionAuthorityOutcome.LoginIdentityInactive
            !factorHolds(authority) -> LiveSessionAuthorityOutcome.MfaInvalid
            ceremonyId == null -> LiveSessionAuthorityOutcome.SignInMissing
            !authority.holdsSignIn -> LiveSessionAuthorityOutcome.SignInEnded
            else -> LiveSessionAuthorityOutcome.Valid(authority)
        }
    }

    /**
     * What the presented account requires of the live state: a verified factor epoch the active factor still has, or, where
     * this application's mode does not require an authenticator, a revocation epoch nothing has revoked since. Null when
     * the account is neither, which no live state satisfies.
     */
    private fun accountRule(
        mfaRepository: MfaRepository,
        tokenEpoch: Int?,
        revocationEpoch: Int?,
    ): ((LiveSessionAuthority) -> Boolean)? =
        when {
            tokenEpoch != null && tokenEpoch >= 1 -> {
                { it.hasActiveFactor && it.factorEpoch == tokenEpoch }
            }

            tokenEpoch == null && revocationEpoch != null && mfaRepository.mode == ManagementMfaMode.NOT_REQUIRED -> {
                { it.unrevokedSince(revocationEpoch) }
            }

            else -> {
                null
            }
        }
}
