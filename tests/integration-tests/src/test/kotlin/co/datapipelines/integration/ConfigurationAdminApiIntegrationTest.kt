package co.datapipelines.integration

import co.datapipelines.auth.Permission
import co.datapipelines.auth.RolePermissions
import co.datapipelines.integration.ConfigurationApiClient.Companion.ROUTES
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.net.http.HttpResponse
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.CompletableFuture

/**
 * The configuration routes of #1365 on packaged servers, each over a private copy of the metadata database, with real
 * sessions and the production authority binding. Every refusal is checked against an independent count of revisions,
 * receipts and audit rows, and against the stored head and values.
 */
class ConfigurationAdminApiIntegrationTest {
    @TempDir
    lateinit var directory: Path

    @Test
    fun restrictedPreviewAudit() {
        val database =
            FleetInstallation.revised
                .copy("preview_audit")
                .database.database
        val runtime = DriverManagerDataSource(database.jdbcUrl, MetadataLogins.RUNTIME, database.password)
        ConfigurationSchemaFixture(JdbcTemplate(runtime)).checkPreviewAudit()
    }

    @Test
    fun sessionMatrix() {
        withClue("configuration.manage is held by sessions alone, on the instance") {
            (Permission.CONFIGURATION_MANAGE in RolePermissions.SESSION_ONLY) shouldBe true
            (Permission.CONFIGURATION_MANAGE in RolePermissions.INSTANCE) shouldBe true
        }
        Fleet(directory).use { fleet ->
            for (business in listOf(false, true)) {
                val site = FleetInstallation.revised.copy("api_sessions_$business")
                val properties = Fleet.QUIET_TIMERS + ("datapipelines.business.enabled" to "$business")
                val server = fleet.start(site, properties = properties)
                withClue("business enabled: $business") { server.walksEverySession(site) }
                server.close()
            }
        }
    }

    @Test
    fun originAndCsrf() {
        onServer("api_origin") { server, site, api ->
            for ((method, route) in listOf("POST" to "preview", "PUT" to "values")) {
                val base = api.change(method, route, window(7), listOf(tag(site.head())))
                val keyed = base.copy(headers = base.headers + ("Idempotency-Key" to UUID.randomUUID().toString()))
                val forged =
                    listOf(
                        "no csrf token" to keyed.copy(csrf = false),
                        "a foreign origin" to keyed.copy(origin = "https://attacker.example"),
                        "a cross-site fetch without origin" to
                            keyed.copy(origin = null, headers = keyed.headers + ("Sec-Fetch-Site" to "cross-site")),
                    )
                // Every forged case is judged and reported, so a guard that misses one names that one.
                assertSoftly {
                    for ((case, call) in forged) {
                        withClue("$method $route with $case") {
                            site.unchangedBy {
                                val answer = api.send(call)
                                answer.statusCode() shouldBe 403
                                answer.answerCode shouldBe "auth.csrf.invalid"
                                answer.answerCacheControl shouldContain "no-store"
                            }
                        }
                    }
                }
            }
            site.unchangedBy { api.preview(window(7), listOf(tag(site.head()))).statusCode() shouldBe 200 }
            val before = site.head()
            api.save(window(7), listOf(tag(before))).statusCode() shouldBe 200
            site.head().revision shouldBe before.revision + 1
            api.get("values").answerJson["data"]["values"][ActivitySetting.KEY].intValue() shouldBe 7
        }
    }

    @Test
    fun forgedProposal() {
        onServer("api_forged") { server, site, api ->
            val head = site.head()
            api.preview(window(7), listOf(tag(head))).statusCode() shouldBe 200
            val change = """{"key":"${ActivitySetting.KEY}","action":"set","value":7"""
            val forged =
                listOf(
                    """$change,"ui_editable":true}""",
                    """$change,"version":99}""",
                    """$change,"policy":"BOTH"}""",
                    """$change,"definition":{"type":"STRING","note":"$FLEET_CANARY"}}""",
                    """$change,"note":"$FLEET_CANARY"}""",
                )
            for (field in forged) {
                val proposal = """{"changes":[$field]}"""
                for (action in listOf("preview", "save")) {
                    withClue("$action $field") {
                        site.unchangedBy {
                            val tags = listOf(tag(head))
                            val answer = if (action == "preview") api.preview(proposal, tags) else api.save(proposal, tags)
                            answer.statusCode() shouldBe 400
                            answer.answerCode shouldBe "configuration.invalid"
                            answer.body() shouldNotContain FLEET_CANARY
                        }
                    }
                }
            }
            site.shouldHoldNo(FLEET_CANARY)
            server.logs() shouldNotContain FLEET_CANARY
        }
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_read_only")
            val server = fleet.start(site, listOf(FleetCatalog.SUSPENDED.option))
            val api = ConfigurationApiClient(server)
            site.unchangedBy {
                val answer = api.save(window(7), listOf(tag(site.head())))
                answer.statusCode() shouldBe 403
                answer.answerCode shouldBe "configuration.read_only"
            }
        }
    }

    @Test
    fun headersAndBody() {
        onServer("api_headers") { _, site, api ->
            val current = tag(site.head())
            val stale = "\"${site.head().generation}:1\""
            val tags =
                listOf(
                    "absent" to emptyList<String>(),
                    "malformed" to listOf("abc"),
                    "weak" to listOf("W/$current"),
                    "wildcard" to listOf("*"),
                    "stale" to listOf(stale),
                    "two lines" to listOf(current, current),
                    "a comma list" to listOf("$current, $current"),
                )
            for ((case, sent) in tags) {
                for (action in listOf("preview", "save")) {
                    withClue("$action with a $case tag") {
                        site.unchangedBy {
                            val answer = if (action == "preview") api.preview(window(7), sent) else api.save(window(7), sent)
                            answer.answerCode shouldBe EXPECTED_TAG.getValue(case)
                            answer.answerCacheControl shouldContain "no-store"
                        }
                    }
                }
            }
            for (operation in listOf(null, "not-a-uuid", "${UUID.randomUUID()},${UUID.randomUUID()}")) {
                withClue("save with operation $operation") {
                    site.unchangedBy { api.save(window(7), listOf(current), operation).answerCode shouldBe "configuration.invalid" }
                }
            }
            val padded = window(7).padEnd(MAX_BYTES).encodeToByteArray()
            val bodies =
                listOf(
                    "a duplicate field" to
                        """{"changes":[{"key":"${ActivitySetting.KEY}","action":"set","value":7,"value":8}]}""".encodeToByteArray(),
                    "a numeric string" to window("\"7\"").encodeToByteArray(),
                    "a fraction" to window("7.5").encodeToByteArray(),
                    "a bad encoding" to (window(7).dropLast(2).encodeToByteArray() + byteArrayOf(-61, 40) + "}]}".encodeToByteArray()),
                    "one byte over" to (padded + ' '.code.toByte()),
                )
            for ((case, body) in bodies) {
                for (streamed in listOf(false, true)) {
                    withClue("$case, streamed $streamed") {
                        site.unchangedBy {
                            val call = api.change("POST", "preview", "", listOf(current)).copy(body = body, streamed = streamed)
                            val answer = api.send(call)
                            answer.statusCode() shouldBe 400
                            answer.answerCode shouldBe "configuration.invalid"
                        }
                    }
                }
            }
            site.unchangedBy {
                api.send(api.change("POST", "preview", "", listOf(current)).copy(body = padded, streamed = true)).statusCode() shouldBe 200
            }
            api.save(window(7), listOf(current)).statusCode() shouldBe 200
        }
    }

    @Test
    fun authorityWhileWaiting() {
        onServer("api_waiting") { _, site, api ->
            for (change in listOf<(UUID) -> Unit>({ site.demoteFromSuperAdmin(it) }, { site.resetFactor(it) })) {
                val (person, cookie) = site.seatPerson("waiter-${UUID.randomUUID()}", null, admin = true, workspace = null)
                site.refusedWhileWaiting(api, cookie) { change(person) }
            }
            val (person, cookie) = site.seatPerson("replayer", null, admin = true, workspace = null)
            val operation = UUID.randomUUID().toString()
            val proposal = window(5)
            val head = site.head()
            api.save(proposal, listOf(tag(head)), operation, cookie).statusCode() shouldBe 200
            site.refusedWhileWaiting(api, cookie, operation, proposal, tag(head)) { site.demoteFromSuperAdmin(person) }

            val (_, kept) = site.seatPerson("kept", null, admin = true, workspace = null)
            val before = site.configurationLedger()
            site.holdingTheSingleton { release ->
                val save = CompletableFuture.supplyAsync { api.save(window(6), listOf(tag(site.head())), cookie = kept) }
                FleetServer.awaitTrue("the save waits for the singleton") { site.someoneWaitsForTheSingleton() }
                release()
                save.join().statusCode() shouldBe 200
            }
            site.configurationLedger().revisions shouldBe before.revisions + 1
        }
    }

    @Test
    fun lostReply() {
        onServer("api_lost") { _, site, api ->
            val operation = UUID.randomUUID().toString()
            val base = tag(site.head())
            val first = api.save(window(5), listOf(base), operation).answerJson["data"]
            api.save(window(6), listOf(tag(site.head()))).statusCode() shouldBe 200
            val before = site.configurationLedger()
            val retry = api.save(window(5), listOf(base), operation)
            retry.statusCode() shouldBe 200
            val replay = retry.answerJson["data"]
            listOf("operation_id", "generation", "revision", "changed_keys", "saved_at").forEach { replay[it] shouldBe first[it] }
            replay["replayed"].booleanValue() shouldBe true
            site.configurationLedger() shouldBe before

            site.unchangedBy {
                val other = api.save(window(4), listOf(base), operation)
                other.statusCode() shouldBe 409
                other.answerCode shouldBe "configuration.command_conflict"
                val (_, cookie) = site.seatPerson("another-admin", null, admin = true, workspace = null)
                val foreign = api.save(window(5), listOf(base), operation, cookie)
                foreign.statusCode() shouldBe 409
                foreign.body() shouldNotContain first["saved_at"].textValue()
            }
            val (person, cookie) = site.seatPerson("demoted-before-retry", "workspace_admin", admin = true)
            val own = UUID.randomUUID().toString()
            val head = tag(site.head())
            api.preview(window(3), listOf(head), cookie).statusCode() shouldBe 200
            site.demoteFromSuperAdmin(person)
            site.unchangedBy {
                val denied = api.save(window(3), listOf(head), own, cookie)
                denied.statusCode() shouldBe 403
                denied.answerCode shouldBe "auth.role_required"
            }
        }
    }

    @Test
    fun historyAcrossPages() {
        onServer("api_history") { _, site, api ->
            repeat(3) { api.save(window(it + 3), listOf(tag(site.head()))).statusCode() shouldBe 200 }
            val page = api.get("history?limit=2").answerJson["data"]
            val cursor = page["next_cursor"].textValue()
            val firstPage = page["items"].map { it["revision"].longValue() }
            api.save(window(11), listOf(tag(site.head()))).statusCode() shouldBe 200
            val rest = mutableListOf<Long>()
            var next: String? = cursor
            while (next != null) {
                val more = api.get("history?limit=2&cursor=$next").answerJson["data"]
                rest += more["items"].map { it["revision"].longValue() }
                next = more["next_cursor"].takeUnless { it.isNull }?.textValue()
            }
            val walked = firstPage + rest
            walked shouldBe (site.head().revision - 1 downTo 1L).toList()
            withClue("no duplicates") { walked.toSet().size shouldBe walked.size }
            for (bad in listOf("limit=0", "limit=x", "limit=1&limit=2", "cursor=%21", "cursor=a&cursor=b")) {
                withClue(bad) { api.get("history?$bad").answerCode shouldBe "configuration.invalid" }
            }
            val detail = api.get("history/2")
            detail.statusCode() shouldBe 200
            detail.answerJson["data"]["revision"].longValue() shouldBe 2
            for (missing in listOf("999", "0", "nobody-owns-this")) {
                withClue(missing) {
                    val answer = api.get("history/$missing")
                    answer.statusCode() shouldBe 404
                    answer.answerCode shouldBe "configuration.revision_missing"
                }
            }
            val reset = """{"changes":[{"key":"${ActivitySetting.KEY}","action":"reset"}]}"""
            val before = site.head()
            api.save(reset, listOf(tag(before))).statusCode() shouldBe 200
            site.head().revision shouldBe before.revision + 1
        }
    }

    @Test
    fun olderWriter() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_older")
            fleet.start(site, listOf(FleetCatalog.ADDITIVE.option)).close()
            val older = fleet.start(site, listOf(FleetCatalog.EDITABLE.option))
            val api = ConfigurationApiClient(older)
            val values = api.get("values").answerJson["data"]
            values["values"][ActivitySetting.KEY].intValue() shouldBe FleetInstallation.REVISED_WINDOW
            val added = older.ownSetting(FleetCatalog.ADDED_KEY)
            added["actual"].isNull shouldBe true
            listOf("status", "reason_code").map { added[it].textValue() } shouldBe listOf("unknown", "unsupported_key")
            site.unchangedBy {
                for (answer in listOf(api.preview(window(7), listOf(tag(site.head()))), api.save(window(7), listOf(tag(site.head()))))) {
                    answer.statusCode() shouldBe 409
                    answer.answerCode shouldBe "configuration.incompatible"
                }
            }
        }
    }

    @Test
    fun degradedRecovery() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_recovery")
            val server = fleet.start(site)
            val api = ConfigurationApiClient(server)
            val original = site.head()
            site.unchangedBy { api.preview(window(7), listOf(tag(original))).statusCode() shouldBe 200 }
            api.save(window(7), listOf(tag(original))).statusCode() shouldBe 200
            val saved = site.head()
            saved.revision shouldBe original.revision + 1
            site.whileSingletonIsLocked { server.ask("tick") }
            server.state()["admission"].textValue() shouldBe "degraded"
            server.ready() shouldBe 503
            server.health()["status"].textValue() shouldBe "UP"
            server.diagnosticsAnswer(site, api)
            server.overviewIsRefused()

            for (action in listOf("preview", "save")) {
                val correlation = UUID.randomUUID()
                val before = site.configurationLedger()
                val response = server.change(api, site, action, correlation)
                response.statusCode() shouldBe 503
                response.answerCode shouldBe "configuration.unavailable"
                response.answerCacheControl shouldContain "no-store"
                val rows = site.failuresOf(correlation)
                withClue(rows) {
                    rows.map { it["action"] to it["reason_code"] } shouldBe listOf(action to "unavailable")
                    rows.single()["actor"] shouldBe "${FleetControls.ADMIN}"
                    rows.single()["changes"] shouldBe "[]"
                }
                site.configurationLedger() shouldBe before.copy(failures = before.failures + 1)
            }
            site.failingAuditInserts {
                for (action in listOf("preview", "save")) {
                    val correlation = UUID.randomUUID()
                    val before = site.configurationLedger()
                    val faults = server.commandStorageFailures()
                    server.change(api, site, action, correlation).answerCode shouldBe "configuration.unavailable"
                    site.failuresOf(correlation).shouldBeEmpty()
                    site.configurationLedger() shouldBe before
                    withClue("the fault reached the insert") { (server.commandStorageFailures() > faults) shouldBe true }
                }
            }
            server.ask("tick")
            server.awaitState("normal", saved.revision)
            server.ready() shouldBe 200
            api.preview(window(8), listOf(tag(saved))).statusCode() shouldBe 200
            api.save(window(8), listOf(tag(saved))).statusCode() shouldBe 200
        }
    }

    @Test
    fun wireExamples() {
        onServer("api_wire") { server, site, api ->
            val head = site.head()
            val reads = listOf("catalog" to "commands/catalog.json", "values" to "commands/values.json")
            for ((route, example) in reads) {
                val first = api.get(route)
                first.shouldMatchResource(example)
                first.headers().firstValue("ETag").orElse(null) shouldBe tag(head)
                site.reportHeartbeat(server)
                api
                    .get(route)
                    .headers()
                    .firstValue("ETag")
                    .orElse(null) shouldBe tag(head)
            }
            api.preview(window(7), listOf(tag(head))).shouldMatchResource("commands/preview.json")
            val saved = api.save(window(7), listOf(tag(head)))
            saved.shouldMatchResource("commands/receipt.json")
            saved.headers().firstValue("ETag").orElse(null) shouldBe tag(site.head())
            api.get("history").shouldMatchResource("commands/history.json")
            api.get("history/${site.head().revision}").shouldMatchResource("commands/history-detail.json")
            val status = api.get("status")
            status.shouldMatchResource("status/instances.json")
            withClue("the route wraps the provider's projection once") {
                status.answerJson["data"]["instances"].map { it["boot_id"] } shouldBe server.status()["instances"].map { it["boot_id"] }
            }
            val invalid = api.preview(window("\"7\""), listOf(tag(site.head())))
            invalid.answerJson["error"]["details"].shouldMatchExample("commands/validation-error.json")
            for ((answer, code) in listOf(invalid to "configuration.invalid", api.get("history/999") to "configuration.revision_missing")) {
                answer.answerJson["error"]["doc_url"].textValue() shouldEndWith "/docs/pipeline-contract#$ANCHOR"
                answer.answerCode shouldBe code
            }
        }
        File(PackagedDpAdmin.repoRoot(), "docs/pipeline-contract.md").readText() shouldContain "\n### 13.28 Configuration administration\n"
        Fleet(directory).use { fleet -> fleet.failedAttemptReadsThroughTheRoute() }
    }

    @Test
    fun latchedRoutes() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_latched")
            val peer = fleet.start(site)
            val mcp = ConfigurationHelpMcp(peer.origin, ConfigurationHelpMcp.mint(peer))
            mcp.discovery()
            FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(site)
            peer.ask("tick")
            peer.shouldBeLatched("generation_changed")
            peer.walksTheLatch(mcp)
            peer.ask("tick")
            peer.walksTheLatch(mcp)
        }
    }

    @Test
    fun admissionThroughProxy() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_proxy")
            val server = fleet.start(site)
            ConfigurationCachingProxy(server.origin).use { proxy ->
                val through = ConfigurationApiClient(server, proxy.uri)
                val direct = ConfigurationApiClient(server)
                proxy.reachesTheOrigin(through, direct, "normal")
                site.whileSingletonIsLocked { server.ask("tick") }
                proxy.reachesTheOrigin(through, direct, "degraded")
                server.ask("tick")
                server.awaitState("normal", site.head().revision)
                proxy.reachesTheOrigin(through, direct, "recovered")
                FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(site)
                server.ask("tick")
                server.shouldBeLatched("generation_changed")
                proxy.reachesTheOrigin(through, direct, "latched")
            }
        }
    }

    private fun onServer(
        name: String,
        work: (FleetServer, FleetInstallation, ConfigurationApiClient) -> Unit,
    ) {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy(name)
            val server = fleet.start(site)
            work(server, site, ConfigurationApiClient(server))
        }
    }

    private fun FleetServer.change(
        api: ConfigurationApiClient,
        site: FleetInstallation,
        action: String,
        correlation: UUID,
    ): HttpResponse<String> =
        if (action == "preview") {
            api.preview(window(8), listOf(tag(site.head())), correlation = correlation)
        } else {
            api.save(window(8), listOf(tag(site.head())), correlation = correlation)
        }

    private companion object {
        const val MAX_BYTES = 64 * 1024

        /** The section-13 anchor of every configuration code; the heading it names exists in the contract. */
        const val ANCHOR = "1328-configuration-administration"

        val EXPECTED_TAG =
            mapOf(
                "absent" to "configuration.precondition_required",
                "malformed" to "configuration.invalid",
                "weak" to "configuration.invalid",
                "wildcard" to "configuration.invalid",
                "stale" to "configuration.stale",
                "two lines" to "configuration.invalid",
                "a comma list" to "configuration.invalid",
            )

        init {
            check(ROUTES.size == 7)
        }
    }
}
