package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ValidityInterval
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** The pure rules of Business administration (#1292 §A.3). */
internal class BusinessAdminPolicyTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val id = UUID.randomUUID()

    private fun interval(
        from: Long,
        until: Long?,
    ) = ValidityInterval(now.plusSeconds(from), until?.let(now::plusSeconds))

    private fun survives(vararg remaining: ValidityInterval) = BusinessAdminPolicy.survivesAllKnownBoundaries(remaining.toList(), now)

    @Test
    fun `administrators cover now and every known expiry`() {
        survives() shouldBe false
        survives(interval(-10, null)) shouldBe true
        survives(interval(-10, 100)) shouldBe false
        survives(interval(1, null)) shouldBe false
        survives(interval(-10, 100), interval(100, null)) shouldBe true
        survives(interval(-10, 100), interval(101, null)) shouldBe false
    }

    @Test
    fun `only commands that end a fenced authority are reductions`() {
        val unbounded = interval(0, null)
        val ending =
            listOf(
                BusinessAdminCommand.RevokeAssignment(id, BusinessScope.BUSINESS, 1L, "r"),
                BusinessAdminCommand.DisableAssignment(id, BusinessScope.BUSINESS, 1L, "r"),
                BusinessAdminCommand.RevokeIdentityLink(id, 1L, "r"),
                BusinessAdminCommand.SetPrincipalStatus(id, BusinessPrincipalStatus.DISABLED, "r"),
                BusinessAdminCommand.UpsertMembership(id, id, id, BusinessMembershipStatus.REVOKED, unbounded),
                BusinessAdminCommand.UpsertClientAdmission(id, id, id, "aud", BusinessClientAdmissionStatus.REVOKED),
                BusinessAdminCommand.SetClientEnabled(id, enabled = false, reason = "r"),
            )
        val others =
            listOf(
                BusinessAdminCommand.SetPrincipalStatus(id, BusinessPrincipalStatus.ACTIVE, "r"),
                BusinessAdminCommand.UpsertMembership(id, id, id, BusinessMembershipStatus.ACTIVE, unbounded),
                BusinessAdminCommand.UpsertClientAdmission(id, id, id, "aud", BusinessClientAdmissionStatus.ACTIVE),
                BusinessAdminCommand.SetClientEnabled(id, enabled = true, reason = "r"),
                BusinessAdminCommand.PrepareDisable("r"),
            )
        ending.map(BusinessAdminPolicy::isAuthorityReducing).distinct() shouldBe listOf(true)
        others.map(BusinessAdminPolicy::isAuthorityReducing).distinct() shouldBe listOf(false)
    }

    @Test
    fun `text is bounded by what the column holds`() {
        val refusal = OpResult.Fail(BusinessError.INVALID_INPUT, "text_out_of_bounds")
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.CreateTenant(id, " ", "Name")) shouldBe refusal
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.CreateTenant(id, "t", "x".repeat(257))) shouldBe refusal
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.UpsertDatasourceBinding(id, id, "a", "x".repeat(129))) shouldBe refusal
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.PrepareDisable("")) shouldBe refusal
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.CreateTenant(id, "t", "x".repeat(256))) shouldBe null
        BusinessAdminPolicy.inputRefusal(BusinessAdminCommand.SetMultiTenantMode(enabled = true)) shouldBe null
    }

    @Test
    fun `a change digest names every field of its command`() {
        val grant =
            BusinessAdminCommand.GrantAssignment(
                assignmentId = id,
                principalId = id,
                roleNamespace = BusinessRoleNamespace.STANDARD,
                roleId = id,
                targetScope = BusinessScope.BUSINESS,
                provenance = "p",
                validity = interval(0, 10),
            )
        val digest = BusinessChangeDigest.of(grant)
        BusinessChangeDigest.of(grant.copy()) shouldBe digest
        listOf(
            grant.copy(principalId = UUID.randomUUID()),
            grant.copy(roleId = UUID.randomUUID()),
            grant.copy(targetScope = BusinessScope.tenant(id)),
            grant.copy(provenance = "q"),
            grant.copy(validity = interval(0, 11)),
            grant.copy(sourceRevision = 2L),
        ).forEach { BusinessChangeDigest.of(it) shouldNotBe digest }
    }
}
