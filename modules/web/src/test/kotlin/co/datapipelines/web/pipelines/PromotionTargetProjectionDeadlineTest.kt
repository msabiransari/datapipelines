package co.datapipelines.web.pipelines

import co.datapipelines.auth.PromotionProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionPlanDeadline.Phase
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeInRange
import io.kotest.matchers.shouldBe
import io.mockk.Called
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.UUID

/**
 * What a press does with the rows the TARGET chose to send (#1290 P01a, D5): a target in the wrong posture is refused before
 * one of them is converted, and their conversion is planning work the press's own deadline ends — before any source read.
 */
class PromotionTargetProjectionDeadlineTest {
    private val client = mockk<PromotionTargetClient>()
    private val sourceReads = mockk<PromotionSourceReads>()
    private var now = Instant.parse("2026-12-16T00:00:00Z")

    private val clock =
        object : Clock() {
            override fun getZone(): ZoneId = ZoneOffset.UTC

            override fun withZone(zone: ZoneId): Clock = this

            override fun instant(): Instant = now
        }

    @AfterEach
    fun releaseMocks() = clearMocks(client, sourceReads)

    @Test
    fun `an authoring target of a thousand rows is refused without converting one`() {
        val rows = Rows()

        val refused = press(inventory(authoring = true, count = 1_000), rows)

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING
        rows.converted shouldBe 0L
        verify { sourceReads wasNot Called }
    }

    @Test
    fun `an older target of a thousand rows is refused without converting one`() {
        val rows = Rows()

        val refused = press(inventory(authoring = false, count = 1_000).copy(envelopeVersion = 0), rows)

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        rows.converted shouldBe 0L
        verify { sourceReads wasNot Called }
    }

    @Test
    fun `the deadline ends the conversion of the target's rows before the source is read`() {
        val count = 1_000
        val rows = Rows { now = now.plus(Duration.ofSeconds(DEADLINE_SECONDS + 1L)) }

        val refused = press(inventory(authoring = false, count = count), rows)

        refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED
        refused.details shouldBe mapOf("limit" to "plan_deadline_seconds", "maximum" to DEADLINE_SECONDS)
        withClue("the conversion stopped within one clock-read interval of $count rows") {
            rows.converted shouldBeInRange 1L..PromotionPlanDeadline.INTERVAL.toLong()
        }
        verify { sourceReads wasNot Called }
    }

    /** Counts the converted rows; [onFirst] runs when the first one is. */
    private class Rows(
        private val onFirst: () -> Unit = {},
    ) : PromotionPlanDeadline.Observer {
        var converted = 0L

        override fun visited(
            phase: Phase,
            units: Long,
        ) {
            if (phase != Phase.ROWS) return
            converted = units
            if (units == 1L) onFirst()
        }
    }

    private fun press(
        inventory: PromotionWire.Inventory,
        rows: Rows,
    ): ApiException {
        every { client.inventory("acme") } returns inventory
        every { client.invalidate("acme") } returns Unit
        every { client.targetBaseUrl } returns "https://uat.example"
        val service =
            PromotionService(
                client = client,
                promotionProperties =
                    PromotionProperties(
                        target = PromotionProperties.Target("https://uat.example", "dpk_x.y"),
                        planDeadlineSeconds = DEADLINE_SECONDS,
                    ),
                deploymentName = "dev",
                views = mockk(),
                sourceReads = sourceReads,
                payloads = mockk(),
                clock = clock,
                planningObserver = rows,
            )
        return shouldThrow<ApiException> {
            service.promote(
                UUID.randomUUID(),
                "acme",
                UUID.randomUUID(),
                false,
                emptyList(),
                emptyList(),
                listOf("acme/orders"),
                emptyList(),
                emptyList(),
                emptyList(),
            )
        }
    }

    /** Half the rows are pipelines and half are API routes, so both conversions are inside the count. */
    private fun inventory(
        authoring: Boolean,
        count: Int,
    ) = PromotionWire.Inventory(
        envelopeVersion = PromotionWire.ENVELOPE_VERSION,
        deployment = "uat",
        authoringEnabled = authoring,
        workspace = "acme",
        families =
            linkedMapOf(
                "pipeline" to
                    PromotionWire.FamilyInventory(
                        storedReleases =
                            (1..count / 2).map {
                                PromotionWire.StoredRelease(
                                    identity = listOf(UUID(0, it.toLong()).toString()),
                                    name = "acme/p$it",
                                    version = 1,
                                    bodyHash = HASH,
                                    formatVersion = 1,
                                    visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                                    currentVersion = 1,
                                    pointerState = PromotionWire.POINTER_RELEASED,
                                )
                            },
                    ),
                "api_endpoint" to
                    PromotionWire.FamilyInventory(
                        storedReleases =
                            (1..count / 2).map {
                                PromotionWire.StoredRelease(
                                    identity = listOf("/acme/v1/r$it", "GET"),
                                    name = "/acme/v1/r$it",
                                    version = 1,
                                    bodyHash = HASH,
                                    formatVersion = 1,
                                    visibility = PromotionWire.VISIBILITY_ELIGIBLE,
                                    currentVersion = 1,
                                    pointerState = PromotionWire.POINTER_RELEASED,
                                )
                            },
                    ),
            ),
    )

    private companion object {
        const val DEADLINE_SECONDS = 20
        val HASH = "a".repeat(64)
    }
}
