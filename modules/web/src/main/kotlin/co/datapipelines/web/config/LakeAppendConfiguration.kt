package co.datapipelines.web.config

import co.datapipelines.datasources.CredentialKind
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.LakeDialectAdapter
import co.datapipelines.datasources.PoolInvalidationPublisher
import co.datapipelines.datasources.pooling.PoolRetirementCause
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.lake.LakeProperties
import co.datapipelines.lake.append.AppendScratchPort
import co.datapipelines.lake.append.LakeAppendHeartbeat
import co.datapipelines.lake.append.LakeAppendWatch
import co.datapipelines.lake.delivery.LakeProjectionInvalidation
import co.datapipelines.lake.delivery.LakeStagingStorage
import co.datapipelines.persistence.FailureShape
import co.datapipelines.pipeline.PipelineErrorCodes.Lake
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.Dialect
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/** Production storage setup, lease renewal and committed projection invalidation. */
@Configuration
@ConditionalOnProperty(prefix = LakeProperties.PREFIX, name = ["enabled"], havingValue = "true")
class LakeAppendConfiguration {
    @Bean
    fun lakeStorageSetup(
        properties: LakeProperties,
        environment: Environment,
    ): LakeStorageSetup {
        val storage = properties.storage
        val datasource =
            Datasource(
                name = properties.name,
                displayName = properties.name,
                dialect = Dialect.LAKE,
                jdbcUrl = "jdbc:duckdb:",
                username = storage.accessKey.takeIf { storage.hasStaticCredentials },
                credentialKind = if (storage.hasStaticCredentials) CredentialKind.PASSWORD else CredentialKind.NONE,
                secret = storage.secretKey.takeIf { storage.hasStaticCredentials },
                properties =
                    DatasourceProperties(
                        dialect =
                            buildMap {
                                put("catalog.kind", "s3")
                                put("region", storage.region)
                                put("url_style", if (storage.pathStyle) "path" else "vhost")
                                if (storage.endpoint.isNotBlank()) put("endpoint", storage.endpoint)
                            },
                    ),
            )
        val adapter = LakeDialectAdapter(environment.getProperty("datapipelines.duckdb.extension-directory")?.takeIf { it.isNotBlank() })
        return LakeStorageSetup(adapter, datasource)
    }

    @Bean
    fun lakeCompactionOutputsSecret(setup: LakeStorageSetup): CompactionOutputsSecret = CompactionOutputsSecret(setup::outputsStatement)

    @Bean
    fun lakeStagingStorage(setup: LakeStorageSetup): LakeStagingStorage {
        val sql = setup.storageStatements()
        return LakeStagingStorage { connection, deadline, execution ->
            sql.forEach { statementSql ->
                val remaining = Duration.between(Instant.now(), deadline)
                if (remaining.isNegative || remaining.isZero) throw lostAuthority()
                connection.createStatement().use { statement ->
                    statement.queryTimeout =
                        remaining.seconds
                            .coerceAtLeast(1)
                            .coerceAtMost(Int.MAX_VALUE.toLong())
                            .toInt()
                    execution.execute(statement) { statement.execute(statementSql) }
                }
            }
        }
    }

    /**
     * #1265 R5, R6: the append writer's scratch — a sub-scratch database of each delivery's staging database, its memory
     * [appendWriterMemoryBytes] of the staging memory limit (the same figure `ProcessMemoryAdmission` charges).
     */
    @Bean
    fun lakeAppendScratchPort(
        properties: LakeProperties,
        storage: LakeStagingStorage,
    ): AppendScratchPort = TrustedAppendScratch(storage, properties.admission.stagingMemoryLimit.toBytes(), Clock.systemUTC())

    @Bean
    fun lakeAppendHeartbeat(scope: WebSurfaceConfiguration.ExecutionCoroutineScope): LakeAppendHeartbeat =
        LakeAppendHeartbeat { lease, deadline, renew ->
            val valid = AtomicBoolean(renew())
            val job =
                scope.launch(Dispatchers.IO) {
                    while (isActive && valid.get()) {
                        delay(HEARTBEAT_MILLIS)
                        valid.set(Instant.now().isBefore(deadline) && renewSafely(lease.operationId, renew))
                    }
                }
            object : LakeAppendWatch {
                override fun checkActive() {
                    if (!valid.get() || !Instant.now().isBefore(deadline)) throw lostAuthority()
                }

                override fun close() {
                    job.cancel()
                }
            }
        }

    @Bean
    fun lakeProjectionInvalidation(
        registry: DatasourceRegistry,
        publisher: PoolInvalidationPublisher,
        snapshotReader: ProjectionRepairSnapshotProvider,
    ): LakeProjectionInvalidation =
        LakeProjectionInvalidation { name ->
            try {
                registry.retirePoolAfterProjectionRepair(name, snapshotReader, PoolRetirementCause.PROJECTION_REPAIR)
            } finally {
                publisher.publish(name, PoolRetirementCause.PROJECTION_REPAIR)
            }
        }

    @Suppress("TooGenericExceptionCaught") // Failed renewal loses authority; no endpoint or credential-bearing exception escapes.
    private fun renewSafely(operationId: UUID, renew: () -> Boolean): Boolean =
        try {
            renew()
        } catch (failure: Exception) {
            log.warn(
                "event=lake.append.heartbeat_failed operation_id={} cause={} sql_state={}",
                operationId,
                FailureShape.cause(failure),
                FailureShape.sqlState(failure),
            )
            false
        }

    private companion object {
        const val HEARTBEAT_MILLIS = 30_000L
        val log = LoggerFactory.getLogger(LakeAppendConfiguration::class.java)

        fun lostAuthority() =
            DatapipelinesException(Lake.APPEND_AUTHORITY_LOST, "The append lease or admitted deadline is no longer valid.")
    }
}

/** The adapter and configured lake datasource shared by the lake storage initializers. */
class LakeStorageSetup(
    private val adapter: LakeDialectAdapter,
    private val datasource: Datasource,
) {
    fun storageStatements(): List<String> = adapter.storageInit(datasource)

    fun outputsStatement(scope: String): String = adapter.compactionOutputsSecretStatement(datasource, scope)
}

/** TEMPORARY (duckdb/duckdb-httpfs#560, #1271). Renders the run's output secret for trusted compaction scratch only. */
fun interface CompactionOutputsSecret {
    fun statement(scope: String): String
}
