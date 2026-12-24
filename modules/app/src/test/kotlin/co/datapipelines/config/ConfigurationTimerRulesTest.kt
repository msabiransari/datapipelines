package co.datapipelines.config

import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.io.ClassPathResource
import org.springframework.mock.env.MockEnvironment

/** §7's configuration refresh timers (§3.38, #1363), in their own suite like the Redis rules. */
class ConfigurationTimerRulesTest {
    /** Each key with the snapshot that holds one raw text for it. */
    private val timers: Map<String, (String?) -> ConfigSnapshot> =
        mapOf(
            RECONCILE to { raw -> ConfigSnapshots.valid().copy(configurationReconcileSeconds = raw) },
            EXPIRY to { raw -> ConfigSnapshots.valid().copy(configurationExpirySeconds = raw) },
            POLL to { raw -> ConfigSnapshots.valid().copy(configurationPollSeconds = raw) },
            RETENTION to { raw -> ConfigSnapshots.valid().copy(configurationRetentionSeconds = raw) },
        )

    @Test
    fun `every text that is not a whole number of seconds of at least one is one violation that names its key`() {
        for ((key, snapshot) in timers) {
            for (raw in listOf("0", "-1", "", " ", "ten", "10s", "1.5", "PT10S", "2147483648")) {
                withClue("$key='$raw'") {
                    ConfigValidator.validate(snapshot(raw)).violations shouldContainExactly
                        listOf("$key '$raw' must be a whole number of seconds from 1 to 2147483647; §3.38.")
                }
            }
        }
    }

    @Test
    fun `the bounds pass, and an unset key takes its default`() {
        for ((key, snapshot) in timers) {
            val largest = if (key == RECONCILE) "10" else "2147483647"
            val smallest = if (key == EXPIRY) "30" else "1"
            for (raw in listOf(null, smallest, largest, " $largest ")) {
                withClue("$key='$raw'") { ConfigValidator.validate(snapshot(raw)).violations.shouldBeEmpty() }
            }
        }
    }

    @Test
    fun `a sample must outlast three reads, against the default of the key that is not set too`() {
        relation("10", "30").shouldBeEmpty()
        relation("7", "21").shouldBeEmpty()
        relation("10", "29") shouldContainExactly listOf("$EXPIRY (29) must be at least 3 times $RECONCILE (10); §3.38.")
        relation("11", null) shouldContainExactly listOf("$EXPIRY (30) must be at least 3 times $RECONCILE (11); §3.38.")
        relation(null, "29") shouldContainExactly listOf("$EXPIRY (29) must be at least 3 times $RECONCILE (10); §3.38.")
    }

    @Test
    fun `three times the largest period is compared without overflow`() {
        relation("2147483647", "2147483647") shouldContainExactly
            listOf("$EXPIRY (2147483647) must be at least 3 times $RECONCILE (2147483647); §3.38.")
        relation("715827882", "2147483646").shouldBeEmpty()
    }

    @Test
    fun `a refused text is not compared as well`() {
        relation("ten", "1").size shouldBe 1
        relation("10", "never").size shouldBe 1
    }

    @Test
    fun `the shipped keys read their environment names and pass their own rules`() {
        val shipped =
            YamlPropertySourceLoader().load("application", ClassPathResource("application.yml")).first()
        val environment = MockEnvironment()
        timers.keys.forEach { environment.setProperty(it, checkNotNull(shipped.getProperty(it)).toString()) }

        read(environment) shouldContainExactly listOf("10", "30", "5", "86400")
        val names = listOf("RECONCILE", "EXPIRY", "POLL", "RETENTION").map { "DATAPIPELINES_CONFIGURATION_${it}_SECONDS" }
        names.forEachIndexed { index, name -> environment.setProperty(name, "${index + 1}") }
        read(environment) shouldContainExactly listOf("1", "2", "3", "4")
    }

    private fun relation(
        reconcile: String?,
        expiry: String?,
    ): List<String> =
        ConfigValidator
            .validate(ConfigSnapshots.valid().copy(configurationReconcileSeconds = reconcile, configurationExpirySeconds = expiry))
            .violations

    private fun read(environment: MockEnvironment): List<String?> =
        with(ConfigValidator.snapshotFrom(environment)) {
            listOf(configurationReconcileSeconds, configurationExpirySeconds, configurationPollSeconds, configurationRetentionSeconds)
        }

    private companion object {
        const val RECONCILE = "datapipelines.configuration.reconcile-seconds"
        const val EXPIRY = "datapipelines.configuration.expiry-seconds"
        const val POLL = "datapipelines.configuration.poll-seconds"
        const val RETENTION = "datapipelines.configuration.retention-seconds"
    }
}
