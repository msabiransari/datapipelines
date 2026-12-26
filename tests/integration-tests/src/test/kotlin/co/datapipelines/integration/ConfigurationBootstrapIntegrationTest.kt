package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.web.configuration.ActivitySetting
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@ExtendWith(OutputCaptureExtension::class)
class ConfigurationBootstrapIntegrationTest {
    @TempDir
    lateinit var childDirectory: Path

    @Test
    fun `concurrent boots lock the singleton and only the winner supplies input`() {
        val database = ConfigurationBootDatabase("configuration_lock")
        val locked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val winner =
            ConfigurationBootInputs("21") {
                locked.countDown()
                check(release.await(90, TimeUnit.SECONDS)) { "Winner was not released" }
            }
        val loser = ConfigurationBootInputs("9")
        Executors.newFixedThreadPool(2).use { executor ->
            val first = executor.submit<ConfigurationFirstRead> { database.boot(winner).use(::observed) }
            try {
                check(locked.await(90, TimeUnit.SECONDS)) { "Winner did not reach the first-run supplier" }
                val second = executor.submit<ConfigurationFirstRead> { database.boot(loser).use(::observed) }
                val waiting = database.awaitLockOrSecondSupplier(loser)
                release.countDown()
                check(waiting) { "Expected a lock wait, but the second supplier ran ${loser.supplies.get()} time(s)" }
                val winningRead = first.get(90, TimeUnit.SECONDS)
                val losingRead = second.get(90, TimeUnit.SECONDS)
                loser.shouldBeRead(imports = 0, reports = 1)
                winner.shouldBeRead(imports = 1, reports = 1)
                losingRead shouldBe winningRead
                winningRead.value shouldBe 21
                database.head() shouldBe winningRead.head
                database.imports() shouldBe 1
                database.revisions() shouldBe 1
            } finally {
                release.countDown()
            }
        }
    }

    @ParameterizedTest(name = "{displayName} with Business={0}")
    @ValueSource(booleans = [false, true])
    fun `the first consumer reads the approved head and restarts never import deployment input`(
        business: Boolean,
        output: CapturedOutput,
    ) {
        val database = ConfigurationBootDatabase("configuration_saved")
        val overrides = mapOf("datapipelines.business.enabled" to business.toString())
        val initialInput = ConfigurationBootInputs()
        database.boot(initialInput, overrides).use { observed(it).value shouldBe 14 }
        initialInput.shouldBeRead(imports = 1, reports = 1)
        val saved = database.saveWindow(7)
        val original = database.configurationDocuments()
        val reported =
            mapOf(
                "21" to """{"state":"observed","input_kind":"environment","alias":"$CONFIGURATION_TEST_ALIAS","value":21}""",
                null to """{"state":"absent","input_kind":"unknown","alias":null,"value":null}""",
                MALFORMED_INPUT to """{"state":"invalid_ignored","input_kind":"unknown","alias":null,"value":null}""",
            )
        for ((input, startup) in reported) {
            val inputs = ConfigurationBootInputs(input)
            database.boot(inputs, overrides).use { context ->
                val firstRead = observed(context)
                firstRead.value shouldBe 7
                firstRead.head shouldBe saved
                val provider = context.getBean(ConfigurationSnapshotProvider::class.java)
                val target = requireNotNull(provider.capture()).target
                target.origins
                    .getValue(CONFIGURATION_TEST_KEY)
                    .value
                    ?.intValue() shouldBe 14
                context.getBean(ConfigurationStore::class.java).withLockedState { it.readState()?.head?.id } shouldBe saved
            }
            inputs.shouldBeRead(imports = 0, reports = 1)
            database.lastStartupInput() shouldBe parsedJson(startup)
            database.head() shouldBe saved
            database.configurationDocuments() shouldBe original
            database.revisions() shouldBe 2
            database.imports() shouldBe 1
        }
        output.all shouldNotContain MALFORMED_INPUT
        (database.configurationDocuments() + database.reports()).forEach { it shouldNotContain MALFORMED_INPUT }
        database.reports().size shouldBe reported.size + 1
    }

    @Test
    fun `the shared catalog fixture is available through the typed loader`() {
        val release = requireNotNull(javaClass.getResourceAsStream("/catalog-types.yml")).use { it.readBytes() }
        val loaded = SettingsCatalogLoader(bootstrapTestRegistry()).load(release)
        loaded.settings.filter { it.definition.uiEditable }.map { it.definition.key } shouldBe listOf(CONFIGURATION_TEST_KEY)
    }

    @Test
    fun `first import resolves a file placeholder to its default`() {
        assertWindowFileImport("bootstrap-window.yml", 11, ConfigurationInputKind.FILE)
    }

    @Test
    fun `first import from environment stores the exact node and declared alias`() {
        assertWindowFileImport(
            "bootstrap-window.yml",
            21,
            ConfigurationInputKind.ENVIRONMENT,
            ConfigurationBootInputs(variables = mapOf(CONFIGURATION_TEST_ALIAS to "21")),
            alias = CONFIGURATION_TEST_ALIAS,
        )
    }

    @Test
    fun `first import resolves a profile placeholder to its default`() {
        assertWindowFileImport(
            "bootstrap-window-configuration-bootstrap-test.yml",
            9,
            ConfigurationInputKind.PROFILE,
            profile = "configuration-bootstrap-test",
        )
    }

    @Test
    fun `first import finds a camel case key in a file`() {
        assertWindowFileImport("bootstrap-window-camel.yml", 30, ConfigurationInputKind.FILE)
    }

    @Test
    fun `first import finds a dash free environment name`() {
        val inputs = ConfigurationBootInputs(variables = mapOf("DATAPIPELINES_FIXTURE_WINDOWDAYS" to "23"))
        ConfigurationBootDatabase("configuration_dash_free").boot(inputs).use {
            assertConfigurationImport(it, 23, ConfigurationInputKind.ENVIRONMENT)
        }
        inputs.shouldBeRead(imports = 1, reports = 1)
    }

    @Test
    fun `first import resolves a string placeholder to its default`() {
        ConfigurationBootDatabase("configuration_mode")
            .boot(overrides = importFile("bootstrap-mode.yml"), setting = ConfigurationTestSetting.MODE)
            .use { assertConfigurationImport(it, "compact", ConfigurationInputKind.FILE, setting = ConfigurationTestSetting.MODE) }
    }

    @Test
    fun `an unresolved string placeholder leaves the seed pristine and retries once`(output: CapturedOutput) {
        val database = ConfigurationBootDatabase("configuration_unresolved")
        val unresolved = importFile("bootstrap-mode-unresolved.yml")
        val message = refusal { database.boot(overrides = unresolved, setting = ConfigurationTestSetting.MODE) }
        message shouldContain "(input_unavailable)"
        message shouldNotContain UNRESOLVED_PLACEHOLDER
        output.all shouldNotContain UNRESOLVED_PLACEHOLDER
        database.head() shouldBe null
        database.revisions() shouldBe 0
        database.imports() shouldBe 0
        database.configurationDocuments() shouldBe emptyList()
        database.migrator.queryForObject(
            "SELECT first_run AND generation IS NULL AND head_revision IS NULL AND initialized_at IS NULL " +
                "FROM public.system_config_state WHERE singleton_key = 1",
            Boolean::class.java,
        ) shouldBe true

        database
            .boot(overrides = importFile("bootstrap-mode.yml"), setting = ConfigurationTestSetting.MODE)
            .use { assertConfigurationImport(it, "compact", ConfigurationInputKind.FILE, setting = ConfigurationTestSetting.MODE) }
        database.revisions() shouldBe 1
        database.imports() shouldBe 1
        output.all shouldNotContain UNRESOLVED_PLACEHOLDER
        database.configurationDocuments().forEach { it shouldNotContain UNRESOLVED_PLACEHOLDER }
    }

    @Test
    fun `first import leaves an unwired declared alias out of deployment input`() {
        val inputs = ConfigurationBootInputs(variables = mapOf(CONFIGURATION_TEST_ALIAS to "21"))
        ConfigurationBootDatabase("configuration_unwired").boot(inputs).use {
            assertConfigurationImport(it, 14, ConfigurationInputKind.PACKAGED_DEFAULT)
        }
        inputs.shouldBeRead(imports = 1, reports = 1)
    }

    @Test
    fun `first import resolves the shipped activity entry to its file default`() {
        check(System.getenv(CONFIGURATION_ACTIVITY_ALIAS) == null) {
            "Unset $CONFIGURATION_ACTIVITY_ALIAS before running the shipped activity default case"
        }
        ConfigurationBootDatabase("configuration_activity_default").boot(setting = ConfigurationTestSetting.ACTIVITY).use {
            assertConfigurationImport(it, 14, ConfigurationInputKind.FILE, setting = ConfigurationTestSetting.ACTIVITY)
            Binder.get(it.environment).bind(ConfigurationTestSetting.ACTIVITY.key, String::class.java).get() shouldBe "14"
        }
    }

    @Test
    fun `first import uses the file default when a relaxed reference is missing`() {
        assertWindowFileImport("bootstrap-window-relaxed.yml", 11, ConfigurationInputKind.FILE)
    }

    @Test
    fun `first import uses a relaxed reference relayed by Boot`() {
        assertWindowFileImport(
            "bootstrap-window-relaxed.yml",
            21,
            ConfigurationInputKind.UNKNOWN,
            ConfigurationBootInputs(variables = mapOf("DATAPIPELINES_FIXTURE_SOURCEVALUE" to "21")),
        )
    }

    @Test
    fun `first import records the activity variable from the Compose deployment`() {
        val inputs = ConfigurationBootInputs(variables = mapOf(CONFIGURATION_ACTIVITY_ALIAS to "21"))
        ConfigurationBootDatabase("configuration_activity_environment").boot(inputs, setting = ConfigurationTestSetting.ACTIVITY).use {
            assertConfigurationImport(
                it,
                21,
                ConfigurationInputKind.ENVIRONMENT,
                CONFIGURATION_ACTIVITY_ALIAS,
                setting = ConfigurationTestSetting.ACTIVITY,
            )
            Binder.get(it.environment).bind(ConfigurationTestSetting.ACTIVITY.key, String::class.java).get() shouldBe "21"
        }
    }

    @Test
    fun `first import from the packaged literal stores the exact node`() {
        ConfigurationBootDatabase("configuration_default").boot().use {
            assertConfigurationImport(it, 14, ConfigurationInputKind.PACKAGED_DEFAULT)
        }
    }

    @Test
    fun `first import from the active profile stores the exact node and input kind`() {
        val overrides =
            mapOf(
                "spring.profiles.include" to "configuration-bootstrap-test",
                "spring.config.import" to "classpath:/configuration/bootstrap-profile.yml",
                "datapipelines.business.enabled" to "true",
            )
        ConfigurationBootDatabase("configuration_profile").boot(overrides = overrides).use {
            assertConfigurationImport(it, 9, ConfigurationInputKind.PROFILE)
        }
    }

    @Test
    fun `invalid first run input leaves the seed pristine and a valid retry imports once`(output: CapturedOutput) {
        val database = ConfigurationBootDatabase("configuration_conversion")
        val badInput = ConfigurationBootInputs(MALFORMED_INPUT)
        refusal { database.boot(badInput) } shouldContain "(input_unavailable)"
        badInput.shouldBeRead(imports = 1, reports = 0)
        output.all shouldNotContain MALFORMED_INPUT
        database.head() shouldBe null
        database.revisions() shouldBe 0
        database.imports() shouldBe 0

        val retry = ConfigurationBootInputs("21")
        database.boot(retry).use {
            assertConfigurationImport(it, 21, ConfigurationInputKind.ENVIRONMENT, CONFIGURATION_TEST_ALIAS)
        }
        retry.shouldBeRead(imports = 1, reports = 1)
        database.imports() shouldBe 1
        (database.configurationDocuments() + database.reports()).forEach { it shouldNotContain MALFORMED_INPUT }
    }

    @ParameterizedTest(name = "{displayName} with Business={0}")
    @ValueSource(booleans = [false, true])
    fun `a pending release installs over saved state and missing managed state refuses without an environment fallback`(business: Boolean) {
        val overrides = mapOf("datapipelines.business.enabled" to business.toString())
        val control = ConfigurationBootDatabase("configuration_fallback_$business")
        val controlInput = wiredFallback()
        control.boot(controlInput, overrides).use {
            assertConfigurationImport(it, 21, ConfigurationInputKind.ENVIRONMENT, CONFIGURATION_TEST_ALIAS)
        }
        controlInput.shouldBeRead(imports = 1, reports = 1)
        control.revisions() shouldBe 1
        control.imports() shouldBe 1

        val database = ConfigurationBootDatabase("configuration_incompatible_$business")
        database.boot(overrides = overrides).use { observed(it).value shouldBe 14 }
        val saved = database.saveWindow(7)
        val before = database.configurationDocuments()
        val upgraded = saved.copy(revision = saved.revision + 1)
        val pendingInput = wiredFallback()
        database.boot(pendingInput, overrides, nextVersion = true).use {
            observed(it) shouldBe ConfigurationFirstRead(upgraded, 7)
            val target = requireNotNull(it.getBean(ConfigurationSnapshotProvider::class.java).capture()).target
            requireNotNull(target.catalog.find(CONFIGURATION_TEST_KEY)).latest.version shouldBe 2
            target.origins
                .getValue(CONFIGURATION_TEST_KEY)
                .value
                ?.intValue() shouldBe 14
        }
        database.head() shouldBe upgraded
        val installed = database.configurationDocuments()
        installed.containsAll(before) shouldBe true
        // One release entry, one revision and one audit.
        installed.size shouldBe before.size + 3
        database.revisions() shouldBe 3
        database.boot(pendingInput, overrides, nextVersion = true).use { observed(it) shouldBe ConfigurationFirstRead(upgraded, 7) }
        pendingInput.shouldBeRead(imports = 0, reports = 2)
        database.head() shouldBe upgraded
        database.configurationDocuments() shouldBe installed

        database.migrator.update(
            "UPDATE public.system_config_revisions SET values_json = '{}' WHERE generation = ? AND revision = ?",
            upgraded.generation,
            upgraded.revision,
        ) shouldBe 1
        val missing = database.configurationDocuments()
        val fallback = wiredFallback()
        refusal { database.boot(fallback, overrides, nextVersion = true) } shouldContain "(missing_managed_value)"
        fallback.shouldBeRead(imports = 0, reports = 0)
        database.configurationDocuments() shouldBe missing
        database.head() shouldBe upgraded
        database.imports() shouldBe 1
    }

    @Test
    fun shippedImportAndRestart() {
        val site = FleetInstallation.pristine.copy("editor_import")
        val settings = site.database.bootProperties()
        val password = settings.getValue("spring.datasource.password")
        val baseline = """{"value":21,"input_kind":"environment","alias":"$CONFIGURATION_ACTIVITY_ALIAS"}"""
        val boots = mutableSetOf<String>()
        require(System.getenv(CONFIGURATION_ACTIVITY_ALIAS) == null)
        val cases = listOf("21" to 21, "9" to 7, null to 7, "not-a-window" to 7)
        for ((input, days) in cases) {
            val env = input?.let { mapOf(CONFIGURATION_ACTIVITY_ALIAS to it) }.orEmpty()
            val process = ConfigurationBootProcess.jar(childDirectory, settings, password, env)
            FleetServer(process).use { server ->
                server.awaitReady()
                val api = ConfigurationApiClient(server)
                val settingsNow = api.get("values").answerJson["data"]
                val key = ActivitySetting.KEY
                settingsNow["origins"][key] shouldBe parsedJson(baseline)
                settingsNow["values"][key].intValue() shouldBe days
                val status = api.get("status").answerJson["data"]
                val serving = status["serving_boot_id"].asText()
                boots.add(serving) shouldBe true
                val instance = status["instances"].single { it["boot_id"].asText() == serving }
                instance["settings"][key]["actual"].intValue() shouldBe days
                server.active() shouldBe setOf(if (days == 21) 3 else 1)
                if (days == 21) {
                    api.save(ConfigurationApiClient.window(7), listOf(ConfigurationApiClient.tag(site.head()))).statusCode() shouldBe 200
                }
                site.head().revision shouldBe 2L
            }
        }
    }

    private fun wiredFallback(): ConfigurationBootInputs = ConfigurationBootInputs("21")

    @Test
    fun `contradictory and missing singleton state both stop startup`() {
        val database = ConfigurationBootDatabase("configuration_corrupt_marker")
        database.boot().use { observed(it).value shouldBe 14 }
        val original = database.configurationDocuments()
        val input = ConfigurationBootInputs("21")
        database.migrator.update(
            """
            UPDATE public.system_config_state SET first_run = TRUE, generation = NULL, head_revision = NULL, initialized_at = NULL
            WHERE singleton_key = 1
            """.trimIndent(),
        ) shouldBe 1
        refusal { database.boot(input) } shouldContain "(invalid_state)"
        database.configurationDocuments() shouldBe original

        database.migrator.update("DELETE FROM public.system_config_state WHERE singleton_key = 1") shouldBe 1
        refusal { database.boot(input) } shouldContain "(missing_singleton)"
        database.configurationDocuments() shouldBe original
        input.shouldBeRead(imports = 0, reports = 0)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `the packaged jar waits for guarded migrations and restarts without writing`(business: Boolean) {
        ConfigurationBootPostgres().use { postgres ->
            postgres.start()
            val database = postgres.database()
            val settings = database.bootProperties() + ("datapipelines.business.enabled" to business.toString())
            val password = settings.getValue("spring.datasource.password")
            ConfigurationBootProcess.jar(childDirectory, settings, password).use { it.awaitReady() }
            assertOrderedConfigurationMigrations(postgres.logs, business)
            val initial = requireNotNull(database.head())
            initial.revision shouldBe 1L
            database.revisions() shouldBe 1
            database.imports() shouldBe 1
            val documents = database.configurationDocuments()
            ConfigurationBootProcess.jar(childDirectory, settings, password).use { it.awaitReady() }
            database.head() shouldBe initial
            database.configurationDocuments() shouldBe documents
        }
    }

    @Test
    fun `the packaged jar imports a stock pre-module installation and rejects invalid credentials`() {
        ConfigurationBootPostgres().use { postgres ->
            postgres.start()
            val database = postgres.database()
            database.migrateThrough("77")
            database.migrator.update(
                "INSERT INTO public.workspaces (id, name, display_name) VALUES (gen_random_uuid(), 'bootstrap-copy', 'Backup control')",
            )
            val restored = postgres.restoreStockBackup()
            database.migrator.queryForObject("SELECT to_regclass('system_config_state')::text", String::class.java) shouldBe null
            val settings = database.bootProperties()
            ConfigurationBootProcess.jar(childDirectory, settings, settings.getValue("spring.datasource.password")).use { it.awaitReady() }
            val head = requireNotNull(database.head())
            head.revision shouldBe 1L
            database.revisions() shouldBe 1
            database.imports() shouldBe 1
            val saved = database.configurationDocuments()

            ConfigurationBootProcess.jar(childDirectory, settings, REJECTED_CREDENTIAL).use { child ->
                check(child.awaitExit() != 0) { "Invalid credentials allowed the child to start" }
                val logs = child.logs()
                logs shouldContain "password authentication failed"
                logs shouldNotContain REJECTED_CREDENTIAL
                ConfigurationBootProcess.PORT.containsMatchIn(logs) shouldBe false
            }
            postgres.logs shouldNotContain REJECTED_CREDENTIAL
            database.configurationDocuments() shouldBe saved
            database.configurationDocuments().forEach { it shouldNotContain REJECTED_CREDENTIAL }
            database.head() shouldBe head
            restored.migrator.queryForObject(
                "SELECT display_name FROM public.workspaces WHERE name = 'bootstrap-copy'",
                String::class.java,
            ) shouldBe "Backup control"
            restored.migrator.queryForObject("SELECT to_regclass('system_config_state')::text", String::class.java) shouldBe null
            val restoredSettings = restored.bootProperties()
            ConfigurationBootProcess.jar(childDirectory, restoredSettings, restoredSettings.getValue("spring.datasource.password")).use {
                it.awaitReady()
            }
            check(requireNotNull(restored.head()).generation != head.generation)
            restored.revisions() shouldBe 1
            restored.imports() shouldBe 1
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["before", "after"])
    fun `child process death around commit leaves one coherent initial state`(boundary: String) {
        val database = ConfigurationBootDatabase("configuration_crash_$boundary")
        ConfigurationBootProcess.crashProbe(childDirectory, database.bootProperties(), boundary).use { child ->
            child.await("the $boundary commit boundary") { "configuration-crash-probe:$boundary" in it }
            ConfigurationBootProcess.PORT.containsMatchIn(child.logs()) shouldBe false
            child.kill()
        }

        val committed = boundary == "after"
        val interruptedHead = database.head()
        (interruptedHead != null) shouldBe committed
        database.revisions() shouldBe if (committed) 1 else 0
        database.imports() shouldBe if (committed) 1 else 0
        if (!committed) {
            database.configurationDocuments() shouldBe emptyList()
            database.migrator.queryForObject(
                "SELECT first_run AND generation IS NULL AND head_revision IS NULL AND initialized_at IS NULL " +
                    "FROM public.system_config_state WHERE singleton_key = 1",
                Boolean::class.java,
            ) shouldBe true
        }
        val retryInput = ConfigurationBootInputs("9")
        database.boot(retryInput).use { context ->
            val firstRead = observed(context)
            firstRead.value shouldBe if (committed) 21 else 9
            if (committed) firstRead.head shouldBe interruptedHead
        }
        retryInput.shouldBeRead(imports = if (committed) 0 else 1, reports = 1)
        database.revisions() shouldBe 1
        database.imports() shouldBe 1
    }

    /** The import asks once, and each start that came to serve reads once more for its report. */
    private fun ConfigurationBootInputs.shouldBeRead(
        imports: Int,
        reports: Int,
    ) = (supplies.get() to calls.get()) shouldBe (imports to imports + reports)

    private fun assertWindowFileImport(
        resource: String,
        expected: Int,
        kind: ConfigurationInputKind,
        input: ConfigurationBootInputs = ConfigurationBootInputs(),
        alias: String? = null,
        profile: String? = null,
    ) {
        val overrides = importFile(resource) + if (profile == null) emptyMap() else mapOf("spring.profiles.include" to profile)
        val name = resource.removePrefix("bootstrap-").substringBeforeLast('.').replace('-', '_')
        ConfigurationBootDatabase("config_${name}_$expected").boot(input, overrides).use {
            assertConfigurationImport(it, expected, kind, alias)
        }
        input.shouldBeRead(imports = 1, reports = 1)
    }

    private fun importFile(resource: String): Map<String, String> = mapOf("spring.config.import" to "classpath:/configuration/$resource")

    private companion object {
        const val MALFORMED_INPUT = "configuration-malformed-synthetic-1360"
        const val REJECTED_CREDENTIAL = "configuration-rejected-login-synthetic-1360"
        const val UNRESOLVED_PLACEHOLDER = "DP_TEST_UNSET_1360"
    }
}
