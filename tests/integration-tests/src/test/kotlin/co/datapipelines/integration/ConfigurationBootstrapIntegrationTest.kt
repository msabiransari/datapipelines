package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationInputKind
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.ConfigurationStore
import co.datapipelines.application.configuration.SettingsCatalogLoader
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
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
                check(waiting) { "Expected a lock wait, but the second supplier ran ${loser.calls.get()} time(s)" }
                val winningRead = first.get(90, TimeUnit.SECONDS)
                val losingRead = second.get(90, TimeUnit.SECONDS)
                loser.calls.get() shouldBe 0
                winner.calls.get() shouldBe 1
                losingRead shouldBe winningRead
                winningRead.window shouldBe 21
                database.head() shouldBe winningRead.head
                database.imports() shouldBe 1
                database.revisions() shouldBe 1
            } finally {
                release.countDown()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `the first consumer reads the approved head and restarts never resolve deployment input`(
        business: Boolean,
        output: CapturedOutput,
    ) {
        val database = ConfigurationBootDatabase("configuration_saved")
        val overrides = mapOf("datapipelines.business.enabled" to business.toString())
        database.boot(overrides = overrides).use { observed(it).window shouldBe 14 }
        val saved = database.saveWindow(7)
        val original = database.configurationDocuments()
        for (input in listOf("21", null, MALFORMED_INPUT)) {
            val inputs = ConfigurationBootInputs(input)
            database.boot(inputs, overrides).use { context ->
                val firstRead = observed(context)
                firstRead.window shouldBe 7
                firstRead.head shouldBe saved
                val provider = context.getBean(ConfigurationSnapshotProvider::class.java)
                val target = requireNotNull(provider.capture()).target
                target.origins
                    .getValue(CONFIGURATION_TEST_KEY)
                    .value
                    ?.intValue() shouldBe 14
                context.getBean(ConfigurationStore::class.java).withLockedState { it.readState()?.head?.id } shouldBe saved
            }
            inputs.calls.get() shouldBe 0
            database.head() shouldBe saved
            database.configurationDocuments() shouldBe original
            database.revisions() shouldBe 2
            database.imports() shouldBe 1
        }
        output.all shouldNotContain MALFORMED_INPUT
        database.configurationDocuments().forEach { it shouldNotContain MALFORMED_INPUT }
    }

    @Test
    fun `the shared catalog fixture is available through the typed loader`() {
        val release = requireNotNull(javaClass.getResourceAsStream("/catalog-types.yml")).use { it.readBytes() }
        val loaded = SettingsCatalogLoader(bootstrapTestRegistry()).load(release)
        loaded.settings.filter { it.definition.uiEditable }.map { it.definition.key } shouldBe listOf(CONFIGURATION_TEST_KEY)
    }

    @Test
    fun `first import from environment stores the exact node and declared alias`() {
        ConfigurationBootDatabase("configuration_environment").boot(ConfigurationBootInputs("21")).use {
            assertConfigurationImport(it, 21, ConfigurationInputKind.ENVIRONMENT, CONFIGURATION_TEST_ALIAS)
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
        badInput.calls.get() shouldBe 1
        output.all shouldNotContain MALFORMED_INPUT
        database.head() shouldBe null
        database.revisions() shouldBe 0
        database.imports() shouldBe 0

        database.boot(ConfigurationBootInputs("21")).use {
            assertConfigurationImport(it, 21, ConfigurationInputKind.ENVIRONMENT, CONFIGURATION_TEST_ALIAS)
        }
        database.imports() shouldBe 1
        database.configurationDocuments().forEach { it shouldNotContain MALFORMED_INPUT }
    }

    @Test
    fun `missing managed state and pending local releases refuse without an environment fallback`() {
        val database = ConfigurationBootDatabase("configuration_incompatible")
        database.boot().use { observed(it).window shouldBe 14 }
        val saved = database.saveWindow(7)
        val original = database.configurationDocuments()
        val pendingInput = ConfigurationBootInputs("21")
        refusal { database.boot(pendingInput, nextVersion = true) } shouldContain "(pending_local_release)"
        pendingInput.calls.get() shouldBe 0
        database.head() shouldBe saved
        database.configurationDocuments() shouldBe original

        database.migrator.update(
            "UPDATE public.system_config_revisions SET values_json = '{}' WHERE generation = ? AND revision = ?",
            saved.generation,
            saved.revision,
        ) shouldBe 1
        val missing = database.configurationDocuments()
        val fallback = ConfigurationBootInputs("21")
        refusal { database.boot(fallback) } shouldContain "(missing_managed_value)"
        fallback.calls.get() shouldBe 0
        database.configurationDocuments() shouldBe missing
        database.head() shouldBe saved
        database.imports() shouldBe 1
    }

    @Test
    fun `contradictory and missing singleton state both stop startup`() {
        val database = ConfigurationBootDatabase("configuration_corrupt_marker")
        database.boot().use { observed(it).window shouldBe 14 }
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
        input.calls.get() shouldBe 0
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
            firstRead.window shouldBe if (committed) 21 else 9
            if (committed) firstRead.head shouldBe interruptedHead
        }
        retryInput.calls.get() shouldBe if (committed) 0 else 1
        database.revisions() shouldBe 1
        database.imports() shouldBe 1
    }

    private companion object {
        const val MALFORMED_INPUT = "configuration-malformed-synthetic-1360"
        const val REJECTED_CREDENTIAL = "configuration-rejected-login-synthetic-1360"
    }
}
