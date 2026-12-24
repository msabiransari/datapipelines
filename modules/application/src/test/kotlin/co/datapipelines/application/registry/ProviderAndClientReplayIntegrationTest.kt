package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.BusinessBrowserPrincipal
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderAndClientReplayIntegrationTest {
    private val rig = RegistryRig()
    private val trusted = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(nativeRedirect = setOf(NATIVE_ORIGIN)))

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `K9 - exact native client create retries after the redirect origin is removed`() {
        val caller = rig.callers.live(rig.biz.bootstrapAdmin())
        val cmd = nativeCommand()
        val created = trusted.createClient(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        created.status shouldBe 201
        val client = created.value.client
        created.value.redirects shouldBe cmd.redirects
        val redirects = redirectRows(client.id)
        val revision = rig.biz.revision()
        rig.business.createClient(caller, cmd).assertRegistryReplay(created.status, ReceiptResult(client.id, client.state, client.revision))

        rig.count("business_auth.command_receipts", "command_identity_key = ?", nativeIdentity(caller, KEY)) shouldBe 1L
        auditOutcomes("business_auth.audit_events", "client.create", caller.correlationId)
            .shouldContainExactly("ALLOWED", "REPEATED")
        rig.count("business_auth.clients", "code = ?", cmd.code) shouldBe 1L
        rig.registryRepo.findClient(client.id) shouldBe client
        redirectRows(client.id) shouldBe redirects
        rig.biz.revision() shouldBe revision
    }

    @Test
    fun `K10 - exact System provider create retries while discovery returns 500`() {
        val admin = rig.superAdmin()
        val cmd = providerCommand()
        val created = rig.system.createProvider(admin, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        created.status shouldBe 201
        val provider = created.value
        val before = rig.providerRow(provider.id)
        val revision = rig.registryRevision()
        val versions = providerVersions(provider.id)
        rig.issuerRequests.get() shouldBe 1
        rig.issuerJwksRequests.get() shouldBe 1
        versions.size shouldBe 1
        rig.issuerFails.set(true)

        rig.system.createProvider(admin, cmd).assertRegistryReplay(
            created.status,
            ReceiptResult(provider.id, provider.state, provider.revision),
        )

        rig.issuerRequests.get() shouldBe 1
        rig.issuerJwksRequests.get() shouldBe 1
        val identity = RegistryIdentityKeys.system(admin.userId, "provider.create", null, KEY)
        rig.count("public.auth_registry_commands", "command_identity_key = ?", identity) shouldBe 1L
        auditOutcomes("public.auth_registry_audit", "provider.create", cmd.correlationId).shouldContainExactly("ALLOWED", "REPEATED")
        rig.count("public.auth_providers", "registration_id = ?", cmd.registrationId) shouldBe 1L
        rig.providerRow(provider.id) shouldBe before
        providerVersions(provider.id) shouldBe versions
        rig.registryRevision() shouldBe revision
    }

    @Test
    fun `K11 - a changed native client command is a digest mismatch before origin approval`() {
        val caller = rig.callers.live(rig.biz.bootstrapAdmin())
        val cmd = nativeCommand()
        trusted.createClient(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 201
        rig.business.createClient(caller, cmd.copy(displayName = "New name")).assertRefusal(409, RegistryCommandEngine.DIGEST_MISMATCH)
        rig.issuerRequests.get() shouldBe 0
        rig.issuerJwksRequests.get() shouldBe 0
    }

    @Test
    fun `K11 - a changed System provider command is a digest mismatch before discovery`() {
        val admin = rig.superAdmin()
        val cmd = providerCommand()
        rig.system
            .createProvider(admin, cmd)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            .status shouldBe 201
        rig.issuerFails.set(true)
        rig.system.createProvider(admin, cmd.copy(displayName = "New name")).assertRefusal(409, RegistryCommandEngine.DIGEST_MISMATCH)
        rig.issuerRequests.get() shouldBe 1
        rig.issuerJwksRequests.get() shouldBe 1
    }

    @Test
    fun `K12 - a fresh native client command still needs a listed redirect origin`() {
        val caller = rig.callers.live(rig.biz.bootstrapAdmin())
        val key = "fresh-native"
        val cmd = nativeCommand().copy(idempotencyKey = key)
        rig.business.createClient(caller, cmd).assertRefusal(400, "native_redirect_not_approved")
        rig.count("business_auth.clients", "code = ?", cmd.code) shouldBe 0L
        rig.count("business_auth.command_receipts", "command_identity_key = ?", nativeIdentity(caller, key)) shouldBe 0L
    }

    private fun nativeCommand() =
        ClientCreateCmd(
            "native-retry",
            "Native retry",
            "native",
            redirects = listOf("$NATIVE_ORIGIN/cb"),
            audiences = listOf("aud"),
            idempotencyKey = KEY,
        )

    private fun providerCommand() =
        ProviderCreateCommand(
            registrationId = "provider-retry",
            protocol = AuthProviderRow.PROTOCOL_OIDC,
            displayName = "Provider retry",
            issuerUri = "${rig.issuerBase}/corp",
            clientId = "test-client",
            idempotencyKey = KEY,
        )

    private fun nativeIdentity(
        caller: BusinessBrowserPrincipal,
        key: String,
    ): String =
        RegistryIdentityKeys.business(
            caller.subjectPrincipalId,
            caller.clientId,
            caller.scopeKind,
            caller.tenantId,
            "client.create",
            null,
            key,
        )

    private fun auditOutcomes(
        table: String,
        kind: String,
        id: UUID,
    ): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT outcome FROM $table WHERE correlation_id = ? AND action = ? ORDER BY outcome",
                String::class.java,
                id,
                kind,
            ).map { checkNotNull(it) { "the outcome column is NOT NULL" } }

    private fun redirectRows(client: UUID): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT md5(row_to_json(r)::text) FROM business_auth.client_redirects r WHERE client_id = ? ORDER BY id",
                String::class.java,
                client,
            ).map { checkNotNull(it) { "md5 of a row is never NULL" } }

    private fun providerVersions(provider: UUID): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT md5(row_to_json(v)::text) FROM public.auth_provider_versions v WHERE provider_id = ? ORDER BY revision",
                String::class.java,
                provider,
            ).map { checkNotNull(it) { "md5 of a row is never NULL" } }

    private companion object {
        const val KEY = "registry-replay"
        const val NATIVE_ORIGIN = "https://native.example"
    }
}
