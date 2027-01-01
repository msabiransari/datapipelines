package co.datapipelines.integration

import co.datapipelines.integration.Fleet.Companion.QUIET_TIMERS
import co.datapipelines.integration.Fleet.Companion.brokerThrough
import co.datapipelines.integration.Fleet.Companion.databaseThrough
import co.datapipelines.integration.Fleet.Companion.together
import co.datapipelines.integration.FleetInstallation.Companion.REVISED_WINDOW
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.ApplicationContext
import java.net.InetAddress
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/**
 * The refresh of the managed settings over real servers: packaged applications in JVMs of their own, one primary and one broker.
 * Only the trigger that a case names can act, because every timer is out of the way unless the case sets it.
 */
class ConfigurationFleetIntegrationTest : SharedOneProviderOidcE2eBase() {
    @TempDir
    private lateinit var directory: Path

    @LocalServerPort
    private var port: Int = 0

    @Autowired
    private lateinit var context: ApplicationContext

    private fun fleet(work: Fleet.() -> Unit) = Fleet(directory).use(work)

    @Test
    fun startupAndRestart() {
        fleet {
            val site = FleetInstallation.pristine.copy("startup")
            val first = launch(site, listOf(FleetCatalog.EDITABLE.option, "hold-first", "hold-reads"))
            first.awaitHeld("participant")
            withClue("nothing captures or serves before the first target is prepared as a whole") {
                first.ask("gates")["first_read"].isNull shouldBe true
                first.listening shouldBe false
                site.reports().keys.shouldBeEmpty()
            }
            first.ask("release participant")
            first.awaitReady()
            first.ask("gates")["first_read"].shouldServe(1, 14)
            first.active() shouldBe setOf(2)
            withClue("the start's own read admitted it: the read of the subscription has not begun") {
                first.awaitHeld("reads")
                first.state()["admission"].textValue() shouldBe "normal"
            }
            first.ask("release reads")
            first.save(site.head(), 7) shouldHaveSaved 2
            first.awaitState("normal", 2)
            first.close()

            val refused = launch(site, listOf(FleetCatalog.EDITABLE.option, "fail-first"))
            refused.awaitExit() shouldNotBe 0
            refused.logs() shouldContain "(bind_failed)"
            refused.listening shouldBe false

            val inputs = mapOf("observed" to "21", "packaged" to null, "malformed" to FLEET_CANARY)
            val servers = together(inputs.values.map { { start(site, environment = activityInput(it)) } })
            servers.map { it.status()["serving_boot_id"].textValue() }.toSet().size shouldBe inputs.size
            inputs.keys.zip(servers).forEach { (case, server) ->
                withClue(case) {
                    server.ask("gates")["first_read"].shouldServe(2, 7)
                    server.active() shouldBe setOf(1)
                    val boot = server.status()["serving_boot_id"].textValue()
                    requireNotNull(site.report(boot)).storedStartupInput() shouldBeStartupInput case
                    server.ownSetting()["startup_input"] shouldBeStartupInput case
                    server.shouldNotRevealCanary(site)
                }
            }
        }
    }

    @Test
    fun shippedWindowIsManagedAndUnrelatedStartupChecksStillRun() {
        fleet {
            val external = FleetInstallation.pristine.copy("external")
            val managed = FleetInstallation.initialized.copy("refusals")
            start(external, SHIPPED, activityInput("21")).active() shouldBe setOf(3)
            val editable = listOf(FleetCatalog.EDITABLE.option)
            val theme = QUIET_TIMERS + ("datapipelines.ui.theme" to "no-such-theme")
            val bootstrap = QUIET_TIMERS + ("datapipelines.bootstrap.datasources-file" to "/none/datasources.yml")
            val badInput = FleetInstallation.pristine.copy("invalid_window")
            val refusals =
                listOf<Pair<String, () -> FleetServer>>(
                    "Configuration startup refused (input_unavailable)." to { launch(badInput, SHIPPED, activityInput("x1")) },
                    "datapipelines.ui.theme 'no-such-theme' matches no vendored" to { launch(managed, editable, properties = theme) },
                    "datapipelines.bootstrap.datasources-file is set but" to { launch(managed, editable, properties = bootstrap) },
                )
            together(refusals.map { (text, start) -> { start().shouldRefuseToStart(text) } })
        }
    }

    @Test
    fun localAfterCommit() {
        fleet {
            val site = FleetInstallation.initialized.copy("local")
            val server = start(site, listOf(FleetCatalog.EDITABLE.option, "hints-dropped"))
            val before = server.page(FleetFamily.PIPELINES)
            server.ask("hold overview")
            val held = server.beginPage(FleetFamily.PIPELINES)
            server.awaitHeld("overview")

            server.ask("hold participant")
            server.save(site.head(), 7) shouldHaveSaved 2
            server.awaitHeld("participant")
            site.head().revision shouldBe 2
            server.state().shouldServe(1, 14)
            server.ask("release participant")
            server.awaitState("normal", 2).shouldServe(2, 7)
            server.active() shouldBe setOf(1)
            listOf("COMMIT", "HINT", "TICK").map(server::reads) shouldBe listOf(1, 0, 0)

            server.ask("release overview")
            held.join().active shouldBe 2
            held.join().unrelated shouldBe before.unrelated
            server.page(FleetFamily.PIPELINES).unrelated shouldBe before.unrelated

            server.ask("fail participant")
            server.save(site.head(), 30) shouldHaveSaved 3
            site.head().revision shouldBe 3
            server.shouldBeDegraded("bind_failed", 2, 7)
            FleetServer.awaitTrue("the failed attempt") { server.ownRow()["attempted_revision"].longValue() == 3L }
            server.ownRow()["applied_revision"].longValue() shouldBe 2
            server.ownSetting() shouldBeReading "failed_attempt"
            server.ask("pass participant")
            server.ask("tick")
            server.awaitState("normal", 3).shouldServe(3, 30)
            server.active() shouldBe setOf(3)
        }
    }

    @Test
    fun onlyACommitWakes() {
        fleet {
            val site = FleetInstallation.initialized.copy("wakes")
            val server = start(site, listOf(FleetCatalog.EDITABLE.option, "hints-dropped"))
            val base = site.head()
            val rule = "ALTER TABLE public.system_config_audit"
            site.execute("$rule ADD CONSTRAINT fleet_no_success CHECK (outcome <> 'success') NOT VALID")
            server.save(base, 7) shouldBeRefused "audit_failed"
            site.head() shouldBe base
            server.signals() shouldBe (0 to 0)

            site.execute("$rule DROP CONSTRAINT fleet_no_success")
            val operation = UUID.randomUUID()
            server.save(base, 7, operation) shouldHaveSaved 2
            server.awaitState("normal", 2)
            server.signals() shouldBe (1 to 1)

            val replay = server.save(base, 7, operation)
            replay["replayed"].booleanValue() shouldBe true
            replay["revision"].longValue() shouldBe 2
            server.save(base, 8) shouldBeRefused "stale"
            server.signals() shouldBe (1 to 1)
        }
    }

    @Test
    fun hintOnIdlePeer() {
        fleet {
            val site = FleetInstallation.initialized.copy("hint")
            val (writer, peer) = together(List(2) { { start(site) } })
            val channel = channel()
            writer.save(site.head(), 7) shouldHaveSaved 2
            peer.awaitState("normal", 2).shouldServe(2, 7)
            peer.state()["in_use"].intValue() shouldBe 7
            listOf("COMMIT", "HINT", "TICK").map(peer::reads) shouldBe listOf(0, 1, 0)
            peer.active() shouldBe setOf(1)
            val golden = fleetGolden("events/changed.json") as ObjectNode
            channel.messages shouldBe listOf(golden.put("generation", site.head().generation.toString()).toString())

            val stale = """{"generation":"${site.head().generation}","revision":1}"""
            val foreign = """{"generation":"${UUID.randomUUID()}","revision":90}"""
            listOf(stale, foreign).forEach { channel.publish(it.encodeToByteArray()) shouldBeGreaterThan 1 }
            FleetServer.awaitTrue("a read for each valid hint") { peer.reads("HINT") == 3 }
            peer.awaitState("normal", 2).shouldServe(2, 7)

            val refused = invalidHints(site.head().generation)
            refused.forEach { channel.publish(it) }
            FleetServer.awaitTrue("every refusal") { peer.count("event=configuration.hint_refused") == refused.size }
            peer.reads("HINT") shouldBe 3
            peer.logs() shouldNotContain FLEET_CANARY

            peer.ask("hold reads")
            writer.save(site.head(), 30) shouldHaveSaved 3
            peer.awaitHeld("reads")
            writer.save(site.head(), 8) shouldHaveSaved 4
            writer.save(site.head(), 21) shouldHaveSaved 5
            peer.state().shouldServe(2, 7)
            peer.ask("release reads")
            peer.awaitState("normal", 5).shouldServe(5, 21)
            peer.active() shouldBe setOf(3)
        }
    }

    @Test
    fun reconnectWithoutHint() {
        fleet {
            val site = FleetInstallation.initialized.copy("reconnect")
            val link = brokerLink()
            val writer = start(site)
            val peer = start(site, properties = QUIET_TIMERS + brokerThrough(link))
            val subscribed = peer.reads("SUBSCRIBED")
            link.cut()
            writer.save(site.head(), 7) shouldHaveSaved 2
            writer.awaitState("normal", 2)
            peer.state().shouldServe(1, 14)
            link.restore()
            peer.awaitState("normal", 2).shouldServe(2, 7)
            peer.reads("SUBSCRIBED") shouldBeGreaterThan subscribed
            listOf("COMMIT", "HINT", "TICK").map(peer::reads) shouldBe listOf(0, 0, 0)
            peer.active() shouldBe setOf(1)
        }
    }

    @Test
    fun periodicWithoutBroker() {
        fleet {
            val site = FleetInstallation.initialized.copy("periodic")
            val writer = start(site, listOf(FleetCatalog.EDITABLE.option, "hints-dropped"))
            val peer = start(site, properties = timers(reconcile = 2, expiry = 6))
            val subscribed = peer.reads("SUBSCRIBED")
            writer.save(site.head(), 7) shouldHaveSaved 2
            val committed = System.nanoTime()
            peer.awaitState("normal", 2).shouldServe(2, 7)
            val converged = Duration.ofNanos(System.nanoTime() - committed)
            println("event=configuration.fleet_periodic_convergence millis=${converged.toMillis()}")
            withClue("one period, one bounded transaction and the harness's own polling") {
                converged shouldBeLessThan Duration.ofSeconds(2 + 5 + 1)
            }
            listOf("COMMIT", "HINT").map(peer::reads) shouldBe listOf(0, 0)
            peer.reads("SUBSCRIBED") shouldBe subscribed
            peer.reads("TICK") shouldBeGreaterThan 0
            FleetServer.awaitTrue("the peer's report of revision 2") { peer.ownRow()["applied_revision"].longValue() == 2L }
            peer.ownSetting()["status"].textValue() shouldBe "applied"
            peer.ownRow()["applied_revision"].longValue() shouldBe 2
            peer.active() shouldBe setOf(1)
        }
    }

    @Test
    fun atomicParticipant() {
        fleet {
            val site = FleetInstallation.initialized.copy("atomic")
            val server = start(site, listOf(FleetCatalog.EDITABLE.option, "hints-dropped"))
            server.ask("capture old").shouldServe(1, 14)
            server.ask("hold reads")
            server.save(site.head(), 7) shouldHaveSaved 2
            server.awaitHeld("reads")
            site.head().revision shouldBe 2
            withClue("the committing process still serves the former pair as a whole") {
                server.ask("capture fresh").shouldServe(1, 14)
            }
            server.ask("hold participant")
            server.ask("release reads")
            server.awaitHeld("participant")
            server.ask("capture fresh").shouldServe(1, 14)
            server.ask("release participant")
            server.awaitState("normal", 2).shouldServe(2, 7)
            server.ask("capture new").shouldServe(2, 7)
            server.ask("held old").shouldServe(1, 14)

            server.ask("fail participant")
            server.save(site.head(), 30) shouldHaveSaved 3
            server.shouldBeDegraded("bind_failed", 2, 7)
            server.ask("held new").shouldServe(2, 7)
            FleetServer.awaitTrue("the failed attempt") { server.ownRow()["attempted_revision"].longValue() == 3L }
            server.ownSetting() shouldBeReading "failed_attempt"
            server.ask("tick")
            server.awaitState("degraded", 2)
            server.ask("pass participant")
            server.ask("tick")
            server.awaitState("normal", 3).shouldServe(3, 30)
            server.ownSetting()["status"].textValue() shouldBe "applied"
            server.ready() shouldBe 200
        }
    }

    @Test
    fun admissionTransitions() {
        fleet {
            val site = FleetInstallation.revised.copy("admission")
            val link = brokerLink()
            val server = start(site, properties = QUIET_TIMERS + FleetWork.SCHEDULING + brokerThrough(link))
            val work = FleetWork(server, site).apply { prepare() }
            work.awaitRun(work.request(FleetWork.FAST), "succeeded")
            server.ask("capture held").shouldServe(2, REVISED_WINDOW)

            link.cut()
            FleetServer.awaitTrue("the component refusal") { server.ready() == 503 }
            server.state()["admission"].textValue() shouldBe "normal"
            link.restore()
            FleetServer.awaitTrue("the component to return") { server.ready() == 200 }

            site.whileSingletonIsLocked { server.ask("tick") }
            server.shouldBeDegraded("store_unavailable", 2, REVISED_WINDOW)
            server.ask("held held").shouldServe(2, REVISED_WINDOW)
            server.save(site.head(), 7) shouldBeRefused "store_unavailable"
            server.preview(site.head(), 7) shouldBeRefused "store_unavailable"
            val waiting = work.request(FleetControls.MANAGED_RUN)
            work.awaitRun(work.request(FleetWork.FAST), "succeeded")
            work.state(waiting) shouldBe "queued"
            server.ask("tick")
            server.awaitState("normal", 2)
            server.ready() shouldBe 200
            work.awaitRun(waiting, "succeeded")

            latchDuringExecution(server, site, work)
        }
    }

    /** The primary moves to an incompatible history while one execution runs and one launch is halfway through the gate. */
    private fun latchDuringExecution(
        server: FleetServer,
        site: FleetInstallation,
        work: FleetWork,
    ) {
        val running = work.request(FleetWork.SLOW)
        work.awaitRun(running, "running")
        work.awaitSleeping()
        server.ask("hold launch")
        val launching = server.begin("admit")
        server.awaitHeld("launch")
        val executions = work.executions()
        FleetDamage.HIGHER_READER_FLOOR.inflict(site)
        val reports = site.reports()

        val refused = server.refusesBeforeItsFence(work, running)
        withClue("the launch in progress delays the fence by its bound, not for ever") {
            FleetServer.awaitTrue("the end of the fence") { "event=configuration.fence_complete" in server.logs() }
            server.logs() shouldContain "event=scheduler.admission_wait_expired"
        }
        server.shouldBeLatched("reader_floor_incompatible")
        work.storedExecution(running) shouldBe "ABORTED"
        server.ask("release launch")
        launching.join()["admitted"].booleanValue() shouldBe true
        val left = work.recordThroughConsole(FleetWork.LATE)
        site.reports() shouldBe reports

        FleetDamage.HIGHER_READER_FLOOR.repair(site)
        server.ask("tick")
        server.shouldBeLatched("reader_floor_incompatible")
        listOf(left, refused).forEach { work.storedState(it) shouldBe "queued" }
        work.executions() shouldBe executions
        site.reports().keys.shouldBeEmpty()
    }

    @Test
    fun recoveryLosesToShutdown() {
        fleet {
            val site = FleetInstallation.initialized.copy("shutdown")
            val server = start(site)
            server.ask("fail participant")
            server.save(site.head(), 7) shouldHaveSaved 2
            server.shouldBeDegraded("bind_failed", 1, 14)
            server.ask("pass participant")
            server.ask("hold participant")
            server.begin("tick")
            server.awaitHeld("participant")
            server.terminate()
            FleetServer.awaitTrue("the gate to close") { !server.state()["isOpen"].booleanValue() }
            server.begin("release participant")
            while (server.alive) {
                withClue("a recovery that ends during the shutdown reopens nothing") {
                    runCatching { server.ready() }.getOrDefault(0) shouldNotBe 200
                    runCatching { server.state()["isOpen"].booleanValue() }.getOrDefault(false) shouldBe false
                }
            }
        }
    }

    @Test
    fun primaryFence() {
        fleet {
            together(FleetDamage.entries.map { damage -> { withClue(damage) { latchesUntilRestart(damage) } } })
            together(listOf({ recoversFromInvalidValue() }, { recoversFromLockTimeout() }, { incompatibleStartExits() }))
        }
    }

    @Test
    fun survivingRestore() {
        fleet {
            val site = FleetInstallation.revised.copy("restore")
            val (early, late) = together(List(2) { { start(site) } })
            val before = site.head()
            // The same database again, as it was before anything was imported.
            FleetInstallation.pristine.copy("restore")
            early.tickUntilLatched()
            early.shouldBeLatched("unexpected_first_run")

            val fresh = start(site, environment = activityInput("21"))
            val after = site.head()
            after.generation shouldNotBe before.generation
            after.revision shouldBe 1
            fresh.state().shouldServe(1, 21)
            late.tickUntilLatched()
            late.shouldBeLatched("generation_changed")

            fresh.save(before, 7) shouldBeRefused "stale"
            listOf(early to "unexpected_first_run", late to "generation_changed").forEach { (survivor, reason) ->
                survivor.save(after, 7) shouldBeRefused reason
                survivor.ask("tick")
                survivor.shouldBeLatched(reason)
            }
            site.head() shouldBe after
            site.reports().keys shouldBe setOf(fresh.status()["serving_boot_id"].textValue())
        }
    }

    @Test
    fun activeBeanStatus() {
        fleet {
            val site = FleetInstallation.initialized.copy("bean")
            val server = start(site, listOf(FleetCatalog.EDITABLE.option, "hints-dropped"))
            server.ownSetting() shouldBeReading "applied"
            server.ask("alter 99")
            server.ask("tick")
            server.ownSetting() shouldBeReading "other_value_in_use"
            val degraded = server.state()
            listOf("admission", "reason").map { degraded[it].textValue() } shouldBe listOf("degraded", "readback_mismatch")
            server.ask("alter none")
            server.ask("tick")
            server.ownSetting() shouldBeReading "applied"
            server.state()["admission"].textValue() shouldBe "normal"

            site.database.saveWindow(7, ActivitySetting.KEY)
            site.database.saveWindow(14, ActivitySetting.KEY)
            server.ownSetting() shouldBeReading "behind_at_equal_value"

            server.ask("inactive true")
            server.ask("tick")
            server.ownSetting() shouldBeReading "inactive"
            server.state()["admission"].textValue() shouldBe "normal"
            site.database.saveWindow(7, ActivitySetting.KEY)
            server.ask("inactive false")
            server.ask("tick")
            server.awaitState("normal", 4).shouldServe(4, 7)
            server.state()["in_use"].intValue() shouldBe 7
            server.active() shouldBe setOf(1)
        }
    }

    @Test
    fun installedAheadAndSuspended() {
        fleet {
            val site = FleetInstallation.initialized.copy("suspended")
            site.database.saveWindow(7, ActivitySetting.KEY)
            val older = start(site)
            val newer = start(site, listOf(FleetCatalog.ADDITIVE.option))
            withClue("a compatible older reader follows the keys it knows and changes nothing") {
                older.awaitState("normal", 3).shouldServe(3, 7)
                older.ownSetting(FleetCatalog.ADDED_KEY) shouldBeReading "unsupported"
                older.ownSetting()["status"].textValue() shouldBe "applied"
                newer.ownSetting(FleetCatalog.ADDED_KEY)["status"].textValue() shouldBe "applied"
                older.preview(site.head(), 8) shouldBeRefused "incompatible"
                older.save(site.head(), 8) shouldBeRefused "incompatible"
            }

            val next = FleetInstallation.initialized.copy("suspends")
            next.database.saveWindow(7, ActivitySetting.KEY)
            val server = start(next, listOf(FleetCatalog.SUSPENDED.option), activityInput(FLEET_CANARY))
            server.ask("gates")["first_read"].shouldServe(3, 7)
            server.state()["in_use"].intValue() shouldBe 7
            server.active() shouldBe setOf(1)
            server.ownSetting()["status"].textValue() shouldBe "applied"
            server.ownSetting()["startup_input"] shouldBeStartupInput "malformed"
            val head = next.head()
            server.save(head, 8) shouldBeRefused "read_only"
            next.head() shouldBe head
            server.shouldNotRevealCanary(next)

            server.ask("inactive true")
            server.ask("tick")
            server.ownSetting() shouldBeReading "inactive"
            next.database.saveWindow(30, ActivitySetting.KEY)
            server.ask("inactive false")
            server.ask("tick")
            server.awaitState("normal", 4).shouldServe(4, 30)
            server.active() shouldBe setOf(3)
        }
    }

    @Test
    fun bootReportLifecycle() {
        fleet {
            val site = FleetInstallation.initialized.copy("reports")
            val former = site.reports().keys
            val link = databaseLink(site)
            val short = timers(reconcile = 1, expiry = 3, retention = 6)
            val linked = short + databaseThrough(link, site)
            val reader = start(site, environment = activityInput(FLEET_CANARY))
            val servers = together(listOf(short, short, linked, linked).map { { start(site, properties = it) } })
            val (clean, killed, unretired) = servers
            val separated = servers.last()
            val boots = servers.map { it.status()["serving_boot_id"].textValue() }
            reader.statusOf(boots) shouldBe List(boots.size) { "applied" }

            clean.close()
            withClue("a clean end is out at once") { reader.statusOf(boots.take(1)) shouldBe listOf(null) }
            requireNotNull(site.report(boots.first()))["retired_at"].isNull shouldBe false
            link.cut()
            killed.kill()
            unretired.terminate()
            reader.shouldAge(site, boots.drop(1))

            reader.ask("tick")
            site.reports().keys - former shouldBe setOf(reader.status()["serving_boot_id"].textValue())
            unretired.awaitExit()
            link.restore()
            withClue("a start whose row is gone never brings the former registration back") {
                FleetServer.awaitTrue("a new registration") { separated.state()["admission"].textValue() == "normal" }
                (separated.status()["serving_boot_id"].textValue() in boots) shouldBe false
                separated.ownSetting()["status"].textValue() shouldBe "applied"
                site
                    .reports()
                    .keys
                    .intersect(boots.toSet())
                    .shouldBeEmpty()
            }

            reader.shouldNotRevealCanary(site)
            val row = site.reports().getValue(reader.status()["serving_boot_id"].textValue())
            row.fieldNames().asSequence().toList() shouldContainExactlyInAnyOrder REPORT_FIELDS
            row["instance_id"].textValue() shouldNotContain InetAddress.getLocalHost().hostName
        }
    }

    @Test
    fun failedAttemptAfterExpiry() {
        fleet {
            val site = FleetInstallation.initialized.copy("expired")
            val server = start(site, properties = timers(reconcile = 1, expiry = 3, retention = 600))
            val boot = server.status()["serving_boot_id"].textValue()
            val row = { requireNotNull(site.report(boot)) }
            server.ask("fail participant")
            site.database.saveWindow(7, ActivitySetting.KEY)
            FleetServer.awaitTrue("a failed attempt after the expiry") {
                row().let { !it["attempted_at"].isNull && it.time("attempted_at") > it.time("expires_at") }
            }
            val first = row()
            FleetServer.awaitTrue("another one") { row().time("attempted_at") > first.time("attempted_at") }
            val later = row()
            listOf("sampled_at", "expires_at", "prune_at", "applied_revision").forEach { later[it] shouldBe first[it] }
            (later["report_sequence"].longValue() > first["report_sequence"].longValue()) shouldBe true
            later["attempted_revision"].longValue() shouldBe 2
            (later.time("observed_at") >= later.time("attempted_at")) shouldBe true

            withClue("the reading keeps the time it was taken, whatever failed since") {
                val wire = server.ownRow()
                wire["settings"][ActivitySetting.KEY] shouldBeReading "expired"
                wire.time("observed_at").toInstant() shouldBe later.time("sampled_at").toInstant()
                (later.time("attempted_at") > later.time("sampled_at")) shouldBe true
            }
            server.ask("pass participant")
            server.awaitState("normal", 2)
            server.ownSetting()["status"].textValue() shouldBe "applied"
            server.status()["serving_boot_id"].textValue() shouldBe boot
        }
    }

    @Test
    fun disagreementAfterExpiry() {
        fleet { keepsTheLastGoodReading(timers(reconcile = 1, expiry = 6, retention = 600)) }
    }

    @Test
    fun connectionsRunOut() {
        fleet { failsWithinTheBudget() }
    }

    @Test
    fun timerAndChartBounds() {
        fleet {
            val golden = fleetGolden("timing/timers.json")
            val aliases = golden["aliases"].properties().associate { it.key to it.value.asText() }
            val site = FleetInstallation.initialized.copy("timers")
            val (shipped, changed) =
                together(listOf(emptyMap(), aliases).map { { start(site, environment = it, properties = emptyMap()) } })
            site.shouldKeepTimes(shipped, golden["defaults"].map { it.longValue() })
            site.shouldKeepTimes(changed, golden["aliases"].map { it.longValue() })

            val base = golden["defaults"].properties().associate { "$TIMERS.${it.key.replace('_', '-')}" to it.value.asText() }
            val broken =
                mapOf(
                    "$TIMERS.reconcile-seconds" to "0",
                    "$TIMERS.poll-seconds" to "2147483648",
                    "$TIMERS.retention-seconds" to "-1",
                    "$TIMERS.expiry-seconds" to "29",
                )
            together(
                listOf(listOf(FleetCatalog.EDITABLE.option), SHIPPED).flatMap { build ->
                    broken.map { (key, value) -> { launch(site, build, properties = base + (key to value)).shouldRefuseToStart(key) } }
                } + { launch(site, properties = base + OVERFLOWING_PERIODS).shouldRefuseToStart("$TIMERS.expiry-seconds") },
            )

            mapOf(1 to 0, 20 to 2, 21 to 3, 36_500 to 3).forEach { (window, active) ->
                val next = site.head().revision + 1
                shipped.save(site.head(), window) shouldHaveSaved next
                shipped.awaitState("normal", next)
                withClue("a window of $window days") { shipped.active() shouldBe setOf(active) }
            }
            val head = site.head()
            listOf(0, 36_501).forEach { shipped.save(head, it) shouldBeRefused "invalid_value" }
            site.head() shouldBe head
        }
    }

    @Test
    fun sharedResetKeepsAdmission() {
        LiveAdmission(context, port).shouldSurvive { E2eClean.beforeSeeding() }
        LiveAdmission(context, port).shouldSurvive { E2eClean.beforeContext() }
    }

    /** `COMMIT` reads and hints, which only a new commit may cause. */
    private fun FleetServer.signals(): Pair<Int, Int> = reads("COMMIT") to ask("gates")["dropped_hints"].intValue()

    private fun FleetServer.count(text: String): Int = logs().split(text).size - 1

    private companion object {
        /** Any option that names no catalog leaves the packaged one, which manages the activity window. */
        val SHIPPED = listOf("shipped")
        const val TIMERS = "datapipelines.configuration"

        /** Three times this period does not fit an Int. */
        val OVERFLOWING_PERIODS = mapOf("$TIMERS.reconcile-seconds" to "1000000000", "$TIMERS.expiry-seconds" to "2147483647")

        fun activityInput(value: String?): Map<String, String> = value?.let { mapOf(CONFIGURATION_ACTIVITY_ALIAS to it) }.orEmpty()

        fun timers(
            reconcile: Int,
            expiry: Int,
            retention: Int = 86_400,
        ): Map<String, String> =
            mapOf(
                "$TIMERS.reconcile-seconds" to "$reconcile",
                "$TIMERS.expiry-seconds" to "$expiry",
                "$TIMERS.retention-seconds" to "$retention",
            )
    }
}
