package co.datapipelines.application.business

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * Every System caller of the shared login directory, through the real account service (#1337 r3 D4): provider and
 * namespace, readiness, email key and credential key come before the account's own row, in the order the Business
 * callers take them.
 */
internal class SystemDirectoryLockOrderIntegrationTest : BusinessPortSuite() {
    private val users by lazy {
        val jdbc = NamedParameterJdbcTemplate(bed.dataSource)
        val properties = AuthProperties(bootstrapAdminEmail = "bootstrap@example.test")
        UserService(
            userRepository = UserRepository(jdbc),
            authCache = AuthCache(properties),
            authProperties = properties,
            auditLogger = AuditLogger(jdbc, jacksonObjectMapper()),
            sharedLoginDirectory = bed.sharedDirectory,
        )
    }

    @Test
    fun `every System caller takes the directory keys before the account row`() {
        locked("bootstrap provision") { users.provisionBootstrapActor() } shouldBe listOf(READINESS, EMAIL, ACCOUNT)
        locked("local create") { users.createLocalAccount("local@example.test", "Local") } shouldBe listOf(READINESS, EMAIL, ACCOUNT)

        val credential = VerifiedCredentialInput(PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, ISSUER, "sub-system")
        lateinit var account: UUID
        locked("federated claim") {
            account = users.claimFederatedLogin("ada@example.test", "Ada", null, "corp", "sub-system", credential).user.id
        } shouldBe listOf(TRUST, READINESS, EMAIL, CREDENTIAL, ACCOUNT)
        locked("federated returning") { users.refreshReturningFederated(credential, "Ada L.", null) } shouldBe
            listOf(TRUST, READINESS, EMAIL, CREDENTIAL, ACCOUNT)

        val actor = UUID.randomUUID()
        val existingAccount = listOf(READINESS, EMAIL, CREDENTIAL, ACCOUNT)
        locked("deactivate") { users.deactivate(account, actor) shouldBe true } shouldBe existingAccount
        locked("activate") { users.activate(account, actor) shouldBe true } shouldBe existingAccount
        locked("identity reset") { users.resetIdentity(account, actor) shouldBe true } shouldBe existingAccount
    }

    /** The keys in the order [call] first locks or writes them; every statement of a caller runs in its one transaction. */
    private fun locked(
        label: String,
        call: () -> Unit,
    ): List<String> {
        val recorded = bed.dataSource.record(call)
        withClue("$label ended more than one transaction") { recorded.transactionEnds() shouldBe 1 }
        return recorded.statementsOnly().mapNotNull { keyOf(it.sql.replace(Regex("\\s+"), " ")) }.distinct()
    }

    /** The row a statement locks: by an explicit lock or by writing it. */
    private fun keyOf(sql: String): String? {
        val explicit = sql.contains(" FOR UPDATE") || sql.contains(" FOR SHARE")
        val target = if (explicit) " FROM" else "(?:INSERT INTO|UPDATE)"
        val table = Regex("$target (?:public\\.)?(\\w+)").find(sql)?.groupValues?.get(1)
        return table?.takeIf { it in KEYS }
    }

    private companion object {
        const val ISSUER = "https://idp.example"
        const val TRUST = "auth_providers"
        const val READINESS = "auth_directory_readiness"
        const val EMAIL = "auth_identities"
        const val CREDENTIAL = "auth_identity_bindings"
        const val ACCOUNT = "users"
        val KEYS = setOf(TRUST, READINESS, EMAIL, CREDENTIAL, ACCOUNT)
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
    }
}
