package co.datapipelines.web.authapi

import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.web.api.CorrelationId
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import org.slf4j.MDC
import org.springframework.http.HttpStatus
import java.util.UUID

/** A failed closure and its replay both expose the rejected receipt without a resource result. */
class RegistryHttpAnswersTest {
    @Test
    fun `a rejected receipt carries only the transition and its failure reason`() {
        val id = UUID.randomUUID()
        val first = RegistryCommandOutcome.Rejected(409, "resource.conflict", "transition_failed", "Transition failed", id)
        val repeat = RegistryCommandOutcome.Replayed("REJECTED", 409, id, result = null, reason = "transition_failed")
        val mapper = ObjectMapper()
        listOf(first, repeat).forEachIndexed { index, answer ->
            val response = RegistryHttpAnswers.respond(answer) { error("A rejected receipt carries no resource") }
            response.statusCode shouldBe HttpStatus.CONFLICT
            response.headers.cacheControl shouldBe "no-store"
            response.headers.getFirst(RegistryHttpAnswers.TRANSITION_PROOF_HEADER) shouldBe null
            val body = mapper.readTree(mapper.writeValueAsString(response.body)).path("data")
            body.get("transition_id").asText() shouldBe id.toString()
            body.get("reason").asText() shouldBe "transition_failed"
            body.get("replayed").asBoolean() shouldBe (index == 1)
            body.has("result") shouldBe false
        }
    }

    @Test
    fun `E1 - equal Rejected values serialize to equal status, headers, and body while distinct ones differ`() {
        val mapper = ObjectMapper()
        val first = RegistryCommandOutcome.Rejected(403, "application.not_allowed", "caller_not_authorized", "Not allowed")
        val second = RegistryCommandOutcome.Rejected(403, "application.not_allowed", "caller_not_authorized", "Not allowed")
        val otherReason = RegistryCommandOutcome.Rejected(403, "application.not_allowed", "other_reason", "Not allowed")
        val otherStatus = RegistryCommandOutcome.Rejected(404, "application.not_allowed", "caller_not_authorized", "Not allowed")

        MDC.put(CorrelationId.MDC_KEY, UUID.randomUUID().toString())
        try {
            val firstResp = RegistryHttpAnswers.respond(first) { error("No resource") }
            val secondResp = RegistryHttpAnswers.respond(second) { error("No resource") }
            val reasonResp = RegistryHttpAnswers.respond(otherReason) { error("No resource") }
            val statusResp = RegistryHttpAnswers.respond(otherStatus) { error("No resource") }

            firstResp.statusCode shouldBe secondResp.statusCode
            firstResp.headers shouldBe secondResp.headers
            mapper.writeValueAsString(firstResp.body) shouldBe mapper.writeValueAsString(secondResp.body)
            mapper.writeValueAsString(reasonResp.body) shouldNotBe mapper.writeValueAsString(firstResp.body)
            statusResp.statusCode shouldNotBe firstResp.statusCode
        } finally {
            MDC.remove(CorrelationId.MDC_KEY)
        }
    }
}
