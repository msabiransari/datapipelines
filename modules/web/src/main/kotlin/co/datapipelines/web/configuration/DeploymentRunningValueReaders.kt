package co.datapipelines.web.configuration

import co.datapipelines.application.configuration.ProductionRunningValues
import co.datapipelines.application.configuration.RunningValueReader
import co.datapipelines.application.configuration.RunningValueReading
import co.datapipelines.application.configuration.RunningValueRegistry
import co.datapipelines.executor.ExecutorConfig
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.scheduling.config.FixedDelayTask
import org.springframework.scheduling.config.ScheduledTaskHolder

/**
 * Wires the 18 reviewed deployment readers in `modules/web` to [ProductionRunningValues] (#1430).
 * Optional consumers (`ExecutorConfig`, `ScheduledTaskHolder`) are resolved via [ObjectProvider] so a partial web
 * context or disabled feature never fails to start or instantiates an inactive bean.
 */
class DeploymentRunningValueReaders(
    private val properties: ConfigurationRefreshProperties,
    private val scheduledHolders: ObjectProvider<ScheduledTaskHolder>,
    private val executorConfig: ObjectProvider<ExecutorConfig>,
    private val provenance: DeploymentRunningValueProvenance,
) {
    fun registry(): RunningValueRegistry =
        ProductionRunningValues.bind(
            mapOf(
                ProductionRunningValues.RECONCILE_SECONDS to RunningValueReader { readReconcileSeconds() },
                ProductionRunningValues.EXPIRY_SECONDS to RunningValueReader { readExpirySeconds() },
                ProductionRunningValues.POLL_SECONDS to
                    RunningValueReader {
                        integer(ProductionRunningValues.POLL_SECONDS, properties.pollSeconds.toLong())
                    },
                ProductionRunningValues.RETENTION_SECONDS to RunningValueReader { readRetentionSeconds() },
                executor(ProductionRunningValues.MAX_PARALLEL_NODES) { it.maxParallelNodes.toLong() },
                executor(ProductionRunningValues.MAX_CONCURRENT_PER_USER) { it.maxConcurrentExecutionsPerUser.toLong() },
                executor(ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE) { it.maxConcurrentExecutionsPerInstance.toLong() },
                executor(ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS) { it.nodeQueryTimeoutSeconds.toLong() },
                executor(ProductionRunningValues.EXECUTION_TIMEOUT_SECONDS) { it.executionTimeoutSeconds },
                executor(ProductionRunningValues.NODE_TIMEOUT_SECONDS) { it.nodeTimeoutSeconds },
                executor(ProductionRunningValues.NODE_TIMEOUT_MAX_SECONDS) { it.nodeTimeoutMaxSeconds.toLong() },
                executor(ProductionRunningValues.NODE_QUERY_TIMEOUT_MAX_SECONDS) { it.nodeQueryTimeoutMaxSeconds.toLong() },
                executor(ProductionRunningValues.CANCEL_GRACE_SECONDS) { it.cancelGraceSeconds },
                executor(ProductionRunningValues.SOURCE_FETCH_SIZE) { it.sourceFetchSize.toLong() },
                executor(ProductionRunningValues.PROGRESS_WRITE_INTERVAL_SECONDS) { it.progressWriteIntervalSeconds },
                executor(ProductionRunningValues.PROGRESS_SAMPLE_INTERVAL_SECONDS) { it.progressSampleIntervalSeconds },
                executor(ProductionRunningValues.HEARTBEAT_SECONDS) { it.heartbeatSeconds },
                executor(ProductionRunningValues.LIFECYCLE_WRITE_TIMEOUT_SECONDS) { it.lifecycleWriteTimeoutSeconds.toLong() },
            ),
        )

    private fun readReconcileSeconds(): RunningValueReading {
        val expected = properties.reconcileSeconds.toLong()
        val holders = scheduledHolders.orderedStream().toList()
        if (holders.isEmpty()) return integer(ProductionRunningValues.RECONCILE_SECONDS, expected)
        val installed = reconcileTaskSeconds(holders) ?: return RunningValueReading.Unknown
        if (installed != expected) return RunningValueReading.Unknown
        return integer(ProductionRunningValues.RECONCILE_SECONDS, installed)
    }

    private fun reconcileTaskSeconds(holders: List<ScheduledTaskHolder>): Long? {
        val task =
            holders
                .flatMap { it.scheduledTasks }
                .map { it.task }
                .filterIsInstance<FixedDelayTask>()
                .singleOrNull { candidate -> candidate.runnable.toString() == RECONCILE_TASK_NAME }
                ?: return null
        val duration = task.intervalDuration
        return duration.seconds.takeIf { duration.nano == 0 }
    }

    private fun readExpirySeconds(): RunningValueReading {
        val expiry = properties.timings.expiry
        val expected = properties.expirySeconds.toLong()
        return if (expiry.nano == 0 && expiry.seconds == expected) {
            integer(ProductionRunningValues.EXPIRY_SECONDS, expiry.seconds)
        } else {
            RunningValueReading.Unknown
        }
    }

    private fun readRetentionSeconds(): RunningValueReading {
        val retention = properties.timings.retention
        val expected = properties.retentionSeconds.toLong()
        return if (retention.nano == 0 && retention.seconds == expected) {
            integer(ProductionRunningValues.RETENTION_SECONDS, retention.seconds)
        } else {
            RunningValueReading.Unknown
        }
    }

    private fun executor(
        key: String,
        extract: (ExecutorConfig) -> Long,
    ): Pair<String, RunningValueReader> =
        key to
            RunningValueReader {
                val config = executorConfig.ifAvailable ?: return@RunningValueReader RunningValueReading.Unknown
                integer(key, extract(config))
            }

    private fun integer(
        key: String,
        value: Long,
    ): RunningValueReading.Value = RunningValueReading.Value(json.numberNode(value), provenance.originFor(key, value))

    private companion object {
        val RECONCILE_TASK_NAME: String = "${ConfigurationReconciliationJob::class.java.name}.reconcile"
        val json: JsonNodeFactory = JsonNodeFactory.instance
    }
}
