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
                withClue("business enabled: $business") { server.walksEverySession(site, business) }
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
                                answer.answerCacheControl!! shouldContain "no-store"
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
                            answer.shouldRejectConfiguration(400, "configuration.invalid")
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
                answer.shouldRejectConfiguration(403, "configuration.read_only")
            }
        }
    }

    @Test
    fun headersAndBody() {
        onServer("api_headers") { _, site, api ->
            val current = tag(site.head())
            val stale = tag(site.head().copy(revision = 1))
            val tags =
                listOf(
                    "absent" to emptyList<String>(),
                    "malformed" to listOf("abc"),
                    "weak" to listOf("W/$current"),
                    "wildcard" to listOf("*"),
                    "stale" to listOf(stale),
                    "two lines" to listOf(current, stale),
                    "a comma list" to listOf("$current, $stale"),
                )
            for ((case, sent) in tags) {
                for (action in listOf("preview", "save")) {
                    withClue("$action with a $case tag") {
                        site.unchangedBy {
                            val answer = if (action == "preview") api.preview(window(7), sent) else api.save(window(7), sent)
                            val expected =
                                when (case) {
                                    "absent" -> 428
                                    "stale" -> 412
                                    else -> 400
                                }
                            answer.shouldRejectConfiguration(expected, EXPECTED_TAG.getValue(case))
                            answer.answerCacheControl shouldContain "no-store"
                        }
                    }
                }
            }
            for (operation in listOf(null, "not-a-uuid", "${UUID.randomUUID()},${UUID.randomUUID()}")) {
                withClue("save with operation $operation") {
                    site.unchangedBy {
                        api.save(window(7), listOf(current), operation).shouldRejectConfiguration(400, "configuration.invalid")
                    }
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
            api.checkProposalBodies(site, bodies, MAX_BYTES)
        }
    }

    @Test
    fun authorityWhileWaiting() {
        onServer("api_waiting") { _, site, api ->
            for (reset in listOf(false, true)) {
                val (person, cookie) = site.seatPerson("waiter-${UUID.randomUUID()}", null, admin = true, workspace = null)
                site.refusedWhileWaiting(api, cookie, person, reset = reset) {
                    if (reset) site.resetFactor(person) else site.demoteFromSuperAdmin(person)
                }
            }
            val (person, cookie) = site.seatPerson("replayer", null, admin = true, workspace = null)
            val operation = UUID.randomUUID().toString()
            val proposal = window(5)
            val head = site.head()
            api.save(proposal, listOf(tag(head)), operation, cookie).statusCode() shouldBe 200
            site.refusedWhileWaiting(api, cookie, person, false, operation, proposal, tag(head)) { site.demoteFromSuperAdmin(person) }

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
            val initial = site.configurationLedger()
            val committed = api.save(window(5), listOf(base), operation)
            committed.statusCode() shouldBe 200
            site.configurationLedger().let {
                it.receipts shouldBe initial.receipts + 1
                it.successes shouldBe initial.successes + 1
                it.revisions shouldBe initial.revisions + 1
            }
            val first = committed.answerJson["data"]
            first["replayed"].booleanValue() shouldBe false
            first["operation_id"].textValue() shouldBe operation
            first["changed_keys"].map { it.textValue() } shouldBe listOf(ActivitySetting.KEY)
            val stored = site.readApiRevision(site.head().revision)
            first["generation"] shouldBe stored["generation"]
            first["revision"] shouldBe stored["revision"]
            first.time("saved_at").toInstant() shouldBe stored.time("saved_at").toInstant()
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
                other.shouldRejectConfiguration(409, "configuration.command_conflict")
                val (_, cookie) = site.seatPerson("another-admin", null, admin = true, workspace = null)
                val foreign = api.save(window(5), listOf(base), operation, cookie)
                foreign.statusCode() shouldBe 409
                foreign.shouldRejectConfiguration(409, "configuration.command_conflict")
                listOf(other, foreign).forEach { it.shouldHideReceipt() }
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
                denied.shouldHideReceipt()
                denied.answerCacheControl!! shouldContain "no-store"
            }
        }
    }

    @Test
    fun historyAcrossPages() {
        onServer("api_history") { server, site, api ->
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
                withClue(bad) { api.get("history?$bad").shouldRejectConfiguration(400, "configuration.invalid") }
            }
            val detail = api.get("history/2")
            detail.statusCode() shouldBe 200
            detail.answerJson["data"]["revision"].longValue() shouldBe 2
            for (missing in listOf("999", "0", "nobody-owns-this")) {
                withClue(missing) {
                    val answer = api.get("history/$missing")
                    answer.statusCode() shouldBe 404
                    answer.shouldRejectConfiguration(404, "configuration.revision_missing")
                }
            }
            api.checkHistoryEdits(site)
            api.get("history?limit=1").statusCode() shouldBe 200
            api.get("history?limit=100").statusCode() shouldBe 200
            api.get("history?limit=101").shouldRejectConfiguration(400, "configuration.invalid")
            server.close()
            site.checkGenerationCursor(cursor, directory)
        }
    }

    @Test
    fun olderWriter() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.revised.copy("api_older")
            val newer = fleet.start(site, listOf(FleetCatalog.ADDITIVE.option))
            ConfigurationApiClient(newer).checkAbsentRestore(site)
            newer.close()
            val older = fleet.start(site, listOf(FleetCatalog.EDITABLE.option))
            val api = ConfigurationApiClient(older)
            val values = api.get("values").answerJson["data"]
            values["values"][ActivitySetting.KEY].intValue() shouldBe FleetInstallation.REVISED_WINDOW
            val status = api.get("status")
            status.statusCode() shouldBe 200
            val boot = older.status()["serving_boot_id"].textValue()
            val row = status.answerJson["data"]["instances"].single { it["boot_id"].textValue() == boot }
            row["settings"][ActivitySetting.KEY]["actual"].intValue() shouldBe FleetInstallation.REVISED_WINDOW
            val added = row["settings"][FleetCatalog.ADDED_KEY]
            added["actual"].isNull shouldBe true
            listOf("status", "reason_code").map { added[it].textValue() } shouldBe listOf("unknown", "unsupported_key")
            site.unchangedBy {
                for (answer in listOf(api.preview(window(7), listOf(tag(site.head()))), api.save(window(7), listOf(tag(site.head()))))) {
                    answer.statusCode() shouldBe 409
                    answer.shouldRejectConfiguration(409, "configuration.incompatible")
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
            site.checkStaleAudit(api)
            val help = ConfigurationHelpRoute("/docs/configuration")
            val manual = help.verify(server.origin)
            val mcp = ConfigurationHelpMcp(server.origin, ConfigurationHelpMcp.mint(server))
            mcp.discovery()
            server.awaitState("normal", saved.revision)
            val prior = server.page(FleetFamily.PIPELINES)
            prior.active shouldBe FleetInstallation.AGES.count { it <= 7 }
            server.ask("hold overview")
            val held = server.beginPage(FleetFamily.PIPELINES)
            server.awaitHeld("overview")
            site.whileSingletonIsLocked { server.ask("tick") }
            server.state()["admission"].textValue() shouldBe "degraded"
            server.ready() shouldBe 503
            server.health()["status"].textValue() shouldBe "UP"
            server.diagnosticsAnswer(site, api)
            server.overviewIsRefused()
            server.ask("release overview")
            held.join().active shouldBe prior.active
            held.join().unrelated shouldBe prior.unrelated
            help.verify(server.origin) shouldBe manual
            mcp.discovery()

            site.checkUnavailableActions(server, api)
            site.failingAuditInserts {
                for (action in listOf("preview", "save")) {
                    val correlation = UUID.randomUUID()
                    val before = site.configurationLedger()
                    val faults = server.commandStorageFailures()
                    val refusal = server.change(api, site, action, correlation)
                    refusal.statusCode() shouldBe 503
                    refusal.shouldRejectConfiguration(503, "configuration.unavailable")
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
        verifyRunningValuesShapeChecks()
        Fleet(directory).use { fleet -> fleet.failedAttemptReadsThroughTheRoute() }
        onServer("api_wire") { server, site, api ->
            val fixture = requireNotNull(FleetCatalog::class.java.getResource(FleetCatalog.RESOURCE)).readText()
            ConfigurationApiWire(site, fixture).exercise(api, server)
            val invalid = api.preview(window("\"7\""), listOf(tag(site.head())))
            invalid.answerJson["error"]["details"].shouldMatchExample("commands/validation-error.json")
            for ((answer, code) in listOf(invalid to "configuration.invalid", api.get("history/999") to "configuration.revision_missing")) {
                answer.shouldRejectConfiguration(if (code == "configuration.invalid") 400 else 404, code)
                answer.answerCode shouldBe code
            }
        }
        ANCHOR shouldBe "1328-configuration-administration"
    }

    @Test
    fun runningValuesAcrossProcessesAndLifecycle() {
        Fleet(directory).use { fleet ->
            val site = FleetInstallation.pristine.copy("api_running_two")
            val defaultServer = fleet.start(site, listOf("packaged"))
            val overrideEnv =
                mapOf(
                    "DATAPIPELINES_EXECUTOR_MAX_PARALLEL_NODES" to "4",
                    "DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS" to "45",
                    "DATAPIPELINES_EXECUTOR_MAX_CONCURRENT_EXECUTIONS_GLOBAL" to "77",
                    "DATAPIPELINES_EXECUTOR_NODE_QUERY_TIMEOUT_SECONDS_BY_DIALECT_LAKE" to "240",
                )
            val overrideServer = fleet.start(site, listOf("packaged"), environment = overrideEnv)
            verifyTwoProcessRunningValues(defaultServer, overrideServer)
            verifyManagedLifecycleOrigins(fleet, site, defaultServer, overrideServer)
            overrideServer.close()
            defaultServer.close()

            // Environment import of 14 proves explicit origin, contrasting with untouched shipped file import (unknown).
            val envSite = FleetInstallation.pristine.copy("api_running_env_import")
            val envServer = fleet.start(envSite, listOf("packaged"), environment = mapOf(CONFIGURATION_ACTIVITY_ALIAS to "14"))
            val envStatus = ConfigurationApiClient(envServer).get("status").answerJson["data"]
            envStatus["running_values"][ActivitySetting.KEY].let {
                Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
            } shouldBe Triple("value", 14, "explicit")
            envServer.close()
        }
    }

    private fun verifyTwoProcessRunningValues(
        defaultServer: FleetServer,
        overrideServer: FleetServer,
    ) {
        for (server in listOf(defaultServer, overrideServer)) {
            val api = ConfigurationApiClient(server)
            val statusResp = api.get("status")
            statusResp.shouldMatchResource("status/instances.json")
            val status = statusResp.answerJson["data"]
            val catalog = api.get("catalog").answerJson["data"]
            status.shouldMatchRunningValuesCatalog(catalog)
            val running = status["running_values"]
            running.size() shouldBe 350
            running.properties().count { it.value["state"].textValue() == "value" } shouldBe 19
            running.properties().count { it.value["state"].textValue() == "masked" } shouldBe 331
            val consumers = server.ask("consumers")
            running[ActivitySetting.KEY]["value"].intValue() shouldBe consumers["activity_in_use"].intValue()
            running[co.datapipelines.application.configuration.ProductionRunningValues.RECONCILE_SECONDS]["value"].longValue() shouldBe
                consumers["reconcile_scheduled_seconds"].longValue()
            running[co.datapipelines.application.configuration.ProductionRunningValues.EXPIRY_SECONDS]["value"].longValue() shouldBe
                consumers["expiry_timings_seconds"].longValue()
            running[co.datapipelines.application.configuration.ProductionRunningValues.POLL_SECONDS]["value"].intValue() shouldBe
                status["poll_seconds"].intValue()
            running[co.datapipelines.application.configuration.ProductionRunningValues.RETENTION_SECONDS]["value"].longValue() shouldBe
                consumers["retention_timings_seconds"].longValue()
            running[co.datapipelines.application.configuration.ProductionRunningValues.MAX_PARALLEL_NODES]["value"].intValue() shouldBe
                consumers["max_parallel_nodes"].intValue()
            val maxPerInstanceKey = co.datapipelines.application.configuration.ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE
            val queryTimeoutKey = co.datapipelines.application.configuration.ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS
            running[maxPerInstanceKey]["value"].intValue() shouldBe consumers["max_concurrent_per_instance"].intValue()
            running[queryTimeoutKey]["value"].intValue() shouldBe consumers["node_query_timeout_seconds"].intValue()
            running["spring.datasource.url"]["state"].textValue() shouldBe "masked"
            running["datapipelines.executor.max-concurrent-executions-global"]["state"].textValue() shouldBe "masked"
            running["datapipelines.executor.node-query-timeout-seconds-by-dialect.<dialect>"]["state"].textValue() shouldBe "masked"
        }

        val defaultRv = ConfigurationApiClient(defaultServer).get("status").answerJson["data"]["running_values"]
        defaultRv[co.datapipelines.application.configuration.ProductionRunningValues.MAX_PARALLEL_NODES].let {
            it["value"].intValue() to it["origin"].textValue()
        } shouldBe (4 to "default")
        defaultRv[co.datapipelines.application.configuration.ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE].let {
            it["value"].intValue() to it["origin"].textValue()
        } shouldBe (100 to "default")
        defaultRv[ActivitySetting.KEY].let { it["value"].intValue() to it["origin"].textValue() } shouldBe (14 to "unknown")

        val overrideRv = ConfigurationApiClient(overrideServer).get("status").answerJson["data"]["running_values"]
        overrideRv[co.datapipelines.application.configuration.ProductionRunningValues.MAX_PARALLEL_NODES].let {
            it["value"].intValue() to it["origin"].textValue()
        } shouldBe (4 to "explicit")
        overrideRv[co.datapipelines.application.configuration.ProductionRunningValues.NODE_QUERY_TIMEOUT_SECONDS].let {
            it["value"].intValue() to it["origin"].textValue()
        } shouldBe (45 to "explicit")
        overrideRv[co.datapipelines.application.configuration.ProductionRunningValues.MAX_CONCURRENT_PER_INSTANCE].let {
            it["value"].intValue() to it["origin"].textValue()
        } shouldBe (77 to "explicit")
    }

    private fun verifyManagedLifecycleOrigins(
        fleet: Fleet,
        site: FleetInstallation,
        first: FleetServer,
        second: FleetServer,
    ) {
        val api = ConfigurationApiClient(first)
        api.save(window(7), listOf(tag(site.head()))).statusCode() shouldBe 200
        awaitBothApplied(site, first, second, expectedValue = 7, expectedOrigin = "explicit")

        api.save("""{"changes":[{"key":"${ActivitySetting.KEY}","action":"reset"}]}""", listOf(tag(site.head()))).statusCode() shouldBe 200
        awaitBothApplied(site, first, second, expectedValue = 14, expectedOrigin = "explicit")

        api.save(window(9), listOf(tag(site.head()))).statusCode() shouldBe 200
        awaitBothApplied(site, first, second, expectedValue = 9, expectedOrigin = "explicit")

        api
            .save("""{"changes":[{"key":"${ActivitySetting.KEY}","action":"restore","from_revision":1}]}""", listOf(tag(site.head())))
            .statusCode() shouldBe 200
        awaitBothApplied(site, first, second, expectedValue = 14, expectedOrigin = "explicit")

        // Restarting a peer with a different env input keeps the applied DB revision's explicit origin.
        val restarted = fleet.start(site, listOf("packaged"), environment = mapOf(CONFIGURATION_ACTIVITY_ALIAS to "25"))
        try {
            ConfigurationApiClient(restarted).get("status").answerJson["data"]["running_values"][ActivitySetting.KEY].let {
                Triple(it["state"].textValue(), it["value"].intValue(), it["origin"].textValue())
            } shouldBe Triple("value", 14, "explicit")
        } finally {
            restarted.close()
        }
    }

    private fun awaitBothApplied(
        site: FleetInstallation,
        first: FleetServer,
        second: FleetServer,
        expectedValue: Int,
        expectedOrigin: String,
    ) {
        val rev = site.head().revision
        for (server in listOf(first, second)) {
            server.awaitState("normal", rev)
            server.ask("tick")
            FleetServer.awaitTrue("running_values at rev $rev") {
                val rv = ConfigurationApiClient(server).get("status").answerJson["data"]["running_values"][ActivitySetting.KEY]
                rv["state"].textValue() == "value" && rv["value"].intValue() == expectedValue && rv["origin"].textValue() == expectedOrigin
            }
        }
    }

    @Test
    fun latchedRoutes() {
        Fleet(directory).use { fleet ->
            val skill = File(PackagedDpAdmin.repoRoot(), "modules/mcp-server/src/main/resources/skill/dashboards-errors.md")
            val refusal = skill.readLines().single { it.startsWith("| 503 | `configuration.unavailable`") }
            for (business in listOf(false, true)) {
                fleet.checkAdmissionRestart(business, refusal)
            }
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
                val key = ConfigurationHelpMcp.mint(server)
                val client = ConfigurationHelpMcp(proxy.uri, key)
                val live = ConfigurationHelpMcp(server.origin, key)
                client.shouldInitializeHelp()
                live.shouldInitializeHelp()
                proxy.reachesTheOrigin(through, direct, "normal", client, live)
                site.whileSingletonIsLocked { server.ask("tick") }
                proxy.reachesTheOrigin(through, direct, "degraded", client, live)
                server.ask("tick")
                server.awaitState("normal", site.head().revision)
                proxy.reachesTheOrigin(through, direct, "recovered", client, live)
                FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(site)
                server.ask("tick")
                server.shouldBeLatched("generation_changed")
                proxy.reachesTheOrigin(through, direct, "latched", client, live)
            }
        }
    }

    private fun FleetInstallation.checkGenerationCursor(
        cursor: String,
        directory: Path,
    ) {
        val old = head()
        FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(this)
        head().generation shouldNotBe old.generation
        head().revision shouldBe old.revision
        // FleetDamage duplicates revisions only. History also requires the success row for each copied revision.
        migrator.update(
            """
            INSERT INTO public.system_config_audit
                (actor, action, generation, revision, changes_json, outcome, correlation_id, recorded_at)
            SELECT actor, action, ?, revision, changes_json, outcome, correlation_id, recorded_at
            FROM public.system_config_audit WHERE generation = ? AND outcome = 'success'
            """.trimIndent(),
            head().generation,
            old.generation,
        )
        Fleet(directory).use { fresh ->
            val api = ConfigurationApiClient(fresh.start(this))
            unchangedBy { api.get("history?cursor=$cursor").shouldRejectConfiguration(412, "configuration.stale") }
            val page = api.get("history")
            page.statusCode() shouldBe 200
            page.answerJson["data"]["generation"].textValue() shouldBe head().generation.toString()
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

    private fun FleetInstallation.checkUnavailableActions(
        server: FleetServer,
        api: ConfigurationApiClient,
    ) {
        for (action in listOf("preview", "save")) {
            val correlation = UUID.randomUUID()
            val before = configurationLedger()
            val start = now()
            val response = server.change(api, this, action, correlation)
            val end = now()
            response.statusCode() shouldBe 503
            response.shouldRejectConfiguration(503, "configuration.unavailable")
            response.answerCacheControl shouldContain "no-store"
            assertFailureRow(correlation, start, end, action, "unavailable")
            configurationLedger() shouldBe before.copy(failures = before.failures + 1)
        }
    }

    private fun FleetInstallation.checkStaleAudit(api: ConfigurationApiClient) {
        val target = head()
        (target.revision > 1) shouldBe true
        val correlation = UUID.randomUUID()
        val before = configurationLedger()
        val start = now()
        val answer = api.save(window(8), listOf(tag(target.copy(revision = 1))), correlation = correlation)
        val end = now()
        answer.statusCode() shouldBe 412
        answer.shouldRejectConfiguration(412, "configuration.stale")
        assertFailureRow(correlation, start, end, "save", "stale", target = target)
        configurationLedger() shouldBe before.copy(failures = before.failures + 1)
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

    companion object {
        const val MAX_BYTES = 64 * 1024

        /** The section-13 anchor of every configuration code; the heading it names exists in the contract. */
        val ANCHOR =
            File(PackagedDpAdmin.repoRoot(), "docs/pipeline-contract.md")
                .readLines()
                .single { it.startsWith("### 13.28 ") }
                .removePrefix("### ")
                .lowercase()
                .replace(Regex("[^a-z0-9 -]"), "")
                .replace(' ', '-')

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
