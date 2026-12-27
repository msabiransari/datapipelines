package co.datapipelines.auth

/**
 * Whether a management session must have verified an authenticator (#1417, auth.md §5B).
 *
 * Decided once at startup from configuration (`web`'s `ManagementMfaDecision`) and never changed while the
 * application runs. Every default in this module is [REQUIRED]; [NOT_REQUIRED] exists only for a local
 * development app on a loopback base URL.
 */
enum class ManagementMfaMode {
    REQUIRED,
    NOT_REQUIRED,
}
