package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.TenantAssignmentResult
import co.datapipelines.authorization.ValidityInterval
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.sql.Connection
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID

/** A grant resolves only for the principal it belongs to, and only while everything it depends on holds (#1292 A1). */
internal class BusinessGrantResolutionIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }
    private val clientId by lazy { biz.client(admin) }

    /** A person admitted to the client, with an ordinary Business-wide role. */
    private inner class Holder {
        val id: UUID = biz.human(admin)
        val roleId: UUID = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val assignmentId: UUID = biz.granted(admin, biz.grant(id, roleId), approved = false)

        init {
            biz.admitted(admin, clientId, id)
        }

        fun request(assignment: UUID = assignmentId) = BusinessGrantResolveRequest(id, clientId, BusinessScenario.AUDIENCE, assignment)

        fun write(assignment: UUID = assignmentId) = SampleWrite(id, clientId, assignment, roleId, UUID.randomUUID())
    }

    private fun rejected(
        reason: String,
        error: BusinessError = BusinessError.DENIED,
    ) = BusinessGrantResolution.Rejected(error, reason)

    private fun liveVerdict(write: SampleWrite): LiveAuthorityVerdict =
        bed.runtime.transitionAdapters.liveAuthority
            .requireCurrent(write.command(bed, biz.now()), emptyMap())

    @Test
    fun `another principals assignment resolves exactly like an unknown one`() {
        val user = biz.human(admin)
        biz.admitted(admin, clientId, user)
        val adminAssignment = biz.assignmentOf(admin)
        val request = BusinessGrantResolveRequest(user, clientId, BusinessScenario.AUDIENCE, adminAssignment)

        val answer = biz.resolve(request)

        answer shouldBe rejected("assignment_inactive")
        answer shouldBe biz.resolve(request.copy(assignmentId = UUID.randomUUID()))
        val write = SampleWrite(user, clientId, adminAssignment, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, UUID.randomUUID())
        liveVerdict(write) shouldBe LiveAuthorityVerdict.Denied("assignment_inactive")
    }

    @Test
    fun `an actor cannot borrow another principals assignment`() {
        val holder = Holder()
        val actor = biz.human(admin)
        holds(BusinessControlledAuthorityKind.ACTING, actor)
        val borrowed = biz.assignmentOf(admin)

        biz.resolve(holder.request().copy(actorPrincipalId = actor, actorAssignmentId = borrowed)) shouldBe
            rejected("actor_assignment_inactive")
        liveVerdict(holder.write().copy(actor = actor, actorAssignmentId = borrowed)) shouldBe
            LiveAuthorityVerdict.Denied("actor_assignment_inactive")
    }

    @Test
    fun `an actor with a grant of its own acts only while it holds the acting authority`() {
        val holder = Holder()
        val actor = Holder()
        val request = holder.request().copy(actorPrincipalId = actor.id, actorAssignmentId = actor.assignmentId)

        biz.resolve(request) shouldBe rejected("acting_authority_unconfigured", BusinessError.IMPAIRED)

        holds(BusinessControlledAuthorityKind.ACTING)
        biz.resolve(request) shouldBe rejected("acting_not_allowed")

        holds(BusinessControlledAuthorityKind.ACTING, actor.id)
        val resolved = biz.resolve(request).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        resolved.actor?.id shouldBe actor.id
        resolved.assignment.id shouldBe holder.assignmentId
    }

    @Test
    fun `a tenant grant stops resolving when its tenant is disabled`() {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val holder = Holder()
        biz.member(admin, tenantId, holder.id)
        val scope = BusinessScope.tenant(tenantId)
        val scoped = biz.granted(admin, biz.grant(holder.id, holder.roleId, scope), approved = false)
        biz
            .resolve(holder.request(scoped))
            .shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
            .membership
            ?.tenantId shouldBe tenantId

        biz.applied(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), admin)

        biz.resolve(holder.request(scoped)) shouldBe rejected("tenant_disabled")
        liveVerdict(holder.write(scoped).copy(scope = scope)) shouldBe LiveAuthorityVerdict.Denied("tenant_disabled")
    }

    @Test
    fun `a retired standard role and a disabled custom role stop resolving`() {
        val holder = Holder()
        val customRole = biz.customRole(admin, biz.ordinaryPermission(admin))
        val customGrant =
            biz.grant(holder.id, customRole).copy(roleNamespace = BusinessRoleNamespace.CUSTOM, customRoleVersion = 1)
        biz.granted(admin, customGrant, approved = false)
        biz.resolve(holder.request(customGrant.assignmentId)).shouldBeInstanceOf<BusinessGrantResolution.Resolved>().roleVersion shouldBe 1

        biz.applied(BusinessAdminCommand.RetireDefinition(BusinessDefinitionKind.STANDARD_ROLE, holder.roleId, "unused"), admin)
        biz.applied(BusinessAdminCommand.SetCustomRoleStatus(customRole, BusinessCustomRoleStatus.DISABLED, "unused"), admin)

        biz.resolve(holder.request()) shouldBe rejected("role_inactive")
        biz.resolve(holder.request(customGrant.assignmentId)) shouldBe rejected("role_inactive")
        liveVerdict(holder.write()) shouldBe LiveAuthorityVerdict.Denied("role_inactive")
    }

    @Test
    fun `a missing generation row is an impaired answer and never a made up one`() {
        val holder = Holder()
        bed.migrator.update("DELETE FROM business_auth.role_generations WHERE role_id = ?", holder.roleId) shouldBe 1

        biz.resolve(holder.request()) shouldBe rejected("role_generation_missing", BusinessError.IMPAIRED)
        liveVerdict(holder.write()) shouldBe LiveAuthorityVerdict.Unavailable("role_generation_missing")
    }

    @Test
    fun `one resolution is one statement and one snapshot is one repeatable read transaction`() {
        val holder = Holder()

        val resolvingRecord = bed.dataSource.record { biz.resolve(holder.request()) }
        resolvingRecord.statementsOnly() shouldHaveSize 1
        resolvingRecord.transactionEnds() shouldBe 0

        val snapshotRecord = bed.dataSource.record { bed.runtime.definitions.snapshot() }
        snapshotRecord.transactionEnds() shouldBe 1
        val snapshot = snapshotRecord.statementsOnly()
        snapshot.size shouldBeGreaterThan 1
        snapshot.map { it.connectionId }.distinct() shouldHaveSize 1
        snapshot.map { it.autoCommit }.distinct() shouldBe listOf(false)
        snapshot.map { it.isolation }.distinct() shouldBe listOf(Connection.TRANSACTION_REPEATABLE_READ)
    }

    @Test
    fun `resolution answers each ended precondition with its own reason`() {
        val holder = Holder()
        val request = holder.request()

        biz.resolve(request.copy(principalId = UUID.randomUUID())) shouldBe rejected("principal_inactive")
        biz.resolve(request.copy(clientId = UUID.randomUUID())) shouldBe rejected("client_disabled")
        biz.resolve(request.copy(audience = "other")) shouldBe rejected("client_not_admitted")
        bed.migrator.update("UPDATE business_auth.assignments SET valid_until = clock_timestamp() WHERE id = ?", holder.assignmentId)
        biz.resolve(request) shouldBe rejected("assignment_inactive")
        biz.applied(BusinessAdminCommand.PrepareDisable("maintenance"), admin)
        biz.resolve(request) shouldBe rejected("business_disabled", BusinessError.IMPAIRED)
    }

    @Test
    fun `subject and actor tenant holds each defeat a previously usable assignment on both clients`() {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val independentTenant = biz.tenant(admin)
        val subject = Holder()
        val actor = Holder()
        val subjectGrant = tenantGrant(subject, tenant)
        val actorGrant = tenantGrant(actor, tenant)
        val independentGrant = tenantGrant(subject, independentTenant)
        val otherClient = biz.client(admin)
        biz.admitted(admin, otherClient, subject.id)
        holds(BusinessControlledAuthorityKind.ACTING, actor.id)
        val acting = subject.request(subjectGrant).copy(actorPrincipalId = actor.id, actorAssignmentId = actorGrant)

        biz.resolve(acting).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        biz.resolve(acting.copy(clientId = otherClient)).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        bed.runtime.tenantAssignments
            .current(subject.id, tenant)
            .shouldBeInstanceOf<TenantAssignmentResult.Resolved>()

        bed.markLegacyAssignments(actorGrant)
        biz.resolve(acting) shouldBe rejected("tenant_assignment_conflict")
        biz.resolve(acting.copy(actorAssignmentId = actor.assignmentId)).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        bed.markLegacyAssignments(subjectGrant)

        listOf(clientId, otherClient).forEach { client ->
            biz.resolve(subject.request(subjectGrant).copy(clientId = client)) shouldBe rejected("tenant_assignment_conflict")
        }
        bed.runtime.tenantAssignments.current(subject.id, tenant) shouldBe
            TenantAssignmentResult.Rejected(BusinessError.DENIED, "tenant_assignment_conflict")
        biz.resolve(subject.request(independentGrant)).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        biz.resolve(subject.request()).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
    }

    @Test
    fun `scope discovery supports a loginless human and a failed cardinality read refuses a warmed resolution`() {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val loginless = biz.human(admin)
        val holder = Holder()
        biz.member(admin, tenant, loginless)
        val assignment = biz.granted(admin, biz.grant(loginless, holder.roleId, BusinessScope.tenant(tenant)), approved = false)
        val request = holder.request(tenantGrant(holder, tenant))

        val resolved =
            bed.runtime.tenantAssignments
                .current(loginless, tenant)
                .shouldBeInstanceOf<TenantAssignmentResult.Resolved>()
        resolved.assignment.id shouldBe assignment
        resolved.roleVersion shouldBe 1
        resolved.authorizationRevision shouldBe biz.revision()
        biz.resolve(request).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        biz.resolve(request.copy(principalId = loginless, assignmentId = assignment)) shouldBe rejected("client_not_admitted")

        bed.migrator.execute("REVOKE SELECT ON business_auth.assignment_hold_members FROM dp_runtime")
        try {
            biz.resolve(request) shouldBe rejected("tenant_assignment_unavailable", BusinessError.IMPAIRED)
            bed.runtime.tenantAssignments.current(loginless, tenant) shouldBe
                TenantAssignmentResult.Rejected(BusinessError.IMPAIRED, "tenant_assignment_unavailable")
        } finally {
            bed.migrator.execute("GRANT SELECT ON business_auth.assignment_hold_members TO dp_runtime")
        }
        biz.resolve(request).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
    }

    @Test
    fun `a settled reduction releases the whole pair and preserves the surviving assignment and original receipt`() {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val holder = Holder()
        val first = tenantGrant(holder, tenant)
        val scope = BusinessScope.tenant(tenant)
        val secondRole = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val firstCutoff = biz.now().plus(Duration.ofHours(1))
        bed.migrator.update("UPDATE business_auth.assignments SET valid_until = ? WHERE id = ?", Timestamp.from(firstCutoff), first)
        val secondCutoff = firstCutoff.plus(Duration.ofHours(1))
        val second = biz.grant(holder.id, secondRole, scope, validity = ValidityInterval(firstCutoff, secondCutoff))
        biz.granted(admin, second, approved = false)
        val third = biz.grant(holder.id, secondRole, scope, validity = ValidityInterval(secondCutoff, null))
        biz.granted(admin, third, approved = false)
        bed.markLegacyAssignments(first, second.assignmentId, third.assignmentId)
        bed.migrator.update("UPDATE business_auth.assignments SET valid_until = NULL WHERE id = ?", first)

        biz.resolve(holder.request(first)) shouldBe rejected("tenant_assignment_conflict")
        val beforeFirstClose = biz.revision()
        biz.applied(BusinessAdminCommand.DisableAssignment(third.assignmentId, scope, 2, "reconcile"), admin)
        biz.revision() shouldBe beforeFirstClose + 1
        biz.count("business_auth.assignment_hold_members") shouldBe 5L
        biz.resolve(holder.request(first)) shouldBe rejected("tenant_assignment_conflict")

        val revision = biz.revision()
        val reduce = BusinessAdminCommand.DisableAssignment(second.assignmentId, scope, 2, "reconcile")
        val sender = Sender(admin, revision = revision)
        val receipt = biz.applied(reduce, sender)

        biz.revision() shouldBe revision + 2
        val after = bed.repositories.grants.findAssignment(second.assignmentId)
        after?.status shouldBe "DISABLED"
        after?.grantRevision shouldBe 2L
        after?.holdAssignmentId shouldBe null
        biz.count("business_auth.assignment_hold_members") shouldBe 0L
        bed.migrator.queryForObject(
            "SELECT details_json->'surviving_assignment_ids'->>0 FROM business_auth.audit_events WHERE evidence_ref = ?",
            String::class.java,
            receipt.receiptId.toString(),
        ) shouldBe first.toString()
        biz
            .resolve(holder.request(first))
            .shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
            .assignment.id shouldBe first
        biz.applied(reduce, sender).receiptId shouldBe receipt.receiptId
        biz.revision() shouldBe revision + 2
    }

    @Test
    fun `restore quarantine removes the active key of a held assignment and keeps the pair closed without F02 evidence`() {
        biz.multiTenant(admin)
        val tenant = biz.tenant(admin)
        val holder = Holder()
        val id = tenantGrant(holder, tenant)
        bed.markLegacyAssignments(id)

        biz.applied(BusinessAdminCommand.RestoreQuarantine(revokedAssignmentIds = setOf(id), reason = "restore"), admin)

        val grant =
            bed.repositories.grants
                .findAssignment(id)
                .shouldNotBeNull()
        grant.status shouldBe "REVOKED"
        grant.holdAssignmentId shouldBe id
        bed.migrator.queryForList(
            "SELECT phase FROM business_auth.assignment_hold_members WHERE assignment_id = ?",
            String::class.java,
            id,
        ) shouldBe listOf("ended")
        biz.resolve(holder.request(id)) shouldBe rejected("tenant_assignment_conflict")
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `current recovery proof can finish a replacement or a held pair`(held: Boolean) {
        BusinessAssignmentRecoveryScenario(bed, biz).proveReplacementAndRelease(held, administrator())
    }

    private fun tenantGrant(
        holder: Holder,
        tenantId: UUID,
    ): UUID {
        biz.member(admin, tenantId, holder.id)
        return biz.granted(admin, biz.grant(holder.id, holder.roleId, BusinessScope.tenant(tenantId)), approved = false)
    }
}
