package co.datapipelines.application.business

import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessIdentityAttemptVerifier
import co.datapipelines.authorization.BusinessAdministration
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessDefinitions
import co.datapipelines.authorization.BusinessDirectory
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.BusinessTenantAssignmentReader
import co.datapipelines.authorization.TransitionService
import org.springframework.transaction.PlatformTransactionManager

/** What a Business metadata runtime is assembled from; everything a later lane owns defaults to its refusing form. */
class BusinessMetadataSpec(
    val repositories: BusinessRepositories,
    /** Must be the transaction manager of the write admission store and the transition service. */
    val metadataTransactionManager: PlatformTransactionManager,
    /** Locks and reopens the fences a restore touches; take it from the one `AuthorityTransitionRuntime` (#1293 R2-D3). */
    val fences: AuthorityFenceGate,
    val domainOccupancy: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED,
    val controlledAuthority: BusinessControlledAuthority = BusinessControlledAuthority.FAIL_CLOSED,
    val assignments: BusinessAssignmentResolver = BusinessAssignmentResolver.FAIL_CLOSED,
    /**
     * Builds the transition service around the Business adapters, with the live authority inside its admission store;
     * null leaves every command that ends an authority refused as impaired.
     */
    val transitions: ((BusinessTransitionAdapters) -> TransitionService)? = null,
    val sharedLoginDirectory: SharedLoginDirectoryPort? = null,
    val providerRepository: AuthProviderRepository? = null,
    val attemptVerifier: BusinessIdentityAttemptVerifier = BusinessIdentityAttemptVerifier.FAIL_CLOSED,
    val receiptVerifier: BusinessDomainReceiptVerifier = BusinessDomainReceiptVerifier.FAIL_CLOSED,
    val assignmentScopeObserver: BusinessAssignmentScopeObserver? = null,
    val assignmentEvidenceProvider: BusinessAssignmentEvidenceProvider? = null,
) {
    companion object {
        /**
         * The production spec over the one authority façade: its fences, and its transition service when the façade is active.
         * `modules/web` calls this so it never names an authorization type (#1293 R2-D3).
         */
        fun over(
            repositories: BusinessRepositories,
            metadataTransactionManager: PlatformTransactionManager,
            authority: AuthorityTransitionRuntime,
            sharedLoginDirectory: SharedLoginDirectoryPort? = null,
            providerRepository: AuthProviderRepository? = null,
        ): BusinessMetadataSpec =
            BusinessMetadataSpec(
                repositories = repositories,
                metadataTransactionManager = metadataTransactionManager,
                fences = authority.fences,
                transitions = authority.takeIf { it.isActive }?.let { it::businessTransitions },
                sharedLoginDirectory = sharedLoginDirectory,
                providerRepository = providerRepository,
            )
    }
}

/**
 * The one façade over the Business metadata ports (#1292, #1337). `modules/web` declares it by application and auth types only;
 * later lanes take the ports from its accessors inside `modules/application`. The inactive form has no port at all.
 */
class BusinessMetadataRuntime private constructor(
    private val ports: Ports?,
) {
    private class Ports(
        val directory: BusinessDirectory,
        val grants: BusinessGrantStore,
        val tenantAssignments: BusinessTenantAssignmentReader,
        val definitions: BusinessDefinitions,
        val administration: BusinessAdministration,
        val transitionAdapters: BusinessTransitionAdapters,
        val registryAccess: BusinessRegistryAccess,
        val enrollment: BusinessIdentityEnrollmentService?,
        val holdRecovery: BusinessAssignmentHoldRecovery,
    )

    val isActive: Boolean get() = ports != null

    val directory: BusinessDirectory get() = active().directory

    val grants: BusinessGrantStore get() = active().grants

    val tenantAssignments: BusinessTenantAssignmentReader get() = active().tenantAssignments

    val definitions: BusinessDefinitions get() = active().definitions

    val administration: BusinessAdministration get() = active().administration

    /** For the assembly of a write admission store over these same rows. */
    val transitionAdapters: BusinessTransitionAdapters get() = active().transitionAdapters

    /** The primary-activation hook for the independent Business recovery provider. */
    val assignmentHoldRecovery: BusinessAssignmentHoldRecovery get() = active().holdRecovery

    /** The live caller, scope and approval checks the Business registry shares with these ports (#1293 R2-D7, R2-D8). */
    val registryAccess: BusinessRegistryAccess get() = active().registryAccess

    /** Internal #1254/#1300 Business identity enrollment writer (#1337 §A.2). */
    val enrollment: BusinessIdentityEnrollmentService
        get() = checkNotNull(active().enrollment) { "Shared login directory and provider repository are required for enrollment" }

    private fun active(): Ports = checkNotNull(ports) { "The Business metadata runtime is inactive" }

    companion object {
        fun inactive(): BusinessMetadataRuntime = BusinessMetadataRuntime(null)

        /**
         * The production form: domain occupancy, controlled authority, the selected assignment and the transition
         * service each belong to a later lane, so everything that needs one of them is refused.
         */
        fun create(
            repositories: BusinessRepositories,
            metadataTransactionManager: PlatformTransactionManager,
            fences: AuthorityFenceGate,
        ): BusinessMetadataRuntime = create(BusinessMetadataSpec(repositories, metadataTransactionManager, fences))

        fun create(spec: BusinessMetadataSpec): BusinessMetadataRuntime {
            val repos = spec.repositories
            val transactions = BusinessTransactions(spec.metadataTransactionManager)
            val audit = BusinessAuditTrail(repos.installation, transactions)
            val assignmentRecovery =
                BusinessAssignmentRecoveryConsumer(repos, spec.fences, spec.assignmentScopeObserver, spec.assignmentEvidenceProvider)
            val holdRecovery = BusinessAssignmentHoldRecovery(repos, assignmentRecovery)
            val core =
                BusinessAdminCore(
                    repos = repos,
                    domainOccupancy = spec.domainOccupancy,
                    controlledAuthority = spec.controlledAuthority,
                    sharedLoginDirectory = spec.sharedLoginDirectory,
                    providerRepository = spec.providerRepository,
                    receiptVerifier = spec.receiptVerifier,
                    assignmentRecovery = assignmentRecovery,
                    holdRecovery = holdRecovery,
                )
            val join = BusinessReductionJoin(core, audit, repos.installation)
            val grants = JdbcBusinessGrantStore(repos.grants, spec.controlledAuthority)
            val adapters =
                BusinessTransitionAdapters(
                    liveAuthority = BusinessLiveWriteAuthority(repos, grants, spec.assignments, join),
                    targetResolver = BusinessTransitionTargetResolver(repos, join),
                    eligibility = BusinessTransitionEligibility(repos),
                    applier = BusinessTransitionApplier(repos, holdRecovery),
                    holdRecovery = holdRecovery,
                )
            val reductions = BusinessReductions(repos, core, join, transactions, spec.transitions?.invoke(adapters))
            return BusinessMetadataRuntime(
                Ports(
                    directory = JdbcBusinessDirectory(repos.identity),
                    grants = grants,
                    tenantAssignments = JdbcBusinessTenantAssignmentReader(repos.grants),
                    definitions = JdbcBusinessDefinitions(repos, transactions),
                    administration =
                        BusinessAdminExecutor(
                            core = core,
                            reductions = reductions,
                            audit = audit,
                            transactions = transactions,
                            fences = spec.fences,
                            assignmentRecovery = assignmentRecovery,
                        ),
                    transitionAdapters = adapters,
                    registryAccess = BusinessRegistryAccess(repos, BusinessCallerAuthority(repos.grants, spec.controlledAuthority)),
                    enrollment = enrollment(spec),
                    holdRecovery = holdRecovery,
                ),
            )
        }

        private fun enrollment(spec: BusinessMetadataSpec): BusinessIdentityEnrollmentService? =
            if (spec.sharedLoginDirectory != null && spec.providerRepository != null) {
                BusinessIdentityEnrollmentService(
                    repos = spec.repositories,
                    providerRepository = spec.providerRepository,
                    sharedLoginDirectory = spec.sharedLoginDirectory,
                    attemptVerifier = spec.attemptVerifier,
                    receiptVerifier = spec.receiptVerifier,
                )
            } else {
                null
            }
    }
}
