package co.datapipelines.application.business

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.BusinessAdministration
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessDefinitions
import co.datapipelines.authorization.BusinessDirectory
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessGrantStore
import co.datapipelines.authorization.TransitionService
import org.springframework.transaction.PlatformTransactionManager

/** What a Business metadata runtime is assembled from; everything a later lane owns defaults to its refusing form. */
class BusinessMetadataSpec(
    val repositories: BusinessRepositories,
    /** Must be the transaction manager of the write admission store and the transition service. */
    val metadataTransactionManager: PlatformTransactionManager,
    val domainOccupancy: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED,
    val controlledAuthority: BusinessControlledAuthority = BusinessControlledAuthority.FAIL_CLOSED,
    val assignments: BusinessAssignmentResolver = BusinessAssignmentResolver.FAIL_CLOSED,
    /**
     * Builds the transition service around the Business adapters, with the live authority inside its admission store;
     * null leaves every command that ends an authority refused as impaired.
     */
    val transitions: ((BusinessTransitionAdapters) -> TransitionService)? = null,
    /** Optional admission store supplier for post-settlement fence reactivation (#1325, #1293). */
    val writeAdmissionStore: (() -> WriteAdmissionStore?)? = null,
    val writeAdmissionDigests: WriteAdmissionDigests? = null,
)

/**
 * The one façade over the Business metadata ports (#1292). `modules/web` declares it by application and auth types only;
 * later lanes take the ports from its accessors inside `modules/application`. The inactive form has no port at all.
 */
class BusinessMetadataRuntime private constructor(
    private val ports: Ports?,
) {
    private class Ports(
        val directory: BusinessDirectory,
        val grants: BusinessGrantStore,
        val definitions: BusinessDefinitions,
        val administration: BusinessAdministration,
        val transitionAdapters: BusinessTransitionAdapters,
    )

    val isActive: Boolean get() = ports != null

    val directory: BusinessDirectory get() = active().directory

    val grants: BusinessGrantStore get() = active().grants

    val definitions: BusinessDefinitions get() = active().definitions

    val administration: BusinessAdministration get() = active().administration

    /** For the assembly of a write admission store over these same rows. */
    val transitionAdapters: BusinessTransitionAdapters get() = active().transitionAdapters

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
        ): BusinessMetadataRuntime = create(BusinessMetadataSpec(repositories, metadataTransactionManager))

        fun create(spec: BusinessMetadataSpec): BusinessMetadataRuntime {
            val repos = spec.repositories
            val transactions = BusinessTransactions(spec.metadataTransactionManager)
            val audit = BusinessAuditTrail(repos.installation, transactions)
            val core = BusinessAdminCore(repos, spec.domainOccupancy, spec.controlledAuthority)
            val join = BusinessReductionJoin(core, audit, repos.installation)
            val grants = JdbcBusinessGrantStore(repos.grants, spec.controlledAuthority)
            val adapters =
                BusinessTransitionAdapters(
                    liveAuthority = BusinessLiveWriteAuthority(repos, grants, spec.assignments, join),
                    targetResolver = BusinessTransitionTargetResolver(repos, join),
                    eligibility = BusinessTransitionEligibility(repos),
                    applier = BusinessTransitionApplier(repos),
                )
            val reductions = BusinessReductions(repos, core, join, transactions, spec.transitions?.invoke(adapters))
            return BusinessMetadataRuntime(
                Ports(
                    directory = JdbcBusinessDirectory(repos.identity),
                    grants = grants,
                    definitions = JdbcBusinessDefinitions(repos, transactions),
                    administration =
                        BusinessAdminExecutor(
                            core = core,
                            reductions = reductions,
                            audit = audit,
                            transactions = transactions,
                            writeAdmissionStoreProvider = spec.writeAdmissionStore,
                            writeAdmissionDigests = spec.writeAdmissionDigests,
                        ),
                    transitionAdapters = adapters,
                ),
            )
        }
    }
}
