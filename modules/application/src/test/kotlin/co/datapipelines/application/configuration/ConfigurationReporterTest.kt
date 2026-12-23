package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.ConfigurationReason.GENERATION_CHANGED
import co.datapipelines.application.configuration.ConfigurationReason.STORE_UNAVAILABLE
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class ConfigurationReporterTest {
    private val server = ServingFixture().serving()
    private val reporter = server.reporter
    private val rows = server.observations.rows
    private val applied = checkNotNull(server.provider.capture())

    @Test
    fun `the first registration holds the startup inputs and sequence one`() {
        val row = server.row()
        rows.keys shouldBe setOf(ServingFixture.boot(1))
        row.sequence shouldBe 2
        row.startup.keys shouldBe setOf(WINDOW)
        server.startupReads shouldBe 1
        reporter.boot shouldBe ConfigurationBoot(GEN, ServingFixture.boot(1))
    }

    @Test
    fun `every managed key gets a reading and a key without a consumer has none to give`() {
        val readings = server.row().readings
        readings.keys shouldBe applied.target.values.keys
        readings.getValue(LIMIT).actual shouldBe num(36_500)
        readings.getValue(EMPTY).actual shouldBe json.textNode("")
        readings.getValue(SUSPENDED).result shouldBe SettingReading.Result.NO_SAMPLE
    }

    @Test
    fun `a pruned registration is replaced under a new boot and never revived`() {
        rows.clear()
        reporter.report(applied) shouldBe null
        rows.keys shouldBe setOf(ServingFixture.boot(2))
        server.row().sequence shouldBe 2
        server.startupReads shouldBe 1
        server.row().startup.keys shouldBe setOf(WINDOW)
    }

    @Test
    fun `a failed attempt of a pruned registration is recorded under a new boot`() {
        rows.clear()
        reporter.attempt(applied.target.id, ConfigurationReason.BIND_FAILED) shouldBe null
        server.row().let { Triple(it.applied, it.attempted, it.failure) } shouldBe Triple(null, 1L, ConfigurationFailure.BIND_FAILED)
    }

    @Test
    fun `an outage and a foreign generation record nothing`() {
        val before = server.row()
        server.observations.outage = true
        reporter.report(applied) shouldBe STORE_UNAVAILABLE
        server.unrecorded.size shouldBe 1
        server.observations.outage = false
        server.observations.installed = OTHER_GEN
        reporter.report(applied) shouldBe GENERATION_CHANGED
        server.row() shouldBe before
        server.observations.installed = GEN
        reporter.report(applied) shouldBe null
    }

    @Test
    fun `a registration that fails is tried again by the next report`() {
        val fresh = RecordingObservations().apply { outage = true }
        val boots = ArrayDeque(listOf(UUID(0, 1), UUID(0, 2)))
        val late = ConfigurationReporter(fresh, server.build.registry, { emptyMap() }, boots::removeFirst)
        late.report(applied) shouldBe STORE_UNAVAILABLE
        late.boot shouldBe null
        fresh.outage = false
        late.report(applied) shouldBe null
        late.boot?.id shouldBe UUID(0, 2)
        fresh.calls shouldContainExactly listOf("register", "register", "report")
    }

    @Test
    fun `a retirement ends the registration even when it cannot be recorded`() {
        server.observations.outage = true
        reporter.retire()
        reporter.boot shouldBe null
        server.unrecorded.size shouldBe 1
        val calls = server.observations.calls.size
        reporter.retire()
        server.observations.calls.size shouldBe calls
    }

    @Test
    fun `every reason becomes one of the three recorded failures`() {
        ConfigurationReason.entries.groupBy(ConfigurationFailure::of).mapValues { it.value.size } shouldBe
            mapOf(
                ConfigurationFailure.BIND_FAILED to 1,
                ConfigurationFailure.READBACK_MISMATCH to 1,
                ConfigurationFailure.VALIDATION_FAILED to ConfigurationReason.entries.size - 2,
            )
    }
}
