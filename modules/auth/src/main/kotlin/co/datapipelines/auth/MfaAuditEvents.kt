package co.datapipelines.auth

/**
 * Closed audit event names for management authenticator lifecycle (#1237, dp-auth-spec §8,
 * docs/enums.md §15, docs/auth.md §10.1). Drift-guarded by `MfaAuditEventsSpecDriftTest`.
 *
 * Payloads NEVER include OTPs, TOTP seeds, `otpauth://` URIs, or enrollment authorization tokens.
 */
object MfaAuditEvents {
    const val FACTOR_ENROLLED = "auth.factor.enrolled"
    const val FACTOR_VERIFIED = "auth.factor.verified"
    const val FACTOR_RESET = "auth.factor.reset"

    val ALL: Set<String> = setOf(FACTOR_ENROLLED, FACTOR_VERIFIED, FACTOR_RESET)
}
