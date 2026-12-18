package co.datapipelines.integration

import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.matchers.shouldBe
import java.util.UUID

/** Two real replicas with one Business installation and ordinary holders for write-admission checks. */
internal class ReductionContractDeployment(
    val harness: BusinessMetadataContractHarness,
    val first: BusinessContractReplica,
    val second: BusinessContractReplica,
) {
    val biz = BusinessContractScenario(harness, first)
    val admin = biz.administrator()
    val client = biz.client(admin)
    val role = biz.ordinaryRole(admin)

    fun holder(scope: BusinessScope = BusinessScope.BUSINESS): ContractHolder = biz.holder(admin, client, role, scope)

    fun manager(): Pair<UUID, UUID> {
        val principal = biz.human(admin)
        val managerRole = biz.standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)
        val grant = biz.grant(principal, managerRole)
        biz.approved(grant, admin)
        return principal to grant.assignmentId
    }

    fun revoke(
        grant: UUID,
        sourceRevision: Long = 2L,
    ) = BusinessAdminCommand.RevokeAssignment(grant, BusinessScope.BUSINESS, sourceRevision, "left")

    fun assertAudit(
        correlationId: UUID,
        outcome: String,
        reason: String,
    ) {
        harness.migrator.query(
            "SELECT outcome, reason_code FROM business_auth.audit_events WHERE correlation_id = ?",
            { rs, _ -> rs.getString(1) to rs.getString(2) },
            correlationId,
        ) shouldBe listOf(outcome to reason)
    }

    fun assertNoReceipt(
        command: BusinessAdminCommand,
        sender: ContractSender,
    ) {
        val scope = command.scope
        val clientId = BusinessContractScenario.OPERATOR_CLIENT
        val identity = listOf(sender.caller, clientId, "", scope.kind.wire, scope.tenantId?.toString().orEmpty(), sender.retryId)
        first.repositories.installation.findCommandReceipt(BusinessDigestSupport.sha256Hex(identity.joinToString("|"))) shouldBe null
    }

    fun lockPrincipal(id: UUID) = "SELECT id FROM business_auth.principals WHERE id = '$id' FOR UPDATE"
}

internal const val LOCK_BUSINESS_INSTALLATION = "SELECT singleton_key FROM business_auth.installation FOR UPDATE"

internal fun BusinessMetadataContractHarness.inReductionDeployment(block: ReductionContractDeployment.() -> Unit) {
    reset()
    onTwoReplicas { first, second -> ReductionContractDeployment(this, first, second).block() }
}
