package co.datapipelines.web.authapi

import co.datapipelines.application.registry.RegistryCommandOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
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
}
