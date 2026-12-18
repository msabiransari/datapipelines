package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ManagedKeyReplayIntegrationTest {
    private val rig = RegistryRig()
    private val keys = RegistryKeyServer()
    private val trusted = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(managedJwks = setOf(keys.origin)))

    enum class Drift { UPSTREAM_500, MISSING_KID, ORIGIN_REMOVED }

    @BeforeEach
    fun reset() {
        rig.reset()
        keys.status = 200
        keys.requests.set(0)
        keys.beforeReply = {}
        serveKey(KID)
    }

    @AfterAll
    fun close() {
        keys.close()
        rig.close()
    }

    @ParameterizedTest
    @EnumSource(Drift::class)
    fun `K7 - an exact managed service create retry replays across credential drift`(drift: Drift) {
        val (caller, cmd) = serviceCreate()
        trusted.createService(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 201
        verifyReplay(caller, cmd.clientId, "service.create", null, 201) {
            withDrift(drift).createService(caller, cmd)
        }
    }

    @ParameterizedTest
    @EnumSource(Drift::class)
    fun `K8 - an exact managed service update retry replays across credential drift`(drift: Drift) {
        val (caller, create) = serviceCreate()
        trusted
            .createService(caller, create.copy(initialKey = null, idempotencyKey = null))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            .status shouldBe 201
        val revision = requireNotNull(rig.registryRepo.findClient(create.clientId)).revision
        val cmd = ServiceUpdateCmd(revision, addKey = create.initialKey, idempotencyKey = KEY)
        trusted.updateService(caller, create.clientId, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 200
        verifyReplay(caller, create.clientId, "service.update", create.clientId.toString(), 200) {
            withDrift(drift).updateService(caller, create.clientId, cmd)
        }
    }

    @Test
    fun `K11 - a changed managed key command is a digest mismatch before fetching`() {
        val (caller, cmd) = serviceCreate()
        trusted.createService(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 201
        keys.status = 500
        val changed = cmd.copy(initialKey = requireNotNull(cmd.initialKey).copy(kid = "different"))
        trusted.createService(caller, changed).assertRefusal(409, RegistryCommandEngine.DIGEST_MISMATCH)
        keys.requests.get() shouldBe 1
    }

    @Test
    fun `K11 - a revoked service grant gets the same refusal with a stored key and a fresh key`() {
        val (caller, cmd) = serviceCreate()
        trusted.createService(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 201
        val identity = identity(caller, "service.create", null)
        val receipt =
            requireNotNull(
                rig.bed.repositories.installation
                    .findCommandReceipt(identity),
            )
        rig.bed.migrator.update(
            "UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = clock_timestamp() WHERE principal_id = ?",
            caller.subjectPrincipalId,
        ) shouldBe 1
        val stored = trusted.createService(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        val fresh = trusted.createService(caller, cmd.copy(idempotencyKey = "fresh")).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        stored.status shouldBe 403
        stored.code shouldBe BusinessRequestAuthorizer.CODE_NOT_ALLOWED
        Triple(stored.status, stored.code, stored.reason) shouldBe Triple(fresh.status, fresh.code, fresh.reason)
        rig.bed.repositories.installation
            .findCommandReceipt(identity) shouldBe receipt
        keys.requests.get() shouldBe 1
    }

    @Test
    fun `K12 - fresh managed key commands still enforce the current origin and kid`() {
        val (caller, cmd) = serviceCreate()
        rig.business.createService(caller, cmd).assertRefusal(400, "managed_jwks_origin_not_approved")
        keys.requests.get() shouldBe 0
        assertNoServiceWrite(caller, cmd)

        serveKey("some-other-kid")
        val missing = cmd.copy(idempotencyKey = "missing-kid")
        trusted.createService(caller, missing).assertRefusal(400, "managed_jwks_kid_missing")
        keys.requests.get() shouldBe 1
        assertNoServiceWrite(caller, missing)
    }

    @Test
    fun `K12 - a fresh key fetch runs without the installation row lock`() {
        val (caller, cmd) = serviceCreate()
        val lockCount = AtomicInteger()
        keys.beforeReply = {
            lockCount.set(
                runCatching {
                    rig.bed.migrator
                        .queryForList("SELECT singleton_key FROM business_auth.installation FOR UPDATE NOWAIT")
                        .size
                }.getOrDefault(-1),
            )
        }
        trusted.createService(caller, cmd).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe 201
        keys.requests.get() shouldBe 1
        lockCount.get() shouldBe 1
    }

    private fun verifyReplay(
        caller: BusinessBrowserPrincipal,
        clientId: UUID,
        kind: String,
        targetId: String?,
        status: Int,
        repeat: () -> RegistryCommandOutcome<*>,
    ) {
        keys.requests.get() shouldBe 1
        val client = requireNotNull(rig.registryRepo.findClient(clientId))
        val pin = ReceiptResult(client.id, client.state, client.revision)
        val storedKey = serviceKey(clientId)
        val rows = serviceRows(clientId)
        val revision = rig.biz.revision()
        repeat().assertRegistryReplay(status, pin)
        keys.requests.get() shouldBe 1
        val identity = identity(caller, kind, targetId)
        rig.count("business_auth.command_receipts", "command_identity_key = ?", identity) shouldBe 1L
        rig.bed.migrator
            .queryForList(
                "SELECT outcome FROM business_auth.audit_events WHERE correlation_id = ? AND action = ? ORDER BY outcome",
                String::class.java,
                caller.correlationId,
                kind,
            ).shouldContainExactly("ALLOWED", "REPEATED")
        requireNotNull(rig.registryRepo.findClient(clientId)) shouldBe client
        serviceKey(clientId) shouldBe storedKey
        serviceRows(clientId) shouldBe rows
        rig.biz.revision() shouldBe revision
    }

    private fun serviceCreate(): Pair<BusinessBrowserPrincipal, ServiceCreateCmd> {
        val admin = rig.biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val client =
            rig.business
                .createClient(operator, ClientCreateCmd("keys", "Keys", "confidential", audiences = listOf("aud")))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val principal = UUID.randomUUID()
        rig.biz.applied(BusinessAdminCommand.CreatePrincipal(principal, BusinessPrincipalKind.SERVICE, admin), admin)
        val key =
            ServiceKeyPinCmd(
                kid = KID,
                keySource = "managed_jwks",
                managedJwksUri = "${keys.origin}/jwks",
                ownerPrincipalId = admin,
                validFrom = rig.biz.now().minusSeconds(60),
                validUntil = rig.biz.now().plusSeconds(3600),
            )
        val holder = rig.callers.holding(admin, BusinessSeedPins.SERVICES_MANAGE_ID)
        return holder to ServiceCreateCmd(client.id, principal, initialKey = key, idempotencyKey = KEY)
    }

    private fun withDrift(drift: Drift): BusinessAuthRegistryService =
        when (drift) {
            Drift.UPSTREAM_500 -> trusted.also { keys.status = 500 }
            Drift.MISSING_KID -> trusted.also { serveKey("some-other-kid") }
            Drift.ORIGIN_REMOVED -> rig.business
        }

    private fun serveKey(kid: String) {
        keys.body = """{"keys":[${TestJwks.rsa(kid)}]}""".toByteArray()
    }

    private fun serviceKey(client: UUID): String {
        rig.count("business_auth.service_keys", "client_id = ?", client) shouldBe 1L
        return requireNotNull(rig.text("SELECT managed_jwks_digest FROM business_auth.service_keys WHERE client_id = ?", client))
    }

    private fun serviceRows(client: UUID): List<String?> =
        listOf(
            rig.text("SELECT md5(row_to_json(m)::text) FROM business_auth.service_mappings m WHERE client_id = ?", client),
            rig.text("SELECT md5(row_to_json(k)::text) FROM business_auth.service_keys k WHERE client_id = ?", client),
        )

    private fun assertNoServiceWrite(
        caller: BusinessBrowserPrincipal,
        cmd: ServiceCreateCmd,
    ) {
        rig.count("business_auth.service_keys", "client_id = ?", cmd.clientId) shouldBe 0L
        rig.count("business_auth.service_mappings", "client_id = ?", cmd.clientId) shouldBe 0L
        val identity = identity(caller, "service.create", null, requireNotNull(cmd.idempotencyKey))
        rig.count("business_auth.command_receipts", "command_identity_key = ?", identity) shouldBe 0L
    }

    private fun identity(
        caller: BusinessBrowserPrincipal,
        action: String,
        target: String?,
        key: String = KEY,
    ): String =
        RegistryIdentityKeys.business(caller.subjectPrincipalId, caller.clientId, caller.scopeKind, caller.tenantId, action, target, key)

    private companion object {
        const val KEY = "managed-replay"
        const val KID = "pin"
    }
}

internal fun RegistryCommandOutcome<*>.assertRegistryReplay(
    status: Int,
    pin: ReceiptResult,
) {
    val replay = shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
    replay.status shouldBe status
    replay.state shouldBe "APPLIED"
    replay.result shouldBe pin
}

internal fun RegistryCommandOutcome<*>.assertRefusal(
    status: Int,
    reason: String,
) {
    val refused = shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
    refused.status shouldBe status
    refused.reason shouldBe reason
}
