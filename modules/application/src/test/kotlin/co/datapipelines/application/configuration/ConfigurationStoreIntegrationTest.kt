package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.util.UUID

class ConfigurationStoreIntegrationTest {
    @BeforeEach
    fun reset() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE public.system_config_state, public.system_config_revisions, public.system_config_settings CASCADE",
        )
        SharedPostgres.ownerJdbc.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
    }

    @Test
    fun `round trips every shipped release`() {
        roundTrip(SettingsCatalogLoader().loadPackaged(), SettingsAdapterRegistry.PRODUCTION, 315)
    }

    @Test
    fun `round trips the complete catalog type and default matrix`() {
        roundTrip(CatalogFixture.load(), CatalogFixture.adapters, 10)
    }

    @Test
    fun `round trips the engine catalog including its typed seeds`() {
        val fixture = EngineFixture()
        val origins = roundTrip(fixture.catalog, fixture.registry, 8).origins
        (origins.values.count { it.initialAbsent } > 0) shouldBe true
        (origins.values.count { !it.initialAbsent } > 0) shouldBe true
        val stored = mapper.readTree(owner.queryForObject("SELECT origins_json FROM public.system_config_revisions", String::class.java))
        stored.properties().map { it.key }.toSet() shouldBe origins.keys
        stored.forEach { origin ->
            origin.properties().map { it.key }.toSet() shouldBe setOf("value", "input_kind", "alias", "initial_absent")
            origin["initial_absent"].isBoolean shouldBe true
            origin["initial_absent"].booleanValue() shouldBe origin["value"].isNull
        }
    }

    @Test
    fun `refuses an origin without its recorded absence`() {
        val fixture = importEngineCatalog()
        owner.update("UPDATE public.system_config_revisions SET origins_json = origins_json #- ARRAY[?, 'initial_absent']", WINDOW) shouldBe
            1
        val before = facts()
        val provider = ConfigurationSnapshotProvider()
        engine(fixture.catalog, fixture.registry, provider).initialize().reason() shouldBe ConfigurationReason.STORE_UNAVAILABLE
        provider.capture() shouldBe null
        facts() shouldBe before
    }

    @Test
    fun `a baseline recorded absent beside a value is refused`() {
        val stored = refuseChangedAbsence(WINDOW, recorded = true)
        stored["value"].intValue() shouldBe 14
        stored["input_kind"].textValue() shouldBe "packaged_default"
    }

    @Test
    fun `a null baseline that was not recorded absent is refused`() {
        val stored = refuseChangedAbsence(SUSPENDED, recorded = false)
        stored["value"].isNull shouldBe true
        stored["input_kind"].textValue() shouldBe "packaged_default"
    }

    @Test
    fun `an installed history with a missing step is a version gap`() {
        val fixture = importEngineCatalog()
        owner.update("DELETE FROM public.system_config_settings WHERE key = ?", WINDOW) shouldBe 1
        val before = facts()
        engine(fixture.catalog, fixture.registry, ConfigurationSnapshotProvider()).initialize() shouldBe
            ConfigurationOutcome.Refused(ConfigurationReason.VERSION_GAP, WINDOW)
        facts() shouldBe before
    }

    @Test
    fun `retains scientific notation scale on an installed constraint`() {
        val key = "datapipelines.fixture.share"
        val modified = CatalogFixture.edit(key, "max: 0.99", "max: 1.0e+2")
        val catalog = CatalogFixture.load(modified)
        val bound =
            requireNotNull(
                catalog
                    .find(key)
                    ?.definition
                    ?.shape
                    ?.constraints
                    ?.max,
            )
        bound.scale() shouldBe -1
        roundTrip(catalog, CatalogFixture.adapters, 10)
    }

    @Test
    fun `restores nested decimal targets and origins after JSONB normalization`() {
        val fixture = EngineFixture(engineCatalogText.replace("small: 2, large: 8", "'small~/': 2.0e+2, large: 8"))
        val definition = requireNotNull(fixture.catalog.find("datapipelines.fixture.limits.<name>")).definition
        val default = definition.shape.default as SettingDefault.Literal
        default.value.path("small~/").isBigDecimal shouldBe true
        roundTrip(fixture.catalog, fixture.registry, 8)
    }

    private fun roundTrip(
        catalog: SettingsCatalog,
        registry: SettingsAdapterRegistry,
        expectedSteps: Int,
    ): ConfigurationRevision {
        val dataSource = SharedPostgres.dataSource()
        val store = MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource))
        val result = engine(catalog, registry, ConfigurationSnapshotProvider()).initialize()
        check(result is ConfigurationOutcome.Applied && result.imported) { "first import outcome: $result" }
        val written = result.snapshot.target
        val read =
            store.withLockedState { transaction ->
                val state = requireNotNull(transaction.readState())
                state.firstRun shouldBe false
                state.initializedAt shouldBe written.savedAt
                state.head?.id shouldBe written.id
                requireNotNull(transaction.readRevision(written.id))
            }
        read.minimumReaderVersion shouldBe written.minimumReaderVersion
        read.savedAt shouldBe written.savedAt
        read.values shouldBe written.values
        read.origins.keys shouldBe written.origins.keys
        for ((key, baseline) in written.origins) {
            val returned = read.origins.getValue(key)
            returned.value shouldBe baseline.value
            returned.inputKind shouldBe baseline.inputKind
            returned.alias shouldBe baseline.alias
            returned.initialAbsent shouldBe baseline.initialAbsent
        }
        val original = written.catalog.releases.associateBy { it.key to it.version }
        val restored = read.catalog.releases.associateBy { it.key to it.version }
        original.size shouldBe expectedSteps
        restored.keys shouldBe original.keys
        original.forEach { (identity, release) ->
            withClue(identity) {
                restored.getValue(identity) shouldBe release
                canonicalReleaseEntry(restored.getValue(identity).authored) shouldBe canonicalReleaseEntry(release.authored)
            }
        }
        println("Compared ${original.size} stored release steps")
        return read
    }

    private fun importEngineCatalog(): EngineFixture =
        EngineFixture().also { fixture ->
            val outcome = engine(fixture.catalog, fixture.registry, ConfigurationSnapshotProvider()).initialize()
            check(outcome is ConfigurationOutcome.Applied && outcome.imported) { "first import outcome: $outcome" }
        }

    /** Changes only the recorded absence of [key] on a fresh import. The engine must see what the row says, not what its value implies. */
    private fun refuseChangedAbsence(
        key: String,
        recorded: Boolean,
    ): JsonNode {
        val fixture = importEngineCatalog()
        val control = ConfigurationSnapshotProvider()
        val loaded = engine(fixture.catalog, fixture.registry, control).initialize() as ConfigurationOutcome.Applied
        control.capture() shouldBe loaded.snapshot
        owner.update(
            "UPDATE public.system_config_revisions SET origins_json = jsonb_set(origins_json, ARRAY[?, 'initial_absent'], to_jsonb(?))",
            key,
            recorded,
        ) shouldBe 1
        val origins = owner.queryForObject("SELECT origins_json FROM public.system_config_revisions", String::class.java)
        val stored = mapper.readTree(origins)[key]
        stored.properties().map { it.key }.toSet() shouldBe setOf("value", "input_kind", "alias", "initial_absent")
        stored["alias"].isNull shouldBe true
        stored["initial_absent"].booleanValue() shouldBe recorded
        val before = facts()
        val provider = ConfigurationSnapshotProvider()
        engine(fixture.catalog, fixture.registry, provider).initialize() shouldBe
            ConfigurationOutcome.Refused(ConfigurationReason.MISSING_MANAGED_VALUE, key)
        provider.capture() shouldBe null
        facts() shouldBe before
        return stored
    }

    private fun engine(
        catalog: SettingsCatalog,
        registry: SettingsAdapterRegistry,
        provider: ConfigurationSnapshotProvider,
    ): ConfigurationEngine {
        val dataSource = SharedPostgres.dataSource()
        return ConfigurationEngine(
            catalog,
            registry,
            MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource)),
            provider,
            { FirstRunInputs() },
            UUID::randomUUID,
            { metadataConfigurationTime(dataSource) },
            ConfigurationChangeNotifier.NONE,
        )
    }

    private fun facts(): Map<String, Any?> =
        owner.queryForMap(
            """
            SELECT (SELECT count(*) FROM public.system_config_revisions) AS revisions,
                (SELECT count(*) FROM public.system_config_audit) AS audits,
                (SELECT count(*) FROM public.system_config_settings) AS entries,
                generation, head_revision, first_run, initialized_at
            FROM public.system_config_state
            """.trimIndent(),
        )

    private val owner get() = SharedPostgres.ownerJdbc
    private val mapper = ObjectMapper()
}
