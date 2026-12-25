package co.datapipelines.pages

/** The channel a request arrived on. */
enum class PagesChannel {
    UI,
    REST,
    MCP,
    SITE,
    PREVIEW,
    PROMOTION,
}

/** The operation a policy or selection check serves. [PREPARE] is private preparation, which grants nothing. */
enum class AuthorityOperation {
    PREPARE,
    ACTIVATE,
    SWITCH,
    EXPOSE,
    PREVIEW,
    VISITOR_READ,
}

/**
 * The in-process observation that a required reader failed. Only an in-process caller can construct one and put
 * it on a port input; HTTP, tool, design and transfer inputs have no field that maps to it. It can only produce a
 * refusal: a stock port answers 503 with it, and P9's ports ignore it and consult the real reader.
 */
class RequiredReaderUnavailable(
    val reader: String,
) {
    override fun toString(): String = "RequiredReaderUnavailable($reader)"
}

/**
 * A policy check: verified [scope], [operation], [channel] and [purpose], the immutable [resource] version and the
 * [policyPins]. Local site approval is a separate check. [observation] is the optional in-process report above.
 */
data class PolicyRequest(
    val workspaceId: String,
    val scope: String,
    val operation: AuthorityOperation,
    val channel: PagesChannel,
    val purpose: ReadPurpose,
    val resource: DesignPin,
    val policyPins: List<DesignPin>,
    val observation: RequiredReaderUnavailable? = null,
)

/** The policy answer; each refusal is distinct. */
sealed interface PolicyDecision {
    /** The policy admits the operation. */
    data object Approved : PolicyDecision

    /** No current policy resolves the logical [requirement]. Grants nothing. */
    data class Unresolved(
        val requirement: String,
    ) : PolicyDecision

    /** A required provider is out (503 page.unavailable). */
    data object ProviderUnavailable : PolicyDecision
}

/** Decides policy for exposure, activation, preview and visitor reads. P9 supplies the real implementation. */
fun interface PolicyPort {
    fun check(request: PolicyRequest): PolicyDecision
}

/** Whether a selection is a private preparation or a direct change of the protected graph. */
enum class SelectionMode {
    PREPARE,
    DIRECT,
}

/**
 * A selection classification, made before any write: the [candidate], the resulting graph, retained or resumable
 * selections, prepared grants and observed revisions.
 */
data class SelectionRequest(
    val workspaceId: String,
    val mode: SelectionMode,
    val channel: PagesChannel,
    val candidate: DesignPin,
    val resultingGraph: List<DesignPin>,
    val retainedSelections: List<DesignPin>,
    val preparedGrants: List<String>,
    val observedRevisions: Map<String, Long>,
    val observation: RequiredReaderUnavailable? = null,
)

/** The impact a direct selection would have on the protected graph. */
enum class SelectionImpact {
    PROTECTED,
    UNCERTAIN,
}

/** The selection answer. */
sealed interface SelectionDecision {
    /** The selection may proceed. */
    data object Allowed : SelectionDecision

    /** Private preparation found an unresolved logical [requirement]. */
    data class UnresolvedRequirement(
        val requirement: String,
    ) : SelectionDecision

    /** A direct protected or uncertain selection, refused before any write. */
    data class ActivationConflict(
        val impact: SelectionImpact,
    ) : SelectionDecision {
        val status: Int get() = PagesErrorCodes.CONFLICT
        val code: String get() = ACTIVATION_CONFLICT
    }

    /** A required provider is out (503 page.unavailable). */
    data object ProviderUnavailable : SelectionDecision

    companion object {
        /** The code of a refused direct selection. */
        const val ACTIVATION_CONFLICT: String = "pipeline.promotion.activation_conflict"
    }
}

/** Classifies selections against the protected graph. P9 supplies the real implementation. */
fun interface ProtectedSelectionPort {
    fun classify(request: SelectionRequest): SelectionDecision
}

/**
 * The stock policy port of P1–P8: no policy provider exists, so nothing resolves and nothing is granted. With a
 * [RequiredReaderUnavailable] observation it reports the outage.
 */
class RefusingPolicyPort : PolicyPort {
    override fun check(request: PolicyRequest): PolicyDecision =
        if (request.observation != null) PolicyDecision.ProviderUnavailable else PolicyDecision.Unresolved(NO_POLICY)

    companion object {
        /** The logical requirement no stock policy resolves. */
        const val NO_POLICY: String = "pages.policy.provider"
    }
}

/**
 * The stock selection port of P1–P8: without the future protected-graph provider a direct change has uncertain
 * impact (409), and a preparation has an unresolved requirement. With an observation it reports the outage (503).
 */
class RefusingProtectedSelectionPort : ProtectedSelectionPort {
    override fun classify(request: SelectionRequest): SelectionDecision =
        when {
            request.observation != null -> SelectionDecision.ProviderUnavailable
            request.mode == SelectionMode.DIRECT -> SelectionDecision.ActivationConflict(SelectionImpact.UNCERTAIN)
            else -> SelectionDecision.UnresolvedRequirement(NO_PROVIDER)
        }

    companion object {
        /** The logical requirement no stock selection provider resolves. */
        const val NO_PROVIDER: String = "pages.selection.provider"
    }
}
