package co.datapipelines.integration

import co.datapipelines.application.business.BusinessAssignmentEvidenceObservation
import co.datapipelines.application.business.BusinessAssignmentEvidenceProvider
import co.datapipelines.application.business.BusinessAssignmentRecoveryActivation
import co.datapipelines.application.business.BusinessAssignmentRecoveryScope
import co.datapipelines.application.business.BusinessAssignmentScopeAdmission
import co.datapipelines.application.business.BusinessAssignmentScopeObservation
import co.datapipelines.application.business.BusinessAssignmentScopeObserver
import co.datapipelines.auth.business.BusinessAssignmentHeldPair
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ValidityInterval
import io.kotest.matchers.shouldBe
import org.springframework.transaction.support.TransactionTemplate
import java.io.IOException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Admits every asked scope under one activation. Until it has one, the history is continuous. */
internal class ActivatedScopes(
    harness: BusinessMetadataContractHarness,
) : BusinessAssignmentScopeObserver {
    private val grants = BusinessGrantRepository(harness.migrator)

    @Volatile
    var activation: BusinessAssignmentRecoveryActivation? = null

    override fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation {
        val pinned = activation
        val answer =
            pinned?.let { BusinessAssignmentScopeAdmission.Reconciled(scope, it, emptySet(), survivors(scope)) }
                ?: BusinessAssignmentScopeAdmission.Continuous
        return object : BusinessAssignmentScopeObservation {
            override val admission = answer

            override fun isCurrent() = activation === pinned

            override fun close() = Unit
        }
    }

    private fun survivors(scope: BusinessAssignmentRecoveryScope) =
        if (scope.interval == null) {
            grants
                .heldTenantAssignments(BusinessAssignmentHeldPair(scope.principalId, scope.tenantId))
                .filter { it.status == "ACTIVE" }
                .map { it.restorePin() }
                .toSet()
        } else {
            emptySet()
        }
}

/** How an installed provider answers one attempt. */
enum class ProviderFault {
    NONE,
    OBSERVER_UNKNOWN,
    OBSERVER_THROWS,
    OBSERVER_UNREACHABLE,
    OBSERVER_ADMISSION_THROWS,
    OBSERVER_SUPERSEDED,
    OBSERVER_CURRENCY_THROWS,
    EVIDENCE_ABSENT,
    EVIDENCE_THROWS,
    EVIDENCE_UNREACHABLE,
    EVIDENCE_FACTS_THROW,
    EVIDENCE_CURRENCY_THROWS,
    CLOSE_THROWS,
}

/** [proof] behind the two provider interfaces, with one [fault] at a time. Counts the observations left open. */
internal class FaultyRecovery(
    private val proof: BusinessRestoreEvidence,
) : BusinessAssignmentScopeObserver,
    BusinessAssignmentEvidenceProvider {
    @Volatile
    var fault = ProviderFault.NONE

    val open = AtomicInteger()
    val scopeCalls = AtomicInteger()
    val evidenceCalls = AtomicInteger()

    override fun observe(scope: BusinessAssignmentRecoveryScope): BusinessAssignmentScopeObservation {
        scopeCalls.incrementAndGet()
        failOn(ProviderFault.OBSERVER_THROWS)
        if (fault == ProviderFault.OBSERVER_UNREACHABLE) throw IOException("Contract fixture fault: $fault")
        val answer = proof.observe(scope)
        open.incrementAndGet()
        return object : BusinessAssignmentScopeObservation {
            override val admission: BusinessAssignmentScopeAdmission
                get() {
                    failOn(ProviderFault.OBSERVER_ADMISSION_THROWS)
                    return if (fault == ProviderFault.OBSERVER_UNKNOWN) BusinessAssignmentScopeAdmission.Unknown else answer.admission
                }

            override fun isCurrent(): Boolean {
                failOn(ProviderFault.OBSERVER_CURRENCY_THROWS)
                return fault != ProviderFault.OBSERVER_SUPERSEDED && answer.isCurrent()
            }

            override fun close() = closed()
        }
    }

    override fun observe(
        scope: BusinessAssignmentRecoveryScope,
        deadline: Instant,
    ): BusinessAssignmentEvidenceObservation? {
        evidenceCalls.incrementAndGet()
        failOn(ProviderFault.EVIDENCE_THROWS)
        if (fault == ProviderFault.EVIDENCE_UNREACHABLE) throw IOException("Contract fixture fault: $fault")
        if (fault == ProviderFault.EVIDENCE_ABSENT) return null
        val answer = proof.observe(scope, deadline)
        open.incrementAndGet()
        return object : BusinessAssignmentEvidenceObservation {
            override val continuations
                get() = answer.continuations.also { failOn(ProviderFault.EVIDENCE_FACTS_THROW) }
            override val settlements
                get() = answer.settlements.also { failOn(ProviderFault.EVIDENCE_FACTS_THROW) }

            override fun isCurrent(): Boolean {
                failOn(ProviderFault.EVIDENCE_CURRENCY_THROWS)
                return answer.isCurrent()
            }

            override fun close() = closed()
        }
    }

    private fun closed() {
        open.decrementAndGet()
        failOn(ProviderFault.CLOSE_THROWS)
    }

    private fun failOn(expected: ProviderFault) {
        check(fault != expected) { "Contract fixture fault: $expected" }
    }
}

/** An activation of the marker [boundary] at the installation's present restore epoch. */
internal fun BusinessContractReplica.activationOf(
    boundary: UUID?,
    releaseRevision: Long = 1L,
): BusinessAssignmentRecoveryActivation =
    BusinessAssignmentRecoveryActivation(
        UUID.randomUUID(),
        UUID.randomUUID(),
        checkNotNull(repositories.installation.findInstallation()).restoreEpoch,
        boundary,
        releaseRevision,
        UUID.randomUUID(),
        "verified-end",
    )

/** Publishes [activation] for [pairs] the way the verifier does: in one primary transaction. */
internal fun BusinessContractReplica.stageActivation(
    activation: BusinessAssignmentRecoveryActivation,
    vararg pairs: BusinessAssignmentHeldPair,
) {
    val installation = checkNotNull(repositories.installation.findInstallation()).installationId
    TransactionTemplate(transactionManager).executeWithoutResult {
        runtime.assignmentHoldRecovery.stageActivation(installation, activation, pairs.toSet())
    }
}

/** Two adjacent grants of one new person, stored as the overlap an upgrade would have held. The first is still active. */
internal data class HeldFixture(
    val pair: BusinessAssignmentHeldPair,
    val first: UUID,
    val scope: BusinessScope,
) {
    fun revokeFirst() = BusinessAdminCommand.RevokeAssignment(first, scope, 2L, "resolve the overlap")
}

internal fun BusinessContractScenario.heldPair(
    harness: BusinessMetadataContractHarness,
    admin: UUID,
    scope: BusinessScope,
    roles: Pair<UUID, UUID>,
): HeldFixture {
    val person = human(admin)
    val tenant = checkNotNull(scope.tenantId)
    applied(membership(tenant, person), admin)
    val start = now()
    val boundary = start.plusSeconds(ADJACENT_SECONDS)
    val first = grant(person, roles.first, scope, validity = ValidityInterval(start, boundary))
    val second = grant(person, roles.second, scope, validity = ValidityInterval(boundary, null))
    applied(first, admin)
    applied(second, admin)
    harness.stageLegacyOverlap(first.assignmentId, second.assignmentId)
    holdMembersOf(person) shouldBe 4L
    return HeldFixture(BusinessAssignmentHeldPair(person, tenant), first.assignmentId, scope)
}

internal fun BusinessContractScenario.holdMembersOf(person: UUID): Long =
    checkNotNull(text("SELECT count(*)::text FROM business_auth.assignment_hold_members WHERE principal_id = ?", person)).toLong()

internal fun BusinessContractScenario.holdReleasesOf(person: UUID): Long =
    checkNotNull(
        text(
            """
            SELECT count(*)::text FROM business_auth.audit_events
             WHERE action = 'business.assignment_hold.released' AND subject_principal_id = ?
            """.trimIndent(),
            person,
        ),
    ).toLong()

private const val ADJACENT_SECONDS = 60L
