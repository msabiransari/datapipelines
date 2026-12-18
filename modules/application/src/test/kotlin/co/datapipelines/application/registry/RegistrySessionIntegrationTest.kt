package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** The Business registry requires the stored session to belong to its human caller and client. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistrySessionIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C1 a - an acting session cannot manage clients`() {
        val admin = rig.biz.bootstrapAdmin()
        val holder = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val actor = rig.biz.human(admin)
        rig.bed.migrator.update(
            "UPDATE business_auth.sessions SET actor_principal_id = ?, actor_kind = 'human' WHERE sid = ?",
            actor,
            holder.sessionId,
        ) shouldBe 1
        assertDenied(admin, holder)
    }

    @Test
    fun `C1 b - a session for another admitted client cannot manage clients`() {
        val admin = rig.biz.bootstrapAdmin()
        val holder = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val otherClient = rig.biz.client(admin)
        rig.biz.admitted(admin, otherClient, holder.subjectPrincipalId)
        rig.bed.migrator.update(
            "UPDATE business_auth.sessions SET client_id = ? WHERE sid = ?",
            otherClient,
            holder.sessionId,
        ) shouldBe 1
        assertDenied(admin, holder)
    }

    private fun assertDenied(
        admin: UUID,
        holder: BusinessBrowserPrincipal,
    ) {
        val noGrant = rig.callers.live(admin, rig.biz.human(admin))
        val key = "stored-session"
        val command =
            ClientCreateCmd(
                code = "session-test",
                displayName = "Session test",
                kind = "confidential",
                audiences = listOf("session-test"),
                idempotencyKey = key,
            )
        val expected = rig.business.createClient(noGrant, command).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        expected.status shouldBe HTTP_FORBIDDEN
        expected.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
        rig.business.createClient(holder, command) shouldBe expected
        val deniedList = rig.business.listClients(noGrant).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        deniedList.status shouldBe HTTP_FORBIDDEN
        deniedList.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
        rig.business.listClients(holder) shouldBe deniedList
        rig.count("business_auth.clients", "code = ?", command.code) shouldBe 0L
        val identityKey =
            RegistryIdentityKeys.business(
                holder.subjectPrincipalId,
                holder.clientId,
                holder.scopeKind,
                holder.tenantId,
                "client.create",
                null,
                key,
            )
        rig.count("business_auth.command_receipts", "command_identity_key = ?", identityKey) shouldBe 0L
        rig.bed.migrator.queryForList(
            "SELECT outcome FROM business_auth.audit_events WHERE correlation_id = ? AND action = ?",
            String::class.java,
            holder.correlationId,
            "client.create",
        ) shouldBe listOf("DENIED")
    }

    private companion object {
        const val HTTP_FORBIDDEN = 403
    }
}
