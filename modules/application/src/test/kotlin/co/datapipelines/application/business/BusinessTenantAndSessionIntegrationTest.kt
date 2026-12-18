package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.DomainOccupancyEvidence
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.util.UUID

/** Single-tenant mode admits nothing new elsewhere, and a session names only what its subject can use (#1292 A6). */
internal class BusinessTenantAndSessionIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    /** One tenant beside the default one, in an installation switched back to a single tenant. */
    private fun dormantTenant(): UUID {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        bed.occupancy = BusinessDomainOccupancy { DomainOccupancyEvidence.Empty }
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = false), admin)
        return tenantId
    }

    private fun membership(
        tenantId: UUID,
        principalId: UUID,
        status: BusinessMembershipStatus = BusinessMembershipStatus.ACTIVE,
    ) = BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantId, principalId, status, biz.always())

    @Test
    fun `single tenant mode refuses every way into another tenant`() {
        val tenantId = dormantTenant()
        val user = biz.human(admin)
        val refusal = conflict("single_tenant_mode_active")
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))

        biz.refused(membership(tenantId, user), admin) shouldBe refusal
        biz.refused(biz.grant(user, roleId, BusinessScope.tenant(tenantId)), admin) shouldBe refusal
        biz.refused(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.ACTIVE), admin) shouldBe refusal
        biz.refused(BusinessAdminCommand.CreateTenant(UUID.randomUUID(), "third", "Third"), admin) shouldBe refusal
        biz.count("business_auth.memberships") shouldBe 0L
        biz.applied(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), admin)
    }

    @Test
    fun `single tenant mode needs proof that the other tenants are empty`() {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val off = BusinessAdminCommand.SetMultiTenantMode(enabled = false)
        val user = biz.human(admin)

        biz.refused(off, admin) shouldBe impaired("domain_occupancy_unconfigured")
        bed.occupancy = BusinessDomainOccupancy { DomainOccupancyEvidence.Occupied(it) }
        biz.refused(off, admin) shouldBe conflict("non_default_tenants_occupied")

        bed.occupancy = BusinessDomainOccupancy { DomainOccupancyEvidence.Empty }
        biz.member(admin, tenantId, user)
        biz.refused(off, admin) shouldBe conflict("non_default_tenants_have_active_access")
        biz.applied(membership(tenantId, user, BusinessMembershipStatus.REVOKED), admin)
        biz.applied(off, admin)
    }

    @Test
    fun `tenant commands refuse what cannot be`() {
        biz.refused(BusinessAdminCommand.SetTenantStatus(UUID.randomUUID(), BusinessTenantStatus.DISABLED), admin) shouldBe
            concealed("tenant_not_found")
        val defaultTenant =
            bed.repositories.installation
                .lockInstallationForUpdate()
                .defaultTenantId
        biz.refused(BusinessAdminCommand.SetTenantStatus(defaultTenant, BusinessTenantStatus.DISABLED), admin) shouldBe
            conflict("default_tenant_cannot_be_disabled")

        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val user = biz.human(admin)
        biz.refused(membership(UUID.randomUUID(), user), admin) shouldBe concealed("tenant_not_found")
        biz.refused(membership(tenantId, UUID.randomUUID()), admin) shouldBe concealed("principal_not_found")
        biz.refused(membership(tenantId, user, BusinessMembershipStatus.REVOKED), admin) shouldBe concealed("membership_not_found")
        biz.applied(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), admin)
        biz.refused(membership(tenantId, user), admin) shouldBe conflict("tenant_disabled")
    }

    @Test
    fun `a session cannot select another principals assignment and cannot tell that it exists`() {
        val clientId = biz.client(admin)
        val user = biz.human(admin)
        biz.admitted(admin, clientId, user)

        val answer = biz.refused(biz.session(clientId, user, biz.assignmentOf(admin)), admin)

        answer shouldBe concealed("assignment_not_found")
        answer shouldBe biz.refused(biz.session(clientId, user, UUID.randomUUID()), admin)
        biz.count("business_auth.sessions") shouldBe 0L
    }

    @ParameterizedTest
    @CsvSource(
        "valid_until = clock_timestamp(), assignment_expired",
        "valid_from = clock_timestamp() + INTERVAL '1 day', assignment_not_started",
        "status = 'DISABLED', assignment_disabled",
        "'status = ''REVOKED'', revoked_at = clock_timestamp()', assignment_revoked",
    )
    fun `a session cannot select an own assignment that is not usable`(
        state: String,
        reason: String,
    ) {
        val (clientId, user, assignmentId) = subjectWithGrant(BusinessScope.BUSINESS)
        bed.migrator.update("UPDATE business_auth.assignments SET ${state.replace("''", "'")} WHERE id = ?", assignmentId) shouldBe 1

        biz.refused(biz.session(clientId, user, assignmentId), admin) shouldBe conflict(reason)
    }

    @Test
    fun `a session needs an enabled client an admission and a current membership`() {
        biz.multiTenant(admin)
        val tenantId = biz.tenant(admin)
        val (clientId, user, assignmentId) = subjectWithGrant(BusinessScope.tenant(tenantId))
        val stranger = biz.human(admin)
        biz.refused(biz.session(clientId, stranger, null), admin) shouldBe conflict("client_not_admitted")
        biz.refused(biz.session(UUID.randomUUID(), user, null), admin) shouldBe concealed("client_not_found")
        biz.refused(biz.session(clientId, user, assignmentId), admin) shouldBe conflict("membership_inactive")

        biz.member(admin, tenantId, user)
        biz.opened(admin, biz.session(clientId, user, assignmentId))
        biz.applied(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), admin)
        biz.refused(biz.session(clientId, user, assignmentId), admin) shouldBe conflict("tenant_disabled")

        biz.applied(BusinessAdminCommand.SetClientEnabled(clientId, enabled = false, reason = "retired"), admin)
        biz.refused(biz.session(clientId, user, null), admin) shouldBe conflict("client_disabled")
    }

    @Test
    fun `a session belongs to an active human and ends in the future`() {
        val (clientId, user, _) = subjectWithGrant(BusinessScope.BUSINESS)
        val session = biz.session(clientId, user, null)
        val service = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(service, BusinessPrincipalKind.SERVICE, user), admin)

        biz.refused(session.copy(expiresAt = biz.now()), admin) shouldBe invalid("session_expiry_in_past")
        biz.refused(session.copy(subjectPrincipalId = UUID.randomUUID()), admin) shouldBe concealed("subject_not_found")
        biz.refused(session.copy(subjectPrincipalId = service), admin) shouldBe conflict("session_principal_ineligible")
        biz.send(session, Sender(admin)).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
    }

    /** A client, a person admitted to it, and that person's ordinary assignment at [scope]. */
    private fun subjectWithGrant(scope: BusinessScope): Triple<UUID, UUID, UUID> {
        val clientId = biz.client(admin)
        val user = biz.human(admin)
        biz.admitted(admin, clientId, user)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        return Triple(clientId, user, biz.granted(admin, biz.grant(user, roleId, scope), approved = false))
    }
}
