package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.BASE
import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.integration.Proposals.change
import co.datapipelines.integration.RolloutRelease.ADDITIVE
import co.datapipelines.integration.RolloutRelease.Companion.BATCH
import co.datapipelines.integration.RolloutRelease.Companion.WINDOW
import co.datapipelines.integration.RolloutRelease.DISABLED
import co.datapipelines.integration.RolloutRelease.RESUMED
import co.datapipelines.integration.RolloutRelease.SHIPPED
import co.datapipelines.integration.RolloutRelease.SUSPENDED
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.UUID

/**
 * The stored configuration under the shipped release and the chain that suspends a setting (#1367): the first import, a refresh
 * that fails, a damaged head, a restore beneath running servers, the end of a server and the reach of the host commands.
 */
class ConfigurationRolloutStateIntegrationTest {
    @TempDir
    lateinit var outside: Path

    private lateinit var case: String

    @BeforeEach
    fun named(info: TestInfo) {
        case = info.testMethod.orElseThrow().name
    }

    private fun rollout(work: Rollout.() -> Unit) = Rollout(outside, case).use(work)

    private fun input(value: Any?) = value?.let { mapOf(CONFIGURATION_ACTIVITY_ALIAS to "$it") }.orEmpty()

    private fun business(enabled: Boolean) = mapOf("datapipelines.business.enabled" to "$enabled")

    @Test
    fun shippedImport() {
        rollout {
            val supplied = parsedJson("""{"value":21,"input_kind":"environment","alias":"$CONFIGURATION_ACTIVITY_ALIAS"}""")
            val packaged = parsedJson("""{"value":14,"input_kind":"file","alias":null}""")
            val stores =
                listOf(
                    Triple("stock_supplied", false, 21),
                    Triple("fresh_supplied", true, 21),
                    Triple("stock_packaged", true, 14),
                    Triple("fresh_packaged", false, 14),
                ).map { (name, business, days) ->
                    val source = if (name.startsWith("stock")) FleetInstallation.preModule else FleetInstallation.pristine
                    Triple(source.copy("rollout_$name"), business, days)
                }
            val starts =
                stores.map { (site, business, days) ->
                    {
                        start(SHIPPED, site, business(business), input(days.takeIf { it == 21 })).use { server ->
                            server.shouldChart(days)
                            site.shouldHold(ActivitySetting.KEY, days, if (days == 21) supplied else packaged)
                            (site.head().revision to site.auditedEvents("import")) shouldBe (1L to 1)
                            if (days == 14 && business) server.savesTarget(site, 7, ActivitySetting.KEY)
                        }
                    }
                }
            Fleet.together(starts, width = 3)

            val saved = stores.single { (_, business, days) -> business && days == 14 }.first
            val kept = saved.commandInstallation().durable()
            val inputs = listOf(21, null, FLEET_CANARY)
            val restarts =
                inputs.map { value ->
                    {
                        start(SHIPPED, saved, environment = input(value)).use { server ->
                            server.shouldChart(7)
                            server.logs() shouldNotContain FLEET_CANARY
                        }
                    }
                }
            Fleet.together(restarts, width = 3)
            saved.shouldHold(ActivitySetting.KEY, 7, packaged)
            saved.commandInstallation().durable() shouldBe kept
            saved.reports().values.forEach { "$it" shouldNotContain FLEET_CANARY }
            refusedStarts(saved)
        }
    }

    private fun Rollout.refusedStarts(saved: FleetInstallation) {
        val malformed = FleetInstallation.pristine.copy("rollout_malformed")
        val bootstrap = mapOf("spring.datasource.password" to REFUSED_LOGIN)
        val refusals: List<() -> Unit> =
            listOf(
                { launch(SHIPPED, malformed, environment = input(FLEET_CANARY)).shouldRefuse("(input_unavailable)", FLEET_CANARY) },
                { launch(SHIPPED, saved, bootstrap).shouldRefuse("password authentication failed", REFUSED_LOGIN) },
            )
        Fleet.together(refusals)
        malformed.database.head() shouldBe null
        malformed.database.revisions() shouldBe 0
        malformed.database.configurationDocuments().shouldBeEmpty()
    }

    private fun FleetServer.shouldRefuse(
        reason: String,
        canary: String,
    ) {
        shouldRefuseToStart(reason)
        logs() shouldNotContain canary
    }

    @Test
    fun importAcrossCommit() {
        rollout {
            for ((edge, days) in listOf(CommitEdge.BEFORE to 9, CommitEdge.AFTER to 21)) {
                val site = FleetInstallation.pristine.copy("rollout_import_$edge".lowercase())
                val winner = { url: String ->
                    DoomedChild.of(launch(SHIPPED, site, mapOf("spring.datasource.url" to url), input(21)))
                }
                val other =
                    site.endAtCommit(edge, winner, { launch(SHIPPED, site, environment = input(9)) }, waits = true) {
                        if (edge == CommitEdge.BEFORE) {
                            site.database.head() shouldBe null
                            site.database.configurationDocuments().shouldBeEmpty()
                        } else {
                            site.head().revision shouldBe 1
                            site.heldValue(ActivitySetting.KEY).first.intValue() shouldBe 21
                            site.auditedEvents("import") shouldBe 1
                        }
                    }
                other.awaitServing(SHIPPED).shouldChart(days)
                (site.database.revisions() to site.auditedEvents("import")) shouldBe (1 to 1)
                site.heldValue(ActivitySetting.KEY).second["value"].intValue() shouldBe days
                other.close()
            }
        }
    }

    @Test
    fun degradedAndResumed() {
        rollout {
            val site = RolloutSites.shipped.copy("rollout_degraded")
            val server = start(SHIPPED, site, Rollout.timers(reconcile = 1, expiry = 60))
            val api = ConfigurationApiClient(server)
            val boot = server.bootId()
            val help = ConfigurationHelpRoute("/docs/configuration")
            val manual = help.verify(server.origin)
            val prior = server.page(FleetFamily.PIPELINES)
            val held =
                site.whileChartWaits({ server.beginPage(FleetFamily.PIPELINES) }) {
                    // The server can read no revision. The one column lets it still ask whether there are any, as a failure row does.
                    site.execute("REVOKE SELECT ON public.system_config_revisions FROM ${MetadataLogins.RUNTIME}")
                    site.execute("GRANT SELECT (revision) ON public.system_config_revisions TO ${MetadataLogins.RUNTIME}")
                    FleetServer.awaitTrue("a refresh that failed") { server.ready() == 503 }
                }
            held.join() shouldBe prior
            server.health()["status"].textValue() shouldBe "UP"
            server.overviewIsRefused()
            help.verify(server.origin) shouldBe manual
            for (action in listOf("preview", "save")) shouldBeUnavailable(site, api, action)
            site.failingAuditInserts {
                val before = site.configurationLedger()
                val faults = server.commandStorageFailures()
                api.save(window(8), listOf(tag(site.head()))).shouldRejectConfiguration(503, "configuration.unavailable")
                site.configurationLedger() shouldBe before
                (server.commandStorageFailures() > faults) shouldBe true
            }
            site.execute("GRANT SELECT ON public.system_config_revisions TO ${MetadataLogins.RUNTIME}")
            FleetServer.awaitTrue("the refresh after the fault") { server.ready() == 200 }
            server.bootId() shouldBe boot
            server.shouldChart(14)
            server.savesTarget(site, 7, ActivitySetting.KEY)
            server.shouldChart(7)
            server.close()
            suspendedAndResumed()
        }
    }

    private fun shouldBeUnavailable(
        site: FleetInstallation,
        api: ConfigurationApiClient,
        action: String,
    ) {
        val correlation = UUID.randomUUID()
        val before = site.configurationLedger()
        val started = site.now()
        val tags = listOf(tag(site.head()))
        val answer =
            if (action == "save") {
                api.save(window(8), tags, correlation = correlation)
            } else {
                api.preview(window(8), tags, correlation = correlation)
            }
        answer.shouldRejectConfiguration(503, "configuration.unavailable")
        answer.shouldHideReceipt()
        site.assertFailureRow(correlation, started, site.now(), action, "unavailable")
        site.configurationLedger() shouldBe before.copy(failures = before.failures + 1)
    }

    /** The database keeps the approved value while nobody may edit it and while nothing uses it, and the resumed consumer starts on it. */
    private fun Rollout.suspendedAndResumed() {
        val site = RolloutSites.additive.copy("rollout_suspended")
        start(ADDITIVE, site).use { it.savesTarget(site, 60, BATCH) }
        start(SUSPENDED, site).use { server ->
            server.shouldUse(BATCH, 60)
            val api = ConfigurationApiClient(server)
            val descriptor = api.get("catalog").answerJson["data"]["descriptors"].single { it["key"].textValue() == BATCH }
            descriptor["ui_editable"].booleanValue() shouldBe false
            site.unchangedBy {
                val current = listOf(tag(site.head()))
                for (answer in listOf(api.preview(window(70, BATCH), current), api.save(window(70, BATCH), current))) {
                    answer.shouldRejectConfiguration(403, "configuration.read_only")
                    answer.shouldHideReceipt()
                }
            }
            server.savesTarget(site, 11, WINDOW)
        }
        start(DISABLED, site).use { server ->
            server.settingReading(BATCH).let { (it["reason_code"].textValue() to it["actual"].isNull) shouldBe ("inactive" to true) }
            server.shouldUse(WINDOW, 11)
            site.heldValue(BATCH).first.intValue() shouldBe 60
        }
        start(RESUMED, site).use { server ->
            server.shouldUse(BATCH, 60)
            server.savesTarget(site, 70, BATCH)
            server.shouldUse(BATCH, 70)
        }
    }

    @Test
    fun repairHead() {
        rollout {
            val broken = RolloutSites.additive.copy("rollout_broken")
            val store = broken.commandInstallation()
            store.damage("values_json", "jsonb_set(values_json - '$BATCH', '{$WINDOW}', '\"mistyped\"')")
            val base = broken.head()
            val valid = mapOf("TEST_WINDOW_DAYS" to "21", "TEST_BATCH_SIZE" to "80")
            val beforeBoot = broken.unrelatedData()

            fun repair(
                site: FleetInstallation,
                vararg changes: String,
            ) = command(ADDITIVE, site, "config-reset", *commandFlags(base, UUID.randomUUID()), stdin = Proposals.of(*changes))
            store.changesNothing {
                launch(ADDITIVE, broken, environment = valid).shouldRefuseToStart("(missing_managed_value)")
            }
            val others = broken.unrelatedData()
            others.withoutReconciliation() shouldBe beforeBoot.withoutReconciliation()
            store.changesNothing {
                command(ADDITIVE, broken, "config-export").shouldRefuse("missing_managed_value")
                repair(broken, change(9)).shouldRefuse("missing_managed_value")
            }
            store.accepts { repair(broken, change(9), """{"key":"$BATCH","action":"reset"}""").payload() }
            broken.auditedEvents("repair") shouldBe 1
            broken.unrelatedData() shouldBe others
            val again = broken.copy("rollout_repaired_business")
            val boots =
                listOf(broken to false, again to true).map { (site, business) ->
                    {
                        start(ADDITIVE, site, business(business), valid).use {
                            it.shouldUse(WINDOW, 9)
                            it.shouldUse(BATCH, 40)
                        }
                    }
                }
            Fleet.together(boots)
            shouldIsolate()
        }
    }

    /** Damage beyond the targets has no repair command: the store stays as it is for a restore. */
    private fun Rollout.shouldIsolate() {
        val damages =
            mapOf<String, CommandInstallation.() -> Unit>(
                "invalid_state" to { damage("origins_json", "origins_json - '$BATCH'") },
                "version_gap" to { migrator.update("DELETE FROM public.system_config_settings WHERE key = '$WINDOW' AND version = 1") },
            )
        for ((reason, damage) in damages) {
            val site = RolloutSites.additive.copy("rollout_isolated_$reason")
            val store = site.commandInstallation().apply(damage)
            store.changesNothing {
                command(ADDITIVE, site, "config-reset", *commandFlags(site.head(), UUID.randomUUID()), stdin = Proposals.of(change(9)))
                    .shouldRefuse(reason)
            }
        }
    }

    @Test
    fun restoreBeneathSurvivors() {
        rollout {
            val site = RolloutSites.shipped.copy("rollout_restore")
            val early = start(SHIPPED, site, Rollout.withoutHints() + Rollout.timers(reconcile = 2, expiry = 60))
            val late = start(SHIPPED, site)
            val key = ConfigurationHelpMcp.mint(early)
            val clients = listOf(early, late).map { ConfigurationHelpMcp(it.origin, key) }
            late.savesTarget(site, 7, ActivitySetting.KEY)
            early.awaitApplied(site.head())
            val before = site.head()
            val former = setOf(early.bootId(), late.bootId())
            // The same database again, as it was before anything was imported.
            FleetInstallation.pristine.copy("rollout_restore")
            early.awaitFenced(clients.first())
            site.database.head() shouldBe null
            late.ready() shouldBe 200

            val fresh = start(SHIPPED, site, environment = input(21))
            fresh.shouldChart(21)
            val after = site.head()
            (after.generation == before.generation) shouldBe false
            // Nothing has told the late server yet. It hears of the new history first at the revision number it already has.
            late.ready() shouldBe 200
            fresh.savesTarget(site, 9, ActivitySetting.KEY)
            site.head() shouldBe after.copy(revision = before.revision)
            late.awaitFenced(clients.last())
            site.unchangedBy {
                ConfigurationApiClient(fresh).save(window(8), listOf(tag(before))).shouldRejectConfiguration(412, "configuration.stale")
                for (survivor in listOf(early, late)) {
                    ConfigurationApiClient(survivor)
                        .save(window(8), listOf(tag(site.head())))
                        .shouldBeTheLatch(BASE)
                }
            }
            site.reports().keys shouldBe setOf(fresh.bootId())
            site
                .reports()
                .keys
                .intersect(former)
                .shouldBeEmpty()
            listOf(early, late, fresh).forEach { it.close() }
            start(SHIPPED, site).use { it.shouldChart(9) }
            site.head() shouldBe after.copy(revision = before.revision)
        }
    }

    @Test
    fun expiryAndRetirement() {
        rollout {
            val site = RolloutSites.shipped.copy("rollout_expiry")
            val short = Rollout.timers(reconcile = 1, expiry = 6) + ("datapipelines.configuration.retention-seconds" to "8")
            val reader = start(SHIPPED, site)
            val (first, second) = Fleet.together(List(2) { { start(SHIPPED, site, short) } })
            val clean = first.bootId()
            reader.settingStatusOf(clean) shouldBe "applied"
            site.shouldRetireOnce(first, clean)
            reader.settingStatusOf(clean) shouldBe null

            val crashed = second.bootId()
            second.kill()
            reader.shouldForget(site, crashed)
            val third = start(SHIPPED, site, short)
            val boots = mutableSetOf(third.bootId())
            site.pruneWhileReporting(boots.single())
            FleetServer.awaitTrue("a new registration") { third.ready() == 200 && boots.add(third.bootId()) }
            withClue("a row that was pruned stays away") {
                site.report(boots.first()) shouldBe null
                FleetServer.awaitTrue("the cleanup of the crashed row") { site.report(crashed) == null }
            }
            reader.settingStatusOf(boots.last()) shouldBe "applied"
            site.shouldKeepItsHistory()
        }
    }

    @Test
    fun hostOnly() {
        rollout {
            val host = RolloutSites.shipped.copy("rollout_host")
            val base = host.head()
            command(SHIPPED, host, "config-preflight").exitCode shouldBe 0
            command(SHIPPED, host, "config-export").payload()["values"][ActivitySetting.KEY].intValue() shouldBe 14
            val seven = Proposals.of(change(7, ActivitySetting.KEY))
            command(SHIPPED, host, "config-reset", *commandFlags(base, UUID.randomUUID()), stdin = seven).payload()
            command(SHIPPED, host, *rotationArgs(host.head(), UUID.randomUUID())).payload()
            host.shouldHold(ActivitySetting.KEY, 7, parsedJson("""{"value":14,"input_kind":"file","alias":null}"""))
            for (enabled in listOf(false, true)) {
                val site = RolloutSites.shipped.copy("rollout_reach_$enabled")
                start(SHIPPED, site, business(enabled)).use { server ->
                    site.holdsBusinessSchema() shouldBe enabled
                    site.unchangedBy { server.shouldReachNoHostCommand() }
                    server.savesTarget(site, 7, ActivitySetting.KEY)
                    server.shouldChart(7)
                }
            }
        }
    }

    private companion object {
        const val REFUSED_LOGIN = "canary-refused-login-1367"
    }
}
