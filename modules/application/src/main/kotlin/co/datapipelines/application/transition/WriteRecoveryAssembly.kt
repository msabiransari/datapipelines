package co.datapipelines.application.transition

import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.PostgresWriterSettlement
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.business.BusinessAssignmentHoldRecovery
import co.datapipelines.application.oauth.BusinessDelegationPolicies
import co.datapipelines.application.oauth.BusinessHumanPolicies
import co.datapipelines.application.oauth.BusinessOauthActivation
import co.datapipelines.application.oauth.IssuerKeyApplierSide
import co.datapipelines.application.oauth.IssuerKeyAuthorityVerifier
import co.datapipelines.application.oauth.IssuerKeyCommandApplier
import co.datapipelines.application.oauth.IssuerKeyLimits
import co.datapipelines.application.oauth.IssuerKeySide
import co.datapipelines.application.oauth.IssuerSigningKeyLifecycle
import co.datapipelines.application.oauth.OauthGrantClosures
import co.datapipelines.application.oauth.SystemOauthActivation
import co.datapipelines.auth.AuditEventSink
import co.datapipelines.auth.business.BusinessAssignmentHoldWork
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.ClientSideAccess
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.OwnerEpochReader
import co.datapipelines.authorization.SideClearanceSource
import co.datapipelines.authorization.SystemClientAccess
import co.datapipelines.authorization.SystemDelegationConsents
import co.datapipelines.authorization.TenantAccessState
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.executor.BoundedJdbc
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.util.UUID
import javax.sql.DataSource

/**
 * The scheduler's façade (#1286 §A.2): application and JDK types only, so `modules/web` wires it without an
 * authorization type. Without a verified runtime adapter it is inactive and a tick does no database work, takes no
 * writer lease and activates nothing.
 */
class WriteRecoveryRuntime private constructor(
    private val sweep: WriteRecoverySweep?,
) : AutoCloseable {
    val isActive: Boolean get() = sweep != null

    val limits: WriteRecoveryLimits get() = sweep?.limits ?: WriteRecoveryLimits()

    fun tick(): WriteRecoveryTickReport = sweep?.runOnce() ?: WriteRecoveryTickReport.INACTIVE

    override fun close() {
        sweep?.close()
    }

    companion object {
        fun inactive(): WriteRecoveryRuntime = WriteRecoveryRuntime(null)

        internal fun active(sweep: WriteRecoverySweep): WriteRecoveryRuntime = WriteRecoveryRuntime(sweep)
    }
}

/** What a verified write-recovery runtime is assembled from. */
class WriteRecoverySpec(
    val runtimeFactory: WriteAdmissionRuntimeFactory,
    /** The proxied admission store; its transaction manager must be [metadataTransactionManager]. */
    val admissionStore: WriteAdmissionStore,
    val metadataTransactionManager: PlatformTransactionManager,
    val settlement: WriterSettlement,
    val eligibility: TransitionEligibility,
    /**
     * Authoritative pre-close target-scope resolver (#1286 D2; required with no permissive default).
     * `#1293` (`ProviderRegistry` / `ClientRegistry`) and `#1298` (`AccessActivation`) wire primary-JDBC
     * implementations verifying target ownership before and under fence locks.
     */
    val targetResolver: TransitionTargetResolver,
    val applier: TransitionTargetApplier,
    val issuance: CredentialIssuance,
    val holdListener: RestoreHoldListener? = null,
    val lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    val limits: WriteRecoveryLimits = WriteRecoveryLimits(),
    val clock: Clock = runtimeFactory.clock,
    /**
     * The worker's own metadata pool, isolated from request pools with a bounded checkout; defaults to the metadata one.
     * [eligibility] and [applier] keep using the metadata DataSource: inside a finalization it is the worker's connection.
     */
    val workerDataSource: DataSource? = null,
    /** Active Business registration, resolved after the shared authority runtime binds its Business adapters. */
    val businessHoldRecovery: () -> BusinessAssignmentHoldRecovery? = { null },
    /** The issuer-key lifecycle of this assembly, resolved after it exists; the tick applies its commands first. */
    val issuerKeys: () -> IssuerSigningKeyLifecycle? = { null },
)

/** What the issuer-key lifecycle of a running application is assembled from; one entry per installed side. */
class IssuerKeyLifecycleSpec(
    val deploymentId: UUID,
    val sides: List<Pair<IssuerKeySide, OauthRevocationRepository>>,
    val verifier: IssuerKeyAuthorityVerifier,
    val transactionManager: PlatformTransactionManager,
    val audit: AuditEventSink,
    val limits: IssuerKeyLimits = IssuerKeyLimits(),
)

/** The delivered parts System issuance waits for; none has a permissive default. */
class SystemOauthActivationSpec(
    val access: SystemClientAccess,
    val sideAccess: ClientSideAccess,
    val clearance: SideClearanceSource,
    val ownerEpochs: OwnerEpochReader,
    val consents: SystemDelegationConsents = SystemDelegationConsents.Refusing,
)

/** The delivered parts Business issuance waits for; none has a permissive default. */
class BusinessOauthActivationSpec(
    val sideAccess: ClientSideAccess,
    val clearance: SideClearanceSource,
    val tenantAccess: TenantAccessState,
    val people: BusinessHumanPolicies = BusinessHumanPolicies(),
    val delegation: BusinessDelegationPolicies = BusinessDelegationPolicies(),
)

/**
 * Explicit assembly of the transition service and the recovery worker (#1286 §A.1–§A.3) for a verified runtime or a
 * test fixture. Production registers no assembly until the adapters it needs exist (#1239, #1294, #1298, #1300).
 */
class WriteRecoveryAssembly private constructor(
    private val coordinator: ConditionalTransitions,
    val runtime: WriteRecoveryRuntime,
    val holds: WriteRestoreHolds,
    private val parts: TransitionParts,
) : AutoCloseable {
    val transitions: TransitionService get() = coordinator

    /**
     * The private OAuth closure of one side (#1239 §A.4), over the same fences, transitions and recovery as [transitions].
     * It never leaves this module: no route, port or caller credential reaches it.
     */
    internal fun oauthClosures(repository: OauthRevocationRepository): OauthClosureCoordinator =
        OauthClosureCoordinator(parts, OauthClosureDigests(parts.admissionDigests), JdbcOauthClosureLedger(repository))

    /** The worker that completes the durable receipts of [repositories], one per installed side (#1239 §A.4). */
    fun oauthMaintenance(
        repositories: List<OauthRevocationRepository>,
        limits: OauthClosureLimits = OauthClosureLimits(),
    ): OauthClosureMaintenance {
        require(repositories.distinctBy { it.side }.size == repositories.size) { "each side has one receipt store" }
        return OauthClosureMaintenance(
            repositories.map { OauthClosureWorker(oauthClosures(it), it, parts.transactions, limits) },
        )
    }

    /**
     * System issuance over this assembly (#1239 §A.4): what it issues can be closed and settled by the same transitions.
     * #1327 calls it once the delivered projection, Recovery's clearance and the owner generations are all verified.
     */
    fun systemOauthActivation(spec: SystemOauthActivationSpec): SystemOauthActivation {
        // The receipts share this assembly's connection: a closure writes them and its transition in one transaction.
        val receipts = OauthRevocationRepository(parts.admissionFactory.jdbc, OauthSide.SYSTEM)
        val closures = OauthGrantClosures(oauthClosures(receipts), OauthClosureDigests(parts.admissionDigests), OauthSide.SYSTEM)
        return SystemOauthActivation(spec.access, spec.sideAccess, spec.clearance, spec.ownerEpochs, closures, spec.consents)
    }

    /** Business issuance over this assembly (#1239 §A.4), under the same rules as [systemOauthActivation]. */
    fun businessOauthActivation(spec: BusinessOauthActivationSpec): BusinessOauthActivation {
        val receipts = OauthRevocationRepository(parts.admissionFactory.jdbc, OauthSide.BUSINESS)
        val closures = OauthGrantClosures(oauthClosures(receipts), OauthClosureDigests(parts.admissionDigests), OauthSide.BUSINESS)
        return BusinessOauthActivation(
            sideAccess = spec.sideAccess,
            clearance = spec.clearance,
            tenantAccess = spec.tenantAccess,
            policies = spec.people,
            delegation = spec.delegation,
            closures = closures,
            transitions = coordinator,
        )
    }

    /**
     * The issuer-key lifecycle of the installed sides (#1239 §A.4), able to apply accepted commands because this assembly
     * settles what a revoked key had admitted. Give it to [WriteRecoverySpec.issuerKeys] so the recovery tick runs it.
     */
    fun issuerKeyLifecycle(spec: IssuerKeyLifecycleSpec): IssuerSigningKeyLifecycle {
        val digests = OauthClosureDigests(parts.admissionDigests)
        val applierSides =
            spec.sides.map { (stores, receipts) ->
                require(stores.side == receipts.side) { "an issuer key and its receipts are stored on one side" }
                val worker = OauthClosureWorker(oauthClosures(receipts), receipts, parts.transactions, OauthClosureLimits())
                IssuerKeyApplierSide(stores, receipts, worker)
            }
        val applier = IssuerKeyCommandApplier(spec.deploymentId, applierSides, digests, spec.transactionManager, spec.audit, spec.limits)
        return IssuerSigningKeyLifecycle(
            deploymentId = spec.deploymentId,
            sides = spec.sides.map { it.first },
            verifier = spec.verifier,
            transactionManager = spec.transactionManager,
            audit = spec.audit,
            applier = applier,
        )
    }

    override fun close() {
        runtime.close()
    }

    companion object {
        /** The worker's statement bound in seconds (§A.2.1: checkout and statement waits within 2 s). */
        const val WORKER_STATEMENT_SECONDS = 2

        /** The hook that enqueues recovery work inside #1285's admission transaction; give it to the admission store. */
        fun enqueueHook(runtimeFactory: WriteAdmissionRuntimeFactory): WriteAdmissionHook =
            RecoveryWorkEnqueueHook(RecoveryWorkRepository(runtimeFactory.jdbc))

        fun create(spec: WriteRecoverySpec): WriteRecoveryAssembly {
            val factory = spec.runtimeFactory
            val digests = TransitionDigests(factory.digests)
            val eligibility = OauthClosureEligibility(spec.eligibility, spec.clock)
            val revalidator = TransitionRevalidator(eligibility, OauthClosureApplier(spec.applier), factory.digests)
            val metadata = Pieces(factory.jdbc, spec.metadataTransactionManager, factory.repository, spec.clock)
            val worker = workerPieces(spec)
            val finalizer = metadata.finalizer(digests, revalidator, eligibility, spec)
            val parts =
                TransitionParts(
                    transactions = metadata.transactions,
                    repository = metadata.transitions,
                    work = metadata.work,
                    admissionFactory = factory,
                    admissionStore = spec.admissionStore,
                    digests = digests,
                    finalizer = finalizer,
                    adapters = TransitionAdapters(eligibility, spec.targetResolver, spec.issuance),
                    clock = spec.clock,
                    proofTtl = spec.limits.proofTtl,
                )
            val holdStore = RoutingRestoreHoldStore(requestStore = metadata.holds, workerStore = worker.holds)
            val holds =
                WriteRestoreHolds(
                    keyPinHex = factory.keyPinHex(),
                    listener = spec.holdListener ?: WriteRestoreHolds.NO_REGISTRATION,
                    store = holdStore,
                    clock = spec.clock,
                    maxPermitWindow = spec.limits.commitPermitWindow,
                )
            if (spec.settlement is PostgresWriterSettlement) {
                holds.govern(spec.settlement)
            }
            val sweep =
                WriteRecoverySweep(
                    store = WriteRecoveryStore(worker.transactions, worker.work, worker.admissions),
                    settlement = spec.settlement,
                    completions = worker.finalizer(digests, revalidator, eligibility, spec),
                    holds = holds,
                    lateAuditor = spec.lateAuditor,
                    limits = spec.limits,
                    clock = spec.clock,
                    heldCompletions = BusinessHoldCompletions(worker.transactions, spec.businessHoldRecovery, spec.limits),
                    beforeRecovery = { spec.issuerKeys()?.applyPending() },
                )
            return WriteRecoveryAssembly(TransitionCoordinator(parts), WriteRecoveryRuntime.active(sweep), holds, parts)
        }

        /**
         * The worker's pieces, on its own pool when it has one. Its connection then also answers for the request-side
         * metadata DataSource inside each worker transaction, so adapters join it.
         */
        private fun workerPieces(spec: WriteRecoverySpec): Pieces {
            val primary = requireNotNull(spec.runtimeFactory.jdbc.jdbcTemplate.dataSource) { "The metadata template needs a DataSource" }
            val own = spec.workerDataSource ?: primary
            // #326/#837 house shape: every worker statement carries a 2 s query timeout and a socket read bound.
            val jdbc = BoundedJdbc.bounded(NamedParameterJdbcTemplate(own), WORKER_STATEMENT_SECONDS, "write recovery worker")
            val manager = if (own === primary) spec.metadataTransactionManager else DataSourceTransactionManager(own)
            val joined = if (own === primary) null else JoinedDataSource(owner = own, alias = primary)
            return Pieces(jdbc, manager, WriteAdmissionRepository(jdbc), spec.clock, joined)
        }
    }

    /** One metadata pool's repositories and transactions. */
    private class Pieces(
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: PlatformTransactionManager,
        val admissions: WriteAdmissionRepository,
        val clock: Clock,
        joined: JoinedDataSource? = null,
    ) {
        val transactions = MetadataTransactions(transactionManager, admissions, clock = clock, joined = joined)
        val transitions = TransitionRepository(jdbc)
        val work = RecoveryWorkRepository(jdbc)
        val holds = RestoreHoldRepository(transactions, jdbc)

        fun finalizer(
            digests: TransitionDigests,
            revalidator: TransitionRevalidator,
            eligibility: TransitionEligibility,
            spec: WriteRecoverySpec,
        ): TransitionFinalizer =
            TransitionFinalizer(
                transactions,
                transitions,
                admissions,
                digests,
                revalidator,
                eligibility,
                clock,
                spec.businessHoldRecovery,
            )
    }
}

/** Pending Business completion uses the worker connection binding and transaction budget. */
internal class BusinessHoldCompletions(
    private val transactions: MetadataTransactions,
    private val source: () -> BusinessAssignmentHoldRecovery?,
    private val limits: WriteRecoveryLimits,
) {
    fun due(limit: Int): List<BusinessAssignmentHoldWork> {
        val business = source() ?: return emptyList()
        return transactions.run { business.due(limit) }
    }

    /** A failure anywhere in the attempt is still the sweep's to count, after the episode left the head of the queue. */
    @Suppress("TooGenericExceptionCaught")
    fun complete(work: BusinessAssignmentHoldWork) {
        val business = source() ?: return
        try {
            business.discover(work, transactions)?.use { discovery ->
                transactions.run { business.complete(work, discovery, it, limits) }
            }
        } catch (failure: RuntimeException) {
            deferAfter(failure, business, work)
            throw failure
        }
    }

    @Suppress("TooGenericExceptionCaught") // The attempt's own failure is the one to report.
    private fun deferAfter(
        failure: RuntimeException,
        business: BusinessAssignmentHoldRecovery,
        work: BusinessAssignmentHoldWork,
    ) {
        try {
            transactions.run { business.deferAfterFailure(work, limits) }
        } catch (undeferred: RuntimeException) {
            failure.addSuppressed(undeferred)
        }
    }
}
