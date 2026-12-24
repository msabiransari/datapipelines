package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.SettingReading.Result
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class ConfigurationStatusTest {
    private val rows = CommandMemory()
    private val fixture = CommandFixture(rows)
    private val build = fixture.build().start()
    private var found: List<ConfigurationInstance> = emptyList()
    private val serving = UUID.fromString("00000000-0000-4000-9000-000000000001")

    init {
        build.save(fixture.head(), edit(7)).payload()
    }

    @Test
    fun `the answer has the fields of the contract and no other`() {
        val inputs =
            mapOf(
                DAYS to StartupInput(StartupInput.State.OBSERVED, ConfigurationInputKind.ENVIRONMENT, "TEST_WINDOW_DAYS", num(30)),
                NOTE to StartupInput(StartupInput.State.INVALID_IGNORED, ConfigurationInputKind.ENVIRONMENT),
            )
        val note = SettingReading(Result.NO_SAMPLE)
        found =
            listOf(
                instance(serving, startup = inputs, readings = mapOf(DAYS to SettingReading(Result.READ, num(7)), NOTE to note)),
                instance(
                    UUID.fromString("00000000-0000-4000-9000-000000000002"),
                    label = "instance-b",
                    applied = 1,
                    attempted = 2,
                    failure = "bind_failed",
                    readings = mapOf(DAYS to SettingReading(Result.READ, num(14)), NOTE to note),
                ),
                instance(
                    UUID.fromString("00000000-0000-4000-9000-000000000003"),
                    label = "instance-c",
                    applied = null,
                    attempted = null,
                    sampledAt = null,
                    startup = mapOf(DAYS to StartupInput(StartupInput.State.ABSENT)),
                ),
            )
        status().read().wire() shouldBe statusGolden("instances")
    }

    @Test
    fun `an installation where nobody reports is an empty list, and a broken one is not`() {
        val payload = status().read()
        payload["instances"].size() shouldBe 0
        payload["revision"].longValue() shouldBe 2
        val broken = ConfigurationStatus({ ConfigurationInstances.Reading(null, emptyList()) }, POLL) { null }
        shouldThrow<ConfigurationUnavailableException> { broken.read() }.reason shouldBe ConfigurationReason.INVALID_STATE
        val failing = ConfigurationStatus({ error(CANARY) }, POLL) { null }
        shouldThrow<IllegalStateException> { failing.read() }
    }

    @Test
    fun `the first matching decision gives the status`() {
        val read = SettingReading(Result.READ, num(7))
        val old = SettingReading(Result.READ, num(14))
        val cases =
            listOf(
                Triple("current", sampled(readings = read), "applied" to null),
                Triple("behind", sampled(applied = 1, attempted = 1, readings = old), "pending" to "awaiting_revision"),
                Triple("tried and failed", failed(2, "bind_failed", old), "failed" to "bind_failed"),
                Triple("refused target", failed(2, "validation_failed", old), "failed" to "validation_failed"),
                Triple("failed for an earlier head", failed(1, "bind_failed", old), "pending" to "awaiting_revision"),
                Triple("another value", sampled(readings = SettingReading(Result.MISMATCH, num(9))), "failed" to "readback_mismatch"),
                Triple("a reading that is not the target", sampled(readings = old), "failed" to "readback_mismatch"),
                Triple("silent", sampled(expired = true, readings = read), "unknown" to "expired"),
                Triple("silent after a failure", failed(2, "bind_failed", old, expired = true), "unknown" to "expired"),
                Triple("silent and inactive", sampled(expired = true, readings = SettingReading(Result.INACTIVE)), "unknown" to "expired"),
                Triple("never sampled", instance(sampledAt = null, applied = null, attempted = null), "unknown" to "no_sample"),
                Triple("never sampled and expired", instance(sampledAt = null, expired = true), "unknown" to "no_sample"),
                Triple("inactive", sampled(readings = SettingReading(Result.INACTIVE)), "unknown" to "inactive"),
                Triple("no consumer", sampled(readings = SettingReading(Result.NO_SAMPLE)), "unknown" to "no_sample"),
                Triple("unknown key", sampled(readings = SettingReading(Result.UNSUPPORTED)), "unknown" to "unsupported_key"),
            )
        cases.forEach { (name, instance, expected) ->
            withClue(name) {
                found = listOf(instance)
                val setting = days()
                (setting["status"].textValue() to setting["reason_code"].textValue()) shouldBe expected
            }
        }
    }

    @Test
    fun `only a consumer that uses the acknowledged value has the database as its source`() {
        found = listOf(sampled(readings = SettingReading(Result.READ, num(7))))
        days()["source"].textValue() shouldBe "database"
        found = listOf(sampled(readings = SettingReading(Result.MISMATCH, num(9))))
        days().let { it["source"].textValue() to it["actual"] } shouldBe ("unknown" to num(9))
    }

    @Test
    fun `what a failed attempt read is shown only while it is fresh and the head is still the one it tried`() {
        val good = SettingReading(Result.READ, num(14))
        val other = SettingReading(Result.MISMATCH, num(99))

        fun shown(
            attempted: Long,
            expired: Boolean,
        ): List<Any?> {
            found = listOf(failed(attempted, "readback_mismatch", good, expired, mapOf(DAYS to other)))
            return days().let { listOf(it["status"].textValue(), it["reason_code"].textValue(), it["actual"], it["source"].textValue()) }
        }
        shown(2, expired = false) shouldBe listOf("failed", "readback_mismatch", num(99), "unknown")
        shown(2, expired = true) shouldBe listOf("unknown", "expired", num(14), "database")
        shown(1, expired = false) shouldBe listOf("pending", "awaiting_revision", num(14), "database")
    }

    @Test
    fun `an expired sample still shows what was read and when`() {
        found = listOf(sampled(expired = true, readings = SettingReading(Result.READ, num(14))))
        days()["actual"] shouldBe num(14)
        status().read()["instances"][0]["observed_at"].textValue() shouldBe "2026-01-01T00:00:00Z"
    }

    @Test
    fun `a startup input is kept only as far as its definition allows`() {
        val definition = checkNotNull(build.engine.shippedCatalog.find(DAYS)).definition

        fun of(
            alias: String?,
            value: JsonNode?,
        ) = StartupInput
            .of(
                definition,
                ConfigurationInputReading.Resolved(ResolvedConfigurationInput(value, ConfigurationInputKind.ENVIRONMENT, alias)),
            ).let { listOf(it.state, it.inputKind, it.alias, it.value) }

        val environment = ConfigurationInputKind.ENVIRONMENT
        of("TEST_WINDOW_DAYS", num(30)) shouldBe listOf(StartupInput.State.OBSERVED, environment, "TEST_WINDOW_DAYS", num(30))
        of("TEST_WINDOW_DAYS", num(0)) shouldBe listOf(StartupInput.State.INVALID_IGNORED, environment, "TEST_WINDOW_DAYS", null)
        of("TEST_WINDOW_DAYS", json.textNode(CANARY)) shouldBe
            listOf(StartupInput.State.INVALID_IGNORED, environment, "TEST_WINDOW_DAYS", null)
        of(CANARY, num(30)) shouldBe listOf(StartupInput.State.OBSERVED, environment, null, num(30))
        StartupInput.of(definition, ConfigurationInputReading.Absent).state shouldBe StartupInput.State.ABSENT
        shouldThrow<IllegalArgumentException> { StartupInput(StartupInput.State.INVALID_IGNORED, value = num(1)) }
    }

    private fun status() =
        ConfigurationStatus(
            { ConfigurationInstances.Reading(rows.startupStore().withLockedState { it.readState() }, found) },
            POLL,
        ) { serving }

    private fun days(): JsonNode = status().read()["instances"][0]["settings"][DAYS]

    private fun failed(
        attempted: Long,
        reason: String,
        reading: SettingReading,
        expired: Boolean = false,
        disagreement: Map<String, SettingReading> = emptyMap(),
    ) = instance(
        serving,
        applied = 1,
        attempted = attempted,
        failure = reason,
        expired = expired,
        readings = mapOf(DAYS to reading),
        disagreement = disagreement,
    )

    private fun sampled(
        readings: SettingReading,
        applied: Long? = 2,
        attempted: Long? = applied,
        failure: String? = null,
        expired: Boolean = false,
    ) = instance(
        serving,
        applied = applied,
        attempted = attempted,
        failure = failure,
        expired = expired,
        readings = mapOf(DAYS to readings),
    )

    private fun instance(
        boot: UUID = serving,
        label: String = "instance-a",
        sampledAt: Instant? = NOW,
        applied: Long? = 2,
        attempted: Long? = applied,
        failure: String? = null,
        expired: Boolean = false,
        startup: Map<String, StartupInput> = emptyMap(),
        readings: Map<String, SettingReading> = emptyMap(),
        disagreement: Map<String, SettingReading> = emptyMap(),
    ) = ConfigurationInstance(
        generation = FIRST,
        boot = boot,
        label = label,
        sampledAt = sampledAt,
        applied = applied,
        attempted = attempted,
        failure = failure,
        expired = expired,
        startup = startup,
        readings = readings,
        disagreement = disagreement,
    )

    private companion object {
        const val POLL = 5
    }
}

/** The status answers that both this test and the surface of the status compare with. */
internal fun statusGolden(name: String): JsonNode =
    checkNotNull(ConfigurationStatusTest::class.java.getResourceAsStream("/configuration/status/$name.json"))
        .use(CommandDocuments.JSON::readTree)
