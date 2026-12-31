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
}

/**
 * The ONE live MFA session authority rule shared by [JwtAuthenticationFilter] on every HTTP request
 * and the three open-stream authorities (`ExecutionStreamAuthority`,
 * `ParameterEvaluationStreamAuthority`, `RefreshStreamAuthority`) on every write and heartbeat
 * (#1237 r9 D1): active human account, its System directory identity ACTIVE at the stored email (#1337 D5),
 * ACTIVE factor, and stored `epoch == tokenEpoch` (>= 1), read uncached from primary PostgreSQL via
 * [MfaRepository.readLiveSessionAuthority].
 *
 * A session that verified no authenticator has no `tokenEpoch` and carries a `revocationEpoch` instead (#1417). It is
 * refused as [LiveSessionAuthorityOutcome.MfaInvalid] while MFA is required ([MfaRepository.mode]). While it is not, the
 * account checks are the same and only the factor check differs: no recovery, host bootstrap or replacement since the
 * session was issued ([LiveSessionAuthority.unrevokedSince]). A session with a `tokenEpoch` is judged by it in every mode.
 */
object LiveSessionAssurance {
    fun check(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        revocationEpoch: Int? = null,
    ): LiveSessionAuthorityOutcome = decide(mfaRepository, tokenEpoch, revocationEpoch) { it.readLiveSessionAuthority(userId) }

    /** The same rule inside a writing transaction, read under share locks (#1293 round 2, R2-D9). */
    fun checkForShare(
        mfaRepository: MfaRepository,
        userId: UUID,
        tokenEpoch: Int?,
        revocationEpoch: Int? = null,
    ): LiveSessionAuthorityOutcome = decide(mfaRepository, tokenEpoch, revocationEpoch) { it.readLiveSessionAuthorityForShare(userId) }

    private fun decide(
        mfaRepository: MfaRepository,
        tokenEpoch: Int?,
        revocationEpoch: Int?,
        read: (MfaRepository) -> LiveSessionAuthority?,
    ): LiveSessionAuthorityOutcome {
        val factorHolds: (LiveSessionAuthority) -> Boolean =
            when {
                tokenEpoch != null && tokenEpoch >= 1 -> {
                    { it.hasActiveFactor && it.factorEpoch == tokenEpoch }
                }

                tokenEpoch == null && revocationEpoch != null && mfaRepository.mode == ManagementMfaMode.NOT_REQUIRED -> {
                    { it.unrevokedSince(revocationEpoch) }
                }

                else -> {
                    return LiveSessionAuthorityOutcome.MfaInvalid
                }
            }
        val authority = read(mfaRepository) ?: return LiveSessionAuthorityOutcome.UserMissing
        return when {
            !authority.isHuman -> LiveSessionAuthorityOutcome.NotHuman
            !authority.isActive -> LiveSessionAuthorityOutcome.UserInactive
            !authority.holdsDirectoryLogin -> LiveSessionAuthorityOutcome.LoginIdentityInactive
            !factorHolds(authority) -> LiveSessionAuthorityOutcome.MfaInvalid
            else -> LiveSessionAuthorityOutcome.Valid(authority)
        }
    }
}
