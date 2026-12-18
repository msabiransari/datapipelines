package co.datapipelines.application.transition

import co.datapipelines.application.admission.FenceReactivationOutcome
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosedAuthority
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.WriteAdmissionState
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

data class RegistryFenceCloseRequest(
    val callerId: String,
    val clientId: String,
    val subjectId: String,
    val namespace: String,
    val scope: WriteScopeKind,
    val tenantId: String? = null,
    val targetRef: String,
    val expectedRevision: Long,
    val authorityNamespace: String,
    val authorityKind: AuthorityKind,
    val authorityId: String,
    val fenceTargets: Set<FenceTarget>,
)

sealed interface RegistryFenceCloseOutcome {
    data object NoActiveFences : RegistryFenceCloseOutcome

    data class Completed(
        val transitionId: UUID,
    ) : RegistryFenceCloseOutcome

    data class PendingSettlement(
        val transitionId: UUID,
        val unsettledCount: Int,
    ) : RegistryFenceCloseOutcome

    data class Conflict(
        val reason: String,
    ) : RegistryFenceCloseOutcome
}

/**
 * Coordinates F02 fence locking, closure with `write_transitions` settlement tracking, and
 * post-settlement fence reactivation (#1293, #1325) for System and Business registry mutations.
 */
interface RegistryFenceCoordinator {
    fun lockFencesForUpdate(targets: Collection<FenceTarget>)

    fun closeFencesInCurrentTransaction(request: RegistryFenceCloseRequest): RegistryFenceCloseOutcome

    fun reactivateSettledFencesInCurrentTransaction(targets: Collection<FenceTarget>): FenceReactivationOutcome

    fun settleTransitionIfReady(transitionId: UUID): Boolean
}

class JdbcRegistryFenceCoordinator(
    jdbc: NamedParameterJdbcTemplate,
    private val digests: WriteAdmissionDigests,
    private val admissionStore: WriteAdmissionStore,
) : RegistryFenceCoordinator {
    private val admissionRepo = WriteAdmissionRepository(jdbc)
    private val transitionRepo = TransitionRepository(jdbc)

    override fun lockFencesForUpdate(targets: Collection<FenceTarget>) {
        val sortedKeys = targets.map(digests::fenceKey).distinct().sorted()
        if (sortedKeys.isNotEmpty()) {
            admissionRepo.lockFencesForUpdate(sortedKeys)
        }
    }

    override fun closeFencesInCurrentTransaction(request: RegistryFenceCloseRequest): RegistryFenceCloseOutcome {
        val sortedKeys =
            request.fenceTargets
                .map(digests::fenceKey)
                .distinct()
                .sorted()
        val locked = if (sortedKeys.isEmpty()) emptyList() else admissionRepo.lockFencesForUpdate(sortedKeys)
        if (locked.isEmpty()) return RegistryFenceCloseOutcome.NoActiveFences
        val openFences = locked.filter { !it.closed }
        return if (openFences.isEmpty()) {
            checkAlreadyClosedFences(sortedKeys, locked)
        } else {
            openAndRecordTransition(request, sortedKeys, openFences)
        }
    }

    private fun checkAlreadyClosedFences(
        sortedKeys: List<Digest32>,
        locked: List<co.datapipelines.authorization.WriteFence>,
    ): RegistryFenceCloseOutcome {
        val unsettled = admissionRepo.findAdmittedDecisionIdsForFences(sortedKeys)
        val holder = locked.firstNotNullOfOrNull { it.transitionId }
        return if (unsettled.isNotEmpty() && holder != null) {
            RegistryFenceCloseOutcome.PendingSettlement(holder, unsettled.size)
        } else {
            RegistryFenceCloseOutcome.NoActiveFences
        }
    }

    private fun openAndRecordTransition(
        request: RegistryFenceCloseRequest,
        sortedKeys: List<Digest32>,
        openFences: List<co.datapipelines.authorization.WriteFence>,
    ): RegistryFenceCloseOutcome {
        val transitionId = UUID.randomUUID()
        val advanced = closeOpenFences(openFences, transitionId)
        if (advanced == null) return RegistryFenceCloseOutcome.Conflict("fence_close_conflict")
        transitionRepo.insertTransition(buildNewTransition(transitionId, request))
        advanced.forEach { transitionRepo.insertFence(transitionId, it) }
        val unsettled = admissionRepo.findAdmittedDecisionIdsForFences(sortedKeys)
        unsettled.forEach { transitionRepo.insertDecision(transitionId, it) }
        return if (unsettled.isEmpty()) {
            transitionRepo.finish(transitionId, TransitionLifecycle.COMPLETED)
            RegistryFenceCloseOutcome.Completed(transitionId)
        } else {
            RegistryFenceCloseOutcome.PendingSettlement(transitionId, unsettled.size)
        }
    }

    private fun closeOpenFences(
        openFences: List<co.datapipelines.authorization.WriteFence>,
        transitionId: UUID,
    ): List<TransitionFence>? {
        val advanced = mutableListOf<TransitionFence>()
        for (fence in openFences) {
            if (admissionRepo.closeFenceAtEpoch(fence.fenceKey, fence.epoch, transitionId) != 1) return null
            advanced += TransitionFence(fence.fenceKey, fence.epoch + 1L)
        }
        return advanced
    }

    private fun buildNewTransition(
        transitionId: UUID,
        request: RegistryFenceCloseRequest,
    ): NewTransition {
        val expectedRev = request.expectedRevision.coerceAtLeast(1L)
        val view =
            TransitionView(
                transitionId = transitionId,
                action = TransitionAction.AUTHORITY_INVALIDATION,
                namespace = request.namespace,
                callerKind = WriteCallerKind.HUMAN,
                callerId = request.callerId,
                clientId = request.clientId,
                subjectId = request.subjectId,
                actorId = null,
                sid = null,
                scope = request.scope,
                tenantId = request.tenantId,
                workspaceId = null,
                targetRef = request.targetRef,
                pins = TransitionPins(sourceId = request.authorityId, sourceRevision = expectedRev, targetId = request.authorityId),
                expectedRevision = expectedRev,
                pendingRevision = expectedRev + 1L,
                createdAt = Instant.EPOCH,
                closedAuthority = ClosedAuthority(request.authorityNamespace, request.authorityKind, request.authorityId),
            )
        val pinsJson = """{"v":"1","action":"authority.invalidate","target":"${request.authorityId}"}"""
        return NewTransition(
            view = view,
            commandId = sha256("cmd:$transitionId"),
            commandDigest = sha256("dig:$transitionId:${request.targetRef}"),
            pinsJson = pinsJson,
            originalProofDigest = sha256("orig:$transitionId"),
            proofKind = TransitionProofKind.ADMIN,
            proofDigest = sha256("proof:$transitionId"),
            proofTtl = Duration.ofMinutes(PROOF_TTL_MINUTES),
        )
    }

    override fun reactivateSettledFencesInCurrentTransaction(targets: Collection<FenceTarget>): FenceReactivationOutcome {
        val sortedKeys = targets.map(digests::fenceKey).distinct().sorted()
        return admissionStore.reactivateSettledFencesInCurrentTransaction(sortedKeys)
    }

    override fun settleTransitionIfReady(transitionId: UUID): Boolean {
        val row = transitionRepo.findById(transitionId, forUpdate = true)
        return when (row?.state) {
            TransitionLifecycle.COMPLETED -> true
            TransitionLifecycle.PENDING -> finishIfSettled(transitionId)
            else -> false
        }
    }

    private fun finishIfSettled(transitionId: UUID): Boolean {
        val decisions = transitionRepo.decisionsOf(transitionId)
        val states = transitionRepo.lockAdmissionStates(decisions)
        return if (states.values.any { it == WriteAdmissionState.ADMITTED }) {
            false
        } else {
            transitionRepo.finish(transitionId, TransitionLifecycle.COMPLETED) == 1
        }
    }

    private fun sha256(input: String): Digest32 =
        Digest32.of(MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8)))

    private companion object {
        const val PROOF_TTL_MINUTES = 5L
    }
}
