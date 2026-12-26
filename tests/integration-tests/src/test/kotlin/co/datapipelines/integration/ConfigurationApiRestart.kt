package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.ROUTES
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe

internal const val REFUSAL_TEXT = "Settings are unavailable on this server. It must be restarted before it can serve again.\n"
internal val REFUSAL_PAGE =
    "<!DOCTYPE html><html lang=\"en\"><head><meta charset=\"utf-8\"><title>Unavailable</title></head><body>" +
        "<h1>Unavailable</h1><p>" + REFUSAL_TEXT.trimEnd() + "</p></body></html>\n"

internal val HELP_INITIALIZATION =
    mapOf(
        "protocolVersion" to "2025-06-18",
        "capabilities" to emptyMap<String, Any>(),
        "clientInfo" to mapOf("name" to "admission", "version" to "1"),
    )
internal val HELP_TOOL = mapOf("name" to "docs_list", "arguments" to mapOf("area" to "core"))

internal fun ConfigurationHelpMcp.shouldInitializeHelp() {
    val answer = invoke("initialize", HELP_INITIALIZATION)
    answer.statusCode() shouldBe 200
    answer.answerJson["result"].hasNonNull("serverInfo") shouldBe true
    discovery()
}

internal fun Fleet.checkAdmissionRestart(
    business: Boolean,
    refusal: String,
) {
    val site = FleetInstallation.revised.copy("api_latched_$business")
    val properties = Fleet.QUIET_TIMERS + ("datapipelines.business.enabled" to "$business")
    val peer = start(site, properties = properties)
    val key = ConfigurationHelpMcp.mint(peer)
    val established = ConfigurationHelpMcp(peer.origin, key)
    established.shouldInitializeHelp()
    val boot = peer.status()["serving_boot_id"].textValue()
    val initialBoot = peer.pid
    val api = ConfigurationApiClient(peer)
    api.checkAllowedOrigin(latched = false)
    val damage = FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION
    damage.inflict(site)
    peer.ask("tick")
    peer.shouldBeLatched(damage.reason)
    println("event=latch.posture business=$business phase=damaged boot=$boot")
    peer.walksTheLatch(established, refusal)
    damage.repair(site)
    peer.ask("tick")
    val hints = peer.reads("HINT")
    channel().publish("""{"generation":"${site.head().generation}","revision":${site.head().revision}}""".encodeToByteArray())
    FleetServer.awaitTrue("a hint after the repair") { peer.reads("HINT") > hints }
    peer.shouldBeLatched(damage.reason)
    peer.pid shouldBe initialBoot
    println("event=latch.posture business=$business phase=repaired boot=$boot")
    peer.walksTheLatch(established, refusal)
    peer.close()
    start(site, properties = properties).use { replacement ->
        replacement.ready() shouldBe 200
        replacement.pid shouldNotBe initialBoot
        val live = ConfigurationApiClient(replacement)
        val status = live.get("status")
        status.statusCode() shouldBe 200
        status.answerJson["data"]["serving_boot_id"].textValue() shouldNotBe boot
        for ((method, route) in ROUTES) {
            withClue("$method $route after restart") {
                live.answerRoute(site, method, route, FleetServer.session).statusCode() shouldBe 200
            }
        }
        ConfigurationHelpMcp(replacement.origin, key).shouldInitializeHelp()
    }
}

internal fun ConfigurationApiClient.checkAllowedOrigin(latched: Boolean) {
    val allowed = "http://localhost:8080"
    val path = "/api/v1/pipelines"
    val get = ConfigurationCall("GET", path, origin = allowed, csrf = false)
    val preflight = get.copy(method = "OPTIONS", cookie = null, headers = listOf("Access-Control-Request-Method" to "GET"))
    for (call in listOf(get, preflight)) {
        val response = send(call)
        if (latched) {
            response.shouldBeTheLatch(path)
        } else {
            response.statusCode() shouldBe 200
            response.headers().firstValue("Access-Control-Allow-Origin").orElse(null) shouldBe allowed
        }
    }
}

internal fun ConfigurationApiClient.checkDashboardRefusals(refusal: String) {
    val fields = refusal.split('|').map { it.trim().removeSurrounding("\"").removeSurrounding("\u0060") }
    val runtime = "/api/v1/dashboards/00000000-0000-4000-8000-000000001365/runtime"
    val calls = listOf("GET" to "config", "POST" to "parameters", "POST" to "visualizations", "POST" to "refreshes/1/abort")
    for ((method, suffix) in calls) {
        val path = "$runtime/$suffix"
        val answer = send(ConfigurationCall(method, path, cookie = null, body = if (method == "GET") null else "{}".encodeToByteArray()))
        answer.shouldBeTheLatch(path)
        answer.statusCode() shouldBe fields[1].toInt()
        answer.answerCode shouldBe fields[2]
        answer.answerJson["error"]["message"].textValue() shouldBe fields[5]
        answer.answerJson["error"]["user_message"].textValue() shouldBe fields[6]
    }
}
