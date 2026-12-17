package co.datapipelines.pipeline.release

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Compatibility projections for [ReleaseFamily] and [StoredReleaseRow] preserved for existing callers (P01a #1290). */
class ReleaseFamilyCompatibilityTest {
    @Test
    fun `fromWireOrNull resolves the six built-in release families and returns null for extensions`() {
        ReleaseFamily.entries.forEach { family ->
            ReleaseFamily.fromWireOrNull(family.wire) shouldBe family
        }
        ReleaseFamily.fromWireOrNull("promotion_test_composite") shouldBe null
        ReleaseFamily.fromWireOrNull("schedule") shouldBe null
        ReleaseFamily.fromWireOrNull("datasource") shouldBe null
    }

    @Test
    fun `stored release row defaults keyComponents to id while supporting composite keys`() {
        val single =
            StoredReleaseRow(
                id = "id-1",
                name = "acme/p",
                displayName = "P",
                newestVersion = 2,
                newestHash = "a".repeat(64),
                pointer = StoredReleaseRow.POINTER_RELEASE,
                currentVersion = 2,
            )
        single.keyComponents shouldContainExactly listOf("id-1")

        val composite =
            StoredReleaseRow(
                id = "GET /v1/orders",
                name = "GET /v1/orders",
                displayName = "GET /v1/orders",
                newestVersion = 1,
                newestHash = "b".repeat(64),
                pointer = StoredReleaseRow.POINTER_RELEASE,
                currentVersion = 1,
                keyComponents = listOf("/v1/orders", "GET"),
            )
        composite.keyComponents shouldContainExactly listOf("/v1/orders", "GET")
    }
}
