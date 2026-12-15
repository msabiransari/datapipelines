package co.datapipelines.application.admission

import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.executor.CommitLedger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import kotlinx.coroutines.runBlocking
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Application-layer wiring handle registered in System-only mode (#1285 §A.2–§A.3).
 *
 * Exposes ONLY application/JDK types so `modules/web` wires write-admission configuration without
 * referencing `co.datapipelines.authorization` or registering a usable [WriteAdmissionStore] in
 * System-only mode (no production grant implementation and no permissive fallback).
 */
class WriteAdmissionRuntimeFactory(
    internal val jdbc: NamedParameterJdbcTemplate,
    internal val digests: WriteAdmissionDigests,
    internal val repository: WriteAdmissionRepository,
    internal val verifier: WriterSettlementVerifier,
    internal val clock: Clock = Clock.systemUTC(),
    private val admissionActive: Boolean = false,
) {
    /** System-only deployments register no live write authority adapter, so admission stays inactive. */
    fun isAdmissionActive(): Boolean = admissionActive

    /** Returns the hex-encoded 32-byte key pin of the derived admission HMAC subkey. */
    fun keyPinHex(): String = digests.keyPinHex()
}

/** Application-layer observer for commit attempt/confirmation boundaries (wraps DAG's [CommitLedger]). */
interface WriteAdmissionCommitObserver {
    fun onAttempt(executionId: UUID) = Unit

    fun onConfirmed(executionId: UUID) = Unit

    companion object {
        val NOOP = object : WriteAdmissionCommitObserver {}
    }
}

/** Configuration for building an isolated PostgreSQL [SettledWriteTestFixture] (#1285 §A.3). */
data class PostgresWriterFixtureSpec(
    val datasourceId: String,
    val workspaceId: UUID,
    val registrationName: String,
    val jdbcUrl: String,
    val username: String,
    val password: String,
    val expectedIdentity: WriterDatabaseIdentity? = null,
    val commitObserver: WriteAdmissionCommitObserver = WriteAdmissionCommitObserver.NOOP,
    val lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    val loseCommitAck: Boolean = false,
    val maxThreads: Int = DEFAULT_FIXTURE_THREADS,
    val sharedLeaseCounter: AtomicInteger = AtomicInteger(0),
    val activateOnCreate: Boolean = true,
    val controls: WriterFixtureControls = WriterFixtureControls(),
    val barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
) {
    companion object {
        const val DEFAULT_FIXTURE_THREADS = 24
    }
}

/**
 * Self-contained PostgreSQL writer settlement + local-write-executor fixture (#1285 §A.3).
 *
 * Encapsulates DAG (`ExecutorDispatcher`, `ExecutorMetrics`, `CommitLedger`) and datasources
 * (`DatasourceRegistry`, `ConnectionPool`) inside `modules/application` so cross-module tests
 * depend only on `modules/application` and `modules/authorization`.
 */
class SettledWriteTestFixture internal constructor(
    val settlement: PostgresWriterSettlement,
    private val executor: SettledLocalWriteExecutor,
    private val dispatcher: ExecutorDispatcher,
    private val leaseCounter: AtomicInteger,
) : AutoCloseable {
    /** Total physical writer connections leased through this fixture's registered datasource pool. */
    val leaseCount: Int get() = leaseCounter.get()

    /** Resets the observed lease counter to zero. */
    fun resetLeaseCount() {
        leaseCounter.set(0)
    }

    /** Blocking bridge over [SettledLocalWriteExecutor.execute] for non-coroutine callers/tests. */
    fun executeBlocking(
        admitted: WriteAdmissionOutcome.Admitted,
        currentAuthority: WriteAuthorityContext = admitted.record.authority,
        operationDeadline: Instant = admitted.record.deadlineAt,
        operation: SettledDomainOperation,
    ): SettledWriteExecutionOutcome = runBlocking { executor.execute(admitted, operation, currentAuthority, operationDeadline) }

    /** Blocking bridge over [SettledLocalWriteExecutor.admitAndExecute]. */
    fun admitAndExecuteBlocking(
        command: WriteAdmissionCommand,
        operation: SettledDomainOperation,
    ): AdmittedWriteResult = runBlocking { executor.admitAndExecute(command, operation) }

    override fun close() {
        dispatcher.close()
    }
}

/**
 * Explicit test/Phase-2 assembly factory for wiring [WriteAdmissionStore], [PostgresWriterSettlement],
 * and [SettledLocalWriteExecutor] with an explicit [LiveWriteAuthority] adapter (#1285 §A.2–§A.3).
 *
 * Never supplies a permissive fallback or production grant implementation; callers must supply
 * an explicit [LiveWriteAuthority] backed by metadata-database authority state.
 */
object WriteAdmissionFixtureFactory {
    /** Creates an unproxied [WriteAdmissionStore] — wrap in a Spring `@Transactional` proxy for DB transactions. */
    fun createStore(
        runtimeFactory: WriteAdmissionRuntimeFactory,
        liveAuthority: LiveWriteAuthority,
        hook: WriteAdmissionHook = WriteAdmissionHook.NOOP,
    ): WriteAdmissionStore =
        WriteAdmissionStore(
            repository = runtimeFactory.repository,
            digests = runtimeFactory.digests,
            liveAuthority = liveAuthority,
            clock = runtimeFactory.clock,
            admissionHook = hook,
        )

    /** Creates a [PostgresWriterSettlement] verifying and settling through registered PostgreSQL datasources. */
    fun createSettlement(
        runtimeFactory: WriteAdmissionRuntimeFactory,
        registry: DatasourceRegistry,
        bindings: WriterBindingResolver,
        barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    ): PostgresWriterSettlement =
        PostgresWriterSettlement(
            registry = registry,
            bindings = bindings,
            verifier = runtimeFactory.verifier,
            clock = runtimeFactory.clock,
            barrier = barrier,
        )

    /** Creates a [SettledLocalWriteExecutor] wrapping DAG's `LocalWriteTransaction`. */
    fun createExecutor(
        store: WriteAdmissionStore,
        liveAuthority: LiveWriteAuthority,
        settlement: PostgresWriterSettlement,
        metrics: ExecutorMetrics,
        dispatcher: ExecutorDispatcher,
        commitLedger: CommitLedger = CommitLedger.NONE,
        clock: Clock = Clock.systemUTC(),
        barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
        lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    ): SettledLocalWriteExecutor =
        SettledLocalWriteExecutor(
            admissionStore = store,
            liveAuthority = liveAuthority,
            settlement = settlement,
            metrics = metrics,
            dispatcher = dispatcher,
            commitLedger = commitLedger,
            clock = clock,
            barrier = barrier,
            lateAuditor = lateAuditor,
        )

    /**
     * Builds a self-contained PostgreSQL writer fixture over existing DAG and datasources libraries
     * without leaking DAG/datasources types to callers outside `modules/application`.
     */
    fun createPostgresFixture(
        runtimeFactory: WriteAdmissionRuntimeFactory,
        store: WriteAdmissionStore,
        liveAuthority: LiveWriteAuthority,
        spec: PostgresWriterFixtureSpec,
    ): SettledWriteTestFixture {
        val registry = FixtureWriterRegistry(spec)
        val bindings =
            WriterBindingResolver { dsId ->
                if (dsId == spec.datasourceId) {
                    val name = spec.controls.boundRegistrationName ?: spec.registrationName
                    RegisteredWriterBinding(dsId, spec.workspaceId, name, spec.expectedIdentity)
                } else {
                    null
                }
            }
        val ledger =
            object : CommitLedger {
                override fun recordAttempt(executionId: UUID): Boolean {
                    spec.commitObserver.onAttempt(executionId)
                    return true
                }

                override fun recordConfirmed(executionId: UUID): Boolean {
                    spec.commitObserver.onConfirmed(executionId)
                    return true
                }

                override fun recordResultUnavailable(executionId: UUID): Boolean = true
            }
        val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = spec.maxThreads)
        val settlement = createSettlement(runtimeFactory, registry, bindings, spec.barrier)
        if (spec.activateOnCreate) settlement.verifyForActivation(spec.datasourceId)
        val executor =
            createExecutor(
                store = store,
                liveAuthority = liveAuthority,
                settlement = settlement,
                metrics = ExecutorMetrics.inMemory(),
                dispatcher = dispatcher,
                commitLedger = ledger,
                clock = runtimeFactory.clock,
                barrier = spec.barrier,
                lateAuditor = spec.lateAuditor,
            )
        return SettledWriteTestFixture(settlement, executor, dispatcher, spec.sharedLeaseCounter)
    }
}
