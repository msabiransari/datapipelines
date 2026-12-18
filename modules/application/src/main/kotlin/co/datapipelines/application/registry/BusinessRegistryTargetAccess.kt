package co.datapipelines.application.registry

import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import java.util.UUID

/** Additional command authority checked under the installation lock before a receipt can be read. */
internal class BusinessRegistryTargetAccess(
    private val identity: BusinessIdentityRepository,
    private val registry: BusinessProviderRegistryRepository,
) {
    fun admissionSubject(
        ledger: BusinessRegistryLedger,
        principalId: UUID,
    ): RegistryCommandOutcome.Rejected? =
        if (identity.findPrincipal(principalId)?.kind == "service" &&
            !ledger.covers(BusinessScope.BUSINESS, BusinessSeedPins.SERVICES_MANAGE_CODE)
        ) {
            BusinessRegistryErrors.forbidden("services_manage_required")
        } else {
            null
        }

    fun admission(
        ledger: BusinessRegistryLedger,
        id: UUID,
    ): RegistryCommandOutcome.Rejected? {
        val row = registry.findClientAdmissionById(id) ?: return BusinessRegistryErrors.notFound(BusinessAdmissionPlans.ADMISSION_NOT_FOUND)
        return admissionSubject(ledger, row.principalId)
    }

    fun tenantBinding(
        ledger: BusinessRegistryLedger,
        id: UUID,
    ): RegistryCommandOutcome.Rejected? {
        val row = registry.findAdmissionScope(id)
        return if (row != null && ledger.covers(BusinessAdmissionPlans.scopeOf(row))) {
            null
        } else {
            BusinessRegistryErrors.notFound(BusinessAdmissionPlans.TENANT_BINDING_NOT_FOUND)
        }
    }
}
