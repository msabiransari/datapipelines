package co.datapipelines.authorization

import com.fasterxml.jackson.databind.JsonNode
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.Locale

class SettlementFixturesTest {
    private val fixtures = ContractJson.fixture("cases.json")

    @Test
    fun settlementIsBoundToOneCommand() {
        val admitted = fixtures.path("admissions").single()
        val receipts = fixtures.path("settlements").map(::receipt)
        assertEquals(3, receipts.map(SettlementReceipt::decisionId).toSet().size)
        val committed = receipts.single { it.outcome == SettlementOutcome.COMMITTED }
        val cancelled = receipts.single { it.outcome == SettlementOutcome.CANCELLED }
        assertEquals(admitted.path("decision_id").asText(), committed.decisionId)
        assertTrue(committed.agreesWithRetry(committed.copy()))
        assertFalse(committed.agreesWithRetry(committed.copy(commandDigest = "a".repeat(64))))
        assertFalse(committed.agreesWithRetry(committed.copy(receiptRef = "different-reference")))
        assertFalse(cancelled.agreesWithRetry(committed.copy(decisionId = cancelled.decisionId)))
        assertNull(cancelled.receiptRef)
        assertThrows(IllegalArgumentException::class.java) { cancelled.copy(receiptRef = "unexpected-reference") }
    }

    @Test
    fun onlyCompletedTransitionsExchangeOnce() {
        val examples = fixtures.path("transitions")
        val pending = examples.first { it.path("status").asInt() == 202 }
        val id = pending.path("transition_id").asText()
        val expectedRevision = pending.path("expected_revision").asLong()
        val state = TransitionState(id, expectedRevision, TransitionStage.PENDING)
        assertEquals(pending.path("status").asInt(), state.request(expectedRevision, sameCommand = true))
        assertNull(state.exchange(expectedRevision))
        assertFalse(pending.path("credential_exchange").asBoolean())
        val conflicting = examples.first { it.path("status").asInt() == 409 }
        assertEquals(conflicting.path("status").asInt(), state.request(expectedRevision, sameCommand = false))

        val complete = state.copy(stage = TransitionStage.COMPLETED)
        assertEquals(200, complete.request(expectedRevision, sameCommand = true))
        assertFalse(complete.exchangeConsumed)
        assertNull(complete.exchange(expectedRevision + 1))
        val exchanged = requireNotNull(complete.exchange(expectedRevision))
        assertNull(exchanged.exchange(expectedRevision))
        val terminal = examples.filter { it.path("status").asInt() == 204 }
        assertEquals(setOf("session.logout", "acting.end"), terminal.map { it.path("operation").asText() }.toSet())
        assertTrue(terminal.none { it.path("credential_exchange").asBoolean() })
        val ended = state.copy(stage = TransitionStage.TERMINATED)
        assertEquals(204, ended.request(expectedRevision, sameCommand = true))
        assertNull(ended.exchange(expectedRevision))
    }

    @Test
    fun errorsMatchThePinnedEnvelope() {
        val errors =
            fixtures.path("errors").associate { row ->
                row
                    .path("body")
                    .path("error")
                    .path("code")
                    .asText() to row.path("status").asInt()
            }
        assertEquals(
            mapOf(
                "application.invalid_input" to 400,
                "application.invalid_token" to 401,
                "application.not_allowed" to 403,
                "application.not_found" to 404,
                "application.context_changed" to 409,
                "application.conflict" to 409,
                "application.too_large" to 413,
                "application.rate_limited" to 429,
                "application.internal" to 500,
                "application.unavailable" to 503,
                "result.expired" to 410,
            ),
            errors,
        )
    }

    private fun receipt(node: JsonNode) =
        SettlementReceipt(
            decisionId = node.path("decision_id").asText(),
            commandDigest = node.path("command_digest").asText(),
            outcome = SettlementOutcome.valueOf(node.path("outcome").asText().uppercase(Locale.ROOT)),
            receiptRef = node.path("receipt_ref").takeIf(JsonNode::isTextual)?.asText(),
        )
}
