package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Replace operations validate immutable fields and request fields even when no resource change is needed. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryValidationIntegrationTest {
    private val rig = RegistryRig()

    /** The native client below returns to `https://example.test`, an origin the operator must list (R5-D5, K4). */
    private val registry = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(nativeRedirect = setOf("https://example.test")))

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `C4 a - updating a service validates its client revision and service principal before a no-op`() {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val client = client(operator, "confidential")
        val principal = UUID.randomUUID()
        val other = UUID.randomUUID()
        listOf(principal, other).forEach {
            rig.biz.applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        }
        val service =
            registry
                .createService(operator, ServiceCreateCmd(client.id, principal))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        val revision = service.mapping.revision
        val command = ServiceUpdateCmd(revision, servicePrincipalId = principal, idempotencyKey = "no-key-change")
        val key =
            ServiceKeyPinCmd(
                kid = "sample-key",
                keySource = "public_jwk",
                publicKeyJwkJson = TestJwks.rsa("sample-key"),
                ownerPrincipalId = admin,
                validFrom = rig.biz.now().minusSeconds(60),
                validUntil = rig.biz.now().plusSeconds(3600),
            )
        assertRefusal(registry.updateService(operator, client.id, command.copy(expectedRevision = revision + 1)), "revision_mismatch")
        val switched = command.copy(servicePrincipalId = other)
        assertRefusal(registry.updateService(operator, client.id, switched), "service_principal_immutable")
        assertRefusal(registry.updateService(operator, client.id, switched.copy(addKey = key)), "service_principal_immutable")
        rig.count("business_auth.service_keys", "client_id = ?", client.id) shouldBe 0L

        val before = snapshot()
        val unchanged =
            registry
                .updateService(
                    operator,
                    client.id,
                    command,
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
        unchanged.status shouldBe RegistryCommandOutcome.HTTP_OK
        unchanged.value.mapping.revision shouldBe revision
        snapshot() shouldBe before

        registry
            .revokeClient(operator, client.id, RevokeByRevisionCmd(client.revision, "ended"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        assertRefusal(registry.updateService(operator, client.id, command), "client_revoked_is_terminal")
    }

    @Test
    fun `C4 b - update refuses browser origin on native and confidential clients`() {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        listOf("native", "confidential").forEach { kind ->
            val client = client(operator, kind)
            val cmd = ClientUpdateCmd(client.revision, browserOrigin = "https://other.example.test")
            val refused = registry.updateClient(operator, client.id, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_BAD_REQUEST
            refused.reason shouldBe "browser_origin_forbidden"
            rig.registryRepo.findClient(client.id) shouldBe client
        }
        val browser = client(operator, "browser")
        val change =
            ClientUpdateCmd(
                browser.revision,
                browserOrigin = "https://other.example.test",
                redirects = listOf("https://other.example.test/return"),
            )
        val updated =
            registry
                .updateClient(operator, browser.id, change)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        updated.status shouldBe RegistryCommandOutcome.HTTP_OK
        updated.value.client.browserOrigin shouldBe change.browserOrigin
    }

    @Test
    fun `F2 a - adding a key to a DISABLED client is refused client_inactive and writes nothing`() {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val client = client(operator, "confidential")
        val principal = UUID.randomUUID()
        rig.biz.applied(BusinessAdminCommand.CreatePrincipal(principal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        val service =
            registry
                .createService(operator, ServiceCreateCmd(client.id, principal))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        registry
            .updateClient(operator, client.id, ClientUpdateCmd(client.revision, state = "DISABLED"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val disabled = requireNotNull(rig.registryRepo.findClient(client.id))
        disabled.state shouldBe "DISABLED"
        val key =
            ServiceKeyPinCmd(
                kid = "k-inactive",
                keySource = "public_jwk",
                publicKeyJwkJson = TestJwks.rsa("k-inactive"),
                ownerPrincipalId = admin,
                validFrom = rig.biz.now().minusSeconds(60),
                validUntil = rig.biz.now().plusSeconds(3600),
            )
        val refused =
            registry
                .updateService(operator, client.id, ServiceUpdateCmd(service.mapping.revision, addKey = key))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_CONFLICT
        refused.reason shouldBe "client_inactive"
        rig.count("business_auth.service_keys", "client_id = ?", client.id) shouldBe 0L
        rig.registryRepo.findClient(client.id) shouldBe disabled
    }

    private fun snapshot(): Triple<Long, Long, Long> =
        Triple(rig.biz.revision(), rig.count("business_auth.audit_events"), rig.count("business_auth.command_receipts"))

    private fun assertRefusal(
        outcome: RegistryCommandOutcome<*>,
        reason: String,
    ) {
        val rejected = outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        rejected.status shouldBe HTTP_CONFLICT
        rejected.reason shouldBe reason
    }

    private fun client(
        operator: BusinessBrowserPrincipal,
        kind: String,
    ) = registry
        .createClient(
            operator,
            ClientCreateCmd(
                code = "validation-$kind",
                displayName = kind,
                kind = kind,
                browserOrigin = "https://example.test".takeIf { kind == "browser" },
                redirects = if (kind == "confidential") emptyList() else listOf("https://example.test/return"),
                audiences = listOf("validation"),
            ),
        ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        .value.client

    private companion object {
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_CONFLICT = 409
    }
}
