package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import java.time.Instant
import java.util.UUID

/** One write a person wants to make, and the stored assignment it relies on. */
internal data class SampleWrite(
    val subject: UUID,
    val clientId: UUID,
    val assignmentId: UUID,
    val roleId: UUID,
    val sid: UUID,
    val actor: UUID? = null,
    val actorAssignmentId: UUID? = null,
    val scope: BusinessScope = BusinessScope.BUSINESS,
    val audience: String = BusinessScenario.AUDIENCE,
) {
    /** Names the write for the bed's assignment resolver. */
    private val operationId = "op.${UUID.randomUUID()}"

    /** The admission command, with the assignment registered as the one this operation selected. */
    fun command(
        bed: BusinessTestBed,
        now: Instant,
    ): WriteAdmissionCommand {
        bed.selectedAssignments[operationId] = BusinessWriteAssignments(assignmentId, actorAssignmentId)
        val authority = authority()
        return WriteAdmissionCommand(
            authority = authority,
            retryKey = operationId,
            method = "POST",
            concreteTarget = "/api/business/v1/items",
            deadline = now.plusSeconds(DEADLINE_SECONDS),
            fenceTargets = WriteFenceTargets.forBusinessAdmission("business", authority, grantId = assignmentId.toString()),
        )
    }

    private fun authority() =
        WriteAuthorityContext(
            callerKind = WriteCallerKind.HUMAN,
            callerId = (actor ?: subject).toString(),
            clientId = clientId.toString(),
            subjectId = subject.toString(),
            subjectKind = WriteSubjectKind.HUMAN,
            acting = actor != null,
            actorId = actor?.toString(),
            channel = WriteChannel.REST,
            audience = audience,
            scope = if (scope.kind == BusinessScopeKind.TENANT) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
            tenantId = scope.tenantId?.toString(),
            workspaceId = null,
            resourceWorkspaceId = BusinessScenario.OWNER_WORKSPACE.toString(),
            datasourceId = "ds-1",
            operationId = operationId,
            version = 1,
            resourceId = "item-1",
            resourceVersion = 1,
            policyId = "policy-1",
            policyVersion = 1,
            roleId = roleId.toString(),
            action = "write",
            grantRevision = 1L,
            sid = sid,
            sessionRevision = 1L,
            contextRevision = 1L,
        )

    private companion object {
        const val DEADLINE_SECONDS = 30L
    }
}
