package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * A3 a, c, d, f, g and i of #1293 round 2 on real PostgreSQL: a repeat is answered from its receipt alone, scoped to its
 * caller, after the caller check, and a changed body under the same key is a digest mismatch.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryReplayIntegrationTest {
    private val rig = RegistryRig()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    private fun receipts() = rig.count("public.auth_registry_commands")

    private fun audits(outcome: String) = rig.count("public.auth_registry_audit", "outcome = ?", outcome)

    @Test
    fun `A3 a - a System repeat answers from the receipt and moves nothing`() {
        val admin = rig.superAdmin()
        val command = createCommand("replay-a", key = "k-a")
        val first = rig.system.createProvider(admin, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        first.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        val registryRevision = rig.registryRevision()
        val row = rig.providerRow(first.value.id)
        val repeat = rig.system.createProvider(admin, command.copy(correlationId = UUID.randomUUID()))
        val replayed = repeat.shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        replayed.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        replayed.state shouldBe "APPLIED"
        replayed.result shouldBe ReceiptResult(first.value.id, first.value.state, first.value.revision)
        audits("ALLOWED") shouldBe 1L
        audits("REPEATED") shouldBe 1L
        receipts() shouldBe 1L
        rig.registryRevision() shouldBe registryRevision
        rig.providerRow(first.value.id) shouldBe row
    }

    @Test
    fun `A3 a - a Business repeat answers from the receipt and moves nothing`() {
        val admin = rig.biz.bootstrapAdmin()
        val caller = rig.callers.live(admin)
        val command =
            ClientCreateCmd(
                code = "rep-web",
                displayName = "Rep",
                kind = "confidential",
                audiences = listOf("aud-r"),
                idempotencyKey = "k-b",
            )
        val first = rig.business.createClient(caller, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        first.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        val revision = rig.biz.revision()
        val receiptsBefore = rig.count("business_auth.command_receipts")
        val replayed = rig.business.createClient(caller, command).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        replayed.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        replayed.result shouldBe ReceiptResult(first.value.client.id, first.value.client.state, first.value.client.revision)
        rig.biz.revision() shouldBe revision
        rig.count("business_auth.command_receipts") shouldBe receiptsBefore
        rig.count("business_auth.clients", "code = ?", "rep-web") shouldBe 1L
    }

    @Test
    fun `A3 c and i - another caller's key is its own command, and a caller without the grant learns nothing`() {
        val alice = rig.superAdmin()
        val bob = rig.superAdmin()
        val provider = rig.createProvider(alice)
        rig.system
            .updateProvider(
                alice,
                provider.id,
                ProviderUpdateCommand(provider.revision, displayName = "By Alice", idempotencyKey = "shared"),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        val bobs =
            rig.system
                .updateProvider(
                    bob,
                    provider.id,
                    ProviderUpdateCommand(provider.revision + 1, displayName = "By Bob", idempotencyKey = "shared"),
                )
        bobs.shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>().value.displayName shouldBe "By Bob"
        receipts() shouldBe 2L
        // D: a person without the role, with Alice's key and with a random one, gets one and the same refusal.
        val dave = rig.superAdmin().also { rig.bed.migrator.update("UPDATE public.users SET is_admin = FALSE WHERE id = ?", it.userId) }
        val withKey =
            rig.system.updateProvider(
                dave,
                provider.id,
                ProviderUpdateCommand(provider.revision, displayName = "x", idempotencyKey = "shared"),
            )
        val randomKey =
            rig.system.updateProvider(
                dave,
                provider.id,
                ProviderUpdateCommand(provider.revision, displayName = "x", idempotencyKey = "r-1"),
            )
        withKey.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
        withKey shouldBe randomKey
        // i: Alice loses the role and repeats her own command: the same refusal, the receipt untouched.
        val receipt = rig.text("SELECT state || '|' || updated_at FROM public.auth_registry_commands WHERE actor_user_id = ?", alice.userId)
        rig.bed.migrator.update("UPDATE public.users SET is_admin = FALSE WHERE id = ?", alice.userId)
        rig.system.updateProvider(
            alice,
            provider.id,
            ProviderUpdateCommand(provider.revision, displayName = "By Alice", idempotencyKey = "shared"),
        ) shouldBe
            randomKey
        rig.text("SELECT state || '|' || updated_at FROM public.auth_registry_commands WHERE actor_user_id = ?", alice.userId) shouldBe
            receipt
    }

    @Test
    fun `A3 d - a repeat returns the revision the command left, not the row's current one`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val command = ProviderUpdateCommand(provider.revision, displayName = "First", idempotencyKey = "d-1")
        val applied =
            rig.system
                .updateProvider(
                    admin,
                    provider.id,
                    command,
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        rig.system
            .updateProvider(admin, provider.id, ProviderUpdateCommand(applied.value.revision, displayName = "Second"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        val replayed = rig.system.updateProvider(admin, provider.id, command).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
        replayed.result.shouldNotBeNull().revision shouldBe applied.value.revision
        replayed.toString() shouldNotContain "Second"
    }

    @Test
    fun `A3 f - a PUT equal to the stored row answers 200 and writes nothing`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        listOf(null, "same-1").forEach { key ->
            val revision = rig.registryRevision()
            val audit = rig.count("public.auth_registry_audit")
            val row = rig.providerRow(provider.id)
            val same = ProviderUpdateCommand(provider.revision, displayName = provider.displayName, idempotencyKey = key)
            val answer =
                rig.system
                    .updateProvider(
                        admin,
                        provider.id,
                        same,
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            answer.status shouldBe RegistryCommandOutcome.HTTP_OK
            rig.providerRow(provider.id) shouldBe row
            rig.registryRevision() shouldBe revision
            rig.count("public.auth_registry_audit") shouldBe audit
            receipts() shouldBe 0L
        }
    }

    @Test
    fun `A3 g - a changed secret under the same key is a mismatch and the secret is stored nowhere it should not be`() {
        val admin = rig.superAdmin()
        val provider = rig.createProvider(admin)
        val secret = "s3cret-${UUID.randomUUID()}"
        val changed = "s3cret-${UUID.randomUUID()}"
        rig.system
            .updateProvider(admin, provider.id, ProviderUpdateCommand(provider.revision, clientSecret = secret, idempotencyKey = "g-1"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        val refused =
            rig.system
                .updateProvider(
                    admin,
                    provider.id,
                    ProviderUpdateCommand(provider.revision, clientSecret = changed, idempotencyKey = "g-1"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.status shouldBe HTTP_CONFLICT
        refused.reason shouldBe "idempotency_digest_mismatch"
        val stored =
            rig.bed.migrator
                .queryForList("SELECT row_to_json(c)::text FROM public.auth_registry_commands c", String::class.java) +
                rig.bed.migrator.queryForList("SELECT row_to_json(a)::text FROM public.auth_registry_audit a", String::class.java)
        listOf(secret, changed, RegistryDigests.sha256Hex(secret), RegistryDigests.sha256Hex(changed)).forEach { needle ->
            stored.joinToString("\n") shouldNotContain needle
        }
    }

    @Test
    fun `A3 a - a Business repeat after losing the grant is refused like a stranger`() {
        val admin = rig.biz.bootstrapAdmin()
        val holder = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val command =
            ClientCreateCmd(
                code = "lost-web",
                displayName = "Lost",
                kind = "confidential",
                audiences = listOf("aud-l"),
                idempotencyKey = "k-l",
            )
        rig.business.createClient(holder, command).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
        rig.bed.migrator.update(
            "UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = clock_timestamp() WHERE principal_id = ?",
            holder.subjectPrincipalId,
        )
        val repeated = rig.business.createClient(holder, command).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        val stranger =
            rig.business
                .createClient(
                    holder,
                    command.copy(idempotencyKey = "k-random"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        repeated.status shouldBe HTTP_FORBIDDEN
        repeated shouldBe stranger
    }

    private fun createCommand(
        registrationId: String,
        key: String?,
    ) = ProviderCreateCommand(
        registrationId = registrationId,
        protocol = AuthProviderRow.PROTOCOL_OIDC,
        displayName = "Corp",
        issuerUri = "${rig.issuerBase}/corp",
        clientId = "dp-client",
        clientSecret = "dp-secret",
        idempotencyKey = key,
    )

    private companion object {
        const val HTTP_FORBIDDEN = 403
        const val HTTP_CONFLICT = 409
    }
}
