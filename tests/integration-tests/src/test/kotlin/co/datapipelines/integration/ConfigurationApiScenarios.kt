package co.datapipelines.integration

import co.datapipelines.application.configuration.ProductionRunningValues
import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import co.datapipelines.integration.ConfigurationApiClient.Companion.ROUTES
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldStartWith
import java.net.URI
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Instant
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

/** What one kind of refused caller gets: an HTML reader of the page, any other reader of it, and each route. */
internal data class ConfigurationRefusal(
    val status: Int,
    val code: String,
    val reason: String? = null,
    /** Where an HTML reader is sent, or null when the refusal itself is the answer. */
    val location: String? = null,
    val sessionRemoved: Boolean = false,
)

/** A caller of the walk. [cookie] is its whole `Cookie` header: a caller without a session still sends the CSRF pair. */
private class ConfigurationCaller(
    val who: String,
    val refusal: ConfigurationRefusal,
    val cookie: String?,
    val credential: Pair<String, String>? = null,
) {
    /** What the request carried, by name only. */
    val carrier = credential?.first ?: if (E2eSession.COOKIE + "=" in cookie.orEmpty()) E2eSession.COOKIE else "none"

    fun sends(call: ConfigurationCall) = call.copy(cookie = cookie, headers = call.headers + listOfNotNull(credential))
}

/**
 * The page and the seven routes as each kind of caller sends them, in one [business] setting that the database confirms. A
 * live super admin with current MFA succeeds as a member, with no membership, and at the end on an instance without an active
 * workspace. Every other caller gets its own existing refusal with no configuration data, and nothing is written. A refused
 * write carries all that a valid one carries except the authority, so no refusal here is one of a missing CSRF token.
 */
internal fun FleetServer.walksEverySession(
    site: FleetInstallation,
    business: Boolean,
) {
    withClue("the service schema of the Business setting") { site.holdsBusinessSchema() shouldBe business }
    println("1366-caller|http|business=$business")
    val api = ConfigurationApiClient(this)
    val (bareId, bare) = site.seatPerson("bare-admin", null, admin = true, workspace = null)
    site.memberships(bareId) shouldBe 0
    api.admits(site, "super admin, member", FleetServer.session)
    api.admits(site, "super admin, no membership", bare)
    for (role in listOf("viewer", "author", "promoter", "workspace_admin")) {
        val member = site.seatPerson("member-$role", role, admin = false).second
        api.refuses(site, ConfigurationCaller(role, ROLE_REQUIRED, member))
    }
    for (role in listOf("workspace_admin", null)) {
        checkLostSessions(site, api, role)
        checkDemotion(site, api, role)
    }
    val sessionless = "${E2eSession.CSRF_COOKIE}=${E2eSession.CSRF_TOKEN}"
    api.refuses(site, ConfigurationCaller("no session", NO_SESSION, sessionless))
    checkDeniedKeys(site, api, sessionless)
    val bearer = "Authorization" to "Bearer ${UUID.randomUUID()}"
    api.refuses(site, ConfigurationCaller("an unverified Business bearer", NO_SESSION, sessionless, bearer))
    site.memberships(bareId) shouldBe 0
    // Last: nothing on this site has an active workspace after it.
    checkEmptyInstance(site, api, bareId, bare)
}

/** The page and every route answer this caller, and only its own two saves are written. */
private fun ConfigurationApiClient.admits(
    site: FleetInstallation,
    who: String,
    cookie: String,
) {
    for (accept in listOf(HTML, null)) {
        val page = send(pageCall(accept).copy(cookie = cookie))
        observed(who, page, E2eSession.COOKIE)
        withClue("$who page") {
            page.statusCode() shouldBe 200
            page.answerCacheControl.orEmpty() shouldContain "no-store"
            page.body().contains("id=\"configuration-editor\"") shouldBe true
            page.body().contains("configuration-save") shouldBe true
            page.body().contains("href=\"/admin/configuration\"") shouldBe true
        }
    }
    for ((method, route) in ROUTES) {
        withClue("$who $method $route") {
            val first = site.configurationLedger()
            val result = answerRoute(site, method, route, cookie)
            observed(who, result, E2eSession.COOKIE)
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

/** The page for both kinds of reader and every route refuse this caller in its own way, and nothing is written. */
private fun ConfigurationApiClient.refuses(
    site: FleetInstallation,
    caller: ConfigurationCaller,
) {
    val refusal = caller.refusal
    for (accept in listOf(HTML, null)) {
        val page = site.unchangedBy { send(caller.sends(pageCall(accept))) }
        observed(caller.who, page, caller.carrier)
        withClue("${caller.who} page as ${accept ?: "any type"}") {
            if (accept == null || refusal.location == null) {
                page.shouldRefuse(refusal)
            } else {
                page.statusCode() shouldBe 302
                val sent = page.headers().firstValue("Location").orElse("")
                (if (refusal.location == NO_WORKSPACE_PAGE) URI(sent).path else sent) shouldBe refusal.location
                page.answerCacheControl.orEmpty() shouldContain "no-store"
            }
            for (part in listOf("configuration-editor", ActivitySetting.KEY)) (part in page.body()) shouldBe false
            page.shouldTreatSession(refusal)
        }
    }
    for ((method, route) in ROUTES) {
        withClue("${caller.who} $method $route") {
            val answer = site.unchangedBy { send(caller.sends(routeCall(site, method, route, null))) }
            observed(caller.who, answer, caller.carrier)
            answer.shouldRefuse(refusal)
            answer.shouldHideReceipt()
            answer.shouldTreatSession(refusal)
        }
    }
}

private fun pageCall(accept: String?) =
    ConfigurationCall("GET", "/admin/configuration", headers = listOfNotNull(accept?.let { "Accept" to it }), origin = null)

private fun ConfigurationAnswer.shouldRefuse(refusal: ConfigurationRefusal) {
    statusCode() shouldBe refusal.status
    answerCode shouldBe refusal.code
    refusal.reason?.let { answerJson["error"]["details"]["reason"].textValue() shouldBe it }
    headers().firstValue("Location").isPresent shouldBe false
    answerJson.has("data") shouldBe false
    (ActivitySetting.KEY in body()) shouldBe false
    answerCacheControl!! shouldContain "no-store"
}

/** A session that is refused for itself is removed from the browser. Any other refusal leaves the cookie alone. */
private fun ConfigurationAnswer.shouldTreatSession(refusal: ConfigurationRefusal) {
    val named = headers().allValues("Set-Cookie").map(SetCookie::parse).filter { it.name == E2eSession.COOKIE }
    withClue("the session cookie is removed") {
        named.any { it.value.isEmpty() && it.deletes } shouldBe refusal.sessionRemoved
        named.size shouldBe if (refusal.sessionRemoved) 1 else 0
    }
}

/** One line of the caller table's evidence. It names what the request carried and never its value. */
private fun observed(
    who: String,
    answer: ConfigurationAnswer,
    carrier: String,
) {
    val request = answer.request()
    val body = answer.body().takeIf { it.startsWith("{") }?.let { answer.answerJson["error"] }
    val fields =
        listOf(
            who,
            request.method(),
            request.uri().path,
            request.headers().firstValue("Accept").orElse("-"),
            carrier,
            if (request.headers().firstValue(E2eSession.CSRF_HEADER).isPresent) "pair" else "exempt: DP-API-Key",
            answer.statusCode(),
            answer.headers().firstValue("Location").orElse("-"),
            body?.get("code")?.textValue() ?: "-",
            body?.get("details")?.get("reason")?.textValue() ?: "-",
        )
    println("1366-caller|http|" + fields.joinToString("|"))
}

/** A super admin who is admitted first and whose session or second factor then ends. A null [role] is no membership. */
private fun checkLostSessions(
    site: FleetInstallation,
    api: ConfigurationApiClient,
    role: String?,
) {
    val state = if (role == null) "no membership" else "member"
    val workspace = role?.let { FleetInstallation.WORKSPACE }
    val name = "lost-${role ?: "bare"}"
    val (person, cookie) = site.seatPerson(name, role, admin = true, workspace = workspace)
    val seats = if (role == null) 0 else 1
    site.memberships(person) shouldBe seats
    val now = Instant.now()

    fun signedAgain(
        subject: UUID = person,
        mfaAt: Long? = null,
        expiresAt: Instant = now.plusSeconds(HOUR_SECONDS),
    ) = E2eSession.cookieHeader(
        E2eSession.jwt(
            SharedApp.jwtSecret,
            subject.toString(),
            "$name@e2e.test",
            workspace,
            mfaAt = mfaAt,
            seedAuthenticator = false,
            expiresAt = expiresAt,
        ),
    )
    val system = requireNotNull(site.migrator.queryForObject("SELECT id FROM public.users WHERE kind = 'system'", UUID::class.java))
    val aged = now.epochSecond - SESSION_HOURS * HOUR_SECONDS - MINUTE_SECONDS
    // The token signed again without a change is admitted, so what follows is refused for the changed claim alone.
    api.admits(site, "super admin, $state, signed again", signedAgain())
    val changed =
        listOf(
            ConfigurationCaller("expired session, $state", EXPIRED, signedAgain(expiresAt = now.minusSeconds(MINUTE_SECONDS))),
            ConfigurationCaller("aged second factor, $state", FACTOR, signedAgain(mfaAt = aged)),
            ConfigurationCaller("the system identity, $state", INVALID, signedAgain(subject = system)),
        )
    changed.forEach { api.refuses(site, it) }
    api.admits(site, "super admin, $state", cookie)
    site.resetFactor(person)
    api.refuses(site, ConfigurationCaller("factor reset, $state", FACTOR, cookie))
    site.memberships(person) shouldBe seats
}

/** A super admin who is admitted first and then demoted. Without a membership the server finds no workspace for the person either. */
private fun checkDemotion(
    site: FleetInstallation,
    api: ConfigurationApiClient,
    role: String?,
) {
    val state = if (role == null) "no membership" else "member"
    val seats = if (role == null) 0 else 1
    val workspace = role?.let { FleetInstallation.WORKSPACE }
    val (demoted, demotedCookie) = site.seatPerson("demoted-${role ?: "bare"}", role, admin = true, workspace = workspace)
    site.memberships(demoted) shouldBe seats
    api.admits(site, "super admin, $state, before the demotion", demotedCookie)
    site.demoteFromSuperAdmin(demoted)
    api.refuses(site, ConfigurationCaller("demoted super admin, $state", if (role == null) NO_WORKSPACE else ROLE_REQUIRED, demotedCookie))
    site.memberships(demoted) shouldBe seats
}

private fun checkDeniedKeys(
    site: FleetInstallation,
    api: ConfigurationApiClient,
    sessionless: String,
) {
    fun mint(
        kind: String,
        role: String? = null,
    ): String {
        val fields = listOfNotNull("name" to "config-$kind-${role ?: "key"}", "kind" to kind, role?.let { "role" to it })
        val body = fields.joinToString(",", "{", "}") { (name, value) -> "\"$name\":\"$value\"" }
        val answer = api.send(ConfigurationCall("POST", "/api/v1/auth/api-keys", body.encodeToByteArray()))
        val key = answer.answerJson["data"]?.get("key")?.textValue()
        println("1366-mint|http|$kind|${role ?: "-"}|${answer.statusCode()}|key present: ${key != null}")
        // A kind that cannot be minted fails here and is never skipped.
        withClue("minting a key of kind $kind") { (answer.statusCode() to (key != null)) shouldBe (201 to true) }
        return requireNotNull(key)
    }
    val agents = listOf("author", "promoter", "workspace_admin").associateWith { mint("mcp", it) }
    val others = listOf("endpoint", "server", "dashboard").associateWith { mint(it) }
    val keys =
        agents.map { (role, key) -> Triple("mcp key, $role", "mcp", key) } +
            others.map { (kind, key) -> Triple("$kind key", kind, key) }
    for ((who, kind, key) in keys) {
        val refusal = ConfigurationRefusal(403, "endpoint.key_kind_refused", reason = "${kind}_key_off_surface")
        api.refuses(site, ConfigurationCaller(who, refusal, null, "DP-API-Key" to key))
    }
    val elsewhere =
        listOf(
            "the mcp key as a bearer" to ("Authorization" to "Bearer ${agents.getValue("workspace_admin")}"),
            "the server key as a promotion key" to ("DP-Promotion-Key" to others.getValue("server")),
        )
    for ((who, credential) in elsewhere) api.refuses(site, ConfigurationCaller(who, NO_SESSION, sessionless, credential))
}

/** The qualified person keeps the page and every route while no workspace of the instance is active. The state is read on both sides. */
private fun checkEmptyInstance(
    site: FleetInstallation,
    api: ConfigurationApiClient,
    person: UUID,
    cookie: String,
) {
    fun noWorkspaceAtAll() {
        site.count("SELECT count(*) FROM public.workspaces WHERE is_deleted = FALSE AND deactivated_at IS NULL") shouldBe 0
        site.memberships(person) shouldBe 0
        val content = api.send(ConfigurationCall("GET", "/api/v1/pipelines", cookie = cookie, origin = null))
        observed("super admin, empty instance", content, E2eSession.COOKIE)
        content.statusCode() shouldBe 404
        content.answerCode shouldBe "workspace.not_found"
    }
    site.migrator.update("UPDATE public.workspaces SET deactivated_at = now() WHERE deactivated_at IS NULL")
    withClue("before the empty instance's probes") { noWorkspaceAtAll() }
    api.admits(site, "super admin, empty instance", cookie)
    withClue("after the empty instance's probes") { noWorkspaceAtAll() }
}

private const val HTML = "text/html"
private const val NO_WORKSPACE_PAGE = "/workspaces"
private const val MINUTE_SECONDS = 60L
private const val HOUR_SECONDS = 3600L

/** The default of `datapipelines.auth.jwt.ttl-hours`, which this fleet does not set. */
private const val SESSION_HOURS = 8L
private val ROLE_REQUIRED = ConfigurationRefusal(403, "auth.role_required")
private val NO_WORKSPACE = ConfigurationRefusal(404, "workspace.not_found", location = NO_WORKSPACE_PAGE)
private val NO_SESSION = ConfigurationRefusal(401, "auth.api_key.missing", location = "/login")
private val EXPIRED = ConfigurationRefusal(401, "auth.session.expired", location = "/login", sessionRemoved = true)
private val INVALID = ConfigurationRefusal(401, "auth.session.invalid", location = "/login", sessionRemoved = true)
private val FACTOR = ConfigurationRefusal(401, "auth.mfa_required", location = "/login?error=mfa_required", sessionRemoved = true)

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

/** Compares `running_values` key set independently against `/catalog` descriptors for the same head. */
internal fun JsonNode.shouldMatchRunningValuesCatalog(catalog: JsonNode) {
    this["generation"] shouldBe catalog["generation"]
    this["revision"] shouldBe catalog["revision"]
    val running = this["running_values"]
    withClue("status must include running_values object") { running?.isObject shouldBe true }
    val actualKeys = running.fieldNames().asSequence().toSet()
    val expectedKeys = catalog["descriptors"].map { it["key"].textValue() }.toSet()
    actualKeys shouldBe expectedKeys
}

/** Falsification self-check proving `sameShape` and catalog reconciliation reject every invalid `running_values` shape. */
internal fun verifyRunningValuesShapeChecks() {
    val valid = fleetGolden("status/instances.json").deepCopy<ObjectNode>()
    valid.shouldMatchExample("status/instances.json")

    val maskedWithValue = valid.deepCopy()
    (maskedWithValue["running_values"]["test.window-note"] as ObjectNode).put("value", "leaked")
    shapeFailures(maskedWithValue, "status/instances.json").shouldNotBeEmpty()

    val badOrigin = valid.deepCopy()
    (badOrigin["running_values"]["test.window-days"] as ObjectNode).put("origin", "guessed")
    shapeFailures(badOrigin, "status/instances.json").shouldNotBeEmpty()

    val badState = valid.deepCopy()
    (badState["running_values"]["test.window-note"] as ObjectNode).put("state", "hidden")
    shapeFailures(badState, "status/instances.json").shouldNotBeEmpty()

    val missingKey = valid.deepCopy()
    (missingKey["running_values"] as ObjectNode).remove("test.window-note")
    val gen = valid["generation"].textValue()
    val rev = valid["revision"].longValue()
    val catalog =
        parsedJson(
            """{"generation":"$gen","revision":$rev,"descriptors":[{"key":"test.window-days"},{"key":"test.window-note"}]}""",
        )
    shouldThrow<AssertionError> { missingKey.shouldMatchRunningValuesCatalog(catalog) }
}

private fun shapeFailures(
    actual: JsonNode,
    example: String,
): List<String> = mutableListOf<String>().also { sameShape(actual, fleetGolden(example), "$", it) }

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
        example.isObject && at.substringAfterLast('.') == "running_values" -> runningValuesShape(actual, at, failures)
        example.isObject && at.substringAfterLast('.') in KEYED -> keyedShape(actual, example, at, failures, subset)
        example.isObject -> objectShape(actual, example, at, failures, subset)
        example.isArray -> arrayShape(actual, example, at, failures, subset)
        actual.nodeType != example.nodeType -> failures += "$at is ${actual.nodeType}, the example ${example.nodeType}"
    }
}

private val RUNNING_VALUE_ORIGINS = setOf("default", "explicit", "unknown")
private val NON_VALUE_RUNNING_STATES = setOf("masked", "set", "not_set", "unknown")

private fun runningValuesShape(
    actual: JsonNode,
    at: String,
    failures: MutableList<String>,
) {
    if (!actual.isObject) {
        failures += "$at is not an object"
        return
    }
    for ((key, row) in actual.properties()) {
        runningValueRowShape("$at.$key", row, failures)
    }
}

private fun runningValueRowShape(
    path: String,
    row: JsonNode,
    failures: MutableList<String>,
) {
    if (!row.isObject) {
        failures += "$path is not an object"
        return
    }
    val state = row["state"]?.takeIf { it.isTextual }?.textValue()
    val fields = row.fieldNames().asSequence().toSet()
    when (state) {
        "value" -> runningValueEntryShape(path, row, fields, failures)
        in NON_VALUE_RUNNING_STATES -> if (fields != setOf("state")) failures += "$path ($state) must carry only [state], had $fields"
        else -> failures += "$path has unrecognized state '$state'"
    }
}

private fun runningValueEntryShape(
    path: String,
    row: JsonNode,
    fields: Set<String>,
    failures: MutableList<String>,
) {
    if (fields != setOf("state", "value", "origin")) {
        failures += "$path (value) must have exact fields [state, value, origin], had $fields"
    }
    if (!isScalarJson(row["value"])) {
        failures += "$path.value must be a JSON scalar"
    }
    val origin = row["origin"]?.takeIf { it.isTextual }?.textValue()
    if (origin !in RUNNING_VALUE_ORIGINS) {
        failures += "$path.origin must be in $RUNNING_VALUE_ORIGINS, was '$origin'"
    }
}

private fun isScalarJson(value: JsonNode?): Boolean = value != null && value.isValueNode && !value.isNull && !value.isBinary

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
