package co.datapipelines.integration

import com.fasterxml.jackson.databind.SerializationFeature
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * Drives every Pages operator route that carries a child identifier with another workspace's object (`1354-r2.3`).
 *
 * Each route gets, for three postures that all have the local workspace selected and the role the route needs:
 * a foreign chain (F) and the same request with identifiers that exist nowhere (A); for a nested route, the foreign
 * object below local parents (N) and an absent one there (NA); and one admitted local control (C). The foreign answer
 * must be the absent answer, the control must reach the handler, and nothing the foreign workspace owns may change.
 */
internal object PagesIsolationSweep {
    fun run(
        postgres: PostgreSQLContainer,
        mappings: List<Triple<Set<String>, Set<String>, String>>,
    ) = PagesIsolationRig.withTwoWorkspaces(postgres) { rig ->
        val routes = IsolationRoute.childRoutes(mappings)
        val sweep = Sweep(rig)
        val before = sweep.foreignEffects()
        routes.forEach(sweep::refusals)
        val localAfterRefusals = sweep.localEffects()
        routes.forEach(sweep::control)
        sweep.report.write()

        sweep.report.problems.shouldBeEmpty()
        routes.size shouldBe ROUTES
        routes.count { it.verb == "GET" } shouldBe GET_ROUTES
        routes.count { it.verb != "GET" } shouldBe ROUTES - GET_ROUTES
        sweep.actionCount() shouldBe ROUTES
        sweep.assertForeignUnchanged(before, localAfterRefusals)
    }

    private class Report {
        val problems = mutableListOf<String>()
        private val lines = mutableListOf("route\thandler\tposture\tcase\tstatus\tcode\tverdict")

        fun add(
            route: IsolationRoute,
            posture: String,
            case: String,
            answer: IsolationResponse,
            problem: String?,
        ) {
            if (problem != null) problems += "$case ${route.name} [$posture]: $problem"
            lines += listOf(route.name, route.handler, posture, case, answer.status, code(answer), problem ?: "ok").joinToString("\t")
        }

        fun write() {
            val file = Path.of("build", "isolation-sweep.tsv")
            Files.createDirectories(file.parent)
            Files.write(file, lines.map { it.replace('\n', ' ') })
        }
    }

    private class Sweep(
        rig: PagesIsolationRig.Booted,
    ) {
        private val http = IsolationHttp(rig.port)
        private val members = IsolationMembers(rig)
        private val jdbc = rig.jdbc
        private val local = IsolationSide(http, rig.jdbc, rig.local, members.postures.getValue("member")).seed()
        private val foreign = IsolationSide(http, rig.jdbc, rig.foreign, members.foreignAuthor).seed()
        val state = PagesIsolationState(rig)
        val report = Report()
        private val actions = IsolationActions(local, state.store(rig.local))
        private val uncached = mutableListOf<String>()
        private val foreignIds =
            with(foreign) { listOf(at.workspace, at.site, at.binding, grant, page, exposedPage, shape, record).map(UUID::toString) }

        fun actionCount() = actions.size()

        fun foreignEffects() = state.effects(foreign.at, foreignIds)

        fun localEffects() = state.effects(local.at, listOf(local.at.workspace.toString()))

        /** The seeded value of one path variable, or null when nothing is seeded for it. */
        private fun value(
            side: IsolationSide,
            route: IsolationRoute,
            variable: String,
        ): String? =
            when (variable) {
                "site" -> side.at.site.toString()
                "grantId" -> side.grant.toString()
                "type" -> side.type
                "name" -> side.policy
                "id" -> objectId(side, route)?.toString()
                else -> null
            }

        private fun objectId(
            side: IsolationSide,
            route: IsolationRoute,
        ): UUID? =
            when {
                "/records/{id}" in route.tail -> side.record
                route.tail.startsWith("sites/{site}/pages/{id}") -> side.exposedPage
                route.tail.startsWith("pages/{id}") -> side.page
                route.tail.startsWith("shapes/{id}") -> side.shape
                else -> null
            }

        private fun absent(variable: String) = if (variable in NAMED) "absent-$variable" else UUID.randomUUID().toString()

        private fun keys(
            route: IsolationRoute,
            side: IsolationSide,
        ): Map<String, String> =
            route.variables.associateWith { variable ->
                checkNotNull(value(side, route, variable)) { "${route.name}: nothing is seeded for {$variable}" }
            }

        private fun action(route: IsolationRoute) = checkNotNull(actions.find(route)) { "${route.name}: the sweep cannot drive it" }

        fun refusals(route: IsolationRoute) {
            val action = action(route)
            val foreignKeys = keys(route, foreign)
            val last = route.variables.last()
            val nestedKeys = keys(route, local) + (last to foreignKeys.getValue(last))
            for ((posture, jwt) in members.postures) {
                val absentKeys = foreignKeys.keys.associateWith(::absent)
                compare(route, posture, jwt, "F", foreignKeys, absentKeys, action, foreign)
                if (action.variant != null) compare(route, posture, jwt, "V", foreignKeys, absentKeys, action, foreign)
                if (route.variables.size > 1) {
                    compare(route, posture, jwt, "N", nestedKeys, nestedKeys + (last to absent(last)), action, local)
                }
            }
        }

        /** Sends one request at the foreign object and the identical one at an absent object, and compares the two answers. */
        @Suppress("LongParameterList")
        private fun compare(
            route: IsolationRoute,
            posture: String,
            jwt: String,
            case: String,
            keys: Map<String, String>,
            absentKeys: Map<String, String>,
            action: IsolationAction,
            siteOwner: IsolationSide,
        ) {
            val keyed = case == "N" && route.variables.last() != "id"
            val facts = IsolationFacts(local, foreign, keys, siteOwner.siteRevision())
            val query = action.query(facts)
            val request = if (case == "V") checkNotNull(action.variant) else action.body
            val body = request(facts)

            fun ask(chain: Map<String, String>): IsolationResponse {
                val answer = http.send(jwt, route.verb, route.path(local.at.workspace, chain) + query, body)
                if ("no-store" !in answer.cacheControl) uncached += "$case ${route.name} [$posture]"
                return answer
            }
            // A preview grant lives for seconds, so the cache is read around the request and not after the sweep.
            val previews = state.previewKeys()
            val answer = ask(keys)
            val disclosed = state.previewKeys() - previews
            if (keyed) removeSetting(route, keys)
            // The revision moved when the setting was created and removed, so the twin states the current one.
            val twinBody = if (keyed) request(facts.at(siteOwner.siteRevision())) else body
            val twin =
                http.send(jwt, route.verb, route.path(local.at.workspace, absentKeys) + query, twinBody)
            if (keyed) removeSetting(route, absentKeys)
            val shown = comparable(answer, keys, keyed)
            val expected = comparable(twin, absentKeys, keyed)
            val leaked = foreignIn(shown.raw, posture)
            val problem =
                when {
                    !keyed && notRefused(route, answer) -> "answered ${answer.status} ${code(answer)}, not a 404 not_found"
                    disclosed.isNotEmpty() -> "stored a preview: $disclosed"
                    leaked.isNotEmpty() -> "shows foreign values $leaked"
                    shown.text != expected.text -> "differs from the absent answer: ${difference(shown.text, expected.text)}"
                    else -> null
                }
            report.add(route, posture, case, answer, problem)
            report.add(route, posture, "${case}A", twin, null)
        }

        /** True when an object that is not there was answered with anything but 404 and, where the route has one, a `not_found` code. */
        private fun notRefused(
            route: IsolationRoute,
            answer: IsolationResponse,
        ): Boolean = answer.status != NOT_FOUND || (route.name !in CODELESS && !code(answer).endsWith("not_found"))

        /** Removes a setting that a keyed request may have created, so its absent twin meets the same site. */
        private fun removeSetting(
            route: IsolationRoute,
            keys: Map<String, String>,
        ) {
            val setting = SETTING.find(route.tail)?.value ?: return
            if (route.verb == "GET") return
            val variable = route.variables.last()
            val key = keys.getValue(variable)
            if (!settingExists(variable, key)) return
            http.data(
                local.jwt,
                "PUT",
                "/api/system/v1/workspaces/${local.at.workspace}/sites/${local.at.site}/$setting/$key",
                mapOf("expected_revision" to local.siteRevision(), "value" to null),
            )
        }

        private fun settingExists(
            variable: String,
            key: String,
        ): Boolean {
            val sql =
                when (variable) {
                    "grantId" -> "SELECT count(*) FROM site_exposure_grants WHERE site_id = ? AND grant_id::text = ?"
                    "type" -> "SELECT count(*) FROM site_editor_shapes WHERE site_id = ? AND editor_type = ?"
                    else -> "SELECT count(*) FROM sites WHERE id = ? AND strpos(policies_json::text, ?) > 0"
                }
            return requireNotNull(jdbc.queryForObject(sql, Long::class.java, local.at.site, key)) > 0
        }

        private inner class Shown(
            val raw: String,
            val text: String,
        )

        private fun comparable(
            answer: IsolationResponse,
            keys: Map<String, String>,
            keyed: Boolean,
        ): Shown {
            val names = keys.entries.sortedByDescending { it.value.length }

            fun placeheld(text: String) = names.fold(text) { said, (variable, value) -> said.replace(value, "{$variable}") }
            val raw = "${answer.status}\n${placeheld(answer.location.orEmpty())}\n${canonical(placeheld(answer.body))}"
            var text = raw.replace(UUID_TEXT, "<uuid>").replace(TIME, "<time>").replace(NONCE, "nonce=")
            if (keyed) text = text.replace(REVISION, "$1<revision>").replace(SERIAL, "<serial>")
            return Shown(raw, text)
        }

        /**
         * The foreign identifiers and names an answer shows. The page shell lists the caller's own workspaces, so a caller
         * who belongs to the foreign one, or may enter every one, sees its name and identifier there and nothing else of it.
         */
        private fun foreignIn(
            text: String,
            posture: String,
        ): List<String> {
            val shown =
                if (posture == "member") text else text.replace(foreign.at.workspaceName, "").replace(foreign.at.workspace.toString(), "")
            return (foreignIds + PagesIsolationRig.FOREIGN_TOKEN).filter { it in shown }
        }

        /** JSON with sorted keys, so two equal documents compare equal; any other body unchanged. */
        private fun canonical(body: String): String =
            if (!body.startsWith("{")) {
                body
            } else {
                IsolationHttp.MAPPER
                    .writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
                    .writeValueAsString(IsolationHttp.MAPPER.readValue(body, Map::class.java))
            }

        private fun difference(
            shown: String,
            expected: String,
        ): String {
            val at = shown.commonPrefixWith(expected).length
            val from = (at - CONTEXT).coerceAtLeast(0)
            return "<<${shown.drop(from).take(2 * CONTEXT)}>> against <<${expected.drop(from).take(2 * CONTEXT)}>>"
        }

        /** The same request on a freshly prepared local object: the handler's own answer, and the change it claims. */
        fun control(route: IsolationRoute) {
            val action = action(route)
            val keys = keys(route, local) + action.prepare(local)
            val facts = IsolationFacts(local, local, keys, local.siteRevision(UUID.fromString(keys["site"] ?: "${local.at.site}")))
            val query = action.query(facts)
            val body = action.body(facts)
            val previews = state.previewKeys()
            val answer = http.send(local.jwt, route.verb, route.path(local.at.workspace, keys) + query, body)
            val problem =
                when {
                    answer.status != action.admitted -> "answered ${answer.status} ${answer.body.take(BODY_SHOWN)}"
                    action.readback?.invoke(jdbc, facts) == false -> "answered ${answer.status} but changed nothing"
                    isMint(route) && state.previewKeys() == previews -> "minted no preview"
                    else -> null
                }
            report.add(route, "member", "C", answer, problem)
            if (route.tail.startsWith("sites/{site}/enabled")) jdbc.update("UPDATE sites SET enabled = TRUE WHERE id = ?", local.at.site)
        }

        private fun isMint(route: IsolationRoute) = route.verb == "POST" && route.tail == "pages/{id}/preview"

        /** The three effects are counted separately: rows, successful-action audit rows, and cached disclosure. */
        fun assertForeignUnchanged(
            before: IsolationEffects,
            localAfterRefusals: IsolationEffects,
        ) {
            val after = foreignEffects()
            REQUIRED_ROWS.filter { it !in before.rows }.shouldBeEmpty()
            after.rows.keys shouldBe before.rows.keys
            before.rows.keys
                .filter { after.rows[it] != before.rows[it] }
                .shouldBeEmpty()

            after.receipts shouldBe before.receipts
            after.audit shouldBe before.audit

            // Each refusal was also checked, where it was sent, to store no preview.
            uncached.shouldBeEmpty()

            // The same reads see the local controls and a planted audit row, so an equal count is not a blind reader. The
            // control of each preview route fails unless the cache shows its grant.
            val localEnd = localEffects()
            localEnd.rows shouldNotBe localAfterRefusals.rows
            localEnd.receipts.forEach { (table, count) -> count shouldBeGreaterThan localAfterRefusals.receipts.getValue(table) }
            state.plantAuditRow(PLANTED_EVENT, foreign.at.workspace)
            foreignEffects().audit shouldBe before.audit + (PLANTED_EVENT to 1L)
            println("ISOLATION foreign receipts=${after.receipts} audit=${after.audit} local receipts=${localEnd.receipts}")
        }
    }

    private fun code(answer: IsolationResponse): String =
        JSON_CODE.find(answer.body)?.groupValues?.get(1) ?: HTML_CODE.find(answer.body)?.groupValues?.get(1) ?: "-"

    private const val ROUTES = 95
    private const val GET_ROUTES = 39
    private const val NOT_FOUND = 404
    private const val CONTEXT = 80
    private const val BODY_SHOWN = 600

    /** The saved-page view and its sample document answer a refusal without an error code. */
    private val CODELESS = setOf("GET /pages-admin/{workspaceId}/pages/{id}", "GET /pages-admin/{workspaceId}/pages/{id}/sample")
    private val NAMED = setOf("type", "name")
    private val SETTING = Regex("grants|policies|editor-shapes")
    private const val PLANTED_EVENT = "test.isolation.planted"
    private val JSON_CODE = Regex(""""code"\s*:\s*"([^"]+)"""")
    private val HTML_CODE = Regex("""data-error-code[^>]*>([^<]*)<""")
    private val UUID_TEXT = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    private val TIME = Regex("""\d{4}-\d\d-\d\dT[\d:.]+Z""")
    private val SERIAL = Regex("""lcl-n\d+""")
    private val NONCE = Regex("""nonce="[^"]*"""")
    private val REVISION = Regex("""("(?:site_|witness_)?revision"\s*:\s*|name="expected_revision"[^>]*value=")\d+""")

    /** The rows closing check 4 names; the snapshot must have seen each of them. */
    private val REQUIRED_ROWS =
        listOf(
            "sites",
            "site_exposure_grants",
            "site_editor_shapes",
            "site_routes",
            "site_origins",
            "site_operations",
            "pages",
            "page_versions",
            "shapes",
            "shape_versions",
            "content.content_records",
            "content.content_record_revisions",
            "content.content_operations",
        )
}
