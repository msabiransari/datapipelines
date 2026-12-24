package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessApprovalRow
import co.datapipelines.auth.business.BusinessAssignmentRow
import co.datapipelines.auth.business.BusinessCommandReceiptRow
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityLinkIntentRow
import co.datapipelines.auth.business.BusinessIdentityLinkRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessInstallationRow
import co.datapipelines.auth.business.BusinessPrincipalRow
import co.datapipelines.auth.business.BusinessReductionTarget
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.FenceTarget
import java.time.Instant
import java.util.UUID

/** The five JDBC repositories of `business_auth`, over one primary metadata DataSource (#1292). */
class BusinessRepositories(
    val installation: BusinessInstallationRepository,
    val identity: BusinessIdentityRepository,
    val customRoles: BusinessCustomRoleRepository,
    val definitions: BusinessDefinitionRepository,
    val grants: BusinessGrantRepository,
)

/** One call of the administration port with the two digests that identify it. */
internal data class CommandAttempt(
    val command: BusinessAdminCommand,
    val expectedRevision: Long,
    val proof: BusinessAdminProof,
    val assignmentRecovery: BusinessAssignmentRecoveryAttempt? = null,
) {
    /** Who retries what: the same caller, client, actor, scope and retry id name the same command. */
    val identityKey: String =
        BusinessDigestSupport.sha256Hex(
            listOf(
                proof.callerPrincipalId.toString(),
                proof.clientId?.toString().orEmpty(),
                proof.actorPrincipalId?.toString().orEmpty(),
                command.scope.kind.wire,
                command.scope.tenantId
                    ?.toString()
                    .orEmpty(),
                proof.retryId.trim(),
            ).joinToString("|"),
        )

    /** The principals who ask: the caller, and the human acting for it. */
    val editors: Set<UUID> = setOfNotNull(proof.callerPrincipalId, proof.actorPrincipalId)

    val digest: String = BusinessChangeDigest.of(command)
}

/** The assignments and links one `RestoreQuarantine` names, each list in id order. */
internal data class RestoredRows(
    val assignments: List<BusinessAssignmentRow> = emptyList(),
    val links: List<BusinessIdentityLinkRow> = emptyList(),
) {
    fun principals(): Set<UUID> = (assignments.map { it.principalId } + links.map { it.principalId }).toSet()
}

/** What the primary says about one command's rows; [principals] holds every principal the command involves. */
internal data class CommandFacts(
    val attempt: CommandAttempt,
    val installation: BusinessInstallationRow,
    val now: Instant,
    val principals: Map<UUID, BusinessPrincipalRow>,
    val assignment: BusinessAssignmentRow? = null,
    val link: BusinessIdentityLinkRow? = null,
    val approval: BusinessApprovalRow? = null,
    /** The raw target intent a `RevokeIdentityLink` names when no bound link has that id (#1337 r3 D3). */
    val intent: BusinessIdentityLinkIntentRow? = null,
    /** The rows a `RestoreQuarantine` ends again (#1337 r4 E9). */
    val restored: RestoredRows = RestoredRows(),
) {
    /** Active, and for a service also with its active human owner. */
    fun isActivePrincipal(principalId: UUID): Boolean {
        val principal = principals[principalId] ?: return false
        val owner = principal.ownerPrincipalId?.let(principals::get)
        val ownerHolds = principal.kind == HUMAN || (owner != null && owner.kind == HUMAN && owner.status == ACTIVE)
        return principal.status == ACTIVE && ownerHolds
    }

    fun isActiveHuman(principalId: UUID): Boolean = principals[principalId]?.let { it.kind == HUMAN && it.status == ACTIVE } == true

    private companion object {
        const val HUMAN = "human"
        const val ACTIVE = "ACTIVE"
    }
}

/** What one operation decided: either a refusal, or a change whose [Ok.write] has not touched a row yet. */
internal sealed interface OpResult {
    class Ok(
        val resultRef: String,
        val subjectPrincipalId: UUID? = null,
        val multiTenantEnabled: Boolean? = null,
        val rotateRestoreEpoch: Boolean = false,
        val serviceState: String? = null,
        val reductionRow: Pair<BusinessReductionTarget, UUID>? = null,
        val reactivateFences: Set<FenceTarget> = emptySet(),
        val continuation: BusinessAssignmentContinuationEvidence? = null,
        val write: () -> Unit = {},
    ) : OpResult

    data class Fail(
        val error: BusinessError,
        val reason: String,
    ) : OpResult
}

/** A command as far as its checks took it. */
internal sealed interface Prepared {
    data class Refused(
        val failure: OpResult.Fail,
        val revision: Long?,
    ) : Prepared

    /** The caller may see it, and it was asked before: [receipt] is the stored answer. */
    data class Repeated(
        val receipt: BusinessCommandReceiptRow,
        val revision: Long,
    ) : Prepared

    class Ready(
        val facts: CommandFacts,
        val change: OpResult.Ok,
    ) : Prepared
}

/** An outcome and the audit row it still owes, unless the command's transaction wrote the row. */
internal data class Answer(
    val outcome: BusinessAdminOutcome,
    val audit: AuditEntry?,
)
