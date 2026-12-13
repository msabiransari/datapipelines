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

    data object MfaInvalid : LiveSessionAuthorityOutcome
}

/**
 * The ONE live MFA session authority rule shared by [JwtAuthenticationFilter] on every HTTP request
 * and the three open-stream authorities (`ExecutionStreamAuthority`,
 * `ParameterEvaluationStreamAuthority`, `RefreshStreamAuthority`) on every write and heartbeat
 * (#1237 r9 D1): active human account, ACTIVE factor, and stored `epoch == tokenEpoch` (>= 1), read
 * uncached from primary PostgreSQL via [MfaRepository.readLiveSessionAuthority].
 */
object LiveSessionAssurance {
    fun check(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
    ): LiveSessionAuthorityOutcome {
        if (tokenEpoch == null || tokenEpoch < 1) return LiveSessionAuthorityOutcome.MfaInvalid
        val authority = mfaRepository.readLiveSessionAuthority(userId) ?: return LiveSessionAuthorityOutcome.UserMissing
        return when {
            !authority.isHuman -> LiveSessionAuthorityOutcome.NotHuman
            !authority.isActive -> LiveSessionAuthorityOutcome.UserInactive
            !authority.hasActiveFactor || authority.factorEpoch != tokenEpoch -> LiveSessionAuthorityOutcome.MfaInvalid
            else -> LiveSessionAuthorityOutcome.Valid(authority)
        }
    }
}
