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
    private val other = mapOf(DAYS to SettingReading(SettingReading.Result.MISMATCH, num(99)))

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

    @Test
    fun `a reading that disagrees is a failed attempt and renews nothing of the last good one`() {
        val kept = goodThenHead()
        for (seconds in listOf(10L, 20L)) {
            now = start.plusSeconds(seconds)
            observations.report(boot, 2 + seconds, fixture.head()) { other } shouldBe RECORDED
            row().slice(*LAST_GOOD) shouldBe kept
            row().slice("report_sequence", "attempted_revision", "attempted_at", "observed_at", "health", "reason_code") shouldBe
                listOf("${2 + seconds}", "2", now.instant(), now.instant(), "failed", "readback_mismatch")
            days().shown() shouldBe listOf("failed", "readback_mismatch", num(99), "unknown")
            instance()["observed_at"].textValue() shouldBe "2026-01-01T00:00:00Z"
        }
        val beforePrune = start.plus(EXPIRY).plus(RETENTION).minusSeconds(1)
        for ((sequence, moment) in listOf(30L to start.plus(EXPIRY), 31L to beforePrune)) {
            now = moment
            observations.report(boot, sequence, fixture.head()) { other } shouldBe RECORDED
            row().slice(*LAST_GOOD) shouldBe kept
            row().slice("report_sequence", "attempted_at", "observed_at") shouldBe listOf("$sequence", now.instant(), now.instant())
            days().shown() shouldBe listOf("unknown", "expired", num(14), "database")
            instance()["observed_at"].textValue() shouldBe "2026-01-01T00:00:00Z"
        }
        val last = row()
        now = start.plus(EXPIRY).plus(RETENTION)
        status.read()["instances"].size() shouldBe 0
        observations.report(boot, 32, fixture.head()) { other } shouldBe NOT_REGISTERED
        row() shouldBe last
    }

    @Test
    fun `a matching reading before the pruning time renews the revision, the value and the deadlines`() {
        goodThenHead()
        now = start.plus(EXPIRY).plusSeconds(1)
        observations.report(boot, 3, fixture.head()) { other } shouldBe RECORDED
        now = now.plusSeconds(1)
        observations.report(boot, 4, fixture.head()) { mapOf(DAYS to SettingReading(SettingReading.Result.READ, num(7))) } shouldBe RECORDED
        row().slice(*LAST_GOOD) shouldBe
            listOf("2", now.instant(), now.plus(EXPIRY).instant(), now.plus(EXPIRY).plus(RETENTION).instant())
        row().getValue("observations_json").orEmpty() shouldNotContain "99"
        days().shown() shouldBe listOf("applied", null, num(7), "database")
        instance()["observed_at"].textValue() shouldBe "2026-01-01T00:00:32Z"
    }

    @Test
    fun `a disagreement fails every setting of the attempt, each with the value just read, and a later failure replaces it`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        val note = json.textNode("kept")
        val read = SettingReading.Result.READ
        observations.report(boot, 2, head) { good + (NOTE to SettingReading(read, json.textNode("old"))) } shouldBe RECORDED
        now = start.plusSeconds(1)
        observations.report(boot, 3, head) { other + (NOTE to SettingReading(read, note)) } shouldBe RECORDED
        days().shown() shouldBe listOf("failed", "readback_mismatch", num(99), "unknown")
        instance()["settings"][NOTE].shown() shouldBe listOf("failed", "readback_mismatch", note, "database")

        now = start.plusSeconds(2)
        observations.report(boot, 4, head) { other + (NOTE to SettingReading(SettingReading.Result.INACTIVE)) } shouldBe RECORDED
        instance()["settings"][NOTE].shown() shouldBe listOf("unknown", "inactive", null, "unknown")

        now = start.plusSeconds(3)
        observations.attempt(boot, 5, head, ConfigurationFailure.READBACK_MISMATCH) shouldBe RECORDED
        days().shown() shouldBe listOf("failed", "readback_mismatch", num(14), "database")
        row().getValue("observations_json").orEmpty() shouldNotContain "99"
    }

    @Test
    fun `a start without a good reading shows what it read until it expires, and no time`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        val registered = row().slice("expires_at", "prune_at")
        now = start.plusSeconds(1)
        observations.report(boot, 2, head) { other } shouldBe RECORDED
        row().getValue("sampled_at") shouldBe "null"
        row().getValue("applied_revision") shouldBe "null"
        row().slice("expires_at", "prune_at") shouldBe registered
        days().shown() shouldBe listOf("failed", "readback_mismatch", num(99), "unknown")
        instance()["observed_at"].isNull shouldBe true

        now = start.plus(EXPIRY)
        days().shown() shouldBe listOf("unknown", "no_sample", null, "unknown")
        instance()["observed_at"].isNull shouldBe true
    }

    @Test
    fun `a row from before the attempt detail is read as it was written`() {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        owner.update(
            """
            UPDATE public.system_config_instances SET health = 'failed', reason_code = 'readback_mismatch',
                observations_json = jsonb_build_object(?::text, '{"result":"mismatch","actual":9}'::jsonb) WHERE boot_id = ?
            """.trimIndent(),
            DAYS,
            boot.id,
        ) shouldBe 1
        days().shown() shouldBe listOf("failed", "readback_mismatch", num(9), "unknown")
        now = start.plusSeconds(1)
        observations.report(boot, 3, head) { good } shouldBe RECORDED
        days().shown() shouldBe listOf("applied", null, num(14), "database")
    }

    @Test
    fun `managed running value provenance maps import kinds and skips failed attempts`() {
        val approvedStatus = approvedStatusFor(boot.id)
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED

        val importCases =
            listOf(
                "packaged_default" to "default",
                "environment" to "explicit",
                "file" to "unknown",
                "profile" to "unknown",
                "release_seed" to "unknown",
                "unknown" to "unknown",
            )
        for ((kind, expectedOrigin) in importCases) {
            setImportInputKind(kind)
            approvedStatus.read()["running_values"][DAYS].let {
                Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
            } shouldBe Triple("value", 14, expectedOrigin)
        }
        setImportInputKind("packaged_default")
        build.save(head, edit(0))
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "default"
    }

    @Test
    fun `managed running value provenance tracks applied revision, save, reset, restore and repair`() {
        val approvedStatus = approvedStatusFor(boot.id)
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        setImportInputKind("packaged_default")

        // Pending boot at applied_revision=1 keeps 14 and revision 1's origin while head is revision 2.
        build.save(head, edit(7)).payload()
        approvedStatus.read()["running_values"][DAYS].let {
            Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
        } shouldBe Triple("value", 14, "default")

        observations.report(boot, 3, fixture.head()) { readDays(7) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS].let {
            Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
        } shouldBe Triple("value", 7, "explicit")

        // Reset returning to 14, edit to 9, restore revision 1 (14), and host repair all prove explicit.
        build.save(fixture.head(), reset(DAYS)).payload()
        observations.report(boot, 4, fixture.head()) { good } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "explicit"

        build.save(fixture.head(), edit(9)).payload()
        build.save(fixture.head(), restore(1)).payload()
        observations.report(boot, 5, fixture.head()) { good } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "explicit"

        build.repair(fixture.head(), edit(11)).payload()
        observations.report(boot, 6, fixture.head()) { readDays(11) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS].let {
            Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
        } shouldBe Triple("value", 11, "explicit")
    }

    @Test
    fun `managed running value provenance skips define upgrades and yields unknown on replacement, missing audit or rotation`() {
        val approvedStatus = approvedStatusFor(boot.id)
        observations.register(boot, emptyMap()) shouldBe RECORDED
        setImportInputKind("packaged_default")
        build.save(head, edit(11)).payload()
        observations.report(boot, 2, fixture.head()) { readDays(11) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "explicit"

        appendSyntheticUpgrade("define", 11)
        observations.report(boot, 3, fixture.head()) { readDays(11) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "explicit"

        appendSyntheticUpgrade("set", 11)
        observations.report(boot, 4, fixture.head()) { readDays(11) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "unknown"

        build.save(fixture.head(), edit(15)).payload()
        observations.report(boot, 5, fixture.head()) { readDays(15) } shouldBe RECORDED
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "explicit"
        owner.update(
            "DELETE FROM public.system_config_audit WHERE generation = ? AND revision = ? AND outcome = 'success'",
            FIRST,
            fixture.head().revision,
        ) shouldBe 1
        approvedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "unknown"

        fixture.generation = SECOND
        build.rotate(fixture.head()).payload()
        val rotatedBoot = ConfigurationBoot(SECOND, UUID.fromString("00000000-0000-4000-9000-000000000009"))
        val rotatedStatus = approvedStatusFor(rotatedBoot.id)
        observations.register(rotatedBoot, emptyMap()) shouldBe RECORDED
        observations.report(rotatedBoot, 2, fixture.head()) { readDays(15) } shouldBe RECORDED
        rotatedStatus.read()["running_values"][DAYS]["origin"].textValue() shouldBe "unknown"

        val restarted = fixture.build().start()
        restarted.save(fixture.head(), edit(16)).payload()
        observations.report(rotatedBoot, 3, fixture.head()) { readDays(16) } shouldBe RECORDED
        rotatedStatus.read()["running_values"][DAYS].let {
            Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
        } shouldBe Triple("value", 16, "explicit")
    }

    private fun approvedStatusFor(bootId: UUID): ConfigurationStatus {
        val approved =
            RunningValueRegistry(
                listOf(
                    RunningValueApproval(
                        DAYS,
                        ReviewedSettingIdentity(1, SettingType.INTEGER, "days", SettingOwner.DATABASE, ChangeVia.CONFIGURATION),
                        RunningValueDecision.VALUE,
                        "Managed test window",
                        OriginProof.MANAGED_PROVENANCE,
                    ),
                ),
            )
        return ConfigurationStatus(MetadataConfigurationStatus(dataSource, transactions) { now }, POLL, approved) { bootId }
    }

    private fun readDays(days: Int): Map<String, SettingReading> = mapOf(DAYS to SettingReading(SettingReading.Result.READ, num(days)))

    private fun setImportInputKind(kind: String) {
        owner.update(
            """
            UPDATE public.system_config_revisions
            SET origins_json = jsonb_set(origins_json, ARRAY[?, 'input_kind'], to_jsonb(?::text))
            WHERE generation = ? AND revision = 1
            """.trimIndent(),
            DAYS,
            kind,
            FIRST,
        ) shouldBe 1
    }

    private fun appendSyntheticUpgrade(
        changeAction: String,
        value: Int,
    ) {
        val rev = fixture.head().revision
        owner.update(
            """
            INSERT INTO public.system_config_revisions
                (generation, revision, versions_json, minimum_reader_version, values_json, origins_json, exact_numbers_json,
                 parent_generation, parent_revision, actor, action, saved_at)
            SELECT generation, revision + 1, versions_json, minimum_reader_version, values_json, origins_json, exact_numbers_json,
                   generation, revision, 'system:upgrade', 'upgrade', saved_at
            FROM public.system_config_revisions WHERE generation = ? AND revision = ?
            """.trimIndent(),
            FIRST,
            rev,
        ) shouldBe 1
        owner.update(
            """
            INSERT INTO public.system_config_audit (actor, action, generation, revision, changes_json, outcome, correlation_id)
            VALUES ('system:upgrade', 'upgrade', ?, ?, ?::jsonb, 'success', gen_random_uuid())
            """.trimIndent(),
            FIRST,
            rev + 1,
            """[{"key":"$DAYS","action":"$changeAction","before":{"version":1,"value":$value},"after":{"version":1,"value":$value}}]""",
        ) shouldBe 1
        owner.update("UPDATE public.system_config_state SET head_revision = ? WHERE singleton_key = 1", rev + 1) shouldBe 1
    }

    /** The good 14 of the first revision, taken at [start], and then a second revision. Answers what must stay. */
    private fun goodThenHead(): List<String?> {
        observations.register(boot, emptyMap()) shouldBe RECORDED
        observations.report(boot, 2, head) { good } shouldBe RECORDED
        build.save(head, edit(7)).payload()
        return row().slice(*LAST_GOOD)
    }

    private fun JsonNode.shown(): List<Any?> =
        listOf(
            this["status"].textValue(),
            this["reason_code"].textValue(),
            this["actual"].takeUnless { it.isNull },
            this["source"].textValue(),
        )

    private fun OffsetDateTime.instant(): String = toInstant().toString()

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

        /** The columns that only a complete good reading may write. */
        val LAST_GOOD = arrayOf("applied_revision", "sampled_at", "expires_at", "prune_at")
    }
}
