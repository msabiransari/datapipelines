package co.datapipelines.authorization

import java.time.Instant
import java.util.UUID

/** The access transitions that close admissions before completing (§7 "Close", "Wait", "Complete", F02b). */
enum class TransitionAction(
    val wire: String,
    val proofKind: TransitionProofKind,
    val terminates: Boolean,
    val exchangesCredential: Boolean,
) {
    CONTEXT_SWITCH("context.select", TransitionProofKind.BROWSER, terminates = false, exchangesCredential = true),
    ACTING_START("acting.start", TransitionProofKind.BROWSER, terminates = false, exchangesCredential = true),
    ACTING_END("acting.end", TransitionProofKind.BROWSER, terminates = true, exchangesCredential = false),
    LOGOUT("session.logout", TransitionProofKind.BROWSER, terminates = true, exchangesCredential = false),
    GRANT_REMOVAL("grant.remove", TransitionProofKind.ADMIN, terminates = false, exchangesCredential = false),
    AUTHORITY_INVALIDATION("authority.invalidate", TransitionProofKind.ADMIN, terminates = false, exchangesCredential = false),
    ACCESS_REDUCTION("access.reduce", TransitionProofKind.ADMIN, terminates = false, exchangesCredential = false),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(TransitionAction::wire)

        fun fromWire(value: String): TransitionAction = requireNotNull(BY_WIRE[value]) { "Unsupported transition action: $value" }
    }
}

/** The two continuation types: a browser continuation and an administrator's launch receipt, never interchangeable. */
enum class TransitionProofKind(
    val wire: String,
    val purpose: String,
) {
    BROWSER("browser", "dp.transition.continuation"),
    ADMIN("admin", "dp.transition.launch"),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(TransitionProofKind::wire)

        fun fromWire(value: String): TransitionProofKind = requireNotNull(BY_WIRE[value]) { "Unsupported proof kind: $value" }
    }
}

/**
 * Persisted transition state (`write_transitions.state`). F01's [TransitionStage] exposes pending, completed and
 * terminated; a failed transition has no stage and answers as a typed context change.
 */
enum class TransitionLifecycle(
    val wire: String,
    val stage: TransitionStage?,
) {
    PENDING("pending", TransitionStage.PENDING),
    COMPLETED("completed", TransitionStage.COMPLETED),
    TERMINATED("terminated", TransitionStage.TERMINATED),
    FAILED("failed", null),
    ;

    companion object {
        private val BY_WIRE = entries.associateBy(TransitionLifecycle::wire)

        fun fromWire(value: String): TransitionLifecycle = requireNotNull(BY_WIRE[value]) { "Unsupported transition state: $value" }
    }
}

/** Which route group answers a transition's status (§4 "Register GET /transitions/{id}"). */
enum class TransitionAudience(
    val statusPrefix: String,
) {
    BUSINESS("/api/business/v1/transitions/"),
    SYSTEM("/api/system/v1/transitions/"),
    ;

    fun statusUrl(transitionId: UUID): String = statusPrefix + transitionId
}

/** The authority kinds an [ClosureScope.Authority] invalidates across every matching device. */
enum class AuthorityKind(
    val wire: String,
    val dimensions: List<FenceDimension>,
) {
    PRINCIPAL("principal", listOf(FenceDimension.PRINCIPAL, FenceDimension.ACTOR, FenceDimension.DELEGATION)),
    GRANT("grant", listOf(FenceDimension.GRANT)),
    CLIENT("client", listOf(FenceDimension.CLIENT)),
    BINDING("binding", listOf(FenceDimension.OPERATION_BINDING)),
}

/** The pinned definitions an access-reducing activation narrows. */
enum class BindingKind(
    val wire: String,
) {
    ROLE("role"),
    POLICY("policy"),
    OPERATION("operation"),
    SCOPE("scope"),
}

/** One exact affected pin of a reduction. */
data class ReductionBinding(
    val kind: BindingKind,
    val id: String,
    val revision: Long,
) {
    init {
        require(id.isNotBlank()) { "Reduction binding id must not be blank" }
        require(revision >= 1L) { "Reduction binding revision must be positive" }
    }

    /** The binding fence every admission under this pin links: one stable id, `<kind>:<id>`. */
    fun fenceTarget(namespace: String): FenceTarget = FenceTarget(namespace, FenceDimension.OPERATION_BINDING, listOf("${kind.wire}:$id"))
}

/**
 * What a transition closes. A session closes one device; an authority closes every device of that principal, grant,
 * client or binding, including the subject, caller, delegator and actor roles of a principal; a reduction closes the
 * exact affected pins. Unaffected sessions, tenants, principals and System access keep working.
 */
sealed interface ClosureScope {
    fun fenceTargets(namespace: String): Set<FenceTarget>

    data class Session(
        val sid: UUID,
    ) : ClosureScope {
        override fun fenceTargets(namespace: String): Set<FenceTarget> =
            setOf(FenceTarget(namespace, FenceDimension.SESSION, listOf(sid.toString())))
    }

    data class Authority(
        val namespace: String,
        val kind: AuthorityKind,
        val id: String,
    ) : ClosureScope {
        init {
            require(namespace.isNotBlank() && id.isNotBlank()) { "Authority scope requires namespace and id" }
        }

        override fun fenceTargets(namespace: String): Set<FenceTarget> =
            kind.dimensions.map { FenceTarget(this.namespace, it, listOf(id)) }.toSet()
    }

    data class Reduction(
        val bindings: Set<ReductionBinding>,
    ) : ClosureScope {
        init {
            require(bindings.isNotEmpty()) { "Reduction scope requires at least one binding" }
        }

        override fun fenceTargets(namespace: String): Set<FenceTarget> = bindings.map { it.fenceTarget(namespace) }.toSet()
    }
}

/** The immutable revalidation descriptor persisted as the closed v1 `target_pins_json` object. */
data class TransitionPins(
    val sourceId: String,
    val sourceRevision: Long,
    val targetId: String? = null,
    val targetRevision: Long? = null,
    val grantPins: List<String> = emptyList(),
    val policyPins: List<String> = emptyList(),
    val operationPins: List<String> = emptyList(),
    val delegationId: String? = null,
    val approvalId: String? = null,
    val expiresAt: Instant? = null,
) {
    init {
        require(sourceId.isNotBlank()) { "sourceId must not be blank" }
        require(sourceRevision >= 1L) { "sourceRevision must be positive" }
        require(targetRevision == null || targetRevision >= 1L) { "targetRevision must be positive" }
        require((grantPins + policyPins + operationPins).all { it.isNotBlank() }) { "Pins must not be blank" }
        require(listOfNotNull(targetId, delegationId, approvalId).all { it.isNotBlank() }) { "Pin ids must not be blank" }
    }
}

/** One transition command; [retryId] is the caller's stable retry identity. */
data class TransitionCommand(
    val action: TransitionAction,
    val retryId: String,
    val closure: ClosureScope,
    val expectedRevision: Long,
    val targetRef: String,
    val pins: TransitionPins,
) {
    init {
        require(retryId.isNotBlank() && retryId.length <= MAX_RETRY_ID_LENGTH) { "retryId must be 1..$MAX_RETRY_ID_LENGTH chars" }
        require(expectedRevision >= 1L) { "expectedRevision must be positive" }
        require(targetRef.isNotBlank() && targetRef.length <= MAX_TARGET_REF_LENGTH) { "targetRef must be 1..$MAX_TARGET_REF_LENGTH chars" }
        require(closureMatchesAction()) { "Closure scope does not match action ${action.wire}" }
    }

    private fun closureMatchesAction(): Boolean =
        when (action) {
            TransitionAction.CONTEXT_SWITCH, TransitionAction.ACTING_START, TransitionAction.ACTING_END, TransitionAction.LOGOUT -> {
                closure is ClosureScope.Session
            }

            TransitionAction.GRANT_REMOVAL -> {
                closure is ClosureScope.Authority && closure.kind == AuthorityKind.GRANT
            }

            TransitionAction.AUTHORITY_INVALIDATION -> {
                closure is ClosureScope.Authority
            }

            TransitionAction.ACCESS_REDUCTION -> {
                closure is ClosureScope.Reduction
            }
        }

    companion object {
        const val MAX_RETRY_ID_LENGTH = 256
        const val MAX_TARGET_REF_LENGTH = 512
    }
}

/**
 * The verified caller of a transition, produced by the authentication layer before any lookup. The active scope,
 * revision and target come from here, never from the request body.
 */
data class VerifiedTransitionContext(
    val audience: TransitionAudience,
    val callerKind: WriteCallerKind,
    val callerId: String,
    val clientId: String,
    val subjectId: String,
    val actorId: String?,
    val sid: UUID?,
    val namespace: String,
    val scope: WriteScopeKind,
    val tenantId: String?,
    val workspaceId: String?,
    val activeTargetRef: String,
    val activeRevision: Long,
    val verifiedProofDigest: Digest32,
) {
    init {
        require(callerId.isNotBlank() && clientId.isNotBlank() && subjectId.isNotBlank()) { "Identity fields must not be blank" }
        require(namespace.isNotBlank() && activeTargetRef.isNotBlank()) { "Namespace and active target must not be blank" }
        require(activeRevision >= 1L) { "activeRevision must be positive" }
        require(actorId == null || (actorId.isNotBlank() && actorId != subjectId)) { "Invalid actor" }
        require(callerMatchesSubject()) { "Caller does not match subject and actor" }
        require(scopeTargetsValid()) { "Invalid scope targets" }
    }

    private fun callerMatchesSubject(): Boolean =
        when (callerKind) {
            WriteCallerKind.HUMAN -> callerId == (actorId ?: subjectId)
            WriteCallerKind.DELEGATED -> callerId != subjectId && callerId != actorId
            else -> callerId == subjectId && actorId == null
        }

    private fun scopeTargetsValid(): Boolean =
        when (scope) {
            WriteScopeKind.TENANT -> !tenantId.isNullOrBlank() && workspaceId == null
            WriteScopeKind.WORKSPACE -> !workspaceId.isNullOrBlank() && tenantId == null
            WriteScopeKind.BUSINESS, WriteScopeKind.SYSTEM -> tenantId == null && workspaceId == null
        }
}

/** The identity presenting a continuation; it must match every value the proof's digest was bound to. */
data class ProofPresenter(
    val clientId: String,
    val callerId: String,
    val subjectId: String,
    val actorId: String?,
    val sid: UUID?,
    val originalProofDigest: Digest32,
)

/** A presented continuation or launch receipt. The secret never appears in [toString]. */
class TransitionProof(
    val kind: TransitionProofKind,
    secret: String,
    val presenter: ProofPresenter,
) {
    private val raw: String = secret

    fun secret(): String = raw

    override fun toString(): String = "TransitionProof(kind=${kind.wire}, secret=[redacted])"
}

/** A freshly issued proof, returned once at initiation. The secret never appears in [toString]. */
class IssuedTransitionProof(
    val kind: TransitionProofKind,
    secret: String,
    val expiresAt: Instant,
) {
    private val raw: String = secret

    fun secret(): String = raw

    override fun toString(): String = "IssuedTransitionProof(kind=${kind.wire}, expiresAt=$expiresAt, secret=[redacted])"
}

/** F01 error codes a transition may refuse with, and their HTTP status (§4 error conventions). */
enum class TransitionError(
    val code: String,
    val status: Int,
) {
    INVALID_INPUT("application.invalid_input", HTTP_BAD_REQUEST),
    INVALID_TOKEN("application.invalid_token", HTTP_UNAUTHORIZED),
    NOT_ALLOWED("application.not_allowed", HTTP_FORBIDDEN),
    NOT_FOUND("application.not_found", HTTP_NOT_FOUND),
    CONFLICT("application.conflict", HTTP_CONFLICT),
    CONTEXT_CHANGED("application.context_changed", HTTP_CONFLICT),
    UNAVAILABLE("application.unavailable", HTTP_SERVICE_UNAVAILABLE),
    ;

    private companion object {
        const val HTTP_BAD_REQUEST = 400
        const val HTTP_UNAUTHORIZED = 401
        const val HTTP_FORBIDDEN = 403
        const val HTTP_NOT_FOUND = 404
        const val HTTP_CONFLICT = 409
        const val HTTP_SERVICE_UNAVAILABLE = 503
    }
}

/** The single authorization #1239 consumes to issue fresh credentials after a completed switch or acting start. */
data class IssuanceGrant(
    val transitionId: UUID,
    val activeRevision: Long,
    val reference: UUID,
)

/** Typed transition outcome; [httpStatus] is the only HTTP mapping, applied by the route owner (#1294). */
sealed interface TransitionOutcome {
    val httpStatus: Int

    data class Pending(
        val transitionId: UUID,
        val expectedRevision: Long,
        val retryAfterSeconds: Int,
        val statusUrl: String,
        val proof: IssuedTransitionProof?,
    ) : TransitionOutcome {
        override val httpStatus: Int get() = HTTP_ACCEPTED
    }

    data class Completed(
        val transitionId: UUID,
        val activeRevision: Long,
        val proof: IssuedTransitionProof? = null,
        val issuance: IssuanceGrant? = null,
    ) : TransitionOutcome {
        val credentialExchange: Boolean get() = issuance != null
        override val httpStatus: Int get() = HTTP_OK
    }

    data class Unchanged(
        val activeRevision: Long,
    ) : TransitionOutcome {
        override val httpStatus: Int get() = HTTP_OK
    }

    data class Terminated(
        val transitionId: UUID,
    ) : TransitionOutcome {
        override val httpStatus: Int get() = HTTP_NO_CONTENT
    }

    data class Rejected(
        val error: TransitionError,
        val reason: String,
    ) : TransitionOutcome {
        override val httpStatus: Int get() = error.status
    }

    companion object {
        const val HTTP_OK = 200
        const val HTTP_ACCEPTED = 202
        const val HTTP_NO_CONTENT = 204
        const val RETRY_AFTER_SECONDS = 5
    }
}

/** The trusted transition service (§4, §7). It runs only inside DP; no route or token is issued by this contract. */
interface TransitionService {
    fun begin(
        command: TransitionCommand,
        verifiedContext: VerifiedTransitionContext,
    ): TransitionOutcome

    /** Returns only state and retry guidance; never mints credentials. */
    fun status(
        transitionId: UUID,
        proof: TransitionProof,
    ): TransitionOutcome

    /** The single browser completion exchange after a completed switch or acting start. */
    fun complete(
        transitionId: UUID,
        proof: TransitionProof,
    ): TransitionOutcome
}

/** The persisted transition as the revalidation and issuance ports see it. */
data class TransitionView(
    val transitionId: UUID,
    val action: TransitionAction,
    val namespace: String,
    val callerKind: WriteCallerKind,
    val callerId: String,
    val clientId: String,
    val subjectId: String,
    val actorId: String?,
    val sid: UUID?,
    val scope: WriteScopeKind,
    val tenantId: String?,
    val workspaceId: String?,
    val targetRef: String,
    val pins: TransitionPins,
    val expectedRevision: Long,
    val pendingRevision: Long,
    val createdAt: Instant,
)

/** Fresh domain eligibility evidence read just before finalization, outside the metadata transaction. */
sealed interface EligibilityEvidence {
    data class Observed(
        val observedAt: Instant,
        val eligible: Boolean,
        val reason: String,
    ) : EligibilityEvidence

    data class Unavailable(
        val reason: String,
    ) : EligibilityEvidence
}

/** The final in-transaction eligibility verdict. */
sealed interface EligibilityVerdict {
    data object Eligible : EligibilityVerdict

    data class Changed(
        val reason: String,
    ) : EligibilityVerdict

    data class Unavailable(
        val reason: String,
    ) : EligibilityVerdict
}

/**
 * Domain eligibility (#1300 owns the live hooks). [gather] reads bounded fresh evidence; [recheck] decides inside the
 * final metadata transaction against the locked epochs, the original caller, the acting pair, time and revisions.
 */
interface TransitionEligibility {
    fun gather(
        transition: TransitionView,
        deadline: Instant,
    ): EligibilityEvidence

    fun recheck(
        transition: TransitionView,
        evidence: EligibilityEvidence,
        lockedEpochs: Map<Digest32, Long>,
        now: Instant,
    ): EligibilityVerdict
}

/** What applying a transition's target did inside the final metadata transaction. */
sealed interface TargetApplyOutcome {
    /** The target is active; [reopen] lists the continuing fences, [provision] any new fence (an acting session's). */
    data class Applied(
        val reopen: Set<FenceTarget> = emptySet(),
        val provision: Set<FenceTarget> = emptySet(),
    ) : TargetApplyOutcome

    data class Changed(
        val reason: String,
    ) : TargetApplyOutcome

    data class Unavailable(
        val reason: String,
    ) : TargetApplyOutcome
}

/** Commits the new context (#1294) or graph (#1298) in the final metadata transaction; joins the caller's transaction. */
fun interface TransitionTargetApplier {
    fun apply(
        transition: TransitionView,
        lockedEpochs: Map<Digest32, Long>,
    ): TargetApplyOutcome
}

/** Authorizes the single credential issuance of a completed switch or acting start (#1239), in the exchange transaction. */
fun interface CredentialIssuance {
    fun authorize(transition: TransitionView): IssuanceGrant
}
