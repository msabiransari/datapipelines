package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.VerifiedTransitionContext
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID

/**
 * Keyed digests of a transition (#1286 §A.1, §Security), in #1285's length-prefixed HMAC encoding under separate
 * `transition-` domains. Only digests are persisted: never a retry id, raw proof or verified credential.
 */
internal class TransitionDigests(
    private val digests: WriteAdmissionDigests,
    private val random: SecureRandom = SecureRandom(),
) {
    /** The command identity: caller, client, subject, actor and initiating session plus the retry id. */
    fun commandId(
        command: TransitionCommand,
        context: VerifiedTransitionContext,
    ): Digest32 =
        digests.namespacedDigest(
            COMMAND_ID_DOMAIN,
            listOf(
                context.callerKind.wire,
                context.callerId,
                context.clientId,
                context.subjectId,
                context.actorId,
                context.sid?.toString(),
                command.retryId,
            ),
        )

    /**
     * Pins the action, source and target scope, expected revision, target, the closed authority, the sorted affected
     * fence keys and the pins.
     */
    fun commandDigest(
        commandId: Digest32,
        command: TransitionCommand,
        context: VerifiedTransitionContext,
        sortedFenceKeys: List<Digest32>,
    ): Digest32 {
        val authority = (command.closure as? ClosureScope.Authority)?.closed()
        val fields =
            mutableListOf<String?>(
                commandId.hex(),
                command.action.wire,
                context.namespace,
                context.scope.wire,
                context.tenantId,
                context.workspaceId,
                context.activeTargetRef,
                command.targetRef,
                command.expectedRevision.toString(),
                authority?.namespace,
                authority?.kind?.wire,
                authority?.id,
                sortedFenceKeys.size.toString(),
            )
        sortedFenceKeys.mapTo(fields) { it.hex() }
        val reductionBindings = sortedReductionBindings(command.closure)
        fields += reductionBindings.size.toString()
        reductionBindings.forEach { binding ->
            fields += binding.grantId
            fields += binding.operationId
            fields += binding.resourceId
            fields += binding.revision.toString()
            fields += binding.scope?.wire
            fields += binding.tenantId
            fields += binding.workspaceId
        }
        fields += digests.canonicalFields(canonicalPins(command.pins))
        return digests.namespacedDigest(COMMAND_DIGEST_DOMAIN, fields)
    }

    private fun sortedReductionBindings(closure: ClosureScope): List<ReductionBinding> =
        (closure as? ClosureScope.Reduction)
            ?.bindings
            ?.sortedWith(
                compareBy<ReductionBinding>(
                    { it.grantId },
                    { it.operationId },
                    { it.resourceId },
                    { it.revision },
                    { it.scope?.wire.orEmpty() },
                    { it.tenantId.orEmpty() },
                    { it.workspaceId.orEmpty() },
                ),
            ).orEmpty()

    /** A keyed digest of the verified credential the transition was initiated with. */
    fun originalProofDigest(verifiedProofDigest: Digest32): Digest32 =
        digests.namespacedDigest(ORIGINAL_PROOF_DOMAIN, listOf(verifiedProofDigest.hex()))

    /** Binds a continuation to its transition, purpose, namespace, presenter identity and original proof. */
    fun proofDigest(
        kind: TransitionProofKind,
        transitionId: UUID,
        namespace: String,
        presenter: ProofPresenter,
        secret: String,
    ): Digest32 =
        digests.namespacedDigest(
            PROOF_DOMAIN,
            listOf(
                kind.wire,
                kind.purpose,
                transitionId.toString(),
                namespace,
                presenter.clientId,
                presenter.callerId,
                presenter.subjectId,
                presenter.actorId,
                presenter.sid?.toString(),
                originalProofDigest(presenter.originalProofDigest).hex(),
                secret,
            ),
        )

    /** 256 random bits, URL-safe; returned once and never stored. */
    fun newSecret(): String {
        val bytes = ByteArray(SECRET_BYTES)
        random.nextBytes(bytes)
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /** The transaction advisory lock key serializing one transition command. */
    fun advisoryKey(commandId: Digest32): Int = ByteBuffer.wrap(commandId.bytes()).int

    private fun canonicalPins(pins: TransitionPins): CanonicalValue.Obj =
        CanonicalValue.Obj(
            mapOf(
                "source_id" to CanonicalValue.Text(pins.sourceId),
                "source_revision" to CanonicalValue.Integer(pins.sourceRevision),
                "target_id" to text(pins.targetId),
                "target_revision" to (pins.targetRevision?.let(CanonicalValue::Integer) ?: CanonicalValue.Null),
                "grant_pins" to texts(pins.grantPins),
                "policy_pins" to texts(pins.policyPins),
                "operation_pins" to texts(pins.operationPins),
                "delegation_id" to text(pins.delegationId),
                "approval_id" to text(pins.approvalId),
                "expires_at" to (pins.expiresAt?.let(CanonicalValue::Timestamp) ?: CanonicalValue.Null),
            ),
        )

    private fun text(value: String?): CanonicalValue = value?.let(CanonicalValue::Text) ?: CanonicalValue.Null

    private fun texts(values: List<String>): CanonicalValue = CanonicalValue.Array(values.sorted().map(CanonicalValue::Text))

    companion object {
        const val SECRET_BYTES = 32
        private const val COMMAND_ID_DOMAIN = "transition-command-id-v1"
        private const val COMMAND_DIGEST_DOMAIN = "transition-command-digest-v1"
        private const val ORIGINAL_PROOF_DOMAIN = "transition-original-proof-v1"
        private const val PROOF_DOMAIN = "transition-proof-v1"

        /** Constant-time comparison of two digests. */
        fun same(
            a: Digest32,
            b: Digest32,
        ): Boolean = MessageDigest.isEqual(a.bytes(), b.bytes())
    }
}
