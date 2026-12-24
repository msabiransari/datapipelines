package co.datapipelines.web.authapi

import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.SameOriginGuard
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.web.api.ApiExceptionHandler
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.Called
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpMethod
import org.springframework.http.MediaType
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.content
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.header
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath
import org.springframework.test.web.servlet.result.MockMvcResultMatchers.status
import org.springframework.test.web.servlet.setup.MockMvcBuilders
import java.util.UUID

/** Runs the registry handlers through Spring's request converter and exception resolvers. */
class RegistryRequestLimitsWebTest {
    private val mapper = ObjectMapper()
    private val sameOriginGuard = SameOriginGuard(AuthProperties(baseUrl = ORIGIN), ClientAddressResolver(emptyList()))
    private val systemService = mockk<SystemAuthProviderService>()
    private val businessService = mockk<BusinessAuthRegistryService>()
    private val system = mvc(SystemAuthProvidersController(systemService, sameOriginGuard, mapper))
    private val business = mvc(object : AbstractBusinessAuthRegistryController(businessService, sameOriginGuard, mapper) {})

    private val mutations =
        mutations(system, "/api/system/v1/admin/auth/providers", SYSTEM_CODE) +
            listOf("provider-bindings", "clients", "services", "admissions", "tenant-bindings").flatMap { collection ->
                mutations(business, "/api/business/v1/admin/auth/$collection", BUSINESS_CODE)
            }

    @AfterEach
    fun noRegistryCommandRuns() {
        verify { listOf(systemService, businessService) wasNot Called }
    }

    @Test
    fun `every mutation refuses depth 101 through its local handler`() {
        forEachMutation { mutation ->
            listOf(deepObject(OVER_LIMIT), deepArray(OVER_LIMIT)).forEach { body ->
                expectBadRequest(mutation, body, "malformed_json") shouldContain "nesting depth"
            }
        }
    }

    @Test
    fun `every mutation reaches strict DTO binding at depth 100`() {
        forEachMutation { mutation ->
            expectBadRequest(mutation, deepObject(AT_LIMIT), mutation.dtoFailure) shouldNotContain "nesting depth"
        }
    }

    @Test
    fun `malformed bodies and unsupported media types never reflect the supplied value`() {
        forEachMutation { mutation ->
            val malformed = """{"client_secret":"$SENTINEL""""
            expectBadRequest(mutation, malformed, "malformed_json") shouldNotContain SENTINEL
            expectBadRequest(mutation, malformed, "malformed_json", MediaType.TEXT_PLAIN) shouldNotContain SENTINEL
        }
    }

    @Test
    fun `non-object roots and unknown fields receive the registry validation reason`() {
        forEachMutation { mutation ->
            listOf("[]", "\"str\"", "7", "true", """{"extra":1}""").forEach { body ->
                expectBadRequest(mutation, body, mutation.dtoFailure)
            }
            expectBadRequest(mutation, "null", mutation.missingBodyFailure ?: mutation.dtoFailure)
        }
    }

    @Test
    fun `empty revocations retain the registry missing body reason`() {
        forEachMutation { mutation ->
            mutation.missingBodyFailure?.let { reason ->
                expectBadRequest(mutation, null, reason)
                expectBadRequest(mutation, "", reason)
                expectBadRequest(mutation, "", reason, MediaType.TEXT_PLAIN)
            }
        }
    }

    private fun forEachMutation(check: (Mutation) -> Unit) {
        mutations.forEach { mutation ->
            withClue("${mutation.method} ${mutation.path}") {
                check(mutation)
            }
        }
    }

    private fun expectBadRequest(
        mutation: Mutation,
        body: String?,
        reason: String,
        mediaType: MediaType = MediaType.APPLICATION_JSON,
    ): String {
        val request =
            request(mutation.method, mutation.path)
                .header(HttpHeaders.ORIGIN, ORIGIN)
                .accept(MediaType.APPLICATION_JSON)
                .contentType(mediaType)
        body?.let { request.content(it) }
        return mutation.mvc
            .perform(request)
            .andExpect(status().isBadRequest)
            .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
            .andExpect(header().string(HttpHeaders.CACHE_CONTROL, "no-store"))
            .andExpect(jsonPath("$.error.code").value(mutation.code))
            .andExpect(jsonPath("$.error.details.reason").value(reason))
            .andReturn()
            .response.contentAsString
    }

    /**
     * The stand-alone MockMvc converter over a supplied Jackson 2 mapper. Framework 7 deprecates
     * `MappingJackson2HttpMessageConverter`; it is named in full inside this one suppressed fixture until
     * the Jackson 3 migration (#834).
     */
    @Suppress("DEPRECATION") // Boot 4 / Framework 7 deprecate the Jackson 2 types; kept until the Jackson 3 migration (#1378)
    private fun jackson2Converter(mapper: com.fasterxml.jackson.databind.ObjectMapper): HttpMessageConverter<*> =
        org.springframework.http.converter.json
            .MappingJackson2HttpMessageConverter(mapper)

    private fun mvc(controller: Any): MockMvc =
        MockMvcBuilders
            .standaloneSetup(controller)
            .setMessageConverters(jackson2Converter(RequestLimits.requestMapper(ObjectMapper())))
            .setControllerAdvice(ApiExceptionHandler())
            .build()

    private fun mutations(
        mvc: MockMvc,
        collection: String,
        code: String,
    ): List<Mutation> {
        val item = "$collection/${UUID.randomUUID()}"
        return listOf(
            Mutation(mvc, HttpMethod.POST, collection, code),
            Mutation(mvc, HttpMethod.PUT, item, code),
            Mutation(mvc, HttpMethod.DELETE, item, code),
        )
    }

    private fun deepArray(depth: Int): String = "[".repeat(depth) + "0" + "]".repeat(depth)

    private fun deepObject(depth: Int): String = """{"pad":${deepArray(depth - 1)}}"""

    private data class Mutation(
        val mvc: MockMvc,
        val method: HttpMethod,
        val path: String,
        val code: String,
    ) {
        val dtoFailure: String
            get() = if (method == HttpMethod.DELETE && code == BUSINESS_CODE) "invalid_revoke_body" else "invalid_json"

        val missingBodyFailure: String?
            get() =
                when {
                    method != HttpMethod.DELETE -> null
                    code == SYSTEM_CODE -> "missing_body"
                    else -> "invalid_revoke_body"
                }
    }

    private companion object {
        const val AT_LIMIT = 100
        const val OVER_LIMIT = 101
        const val ORIGIN = "https://dp.example.com"
        const val SYSTEM_CODE = "auth.provider.invalid_input"
        const val BUSINESS_CODE = "application.invalid_input"
        const val SENTINEL = "SENTINEL-DO-NOT-ECHO"
    }
}
