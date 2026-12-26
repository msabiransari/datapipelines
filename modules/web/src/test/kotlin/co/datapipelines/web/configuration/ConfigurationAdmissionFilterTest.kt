package co.datapipelines.web.configuration

import co.datapipelines.auth.AuthErrorWriter
import co.datapipelines.auth.AuthProperties
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.CorrelationIdFilter
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.config.WebCorsConfiguration
import co.datapipelines.web.requestlimits.RequestBodyCapFilter
import com.fasterxml.jackson.databind.json.JsonMapper
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldStartWith
import org.junit.jupiter.api.Test
import org.springframework.mock.env.MockEnvironment
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.cors.UrlBasedCorsConfigurationSource

/** The latch at the door (#1365 L6): which requests pass, and which form the refusal takes. */
class ConfigurationAdmissionFilterTest {
    private val mapper = JsonMapper.builder().build()

    private fun run(
        latched: Boolean,
        method: String,
        path: String,
        accept: String? = null,
    ): Pair<MockHttpServletResponse, MockFilterChain> {
        val request = MockHttpServletRequest(method, path)
        accept?.let { request.addHeader("Accept", it) }
        val response = MockHttpServletResponse()
        val chain = MockFilterChain()
        ConfigurationAdmissionFilter({ latched }, AuthErrorWriter(mapper)).doFilter(request, response, chain)
        return response to chain
    }

    @Test
    fun `an open latch passes every request`() {
        for (path in listOf("/api/system/v1/admin/configuration/values", "/info", "/mcp", "/")) {
            val (response, chain) = run(latched = false, method = "POST", path = path)
            chain.request.shouldNotBeNull()
            response.status shouldBe 200
        }
    }

    @Test
    fun `only the two readiness probes pass a closed latch`() {
        for (path in listOf("/health", "/ready")) run(latched = true, method = "GET", path = path).second.request.shouldNotBeNull()
        val refused = listOf("HEAD" to "/health", "POST" to "/ready", "GET" to "/info", "GET" to "/health/", "OPTIONS" to "/api/v1/x")
        for ((method, path) in refused) {
            val (response, chain) = run(latched = true, method = method, path = path)
            chain.request.shouldBeNull()
            response.status shouldBe 503
            response.getHeader("Cache-Control") shouldBe "no-store"
        }
    }

    @Test
    fun `api and mcp paths get the configuration envelope for any accept`() {
        for (path in listOf("/api/system/v1/admin/configuration/status", "/api/v1/pipelines", "/mcp")) {
            for (accept in listOf(null, "text/html", "*/*", "application/json")) {
                val (response, _) = run(latched = true, method = "GET", path = path, accept = accept)
                response.status shouldBe 503
                response.contentType shouldStartWith "application/json"
                val error = mapper.readTree(response.contentAsString)["error"]
                error["code"].textValue() shouldBe PipelineErrorCodes.Configuration.UNAVAILABLE
                error["message"].textValue() shouldBe ConfigurationAdmissionFilter.UNAVAILABLE_MESSAGE
                error["user_message"].textValue() shouldBe ApiErrorCatalog.userMessageFor(PipelineErrorCodes.Configuration.UNAVAILABLE)
            }
        }
    }

    @Test
    fun `other paths get the page only when html is asked for with a positive quality`() {
        val html = listOf("text/html", "text/html;q=0.5, */*;q=0.1", "application/xhtml+xml, TEXT/HTML")
        val text = listOf(null, "*/*", "text/html;q=0", "text/*", "application/json", "text/html;q=bogus")
        for (accept in html) {
            run(latched = true, method = "GET", path = "/pipelines", accept = accept).first.contentType shouldStartWith
                "text/html"
        }
        for (accept in text) {
            run(latched = true, method = "GET", path = "/pipelines", accept = accept).first.contentType shouldStartWith
                "text/plain"
        }
    }

    @Test
    fun `the latch runs after the correlation id and before cors and the body cap`() {
        ConfigurationAdmissionFilter.ORDER shouldBe CorrelationIdFilter.ORDER + 1
        WebCorsConfiguration(AuthProperties()).corsFilterRegistration(UrlBasedCorsConfigurationSource(), MockEnvironment()).order shouldBe
            CorrelationIdFilter.ORDER + 2
        RequestBodyCapFilter.ORDER shouldBe CorrelationIdFilter.ORDER + 3
    }
}
