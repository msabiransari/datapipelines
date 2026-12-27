package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.InteractiveConfigurationAccess
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.MfaRepository
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID
import javax.sql.DataSource

/** Why the deciding check refused a session, in the words of the existing auth answer: role or second factor. */
enum class ConfigurationDenial(
    val status: Int,
    val code: String,
    val message: String,
    val reason: String,
) {
    ROLE(HTTP_FORBIDDEN, AuthErrorCodes.ROLE_REQUIRED, "Super admin required", "super_admin_required"),
    SESSION(HTTP_FORBIDDEN, AuthErrorCodes.ROLE_REQUIRED, "Super admin required", "session_required"),
    MFA(HTTP_UNAUTHORIZED, AuthErrorCodes.MFA_REQUIRED, "Current MFA required", "mfa_assurance_required"),
}

private const val HTTP_UNAUTHORIZED = 401
private const val HTTP_FORBIDDEN = 403

/**
 * The live authority of one request's session (#1365 A2), asked by the command service inside its own primary transaction.
 * Every call reads the person, their factor and their super admin flag again on the metadata login, never a cache and never
 * the token. In a writing transaction the check first holds the configuration singleton, then holds the person's rows in
 * share mode until commit, so a demotion or a factor reset committed while a save waited for the lock is seen here, and one
 * started afterwards waits for the save. A read-only transaction (a read or a preview) uses the same rule without locks.
 */
class ConfigurationSessionAccess(
    private val dataSource: DataSource,
    private val mfa: MfaRepository,
) {
    /** The access for [principal], and what its deciding check last refused. Build one for each request. */
    fun of(principal: AuthenticatedPrincipal): Decided = Decided(principal)

    /** Decides once, outside any transaction: the status reader reads the fleet separately, after this. */
    fun refusalNow(principal: AuthenticatedPrincipal): ConfigurationDenial? = refusal(principal, locking = false)

    inner class Decided internal constructor(
        private val principal: AuthenticatedPrincipal,
    ) {
        /** The reason of the last refusal of this request, or null while every check admitted it. */
        @Volatile
        var denial: ConfigurationDenial? = null
            private set

        val access: InteractiveConfigurationAccess = InteractiveConfigurationAccess(::admits)

        private fun admits(principalId: UUID): Boolean {
            val writing =
                TransactionSynchronizationManager.isActualTransactionActive() &&
                    !TransactionSynchronizationManager.isCurrentTransactionReadOnly()
            if (writing) holdSingleton()
            val refused = if (principalId != principal.userId) ConfigurationDenial.ROLE else refusal(principal, writing)
            denial = refused
            return refused == null
        }
    }

    /** The same lock the store takes before it reads the head, taken first so the check that decides runs under it. */
    private fun holdSingleton() {
        JdbcTemplate(dataSource).queryForList(
            "SELECT singleton_key FROM public.system_config_state WHERE singleton_key = 1 FOR UPDATE",
        )
    }

    /** The rule of the System registry's live check (`SystemRegistryLedger.liveSuperAdminRefusal`), on this transaction. */
    private fun refusal(
        principal: AuthenticatedPrincipal,
        locking: Boolean,
    ): ConfigurationDenial? {
        if (principal.keyId != null || principal.keyKind != null || principal.keyRole != null) return ConfigurationDenial.SESSION
        val outcome =
            if (locking) {
                LiveSessionAssurance.checkForShare(
                    mfa,
                    principal.userId,
                    principal.mfaEpoch,
                    principal.revocationEpoch,
                    principal.ceremonyId,
                )
            } else {
                LiveSessionAssurance.check(mfa, principal.userId, principal.mfaEpoch, principal.revocationEpoch, principal.ceremonyId)
            }
        return when {
            outcome !is LiveSessionAuthorityOutcome.Valid -> ConfigurationDenial.MFA
            !outcome.authority.isAdmin -> ConfigurationDenial.ROLE
            else -> null
        }
    }
}
