package co.datapipelines.integration

import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

/** What only a complete good reading may write. */
private val LAST_GOOD = listOf("applied_revision", "sampled_at", "expires_at", "prune_at")

/** Five seconds, and what a loaded machine needs to notice that they are over. */
private const val WORK_LIMIT_MILLIS = 6_000L

/**
 * Latches this server while the work of its fence is held before its first step, and answers a run that was refused meanwhile.
 * The polling still goes on then, so the refusal is the gate's own.
 */
internal fun FleetServer.refusesBeforeItsFence(
    work: FleetWork,
    running: String,
): String {
    ask("hold fence")
    try {
        ask("tick")
        awaitHeld("fence")
        val executions = work.executions()
        withClue("the process is latched and nothing has been quiesced yet") {
            state()["admission"].textValue() shouldBe "latched"
            work.storedExecution(running) shouldBe "RUNNING"
        }
        val refused = work.recordThroughConsole(FleetWork.FAST)
        FleetServer.awaitTrue("a decision about the run") { work.putBack(refused) || work.storedState(refused) != "queued" }
        withClue("a delivery that reaches a latched process starts nothing, takes no attempt and leaves the run queued") {
            work.admissionOf(refused) shouldBe mapOf("state" to "queued", "attempts" to 0, "execution_id" to null, "claimed_at" to null)
            work.executions() shouldBe executions
        }
        ask("admit")["admitted"].booleanValue() shouldBe false
        withClue("the fence was held all the time") { ask("gates")["fence"].booleanValue() shouldBe true }
        return refused
    } finally {
        ask("release fence")
    }
}

/** A consumer that uses another value than the head keeps failing, through the expiry of the last good reading, and recovers. */
internal fun Fleet.keepsTheLastGoodReading(timers: Map<String, String>) {
    val site = FleetInstallation.initialized.copy("disagrees")
    val server = start(site, properties = timers)
    val boot = server.status()["serving_boot_id"].textValue()
    val row = { requireNotNull(site.report(boot)) }
    server.ask("alter 99")
    site.database.saveWindow(7, ActivitySetting.KEY)
    FleetServer.awaitTrue("a disagreement with the new head") { row()["attempted_revision"].longValue() == 2L }
    val first = row()
    val fresh = server.ownRow()
    withClue("the reading is still fresh: ${first["expires_at"]}") { (site.now() < first.time("expires_at")) shouldBe true }
    fresh["settings"][ActivitySetting.KEY] shouldBeReading "other_value_in_use"
    first["applied_revision"].longValue() shouldBe 1
    fresh.time("observed_at").toInstant() shouldBe first.time("sampled_at").toInstant()

    FleetServer.awaitTrue("a disagreement after the expiry") { row().let { it.time("attempted_at") > it.time("expires_at") } }
    val later = row()
    LAST_GOOD.forEach { withClue(it) { later[it] shouldBe first[it] } }
    (later["report_sequence"].longValue() > first["report_sequence"].longValue()) shouldBe true
    listOf("health", "reason_code").map { later[it].textValue() } shouldBe listOf("failed", "readback_mismatch")
    val expired = server.ownRow()
    expired["settings"][ActivitySetting.KEY] shouldBeReading "expired"
    expired.time("observed_at").toInstant() shouldBe first.time("sampled_at").toInstant()
    server.awaitState("degraded", 2)["reason"].textValue() shouldBe "readback_mismatch"
    server.ready() shouldBe 503
    server.ask("capture refused") shouldBeRefused "readback_mismatch"

    server.ask("alter none")
    server.awaitState("normal", 2)
    val recovered = row()
    recovered["applied_revision"].longValue() shouldBe 2
    (recovered.time("sampled_at") > later.time("attempted_at")) shouldBe true
    server.ownSetting().let { it["status"].textValue() to it["actual"].intValue() } shouldBe ("applied" to 7)
    server.status()["serving_boot_id"].textValue() shouldBe boot
}

/**
 * Every connection of the refresh is taken, while the metadata pool would let its callers wait ten seconds. The operator gave
 * the metadata pool a read limit in its URL and another as a driver property: the URL's is the one it uses, and the refresh
 * opens its own connections with its own.
 */
internal fun Fleet.failsWithinTheBudget() {
    val site = FleetInstallation.initialized.copy("exhausted")
    val url = site.database.database.jdbcUrl
    val operator =
        mapOf(
            "spring.datasource.url" to url + (if ('?' in url) "&" else "?") + "socketTimeout=$OPERATOR_SECONDS&ApplicationName=$NAME",
            "spring.datasource.hikari.data-source-properties[socketTimeout]" to "30",
        )
    val server = start(site, properties = Fleet.QUIET_TIMERS + operator)
    val boot = server.status()["serving_boot_id"].textValue()
    val before = site.report(boot)
    val primary = server.ask("connection primary")
    println("event=configuration.fleet_connection pool=primary millis=${primary["millis"]} given_url=${primary["url_limit"]}")
    // Both pools are read before either verdict, so that a changed metadata pool cannot hide the refresh's own limit.
    assertSoftly {
        withClue("the metadata pool as the operator configured it: $primary") {
            listOf("url_limit", "property_limit").map { primary[it].textValue() } shouldBe listOf("$OPERATOR_SECONDS", "30")
            primary.shouldBeOpenedWith(OPERATOR_SECONDS * 1_000)
        }
        server.shouldOpenTheRefreshAlone(primary)
    }
    server.ask("exhaust")
    val ends = listOf("status", "prune").associateWith { server.begin("timed $it") }.mapValues { it.value.join() }
    ends.forEach { (work, end) ->
        println("event=configuration.fleet_checkout_exhausted work=$work millis=${end["millis"]}")
        withClue("$work: $end") {
            end["failure"].textValue() shouldBe "CannotCreateTransactionException"
            end["millis"].longValue() shouldBeLessThan WORK_LIMIT_MILLIS
        }
    }
    withClue("one read, and one attempt to record why it failed") {
        val end = server.ask("timed reconcile")
        println("event=configuration.fleet_checkout_exhausted work=reconcile millis=${end["millis"]}")
        end["millis"].longValue() shouldBeLessThan 2 * WORK_LIMIT_MILLIS
    }
    server.shouldBeDegraded("store_unavailable", 1, 14)
    site.report(boot) shouldBe before
    withClue("the ordinary metadata path keeps its settings and its login while the refresh has nothing left") {
        server.ask("connection primary").shouldBeOpenedWith(OPERATOR_SECONDS * 1_000)
    }

    server.ask("refill")
    server.ask("tick")
    server.awaitState("normal", 1)
    server.ready() shouldBe 200
    val after = requireNotNull(site.report(boot))
    after["report_sequence"] shouldNotBe before?.get("report_sequence")
    after["health"].textValue() shouldBe "applied"
    server.status()["serving_boot_id"].textValue() shouldBe boot
    listOf("status", "prune").forEach { work -> withClue(work) { server.ask("timed $work")["failure"].isNull shouldBe true } }
    server.shouldOpenTheRefreshAlone(primary)
}

private const val OPERATOR_SECONDS = 47
private const val NAME = "dp-fleet-metadata"

/** The five seconds of the refresh's budget and the five of its socket grace (auth.md §8.6.1). */
private const val REFRESH_LIMIT_MILLIS = 10_000

/** A connection opened after it was asked for, with [millis] as its read limit, the option it was given and no right to delete. */
private fun JsonNode.shouldBeOpenedWith(millis: Int) {
    this["millis"].intValue() shouldBe millis
    this["openedAfterAsked"].booleanValue() shouldBe true
    this["application"].textValue() shouldBe NAME
    this["deleteRefusal"].textValue() shouldBe "42501"
}

private fun FleetServer.shouldOpenTheRefreshAlone(primary: JsonNode) {
    val refresh = ask("connection refresh")
    println("event=configuration.fleet_connection pool=refresh millis=${refresh["millis"]}")
    withClue("the refresh opens its own connections, under the same login: $refresh") {
        refresh.shouldBeOpenedWith(REFRESH_LIMIT_MILLIS)
        refresh["login"] shouldBe primary["login"]
    }
}
