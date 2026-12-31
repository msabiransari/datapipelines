package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.UserService
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1337 r17 X3 rule 1 with r18 D1 (U5, the command half of U6): the System registry never registers a provider under one of
 * the four names the system writes itself, and it freezes a provider that already carries one (a database written by a build
 * before V78). Every refusal is the existing `invalid_registration_id` answer, before any write and without a database error.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemProviderReservedNameIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `U5 creating a provider under each reserved name is refused and writes no row`() {
        val admin = rig.superAdmin()
        val providers = rig.count("public.auth_providers")
        UserService.RESERVED_PROVIDER_NAMES shouldBe setOf("bootstrap", "local", "system", "key")
        (UserService.RESERVED_PROVIDER_NAMES + " local ").forEach { reserved ->
            val refused =
                rig.system
                    .createProvider(admin, createCommand(reserved))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.status shouldBe HTTP_BAD_REQUEST
            refused.reason shouldBe "invalid_registration_id"
            rig.count("public.auth_providers", "registration_id = ?", reserved.trim()) shouldBe 0L
        }
        rig.count("public.auth_providers") shouldBe providers
        // Control: a proper name is created by the same command.
        rig.createProvider(admin, "corp").registrationId shouldBe "corp"
    }

    @Test
    fun `U6 every command on a provider already registered under a reserved name is refused and changes nothing`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin, "corp")
        plantReservedName(provider.id, "local")
        val before = rig.providerRow(provider.id)
        val revision = rig.registryRevision()
        val versions = rig.count("public.auth_provider_versions", "provider_id = ?", provider.id)
        val namespaces = rig.count("public.auth_provider_namespaces", "provider_id = ?", provider.id)
        val commands =
            listOf(
                ProviderUpdateCommand(expectedRevision = provider.revision, displayName = "Renamed"),
                ProviderUpdateCommand(expectedRevision = provider.revision, state = AuthProviderRow.STATE_DISABLED),
                ProviderUpdateCommand(expectedRevision = provider.revision, systemEnabled = false),
                ProviderUpdateCommand(expectedRevision = provider.revision, refreshMetadata = true),
            )
        commands.forEach { command ->
            val refused =
                rig.system
                    .updateProvider(admin, provider.id, command)
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            refused.reason shouldBe "invalid_registration_id"
            rig.providerRow(provider.id) shouldBe before
        }
        val withdrawn =
            rig.system
                .revokeProvider(admin, provider.id, ProviderRevokeCommand(expectedRevision = provider.revision, reason = "ended"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        withdrawn.reason shouldBe "invalid_registration_id"
        rig.providerRow(provider.id) shouldBe before
        rig.registryRevision() shouldBe revision
        rig.count("public.auth_provider_versions", "provider_id = ?", provider.id) shouldBe versions
        rig.count("public.auth_provider_namespaces", "provider_id = ?", provider.id) shouldBe namespaces
        rig.text("SELECT registration_id FROM public.auth_providers WHERE id = ?", provider.id) shouldBe "local"

        // D3: one issuer, one provider row, whatever its name or state: the issuer cannot be registered again under a proper ID.
        val again =
            rig.system
                .createProvider(admin, createCommand("corp-again"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        again.reason shouldBe "issuer_uri_taken"
        rig.count("public.auth_providers", "registration_id = ?", "corp-again") shouldBe 0L

        // D2: the next migration's backfill in small still passes over the reserved row; the guard judges only the name.
        rig.bed.migrator
            .update("UPDATE public.auth_providers SET updated_at = updated_at")
            .toLong() shouldBe
            rig.count("public.auth_providers")
        rig.providerRow(provider.id) shouldBe before
    }

    /**
     * Writes the history a develop build before V78 could leave: a provider row under a reserved name. V78's guard refuses that
     * rename to every login, so the owner suspends it for this one statement.
     */
    private fun plantReservedName(
        providerId: UUID,
        reserved: String,
    ) {
        rig.bed.migrator.execute("ALTER TABLE public.auth_providers DISABLE TRIGGER trg_auth_providers_reserved_registration_id")
        try {
            rig.bed.migrator.update("UPDATE public.auth_providers SET registration_id = ? WHERE id = ?", reserved, providerId)
        } finally {
            rig.bed.migrator.execute("ALTER TABLE public.auth_providers ENABLE TRIGGER trg_auth_providers_reserved_registration_id")
        }
    }

    private fun createCommand(registrationId: String) =
        ProviderCreateCommand(
            registrationId = registrationId,
            protocol = AuthProviderRow.PROTOCOL_OIDC,
            displayName = "Corp",
            issuerUri = "${rig.issuerBase}/corp",
            clientId = "dp-client",
            clientSecret = "dp-secret",
        )

    private companion object {
        const val HTTP_BAD_REQUEST = 400
    }
}
