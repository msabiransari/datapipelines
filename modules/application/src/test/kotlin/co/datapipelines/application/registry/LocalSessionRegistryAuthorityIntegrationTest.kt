package co.datapipelines.application.registry

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * #1417, row R7 for the System registry's caller check on PostgreSQL, before the registry lock and under it: a provider
 * super admin's session without MFA is live only while MFA is not required, and not after its account, directory identity
 * or binding ends.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalSessionRegistryAuthorityIntegrationTest {
    private val rig = RegistryRig()
    private val named = NamedParameterJdbcTemplate(rig.bed.dataSource)
    private val properties = AuthProperties(bootstrapAdminEmail = "bootstrap@example.test")
    private val users =
        UserService(
            userRepository = UserRepository(named),
            authCache = AuthCache(properties),
            authProperties = properties,
            auditLogger = AuditLogger(named, jacksonObjectMapper()),
            sharedLoginDirectory = rig.bed.sharedDirectory,
            mfaRepository = MfaRepository(named),
        )

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a session without MFA is live only while MFA is not required`() {
        val admin = providerAdmin()

        refusals(admin, ManagementMfaMode.NOT_REQUIRED) shouldBe listOf(null, null)
        refusals(admin, ManagementMfaMode.REQUIRED) shouldBe NOT_LIVE
    }

    @Test
    fun `a session without MFA is not live after its account, directory identity or binding ends`() {
        val ends =
            mapOf<String, (UUID) -> Unit>(
                "account deactivated" to { id ->
                    rig.bed.migrator.update("UPDATE public.users SET is_active = FALSE WHERE id = ?", id) shouldBe 1
                },
                "directory identity disabled" to { id ->
                    rig.bed.migrator.update(
                        "UPDATE public.auth_identities SET state = 'DISABLED' WHERE local_account_id = ?",
                        id,
                    ) shouldBe 1
                },
                "binding reset" to { id -> users.resetIdentity(id, UUID.randomUUID()) shouldBe true },
            )
        ends.forEach { (label, end) ->
            withClue(label) {
                val admin = providerAdmin()
                end(admin.userId)

                refusals(admin, ManagementMfaMode.NOT_REQUIRED) shouldBe NOT_LIVE
            }
        }
    }

    /** The status and code of each refusal: without the lock, then with the rows held inside a transaction. */
    private fun refusals(
        admin: AuthenticatedPrincipal,
        mode: ManagementMfaMode,
    ): List<Pair<Int, String>?> {
        val repository = MfaRepository(named, mode)

        fun judge(forShare: Boolean) =
            SystemRegistryLedger
                .liveSuperAdminRefusal(repository, rig.bed.sharedDirectory, admin, forShare)
                ?.let { it.status to it.code }
        val held = mutableListOf<Pair<Int, String>?>()
        TransactionTemplate(rig.bed.transactionManager).executeWithoutResult { held += judge(forShare = true) }
        return listOf(judge(forShare = false)) + held
    }

    /** A super admin with no authenticator, signed in through the seeded provider with a real binding pin. */
    private fun providerAdmin(): AuthenticatedPrincipal {
        val subject = "sub-${UUID.randomUUID()}"
        val email = "$subject@example.test"
        val credential = VerifiedCredentialInput(RegistryRig.SEEDED_PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, ISSUER, subject)
        val claimed = users.claimFederatedLogin(email, "Provider Admin", null, "idp-example", subject, credential)
        rig.bed.migrator.update("UPDATE public.users SET is_admin = TRUE WHERE id = ?", claimed.user.id) shouldBe 1
        return AuthenticatedPrincipal(
            userId = claimed.user.id,
            email = email,
            displayName = "Provider Admin",
            authMethod = AuthMethod.OIDC,
            loginMethod = LoginMethod.OIDC,
            superAdmin = true,
            bindingPin = checkNotNull(claimed.bindingPin) { "a federated claim returns its binding pin" },
            revocationEpoch = 0,
        )
    }

    private companion object {
        const val ISSUER = "https://idp.example"
        val NOT_LIVE = List(2) { 401 to "auth.mfa_required" }
    }
}
