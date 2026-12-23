package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configuration.ObservationOutcome.GENERATION_CHANGED
import co.datapipelines.application.configuration.ObservationOutcome.NOT_REGISTERED
import co.datapipelines.application.configuration.ObservationOutcome.RECORDED
import co.datapipelines.application.configuration.ObservationOutcome.UNREADABLE
import co.datapipelines.application.configurationstore.ConfigurationProcess
import co.datapipelines.application.configurationstore.ConfigurationTimings
import co.datapipelines.application.configurationstore.MetadataConfigurationObservations
import co.datapipelines.application.configurationstore.MetadataConfigurationStatus
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Duration
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID

/** The report rows under the restricted login, at chosen moments of the database clock. */
class ConfigurationObservationsIntegrationTest {
    private val fixture = CommandFixture(CommandTables())
    private val build = fixture.build().start()
    private val start: OffsetDateTime = OffsetDateTime.of(2026, 1, 1, 0, 0, 0, 0, ZoneOffset.UTC)
    private var now = start
    private val dataSource = SharedPostgres.dataSource()
    private val transactions = DataSourceTransactionManager(dataSource)
    private val observations =
        MetadataConfigurationObservations(
            dataSource,
            transactions,
            ConfigurationProcess("instance-a", "1.0.0"),
            ConfigurationTimings(EXPIRY, RETENTION),
        ) { now }
    private val status = ConfigurationStatus(MetadataConfigurationStatus(dataSource, transactions) { now }, POLL) { boot.id }
    private val boot = ConfigurationBoot(FIRST, UUID.fromString("00000000-0000-4000-9000-000000000001"))
    private val head = fixture.head()
    private val good = mapOf(DAYS to SettingReading(SettingReading.Result.READ, num(14)))

    @Test
    fun `a failed attempt after the expiry is recorded and leaves the last sample and both deadlines`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        val sampled = row()
        sampled.slice("sampled_at", "expires_at", "prune_at") shouldBe
            listOf(start, start.plus(EXPIRY), start.plus(EXPIRY).plus(RETENTION)).map { it.toInstant().toString() }

        now = start.plus(EXPIRY)
        observations.attempt(boot, 3, head, ConfigurationFailure.BIND_FAILED) shouldBe RECORDED
        days().let { Triple(it["status"].textValue(), it["reason_code"].textValue(), it["actual"]) } shouldBe
            Triple("unknown", "expired", num(14))
        now = start.plus(EXPIRY).plus(RETENTION).minusSeconds(1)
        observations.attempt(boot, 4, head, ConfigurationFailure.VALIDATION_FAILED) shouldBe RECORDED

        val attempted = row()
        attempted.slice("sampled_at", "expires_at", "prune_at", "observations_json") shouldBe
            sampled.slice("sampled_at", "expires_at", "prune_at", "observations_json")
        attempted.slice("attempted_at", "observed_at", "reason_code") shouldBe
            listOf(now.toInstant().toString(), now.toInstant().toString(), "validation_failed")
        instance()["observed_at"].textValue() shouldBe "2026-01-01T00:00:00Z"

        observations.report(boot, 5, head) { good } shouldBe RECORDED
        row().slice("sampled_at", "expires_at") shouldBe listOf(now, now.plus(EXPIRY)).map { it.toInstant().toString() }
        days()["status"].textValue() shouldBe "applied"
    }

    @Test
    fun `a failure within the expiry is shown as the reason the head was not reached`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        build.save(head, edit(7)).payload()
        days().let { it["status"].textValue() to it["reason_code"].textValue() } shouldBe ("pending" to "awaiting_revision")
        now = start.plusSeconds(1)
        observations.attempt(boot, 3, fixture.head(), ConfigurationFailure.BIND_FAILED) shouldBe RECORDED
        days().let { it["status"].textValue() to it["reason_code"].textValue() } shouldBe ("failed" to "bind_failed")
        instance().let { it["applied_revision"].longValue() to it["attempted_revision"].longValue() } shouldBe (1L to 2L)
    }

    @Test
    fun `a registration has no sample and expires like any other`() {
        val input = StartupInput(StartupInput.State.OBSERVED, ConfigurationInputKind.ENVIRONMENT, "TEST_WINDOW_DAYS", num(30))
        observations.register(boot, mapOf(DAYS to input)) shouldBe RECORDED
        days().let { it["reason_code"].textValue() to it["startup_input"]["value"] } shouldBe ("no_sample" to num(30))
        instance()["observed_at"].isNull shouldBe true
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        days()["startup_input"]["value"] shouldBe num(30)
        now = start.plus(EXPIRY).plus(RETENTION)
        status.read()["instances"].size() shouldBe 0
    }

    @Test
    fun `a delayed report changes nothing once a later one, the retirement or the pruning time has come`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 5, head) { good } shouldBe RECORDED
        val kept = row()
        observations.report(boot, 5, head) { good } shouldBe NOT_REGISTERED
        observations.attempt(boot, 4, head, ConfigurationFailure.BIND_FAILED) shouldBe NOT_REGISTERED
        row() shouldBe kept

        now = start.plusSeconds(3)
        observations.retire(boot, 6) shouldBe RECORDED
        status.read()["instances"].size() shouldBe 0
        val retired = row()
        retired.slice("retired_at", "prune_at") shouldBe listOf(now, now.plus(RETENTION)).map { it.toInstant().toString() }
        observations.report(boot, 7, head) { good } shouldBe NOT_REGISTERED
        observations.attempt(boot, 7, head, ConfigurationFailure.BIND_FAILED) shouldBe NOT_REGISTERED
        observations.retire(boot, 7) shouldBe NOT_REGISTERED
        row() shouldBe retired

        val late = boot.copy(id = UUID.fromString("00000000-0000-4000-9000-000000000002"))
        observations.register(late, emptyMap()) shouldBe RECORDED
        now = now.plus(EXPIRY).plus(RETENTION)
        observations.report(late, 2, head) { good } shouldBe NOT_REGISTERED
    }

    @Test
    fun `the cleanup deletes only what is past its pruning time`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        val other = boot.copy(id = UUID.fromString("00000000-0000-4000-9000-000000000002"))
        now = start.plusSeconds(1)
        observations.register(other, emptyMap()) shouldBe RECORDED
        now = start.plus(EXPIRY).plus(RETENTION).minusSeconds(1)
        observations.prune(FIRST) shouldBe 0
        now = now.plusSeconds(1)
        observations.prune(SECOND) shouldBe 0
        observations.prune(FIRST) shouldBe 1
        owner.queryForList("SELECT boot_id FROM public.system_config_instances", UUID::class.java) shouldBe listOf(other.id)
    }

    @Test
    fun `a rotated installation takes no report of the old generation`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        fixture.generation = SECOND
        build.rotate(head).payload()
        val before = row()
        observations.report(boot, 2, head) { good } shouldBe GENERATION_CHANGED
        observations.attempt(boot, 2, head, ConfigurationFailure.BIND_FAILED) shouldBe GENERATION_CHANGED
        observations.retire(boot, 2) shouldBe GENERATION_CHANGED
        observations.register(boot.copy(id = UUID.randomUUID()), emptyMap()) shouldBe GENERATION_CHANGED
        row() shouldBe before
        status.read()["instances"].size() shouldBe 0
    }

    @Test
    fun `a sample that could not be taken writes nothing`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        val before = row()
        observations.report(boot, 2, head) { null } shouldBe UNREADABLE
        row() shouldBe before
        observations.report(boot, 2, head) { mapOf(DAYS to SettingReading(SettingReading.Result.MISMATCH, num(9))) } shouldBe RECORDED
        row().slice("health", "reason_code") shouldBe listOf("failed", "readback_mismatch")
        days().let { it["reason_code"].textValue() to it["actual"] } shouldBe ("readback_mismatch" to num(9))
    }

    @Test
    fun `a build name that is not a plain label is not stored`() {
        ConfigurationProcess.of("instance-a", "/srv/$CANARY").build shouldBe "unknown"
        ConfigurationProcess.of("instance-a", null).build shouldBe "unknown"
        ConfigurationProcess.of("instance-a", "2.1.0+4f2a").build shouldBe "2.1.0+4f2a"
        observations.register(boot, mapOf(DAYS to StartupInput(StartupInput.State.INVALID_IGNORED))) shouldBe RECORDED
        row().toString() shouldNotContain CANARY
    }

    private fun instance(): JsonNode = status.read()["instances"].single()

    private fun days(): JsonNode = instance()["settings"][DAYS]

    private fun row(): Map<String, String?> =
        CommandDocuments.JSON
            .readTree(
                owner.queryForObject(
                    "SELECT row_to_json(t)::text FROM public.system_config_instances t WHERE boot_id = ?",
                    String::class.java,
                    boot.id,
                ),
            ).properties()
            .associate { (name, value) -> name to if (value.isValueNode) value.textValue() ?: value.asText() else value.toString() }

    /** The columns [names], and each time as an instant. */
    private fun Map<String, String?>.slice(vararg names: String): List<String?> =
        names.map { name -> if (name.endsWith("_at")) OffsetDateTime.parse(getValue(name)).toInstant().toString() else getValue(name) }

    private val owner get() = SharedPostgres.ownerJdbc

    private companion object {
        val EXPIRY: Duration = Duration.ofSeconds(30)
        val RETENTION: Duration = Duration.ofSeconds(86_400)
        const val POLL = 5
    }
}
