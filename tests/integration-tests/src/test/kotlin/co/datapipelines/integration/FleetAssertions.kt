package co.datapipelines.integration

import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID

/** A deployment input that no row and no log line may repeat. */
internal const val FLEET_CANARY = "canary-1363-not-a-number"

/** A shared golden from the configuration resources. */
internal fun fleetGolden(path: String): JsonNode =
    parsedJson(requireNotNull(FleetServer::class.java.getResource("/$path")) { "no golden $path" }.readText())

/** [stored] says what this start found in its deployment, in the form of the golden [case]. */
internal infix fun JsonNode.shouldBeStartupInput(case: String) {
    withClue(this) { this shouldBe fleetGolden("status/startup-inputs.json")[case] }
}

/** The setting of a status row, without its startup input, equals the golden [case]. */
internal infix fun JsonNode.shouldBeReading(case: String) {
    val expected = fleetGolden("status/active-bean.json")[case]
    withClue("$case must be $expected, not $this") {
        (deepCopy<JsonNode>() as ObjectNode).without<JsonNode>("startup_input") shouldBe expected
    }
}

/** The provider and the participant's view name the same target. */
internal fun JsonNode.shouldServe(
    revision: Long,
    window: Int,
) = withClue(this) {
    this["revision"].longValue() shouldBe revision
    this["view_revision"].longValue() shouldBe revision
    this["window"].intValue() shouldBe window
    this["view_window"].intValue() shouldBe window
}

internal infix fun JsonNode.shouldBeRefused(reason: String) = withClue(this) { this["refused"]?.textValue() shouldBe reason }

/** A receipt of a new commit. */
internal infix fun JsonNode.shouldHaveSaved(revision: Long) =
    withClue(this) {
        this["revision"]?.longValue() shouldBe revision
        this["replayed"].booleanValue() shouldBe false
    }

/** This process serves nothing managed any more, starts nothing and records nothing. */
internal fun FleetServer.shouldBeLatched(reason: String) {
    val state = state()
    withClue(state) {
        state["admission"].textValue() shouldBe "latched"
        state["reason"].textValue() shouldBe reason
    }
    ready() shouldBe 503
    ask("capture refused") shouldBeRefused reason
    ask("reference refused") shouldBeRefused reason
    page(FleetFamily.PIPELINES).status shouldNotBe 200
    FleetServer.awaitTrue("the fence") { state()["isFenced"].booleanValue() }
    val launches = ask("gates")["launches"].intValue()
    val refused = ask("admit")
    refused["admitted"].booleanValue() shouldBe false
    refused["launches"].intValue() shouldBe launches
}

/** The last target stays in one piece, and new managed work is refused until a read succeeds as a whole. */
internal fun FleetServer.shouldBeDegraded(
    reason: String,
    revision: Long,
    window: Int,
) {
    val state = awaitState("degraded", revision)
    state["reason"].textValue() shouldBe reason
    state.shouldServe(revision, window)
    ready() shouldBe 503
    health()["status"].textValue() shouldBe "UP"
    ask("capture refused") shouldBeRefused reason
    ask("reference public").shouldServe(revision, window)
    page(FleetFamily.PIPELINES).status shouldNotBe 200
    ask("admit")["admitted"].booleanValue() shouldBe true
}

/** Neither the log of this process nor any stored row repeats the canary. */
internal fun FleetServer.shouldNotRevealCanary(site: FleetInstallation) {
    logs() shouldNotContain FLEET_CANARY
    (site.database.reports() + site.database.configurationDocuments()).forEach { it shouldNotContain FLEET_CANARY }
}

internal fun JsonNode.time(field: String): OffsetDateTime = OffsetDateTime.parse(this[field].textValue())

/** What the row of a report says about the deployment input of the activity setting. */
internal fun JsonNode.storedStartupInput(): JsonNode = this["observations_json"][ActivitySetting.KEY]["startup_input"]

internal fun FleetServer.shouldRefuseToStart(text: String) {
    awaitExit() shouldNotBe 0
    logs() shouldContain text
    listening shouldBe false
}

internal fun FleetServer.statusOf(boots: List<String>): List<String?> {
    val rows = status()["instances"].associateBy { it["boot_id"].textValue() }
    return boots.map { boot -> rows[boot]?.let { it["settings"][ActivitySetting.KEY]["status"].textValue() } }
}

/** Watches the rows of silent [boots] through their two deadlines, each judged on the clock of the database. */
internal fun FleetServer.shouldAge(
    site: FleetInstallation,
    boots: List<String>,
) {
    val rows = boots.map { requireNotNull(site.report(it)) }
    rows.forEach { it["retired_at"].isNull shouldBe true }
    val seen = boots.map { mutableSetOf<String?>() }
    do {
        val before = site.now()
        val found = statusOf(boots)
        val after = site.now()
        rows.forEachIndexed { at, row ->
            val (expires, pruned) = row.time("expires_at") to row.time("prune_at")
            when {
                after < expires -> found[at] shouldBe "applied"
                before >= pruned -> found[at] shouldBe null
                before >= expires && after < pruned -> found[at] shouldBe "unknown"
            }
            seen[at] += found[at]
        }
    } while (rows.any { before < it.time("prune_at") })
    seen.forEach { it shouldContainAll setOf("unknown", null) }
}

/** The connections of a survivor died with its database, so its first reads may only learn that. */
internal fun FleetServer.tickUntilLatched() =
    FleetServer.awaitTrue("the proof of the restored primary") {
        ask("tick")
        state()["admission"].textValue() == "latched"
    }

internal fun FleetInstallation.shouldKeepTimes(
    server: FleetServer,
    seconds: List<Long>,
) {
    val (expiry, poll, retention) = seconds.drop(1)
    val status = server.status()
    status["poll_seconds"].longValue() shouldBe poll
    val row = requireNotNull(report(status["serving_boot_id"].textValue()))
    Duration.between(row.time("sampled_at"), row.time("expires_at")) shouldBe Duration.ofSeconds(expiry)
    Duration.between(row.time("expires_at"), row.time("prune_at")) shouldBe Duration.ofSeconds(retention)
}

/** Holds the row that every read of the configuration waits for. */
internal fun FleetInstallation.whileSingletonIsLocked(work: () -> Unit) {
    val login = migrator.dataSource as DriverManagerDataSource
    login.connection.use { session ->
        session.autoCommit = false
        session.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
        work()
        session.rollback()
    }
}

/** Every column of a report. A new one must be judged for what it may reveal. */
internal val REPORT_FIELDS =
    listOf(
        "generation",
        "boot_id",
        "instance_id",
        "build_id",
        "report_sequence",
        "applied_revision",
        "attempted_revision",
        "observations_json",
        "health",
        "reason_code",
        "observed_at",
        "sampled_at",
        "attempted_at",
        "expires_at",
        "prune_at",
        "retired_at",
        "generation_root",
    )

/** Every way a message can miss the exact form, the size limit included. None may be echoed or cause a read. */
internal fun invalidHints(generation: UUID): List<ByteArray> {
    val exact = """{"generation":"$generation","revision":9}"""
    return listOf(
        FLEET_CANARY,
        "[$exact]",
        "$exact $exact",
        exact.dropLast(1),
        exact.replace("9}", "0}"),
        exact.replace("9}", "9.5}"),
        exact.replace("9}", "\"9\"}"),
        exact.replace("9}", "9223372036854775808}"),
        exact.replace("9}", "9,\"revision\":10}"),
        exact.replace("9}", "9,\"note\":\"$FLEET_CANARY\"}"),
        exact.replace("9}", "{\"revision\":9}}"),
        exact.replace("$generation", "$generation".uppercase()),
        exact.padEnd(257),
    ).map { it.encodeToByteArray() } + (exact.encodeToByteArray() + byteArrayOf(-1))
}
