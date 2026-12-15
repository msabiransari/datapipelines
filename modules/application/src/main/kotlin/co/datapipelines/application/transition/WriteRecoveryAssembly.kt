package co.datapipelines.application.transition

import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.executor.BoundedJdbc
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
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
    val applier: TransitionTargetApplier,
    val issuance: CredentialIssuance,
    val holdListener: RestoreHoldListener? = null,
    val lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    val limits: WriteRecoveryLimits = WriteRecoveryLimits(),
    val clock: Clock = runtimeFactory.clock,
    /** The worker's own metadata pool, isolated from request pools with a bounded checkout; defaults to the metadata one. */
    val workerDataSource: DataSource? = null,
)

/**
 * Explicit assembly of the transition service and the recovery worker (#1286 §A.1–§A.3) for a verified runtime or a
 * test fixture. Production registers no assembly until the adapters it needs exist (#1239, #1294, #1298, #1300).
 */
class WriteRecoveryAssembly private constructor(
    val transitions: TransitionService,
    val runtime: WriteRecoveryRuntime,
    val holds: WriteRestoreHolds,
) : AutoCloseable {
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
            val revalidator = TransitionRevalidator(spec.eligibility, spec.applier, factory.digests)
            val metadata = Pieces(factory.jdbc, spec.metadataTransactionManager, factory.repository, spec.clock)
            val worker =
                (spec.workerDataSource ?: requireNotNull(factory.jdbc.jdbcTemplate.dataSource)).let { ds ->
                    // #326/#837 house shape: every worker statement carries a 2 s query timeout and a socket read bound.
                    val jdbc = BoundedJdbc.bounded(NamedParameterJdbcTemplate(ds), WORKER_STATEMENT_SECONDS, "write recovery worker")
                    val manager = if (spec.workerDataSource == null) spec.metadataTransactionManager else DataSourceTransactionManager(ds)
                    Pieces(jdbc, manager, WriteAdmissionRepository(jdbc), spec.clock)
                }
            val finalizer = metadata.finalizer(digests, revalidator, spec.eligibility)
            val coordinator =
                TransitionCoordinator(
                    TransitionParts(
                        transactions = metadata.transactions,
                        repository = metadata.transitions,
                        work = metadata.work,
                        admissionRepository = factory.repository,
                        admissionStore = spec.admissionStore,
                        admissionDigests = factory.digests,
                        digests = digests,
                        finalizer = finalizer,
                        eligibility = spec.eligibility,
                        issuance = spec.issuance,
                        clock = spec.clock,
                    ),
                )
            val holds = spec.holdListener?.let { WriteRestoreHolds(factory.keyPinHex(), it) } ?: WriteRestoreHolds.none(factory.keyPinHex())
            val sweep =
                WriteRecoverySweep(
                    store = WriteRecoveryStore(worker.transactions, worker.work, worker.admissions),
                    settlement = spec.settlement,
                    completions = worker.finalizer(digests, revalidator, spec.eligibility),
                    holds = holds,
                    lateAuditor = spec.lateAuditor,
                    limits = spec.limits,
                    clock = spec.clock,
                )
            return WriteRecoveryAssembly(coordinator, WriteRecoveryRuntime.active(sweep), holds)
        }
    }

    /** One metadata pool's repositories and transactions. */
    private class Pieces(
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: PlatformTransactionManager,
        val admissions: WriteAdmissionRepository,
        val clock: Clock,
    ) {
        val transactions = MetadataTransactions(transactionManager, admissions, clock = clock)
        val transitions = TransitionRepository(jdbc)
        val work = RecoveryWorkRepository(jdbc)

        fun finalizer(
            digests: TransitionDigests,
            revalidator: TransitionRevalidator,
            eligibility: TransitionEligibility,
        ): TransitionFinalizer = TransitionFinalizer(transactions, transitions, admissions, digests, revalidator, eligibility, clock)
    }
}
