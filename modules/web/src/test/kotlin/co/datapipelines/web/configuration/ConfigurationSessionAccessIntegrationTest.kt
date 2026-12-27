package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationOperation
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #1417, row R7 for [ConfigurationSessionAccess] on PostgreSQL: a super admin's session without MFA is admitted only while
 * MFA is not required, both by the plain read and by the read that holds the rows inside a writing transaction. The same
 * rule through the application's own wiring is `LocalMfaConfigurationE2eTest`.
 */
class ConfigurationSessionAccessIntegrationTest {
    private val dataSource = SharedPostgres.dataSource()
    private val writing = TransactionTemplate(DataSourceTransactionManager(dataSource))

    @Test
    fun `a session without MFA is admitted only while MFA is not required`() {
        val admin = admin()

        denials(admin, ManagementMfaMode.NOT_REQUIRED) shouldBe NONE
        denials(admin, ManagementMfaMode.REQUIRED) shouldBe BOTH_MFA
    }

    @Test
    fun `a session without MFA is refused after its account or directory identity ends or its factor is reset`() {
        val ends =
            mapOf(
                "account deactivated" to "UPDATE public.users SET is_active = FALSE WHERE id = ?",
                "directory identity disabled" to "UPDATE public.auth_identities SET state = 'DISABLED' WHERE local_account_id = ?",
                "factor reset" to
                    "INSERT INTO public.member_authenticators (member_id, status, epoch, reset_at) VALUES (?, 'INACTIVE', 1, NOW())",
            )
        ends.forEach { (label, end) ->
            withClue(label) {
                val admin = admin()
                SharedPostgres.ownerJdbc.update(end, admin.userId) shouldBe 1

                denials(admin, ManagementMfaMode.NOT_REQUIRED) shouldBe BOTH_MFA
            }
        }
    }

    @Test
    fun `a session without MFA gives no super admin right the account does not hold`() {
        denials(admin(isAdmin = false), ManagementMfaMode.NOT_REQUIRED) shouldBe listOf(ConfigurationDenial.ROLE, ConfigurationDenial.ROLE)
    }

    /** What the check refused: read without a transaction, then inside a writing one. */
    private fun denials(
        admin: AuthenticatedPrincipal,
        mode: ManagementMfaMode,
    ): List<ConfigurationDenial?> {
        val access = ConfigurationSessionAccess(dataSource, MfaRepository(NamedParameterJdbcTemplate(dataSource), mode))
        return listOf(
            access.refusalNow(admin),
            requireNotNull(
                writing.execute {
                    val decided = access.of(admin)
                    val admitted = decided.access.admits(ConfigurationCaller.Session(admin.userId), ConfigurationOperation.SAVE)
                    admitted shouldBe (decided.denial == null)
                    Decision(decided.denial)
                },
            ).denial,
        )
    }

    private class Decision(
        val denial: ConfigurationDenial?,
    )

    private fun admin(isAdmin: Boolean = true): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        val email = "admin-$id@example.test"
        SharedPostgres.insertHumanUser(id = id, email = email, isAdmin = isAdmin)
        return AuthenticatedPrincipal(
            userId = id,
            email = email,
            displayName = "Admin",
            authMethod = AuthMethod.OIDC,
            superAdmin = isAdmin,
            revocationEpoch = 0,
        )
    }

    private companion object {
        val NONE = listOf<ConfigurationDenial?>(null, null)
        val BOTH_MFA = listOf<ConfigurationDenial?>(ConfigurationDenial.MFA, ConfigurationDenial.MFA)
    }
}
