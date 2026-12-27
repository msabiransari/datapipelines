package co.datapipelines.authorization

import java.time.Duration
import java.time.Instant
import java.util.UUID

/** One assignment an eligibility check is asked about, with the scope it is stored for. */
data class EligibilityCandidate(
    val assignmentId: UUID,
    val scope: BusinessScope,
)

/** The approved sign-in a human check is bound to: the exact provider binding and identity link, and nobody else's. */
data class EligibilityBinding(
    val providerId: UUID,
    val providerBindingId: UUID,
    val identityLinkId: UUID,
)

/**
 * The verified, immutable facts of one eligibility check (#1239 §A.3). [callerPrincipalId] is who asks, which is the actor
 * while acting and the subject otherwise. [primaryTime] is the primary's clock.
 */
data class EligibilityRequestV1(
    val decisionId: UUID,
    val callerPrincipalId: UUID,
    val subjectPrincipalId: UUID,
    val actorPrincipalId: UUID?,
    val clientId: UUID,
    val audience: String,
    val binding: EligibilityBinding,
    val candidates: List<EligibilityCandidate>,
    val primaryTime: Instant,
) {
    init {
        require(audience.isNotBlank()) { "A check names its audience" }
        require(actorPrincipalId != subjectPrincipalId) { "An actor is never the subject" }
        require(callerPrincipalId == (actorPrincipalId ?: subjectPrincipalId)) { "The caller is the actor or the subject" }
        require(candidates.map { it.assignmentId }.distinct().size == candidates.size) { "Every candidate is asked once" }
    }
}

/** One candidate that is eligible in the half-open interval from [validFrom] to [validUntil]. */
data class EligibleCandidate(
    val assignmentId: UUID,
    val scope: BusinessScope,
    val validFrom: Instant,
    val validUntil: Instant,
) {
    fun covers(instant: Instant): Boolean = !instant.isBefore(validFrom) && instant.isBefore(validUntil)
}

sealed interface EligibilityAnswerV1 {
    /** The eligible subset. A candidate it does not list is not eligible. */
    data class Answered(
        val eligible: List<EligibleCandidate>,
    ) : EligibilityAnswerV1

    data class Unavailable(
        val reason: String,
    ) : EligibilityAnswerV1
}

/**
 * The versioned eligibility question a deployment's domain answers about Business humans (#1239 §A.3, for #1254, #1294 and
 * #1300). It only narrows: it can never add a candidate, a permission or a grant. It is read-only, runs outside metadata
 * locks and within [TIMEOUT]; whoever asks intersects the answer with the live grants and checks it again before relying
 * on it. A late, malformed, out-of-scope or missing answer denies.
 */
fun interface EligibilityHook {
    fun v1(request: EligibilityRequestV1): EligibilityAnswerV1

    companion object {
        /** The private registered operation this check runs as. */
        const val OPERATION_ID = "eligibility.check"
        const val VERSION = 1
        const val PURPOSE = "eligibility"
        const val SCHEMA = "eligibility.check.v1"
        const val READ_ONLY = true
        val CHANNEL = WriteChannel.INTERNAL
        val TIMEOUT: Duration = Duration.ofSeconds(2)
        const val NOT_INSTALLED = "eligibility_not_installed"

        /** The default: nobody can say who is eligible, so nobody is. */
        val ABSENT = EligibilityHook { EligibilityAnswerV1.Unavailable(NOT_INSTALLED) }
    }
}

/** What the selected-tenant removals of #1254 say about one principal at one tenant. */
sealed interface TenantAccessVerdict {
    /** [revision] is the internal revision a locked decision compares. */
    data class Allowed(
        val revision: Long,
    ) : TenantAccessVerdict

    data class Denied(
        val reason: String,
    ) : TenantAccessVerdict

    data class Unavailable(
        val reason: String,
    ) : TenantAccessVerdict
}

/** #1254's primary read of a principal's removed tenants. #1239 only asks it; #1254 freezes and implements it. */
fun interface TenantAccessState {
    fun check(
        verifiedPrincipalId: UUID,
        tenantId: UUID,
    ): TenantAccessVerdict

    companion object {
        /** The default: a removal cannot be ruled out, so no tenant is granted. */
        val ABSENT = TenantAccessState { _, _ -> TenantAccessVerdict.Unavailable("tenant_access_not_installed") }
    }
}

/** What the acting rules of #1294 say about one actor, target and app. */
sealed interface ActingTargetVerdict {
    data object Allowed : ActingTargetVerdict

    data class Denied(
        val reason: String,
    ) : ActingTargetVerdict

    data class Unavailable(
        val reason: String,
    ) : ActingTargetVerdict
}

/** The exact acting pair a policy is asked about. */
data class ActingTargetRequest(
    val decisionId: UUID,
    val actorPrincipalId: UUID,
    val actorAssignmentId: UUID,
    val subjectPrincipalId: UUID,
    val assignmentId: UUID,
    val clientId: UUID,
    val scope: BusinessScope,
    val primaryTime: Instant,
)

/** Whether an actor may act for a target in one app (#1294). #1239 never creates an acting session and only asks. */
fun interface ActingTargetPolicy {
    fun check(request: ActingTargetRequest): ActingTargetVerdict

    companion object {
        /** The default: nobody may act; a missing policy never authorizes. */
        val ABSENT = ActingTargetPolicy { ActingTargetVerdict.Unavailable("acting_policy_not_installed") }
    }
}
