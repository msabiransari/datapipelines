package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationChangeNotifier
import co.datapipelines.application.configuration.ConfigurationEdit
import co.datapipelines.application.configuration.ConfigurationEngine
import co.datapipelines.application.configuration.ConfigurationOutcome
import co.datapipelines.application.configuration.ConfigurationReason
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.UnsupportedConfigurationKey
import co.datapipelines.integration.ShippedSettings.Companion.definitionOnly
import co.datapipelines.integration.ShippedSettings.Companion.history
import co.datapipelines.integration.ShippedSettings.Companion.narrowed
import co.datapipelines.integration.ShippedSettings.Companion.note
import co.datapipelines.integration.ShippedSettings.Companion.seededNote
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.IntNode
import com.fasterxml.jackson.databind.node.NullNode
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Release upgrades over the real store, the restricted runtime login and the production startup wiring. */
@ExtendWith(OutputCaptureExtension::class)
class ConfigurationUpgradeIntegrationTest {
    @Test
    fun canonicalOverlap() {
        val shipped = ShippedSettings.firstWriter.first(1)
        val installation = UpgradeInstallation.create("overlap")
        installation.open(shipped).use { running ->
            val frozen = UpgradeInstallation.JSON.readTree(ShippedSettings.text("first-writer-rows.json"))[0]
            installation.json("system_config_settings", "release_json", "version = 1") shouldBe frozen["release_json"]
            installation.json("system_config_settings", "descriptor_json", "version = 1") shouldBe frozen["descriptor_json"]
            installation.database.migrator.update(
                "UPDATE public.system_config_settings " +
                    "SET release_json = ?::jsonb, descriptor_json = ?::jsonb, exact_numbers_json = ?::jsonb",
                frozen["release_json"].toString(),
                frozen["descriptor_json"].toString(),
                frozen["exact_numbers_json"].toString(),
            ) shouldBe 1

            val stored = installation.stored()
            val served = StartedConfiguration(running).snapshot
            val reformatted =
                shipped
                    .edit(0, "    label: Test window\n", "")
                    .edit(0, "    type: integer\n", "    # The label moved here.\n    type:   \"integer\"\n    label: 'Test window'\n")
                    .edit(0, "{min: 1, max: 36500}", "{max: 36500, min: 1}")
            for (build in listOf(shipped, reformatted)) installation.start(build) { it.shouldServe(1, 14) }
            installation.stored() shouldBe stored
            installation.signals.heads.size shouldBe 0

            refusal { installation.open(shipped.edit(0, "edted", "edited")) } shouldContain
                "(altered_entry). Refused at setting $UPGRADE_TEST_KEY "
            installation.stored() shouldBe stored
            installation.signals.heads.size shouldBe 0
            StartedConfiguration(running).snapshot shouldBe served
        }
    }

    @Test
    fun canonicalOverlapRefusesAnAuthoredDefault() {
        val shipped = ShippedSettings.firstWriter
        val installation = UpgradeInstallation.create("overlap_default")
        installation.open(shipped).use { running ->
            val served = StartedConfiguration(running).snapshot
            installation.json("system_config_settings", "release_json", "key = '$UPGRADE_NOTE_KEY'").has("dependencies") shouldBe false
            val stored = installation.stored()
            installation.start(shipped) { it.shouldServe(1, 14) }
            val authored = shipped.edit(1, "    scope: installation\n", "    dependencies: []\n    scope: installation\n")
            refusal { installation.open(authored) } shouldContain "(altered_entry). Refused at setting $UPGRADE_NOTE_KEY "
            installation.stored() shouldBe stored
            installation.signals.heads.size shouldBe 0
            StartedConfiguration(running).snapshot shouldBe served
        }
    }

    @Test
    fun s1PolicyWalk() {
        val installation = UpgradeInstallation.create("walk")
        installation.start(history(1)) {
            it.shouldServe(1, 14)
            it.definition.help.description shouldBe "Counts drafts edted within this many days."
        }
        installation.database.saveWindow(7, UPGRADE_TEST_KEY)
        val corrected = "Counts drafts edited within this many days."
        var before = installation.counts()
        val definitions =
            listOf(2 to 7, 3 to 10, 4 to 12).map { (version, value) ->
                installation.start(history(version)) {
                    it.shouldServe(version, value)
                    it.definition.help.description shouldBe corrected
                    installation.signals.heads.last() shouldBe it.snapshot.target.id
                    installation.database.head() shouldBe it.snapshot.target.id
                    before = before.plus(1, 1, 1, 1)
                    installation.counts() shouldBe before
                    it.definition
                }
            }
        definitions[1] shouldBe definitions[0]
        definitions.map { it.shape.default.toString() }.distinct().size shouldBe 2
        installation.json("system_config_settings", "descriptor_json -> 'default'", "version = 3")["value"].intValue() shouldBe 14
        installation.json("system_config_settings", "descriptor_json -> 'default'", "version = 4")["value"].intValue() shouldBe 21

        installation.database.saveWindow(9, UPGRADE_TEST_KEY)
        val saved = installation.counts()
        val stored = installation.stored()
        installation.start(history(4)) { it.shouldServe(4, 9) }
        installation.counts() shouldBe saved
        installation.stored() shouldBe stored
    }

    @Test
    fun skippedStepsAndRestore() {
        val both = shouldJump("window", ShippedSettings.window, "window-history-canonical.json", WINDOW_CHANGES, 12)
        val copy = both.copy("restored")
        val stored = copy.stored()
        stored shouldBe both.stored()
        copy.start(ShippedSettings.window) { it.shouldServe(4, 12) }
        copy.stored() shouldBe stored
        copy.signals.heads.size shouldBe 0
        shouldJump("value_first", ShippedSettings.valueFirst, "value-first-history-canonical.json", VALUE_FIRST_CHANGES, 10)
    }

    /** Installs every step of [shipped] over a saved 7 at once and one at a time, and compares what each leaves. */
    private fun shouldJump(
        name: String,
        shipped: ShippedSettings,
        canonical: String,
        changes: String,
        value: Int,
    ): UpgradeInstallation {
        val steps = shipped.text.split("  - key:").size - 1
        val direct = UpgradeInstallation.create("direct_$name")
        direct.start(shipped.first(1)) {}
        direct.database.saveWindow(7, UPGRADE_TEST_KEY)
        val sequential = direct.copy("sequential_$name")
        val before = direct.counts()
        val jumped =
            direct.start(shipped) {
                it.shouldServe(steps, value)
                it.served()
            }
        direct.counts() shouldBe before.plus(steps - 1, 1, 1, 1)
        for (count in 2..steps) sequential.start(shipped.first(count)) { it.version shouldBe count }
        sequential.counts() shouldBe before.plus(steps - 1, steps - 1, steps - 1, steps - 1)
        sequential.start(shipped) { it.served() } shouldBe jumped

        val head = requireNotNull(direct.database.head())
        val audit = direct.json("system_config_audit", "row_to_json(system_config_audit)", "action = 'upgrade'")
        audit["changes_json"] shouldBe UpgradeInstallation.JSON.readTree(changes.replace("IDENTITY", identity(canonical)))
        listOf("actor", "action", "outcome", "generation", "revision").map { audit[it].asText() } shouldBe
            listOf("system:upgrade", "upgrade", "success", head.generation.toString(), "3")
        (audit["correlation_id"].asText() == head.generation.toString()) shouldBe false
        val revision = direct.json("system_config_revisions", "row_to_json(system_config_revisions)", "revision = 3")
        listOf("actor", "action", "parent_generation", "parent_revision").map { revision[it].asText() } shouldBe
            listOf("system:upgrade", "upgrade", head.generation.toString(), "2")
        return direct
    }

    private fun StartedConfiguration.served(): List<Any?> = listOf(definition, version, snapshot.target.values, baseline(), firstRead.value)

    /** Hashes the committed canonical array, so the expectation owes nothing to product code. */
    private fun identity(file: String): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(ShippedSettings.text(file).removeSuffix("\n").encodeToByteArray())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun freshAndPromoted() {
        for (steps in listOf(4, 3)) {
            val fresh = UpgradeInstallation.create("fresh_$steps")
            fresh.start(history(steps), preflightInput("21")) {
                it.shouldServe(steps, 21, listOf(21, "unknown", null, false))
                it.snapshot.target.id.revision shouldBe 1
            }
            fresh.counts() shouldBe ConfigurationCounts(steps, 1, 1, 0)
            fresh.database.imports() shouldBe 1
        }

        val external = UpgradeInstallation.create("external")
        external.start(ShippedSettings.promoted.first(1).external(), preflightInput("21")) { it.firstRead.value shouldBe null }
        val input = preflightInput("21")
        external.start(ShippedSettings.promoted, input) { it.shouldServe(2, 14, listOf(14, "release_seed", null, false)) }
        (input.supplies.get() to input.calls.get()) shouldBe (0 to 0)
        external.counts() shouldBe ConfigurationCounts(2, 2, 2, 1)
        external.json("system_config_audit", "changes_json", "action = 'upgrade'").map { it["before"] to it["after"] } shouldBe
            listOf(json("""{"version":1}""") to json("""{"version":2,"value":14}"""))
    }

    @Test
    fun refusedCandidates() {
        val installation = UpgradeInstallation.create("refused")
        installation.open(history(2)).use { running ->
            installation.database.saveWindow(7, UPGRADE_TEST_KEY)
            val served = StartedConfiguration(running).snapshot
            val stored = installation.stored()
            val shipped = history(2)
            val narrowed = narrowed(3)
            val refusals =
                mapOf(
                    shipped.plus(narrowed) to "(invalid_value). Refused at setting $UPGRADE_TEST_KEY version 3.",
                    shipped.plus(value(4, 9)) to "VERSION_SEQUENCE $UPGRADE_TEST_KEY",
                    history(1).plus(note()) to "(mixed_history)",
                    shipped.edit(1, "Test window", "Test windows") to "(altered_entry). Refused at setting $UPGRADE_TEST_KEY version 2.",
                    shipped.plus(note()) to "(missing_managed_value). Refused at setting $UPGRADE_NOTE_KEY version 1.",
                )
            for ((build, reason) in refusals) {
                refusal { installation.open(build) } shouldContain reason
                installation.stored() shouldBe stored
                installation.signals.heads.size shouldBe 0
            }
            StartedConfiguration(running).snapshot shouldBe served
        }

        val external = UpgradeInstallation.create("refused_external")
        val outside = ShippedSettings.promoted.first(1).external()
        external.start(outside) {}
        val stored = external.stored()
        refusal { external.open(outside.plus(value(2, 9))) } shouldContain "INVALID_POLICY $UPGRADE_TEST_KEY"
        external.stored() shouldBe stored

        val gap = installation.copy("refused_gap")
        gap.database.migrator.update("DELETE FROM public.system_config_settings WHERE version = 1") shouldBe 1
        val broken = gap.stored()
        refusal { gap.open(history(3)) } shouldContain "(version_gap). Refused at setting $UPGRADE_TEST_KEY."
        gap.stored() shouldBe broken
    }

    /** Each build starts over its own installation, whose saved head holds a value its installed definition refuses. */
    @TestFactory
    fun anInvalidSavedValueStopsEveryRelease(): List<DynamicTest> =
        listOf(
            "equal" to ShippedSettings.valueFirst.first(1),
            "replaced" to ShippedSettings.valueFirst.first(2),
            "widened" to history(1).plus(definitionOnly(2).replacingOnce("{min: 1, max: 36500}", "{min: 1, max: 999999999}")),
            "skipped" to ShippedSettings.valueFirst,
            "seeded" to ShippedSettings.valueFirst.first(2).plus(seededNote()),
        ).map { (name, build) ->
            dynamicTest(name) {
                val installation = UpgradeInstallation.create("invalid_head_$name")
                installation.open(ShippedSettings.valueFirst.first(1)).use { running ->
                    installation.database.saveWindow(7, UPGRADE_TEST_KEY)
                    val served = StartedConfiguration(running).snapshot
                    installation.reviseHeadValue(UPGRADE_TEST_KEY, INVALID_SAVED_VALUE)
                    val stored = installation.stored()
                    val message = refusal { installation.open(build) }
                    message shouldContain "(invalid_value). Refused at setting $UPGRADE_TEST_KEY."
                    PREFLIGHT_CANARIES.forEach { message shouldNotContain it }
                    installation.stored() shouldBe stored
                    installation.signals.heads.size shouldBe 0
                    StartedConfiguration(running).snapshot shouldBe served
                }
            }
        }

    @Test
    fun aDatabaseAheadOfTheBuildServesKnownKeysAndRefusesChanges() {
        val installation = UpgradeInstallation.create("ahead")
        installation.start(history(4).plus(note())) {}
        val stored = installation.stored()
        installation.start(history(3)) { started ->
            started.shouldServe(4, 21, listOf(21, "packaged_default", null, false))
            started.snapshot.unsupportedKeys shouldBe mapOf(UPGRADE_NOTE_KEY to UnsupportedConfigurationKey)
            started.snapshot.bound(UPGRADE_NOTE_KEY) shouldBe null
            val engine = started.engine(history(3))
            val head = started.snapshot.target.id
            val edits = listOf(ConfigurationEdit.Set(UPGRADE_TEST_KEY, IntNode(9)))
            listOf(engine.preview(head, edits), engine.save(head, edits)) shouldBe
                List(2) { ConfigurationOutcome.Refused(ConfigurationReason.INCOMPATIBLE) }
        }
        installation.stored() shouldBe stored
        installation.signals.heads.size shouldBe 0
    }

    @Test
    fun anUpgradeStoresTheRecomputedReaderFloor() {
        val installation = UpgradeInstallation.create("floor")
        val raised = history(1).plus(definitionOnly(2).replacingOnce("minimum_reader_version: 1", "minimum_reader_version: 2"))
        installation.start(history(1)) { started ->
            val outcome = started.engine(raised, readerVersion = 2).initialize()
            check(outcome is ConfigurationOutcome.Applied) { "The newer reader did not install its release: $outcome" }
        }
        installation.json("system_config_revisions", "minimum_reader_version", "revision = 1").intValue() shouldBe 1
        installation.json("system_config_revisions", "minimum_reader_version", "revision = 2").intValue() shouldBe 2
        val stored = installation.stored()
        val signals = installation.signals.heads.toList()
        for (build in listOf(history(1), raised)) refusal { installation.open(build) } shouldContain "(reader_floor_incompatible)"
        installation.stored() shouldBe stored
        installation.signals.heads.toList() shouldBe signals
    }

    /** Another engine of the build that ships [shipped], over the store of this running instance. */
    private fun StartedConfiguration.engine(
        shipped: ShippedSettings,
        readerVersion: Int = ConfigurationEngine.READER_CONTRACT_VERSION,
    ): ConfigurationEngine {
        val adapters = context.getBean(SettingsAdapterRegistry::class.java)
        return ConfigurationEngine(
            SettingsCatalogLoader(adapters).load(shipped.text.encodeToByteArray()),
            adapters,
            context.getBean(ConfigurationStore::class.java),
            provider,
            { error("An initialized installation asked for deployment input") },
            UUID::randomUUID,
            Instant::now,
            context.getBean(ConfigurationChangeNotifier::class.java),
            readerVersion = readerVersion,
        )
    }

    @Test
    fun concurrentUpgradeAndFaults() {
        val installation = UpgradeInstallation.create("race")
        installation.start(history(1)) {}
        installation.database.saveWindow(7, UPGRADE_TEST_KEY)
        val faults = installation.copy("faults")
        val before = installation.counts()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)
        val hold =
            StoreFault(beforeCommit = {
                holding.countDown()
                check(release.await(60, TimeUnit.SECONDS)) { "The first starter was not released" }
            })
        Executors.newFixedThreadPool(2).use { executor ->
            val first =
                executor.submit<ConfigurationFirstRead> {
                    installation.start(
                        ShippedSettings.window,
                        fault = hold,
                    ) { it.firstRead }
                }
            try {
                check(holding.await(60, TimeUnit.SECONDS)) { "The first starter did not reach its commit" }
                val second = executor.submit<ConfigurationFirstRead> { installation.start(ShippedSettings.window) { it.firstRead } }
                val waiting = installation.database.awaitLockOrSecondSupplier(ConfigurationBootInputs())
                release.countDown()
                check(waiting) { "The second starter did not wait for the singleton" }
                val winner = first.get(60, TimeUnit.SECONDS)
                winner.value shouldBe 12
                second.get(60, TimeUnit.SECONDS) shouldBe winner
                installation.database.head() shouldBe winner.head
            } finally {
                release.countDown()
            }
        }
        installation.counts() shouldBe before.plus(3, 1, 1, 1)
        shouldRecover(faults)
    }

    private fun shouldRecover(installation: UpgradeInstallation) {
        val before = installation.counts()
        val stored = installation.stored()
        val stop = StoreFault(beforeCommit = { error("stopped before the commit") })
        refusal { installation.open(ShippedSettings.window, fault = stop) } shouldContain "(commit_failed)"
        installation.stored() shouldBe stored
        val migrator = installation.database.migrator
        migrator.execute(
            "CREATE FUNCTION public.refuse_audit() RETURNS trigger LANGUAGE plpgsql AS 'BEGIN RAISE EXCEPTION ''refused audit''; END'",
        )
        migrator.execute(
            "CREATE TRIGGER refuse_audit BEFORE INSERT ON public.system_config_audit FOR EACH ROW EXECUTE FUNCTION public.refuse_audit()",
        )
        refusal { installation.open(ShippedSettings.window) } shouldContain "(commit_failed)"
        installation.stored() shouldBe stored
        installation.counts() shouldBe before
        migrator.execute("DROP TRIGGER refuse_audit ON public.system_config_audit")

        val interrupted = StoreFault(afterCommit = { error("stopped after the commit") })
        refusal { installation.open(ShippedSettings.window, fault = interrupted) } shouldContain "(commit_failed)"
        installation.counts() shouldBe before.plus(3, 1, 1, 0)
        val committed = installation.stored()
        installation.start(ShippedSettings.window) { it.shouldServe(4, 12) }
        installation.stored() shouldBe committed
        installation.signals.heads.size shouldBe 0
    }

    @TestFactory
    fun preflightReports(captured: CapturedOutput): List<DynamicTest> =
        PreflightCase.all.map { case ->
            dynamicTest(case.name) {
                val installation = case.prepare()
                val copy = installation.copy("installs")
                val input = case.input()
                val report = installation.shouldPreflight(case.shipped, input, case.exit, case.expected)
                println("Preflight, ${case.name}: exit ${report.exitCode} ${report.stdout.trimEnd()}")
                input.calls.get() shouldBe case.reads
                shouldPredict(UpgradeInstallation.JSON.readTree(report.stdout), case, copy)
                captured.shouldHoldNoCanary()
            }
        }

    /** Starts the previewed build on [copy] and compares what it does with [report]. */
    private fun shouldPredict(
        report: JsonNode,
        case: PreflightCase,
        copy: UpgradeInstallation,
    ) {
        copy.database.migrateThrough("78")
        val before = copy.stored()
        if (case.refusal != null) {
            val message = refusal { copy.open(case.shipped, case.input()) }
            message shouldContain "(${case.refusal})"
            PREFLIGHT_CANARIES.forEach { message shouldNotContain it }
            copy.stored() shouldBe before
            return
        }
        val rows = report["changes"].toList()
        copy.start(case.shipped, case.input()) { started ->
            val target = started.snapshot.target
            started.baseline() shouldBe case.baseline
            for ((key, changes) in rows.groupBy { it["key"].textValue() }) {
                (target.values.getValue(key) ?: NullNode.instance) shouldBe changes.last()["proposed"]
                target.catalog
                    .find(key)
                    ?.latest
                    ?.version shouldBe changes.last()["version"].intValue()
            }
        }
        when {
            rows.isEmpty() -> {
                copy.stored() shouldBe before
            }

            report["mode"].textValue() == "upgrade" -> {
                copy.json("system_config_audit", "changes_json", "action = 'upgrade'").map {
                    listOf(it["key"], it["after"]["version"], it["policy"], it["after"]["value"])
                } shouldBe rows.map { listOf(it["key"], it["version"], it["policy"], it["proposed"]) }
            }

            else -> {
                copy.database.imports() shouldBe 1
            }
        }
    }

    @Test
    fun preflightNamesWhatStartupRefuses(captured: CapturedOutput) {
        val installation = UpgradeInstallation.create("preflight_refused")
        installation.start(history(2)) {}
        installation.shouldPreflight(history(1).plus(note()), exit = 1, expected = refusedReport("mixed_history"))
        installation.shouldPreflight(history(2).plus(note()), exit = 1, expected = NOTE_WITHOUT_SEED)

        val gap = installation.copy("preflight_gap")
        gap.database.migrator.update("DELETE FROM public.system_config_settings WHERE version = 1") shouldBe 1
        gap.shouldPreflight(history(3), exit = 1, expected = refusedReport("version_gap", UPGRADE_TEST_KEY))

        val lost = installation.copy("preflight_lost")
        lost.database.migrator.update(
            "UPDATE public.system_config_revisions SET origins_json = jsonb_set(origins_json, ARRAY[?, 'value'], 'null')",
            UPGRADE_TEST_KEY,
        ) shouldBe 1
        for (build in listOf(history(2), history(3))) {
            lost.shouldPreflight(build, exit = 1, expected = refusedReport("missing_managed_value", UPGRADE_TEST_KEY))
            refusal { lost.open(build) } shouldContain "(missing_managed_value)"
        }

        val floor = installation.copy("preflight_floor")
        floor.database.migrator.update("UPDATE public.system_config_revisions SET minimum_reader_version = 2") shouldBe 1
        floor.shouldPreflight(history(2), exit = 1, expected = refusedReport("reader_floor_incompatible"))
        captured.shouldHoldNoCanary()
    }

    @Test
    fun preflightWithoutAReportLeavesStdoutEmpty(captured: CapturedOutput) {
        val installation = UpgradeInstallation.create("preflight_broken")
        installation.start(history(1)) {}
        val changes =
            mapOf(
                "invalid_state" to
                    "UPDATE public.system_config_state " +
                    "SET first_run = TRUE, generation = NULL, head_revision = NULL, initialized_at = NULL",
                "missing_singleton" to "DELETE FROM public.system_config_state",
                "partial_schema" to "DROP TABLE public.system_config_instances",
                "unreadable_state" to
                    "UPDATE public.system_config_revisions " +
                    "SET origins_json = jsonb_set(origins_json, '{$UPGRADE_TEST_KEY,input_kind}', '\"$STORED_CANARY\"')",
            )
        val input = preflightInput(MANAGED_CANARY)
        for ((reason, change) in changes) {
            val broken = installation.copy("preflight_$reason")
            broken.database.migrator.execute(change)
            broken.shouldPreflight(history(1), input, exit = 1, expected = "").stderr shouldContain "($reason)"
            if (reason == "invalid_state") broken.shouldStillBootstrapMfa()
        }
        val unmigrated = UpgradeInstallation.preModule("preflight_mfa")
        unmigrated.shouldStillBootstrapMfa()

        installation.shouldPreflight(history(1), input, exit = 2, expected = "", args = listOf("--verbose")).stderr shouldContain
            "dp-admin config-preflight"
        val unreachable = installation.database.database.copy(jdbcUrl = "jdbc:postgresql://127.0.0.1:1/none")
        val disconnected = preflight(unreachable, history(1), input)
        disconnected.exitCode shouldBe 1
        disconnected.stdout shouldBe ""
        disconnected.stderr shouldContain "sql_state=08001"
        disconnected.stderr shouldNotContain "127.0.0.1"
        input.calls.get() shouldBe 0

        for (build in listOf(history(1), history(1).edit(0, "edted", "edited"))) {
            val undelivered = preflight(installation.database.database, build, preflightInput(null), out = FullOutput())
            undelivered.exitCode shouldBe 1
            undelivered.stderr shouldContain "dp-admin: failed to write the result to stdout"
        }
        captured.shouldHoldNoCanary()
    }

    private fun value(
        version: Int,
        value: Int,
    ): String = "  - {key: $UPGRADE_TEST_KEY, version: $version, policy: VALUE_ONLY, minimum_reader_version: 1, value: $value}"

    private fun json(text: String): JsonNode = UpgradeInstallation.JSON.readTree(text)

    private companion object {
        /** One of [PREFLIGHT_CANARIES], above the installed upper limit of [UPGRADE_TEST_KEY]. */
        const val INVALID_SAVED_VALUE = 987_654_321
        const val NOTE_WITHOUT_SEED =
            """{"mode":"upgrade","changes":[{"key":"test.window-note","version":1,"policy":"BOTH","input":null,"proposed":null}],""" +
                """"errors":[{"key":"test.window-note","reason":"missing_managed_value"}]}"""
        val WINDOW_CHANGES =
            """
            [{"key":"test.window-days","action":"define","policy":"DEFINITION_ONLY","release_identity":"IDENTITY",
              "before":{"version":1,"value":7},"after":{"version":2,"value":7}},
             {"key":"test.window-days","action":"set","policy":"VALUE_ONLY","release_identity":"IDENTITY",
              "before":{"version":2,"value":7},"after":{"version":3,"value":10}},
             {"key":"test.window-days","action":"both","policy":"BOTH","release_identity":"IDENTITY",
              "before":{"version":3,"value":10},"after":{"version":4,"value":12}}]
            """.trimIndent()
        val VALUE_FIRST_CHANGES =
            """
            [{"key":"test.window-days","action":"set","policy":"VALUE_ONLY","release_identity":"IDENTITY",
              "before":{"version":1,"value":7},"after":{"version":2,"value":10}},
             {"key":"test.window-days","action":"define","policy":"DEFINITION_ONLY","release_identity":"IDENTITY",
              "before":{"version":2,"value":10},"after":{"version":3,"value":10}}]
            """.trimIndent()
    }
}
