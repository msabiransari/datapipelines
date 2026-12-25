package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import co.datapipelines.integration.ConfigurationApiClient.Companion.ROUTES
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * Runs [work] and requires that it wrote nothing: no revision, receipt or success audit, and the same head and values. A
 * refused save keeps its failure row; the cases that care count those rows themselves.
 */
internal fun <T> FleetInstallation.unchangedBy(work: () -> T): T {
    val head = head()
    val snapshot = readApiRevision(head.revision)
    val before = configurationLedger()
    val result = work()
    withClue("nothing may be written") {
        head() shouldBe head
        readApiRevision(head.revision) shouldBe snapshot
        configurationLedger().copy(failures = before.failures) shouldBe before
    }
    return result
}

/** No stored row of the configuration tables holds [text]. */
internal fun FleetInstallation.shouldHoldNo(text: String) {
    val tables = listOf("state", "settings", "revisions", "commands", "audit").map { "system_config_$it" }
    for (table in tables) {
        withClue(table) { count("SELECT count(*) FROM public.$table t WHERE t::text LIKE '%$text%'") shouldBe 0 }
    }
}

/**
 * The seven routes as each kind of caller sends them. A live super admin with current MFA succeeds with and without a
 * workspace; every other member role, a demoted or factor-reset super admin, both key kinds and an anonymous caller get the
 * existing denial with no configuration data, and nothing is written.
 */
internal fun FleetServer.walksEverySession(site: FleetInstallation) {
    val api = ConfigurationApiClient(this)
    val (_, bare) = site.seatPerson("bare-admin", null, admin = true, workspace = null)
    for (cookie in listOf(FleetServer.session, bare)) {
        verifyEditorPage(api, cookie, listOf(200))
        for ((method, route) in ROUTES) {
            withClue("super admin $method $route") {
                val first = site.configurationLedger()
                val result = api.answerRoute(site, method, route, cookie)
                result.statusCode() shouldBe 200
                result.answerJson.hasNonNull("data") shouldBe true
                result.answerCacheControl!! shouldContain "no-store"
                val count = if (method == "PUT") 2 else 0
                site.configurationLedger().let {
                    it.revisions shouldBe first.revisions + count
                    it.receipts shouldBe first.receipts + count
                    it.successes shouldBe first.successes + count
                }
            }
        }
    }
    val (demoted, demotedCookie) = site.seatPerson("demoted-admin", "workspace_admin", admin = true)
    site.demoteFromSuperAdmin(demoted)
    val (reset, resetCookie) = site.seatPerson("reset-admin", "workspace_admin", admin = true)
    site.resetFactor(reset)
    val refused =
        listOf("viewer", "author", "promoter", "workspace_admin").map { role ->
            role to site.seatPerson("member-$role", role, admin = false).second
        } +
            listOf("demoted super admin" to demotedCookie, "factor-reset super admin" to resetCookie, "anonymous" to null)
    for ((who, cookie) in refused) {
        verifyEditorPage(api, cookie, if (cookie == null) listOf(302, 401) else listOf(401, 403))
        for ((method, route) in ROUTES) {
            withClue("$who $method $route") {
                site.unchangedBy {
                    val answer = api.answerRoute(site, method, route, cookie)
                    (answer.statusCode() in setOf(401, 403)) shouldBe true
                    answer.answerCode!! shouldStartWith "auth."
                    answer.shouldHideReceipt()
                    answer.answerJson.has("data") shouldBe false
                    answer.answerCacheControl!! shouldContain "no-store"
                }
            }
        }
    }
    checkDeniedKeys(site, api)
}

private fun verifyEditorPage(
    api: ConfigurationApiClient,
    cookie: String?,
    statuses: List<Int>,
    headers: List<Pair<String, String>> = emptyList(),
) {
    val page = api.send(ConfigurationCall("GET", "/admin/configuration", cookie = cookie, headers = headers, origin = null))
    withClue("configuration page status ${page.statusCode()} expected $statuses") {
        (page.statusCode() in statuses) shouldBe true
        page.answerCacheControl.orEmpty() shouldContain "no-store"
        page.body().contains("id=\"configuration-editor\"") shouldBe (statuses == listOf(200))
        page.body().contains("configuration-save") shouldBe (statuses == listOf(200))
    }
}

private fun FleetServer.checkDeniedKeys(
    site: FleetInstallation,
    api: ConfigurationApiClient,
) {
    val kinds =
        listOf("""{"name":"config-endpoint","kind":"endpoint"}""") +
            listOf("author", "promoter", "workspace_admin").map { role ->
                """{"name":"config-mcp-$role","kind":"mcp","role":"$role"}"""
            }
    for (kind in kinds) {
        val key = post("/api/v1/auth/api-keys", kind)["key"].asText()
        val credential = listOf("DP-API-Key" to key)
        verifyEditorPage(api, null, listOf(401, 403), credential)
        for ((method, route) in ROUTES) {
            withClue("key $kind $method $route") {
                site.unchangedBy {
                    val call = api.routeCall(site, method, route, null).let { it.copy(headers = it.headers + ("DP-API-Key" to key)) }
                    val answer = api.send(call)
                    (answer.statusCode() in setOf(401, 403)) shouldBe true
                    answer.answerJson.has("data") shouldBe false
                    answer.answerCacheControl!! shouldContain "no-store"
                    answer.shouldHideReceipt()
                }
            }
        }
    }
}

/** The call of one route, as the walk sends it: the save is a no-change replay-free edit at the current tag. */
internal fun ConfigurationApiClient.routeCall(
    site: FleetInstallation,
    method: String,
    route: String,
    cookie: String?,
): ConfigurationCall =
    when (method) {
        "GET" -> {
            ConfigurationCall("GET", "$BASE/$route", cookie = cookie, origin = null)
        }

        "POST" -> {
            change("POST", route, window(FleetInstallation.REVISED_WINDOW + 1), listOf(tag(site.head())), cookie)
        }

        else -> {
            change("PUT", route, window(FleetInstallation.REVISED_WINDOW + 1), listOf(tag(site.head())), cookie).let {
                it.copy(headers = it.headers + ("Idempotency-Key" to UUID.randomUUID().toString()))
            }
        }
    }

internal fun ConfigurationApiClient.answerRoute(
    site: FleetInstallation,
    method: String,
    route: String,
    cookie: String?,
): HttpResponse<String> {
    val answer = send(routeCall(site, method, route, cookie))
    // A successful save moves the head; put the window back so the next caller edits the same value again.
    if (method == "PUT" && answer.statusCode() == 200) {
        val stored = site.readApiRevision(site.head().revision)
        stored["values_json"][ActivitySetting.KEY].intValue() shouldBe FleetInstallation.REVISED_WINDOW + 1
        val back = change("PUT", route, window(FleetInstallation.REVISED_WINDOW), listOf(tag(site.head())), cookie)
        send(back.copy(headers = back.headers + ("Idempotency-Key" to UUID.randomUUID().toString()))).statusCode() shouldBe 200
        site.readApiRevision(site.head().revision)["values_json"][ActivitySetting.KEY].intValue() shouldBe FleetInstallation.REVISED_WINDOW
    }
    return answer
}

/**
 * A save (or the retry of [operation]) waits for the singleton that another connection holds; meanwhile [change] commits a
 * loss of authority; then the lock is released. The save is refused with the existing denial and writes one failure row.
 */
internal fun FleetInstallation.refusedWhileWaiting(
    api: ConfigurationApiClient,
    cookie: String,
    person: UUID,
    reset: Boolean,
    operation: String = UUID.randomUUID().toString(),
    proposal: String = window(6),
    ifMatch: String? = null,
    change: () -> Unit,
) {
    val correlation = UUID.randomUUID()
    val before = configurationLedger()
    val head = head()
    val start = now()
    holdingTheSingleton { release ->
        val save = CompletableFuture.supplyAsync { api.save(proposal, listOf(ifMatch ?: tag(head)), operation, cookie, correlation) }
        FleetServer.awaitTrue("the save waits for the singleton") { someoneWaitsForTheSingleton() }
        change()
        release()
        val answer = save.join()
        withClue(answer.body()) {
            answer.statusCode() shouldBe if (reset) 401 else 403
            answer.answerCode shouldBe if (reset) "auth.mfa_required" else "auth.role_required"
            answer.answerJson["error"]["details"]["reason"].textValue() shouldBe
                if (reset) "mfa_assurance_required" else "super_admin_required"
            answer.answerJson.has("data") shouldBe false
            answer.body().contains("operation_id") shouldBe false
            answer.shouldHideReceipt()
            answer.answerCacheControl!! shouldContain "no-store"
        }
    }
    assertFailureRow(correlation, start, now(), "save", "denied", person)
    head() shouldBe head
    configurationLedger().let { after ->
        after.copy(failures = before.failures) shouldBe before
        after.failures shouldBe before.failures + 1
    }
}

internal fun FleetInstallation.assertFailureRow(
    correlation: UUID,
    start: OffsetDateTime,
    end: OffsetDateTime,
    action: String,
    reason: String,
    actor: UUID = FleetControls.ADMIN,
    target: co.datapipelines.application.configuration.ConfigurationHead? = null,
) {
    val row = failuresOf(correlation).single()
    withClue("$action $correlation") {
        row["action"] shouldBe action
        row["reason_code"] shouldBe reason
        row["actor"] shouldBe actor.toString()
        row["changes"] shouldBe "[]"
        val recorded = (row["recorded_at"] as Timestamp).toInstant()
        (recorded in start.toInstant()..end.toInstant()) shouldBe true
        withClue("trusted target for $action") { row["generation"] shouldBe target?.generation }
        withClue("trusted revision for $action") { row["revision"] shouldBe target?.revision }
    }
}

/** The five diagnostic reads answer from a consistent primary read, and refuse when that read fails. */
internal fun FleetServer.diagnosticsAnswer(
    site: FleetInstallation,
    api: ConfigurationApiClient,
) {
    val reads = listOf("catalog", "values", "status", "history", "history/${site.head().revision}")
    reads.forEach { withClue("degraded $it") { api.get(it).statusCode() shouldBe 200 } }
    site.execute("REVOKE SELECT ON public.system_config_revisions, public.system_config_instances FROM ${MetadataLogins.RUNTIME}")
    try {
        reads.forEach { route ->
            withClue("failed read $route") {
                val answer = api.get(route)
                answer.statusCode() shouldBe 503
                answer.answerCode shouldBe "configuration.unavailable"
                answer.answerCacheControl!! shouldContain "no-store"
                answer.shouldRejectConfiguration(503, "configuration.unavailable")
            }
        }
    } finally {
        site.execute(
            "GRANT SELECT ON public.system_config_revisions, public.system_config_instances TO ${MetadataLogins.RUNTIME}",
        )
    }
    reads.forEach { withClue("restored $it") { api.get(it).statusCode() shouldBe 200 } }
}

/** A new overview capture is refused with the fixed page, while unrelated work and the public help go on. */
internal fun FleetServer.overviewIsRefused() {
    val page = get("/overview/pipelines", FleetServer.session)
    page.statusCode() shouldBe 503
    page.headers().firstValue("Cache-Control").orElse("") shouldContain "no-store"
    page.body() shouldContain "Overview unavailable"
    get("/api/v1/pipelines", FleetServer.session).statusCode() shouldBe 200
    get("/docs/configuration", null).statusCode() shouldBe 200
}

/** How often this server has logged a failed write of the command service. */
internal fun FleetServer.commandStorageFailures(): Int = Regex("event=configuration.storage_failed work=command\\b").findAll(logs()).count()

/** Makes every audit insert of this database fail, for [work] only. */
internal fun FleetInstallation.failingAuditInserts(work: () -> Unit) {
    execute(
        "CREATE FUNCTION public.fail_config_audit() RETURNS trigger LANGUAGE plpgsql AS " +
            "\$\$ BEGIN RAISE EXCEPTION 'audit insert refused by the test'; END \$\$",
    )
    execute(
        "CREATE TRIGGER fail_config_audit BEFORE INSERT ON public.system_config_audit " +
            "FOR EACH ROW EXECUTE FUNCTION public.fail_config_audit()",
    )
    try {
        work()
    } finally {
        execute("DROP TRIGGER fail_config_audit ON public.system_config_audit")
        execute("DROP FUNCTION public.fail_config_audit()")
    }
}

/** A change of the instance report that the tags must not see. */
internal fun FleetInstallation.reportHeartbeat(server: FleetServer) {
    val boot = server.status()["serving_boot_id"].textValue()
    val sequence = report(boot)?.get("report_sequence")?.longValue()
    server.ask("tick")
    FleetServer.awaitTrue("a new report") { report(boot)?.get("report_sequence")?.longValue() != sequence }
}

/** The data of [this] has the fields and types of the example resource, and no other field. */
internal fun ConfigurationAnswer.shouldMatchResource(example: String) {
    withClue(body()) {
        statusCode() shouldBe 200
        answerCacheControl!! shouldContain "no-store"
        answerJson["data"].shouldMatchExample(example)
    }
}

internal fun JsonNode.shouldMatchExample(example: String) {
    val failures = mutableListOf<String>()
    sameShape(this, fleetGolden(example), "$", failures)
    withClue("$example: $this") { failures.shouldBeEmpty() }
}

/**
 * The members of these objects are keyed by setting, or (constraints) by the rules of a type: their values are compared, and
 * their names only against the example's set.
 */
private val KEYED = setOf("values", "origins", "versions", "settings", "constraints")

private val OPTIONAL_API_FIELDS =
    setOf(
        "observed_at",
        "applied_revision",
        "attempted_revision",
        "actual",
        "reason_code",
        "alias",
        "serving_boot_id",
        "next_cursor",
        "before",
        "after",
    )

private fun sameShape(
    actual: JsonNode,
    example: JsonNode,
    at: String,
    failures: MutableList<String>,
    subset: Boolean = false,
) {
    val required = at.substringAfterLast('.') !in OPTIONAL_API_FIELDS && !at.endsWith(".startup_input.value")
    if (actual.isNull && !example.isNull && required) {
        failures += "$at must carry a value"
    }
    if (actual.isNull || example.isNull) return
    when {
        example.isObject && at.substringAfterLast('.') in KEYED -> keyedShape(actual, example, at, failures, subset)
        example.isObject -> objectShape(actual, example, at, failures, subset)
        example.isArray -> arrayShape(actual, example, at, failures, subset)
        actual.nodeType != example.nodeType -> failures += "$at is ${actual.nodeType}, the example ${example.nodeType}"
    }
}

private fun keyedShape(
    actual: JsonNode,
    example: JsonNode,
    at: String,
    failures: MutableList<String>,
    subset: Boolean,
) {
    if (!actual.isObject) failures += "$at is not an object"
    if (at.endsWith(".constraints")) {
        val unknown = actual.fieldNames().asSequence().toSet() - example.fieldNames().asSequence().toSet()
        if (unknown.isNotEmpty()) failures += "$at has $unknown beyond the example"
    }
    val sample = example.elements().asSequence().firstOrNull { !it.isNull } ?: return
    actual.elements().forEach { value -> sameShape(value, sample, "$at.*", failures, subset) }
}

private fun objectShape(
    actual: JsonNode,
    example: JsonNode,
    at: String,
    failures: MutableList<String>,
    subset: Boolean,
) {
    if (!actual.isObject) {
        failures += "$at is not an object"
        return
    }
    val have = actual.fieldNames().asSequence().toSet()
    val want = example.fieldNames().asSequence().toSet()
    if (if (subset) !want.containsAll(have) else have != want) failures += "$at has $have, the example $want"
    (have intersect want).forEach { sameShape(actual[it], example[it], "$at.$it", failures, subset) }
}

/** An item's fields follow its type or action: compared with the example of the same kind, else only within its fields. */
private fun arrayShape(
    actual: JsonNode,
    example: JsonNode,
    at: String,
    failures: MutableList<String>,
    subset: Boolean,
) {
    if (!actual.isArray) failures += "$at is not an array"
    for (item in actual) {
        val same = DISCRIMINATORS.firstNotNullOfOrNull { field -> example.firstOrNull { it.has(field) && it[field] == item[field] } }
        (same ?: example.firstOrNull())?.let { sameShape(item, it, "$at[]", failures, subset || same == null) }
    }
}

/** The fields that say which kind of item an array holds. */
private val DISCRIMINATORS = listOf("type", "action")

/**
 * #1363 r3 R1-2 through the route: a good reading at t, then a fresh failed attempt against a newer head, on a build with two
 * keys. The key in use with another value reads 99 and unknown, its sibling its own new value from the database, both rows
 * name the failed attempt, and the reading keeps t until it expires.
 */
internal fun Fleet.failedAttemptReadsThroughTheRoute() {
    val site = FleetInstallation.revised.copy("api_attempt")
    val server = start(site, listOf(FleetCatalog.ADDITIVE.option), properties = Fleet.QUIET_TIMERS + EXPIRING)
    val api = ConfigurationApiClient(server)
    val boot = server.status()["serving_boot_id"].textValue()
    val row = { requireNotNull(site.report(boot)) }
    val applied = site.head().revision
    val baseline = site.readApiRevision(applied)["values_json"]
    baseline[ActivitySetting.KEY].intValue() shouldBe FleetInstallation.REVISED_WINDOW
    baseline[FleetCatalog.ADDED_KEY].intValue() shouldBe 5
    server.ask("alter 99")
    site.database.saveWindow(6, FleetCatalog.ADDED_KEY)
    val target = site.database.saveWindow(7, ActivitySetting.KEY)
    val stored =
        site.migrator.queryForObject(
            "SELECT values_json::text FROM public.system_config_revisions WHERE generation = ? AND revision = ?",
            String::class.java,
            target.generation,
            target.revision,
        )
    val values = parsedJson(requireNotNull(stored))
    values[ActivitySetting.KEY].intValue() shouldBe 7
    values[FleetCatalog.ADDED_KEY].intValue() shouldBe 6
    FleetServer.awaitTrue("a failed attempt at revision ${target.revision}") {
        row()["attempted_revision"]?.longValue() == target.revision
    }
    val first = row()
    (first.time("attempted_at") > first.time("sampled_at")) shouldBe true
    (site.now() < first.time("expires_at")) shouldBe true
    val failed = api.attemptedSettings(boot, first, applied, target.revision)
    (site.now() < first.time("expires_at")) shouldBe true
    failed[ActivitySetting.KEY].shouldReportAttempt("failed", "readback_mismatch", "unknown", 99)
    failed[FleetCatalog.ADDED_KEY].shouldReportAttempt("failed", "readback_mismatch", "database", 6)
    FleetServer.awaitTrue("a failed attempt after expiry") { row().let { it.time("attempted_at") > it.time("expires_at") } }
    val later = row()
    listOf("applied_revision", "sampled_at", "expires_at", "prune_at").forEach {
        withClue(it) { later[it] shouldBe first[it] }
    }
    for ((key, good) in mapOf(ActivitySetting.KEY to FleetInstallation.REVISED_WINDOW, FleetCatalog.ADDED_KEY to 5)) {
        for (sample in listOf(first, later)) {
            sample["observations_json"][key]["actual"].intValue() shouldBe good
        }
    }
    (later["report_sequence"].longValue() > first["report_sequence"].longValue()) shouldBe true
    val expired = api.attemptedSettings(boot, first, applied, target.revision)
    expired[ActivitySetting.KEY].shouldReportAttempt("unknown", "expired", "database", FleetInstallation.REVISED_WINDOW)
    expired[FleetCatalog.ADDED_KEY].shouldReportAttempt("unknown", "expired", "database", 5)
    server.ask("alter none")
    server.close()
}

private fun ConfigurationApiClient.attemptedSettings(
    boot: String,
    first: JsonNode,
    applied: Long,
    attempted: Long,
): JsonNode {
    val answer = get("status")
    answer.statusCode() shouldBe 200
    val data = answer.answerJson["data"]
    data["serving_boot_id"].textValue() shouldBe boot
    val instance = data["instances"].single { it["boot_id"].textValue() == boot }
    instance.time("observed_at").toInstant() shouldBe first.time("sampled_at").toInstant()
    instance["applied_revision"].longValue() shouldBe applied
    instance["attempted_revision"].longValue() shouldBe attempted
    return instance["settings"]
}

private fun JsonNode.shouldReportAttempt(
    status: String,
    reason: String,
    source: String,
    value: Int,
) {
    withClue(this) {
        listOf("status", "reason_code", "source").map { this[it].textValue() } shouldBe listOf(status, reason, source)
        this["actual"].intValue() shouldBe value
    }
}

private val EXPIRING =
    mapOf("datapipelines.configuration.reconcile-seconds" to "1", "datapipelines.configuration.expiry-seconds" to "6")

/**
 * Every registered route, public and Business mappings included, a fresh and an established MCP client, a static asset, the
 * public docs, /info and a preflight: all refused 503 with no-store and the correlation id, even anonymous. Only the two
 * probes pass. API paths get the envelope whatever Accept says; elsewhere the page only for an explicit HTML Accept.
 */
internal fun FleetServer.walksTheLatch(
    established: ConfigurationHelpMcp,
    refusal: String,
) {
    val api = ConfigurationApiClient(this)
    val mappings = ask("mappings").toList()
    val discovered = mappings.map { it["method"].textValue() to it["pattern"].textValue() }.toSet()
    val walked = mutableSetOf<Pair<String, String>>()
    for (mapping in mappings) {
        val method = mapping["method"].textValue()
        val path = mapping["path"].textValue()
        if (method == "GET" && path in PROBES) {
            walked += method to mapping["pattern"].textValue()
            continue
        }
        for (cookie in listOf(FleetServer.session, null)) {
            val answer = api.send(ConfigurationCall(method, path, body = if (method in BODIES) ByteArray(0) else null, cookie = cookie))
            withClue("$method $path signed in: ${cookie != null}") { answer.shouldBeTheLatch(path) }
        }
        walked += method to mapping["pattern"].textValue()
    }
    walked shouldBe discovered
    withClue("all seven configuration routes and the role walk's floor are walked") {
        val configuration = ROUTES.map { (method, route) -> method to "$BASE/${route.replace("history/2", "history/{revision}")}" }
        configuration.filter { it in walked } shouldBe configuration
        (walked.size >= MINIMUM_WALKED) shouldBe true
    }
    println("event=latch.walk discovered=${discovered.size} walked=${walked.size}")
    established.invoke("tools/call", HELP_TOOL).shouldBeTheLatch("/mcp")
    established.invoke("tools/list", emptyMap()).shouldBeTheLatch("/mcp")
    ConfigurationHelpMcp(origin, null).invoke("initialize", HELP_INITIALIZATION).shouldBeTheLatch("/mcp")
    for (path in listOf("/css/app.css", "/docs/configuration", "/info", "/", "/login")) {
        api.send(ConfigurationCall("GET", path, cookie = null, origin = null)).shouldBeTheLatch(path)
    }
    api.checkAllowedOrigin(latched = true)
    api.checkDashboardRefusals(refusal)
    api.send(ConfigurationCall("GET", "$BASE/status", headers = listOf("Accept" to "text/html"))).shouldBeTheLatch("$BASE/status")
    val forms = mapOf("text/html" to "text/html", "*/*" to "text/plain", null to "text/plain", "text/html;q=0" to "text/plain")
    for ((accept, type) in forms) {
        val headers = listOfNotNull(accept?.let { "Accept" to it })
        val answer = api.send(ConfigurationCall("GET", "/pipelines", cookie = null, origin = null, headers = headers))
        withClue("Accept $accept") {
            answer.shouldBeTheLatch("/pipelines")
            answer.body() shouldBe if (type == "text/html") REFUSAL_PAGE else REFUSAL_TEXT
            answer.headers().firstValue("Content-Type").orElse("") shouldStartWith type
        }
    }
    for (probe in listOf("/health", "/ready")) {
        val answer = api.send(ConfigurationCall("GET", probe, cookie = null, origin = null))
        withClue(probe) {
            answer.answerCode shouldBe null
            answer.statusCode() shouldBe if (probe == "/health") 200 else 503
        }
    }
    health()["status"].textValue() shouldBe "UP"
}

private val BODIES = setOf("POST", "PUT", "PATCH", "DELETE")

/** The two requests that pass the latch, to their own answers. */
private val PROBES = setOf("/health", "/ready")

/** The role walk's floor of walked routes (RoleWalkE2eTest.MINIMUM_ROUTES). */
private const val MINIMUM_WALKED = 368

internal fun ConfigurationAnswer.shouldBeTheLatch(path: String) {
    withClue("${statusCode()} ${body().take(200)}") {
        statusCode() shouldBe 503
        answerCacheControl shouldBe "no-store"
        headers().firstValue("DP-Correlation-Id").isPresent shouldBe true
        headers().firstValue("Access-Control-Allow-Origin").isPresent shouldBe false
        if (path.startsWith("/api/") || path.startsWith("/mcp")) {
            answerCode shouldBe "configuration.unavailable"
            answerJson["error"]["message"].textValue() shouldBe "Managed configuration is unavailable on this server"
            answerJson["error"]["user_message"].textValue() shouldBe
                "Settings are temporarily unavailable on this server. Try again in a moment."
        }
    }
}

/**
 * The configuration answers and refusals of one phase reach the origin through the caching proxy on every repeat, stay
 * no-store, and equal the direct answer.
 */
internal fun ConfigurationCachingProxy.reachesTheOrigin(
    through: ConfigurationApiClient,
    direct: ConfigurationApiClient,
    phase: String,
    client: ConfigurationHelpMcp,
    live: ConfigurationHelpMcp,
) {
    for (route in listOf("catalog", "values", "status")) {
        val path = "$BASE/$route"
        val before = originRequests(path)
        val answers = List(2) { through.get(route) }
        withClue("$phase $route") {
            originRequests(path) shouldBe before + 2
            answers.forEach { it.answerCacheControl!! shouldContain "no-store" }
            answers.first().statusCode() shouldBe direct.get(route).statusCode()
            answers.first().answerCode shouldBe direct.get(route).answerCode
        }
    }
    val path = "/mcp"
    val accept = "application/json, text/event-stream"
    val before = originRequests(path, accept)
    val expected = live.invoke("tools/call", HELP_TOOL)
    val proxied = List(2) { client.invoke("tools/call", HELP_TOOL) }
    originRequests(path, accept) shouldBe before + 2
    if (phase == "latched") {
        expected.shouldBeTheLatch(path)
        proxied.forEach { it.shouldBeTheLatch(path) }
        val page = ConfigurationHelpRoute.indexes.first()
        purge(page.path)
        val count = originRequests(page.path)
        repeat(2) {
            page.read(uri).shouldBeTheLatch(page.path)
            originRequests(page.path) shouldBe count + it + 1
        }
    } else {
        expected.statusCode() shouldBe 200
        val result = expected.answerJson["result"]
        result["isError"].booleanValue() shouldBe false
        result["content"].first()["text"].textValue() shouldContain ConfigurationHelpMcp.NAME
        proxied.forEach {
            it.statusCode() shouldBe 200
            val actual = it.answerJson["result"]
            actual["isError"] shouldBe result["isError"]
            actual["content"] shouldBe result["content"]
            actual["_meta"]["correlation_id"] shouldNotBe result["_meta"]["correlation_id"]
        }
    }
}
