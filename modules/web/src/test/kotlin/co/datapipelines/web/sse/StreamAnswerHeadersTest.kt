package co.datapipelines.web.sse

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse

/**
 * D9 of the dashboard-embedding design record: every stream answer carries `Cache-Control: no-store, no-transform` and
 * `X-Accel-Buffering: no`, so a hop in front does not hold the frames to compress them. The values here are the LITERAL
 * contract, not [StreamAnswerHeaders]' constants: a constant that drifts from this text must fail this test (G2).
 */
class StreamAnswerHeadersTest {
    @Test
    fun `applyTo sets exactly the two stream headers, with exactly the two values`() {
        val response = MockHttpServletResponse()

        StreamAnswerHeaders.applyTo(response)

        response.getHeader("Cache-Control") shouldBe "no-store, no-transform"
        response.getHeader("X-Accel-Buffering") shouldBe "no"
        response.headerNames.toSet() shouldBe setOf("Cache-Control", "X-Accel-Buffering")
    }

    @Test
    fun `calling it twice leaves one value each`() {
        val response = MockHttpServletResponse()

        StreamAnswerHeaders.applyTo(response)
        StreamAnswerHeaders.applyTo(response)

        response.getHeaders("Cache-Control").toList() shouldBe listOf("no-store, no-transform")
        response.getHeaders("X-Accel-Buffering").toList() shouldBe listOf("no")
    }
}
