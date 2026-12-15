package co.datapipelines.authorization

/** Independently observed credential, session, context, grant and policy revisions. */
data class AuthorityRevisions(
    val session: Long?,
    val context: Long?,
    val grant: Long,
    val policy: Long,
)

/** Trusted selection at the resource boundary. Workspace and tenant are independent dimensions. */
data class AuthorityScope(
    val kind: String,
    val workspaceId: String? = null,
    val tenantId: String? = null,
)

/** Verified caller, represented subject, optional actor, and the subject's current actions. */
data class DecisionIdentity(
    val callerKind: String,
    val callerId: String?,
    val subjectId: String?,
    val actorId: String?,
    val subjectActions: Set<String>,
    val actorEligible: Boolean = false,
    val channel: String,
    val verified: Boolean,
)

/** Facts supplied by independent checks, including per-request eligibility and browser proof. */
data class DecisionEvidence(
    val credentialRevisions: AuthorityRevisions,
    val currentRevisions: AuthorityRevisions,
    val dependenciesAvailable: Boolean,
    val eligible: Boolean,
    val pageProof: String,
    val expiredResult: Boolean = false,
)

/** Exact authorization request from the operation registration and the verified caller context. */
data class DecisionRequest(
    val operation: VersionPin,
    val resource: ResourceContract,
    val action: String,
    val purpose: String,
    val scope: AuthorityScope,
    val identity: DecisionIdentity,
    val evidence: DecisionEvidence,
)

/** An explicit allow or a safe denial in the fixture decision contract. */
sealed interface DecisionOutcome {
    data object Allowed : DecisionOutcome

    data class Denied(
        val status: Int,
        val code: String,
    ) : DecisionOutcome
}

/** Pure decision checks. Issuance, trusted authority reads, and dispatch are owned by later lanes. */
object DecisionContract {
    /** Applies only to an exact operation registration and independently checked facts. */
    fun decide(
        operation: OperationContract,
        request: DecisionRequest,
    ): DecisionOutcome = authenticationRefusal(operation, request) ?: authorityRefusal(operation, request) ?: DecisionOutcome.Allowed

    private fun authenticationRefusal(
        operation: OperationContract,
        request: DecisionRequest,
    ): DecisionOutcome.Denied? =
        when {
            !request.identity.verified || !identityMatchesKind(request.identity) ||
                operation.resource.audience != request.resource.audience -> {
                DecisionOutcome.Denied(status = 401, code = "application.invalid_token")
            }

            !request.evidence.dependenciesAvailable -> {
                DecisionOutcome.Denied(status = 503, code = "application.unavailable")
            }

            needsPageProof(operation, request.identity) && request.evidence.pageProof == "missing" -> {
                DecisionOutcome.Denied(status = 400, code = "application.invalid_input")
            }

            request.evidence.credentialRevisions != request.evidence.currentRevisions ||
                (needsPageProof(operation, request.identity) && request.evidence.pageProof != "current") -> {
                DecisionOutcome.Denied(status = 409, code = "application.context_changed")
            }

            else -> {
                null
            }
        }

    private fun identityMatchesKind(caller: DecisionIdentity): Boolean =
        when (caller.callerKind) {
            "anonymous" -> caller.callerId == null && caller.subjectId == null
            "delegated" -> caller.callerId != null && caller.subjectId != null && caller.callerId != caller.subjectId
            "human" -> caller.callerId != null && (caller.callerId == caller.subjectId || caller.callerId == caller.actorId)
            else -> caller.callerId != null && caller.callerId == caller.subjectId
        }

    private fun needsPageProof(
        operation: OperationContract,
        caller: DecisionIdentity,
    ): Boolean =
        caller.channel == "screen" && caller.callerKind == "human" &&
            (operation.policy.kind == "business" || operation.purpose.preRole in protectedSessionFlows)

    private fun authorityRefusal(
        operation: OperationContract,
        request: DecisionRequest,
    ): DecisionOutcome.Denied? =
        when {
            !matchesRegistration(operation, request) || !permittedCaller(operation, request.identity) || !request.evidence.eligible -> {
                DecisionOutcome.Denied(status = 403, code = "application.not_allowed")
            }

            request.evidence.expiredResult -> {
                DecisionOutcome.Denied(status = 410, code = "result.expired")
            }

            else -> {
                null
            }
        }

    private fun matchesRegistration(
        operation: OperationContract,
        request: DecisionRequest,
    ): Boolean =
        operation.pin == request.operation && operation.resource == request.resource && operation.policy.action == request.action &&
            operation.purpose.name == request.purpose && scopeMatches(operation.policy, request.scope)

    private fun scopeMatches(
        policy: PolicyContract,
        scope: AuthorityScope,
    ): Boolean =
        policy.scope == scope.kind && policy.workspaceId == scope.workspaceId &&
            if (scope.kind == "tenant") !scope.tenantId.isNullOrBlank() else scope.tenantId == null

    private fun permittedCaller(
        operation: OperationContract,
        caller: DecisionIdentity,
    ): Boolean =
        caller.callerKind in operation.policy.callerKinds && caller.channel in operation.policy.channels &&
            actorAllowed(caller) && callerHasAction(operation, caller)

    private fun actorAllowed(caller: DecisionIdentity): Boolean =
        caller.actorId == null ||
            (caller.callerKind in delegatedHumanKinds && caller.actorId != caller.subjectId && caller.actorEligible)

    private fun callerHasAction(
        operation: OperationContract,
        caller: DecisionIdentity,
    ): Boolean =
        when {
            operation.policy.action == "principal.impersonate" -> {
                caller.callerKind == "human" && caller.channel == "screen" &&
                    caller.actorId == null && operation.policy.action in caller.subjectActions
            }

            operation.policy.kind == "setup" || operation.policy.kind == "internal" -> {
                true
            }

            else -> {
                operation.policy.action in caller.subjectActions
            }
        }

    private val delegatedHumanKinds = setOf("human", "delegated")
    private val protectedSessionFlows = setOf("choice", "enrollment", "link", "logout")
}

/** A versioned entry point may constrain the underlying access requirement further. */
fun preservesUnderlyingPolicy(
    entry: OperationContract,
    underlying: OperationContract,
): Boolean =
    entry.policy.action == underlying.policy.action && entry.policy.kind == underlying.policy.kind &&
        entry.policy.pin == underlying.policy.pin &&
        entry.policy.scope == underlying.policy.scope && entry.policy.workspaceId == underlying.policy.workspaceId &&
        entry.access == underlying.access && underlying.policy.callerKinds.containsAll(entry.policy.callerKinds) &&
        underlying.policy.channels.containsAll(entry.policy.channels)
