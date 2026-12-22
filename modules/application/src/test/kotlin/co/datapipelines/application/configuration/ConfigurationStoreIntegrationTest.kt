package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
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
        roundTrip(fixture.catalog, fixture.registry, 8)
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
    ) {
        val dataSource = SharedPostgres.dataSource()
        val store = MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource))
        val provider = ConfigurationSnapshotProvider()
        val engine =
            ConfigurationEngine(
                catalog,
                registry,
                store,
                provider,
                { FirstRunInputs() },
                UUID::randomUUID,
                { metadataConfigurationTime(dataSource) },
            )
        val result = engine.initialize()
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
        }
        val original = written.catalog.releases.associateBy { it.key to it.version }
        val restored = read.catalog.releases.associateBy { it.key to it.version }
        original.size shouldBe expectedSteps
        restored.keys shouldBe original.keys
        original.forEach { (identity, release) ->
            withClue(identity) { restored.getValue(identity) shouldBe release }
        }
        println("Compared ${original.size} stored release steps")
    }
}
