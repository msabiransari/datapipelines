package co.datapipelines.integration

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource

/**
 * #1136 at ONE stream a person and four a key, over the per-user cap of two — the brief's first fixture: the old cap
 * refuses nobody behind an identified key, and the two new ones refuse exactly who they say.
 */
@TestPropertySource(
    properties = ["datapipelines.sse.max-streams-per-end-user=1", "datapipelines.sse.max-streams-per-dashboard-key=4"],
)
class DashboardEndUserStreamCapOnePersonE2eTest : EndUserStreamCapE2eBase("eucapone") {
    @Test
    @Order(2)
    fun `four people open a stream each on one key, the third and fourth above the old cap - a fifth is refused as the key`() {
        listOf(ALICE, BOB, CAROL, DAVE).forEachIndexed { index, person ->
            hold(key(keyOne), person)
            awaitOpen(index + 1)
        }

        refused(refresh(key(keyOne), EVE), "key", 4)
        refused(refresh(key(keyOne), ALICE), "end_user", 1) // the same full key: the person's scope is first
        refused(refresh(key(keyOne), DAVE), "end_user", 1)
    }

    @Test
    @Order(3)
    fun `a View as member with one stream for each of two people - the first again is the person's, a third the member's`() {
        val before = viewAsAudits()
        hold(session(author), ALICE)
        hold(session(author), BOB)
        awaitOpen(2)

        refused(refresh(session(author), ALICE), "end_user", 1)
        refused(refresh(session(author), CAROL), "user", 2)

        viewAsAudits() shouldBe before + listOf(ALICE, BOB)
    }
}
