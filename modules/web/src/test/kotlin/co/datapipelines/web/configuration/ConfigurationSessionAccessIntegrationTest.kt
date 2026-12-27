package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ConfigurationCaller
import co.datapipelines.application.configuration.ConfigurationOperation
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.SystemSignInOpener
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.web.SharedPostgres
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * #1417, row R7 for [ConfigurationSessionAccess] on PostgreSQL: a super admin's session without MFA is admitted only while
 * MFA is not required, both by the plain read and by the read that holds the rows inside a writing transaction. The same
 * rule through the application's own wiring is `LocalMfaConfigurationE2eTest`. Each session names the sign-in record its
 * sign-in left, opened by the production opener with the account it proved: no factor, the revocation epoch (#1239 round 3).
 */
class ConfigurationSessionAccessIntegrationTest {
    private val dataSource = SharedPostgres.dataSource()
    private val writing = TransactionTemplate(DataSourceTransactionManager(dataSource))
    private val signIns =
        SystemSignInOpener(SystemCeremonyRepository(NamedParameterJdbcTemplate(dataSource)), "https://e2e.example", Duration.ofHours(8))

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
    fun `a session without MFA that names no record, or a record of the other kind, is refused in both modes`() {
        val admin = admin()
        val unrecorded = admin.copy(ceremonyId = null, sessionExpiresAtMillis = null)
        val relabelled = admin.copy(ceremonyId = verifiedRecord(admin.userId))

        listOf(ManagementMfaMode.NOT_REQUIRED, ManagementMfaMode.REQUIRED).forEach { mode ->
            withClue("$mode, no record") { denials(unrecorded, mode) shouldBe BOTH_MFA }
            withClue("$mode, a record of a verified factor") { denials(relabelled, mode) shouldBe BOTH_MFA }
        }
        withClue("control: its own record") { denials(admin, ManagementMfaMode.NOT_REQUIRED) shouldBe NONE }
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
        val signIn = signIns.openWithoutFactor(id, LoginMethod.OIDC, null, revocationEpoch = 0, Instant.now())
        return AuthenticatedPrincipal(
            userId = id,
            email = email,
            displayName = "Admin",
            authMethod = AuthMethod.OIDC,
            superAdmin = isAdmin,
            revocationEpoch = 0,
            ceremonyId = signIn.id,
            sessionExpiresAtMillis = signIn.expiresAtMillis,
        )
    }

    /** A live record of [member] that proved a verified factor at epoch 1, which a session without MFA never names. */
    private fun verifiedRecord(member: UUID): UUID {
        val id = UUID.randomUUID()
        SharedPostgres.ownerJdbc.update(
            "INSERT INTO public.oauth_system_ceremonies (id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                "VALUES (?, ?, 'https://e2e.example', 'oidc', 1, NOW(), NOW() + INTERVAL '8 hours')",
            id,
            member,
        ) shouldBe 1
        return id
    }

    private companion object {
        val NONE = listOf<ConfigurationDenial?>(null, null)
        val BOTH_MFA = listOf<ConfigurationDenial?>(ConfigurationDenial.MFA, ConfigurationDenial.MFA)
    }
}
