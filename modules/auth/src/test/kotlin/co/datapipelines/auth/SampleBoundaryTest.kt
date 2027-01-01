package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.InsufficientAuthenticationException

class SampleBoundaryTest {
    private val id = "12121212-bbbb-ffff-9999-111111111111"
    private val path = "/pages-admin/$id/pages/$id/sample"
    private val writer = SampleStatusWriter { reply, status -> reply.status = status }

    @Test
    fun `only the normalized private sample GET can select the standalone writer`() {
        val cases =
            listOf(
                path to true,
                path.replace("pages-admin", "pages-%61dmin") to true,
                path.replaceFirst(id, "not-a-workspace") to false,
                path.replace("$id/sample", "1/sample") to false,
                "$path/" to false,
                "$path/more" to false,
                path.replace("/pages/", "/pages%2F") to false,
                "/error" to false,
            )
        for ((uri, expected) in cases) {
            val request = MockHttpServletRequest("GET", "/context$uri").apply { contextPath = "/context" }
            SecurityHeaders.markSample(request, writer)
            SecurityHeaders.isSample(request) shouldBe expected
        }
        val post = MockHttpServletRequest("POST", path)
        SecurityHeaders.markSample(post, writer)
        SecurityHeaders.isSample(post) shouldBe false
    }

    @Test
    fun `a private sample preserves the verified refusal and skips the parent policy on error dispatch`() {
        val request = MockHttpServletRequest("GET", path)
        val response = MockHttpServletResponse()
        SecurityHeaders.markSample(request, writer)
        request.setAttribute(AuthAttributes.AUTH_ERROR, AuthorizationUnavailableException())
        val entry = AuthEntryPoint(io.mockk.mockk())
        entry.commence(request, response, InsufficientAuthenticationException("No principal"))
        response.status shouldBe 503
        response.redirectedUrl shouldBe null
        request.requestURI = "/error"
        SecurityHeaders.cspWriters().forEach { it.writeHeaders(request, response) }
        response.containsHeader(SecurityHeaders.CSP_HEADER) shouldBe false
        val neighbor = MockHttpServletRequest("GET", "/error")
        SecurityHeaders.cspWriters().forEach { it.writeHeaders(neighbor, response) }
        response.getHeader(SecurityHeaders.CSP_HEADER) shouldBe SecurityHeaders.CSP_POLICY
    }
}
