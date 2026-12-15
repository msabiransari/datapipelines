package co.datapipelines.application.admission

import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DeleteResult
import co.datapipelines.datasources.TestResult
import co.datapipelines.datasources.ValidationResult
import co.datapipelines.datasources.pooling.ConnectionPool
import co.datapipelines.executor.CommitLedger
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import co.datapipelines.typesystem.Dialect
import kotlinx.coroutines.runBlocking
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.util.Properties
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
        admission: WriteAdmissionRecord,
        operation: SettledDomainOperation,
    ): SettledWriteExecutionOutcome = runBlocking { executor.execute(admission, operation) }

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
    ): PostgresWriterSettlement =
        PostgresWriterSettlement(
            registry = registry,
            bindings = bindings,
            verifier = runtimeFactory.verifier,
            clock = runtimeFactory.clock,
        )

    /** Creates a [SettledLocalWriteExecutor] wrapping DAG's `LocalWriteTransaction`. */
    fun createExecutor(
        store: WriteAdmissionStore,
        liveAuthority: LiveWriteAuthority,
        registry: DatasourceRegistry,
        bindings: WriterBindingResolver,
        settlement: PostgresWriterSettlement,
        metrics: ExecutorMetrics,
        dispatcher: ExecutorDispatcher,
        commitLedger: CommitLedger = CommitLedger.NONE,
        clock: Clock = Clock.systemUTC(),
        lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
    ): SettledLocalWriteExecutor =
        SettledLocalWriteExecutor(
            admissionStore = store,
            liveAuthority = liveAuthority,
            registry = registry,
            bindings = bindings,
            settlement = settlement,
            metrics = metrics,
            dispatcher = dispatcher,
            commitLedger = commitLedger,
            clock = clock,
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
        val ds =
            Datasource(
                name = spec.registrationName,
                displayName = spec.registrationName,
                dialect = Dialect.POSTGRES,
                jdbcUrl = spec.jdbcUrl,
                username = spec.username,
                secret = spec.password,
                queryTimeoutSeconds = DEFAULT_QUERY_TIMEOUT_SECONDS,
            )
        val pool = DirectPostgresFixturePool(spec)
        val registry = SingleWriterDatasourceRegistry(spec.workspaceId, ds, pool)
        val bindings =
            WriterBindingResolver { dsId ->
                if (dsId == spec.datasourceId) {
                    RegisteredWriterBinding(dsId, spec.workspaceId, spec.registrationName, spec.expectedIdentity)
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
        val settlement = createSettlement(runtimeFactory, registry, bindings)
        val executor =
            createExecutor(
                store = store,
                liveAuthority = liveAuthority,
                registry = registry,
                bindings = bindings,
                settlement = settlement,
                metrics = ExecutorMetrics.inMemory(),
                dispatcher = dispatcher,
                commitLedger = ledger,
                clock = runtimeFactory.clock,
                lateAuditor = spec.lateAuditor,
            )
        return SettledWriteTestFixture(settlement, executor, dispatcher, spec.sharedLeaseCounter)
    }

    private const val DEFAULT_QUERY_TIMEOUT_SECONDS = 5

    private class CommitAckLossConnection(
        private val delegate: Connection,
    ) : Connection by delegate {
        override fun commit() {
            delegate.commit()
            throw java.sql.SQLException("Simulated lost commit acknowledgement", "08006")
        }
    }

    private class DirectPostgresFixturePool(
        private val spec: PostgresWriterFixtureSpec,
    ) : ConnectionPool {
        override val name: String = spec.registrationName

        override fun leaseConnection(): Connection {
            spec.sharedLeaseCounter.incrementAndGet()
            val props =
                Properties().apply {
                    setProperty("user", spec.username)
                    setProperty("password", spec.password)
                }
            val raw = DriverManager.getConnection(spec.jdbcUrl, props)
            return if (spec.loseCommitAck) CommitAckLossConnection(raw) else raw
        }

        override fun close() = Unit
    }

    private class SingleWriterDatasourceRegistry(
        private val workspaceId: UUID,
        private val datasource: Datasource,
        private val pool: ConnectionPool,
    ) : DatasourceRegistry {
        override fun list(dialect: Dialect?): List<Datasource> =
            if (dialect == null || dialect == datasource.dialect) listOf(datasource) else emptyList()

        override fun get(name: String): Datasource? = if (name == datasource.name) datasource else null

        override fun getVisible(
            name: String,
            workspaceId: UUID,
        ): Datasource? = if (name == datasource.name && workspaceId == this.workspaceId) datasource else null

        override fun getLive(name: String): Datasource? = get(name)

        override fun getVisibleLive(
            name: String,
            workspaceId: UUID,
        ): Datasource? = getVisible(name, workspaceId)

        override fun isReadonlyLive(name: String): Boolean? = if (name == datasource.name) false else null

        override fun exists(name: String): Boolean = name == datasource.name

        override fun save(
            datasource: Datasource,
            actor: UUID,
        ): Datasource = error("fixture registry is read-only")

        override fun validate(datasource: Datasource): ValidationResult = error("fixture registry does not validate")

        override fun delete(name: String): DeleteResult = error("fixture registry is read-only")

        override fun testConnection(name: String): TestResult? = error("fixture registry does not test")

        override fun poolFor(datasource: Datasource): ConnectionPool =
            if (datasource.name == this.datasource.name) pool else error("unknown fixture datasource ${datasource.name}")
    }
}
