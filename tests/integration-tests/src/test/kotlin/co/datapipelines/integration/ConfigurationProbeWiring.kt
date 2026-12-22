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
import org.springframework.core.env.EnumerablePropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.env.SystemEnvironmentPropertySource
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Supplier

internal const val CONFIGURATION_TEST_KEY = "datapipelines.fixture.window-days"
internal const val UPGRADE_TEST_KEY = "test.window-days"
internal const val UPGRADE_NOTE_KEY = "test.window-note"
internal const val CONFIGURATION_TEST_ALIAS = "DP_TEST_WINDOW"
internal const val CONFIGURATION_ACTIVITY_ALIAS = "DATAPIPELINES_UI_ACTIVELY_DEVELOPED_DAYS"

internal class ConfigurationBootInputs(
    variables: Map<String, Any> = emptyMap(),
    val properties: Map<String, String> = emptyMap(),
    countedKey: String = CONFIGURATION_TEST_KEY,
    beforeRead: () -> Unit = {},
) {
    constructor(text: String?, beforeRead: () -> Unit = {}) : this(
        text?.let { mapOf(CONFIGURATION_TEST_ALIAS to it) }.orEmpty(),
        if (text == null) emptyMap() else mapOf(CONFIGURATION_TEST_KEY to "\${DP_TEST_WINDOW:11}"),
        beforeRead = beforeRead,
    )

    val calls = AtomicInteger()
    private val environment = SystemEnvironmentPropertySource("configuration-test-systemEnvironment", variables)
    private val counter =
        object : EnumerablePropertySource<Unit>("configuration-test-supplier-counter", Unit) {
            override fun getPropertyNames(): Array<String> = emptyArray()

            override fun getProperty(name: String): Any? {
                if (name == countedKey) {
                    calls.incrementAndGet()
                    beforeRead()
                }
                return null
            }
        }

    fun install(sources: MutablePropertySources) {
        sources.addFirst(environment)
        sources.addFirst(counter)
    }
}

internal data class ConfigurationFirstRead(
    val head: ConfigurationHead,
    val value: Any?,
)

internal enum class ConfigurationTestSetting(
    val key: String,
    val type: SettingType,
    val boundType: Class<*>,
    val resource: String,
) {
    WINDOW(CONFIGURATION_TEST_KEY, SettingType.INTEGER, Int::class.javaObjectType, "/configuration/bootstrap-catalog.yml"),
    MODE("datapipelines.fixture.mode", SettingType.STRING, String::class.java, "/configuration/bootstrap-mode-catalog.yml"),
    ACTIVITY(
        "datapipelines.ui.actively-developed-days",
        SettingType.INTEGER,
        Int::class.javaObjectType,
        "/configuration/bootstrap-activity-catalog.yml",
    ),
    UPGRADE(UPGRADE_TEST_KEY, SettingType.INTEGER, Int::class.javaObjectType, "/upgrade/window-history.yml"),
}

internal fun bootstrapTestRegistry(setting: ConfigurationTestSetting = ConfigurationTestSetting.WINDOW): SettingsAdapterRegistry {
    val adapter =
        object : SettingAdapter<Any> {
            override val settingId: String = setting.key

            override fun validate(candidate: JsonNode): List<String> = emptyList()

            override fun snapshot(candidate: JsonNode): Any =
                IsolatedConfigurationBinder.bind(settingId, setting.type, candidate, setting.boundType)

            override fun activate(snapshot: Any) = Unit

            override fun readBack(): Any? = null
        }
    return SettingsAdapterRegistry(listOf(adapter))
}

internal fun installBootstrapFixture(
    context: GenericApplicationContext,
    nextVersion: Boolean = false,
    setting: ConfigurationTestSetting = ConfigurationTestSetting.WINDOW,
) {
    val registry = bootstrapTestRegistry(setting)
    val bytes = requireNotNull(ConfigurationFirstRead::class.java.getResourceAsStream(setting.resource)).use { it.readBytes() }
    val catalog = SettingsCatalogLoader(registry).load(if (nextVersion) nextFixtureRelease(bytes) else bytes)
    context.registerBean("configurationTestCatalog", SettingsCatalog::class.java, Supplier { catalog }, { it.isPrimary = true })
    context.registerBean("configurationTestAdapters", SettingsAdapterRegistry::class.java, Supplier { registry }, { it.isPrimary = true })
    context.registerBean(
        ConfigurationFirstRead::class.java,
        Supplier {
            val snapshot = requireNotNull(context.getBean(ConfigurationSnapshotProvider::class.java).capture())
            ConfigurationFirstRead(snapshot.target.id, setting.boundType.cast(requireNotNull(snapshot.bound(setting.key))))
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
