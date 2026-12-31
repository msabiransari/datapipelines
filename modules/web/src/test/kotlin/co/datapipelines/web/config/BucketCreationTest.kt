package co.datapipelines.web.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration

/** #1391 — a store that is still starting is waited for, within a bound; every other refusal fails at once. */
class BucketCreationTest {
    private var sends = 0

    private fun create(
        bound: Duration,
        vararg answers: Int,
    ) = BucketCreation.create(bound, Duration.ofMillis(1)) { answers[minOf(sends++, answers.lastIndex)] }

    @Test
    fun `a store that answers 503 twice and then 200 gets its bucket on the third request`() {
        create(BucketCreation.BOUND, UNAVAILABLE, UNAVAILABLE, OK)

        sends shouldBe 3
    }

    @Test
    fun `a store that never stops answering 503 fails with the bound it was given`() {
        val failure = shouldThrow<IllegalStateException> { create(Duration.ofMillis(50), UNAVAILABLE) }

        failure.message shouldBe "bucket creation still answered 503 after 50 ms: the store did not finish starting"
        sends shouldBeGreaterThan 1
    }

    @Test
    fun `any other status fails on the first request`() {
        val failure = shouldThrow<IllegalStateException> { create(BucketCreation.BOUND, FORBIDDEN, OK) }

        failure.message shouldBe "bucket creation answered 403"
        sends shouldBe 1
    }

    private companion object {
        const val OK = 200
        const val FORBIDDEN = 403
        const val UNAVAILABLE = 503
    }
}
