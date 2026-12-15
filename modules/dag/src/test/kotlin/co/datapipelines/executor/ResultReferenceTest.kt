package co.datapipelines.executor

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/** #1288 A.2 — the two locator forms, byte for byte, and everything that is neither. */
class ResultReferenceTest {
    private val id = UUID.fromString("0a1b2c3d-0000-4000-8000-00000000000f")
    private val digest = ResultDigest("ab".repeat(32))

    @Test
    fun `an execution's own content keeps the unbraced key every stored result already has`() {
        val own = ResultReference.ExecutionSpecific(id)

        own.locator shouldBe "dp:result:0a1b2c3d-0000-4000-8000-00000000000f"
        own.contentId shouldBe id
        own.kind shouldBe ResultReferenceKind.EXECUTION_SPECIFIC
        ResultReference.parse(own.locator) shouldBe own
    }

    @Test
    fun `a fill and its slot's pointer share one hash tag, and the fill is charged under its own id`() {
        val fill = ResultReference.Reusable(digest, id)

        fill.locator shouldBe "dp:cache:{${"ab".repeat(32)}}:0a1b2c3d-0000-4000-8000-00000000000f"
        ResultReference.currentPointer(digest) shouldBe "dp:cache:{${"ab".repeat(32)}}:current"
        fill.contentId shouldBe id
        fill.kind shouldBe ResultReferenceKind.REUSABLE
        ResultReference.parse(fill.locator) shouldBe fill
    }

    @Test
    fun `only a whole locator parses`() {
        val hex = digest.hex
        val refused =
            listOf(
                "",
                "dp:result:",
                "dp:result:$id:rows",
                "dp:result:${id.toString().uppercase()}",
                // UUID.fromString accepts this shortened form; the canonical check does not.
                "dp:result:a1b2c3d-0-4000-8000-f",
                "dp:other:$id",
                " dp:result:$id",
                "dp:cache:$hex:$id",
                "dp:cache:{$hex}:current",
                "dp:cache:{$hex}:$id:meta",
                "dp:cache:{$hex}:$id\n",
                "dp:cache:{${hex.dropLast(1)}}:$id",
                "dp:cache:{${hex.uppercase()}}:$id",
                "dp:cache:{$hex}:${id.toString().uppercase()}",
            )

        refused.forEach { locator -> withClue("'$locator'") { shouldThrow<IllegalArgumentException> { ResultReference.parse(locator) } } }
    }

    @Test
    fun `a digest is 64 lowercase hexadecimal characters and nothing else`() {
        listOf("", "ab".repeat(31), "ab".repeat(33), "AB".repeat(32), "zz".repeat(32)).forEach { text ->
            withClue("'$text'") { shouldThrow<IllegalArgumentException> { ResultDigest(text) } }
        }
    }
}
