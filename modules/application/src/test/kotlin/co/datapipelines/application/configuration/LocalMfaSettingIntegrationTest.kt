package co.datapipelines.application.configuration

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.configurationstore.MetadataConfigurationStore
import co.datapipelines.application.configurationstore.metadataConfigurationTime
import com.fasterxml.jackson.databind.node.BooleanNode
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.util.UUID

/**
 * #1417, row R11: `datapipelines.auth.mfa.required` belongs to the deployment, so the stored configuration never holds it. An
 * import ignores a value for it, an edit of it is refused, and a value planted in the stored revision stops the start.
 */
class LocalMfaSettingIntegrationTest {
    private val shipped = SettingsCatalogLoader(CatalogFixture.packagedAdapters).loadPackaged()

    @BeforeEach
    fun reset() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE public.system_config_state, public.system_config_revisions, public.system_config_settings CASCADE",
        )
        SharedPostgres.ownerJdbc.execute("INSERT INTO public.system_config_state (singleton_key, first_run) VALUES (1, TRUE)")
    }

    @Test
    fun `the first import ignores a deployment value for the key`() {
        val value = ResolvedConfigurationInput(BooleanNode.FALSE, ConfigurationInputKind.ENVIRONMENT, ALIAS)

        val outcome = engine(FirstRunInputs(values = mapOf(KEY to value))).initialize()

        val target = outcome.shouldBeInstanceOf<ConfigurationOutcome.Applied>().snapshot.target
        target.values.keys shouldNotContain KEY
        target.origins.keys shouldNotContain KEY
        checkNotNull(target.catalog.find(KEY))
            .definition.shape.default
            .shouldBeInstanceOf<SettingDefault.Derived>()
    }

    @Test
    fun `an edit of the key is refused and writes nothing`() {
        val engine = engine()
        val head =
            engine
                .initialize()
                .shouldBeInstanceOf<ConfigurationOutcome.Applied>()
                .snapshot.target.id

        val refused = engine.save(head, listOf(ConfigurationEdit.Set(KEY, BooleanNode.FALSE)))

        refused shouldBe ConfigurationOutcome.Refused(ConfigurationReason.READ_ONLY, KEY)
        revisions() shouldBe 1
    }

    @Test
    fun `a value planted in the stored revision is never read and the start is refused`() {
        engine().initialize().shouldBeInstanceOf<ConfigurationOutcome.Applied>()
        SharedPostgres.ownerJdbc.update(
            "UPDATE public.system_config_revisions SET values_json = jsonb_set(values_json, ARRAY[?], 'false'::jsonb)",
            KEY,
        ) shouldBe 1

        engine().initialize().shouldBeInstanceOf<ConfigurationOutcome.Refused>().reason shouldBe ConfigurationReason.INVALID_STATE
    }

    private fun revisions(): Int? =
        SharedPostgres.ownerJdbc.queryForObject("SELECT count(*) FROM public.system_config_revisions", Int::class.java)

    private fun engine(inputs: FirstRunInputs = FirstRunInputs()): ConfigurationEngine {
        val dataSource = SharedPostgres.dataSource()
        return ConfigurationEngine(
            shipped,
            CatalogFixture.packagedAdapters,
            MetadataConfigurationStore(dataSource, DataSourceTransactionManager(dataSource)),
            ConfigurationSnapshotProvider(),
            { inputs },
            UUID::randomUUID,
            { metadataConfigurationTime(dataSource) },
            ConfigurationChangeNotifier.NONE,
        )
    }

    private companion object {
        const val KEY = "datapipelines.auth.mfa.required"
        const val ALIAS = "DATAPIPELINES_AUTH_MFA_REQUIRED"
    }
}
