package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.integration.Proposals.change
import co.datapipelines.integration.RolloutRelease.ADDITIVE
import co.datapipelines.integration.RolloutRelease.CURRENT
import co.datapipelines.integration.RolloutRelease.Companion.BATCH
import co.datapipelines.integration.RolloutRelease.Companion.WINDOW
import co.datapipelines.integration.RolloutRelease.FLOOR
import co.datapipelines.integration.RolloutRelease.NARROWED
import co.datapipelines.integration.RolloutRelease.SHIPPED
import co.datapipelines.integration.RolloutSites.windowInput
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.maps.shouldContainAll
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInfo
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * The documented vectors through the packaged commands and routes, and one server beside a release it does not know (#1367). A
 * vector here is a file or a table that an in-process suite also reads; only the caller is the packaged one.
 */
class ConfigurationRolloutPackagedIntegrationTest {
    @TempDir
    lateinit var outside: Path

    private lateinit var case: String

    @BeforeEach
    fun named(info: TestInfo) {
        case = info.testMethod.orElseThrow().name
    }

    private fun rollout(work: Rollout.() -> Unit) = Rollout(outside, case).use(work)

    @Test
    fun packagedVectors() {
        rollout {
            refusesOtherClasses()
            val stock = FleetInstallation.preModule.copy("rollout_vectors")
            val row = """{"key":"${ActivitySetting.KEY}","version":1,"policy":"BOTH","input":14,"proposed":14}"""
            previews(SHIPPED, stock, 0, """{"mode":"import","changes":[$row],"errors":[]}""")
            stock.copy("rollout_bootstrap").shouldIssueABootstrap(this)
            start(SHIPPED, stock).use { server -> server.shouldDecideAlike(stock) }
            previews(SHIPPED, stock, 0, """{"mode":"upgrade","changes":[],"errors":[]}""")
            command(SHIPPED, stock, "config-preflight", "surplus").let { (it.exitCode to it.stdout) shouldBe (2 to "") }
            importVectors()
            upgradeVectors()
            commandVectors()
            val contradictory = RolloutSites.current.copy("rollout_contradictory")
            contradictory.execute(
                "UPDATE public.system_config_state SET first_run = TRUE, generation = NULL, head_revision = NULL, initialized_at = NULL",
            )
            contradictory.shouldIssueABootstrap(this)
            command(CURRENT, contradictory, "config-preflight").shouldReport(1, "invalid_state")
        }
    }

    /** Three launches that would add or replace classes stop before a process exists. The same two commands then succeed. */
    private fun refusesOtherClasses() {
        val directory = Files.createDirectories(outside.resolve("launches"))
        val jar = SHIPPED.jar
        val main = "-Dloader.main=co.datapipelines.web.admin.DpAdminMain"
        val launcher = listOf("-cp", jar.toString(), "org.springframework.boot.loader.launch.PropertiesLauncher")
        val refused =
            listOf<() -> Any>(
                { PackagedLaunch.command(jar, directory, listOf("-Dloader.path=$directory", main) + launcher) },
                { PackagedLaunch.command(jar, directory, listOf(main) + launcher, mapOf("LOADER_PATH" to "$directory")) },
                { PackagedLaunch.command(jar, directory, listOf("-Dloader.main=co.datapipelines.Another") + launcher) },
            )
        refused.forEach { launch -> println("event=rollout.refused reason=${shouldThrow<IllegalArgumentException> { launch() }.message}") }
        PackagedLaunch.command(jar, directory, listOf(main) + launcher).last() shouldBe launcher.last()
    }

    /** The import table of the in-process suite, on a store without the module. Only the version differs: this release is the second. */
    private fun Rollout.importVectors() {
        val store = FleetInstallation.preModule.copy("rollout_import_vectors")
        val vectors =
            listOf(
                Triple(windowInput(21), "import-input", 0),
                Triple(emptyMap(), "import-default", 0),
                Triple(windowInput(MANAGED_CANARY), "import-invalid-text", 1),
                Triple(windowInput(987_654_321), "import-out-of-range", 1),
            )
        shouldAnswer(vectors.map { (input, golden, exit) -> RolloutVector(CURRENT, store, input, golden, exit) }) { report ->
            report.replace("\"version\":2", "\"version\":1")
        }
    }

    private fun Rollout.upgradeVectors() {
        val older = RolloutSites.older
        val saved = RolloutSites.promoted
        val vectors =
            listOf(
                RolloutVector(CURRENT, older, windowInput(21), "upgrade-promoted", 0),
                RolloutVector(CURRENT, older, windowInput(MANAGED_CANARY), "upgrade-promoted-invalid-input", 0),
                RolloutVector(CURRENT, saved, emptyMap(), "upgrade-matching", 0),
                RolloutVector(NARROWED, saved, emptyMap(), "upgrade-retained-refused", 1),
            )
        shouldAnswer(vectors) { report -> report.replace("\"version\":3", "\"version\":2") }
        val refused = saved.copy("rollout_narrowed")
        refused.commandInstallation().changesNothing { launch(NARROWED, refused).shouldRefuseToStart("(invalid_value)") }
    }

    /** Runs every vector and compares the rows of the rehearsal setting with its golden report. */
    private fun Rollout.shouldAnswer(
        vectors: List<RolloutVector>,
        known: (String) -> String,
    ) {
        val before = vectors.map { it.site }.distinct().associateWith { metadataFingerprint(it.database) }
        val runs = vectors.map { { command(it.release, it.site, "config-preflight", environment = it.input) } }
        for ((vector, result) in vectors.zip(Fleet.together(runs, width = 3))) {
            withClue("${vector.golden}: ${result.stderr}") {
                result.exitCode shouldBe vector.exit
                val report = parsedJson(known(result.stdout))
                val expected = fleetGolden("preflight/${vector.golden}.json")
                report["mode"] shouldBe expected["mode"]
                report["changes"].filter { it["key"].textValue() == WINDOW } shouldBe expected["changes"].toList()
                report["errors"] shouldBe expected["errors"]
                for (canary in PREFLIGHT_CANARIES) (result.stdout + result.stderr) shouldNotContain canary
            }
        }
        for ((site, fingerprint) in before) metadataFingerprint(site.database) shouldBe fingerprint
    }

    private fun Rollout.previews(
        release: RolloutRelease,
        site: FleetInstallation,
        exit: Int,
        report: String,
    ) {
        val before = metadataFingerprint(site.database)
        val result = command(release, site, "config-preflight")
        withClue(result.stderr) { (result.exitCode to result.stdout) shouldBe (exit to "$report\n") }
        metadataFingerprint(site.database) shouldBe before
    }

    private fun DpAdminCli.Result.shouldReport(
        exit: Int,
        reason: String,
    ) = withClue("$stdout $stderr") {
        exitCode shouldBe exit
        (stdout + stderr) shouldContain reason
    }

    /** Both actions on stdin, the refusals of each kind and the data a success prints. */
    private fun Rollout.commandVectors() {
        val site = RolloutSites.promoted.copy("rollout_commands")
        val base = site.head()

        fun reset(
            proposal: String,
            head: co.datapipelines.application.configuration.ConfigurationHead = site.head(),
        ) = command(CURRENT, site, "config-reset", *commandFlags(head, UUID.randomUUID()), stdin = proposal)
        val exported = command(CURRENT, site, "config-export").payload()
        exported["values"][WINDOW].intValue() shouldBe 7
        reset(Proposals.of(change(9))).payload().shouldMatchExample("commands/receipt.json")
        site.heldValue(WINDOW).first.intValue() shouldBe 9
        reset(Proposals.RESET).payload()["changed_keys"].map { it.textValue() } shouldBe listOf(WINDOW)
        site.heldValue(WINDOW).first.intValue() shouldBe 14
        site.commandInstallation().changesNothing {
            val refused = reset(Proposals.of(change("\"$MANAGED_CANARY\"")))
            refused.shouldRefuse("invalid_value")
            refused.stderr shouldNotContain MANAGED_CANARY
            reset(Proposals.of(change(9)), base).shouldRefuse("stale")
            command(CURRENT, site, "config-reset", "surplus").let { (it.exitCode to it.stdout) shouldBe (2 to "") }
            command(CURRENT, site, "config-export", "surplus").let { (it.exitCode to it.stdout) shouldBe (2 to "") }
        }
    }

    /** Preview and save judge the precondition of one proposal in the same way. */
    private fun FleetServer.shouldDecideAlike(site: FleetInstallation) {
        val api = ConfigurationApiClient(this)
        val head = site.head()
        val stale = tag(head.copy(generation = UUID.randomUUID()))
        val malformed = listOf(listOf("\"not-a-tag\""), listOf("W/" + tag(head)), listOf("*"), listOf(tag(head), stale))
        val tags = listOf(listOf(stale), emptyList()) + malformed
        site.unchangedBy {
            for (sent in tags) {
                val answers = listOf(api.preview(window(7), sent), api.save(window(7), sent)).map { it.statusCode() to it.answerCode }
                withClue("If-Match $sent: $answers") {
                    answers.first() shouldBe answers.last()
                    (answers.first().first in 400..499) shouldBe true
                }
            }
        }
        api.preview(window(7), listOf(tag(head))).shouldMatchResource("commands/preview.json")
        api.save(window(7), listOf(tag(head))).shouldMatchResource("commands/receipt.json")
        val examples = mapOf("values" to "values", "history" to "history", "history/2" to "history-detail")
        for ((route, example) in examples) {
            api.get(route).shouldMatchResource("commands/$example.json")
        }
        api.get("status").shouldMatchResource("status/instances.json")
        api.get("catalog").shouldDescribeAsDocumented()
        shouldChart(7)
    }

    /** The example documents one editable and one other setting. Each of the installed settings has the fields of its own kind. */
    private fun ConfigurationAnswer.shouldDescribeAsDocumented() {
        statusCode() shouldBe 200
        val sparse = setOf("unit", "dependencies", "risk")
        val documented =
            fleetGolden("commands/catalog.json")["descriptors"].associate {
                it["ui_editable"] to
                    it.fieldNames().asSequence().toSet() - sparse
            }
        val installed = answerJson["data"]["descriptors"]
        for (setting in installed) {
            withClue(setting["key"]) {
                setting.fieldNames().asSequence().toSet() - sparse shouldBe documented[setting["ui_editable"]]
            }
        }
        installed.filter { it["ui_editable"].booleanValue() }.map { it["key"].textValue() } shouldBe listOf(ActivitySetting.KEY)
    }

    private fun FleetInstallation.shouldIssueABootstrap(rollout: Rollout) {
        val issued = rollout.command(SHIPPED, this, "mfa-bootstrap", "--member", FleetControls.ADMIN.toString())
        issued.exitCode shouldBe 0
        E2eMfa.assertRedactedMatches(issued.stdout, Regex("[^\\s]+\n"), "bootstrap stdout")
    }

    @Test
    fun compatibleAndFenced() {
        rollout {
            val site = RolloutSites.current.copy("rollout_compatible")
            val peer = start(CURRENT, site, FleetWork.SCHEDULING + Rollout.timers(reconcile = 2, expiry = 60))
            val key = ConfigurationHelpMcp.mint(peer)
            val client = ConfigurationHelpMcp(peer.origin, key)
            val work = FleetWork(peer, site).also { it.prepare() }
            work.awaitRun(work.request(FleetWork.FAST), "succeeded")
            val added = start(ADDITIVE, site)
            peer.awaitApplied(site.head())
            peer.shouldLiveBeside(site, client)
            start(CURRENT, site).use { late ->
                late.shouldLiveBeside(site, ConfigurationHelpMcp(late.origin, key))
            }
            refusesCommands(site)
            added.close()

            val raised = start(FLOOR, site)
            peer.awaitFenced(client)
            val reported = site.report(peer.formerBoot())
            launch(CURRENT, site).shouldRefuseToStart("(reader_floor_incompatible)")
            val run = work.request(FleetWork.FAST, raised)
            FleetServer.awaitTrue("a due run that the fenced scheduler leaves alone") { work.overdue(run) }
            work.storedState(run) shouldBe "queued"
            work.admissionOf(run) shouldContainAll mapOf("execution_id" to null, "claimed_at" to null)
            site.report(peer.formerBoot())?.get("report_sequence") shouldBe reported?.get("report_sequence")
            raised.close()
            peer.close()
            otherGeneration()
        }
    }

    /** The key this release does not know reads as unknown. Everything it knows works, and it writes nothing. */
    private fun FleetServer.shouldLiveBeside(
        site: FleetInstallation,
        client: ConfigurationHelpMcp,
    ) {
        ready() shouldBe 200
        shouldUse(WINDOW, 14)
        settingReading(BATCH).let { (it["reason_code"].textValue() to it["actual"].isNull) shouldBe ("unsupported_key" to true) }
        shouldTeachBeyondItsLayout(CURRENT, ADDITIVE, BATCH, client)
        val api = ConfigurationApiClient(this)
        site.unchangedBy {
            val current = listOf(tag(site.head()))
            for (answer in listOf(api.preview(window(7, WINDOW), current), api.save(window(7, WINDOW), current))) {
                answer.shouldRejectConfiguration(409, "configuration.incompatible")
                answer.shouldHideReceipt()
            }
        }
    }

    private fun Rollout.refusesCommands(site: FleetInstallation) {
        val exports = Fleet.together(listOf(CURRENT, ADDITIVE).map { release -> { command(release, site, "config-export").payload() } })
        exports.first() shouldBe exports.last()
        exports.first()["values"][BATCH].intValue() shouldBe 40
        site.commandInstallation().changesNothing {
            command(CURRENT, site, "config-reset", *commandFlags(site.head(), UUID.randomUUID()), stdin = Proposals.of(change(7)))
                .shouldRefuse("incompatible")
            command(CURRENT, site, *rotationArgs(site.head(), UUID.randomUUID())).shouldRefuse("incompatible")
        }
    }

    /** The same revision number under another generation ends a server just as well. */
    private fun Rollout.otherGeneration() {
        val site = RolloutSites.current.copy("rollout_generation")
        val peer = start(CURRENT, site, Rollout.timers(reconcile = 2, expiry = 60))
        val client = ConfigurationHelpMcp(peer.origin, ConfigurationHelpMcp.mint(peer))
        val head = site.head()
        FleetDamage.OTHER_GENERATION_AT_EQUAL_REVISION.inflict(site)
        site.head().revision shouldBe head.revision
        peer.awaitFenced(client)
    }
}

/** One preview by [release] of [site] with a deployment [input], and the documented report it must equal. */
internal class RolloutVector(
    val release: RolloutRelease,
    val site: FleetInstallation,
    val input: Map<String, String>,
    val golden: String,
    val exit: Int,
)
