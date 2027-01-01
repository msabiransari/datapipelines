package co.datapipelines.integration

import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingType
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.web.configuration.ActivitySetting
import co.datapipelines.web.configuration.ActivityWindow
import co.datapipelines.web.configuration.ActivityWindowAdapter
import co.datapipelines.web.configuration.IsolatedConfigurationBinder
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import org.springframework.context.support.GenericApplicationContext
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/** Module-local releases for the real child server, extending the same authored first steps in order. */
internal enum class FleetHelpRelease(
    val option: String,
) {
    FIRST("help-first"),
    HELP("help-second"),
    NEXT_HELP("help-third"),
    DEFAULT("help-default"),
    ADDITIVE("help-additive"),
    PUBLIC("help-public"),
    ;

    fun catalog(
        context: GenericApplicationContext,
        window: () -> ActivityWindow?,
    ): Pair<SettingsAdapterRegistry, SettingsCatalog> {
        val prior = FleetCatalog.EDITABLE.load(FleetCatalog.EDITABLE.registry(window))
        val adapters =
            mutableListOf<SettingAdapter<*>>(
                ActivityWindowAdapter(window),
                managed(context, DEFAULT_KEY, SettingType.INTEGER, Int::class.javaObjectType),
            )
        val authored = JSON.createArrayNode()
        prior.releases.forEach { authored.add(it.authored.deepCopy<JsonNode>()) }
        val activity = authored.single { it.path("key").asText() == ActivitySetting.KEY } as ObjectNode
        activity.put("example_help", OLD_HELP_TEXT)
        val baseline = activity.deepCopy()
        baseline.put("key", DEFAULT_KEY).put("category", "Configuration delivery tests")
        baseline.put("label", "Test value").put("example", OLD_DEFAULT).put("example_help", "Default control.")
        baseline.putArray("aliases")
        (baseline.path("default") as ObjectNode).put("value", OLD_DEFAULT)
        authored.add(baseline)
        when (this) {
            FIRST -> {}

            HELP -> {
                changeHelp(authored, activity, 2, 8, HELP_TEXT)
            }

            NEXT_HELP -> {
                changeHelp(authored, activity, 2, 8, HELP_TEXT)
                changeHelp(authored, activity, 3, 9, NEXT_HELP_TEXT)
            }

            DEFAULT -> {
                val changed = definitionOnly(baseline, 2)
                (changed.path("default") as ObjectNode).put("value", NEW_DEFAULT)
                authored.add(changed)
            }

            ADDITIVE -> {
                val added = baseline.deepCopy().put("key", ADDED_KEY).put("value", ADDITIVE_SEED)
                added.put("example", ADDITIVE_SEED).put("example_help", ADDITIVE_TEXT)
                authored.add(added)
                adapters.add(managed(context, ADDED_KEY, SettingType.INTEGER, Int::class.javaObjectType))
            }

            PUBLIC -> {
                addPublicProbes(authored)
                adapters.add(managed(context, PRIVATE_KEY, SettingType.STRING, String::class.java))
            }
        }
        val registry = SettingsAdapterRegistry(adapters)
        val document = JSON.createObjectNode()
        document.set<ArrayNode>("settings", authored)
        val bytes = JSON.writeValueAsBytes(document)
        return registry to SettingsCatalogLoader(registry).load(bytes)
    }

    private fun <T : Any> managed(
        context: GenericApplicationContext,
        key: String,
        type: SettingType,
        target: Class<T>,
    ): SettingAdapter<T> {
        val adapter = ManagedValue(key, type, target)
        context.registerBean(key, SettingAdapter::class.java, Supplier { adapter })
        return adapter
    }

    private fun addPublicProbes(authored: ArrayNode) {
        val packaged = SettingsCatalogLoader.loadPackagedReference()
        val text =
            packaged.releases
                .single { it.key == PUBLIC_KEY }
                .authored
                .deepCopy<ObjectNode>()
        text.put("example", PUBLIC_EXAMPLE)
        text.put("description", "Render the probe `left|right` and [the deployment guide](deployment.md) together.")
        authored.add(text)
        val enum =
            packaged.releases
                .single { it.key == ENUM_KEY }
                .authored
                .deepCopy<ObjectNode>()
        (enum.path("constraints").path("choices") as ArrayNode).add(ODD_CHOICE)
        authored.add(enum)
        val privateSetting = authored.single { it.path("key").asText() == DEFAULT_KEY }.deepCopy<ObjectNode>()
        privateSetting.put("key", PRIVATE_KEY).put("type", "string").put("example", "sample")
        privateSetting.put("example_help", "A public sample.").remove("unit")
        privateSetting.putObject("constraints").put("min_length", 1).put("max_length", 120)
        privateSetting.putObject("default").put("kind", "literal").put("value", "deployment default")
        privateSetting.putArray("aliases").add(PRIVATE_ALIAS)
        authored.add(privateSetting)
        val deploymentMarker = privateSetting.deepCopy()
        deploymentMarker
            .put("key", DEPLOYMENT_MARKER_KEY)
            .put("policy", "DEFINITION_ONLY")
            .put("owner", "deployment")
            .put("change_via", "deployment")
            .put("apply_mode", "restart")
            .put("instructions", "Set in deployment and restart.")
        deploymentMarker.putArray("aliases").add(DEPLOYMENT_MARKER_ALIAS)
        authored.add(deploymentMarker)
    }

    private fun definitionOnly(
        prior: JsonNode,
        version: Int,
    ): ObjectNode = prior.deepCopy<ObjectNode>().put("version", version).put("policy", "DEFINITION_ONLY")

    private fun changeHelp(
        authored: ArrayNode,
        prior: JsonNode,
        version: Int,
        example: Int,
        help: String,
    ) {
        authored.add(definitionOnly(prior, version).put("example", example).put("example_help", help))
    }

    private class ManagedValue<T : Any>(
        override val settingId: String,
        private val type: SettingType,
        private val target: Class<T>,
    ) : SettingAdapter<T> {
        private val actual = AtomicReference<T>()

        override fun validate(candidate: JsonNode): List<String> = emptyList()

        override fun snapshot(candidate: JsonNode): T = IsolatedConfigurationBinder.bind(settingId, type, candidate, target)

        override fun activate(snapshot: T) = actual.set(snapshot)

        override fun readBack(): T? = actual.get()
    }

    companion object {
        const val OLD_HELP_TEXT = "A draft edited 10 days ago counts with a 14-day window and drops out with a 7-day window."
        const val HELP_TEXT = "The installed help now describes an eight-day example."
        const val NEXT_HELP_TEXT = "The installed help now describes a nine-day example."
        const val DEFAULT_KEY = "datapipelines.fixture.help-default"
        const val OLD_DEFAULT = 17
        const val NEW_DEFAULT = 23
        const val ADDED_KEY = "datapipelines.fixture.additional-help"
        const val ADDITIVE_SEED = 5
        const val ADDITIVE_TEXT = "An additional installed setting with a complete example."
        const val PUBLIC_KEY = "datapipelines.auth.base-url"
        const val ENUM_KEY = "datapipelines.observability.logging.format"
        const val PUBLIC_EXAMPLE = "<script>example_probe</script> [inert](javascript:example_probe) \${script_pool_size}"
        const val ODD_CHOICE = "literal`choice"
        const val PRIVATE_KEY = "datapipelines.fixture.private-observation"
        const val PRIVATE_ALIAS = "DP_FLEET_PRIVATE_OBSERVATION"
        const val PRIVATE_VALUE = "only-in-the-help-fixture-live-input-1364"
        const val DEPLOYMENT_MARKER_KEY = "datapipelines.fixture.deployment-marker"
        const val DEPLOYMENT_MARKER_ALIAS = "DP_FLEET_DEPLOYMENT_MARKER"
        const val DEPLOYMENT_MARKER_VALUE = "runtime-only-deployment-probe-1430"
        private val JSON = ObjectMapper()
    }
}
