package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID

/** One request to the configuration routes, with every header a case may take away or forge. */
internal data class ConfigurationCall(
    val method: String,
    val route: String,
    val body: ByteArray? = null,
    val cookie: String? = FleetServer.session,
    val csrf: Boolean = true,
    val origin: String? = "self",
    val headers: List<Pair<String, String>> = emptyList(),
    val streamed: Boolean = false,
)

/** The configuration routes of one fleet server, over plain HTTP as a browser of the seeded administrator sends them. */
internal class ConfigurationApiClient(
    private val server: FleetServer,
    private val base: URI = server.origin,
) {
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(CONNECT_SECONDS)).build()

    fun send(call: ConfigurationCall): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$base${call.route}"))
                .timeout(Duration.ofSeconds(REQUEST_SECONDS))
        val body =
            when {
                call.body == null -> HttpRequest.BodyPublishers.noBody()
                call.streamed -> HttpRequest.BodyPublishers.ofInputStream { ByteArrayInputStream(call.body) }
                else -> HttpRequest.BodyPublishers.ofByteArray(call.body)
            }
        request.method(call.method, body)
        if (call.body != null) request.header("Content-Type", "application/json")
        call.cookie?.let { request.header("Cookie", it) }
        if (call.cookie != null && call.csrf) request.header(E2eSession.CSRF_HEADER, E2eSession.CSRF_TOKEN)
        call.origin?.let { request.header("Origin", if (it == "self") server.origin.toString() else it) }
        call.headers.forEach { (name, value) -> request.header(name, value) }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString())
    }

    fun get(
        route: String,
        cookie: String? = FleetServer.session,
    ): HttpResponse<String> = send(ConfigurationCall("GET", "$BASE/$route", cookie = cookie, origin = null))

    fun preview(
        proposal: String,
        tags: List<String>,
        cookie: String? = FleetServer.session,
        correlation: UUID = UUID.randomUUID(),
    ): HttpResponse<String> = send(change("POST", "preview", proposal, tags, cookie, correlation))

    fun save(
        proposal: String,
        tags: List<String>,
        operation: String? = UUID.randomUUID().toString(),
        cookie: String? = FleetServer.session,
        correlation: UUID = UUID.randomUUID(),
    ): HttpResponse<String> {
        val call = change("PUT", "values", proposal, tags, cookie, correlation)
        return send(operation?.let { call.copy(headers = call.headers + ("Idempotency-Key" to it)) } ?: call)
    }

    fun change(
        method: String,
        route: String,
        proposal: String,
        tags: List<String>,
        cookie: String? = FleetServer.session,
        correlation: UUID = UUID.randomUUID(),
    ) = ConfigurationCall(
        method,
        "$BASE/$route",
        body = proposal.encodeToByteArray(),
        cookie = cookie,
        headers = tags.map { "If-Match" to it } + ("DP-Correlation-Id" to correlation.toString()),
    )

    companion object {
        const val BASE = "/api/system/v1/admin/configuration"
        private const val CONNECT_SECONDS = 5L
        private const val REQUEST_SECONDS = 150L

        /** Every route with the method it answers, as the inventory and the matrix name them. */
        val ROUTES =
            listOf(
                "GET" to "catalog",
                "GET" to "values",
                "GET" to "status",
                "POST" to "preview",
                "PUT" to "values",
                "GET" to "history",
                "GET" to "history/2",
            )

        fun window(
            value: Any,
            key: String = ActivitySetting.KEY,
        ) = """{"changes":[{"key":"$key","action":"set","value":$value}]}"""

        fun tag(head: ConfigurationHead) = ConfigurationTag.format(head)
    }
}

/**
 * One answer of the configuration routes. The alias keeps the receiver a plain name: the lane check's guard inventory reads
 * a declaration's name after a receiver without type arguments, so `HttpResponse<String>.x` would be indexed as `HttpResponse`.
 */
internal typealias ConfigurationAnswer = HttpResponse<String>

/** The parsed envelope of an answer. */
internal val ConfigurationAnswer.answerJson: JsonNode get() = parsedJson(body())

/** The error code of a refusal, or null for a success. */
internal val ConfigurationAnswer.answerCode: String? get() = answerJson["error"]?.get("code")?.textValue()

internal val ConfigurationAnswer.answerCacheControl: String? get() = headers().firstValue("Cache-Control").orElse(null)

/** What the configuration tables hold, read on a connection of its own: equal before and after means nothing was written. */
internal data class ConfigurationLedger(
    val revisions: Int,
    val receipts: Int,
    val successes: Int,
    val failures: Int,
    val stored: List<Map<String, Any?>>,
)

internal fun FleetInstallation.configurationLedger(): ConfigurationLedger {
    fun rows(table: String): Int = count("SELECT count(*) FROM public.$table")
    return ConfigurationLedger(
        revisions = rows("system_config_revisions"),
        receipts = rows("system_config_commands"),
        successes = rows("system_config_audit WHERE outcome = 'success'"),
        failures = rows("system_config_audit WHERE outcome = 'failure'"),
        stored =
            migrator.queryForList("SELECT * FROM public.system_config_state") +
                migrator.queryForList("SELECT * FROM public.system_config_settings ORDER BY 1, 2, 3"),
    )
}

/** The failure rows recorded for one correlation id: action, reason, actor and target. */
internal fun FleetInstallation.failuresOf(correlation: UUID): List<Map<String, Any?>> =
    migrator.queryForList(
        "SELECT action, reason_code, actor, generation, revision, changes_json::text AS changes, recorded_at " +
            "FROM public.system_config_audit WHERE correlation_id = ? AND outcome = 'failure'",
        correlation,
    )

/** A person of the fleet's workspace: a member [role], or none, and the super admin flag; their session cookie. */
internal fun FleetInstallation.seatPerson(
    name: String,
    role: String?,
    admin: Boolean,
    workspace: String? = FleetInstallation.WORKSPACE,
): Pair<UUID, String> {
    val id = UUID.randomUUID()
    val email = "$name@e2e.test"
    migrator.update(
        "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
            "VALUES (?, ?, ?, 'test', ?, TRUE, ?)",
        id,
        email,
        name,
        name,
        admin,
    )
    role?.let {
        migrator.update(
            "INSERT INTO public.workspace_members (workspace_id, user_id, role) " +
                "SELECT id, ?, ? FROM public.workspaces WHERE name = ?",
            id,
            it,
            FleetInstallation.WORKSPACE,
        )
    }
    val target = database.database
    E2eSession.seedAuthenticator(target.jdbcUrl, target.username, target.password, id.toString())
    val jwt = E2eSession.jwt(SharedApp.jwtSecret, id.toString(), email, workspace, seedAuthenticator = false)
    return id to E2eSession.cookieHeader(jwt)
}

internal fun FleetInstallation.memberships(person: UUID): Int =
    requireNotNull(migrator.queryForObject("SELECT count(*) FROM public.workspace_members WHERE user_id = ?", Int::class.java, person))

/** Whether a server with Business on has run on this database: only that boot creates the service schema. */
internal fun FleetInstallation.holdsBusinessSchema(): Boolean =
    requireNotNull(migrator.queryForObject("SELECT to_regclass('business_auth.installation') IS NOT NULL", Boolean::class.java))

internal fun FleetInstallation.demoteFromSuperAdmin(person: UUID) =
    migrator.update("UPDATE public.users SET is_admin = FALSE WHERE id = ?", person)

internal fun FleetInstallation.resetFactor(person: UUID) =
    migrator.update("UPDATE public.member_authenticators SET epoch = epoch + 1 WHERE member_id = ?", person)

/** True once a statement of the server waits for the row lock of the configuration singleton. */
internal fun FleetInstallation.someoneWaitsForTheSingleton(): Boolean =
    // pg_locks, not the query text: another login's statement is hidden from this one, its lock wait is not.
    count(
        "SELECT count(*) FROM pg_locks l JOIN pg_stat_activity a ON a.pid = l.pid " +
            "WHERE NOT l.granted AND a.datname = current_database() AND l.pid <> pg_backend_pid()",
    ) > 0

/** Runs [work] while another connection holds the singleton, released by the work's own [release] call or at the end. */
internal fun FleetInstallation.holdingTheSingleton(work: (release: () -> Unit) -> Unit) {
    val jdbc = migrator.dataSource ?: error("no data source")
    jdbc.connection.use { session ->
        session.autoCommit = false
        session.createStatement().use { it.execute("SELECT 1 FROM public.system_config_state FOR UPDATE") }
        var open = true
        work {
            if (open) session.rollback()
            open = false
        }
        if (open) session.rollback()
    }
}

/** Pin both the transport and the envelope. A refusal cannot disclose an earlier result. */
internal fun ConfigurationAnswer.shouldRejectConfiguration(
    status: Int,
    code: String,
) {
    withClue("$status $code on ${request().uri()}") {
        statusCode() shouldBe status
        answerCode shouldBe code
        answerCacheControl!! shouldContain "no-store"
        answerJson.has("data") shouldBe false
        answerJson["error"]["doc_url"].textValue() shouldBe
            "https://datapipelines.co/docs/pipeline-contract#${ConfigurationAdminApiIntegrationTest.ANCHOR}"
    }
}

internal fun ConfigurationAnswer.shouldHideReceipt() {
    listOf("operation_id", "generation", "revision", "changed_keys", "saved_at", "replayed").forEach {
        withClue(it) { answerJson.findValues(it).isEmpty() shouldBe true }
    }
}

internal fun FleetInstallation.readApiRevision(number: Long): JsonNode {
    val sql = "SELECT row_to_json(r)::text FROM public.system_config_revisions r WHERE generation = ? AND revision = ?"
    return parsedJson(requireNotNull(migrator.queryForObject(sql, String::class.java, head().generation, number)))
}

internal fun ConfigurationApiClient.checkHistoryEdits(site: FleetInstallation) {
    val key = ActivitySetting.KEY
    val restore = """{"changes":[{"key":"$key","action":"restore","from_revision":2}]}"""
    val reset = """{"changes":[{"key":"$key","action":"reset"}]}"""
    val original = site.head()
    val previous = site.readApiRevision(2)["values_json"][key].intValue()
    val baseline = site.readApiRevision(original.revision)["origins_json"][key]["value"].intValue()
    for ((proposal, expected) in listOf(restore to previous, reset to baseline)) {
        val action = parsedJson(proposal)["changes"].single()["action"].textValue()
        val before = site.configurationLedger()
        val base = site.head()
        val prior = site.readApiRevision(base.revision)["values_json"][key].intValue()
        (expected != prior) shouldBe true
        site.unchangedBy { preview(proposal, listOf(ConfigurationApiClient.tag(base))).statusCode() shouldBe 200 }
        val operation = UUID.randomUUID()
        val answer = save(proposal, listOf(ConfigurationApiClient.tag(base)), operation.toString())
        answer.statusCode() shouldBe 200
        site.head() shouldBe base.copy(revision = base.revision + 1)
        val after = site.configurationLedger()
        after.receipts shouldBe before.receipts + 1
        after.revisions shouldBe before.revisions + 1
        after.successes shouldBe before.successes + 1
        site.readApiRevision(site.head().revision)["values_json"][key].intValue() shouldBe expected
        val history = get("history?limit=1")
        history.statusCode() shouldBe 200
        val item = history.answerJson["data"]["items"].single()
        val number = base.revision + 1
        answer.answerJson["data"]["operation_id"].textValue() shouldBe operation.toString()
        val command =
            site.migrator.queryForMap(
                "SELECT result_generation, result_revision FROM public.system_config_commands " +
                    "WHERE request_generation = ? AND operation_id = ?",
                base.generation,
                operation,
            )
        command["result_generation"] shouldBe base.generation
        command["result_revision"] shouldBe number
        item["action"].textValue() shouldBe "save"
        item["actor"].textValue() shouldBe FleetControls.ADMIN.toString()
        val audit =
            site.migrator.queryForMap(
                "SELECT actor, action, changes_json::text AS changes FROM public.system_config_audit " +
                    "WHERE generation = ? AND revision = ? AND outcome = 'success'",
                base.generation,
                number,
            )
        audit["action"] shouldBe "save"
        audit["actor"] shouldBe FleetControls.ADMIN.toString()
        parsedJson(audit.getValue("changes").toString()) shouldBe item["changes"]
        item["revision"].longValue() shouldBe base.revision + 1
        val change = item["changes"].single()
        change["key"].textValue() shouldBe key
        change["action"].textValue() shouldBe action
        change["before"]["value"].intValue() shouldBe prior
        change["after"]["value"].intValue() shouldBe expected
        site.unchangedBy { save(proposal, listOf(ConfigurationApiClient.tag(base))).shouldRejectConfiguration(412, "configuration.stale") }
    }
}

internal fun ConfigurationApiClient.checkAbsentRestore(site: FleetInstallation) {
    val key = FleetCatalog.ADDED_KEY
    site.readApiRevision(1)["values_json"].has(key) shouldBe false
    val proposal = """{"changes":[{"key":"$key","action":"restore","from_revision":1}]}"""
    site.unchangedBy {
        val answer = save(proposal, listOf(ConfigurationApiClient.tag(site.head())))
        answer.shouldRejectConfiguration(400, "configuration.invalid")
        answer.answerJson["error"]["details"]["reason"].textValue() shouldBe "key_absent_at_revision"
        val missing = save(proposal.replace(":1}", ":999}"), listOf(ConfigurationApiClient.tag(site.head())))
        missing.shouldRejectConfiguration(404, "configuration.revision_missing")
    }
}

internal fun ConfigurationApiClient.checkProposalBodies(
    site: FleetInstallation,
    bodies: List<Pair<String, ByteArray>>,
    maximum: Int,
) {
    for ((method, route) in listOf("POST" to "preview", "PUT" to "values")) {
        for (streamed in listOf(false, true)) {
            val head = site.head()
            val tag = ConfigurationTag.format(head)
            val call = change(method, route, "", listOf(tag))
            val keyed =
                if (method == "PUT") {
                    call.copy(headers = call.headers + ("Idempotency-Key" to UUID.randomUUID().toString()))
                } else {
                    call
                }
            checkMalformedBodies(site, bodies, keyed.copy(streamed = streamed))
            val change = if (streamed) 8 else 7
            val bytes = ConfigurationApiClient.window(change).padEnd(maximum).encodeToByteArray()
            bytes.size shouldBe maximum
            val valid = keyed.copy(body = bytes, streamed = streamed)
            if (method == "POST") {
                site.unchangedBy { send(valid).statusCode() shouldBe 200 }
            } else {
                val before = site.configurationLedger()
                send(valid).statusCode() shouldBe 200
                site.head() shouldBe head.copy(revision = head.revision + 1)
                site.readApiRevision(head.revision + 1)["values_json"][ActivitySetting.KEY].intValue() shouldBe change
                val after = site.configurationLedger()
                after.revisions shouldBe before.revisions + 1
                after.receipts shouldBe before.receipts + 1
                after.successes shouldBe before.successes + 1
            }
        }
    }
    site.unchangedBy {
        val current = site.head()
        val same = ConfigurationApiClient.window(8)
        val tags = listOf(ConfigurationTag.format(current))
        for (answer in listOf(preview(same, tags), save(same, tags))) {
            answer.shouldRejectConfiguration(400, "configuration.invalid")
            answer.answerJson["error"]["details"]["reason"].textValue() shouldBe "no_change"
        }
    }
}

private fun ConfigurationApiClient.checkMalformedBodies(
    site: FleetInstallation,
    bodies: List<Pair<String, ByteArray>>,
    call: ConfigurationCall,
) {
    for ((case, body) in bodies) {
        withClue("$case ${call.method} streamed=${call.streamed}") {
            site.unchangedBy {
                send(call.copy(body = body)).shouldRejectConfiguration(400, "configuration.invalid")
            }
        }
    }
}
