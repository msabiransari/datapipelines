package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationTag
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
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
