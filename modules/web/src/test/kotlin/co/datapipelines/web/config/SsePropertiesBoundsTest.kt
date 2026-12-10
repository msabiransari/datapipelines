package co.datapipelines.web.config

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration

/**
 * The bounds of the two dashboard-stream budgets (#1136, configuration §3.6): both endpoints are accepted, the value
 * beyond each is refused naming its setting, and a deployment that sets one does not start.
 */
class SsePropertiesBoundsTest {
    @Test
    fun `an end user's limit is 1 to 1000`() {
        listOf(1, 1_000).forEach { SseProperties(maxStreamsPerEndUser = it).maxStreamsPerEndUser shouldBe it }
        listOf(0, 1_001).forEach { value ->
            shouldThrow<IllegalArgumentException> { SseProperties(maxStreamsPerEndUser = value) }.message shouldBe
                "$PERSON must be in 1..1000; got $value"
        }
    }

    @Test
    fun `a dashboard key's limit is 1 to 100000`() {
        listOf(1, 100_000).forEach { SseProperties(maxStreamsPerDashboardKey = it).maxStreamsPerDashboardKey shouldBe it }
        listOf(0, 100_001).forEach { value ->
            shouldThrow<IllegalArgumentException> { SseProperties(maxStreamsPerDashboardKey = value) }.message shouldBe
                "$KEY must be in 1..100000; got $value"
        }
    }

    @Test
    fun `a deployment whose setting is out of bounds does not start - one at its endpoints does`() {
        val context = ApplicationContextRunner().withUserConfiguration(SseSettings::class.java)
        listOf("$PERSON=0", "$PERSON=1001", "$KEY=0", "$KEY=100001").forEach { setting ->
            context.withPropertyValues(setting).run {
                withClue(setting) {
                    val failure = it.startupFailure.shouldNotBeNull()
                    generateSequence<Throwable>(failure) { cause -> cause.cause }.last().message.shouldNotBeNull() shouldContain
                        setting.substringBefore('=')
                }
            }
        }
        context.withPropertyValues("$PERSON=1000", "$KEY=100000").run {
            it.startupFailure shouldBe null
            it.getBean(SseProperties::class.java) shouldBe SseProperties(maxStreamsPerEndUser = 1_000, maxStreamsPerDashboardKey = 100_000)
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(SseProperties::class)
    private class SseSettings

    private companion object {
        const val PERSON = "datapipelines.sse.max-streams-per-end-user"
        const val KEY = "datapipelines.sse.max-streams-per-dashboard-key"
    }
}
