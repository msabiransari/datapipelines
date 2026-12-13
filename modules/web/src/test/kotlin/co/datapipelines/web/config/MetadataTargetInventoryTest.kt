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
                "event=datasource.metadata_target_conflicts total=2",
            )
    }

    @Test
    fun `every refused datasource in a large list is reported once, with the total at the end`() {
        val conflicts = (1..250).map { MetadataTargetConflict("d$it", MetadataTargetReason.TARGET) }
        val said = report(conflicts)

        said.size shouldBe 251
        val itemLines = said.dropLast(1)
        itemLines.size shouldBe 250
        itemLines[100] shouldBe "event=datasource.metadata_target_conflict name=d101 reason=target code=$CODE"
        itemLines[249] shouldBe "event=datasource.metadata_target_conflict name=d250 reason=target code=$CODE"
        (1..250).forEach { i ->
            val expected = "event=datasource.metadata_target_conflict name=d$i reason=target code=$CODE"
            itemLines.count { it == expected } shouldBe 1
        }
        said.last() shouldBe "event=datasource.metadata_target_conflicts total=250"
    }

    @Test
    fun `a name that needs escaping or cutting is escaped and cut, and an already-escaped name stays intact`() {
        val overlong = "x".repeat(200)
        val said =
            report(
                listOf(
                    MetadataTargetConflict("bad\nname=forged", MetadataTargetReason.TARGET),
                    MetadataTargetConflict(overlong, MetadataTargetReason.LOGIN),
                    MetadataTargetConflict("already\\u000aescaped", MetadataTargetReason.TARGET),
                ),
            )

        said shouldBe
            listOf(
                "event=datasource.metadata_target_conflict name=bad\\u000aname\\u003dforged reason=target code=$CODE",
                "event=datasource.metadata_target_conflict name=${"x".repeat(128)} reason=login code=$CODE",
                "event=datasource.metadata_target_conflict name=already\\u000aescaped reason=target code=$CODE",
                "event=datasource.metadata_target_conflicts total=3",
            )
    }

    private companion object {
        const val CODE = "datasource.validation.metadata_target_forbidden"
    }
}
