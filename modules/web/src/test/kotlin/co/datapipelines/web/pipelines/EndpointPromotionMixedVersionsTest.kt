package co.datapipelines.web.pipelines

import co.datapipelines.pipeline.PipelineJson
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * #1153, level 2 — what this build still writes for a sender older than #523 (the brief's mixed-versions table; rest-api
 * §18.1). Since level 2 a sender reads the inventory's `promotion_steps` level, never the capability object (R10), so the
 * cases that read capabilities, and the frozen copies of the predecessor's capability object and endpoint entry, left
 * with the code they read; `PromotionWireVersionsTest` proves the level-2 pairs. ONE case stays: the inventory's
 * `endpoint_capabilities` is written byte for byte as the build before level 2 wrote it.
 *
 * Writing uses the mapper the sender's target client writes with ([PipelineJson.objectMapper]).
 */
class EndpointPromotionMixedVersionsTest {
    private val writer = PipelineJson.objectMapper()

    @Test
    fun `this build's capabilities are exactly methods, exact pin and body modes`() {
        val written =
            writer.writeValueAsString(
                co.datapipelines.application.promotion.BuiltInPromotableFamilies.API_ENDPOINT.transportCapabilities,
            )

        writer
            .readTree(written)
            .fieldNames()
            .asSequence()
            .toSet() shouldBe setOf("methods", "exact_pin", "request_body_modes")
        written shouldBe
            """{"methods":["GET","POST","PUT","DELETE"],"exact_pin":true,"request_body_modes":["none","optional","required"]}"""
    }
}
