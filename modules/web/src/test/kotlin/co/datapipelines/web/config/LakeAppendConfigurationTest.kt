package co.datapipelines.web.config

import co.datapipelines.auth.AuditEventSink
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.PoolInvalidationPublisher
import co.datapipelines.datasources.pooling.PoolRetirementCause
import co.datapipelines.datasources.pooling.ProjectionRepairReadResult
import co.datapipelines.datasources.pooling.ProjectionRepairSnapshotProvider
import co.datapipelines.lake.LakeAutoConfiguration
import co.datapipelines.lake.LakeLeases
import co.datapipelines.lake.append.AppendScratchPort
import co.datapipelines.lake.append.LakeAppendAutoConfiguration
import co.datapipelines.lake.append.LakeAppendRuntime
import co.datapipelines.lake.definitions.LakeDefinitionsAutoConfiguration
import co.datapipelines.lake.delivery.LakeProjectionInvalidation
import co.datapipelines.pipeline.LakeAppendPort
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.data.redis.connection.RedisConnectionFactory
import org.springframework.data.redis.core.StringRedisTemplate
import org.springframework.data.redis.listener.RedisMessageListenerContainer
import org.springframework.transaction.PlatformTransactionManager
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Actual enabled/disabled bean graph: web adapters assemble the neutral lake runtime without a cycle or duplicate lease bean. */
class LakeAppendConfigurationTest {
    private val runner =
        ApplicationContextRunner()
            .withConfiguration(
                AutoConfigurations.of(
                    DataSourceAutoConfiguration::class.java,
                    JdbcTemplateAutoConfiguration::class.java,
                    LakeAutoConfiguration::class.java,
                    LakeDefinitionsAutoConfiguration::class.java,
                    LakeAppendAutoConfiguration::class.java,
                ),
            ).withUserConfiguration(LakeAppendConfiguration::class.java, LakeSettlementSchedulingConfiguration::class.java)
            .withBean(PlatformTransactionManager::class.java, { mockk() })
            .withBean(AuditEventSink::class.java, { mockk() })
            .withBean(DatasourceRegistry::class.java, { mockk() })
            .withBean("contractDatasourceRegistry", co.datapipelines.pipeline.DatasourceRegistry::class.java, { mockk() })
            .withBean(PoolInvalidationPublisher::class.java, { mockk() })
            .withBean(ProjectionRepairSnapshotProvider::class.java, { ProjectionRepairSnapshotProvider.UNAVAILABLE })
            .withBean(WebSurfaceConfiguration.ExecutionCoroutineScope::class.java, { WebSurfaceConfiguration.ExecutionCoroutineScope() })
            .withPropertyValues(
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/never",
                "spring.datasource.username=dp",
                "spring.datasource.password=unused-test-value",
                "datapipelines.duckdb.extension-directory=",
                "datapipelines.lake.storage.bucket=unused-test-bucket",
                "datapipelines.lake.storage.region=us-east-1",
                "datapipelines.lake.storage.access-key=unused-test-access",
                "datapipelines.lake.storage.secret-key=unused-test-secret",
            )

    @Test
    fun `disabled default creates no append port runtime or scheduled adapter`() {
        runner.run { context ->
            context.startupFailure shouldBe null
            context.getBeansOfType(LakeAppendPort::class.java).size shouldBe 0
            context.getBeansOfType(AppendScratchPort::class.java).size shouldBe 0
            context.getBeansOfType(LakeAppendRuntime::class.java).size shouldBe 0
            context.getBeansOfType(LakeSettlementScheduler::class.java).size shouldBe 0
        }
        runner.withPropertyValues("datapipelines.lake.enabled=false").run { context ->
            context.startupFailure shouldBe null
            context.getBeansOfType(AppendScratchPort::class.java).size shouldBe 0
        }
    }

    @Test
    fun `enabled binds the actual production graph with one public lease bean`() {
        runner.withPropertyValues("datapipelines.lake.enabled=true").run { context ->
            context.startupFailure shouldBe null
            context.getBeansOfType(LakeAppendPort::class.java).size shouldBe 1
            context.getBeansOfType(AppendScratchPort::class.java).size shouldBe 1
            context.getBean(AppendScratchPort::class.java).shouldBeInstanceOf<TrustedAppendScratch>()
            context.getBeansOfType(LakeAppendRuntime::class.java).size shouldBe 1
            context.getBeansOfType(LakeSettlementScheduler::class.java).size shouldBe 1
            context.getBeansOfType(LakeLeases::class.java).size shouldBe 1
            context.getBean(LakeAppendPort::class.java).datasourceName shouldBe "lake"
        }
    }

    @Test
    fun `the output secret bean uses the configured lake store with a static key or the credential chain`() {
        val scope = "s3://unused-test-bucket/table/data/run-"
        val enabled =
            runner.withPropertyValues(
                "datapipelines.lake.enabled=true",
                "datapipelines.lake.storage.endpoint=https://object.example.test",
                "datapipelines.lake.storage.path-style=true",
            )
        val baseOptions = "REGION 'us-east-1', ENDPOINT 'object.example.test', URL_STYLE 'path', USE_SSL true"
        val scopeOptions = "URL_COMPATIBILITY_MODE false, SCOPE '$scope'"
        enabled.run { context ->
            context.getBean(CompactionOutputsSecret::class.java).statement(scope) shouldBe
                "CREATE OR REPLACE SECRET dp_lake_outputs (TYPE s3, KEY_ID 'unused-test-access', SECRET 'unused-test-secret', " +
                "$baseOptions, $scopeOptions)"
        }
        enabled.withPropertyValues("datapipelines.lake.storage.access-key=", "datapipelines.lake.storage.secret-key=").run { context ->
            context.getBean(CompactionOutputsSecret::class.java).statement(scope) shouldBe
                "CREATE OR REPLACE SECRET dp_lake_outputs (TYPE s3, PROVIDER credential_chain, $baseOptions, $scopeOptions)"
        }
    }

    @Test
    fun `the production sweep carries the configured protection window`() {
        runner
            .withPropertyValues("datapipelines.lake.enabled=true", "datapipelines.lake.retention.protection-days=30")
            .run { context ->
                context.startupFailure shouldBe null
                context.getBean(LakeAppendRuntime::class.java).sweep.protectionDays shouldBe 30
            }
    }

    @Test
    fun `local callback runs comparison and always publishes projection_repair including after suppression or timeout`() {
        val registry = mockk<DatasourceRegistry>()
        val publisher = mockk<PoolInvalidationPublisher>(relaxed = true)
        val release = CountDownLatch(1)
        val blockedReader =
            ProjectionRepairSnapshotReader(
                readSnapshot = { _, _ ->
                    release.await(5, TimeUnit.SECONDS)
                    null
                },
                waitBudget = Duration.ofMillis(120),
            )
        try {
            // 1) Suppression (returns false) still publishes.
            every {
                registry.retirePoolAfterProjectionRepair("lake", blockedReader, PoolRetirementCause.PROJECTION_REPAIR)
            } returns false
            val callback = LakeAppendConfiguration().lakeProjectionInvalidation(registry, publisher, blockedReader)
            callback.changed("lake")
            verify(exactly = 1) { publisher.publish("lake", PoolRetirementCause.PROJECTION_REPAIR) }

            // 2) Blocked reader times out within the allowance and does not delay publication.
            val realCallback =
                LakeAppendConfiguration().lakeProjectionInvalidation(
                    object : DatasourceRegistry by registry {
                        override fun retirePoolAfterProjectionRepair(
                            name: String,
                            snapshotProvider: ProjectionRepairSnapshotProvider,
                            cause: PoolRetirementCause,
                        ): Boolean {
                            snapshotProvider.read(name) shouldBe ProjectionRepairReadResult.Failed("timeout")
                            return true
                        }
                    },
                    publisher,
                    blockedReader,
                )
            val started = System.nanoTime()
            realCallback.changed("lake")
            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) shouldBeLessThan 1_000L
            verify(exactly = 2) { publisher.publish("lake", PoolRetirementCause.PROJECTION_REPAIR) }
        } finally {
            release.countDown()
            blockedReader.close()
        }
    }

    @Test
    fun `one shared ProjectionRepairSnapshotReader bean wires into both local callback and peer listener`() {
        ApplicationContextRunner()
            .withAllowBeanDefinitionOverriding(true)
            .withConfiguration(
                AutoConfigurations.of(
                    DataSourceAutoConfiguration::class.java,
                    JdbcTemplateAutoConfiguration::class.java,
                    LakeAutoConfiguration::class.java,
                    LakeDefinitionsAutoConfiguration::class.java,
                    LakeAppendAutoConfiguration::class.java,
                ),
            ).withUserConfiguration(
                DatasourceInvalidationConfiguration::class.java,
                LakeAppendConfiguration::class.java,
                UnsubscribedContainer::class.java,
            ).withBean(PlatformTransactionManager::class.java, { mockk() })
            .withBean(AuditEventSink::class.java, { mockk() })
            .withBean(DatasourceRegistry::class.java, { mockk(relaxed = true) })
            .withBean("contractDatasourceRegistry", co.datapipelines.pipeline.DatasourceRegistry::class.java, { mockk() })
            .withBean(ObjectMapper::class.java, { jacksonObjectMapper() })
            .withBean(StringRedisTemplate::class.java, { mockk(relaxed = true) })
            .withBean(RedisConnectionFactory::class.java, { mockk(relaxed = true) })
            .withBean(WebSurfaceConfiguration.ExecutionCoroutineScope::class.java, { WebSurfaceConfiguration.ExecutionCoroutineScope() })
            .withPropertyValues(
                "spring.datasource.url=jdbc:postgresql://127.0.0.1:1/never",
                "spring.datasource.username=dp",
                "spring.datasource.password=unused-test-value",
                "datapipelines.duckdb.extension-directory=",
                "datapipelines.lake.enabled=true",
                "datapipelines.lake.storage.bucket=unused-test-bucket",
                "datapipelines.lake.storage.region=us-east-1",
                "datapipelines.lake.storage.access-key=unused-test-access",
                "datapipelines.lake.storage.secret-key=unused-test-secret",
            ).run { context ->
                context.startupFailure shouldBe null
                context.getBeansOfType(ProjectionRepairSnapshotReader::class.java).size shouldBe 1
                val shared = context.getBean(ProjectionRepairSnapshotReader::class.java)
                val listener = context.getBean(DatasourceInvalidationListener::class.java)
                val listenerField = DatasourceInvalidationListener::class.java.getDeclaredField("snapshotProvider")
                listenerField.isAccessible = true
                listenerField.get(listener) shouldBeSameInstanceAs shared
                context.getBeansOfType(LakeProjectionInvalidation::class.java).size shouldBe 1
            }
    }

    /** No Redis answers here, and the real container fails the start when its subscription is not confirmed. */
    @Configuration
    class UnsubscribedContainer {
        @Bean
        fun datasourceInvalidationListenerContainer(): RedisMessageListenerContainer = mockk(relaxed = true)
    }
}
