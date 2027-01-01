package co.datapipelines.application.oauth

import co.datapipelines.application.business.TENANT_ASSIGNMENT_CONFLICT
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.EligibilityCandidate
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.TenantAssignmentResult
import java.time.Instant
import java.util.UUID

/** What primary says about a person at one entry: what is live, and why the rest is not. */
internal class BusinessSurvey(
    val live: List<BusinessAuthority>,
    /** Something could not be read. With nothing live this is an outage and never an absence. */
    val unknown: String?,
    val conflict: Boolean,
    val absent: String?,
) {
    val pins: Set<BusinessAuthorityPins> get() = live.map { it.pins }.toSet()
}

/** One authority an eligibility check admitted, and until when. */
internal class EligibleAuthority(
    val authority: BusinessAuthority,
    val until: Instant,
)

/** The candidates that were asked about and what the check said, to be confirmed inside the transaction that relies on it. */
internal class BusinessChoice(
    val asked: Set<BusinessAuthorityPins>,
    val until: Map<UUID, Instant>,
)

/** The confirmed choices of a person. Exactly one selects itself, several are left to the person, none is [absent]. */
internal class ConfirmedChoices(
    val eligible: List<EligibleAuthority>,
    val absent: String?,
)

/**
 * Finds what a signed-in person may act as (#1239 §A.2, step 3). The entry's fixed tenant applies before anything is
 * counted. Then the pair of person and tenant is asked for a hold or an overlap, before any time, role or client rule, and
 * the survivors go through the grant store, the client registry and the tenant removals. The eligibility hook runs between
 * two short transactions, so the second one reads everything again and accepts the answer only for the same candidates.
 */
internal class BusinessSelections(
    private val parts: BusinessOauthParts,
) {
    private class Asked(
        val person: BusinessPerson,
        val survey: BusinessSurvey,
        val now: Instant,
        val checks: EligibilityChecks,
    )

    /**
     * Asks for a person whose facts [person] reads, about every candidate or about [only] one assignment. It holds no lock
     * and no transaction while the hook answers.
     */
    fun choose(
        only: UUID? = null,
        person: (BusinessOperation) -> BusinessPerson,
    ): Step<BusinessChoice> =
        parts
            .gated { operation ->
                val found = person(operation)
                Asked(found, survey(operation, found, only), parts.grants.primaryNow(), operation.active.eligibility)
            }.then(::evaluate)

    private fun evaluate(asked: Asked): Step<BusinessChoice> {
        if (asked.survey.live.isEmpty()) {
            return asked.survey.unknown?.let { Step.Unavailable(it) } ?: Step.Done(BusinessChoice(emptySet(), emptyMap()))
        }
        return when (val verdict = asked.checks.ask(request(asked))) {
            is EligibilityVerdict.Unknown -> Step.Unavailable(verdict.reason)
            is EligibilityVerdict.Eligible -> Step.Done(BusinessChoice(asked.survey.pins, verdict.until))
        }
    }

    private fun request(asked: Asked) =
        EligibilityRequestV1(
            decisionId = UUID.randomUUID(),
            callerPrincipalId = asked.person.principalId,
            subjectPrincipalId = asked.person.principalId,
            actorPrincipalId = null,
            clientId = asked.person.entry.pins.clientId,
            audience = asked.person.entry.audience,
            binding = asked.person.binding,
            candidates = asked.survey.live.map { EligibilityCandidate(it.pins.assignmentId, it.scope) },
            primaryTime = asked.now,
        )

    /** The choices as they stand in this transaction. Candidates that moved since they were asked about are asked again. */
    fun confirm(
        operation: BusinessOperation,
        person: BusinessPerson,
        choice: BusinessChoice,
        denied: OauthError,
        only: UUID? = null,
    ): ConfirmedChoices {
        val survey = survey(operation, person, only)
        if (survey.pins != choice.asked) unavailable("candidates_moved")
        val now = parts.grants.primaryNow()
        val eligible =
            survey.live.mapNotNull { authority ->
                choice.until[authority.pins.assignmentId]?.takeIf { it.isAfter(now) }?.let { EligibleAuthority(authority, it) }
            }
        if (eligible.isNotEmpty()) return ConfirmedChoices(eligible, null)
        if (survey.unknown != null) unavailable(survey.unknown)
        if (survey.conflict) refuse(denied, TENANT_ASSIGNMENT_CONFLICT)
        return ConfirmedChoices(eligible, if (survey.live.isEmpty()) survey.absent ?: "no_assignment" else "not_eligible")
    }

    private fun survey(
        operation: BusinessOperation,
        person: BusinessPerson,
        only: UUID?,
    ): BusinessSurvey {
        val fixed = person.entry.fixedTenantId
        val named = parts.credentials.namedTenants(person.principalId, BusinessAuthorityReader.MAX_CANDIDATES + 1)
        if (named.size > BusinessAuthorityReader.MAX_CANDIDATES) return BusinessSurvey(emptyList(), "too_many_candidates", false, null)
        val refused =
            named
                .filter { fixed == null || it == fixed }
                .associateWith { parts.signIn.tenantAssignments.current(person.principalId, it) }
                .mapNotNull { (tenant, result) -> (result as? TenantAssignmentResult.Rejected)?.let { tenant to it } }
                .toMap()
        val answers =
            parts.authorities
                .readAll(person.holder, operation.active.tenantAccess, only) { scope ->
                    (fixed == null || scope.tenantId == fixed) && scope.tenantId !in refused.keys
                }
        val impaired = refused.values.firstOrNull { it.error == BusinessError.IMPAIRED }?.reason
        return BusinessSurvey(
            live = answers.filterIsInstance<BusinessAuthorityAnswer.Live>().map { it.authority },
            unknown = impaired ?: answers.filterIsInstance<BusinessAuthorityAnswer.Unknown>().firstOrNull()?.reason,
            conflict = refused.values.any { it.reason == TENANT_ASSIGNMENT_CONFLICT } || answers.conflicted(),
            absent = refused.values.firstOrNull()?.reason ?: answers.filterIsInstance<BusinessAuthorityAnswer.None>().firstOrNull()?.reason,
        )
    }

    private fun List<BusinessAuthorityAnswer>.conflicted() =
        any { it is BusinessAuthorityAnswer.None && it.reason == TENANT_ASSIGNMENT_CONFLICT }
}
