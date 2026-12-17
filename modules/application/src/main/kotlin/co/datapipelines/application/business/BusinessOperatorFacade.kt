package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupConfirmResult
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupIssueResult
import co.datapipelines.auth.business.BusinessSetupService

/**
 * Operator façade exposing ONLY `application`, `auth`, and JDK types (zero `authorization` imports)
 * so `modules/web` (`BusinessWebConfiguration` and `DpAdminMain`) can wire and run Business bootstrap,
 * recovery, and confirmation without adding a module dependency on `authorization` (#1292).
 */
class BusinessOperatorFacade(
    private val setupService: BusinessSetupService,
    private val installationRepo: BusinessInstallationRepository,
) {
    fun isEnabledAndInstalled(): Boolean = installationRepo.findInstallation()?.serviceState == "ENABLED"

    fun issueBootstrapProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult = setupService.issueBootstrapProof(request)

    fun issueRecoveryProof(request: BusinessSetupIssueRequest): BusinessSetupIssueResult = setupService.issueRecoveryProof(request)

    fun confirmProof(request: BusinessSetupConfirmRequest): BusinessSetupConfirmResult = setupService.confirmProof(request)
}
