package co.datapipelines.auth

import co.datapipelines.auth.oauth.FactorChangeOrigin
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * Transaction-boundary hook invoked inside the same PostgreSQL transaction as an assisted
 * factor reset (#1237, dp-auth-spec §4) or a member's own factor replacement (#1239 §A.4).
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

    /**
     * The form the callers use: [origin] says whether the member replaced the factor or an administrator or the host reset
     * it (#1239). A hook that does not care implements only the abstract one.
     */
    fun onFactorReset(
        memberId: UUID,
        newEpoch: Int,
        origin: FactorChangeOrigin,
    ) = onFactorReset(memberId, newEpoch)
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
class MfaFactorResetHooksConfiguration {
    /** #1239: ends every System sign-in of the retired epoch and leaves the durable closure receipt. */
    @Bean
    fun systemSignInClosing(jdbc: NamedParameterJdbcTemplate): SystemSignInClosing =
        SystemSignInClosing(SystemCeremonyRepository(jdbc), OauthRevocationRepository(jdbc, OauthSide.SYSTEM))

    @Bean
    fun oauthFactorResetHook(closing: SystemSignInClosing): MfaFactorResetHook = OauthFactorResetHook(closing)
}

/** Closes what the retired factor epoch signed in, in the transaction that advances the epoch. */
internal class OauthFactorResetHook(
    private val closing: SystemSignInClosing,
) : MfaFactorResetHook {
    override fun onFactorReset(
        memberId: UUID,
        newEpoch: Int,
    ) = onFactorReset(memberId, newEpoch, FactorChangeOrigin.ADMINISTRATOR)

    override fun onFactorReset(
        memberId: UUID,
        newEpoch: Int,
        origin: FactorChangeOrigin,
    ) {
        closing.factorChanged(memberId, newEpoch, origin)
    }
}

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
        val origin =
            if (issuedVia == MfaService.ISSUED_VIA_HOST_BOOTSTRAP) FactorChangeOrigin.HOST else FactorChangeOrigin.ADMINISTRATOR
        resetHooks.forEach { it.onFactorReset(targetMemberId, newEpoch, origin) }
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
