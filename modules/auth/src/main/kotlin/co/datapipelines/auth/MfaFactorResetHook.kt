package co.datapipelines.auth

import org.springframework.context.annotation.Configuration
import java.time.Instant
import java.util.UUID

/**
 * Transaction-boundary hook invoked inside the same PostgreSQL transaction as an assisted
 * factor reset (#1237, dp-auth-spec §4).
 *
 * ## Where to register hooks (#1239 / #1241)
 * Register every [MfaFactorResetHook] `@Bean` inside (or `@Import`ed by)
 * [MfaFactorResetHooksConfiguration]. Both [MfaConfiguration] (the web application context) and
 * `DpAdminMain.DpAdminContext` (the minimal host operator CLI context) `@Import`
 * [MfaFactorResetHooksConfiguration], guaranteeing that web assisted recovery and host bootstrap
 * always execute the exact same hook list without #1237 reading future tables.
 */
fun interface MfaFactorResetHook {
    fun onFactorReset(
        memberId: UUID,
        newEpoch: Int,
    )
}

/**
 * Shared Spring `@Configuration` declaring all [MfaFactorResetHook] beans (#1237 r9 D10a).
 *
 * Imported by both [MfaConfiguration] and `DpAdminMain.DpAdminContext` so the web recovery API
 * and host CLI cannot drift onto different hook lists. Future lanes (#1239, #1241) add their
 * hook beans here (or `@Import` their hook configuration here), relying only on JDBC beans
 * available in both contexts.
 */
@Configuration
class MfaFactorResetHooksConfiguration

/**
 * Single transaction-scoped factor-reset and enrollment-authorization issuance step shared by
 * web assisted recovery ([MfaService.recoverMember]) and host operator bootstrap
 * (`DpAdminMain`) (#1237 r9 D10a).
 *
 * Must be called inside an open PostgreSQL transaction. Preserves the repository's canonical lock
 * order: challenge rows (ascending `id`), authenticator row, enrollment authorizations, hooks,
 * new authorization insert, and `auth.factor.reset` audit row.
 */
object MfaFactorReset {
    @Suppress("LongParameterList")
    fun executeInTransaction(
        repository: MfaRepository,
        auditLogger: AuditLogger,
        resetHooks: List<MfaFactorResetHook>,
        targetMemberId: UUID,
        actorUserId: UUID?,
        issuedVia: String,
        tokenDigest: String,
        now: Instant,
        expiresAt: Instant,
    ): Int {
        // Lock order: challenge rows (ascending id), then authenticator row, then authorizations.
        repository.invalidateOpenChallenges(targetMemberId, now)
        val newEpoch = repository.resetAuthenticator(targetMemberId, now)
        repository.revokeOpenEnrollmentAuthorizations(targetMemberId, now)
        resetHooks.forEach { it.onFactorReset(targetMemberId, newEpoch) }
        repository.insertEnrollmentAuthorization(
            id = UUID.randomUUID(),
            tokenDigest = tokenDigest,
            memberId = targetMemberId,
            issuedBy = actorUserId,
            issuedVia = issuedVia,
            createdAt = now,
            expiresAt = expiresAt,
        )
        auditLogger.log(
            event = MfaAuditEvents.FACTOR_RESET,
            userId = targetMemberId,
            details =
                mapOf(
                    "actor" to (actorUserId?.toString() ?: issuedVia),
                    "via" to issuedVia,
                    "epoch" to newEpoch,
                ),
        )
        return newEpoch
    }
}
