package co.datapipelines.integration

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Order
import org.junit.jupiter.api.Test
import org.springframework.test.context.TestPropertySource

/**
 * #1136 at two streams a person and four a key — the record's row A20 and the walk's main body: one end user at the
 * limit does not refuse another behind the same key, the key's own limit, the "View as" member, a headerless key, two
 * keys of one issuer, and the callers who may not name an end user at all.
 */
@TestPropertySource(
    properties = ["datapipelines.sse.max-streams-per-end-user=2", "datapipelines.sse.max-streams-per-dashboard-key=4"],
)
class DashboardEndUserStreamCapE2eTest : EndUserStreamCapE2eBase("eucap") {
    @Test
    @Order(2)
    fun `A20 - one end user at the limit does not refuse another behind the same key, whatever the board reads`() {
        listOf(plainBoard, readingBoard).forEach { board ->
            hold(key(keyOne), ALICE, board)
            hold(key(keyOne), ALICE, board)
            awaitOpen(2)

            refused(refresh(key(keyOne), ALICE, board = board), "end_user", 2)

            hold(key(keyOne), BOB, board) // Bob's first, on the same key
            awaitOpen(3)
            drainStreams()
        }
    }

    @Test
    @Order(3)
    fun `a freed place admits the same person again, and a finished refresh names nobody in any frame`() {
        hold(key(keyOne), ALICE)
        hold(key(keyOne), ALICE)
        refused(refresh(key(keyOne), ALICE), "end_user", 2)
        drainStreams()

        repeat(2) { hold(key(keyOne), ALICE) } // the whole of it again, and no more
        refused(refresh(key(keyOne), ALICE), "end_user", 2)
        drainStreams()

        val finished = runQuick(key(keyOne), ALICE)
        withClue(finished.asString().take(EXCERPT)) {
            finished.statusCode shouldBe 200
            finished.asString() shouldContain "refresh_completed"
            finished.asString() shouldNotContain ALICE
        }
    }

    @Test
    @Order(4)
    fun `the key's limit refuses a fifth person - identified streams fill no per-user cap`() {
        listOf(ALICE, BOB, CAROL, DAVE).forEach { hold(key(keyOne), it) } // the per-user cap is two
        awaitOpen(4)
        countedPerUser(checkNotNull(keyOne.ownerId)) shouldBe 0

        refused(refresh(key(keyOne), EVE), "key", 4)
        refused(refresh(key(keyOne), ALICE), "key", 4) // one below her own limit: the key's all the same
    }

    @Test
    @Order(5)
    fun `a full person and a full key refuse as the person - a person with room as the key`() {
        listOf(ALICE, ALICE, BOB, CAROL).forEach { hold(key(keyOne), it) }
        awaitOpen(4)

        refused(refresh(key(keyOne), ALICE), "end_user", 2)
        refused(refresh(key(keyOne), BOB), "key", 4)
    }

    @Test
    @Order(6)
    fun `two keys one person issued hold a budget each - even for the same end user`() {
        listOf(keyOne, keyTwo).forEachIndexed { index, key ->
            listOf(ALICE, ALICE, BOB, CAROL).forEach { hold(key(key), it) }
            awaitOpen(4 * (index + 1))
            refused(refresh(key(key), ALICE), "end_user", 2)
            refused(refresh(key(key), DAVE), "key", 4)
        }
    }

    @Test
    @Order(7)
    fun `a key that names nobody has the per-user cap, beside the identified streams it also holds`() {
        repeat(2) { hold(key(keyOne), null) }
        awaitOpen(2)
        refused(refresh(key(keyOne)), "user", 2)

        listOf(ALICE, BOB, CAROL, DAVE).forEach { hold(key(keyOne), it) } // all four of the key's identified places
        awaitOpen(6)
        refused(refresh(key(keyOne), EVE), "key", 4)
        refused(refresh(key(keyOne)), "user", 2)
        // At the full per-user cap a header with a bad value is still the cap's refusal.
        refused(refresh(key(keyOne), "bad value"), "user", 2)
    }

    @Test
    @Order(8)
    fun `a View as member at both limits is refused as the person - a fresh person as the member`() {
        val before = viewAsAudits()
        repeat(2) { hold(session(author), ALICE) }
        awaitOpen(2)

        refused(refresh(session(author), ALICE), "end_user", 2)
        refused(refresh(session(author), CAROL), "user", 2)
        refused(refresh(session(author), "bad value"), "user", 2)
        refused(refresh(session(author)), "user", 2)

        // Two starts on a plain board, two rows; four refusals, none.
        viewAsAudits() shouldBe before + listOf(ALICE, ALICE)
    }

    @Test
    @Order(9)
    fun `a View as member's refresh and execution share the per-user cap`() {
        val before = viewAsAudits()
        holdExecution(author)
        hold(session(author), ALICE)

        refused(refresh(session(author), BOB), "user", 2)

        viewAsAudits() shouldBe before + ALICE
    }

    @Test
    @Order(10)
    fun `a dashboard key's streams leave no View as row`() {
        val before = viewAsAudits()
        hold(key(keyOne), ALICE)
        awaitOpen(1)
        viewAsAudits() shouldBe before
    }

    @Test
    @Order(11)
    fun `with room to spare a caller who may not name an end user, or names one badly, opens nothing`() {
        val answers =
            listOf(
                refresh(session(viewer), ALICE) to (403 to "caller_may_not_send"),
                refresh(session(viewer), "bad value") to (403 to "caller_may_not_send"),
                refresh(key(keyOne), "bad value") to (400 to "bad_character"),
                refresh(key(keyOne), ALICE, BOB) to (400 to "repeated"),
                refresh(session(author), ALICE, BOB) to (400 to "repeated"),
            )
        answers.forEach { (response, expected) ->
            withClue(response.asString().take(EXCERPT)) {
                response.statusCode shouldBe expected.first
                response.jsonPath().getString("error.code") shouldBe "dashboard.end_user.refused"
                response.jsonPath().getMap<String, Any?>("error.details") shouldBe mapOf("reason" to expected.second)
                response.asString() shouldNotContain ALICE
            }
        }
        openStreams() shouldBe 0 // and [drainStreams] proves no pending start and no marker
    }
}
