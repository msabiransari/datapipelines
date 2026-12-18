package co.datapipelines.application.registry

import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * A2 c, d, e and g and A4 c of #1293 round 2 on real PostgreSQL: the Business caller is re-derived from stored rows inside
 * the write, a tenant holder sees only its tenants, a change to one's own access needs another person's approval, and a
 * dropped redirect or audience is kept and restored in place.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RegistryCallerIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    private fun create(
        caller: BusinessBrowserPrincipal,
        code: String,
        extraAudiences: List<String> = emptyList(),
    ) = rig.business.createClient(
        caller,
        ClientCreateCmd(
            code = code,
            displayName = code,
            kind = "browser",
            browserOrigin = "https://$code.example",
            redirects = listOf("https://$code.example/cb"),
            audiences = listOf("aud-$code") + extraAudiences,
        ),
    )

    @Test
    fun `A2 c - a caller value that was true when built is refused once its rows end`() {
        val endings: List<(UUID, BusinessBrowserPrincipal) -> Unit> =
            listOf(
                { admin, caller ->
                    biz.applied(
                        BusinessAdminCommand.SetPrincipalStatus(caller.subjectPrincipalId, BusinessPrincipalStatus.DISABLED, "x"),
                        admin,
                    )
                },
                {
                    _,
                    caller,
                    ->
                    rig.bed.migrator.update(
                        "UPDATE business_auth.clients SET enabled = FALSE, state = 'DISABLED' WHERE id = ?",
                        caller.clientId,
                    )
                },
                { _, caller ->
                    rig.bed.migrator.update(
                        "UPDATE business_auth.client_admissions SET status = 'DISABLED' WHERE client_id = ? AND principal_id = ?",
                        caller.clientId,
                        caller.subjectPrincipalId,
                    )
                },
                {
                    _,
                    caller,
                    ->
                    rig.bed.migrator.update("UPDATE business_auth.sessions SET state = 'REVOKED' WHERE sid = ?", caller.sessionId)
                },
            )
        endings.forEachIndexed { index, end ->
            rig.reset()
            val admin = biz.bootstrapAdmin()
            val caller = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
            create(caller, "live-$index").shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            end(admin, caller)
            val clients = rig.count("business_auth.clients")
            create(caller, "dead-$index").shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
            rig.count("business_auth.clients") shouldBe clients
        }
        endings.size shouldBe FOUR_ENDINGS
    }

    @Test
    fun `A2 c - a permission listed on the caller value and conferred by no assignment is refused`() {
        val admin = biz.bootstrapAdmin()
        val person = biz.human(admin)
        val caller = rig.callers.live(admin, person).copy(grantedPermissions = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet())
        create(caller, "listed").shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
        rig.count("business_auth.clients", "code = ?", "listed") shouldBe 0L
    }

    @Test
    fun `A2 d and e - a tenant holder lists and reads its tenants only, and manages no Business-wide collection`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        biz.multiTenant(admin)
        val t1 = biz.tenant(admin)
        val t2 = biz.tenant(admin)
        val client =
            create(operator, "tenancy")
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client.id
        val ids =
            listOf(t1, t1, t2, t2, null).mapIndexed { index, tenant ->
                val principal = biz.human(admin).also { p -> tenant?.let { biz.member(admin, it, p) } }
                val admission =
                    rig.business
                        .createAdmission(operator, AdmissionCreateCmd(client, principal, "aud-tenancy"))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                        .value
                val scope = if (tenant == null) "business" else "tenant"
                rig.business
                    .createTenantBinding(operator, TenantBindingCreateCmd(admission.id, scope, tenant))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessAdmissionScopeRow>>()
                    .value.id to index
            }
        val holder = rig.callers.holding(admin, BusinessSeedPins.TENANTS_MANAGE_ID, scope = BusinessScope.tenant(t1))
        val listed =
            rig.business
                .listTenantBindings(holder)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<List<co.datapipelines.auth.business.BusinessAdmissionScopeRow>>>()
                .value
        listed.map { it.id } shouldContainExactlyInAnyOrder ids.filter { it.second < 2 }.map { it.first }
        val unknown = rig.business.getTenantBinding(holder, UUID.randomUUID()).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        unknown.status shouldBe HTTP_NOT_FOUND
        rig.business.getTenantBinding(holder, ids[2].first) shouldBe unknown
        rig.business.getTenantBinding(holder, ids[4].first) shouldBe unknown
        rig.business
            .listTenantBindings(operator)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<List<*>>>()
            .value.size shouldBe ids.size
        // e: a tenant-scope grant of a Business-wide collection's permission manages nothing there.
        val tenantClients = rig.callers.holding(admin, BusinessSeedPins.CLIENTS_MANAGE_ID, scope = BusinessScope.tenant(t1))
        rig.business
            .listClients(tenantClients)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe HTTP_FORBIDDEN
        rig.business
            .getClient(tenantClients, client)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe HTTP_FORBIDDEN
        create(tenantClients, "tenant-made").shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe HTTP_FORBIDDEN
    }

    @Test
    fun `A2 g - creating one's own admission needs an approval by another APPROVAL holder`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val client =
            create(
                operator,
                "selfish",
                listOf("aud-selfish-2", "aud-selfish-3"),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>().value.client.id
        val bare = AdmissionCreateCmd(client, admin, "aud-selfish")
        rig.business
            .createAdmission(operator, bare)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe
            "approval_required"

        // A self-approval never exists: #1292 refuses to record it and chk_business_approvals_distinct backs that up.
        val approvals = rig.count("business_auth.approvals")
        rig.bed.controlled.give(BusinessControlledAuthorityKind.APPROVAL, admin)
        biz.refused(recording(bare, initiator = admin).second, admin).reason shouldBe "self_approval_refused"
        rig.count("business_auth.approvals") shouldBe approvals
        rig.bed.controlled.clear()

        val approved = record(bare, initiator = admin, approver = biz.approver(admin))
        val created = rig.business.createAdmission(operator, bare.copy(approvalId = approved))
        created.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>().status shouldBe RegistryCommandOutcome.HTTP_CREATED
        rig.count("business_auth.approvals", "id = ? AND consumed_at IS NOT NULL", approved) shouldBe 1L
        val again = AdmissionCreateCmd(client, admin, "aud-selfish-2", approvalId = approved)
        rig.business
            .createAdmission(operator, again)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe
            "approval_already_used"

        rig.bed.controlled.clear()
        val unconfigured = AdmissionCreateCmd(client, admin, "aud-selfish-3")
        val pending = record(unconfigured, initiator = admin, approver = biz.human(admin), give = false)
        val refused =
            rig.business
                .createAdmission(
                    operator,
                    unconfigured.copy(approvalId = pending),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.reason shouldBe "approval_authority_unconfigured"
        refused.status shouldBe HTTP_UNAVAILABLE

        // An admission for somebody else needs none.
        rig.business
            .createAdmission(operator, AdmissionCreateCmd(client, biz.human(admin), "aud-selfish"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    @Test
    fun `A2 g - restoring one's own admission needs an approval, as creating it does`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val approver = biz.approver(admin)
        val client =
            create(operator, "restorer")
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client.id
        val create = AdmissionCreateCmd(client, admin, "aud-restorer")
        val admission =
            rig.business
                .createAdmission(operator, create.copy(approvalId = record(create, initiator = admin, approver = approver)))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val disabled =
            rig.business
                .updateAdmission(operator, admission.id, AdmissionUpdateCmd(admission.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        val restore = AdmissionUpdateCmd(disabled.revision, "ACTIVE")
        val refused = rig.business.updateAdmission(operator, admission.id, restore).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        refused.reason shouldBe "approval_required"
        rig.text("SELECT status FROM business_auth.client_admissions WHERE id = ?", admission.id) shouldBe "DISABLED"
        val approval = record(restore, initiator = admin, approver = approver, change = "admission.update" to admission.id)
        rig.business
            .updateAdmission(operator, admission.id, restore.copy(approvalId = approval))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
            .value.status shouldBe "ACTIVE"
        rig.count("business_auth.approvals", "id = ? AND consumed_at IS NOT NULL", approval) shouldBe 1L
    }

    @Test
    fun `A4 c - a dropped redirect and audience keep their rows and come back in place`() {
        val admin = biz.bootstrapAdmin()
        val operator = rig.callers.live(admin)
        val created =
            rig.business
                .createClient(
                    operator,
                    ClientCreateCmd(
                        code = "keeper",
                        displayName = "Keeper",
                        kind = "browser",
                        browserOrigin = "https://keeper.example",
                        redirects = listOf("https://keeper.example/a", "https://keeper.example/b"),
                        audiences = listOf("aud-1", "aud-2"),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val id = created.id
        val redirect =
            rig.text(
                "SELECT id::text FROM business_auth.client_redirects WHERE client_id = ? AND exact_uri = ?",
                id,
                "https://keeper.example/b",
            )
        val audience = rig.text("SELECT id::text FROM business_auth.client_audiences WHERE client_id = ? AND audience = ?", id, "aud-2")
        val rows = {
            rig.count("business_auth.client_redirects", "client_id = ?", id) +
                rig.count("business_auth.client_audiences", "client_id = ?", id)
        }
        rows() shouldBe 4L
        // One authority per command (R2-D4): the redirect and the audience are dropped by two PUTs.
        val steps =
            listOf(
                ClientUpdateCmd(0, redirects = listOf("https://keeper.example/a")),
                ClientUpdateCmd(0, audiences = listOf("aud-1")),
                ClientUpdateCmd(0, redirects = listOf("https://keeper.example/a", "https://keeper.example/b")),
                ClientUpdateCmd(0, audiences = listOf("aud-1", "aud-2")),
            )
        val states =
            steps.map { step ->
                val revision = requireNotNull(rig.text("SELECT revision::text FROM business_auth.clients WHERE id = ?", id)).toLong()
                rig.business
                    .updateClient(
                        operator,
                        id,
                        step.copy(expectedRevision = revision),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                rows() shouldBe 4L
                endState("client_redirects", redirect) + "/" + endState("client_audiences", audience)
            }
        states shouldBe
            listOf(
                "DISABLED|true|2/ACTIVE|false|1",
                "DISABLED|true|2/DISABLED|true|2",
                "ACTIVE|false|3/DISABLED|true|2",
                "ACTIVE|false|3/ACTIVE|false|3",
            )
    }

    /** One redirect or audience row as `state|ended|revision`. */
    private fun endState(
        table: String,
        id: String?,
    ): String =
        requireNotNull(
            rig.text(
                "SELECT state || '|' || (disabled_at IS NOT NULL) || '|' || revision FROM business_auth.$table WHERE id = ?::uuid",
                requireNotNull(id),
            ),
        )

    /** Records an approval for exactly [command] by [approver], bound to the next authorization revision. */
    private fun record(
        command: Any,
        initiator: UUID,
        approver: UUID,
        give: Boolean = true,
        change: Pair<String, UUID?> = CREATE,
    ): UUID {
        if (give) rig.bed.controlled.give(BusinessControlledAuthorityKind.APPROVAL, approver)
        val (approvalId, recording) = recording(command, initiator, change)
        if (give) {
            biz.applied(recording, approver)
        } else {
            rig.bed.controlled.give(BusinessControlledAuthorityKind.APPROVAL, approver)
            biz.applied(recording, approver)
            rig.bed.controlled.clear()
        }
        return approvalId
    }

    /**
     * The #1292 command that records an approval of exactly [command] (the registry kind and target of [change]), bound to
     * the next authorization revision. The change digest leaves `approvalId` out, as the service's does.
     */
    private fun recording(
        command: Any,
        initiator: UUID,
        change: Pair<String, UUID?> = CREATE,
    ): Pair<UUID, BusinessAdminCommand.RecordApproval> {
        val approvalId = UUID.randomUUID()
        val digest = rig.digester.digest(change.first, change.second?.toString(), command, setOf("approvalId"))
        return approvalId to
            BusinessAdminCommand.RecordApproval(
                approvalId = approvalId,
                initiatorPrincipalId = initiator,
                targetScope = BusinessScope.BUSINESS,
                changeDigest = digest,
                expectedRevisionsJson = """{"authorization_revision":${biz.revision() + 1}}""",
                expiresAt = biz.now().plus(Duration.ofMinutes(APPROVAL_MINUTES)),
            )
    }

    private companion object {
        val CREATE: Pair<String, UUID?> = "admission.create" to null
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_UNAVAILABLE = 503
        const val FOUR_ENDINGS = 4
        const val APPROVAL_MINUTES = 10L
    }
}
