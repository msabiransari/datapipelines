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
 * logout ends every copy of its cookie; a session issued before sign-ins were recorded names none and is refused.
 */
object LiveSessionAssurance {
    fun check(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        ceremonyId: UUID?,
    ): LiveSessionAuthorityOutcome = decide(tokenEpoch, ceremonyId) { mfaRepository.readLiveSessionAuthority(userId, ceremonyId) }

    /** The same rule inside a writing transaction, read under share locks (#1293 round 2, R2-D9). */
    fun checkForShare(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        ceremonyId: UUID?,
    ): LiveSessionAuthorityOutcome = decide(tokenEpoch, ceremonyId) { mfaRepository.readLiveSessionAuthorityForShare(userId, ceremonyId) }

    private fun decide(
        tokenEpoch: Int?,
        ceremonyId: UUID?,
        read: () -> LiveSessionAuthority?,
    ): LiveSessionAuthorityOutcome {
        if (tokenEpoch == null || tokenEpoch < 1) return LiveSessionAuthorityOutcome.MfaInvalid
        val authority = read() ?: return LiveSessionAuthorityOutcome.UserMissing
        return when {
            !authority.isHuman -> LiveSessionAuthorityOutcome.NotHuman
            !authority.isActive -> LiveSessionAuthorityOutcome.UserInactive
            !authority.holdsDirectoryLogin -> LiveSessionAuthorityOutcome.LoginIdentityInactive
            !authority.hasActiveFactor || authority.factorEpoch != tokenEpoch -> LiveSessionAuthorityOutcome.MfaInvalid
            ceremonyId == null -> LiveSessionAuthorityOutcome.SignInMissing
            !authority.holdsSignIn -> LiveSessionAuthorityOutcome.SignInEnded
            else -> LiveSessionAuthorityOutcome.Valid(authority)
        }
    }
}
