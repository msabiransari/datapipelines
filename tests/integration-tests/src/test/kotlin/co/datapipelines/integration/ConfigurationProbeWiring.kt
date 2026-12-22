package co.datapipelines.integration

import co.datapipelines.application.configuration.ConfigurationHead
import co.datapipelines.application.configuration.ConfigurationSnapshotProvider
import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingType
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.web.configuration.IsolatedConfigurationBinder
import com.fasterxml.jackson.databind.JsonNode
import org.springframework.context.support.GenericApplicationContext
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

internal const val CONFIGURATION_TEST_KEY = "datapipelines.fixture.window-days"
internal const val CONFIGURATION_TEST_ALIAS = "DP_TEST_WINDOW"

internal class ConfigurationBootInputs(
    text: String? = null,
    beforeRead: () -> Unit = {},
) {
    val calls = AtomicInteger()
    val source =
        object : SystemEnvironmentPropertySource(
            "configuration-test-environment",
            text?.let { mapOf(CONFIGURATION_TEST_ALIAS to it) }.orEmpty(),
        ) {
            override fun getProperty(name: String): Any? {
                if (name == CONFIGURATION_TEST_ALIAS) {
                    calls.incrementAndGet()
                    beforeRead()
                }
                return super.getProperty(name)
            }
        }
}

internal data class ConfigurationFirstRead(
    val head: ConfigurationHead,
    val window: Int,
)

internal fun bootstrapTestRegistry(): SettingsAdapterRegistry {
    val adapter =
        object : SettingAdapter<Int> {
            override val settingId: String = CONFIGURATION_TEST_KEY

            override fun validate(candidate: JsonNode): List<String> = emptyList()

            override fun snapshot(candidate: JsonNode): Int =
                IsolatedConfigurationBinder.bind(settingId, SettingType.INTEGER, candidate, Int::class.javaObjectType)

            override fun activate(snapshot: Int) = Unit

            override fun readBack(): Int? = null
        }
    return SettingsAdapterRegistry(listOf(adapter))
}

internal fun installBootstrapFixture(
    context: GenericApplicationContext,
    nextVersion: Boolean = false,
) {
    val registry = bootstrapTestRegistry()
    val bytes =
        requireNotNull(ConfigurationFirstRead::class.java.getResourceAsStream("/configuration/bootstrap-catalog.yml"))
            .use { it.readBytes() }
    val catalog = SettingsCatalogLoader(registry).load(if (nextVersion) nextFixtureRelease(bytes) else bytes)
    context.registerBean("configurationTestCatalog", SettingsCatalog::class.java, Supplier { catalog }, { it.isPrimary = true })
    context.registerBean("configurationTestAdapters", SettingsAdapterRegistry::class.java, Supplier { registry }, { it.isPrimary = true })
    context.registerBean(
        ConfigurationFirstRead::class.java,
        Supplier {
            val snapshot = requireNotNull(context.getBean(ConfigurationSnapshotProvider::class.java).capture())
            ConfigurationFirstRead(snapshot.target.id, snapshot.bound(CONFIGURATION_TEST_KEY) as Int)
        },
    )
}

private fun nextFixtureRelease(bytes: ByteArray): ByteArray =
    (
        bytes.decodeToString() +
            """
            - key: $CONFIGURATION_TEST_KEY
              version: 2
              policy: VALUE_ONLY
              minimum_reader_version: 1
              value: 7
            """.trimIndent().prependIndent("  ") + "\n"
    ).encodeToByteArray()
