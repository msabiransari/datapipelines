package co.datapipelines.application.oauth

import co.datapipelines.application.admission.AdmittedWriteResult
import co.datapipelines.application.admission.DomainWriteStep
import co.datapipelines.application.admission.RegisteredWriterBinding
import co.datapipelines.application.admission.ScriptedWriter
import co.datapipelines.application.admission.SettledLocalWriteExecutor
import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.ExecutorMetrics
import kotlinx.coroutines.runBlocking
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The caller a resource route uses to write (#1285), over a rig's real admission store and live authority. Only the writer
 * database is scripted, and the domain operation counts its runs.
 */
internal class RecordedWrites(
    private val store: WriteAdmissionStore,
    authority: LiveWriteAuthority,
    datasourceId: String,
    workspaceId: UUID,
) : AutoCloseable {
    private val writer = ScriptedWriter()
    private val dispatcher = ExecutorDispatcher.forConfig(ExecutorConfig(), maxThreads = 2)
    private val executor =
        SettledLocalWriteExecutor(store, authority, writer.settlement, ExecutorMetrics.inMemory(), dispatcher)

    /** How often the domain operation ran here. */
    val runs = AtomicInteger()

    /** How often a connection of the writer database was taken here. */
    val leases: Int get() = writer.leases.get()

    init {
        writer.binding = RegisteredWriterBinding(datasourceId, workspaceId, "reg")
        check(writer.settlement.verifyForActivation(datasourceId).isCompatible) { "the writer is compatible" }
        writer.leases.set(0)
        writer.answers("claimed")
    }

    /** Admits and executes [command]; it must have committed, now or before. */
    fun committed(command: WriteAdmissionCommand): SettledWriteExecutionOutcome.Committed {
        val result =
            runBlocking {
                executor.admitAndExecute(command) { _, _ ->
                    runs.incrementAndGet()
                    DomainWriteStep.Applied(UUID.randomUUID())
                }
            }
        val outcome = (result as? AdmittedWriteResult.Executed)?.outcome
        check(outcome is SettledWriteExecutionOutcome.Committed) { "expected a committed write, got $result" }
        return outcome
    }

    override fun close() {
        dispatcher.close()
        writer.close()
    }
}
