package co.datapipelines.web.config

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.MetadataTargetConflict
import co.datapipelines.datasources.MetadataTargetReason
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.matchers.shouldBe
import io.mockk.confirmVerified
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory

/** [MetadataTargetInventory] (#1236): what start-up says about saved datasources it will refuse, and that it only says it. */
class MetadataTargetInventoryTest {
    private val registry = mockk<DatasourceRegistry>()
    private val logs = SnapshotListAppender()
    private val logger = LoggerFactory.getLogger(MetadataTargetInventory::class.java) as Logger

    @BeforeEach
    fun capture() {
        logs.start()
        logger.addAppender(logs)
    }

    @AfterEach
    fun release() {
        logger.detachAppender(logs)
    }

    private fun report(conflicts: List<MetadataTargetConflict>): List<String> {
        every { registry.metadataTargetConflicts() } returns conflicts
        MetadataTargetInventory(registry).afterSingletonsInstantiated()
        // Asked for the list and nothing else: no row is opened, tested or read.
        verify(exactly = 1) { registry.metadataTargetConflicts() }
        confirmVerified(registry)
        logs.events().all { it.level == Level.WARN } shouldBe true
        return logs.events().map { it.formattedMessage }
    }

    @Test
    fun `an installation with nothing to report says nothing`() {
        report(emptyList()) shouldBe emptyList()
    }

    @Test
    fun `each refused datasource is named with its reason, and then the total`() {
        report(
            listOf(
                MetadataTargetConflict("old-copy", MetadataTargetReason.TARGET),
                MetadataTargetConflict("app-login", MetadataTargetReason.LOGIN),
            ),
        ) shouldBe
            listOf(
                "event=datasource.metadata_target_conflict name=old-copy reason=target code=$CODE",
                "event=datasource.metadata_target_conflict name=app-login reason=login code=$CODE",
                "event=datasource.metadata_target_conflicts total=2 logged=2",
            )
    }

    @Test
    fun `a long list is cut, and says so`() {
        val said = report((1..250).map { MetadataTargetConflict("d$it", MetadataTargetReason.TARGET) })

        said.size shouldBe 101
        said.last() shouldBe "event=datasource.metadata_target_conflicts total=250 logged=100"
    }

    private companion object {
        const val CODE = "datasource.validation.metadata_target_forbidden"
    }
}
