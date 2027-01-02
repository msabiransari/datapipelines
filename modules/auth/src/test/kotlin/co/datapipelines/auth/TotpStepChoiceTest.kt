package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Duration
import java.time.Instant

/** #1394 — the code a test submits is still admitted by the real verifier when the submission is slow. */
class TotpStepChoiceTest {
    private val seed = TotpEngine.generateBase32Seed()

    /** The choice at [now], checked with the real verifier at the moment it is submitted and [TotpStepChoice.GUARD] later. */
    private fun admitted(
        now: Instant,
        lastAccepted: Long?,
    ): TotpStepChoice {
        val choice = TotpStepChoice.of(now, lastAccepted)
        val code = TotpEngine.codeAt(seed, choice.step)
        withClue("now=$now lastAccepted=$lastAccepted $choice") {
            choice.wait shouldBeLessThanOrEqualTo TotpStepChoice.GUARD
            TotpEngine.verify(seed, code, now + choice.wait, lastAccepted).shouldNotBeNull()
            TotpEngine.verify(seed, code, now + choice.wait + TotpStepChoice.GUARD, lastAccepted).shouldNotBeNull()
        }
        return choice
    }

    @Test
    fun `an unused factor early in a step gets the oldest admitted step at once`() {
        admitted(STEP_START + Duration.ofSeconds(1), lastAccepted = null) shouldBe TotpStepChoice(STEP - 1, Duration.ZERO)
    }

    @Test
    fun `an unused factor 100 ms before the step ends waits for the next step`() {
        val now = STEP_START + PERIOD - Duration.ofMillis(100)

        admitted(now, lastAccepted = null) shouldBe TotpStepChoice(STEP, Duration.ofMillis(100))
    }

    @Test
    fun `a factor that used the previous step gets the current one without a wait, also at the step's end`() {
        admitted(STEP_START + Duration.ofSeconds(1), STEP - 1) shouldBe TotpStepChoice(STEP, Duration.ZERO)
        admitted(STEP_START + PERIOD - Duration.ofMillis(100), STEP - 1) shouldBe TotpStepChoice(STEP, Duration.ZERO)
    }

    @Test
    fun `a factor that used the current step gets the next one without a wait`() {
        admitted(STEP_START + Duration.ofSeconds(1), STEP) shouldBe TotpStepChoice(STEP + 1, Duration.ZERO)
    }

    @Test
    fun `at every tenth of a second of a step, each factor that still has a step left gets an admitted code`() {
        val tenths = PERIOD.toMillis() / TENTH.toMillis()
        for (tenth in 0 until tenths) {
            for (lastAccepted in listOf(null, STEP - 2, STEP - 1, STEP)) {
                admitted(STEP_START + TENTH.multipliedBy(tenth), lastAccepted)
            }
        }
    }

    @Test
    fun `submission waits once for the boundary and remains valid through the guard`() {
        var now = STEP_START + PERIOD - TENTH
        val pauses = mutableListOf<Duration>()
        val step =
            TotpStepChoice.next(null, { now }) {
                pauses.add(it)
                now += it
            }
        pauses shouldBe listOf(TENTH)
        step shouldBe STEP
        val code = TotpEngine.codeAt(seed, step)
        TotpEngine.verify(seed, code, now) shouldBe step
        TotpEngine.verify(seed, code, now + TotpStepChoice.GUARD) shouldBe step
    }

    private companion object {
        val PERIOD: Duration = Duration.ofSeconds(TotpEngine.PERIOD_SECONDS)
        val TENTH: Duration = Duration.ofMillis(100)

        /** An arbitrary step and its first instant. */
        const val STEP = 60_000_000L
        val STEP_START: Instant = Instant.ofEpochSecond(STEP * TotpEngine.PERIOD_SECONDS)
    }
}
