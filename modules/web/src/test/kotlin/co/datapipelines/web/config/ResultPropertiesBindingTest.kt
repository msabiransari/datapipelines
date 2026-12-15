package co.datapipelines.web.config

import co.datapipelines.executor.ResultConfig
import co.datapipelines.pipeline.ResultRetentionProfile
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource
import java.time.Instant
import java.util.UUID

/**
 * Spring Binder tests for `datapipelines.result.*` retention policy keys (#1287, A.2).
 */
class ResultPropertiesBindingTest {
    @Test
    fun `bracketed YAML keys preserve exact pipeline names with slashes dots and underscores`() {
        val workspaceId = UUID.randomUUID()
        val pipelineName = "finance/daily_report.v2"
        val bodyHash = "sha256:abc123"
        val expiresAt = "2030-01-01T00:00:00Z"
        val props =
            mapOf(
                "datapipelines.result.extended-enabled" to "true",
                "datapipelines.result.retention.short" to "600",
                "datapipelines.result.retention.standard" to "1800",
                "datapipelines.result.retention.long" to "43200",
                "datapipelines.result.retention.extended" to "172800",
                "datapipelines.result.workspace-budgets.default.max-bytes" to "536870912",
                "datapipelines.result.workspace-budgets.default.max-concurrent-fills" to "4",
                "datapipelines.result.workspace-budgets.default.max-results" to "128",
                "datapipelines.result.workspace-budgets.[$workspaceId].max-bytes" to "1073741824",
                "datapipelines.result.workspace-budgets.[$workspaceId].max-concurrent-fills" to "6",
                "datapipelines.result.workspace-budgets.[$workspaceId].max-results" to "256",
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].data-class" to "approved_reporting",
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].allowed-profiles[0]" to "SHORT",
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].allowed-profiles[1]" to "LONG",
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].allowed-profiles[2]" to "EXTENDED",
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].body-hash" to bodyHash,
                "datapipelines.result.retention-bindings.[$workspaceId].[$pipelineName].expires-at" to expiresAt,
            )

        val bound = bind(props)
        val config = bound.toResultConfig()

        config.extendedEnabled shouldBe true
        config.retentionDurations shouldBe
            mapOf(
                ResultRetentionProfile.SHORT to 600L,
                ResultRetentionProfile.STANDARD to 1800L,
                ResultRetentionProfile.LONG to 43_200L,
                ResultRetentionProfile.EXTENDED to 172_800L,
            )
        config.budgetFor(workspaceId).maxBytes shouldBe 1_073_741_824L
        config.budgetFor(UUID.randomUUID()).maxBytes shouldBe 536_870_912L

        val workspaceBindings = config.retentionBindings[workspaceId]!!
        workspaceBindings shouldContainKey pipelineName
        val binding = workspaceBindings.getValue(pipelineName)
        binding.dataClass shouldBe "approved_reporting"
        binding.allowedProfiles shouldBe
            setOf(
                ResultRetentionProfile.SHORT,
                ResultRetentionProfile.LONG,
                ResultRetentionProfile.EXTENDED,
            )
        binding.bodyHash shouldBe bodyHash
        binding.expiresAt shouldBe Instant.parse(expiresAt)
    }

    @Test
    fun `default properties fall back to 4x max-size-bytes, 2 concurrent fills, 64 results`() {
        val config = ResultProperties().toResultConfig()
        val budget = config.budgetFor(UUID.randomUUID())

        config.extendedEnabled shouldBe false
        config.retentionDurations shouldBe ResultConfig.DEFAULT_RETENTION_DURATIONS
        budget.maxBytes shouldBe 4L * 104_857_600L
        budget.maxConcurrentFills shouldBe 2
        budget.maxResults shouldBe 64
    }

    @Test
    fun `stock limits are a 1000-row page, a 100000-row page ceiling and a 104857600-byte result`() {
        val config = ResultProperties().toResultConfig()

        config.pageSizeRows shouldBe 1_000
        config.pageMaxRows shouldBe 100_000
        config.maxSizeBytes shouldBe 104_857_600L
        config.effectiveLimit(null) shouldBe 1_000
        config.effectiveLimit(250_000) shouldBe 100_000
    }

    @Test
    fun `non-increasing retention durations are rejected`() {
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.retention.short" to "3600",
                    "datapipelines.result.retention.standard" to "3600",
                    "datapipelines.result.retention.long" to "86400",
                    "datapipelines.result.retention.extended" to "604800",
                ),
            )
        }
    }

    @Test
    fun `max-size-bytes overflowing default 4x workspace budget is rejected`() {
        val overflow = (Long.MAX_VALUE / 4L) + 1L
        shouldThrow<IllegalArgumentException> {
            ResultProperties(maxSizeBytes = overflow)
        }
    }

    @Test
    fun `missing workspace budget leaf, invalid workspace key, and bad binding fields are rejected`() {
        val workspaceId = UUID.randomUUID().toString()
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.workspace-budgets.default.max-bytes" to "1024",
                    "datapipelines.result.workspace-budgets.default.max-concurrent-fills" to "2",
                ),
            )
        }
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.workspace-budgets.not-a-uuid.max-bytes" to "1024",
                    "datapipelines.result.workspace-budgets.not-a-uuid.max-concurrent-fills" to "2",
                    "datapipelines.result.workspace-budgets.not-a-uuid.max-results" to "4",
                ),
            )
        }
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].data-class" to "   ",
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].allowed-profiles[0]" to "LONG",
                ),
            )
        }
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].data-class" to "reporting",
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].allowed-profiles[0]" to "long",
                ),
            )
        }
        shouldThrow<Exception> {
            bind(
                mapOf(
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].data-class" to "reporting",
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].allowed-profiles[0]" to "LONG",
                    "datapipelines.result.retention-bindings.[$workspaceId].[p1].expires-at" to "not-an-instant",
                ),
            )
        }
    }

    private fun bind(properties: Map<String, String>): ResultProperties =
        Binder(MapConfigurationPropertySource(properties))
            .bind("datapipelines.result", Bindable.of(ResultProperties::class.java))
            .get()
}
