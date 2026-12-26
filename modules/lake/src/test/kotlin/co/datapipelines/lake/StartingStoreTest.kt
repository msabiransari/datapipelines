package co.datapipelines.lake

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import software.amazon.awssdk.services.s3.model.S3Exception
import java.time.Duration

/** #1391 — the lake module's store is handed out once it takes a signed request; a refusal that is not a start fails at once. */
class StartingStoreTest {
    private var sends = 0

    /** A request whose n-th send fails with the n-th status of [refusals], and is accepted after the last one. */
    private fun refusing(vararg refusals: Int): () -> Unit =
        {
            val status = refusals.getOrNull(sends++)
            if (status != null) throw refusal(status)
        }

    private fun refusal(status: Int) =
        S3Exception
            .builder()
            .statusCode(status)
            .message("answered $status")
            .build()

    @Test
    fun `a store that answers 503 twice is waited for`() {
        StartingStore.awaitAccepting(pause = Duration.ofMillis(1), request = refusing(UNAVAILABLE, UNAVAILABLE))

        sends shouldBe 3
    }

    @Test
    fun `a store that never stops answering 503 fails with the bound it was given`() {
        val failure =
            shouldThrow<IllegalStateException> {
                StartingStore.awaitAccepting(Duration.ofMillis(50), Duration.ofMillis(1)) {
                    sends++
                    throw refusal(UNAVAILABLE)
                }
            }

        failure.message.orEmpty() shouldContain "still answered 503 after 50 ms"
        sends shouldBeGreaterThan 1
    }

    @Test
    fun `any other refusal is thrown on the first request`() {
        val failure = shouldThrow<S3Exception> { StartingStore.awaitAccepting(request = refusing(FORBIDDEN)) }

        failure.statusCode() shouldBe FORBIDDEN
        sends shouldBe 1
    }

    private companion object {
        const val FORBIDDEN = 403
        const val UNAVAILABLE = 503
    }
}
