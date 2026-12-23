package co.datapipelines.application.registry

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.Base64
import java.util.UUID

/**
 * #1338 entry cursors: a cursor decodes only for the list and item it was issued for, carries only a canonical row id,
 * and a page of 51 fetched rows answers 50 items and the cursor of the 50th.
 */
class EntryCursorsTest {
    private val scope = UUID.randomUUID()
    private val last = UUID.randomUUID()

    @Test
    fun `a cursor decodes only for its own list and item`() {
        val cursor = EntryCursors.encode(EntryCursors.APPROVALS, scope, last)
        EntryCursors.decode(cursor, EntryCursors.APPROVALS, scope) shouldBe EntryCursors.Decoded.After(last)
        EntryCursors.decode(null, EntryCursors.APPROVALS, scope) shouldBe EntryCursors.Decoded.First

        EntryCursors.decode(cursor, EntryCursors.ENTRIES, scope) shouldBe EntryCursors.Decoded.Invalid
        EntryCursors.decode(cursor, EntryCursors.APPROVALS, UUID.randomUUID()) shouldBe EntryCursors.Decoded.Invalid
    }

    @Test
    fun `a cursor that is empty, too long, not base64, malformed or not canonical is invalid`() {
        val invalid =
            listOf(
                "",
                "A".repeat(EntryCursors.MAX_LENGTH + 1),
                "not*base64!",
                encoded("v1|approvals|$scope"),
                encoded("v2|approvals|$scope|$last"),
                encoded("v1|approvals|$scope|$last|extra"),
                encoded("v1|approvals|$scope|not-a-uuid"),
                encoded("v1|approvals|$scope|${last.toString().uppercase()}"),
            )
        invalid.forEach { EntryCursors.decode(it, EntryCursors.APPROVALS, scope) shouldBe EntryCursors.Decoded.Invalid }
    }

    @Test
    fun `a page answers at most fifty items and names the next cursor only when more rows were fetched`() {
        val ids = List(EntryCursors.PAGE_SIZE + 1) { UUID.randomUUID() }
        val full = EntryCursors.page(ids, EntryCursors.ENTRIES, scope, { it }, { it.toString() })
        full.items.size shouldBe EntryCursors.PAGE_SIZE
        val next = full.nextCursor.shouldNotBeNull()
        EntryCursors.decode(next, EntryCursors.ENTRIES, scope) shouldBe EntryCursors.Decoded.After(ids[EntryCursors.PAGE_SIZE - 1])

        val short = EntryCursors.page(ids.take(2), EntryCursors.ENTRIES, scope, { it }, { it.toString() })
        short.items shouldBe ids.take(2).map(UUID::toString)
        short.nextCursor.shouldBeNull()
    }

    private fun encoded(text: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())
}
