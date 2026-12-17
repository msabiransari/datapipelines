package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessDefinitions
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.StagedDefinitionVersion

/**
 * Portable Business definition release service (#1292): stages released immutable versions of
 * `business_auth.permission_versions`, `business_auth.standard_role_versions`, and
 * `business_auth.policy_versions`.
 *
 * Cross-environment transport for these three portable families is owned by P02; this service is
 * the single authored release entry point classified in `PromotionFamilyCompletenessTest`.
 */
class BusinessDefinitionService(
    private val definitions: BusinessDefinitions,
) {
    /** Releases one immutable portable Business permission, standard role, or policy version. */
    fun release(request: StageDefinitionRequest): BusinessDefinitionOutcome<StagedDefinitionVersion> {
        if (request.status != BusinessDefinitionStatus.RELEASED) {
            return BusinessDefinitionOutcome.Rejected(BusinessError.INVALID_INPUT, "release_requires_released_status")
        }
        return definitions.stage(request)
    }
}
