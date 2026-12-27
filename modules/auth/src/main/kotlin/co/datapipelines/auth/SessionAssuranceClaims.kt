package co.datapipelines.auth

/**
 * What a `dp_session` says about its authenticator, read from validated claims by [JwtAuthenticationFilter] and
 * [OidcSignedInBounceFilter]. Reading decides only whether the claims are well formed; [LiveSessionAssurance] decides
 * whether the session is still admitted.
 *
 * A session carries either `mfa_at` with `mfa_epoch` (a code was verified) or `revocation_epoch` (none was, #1417).
 * A session with any MFA claim is read by the MFA rule alone, so `revocation_epoch` can never repair a broken one.
 */
internal data class SessionAssuranceClaims(
    val mfaAt: Long?,
    val mfaEpoch: Int?,
    val revocationEpoch: Int?,
) {
    companion object {
        /** Null when the session carries neither a complete, current MFA proof nor the marker of a session without one. */
        fun read(
            claims: SessionClaims,
            nowEpochSeconds: Long,
            maxAgeSeconds: Long,
        ): SessionAssuranceClaims? {
            if (claims[JwtService.MFA_AT_CLAIM] == null && claims[JwtService.MFA_EPOCH_CLAIM] == null) {
                val revocationEpoch = (claims[JwtService.REVOCATION_EPOCH_CLAIM] as? Number)?.toInt() ?: return null
                return SessionAssuranceClaims(mfaAt = null, mfaEpoch = null, revocationEpoch = revocationEpoch)
            }
            val mfaAt = (claims[JwtService.MFA_AT_CLAIM] as? Number)?.toLong()
            val mfaEpoch = (claims[JwtService.MFA_EPOCH_CLAIM] as? Number)?.toInt()
            val valid =
                mfaAt != null &&
                    mfaEpoch != null &&
                    mfaEpoch >= 1 &&
                    mfaAt <= nowEpochSeconds &&
                    (nowEpochSeconds - mfaAt) <= maxAgeSeconds
            return if (valid) SessionAssuranceClaims(mfaAt, mfaEpoch, revocationEpoch = null) else null
        }
    }
}
