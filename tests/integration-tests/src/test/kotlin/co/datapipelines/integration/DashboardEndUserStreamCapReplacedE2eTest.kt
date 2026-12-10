package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource

/**
 * #1136 with the per-user cap of two BELOW both new limits (three a person, five a key): the old cap is REPLACED for a
 * key that names its people, and still holds for a key that names nobody and for a "View as" member.
 */
@TestPropertySource(
    properties = ["datapipelines.sse.max-streams-per-end-user=3", "datapipelines.sse.max-streams-per-dashboard-key=5"],
)
class DashboardEndUserStreamCapReplacedE2eTest : EndUserStreamCapE2eBase("eucaplow") {
    @Test
    @Order(2)
    fun `one person holds three streams and the key five - the old cap of two refuses neither`() {
        repeat(3) { hold(key(keyOne), ALICE) }
        awaitOpen(3)
        refused(refresh(key(keyOne), ALICE), "end_user", 3)

        repeat(2) { hold(key(keyOne), BOB) }
        awaitOpen(5)
        refused(refresh(key(keyOne), BOB), "key", 5)

        hold(key(keyTwo), ALICE) // the issuer's other key is untouched by it
        awaitOpen(6)
    }

    @Test
    @Order(3)
    fun `a key that names nobody still has the old cap`() {
        repeat(2) { hold(key(keyOne), null) }
        awaitOpen(2)

        refused(refresh(key(keyOne)), "user", 2)
        hold(key(keyOne), ALICE) // naming somebody is the key's other budget
        awaitOpen(3)
    }

    @Test
    @Order(4)
    fun `a View as member still has the old cap, below their person's limit`() {
        val before = viewAsAudits()
        repeat(2) { hold(session(author), ALICE) }
        awaitOpen(2)

        refused(refresh(session(author), ALICE), "user", 2)

        viewAsAudits() shouldBe before + listOf(ALICE, ALICE)
    }
}
