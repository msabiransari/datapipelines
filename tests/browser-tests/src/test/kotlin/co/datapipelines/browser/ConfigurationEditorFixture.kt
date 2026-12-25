package co.datapipelines.browser

import org.springframework.beans.factory.support.RootBeanDefinition
import org.springframework.context.ApplicationContextInitializer
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import java.lang.reflect.Proxy
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/** The real loader and adapter port, accessed through the browser suite's app runtime classpath. */
internal object ConfigurationEditorFixture {
    private const val PACKAGE = "co.datapipelines.application.configuration."
    private const val ACTIVITY = "datapipelines.ui.actively-developed-days"
    private const val ENTRY = "  - key: "
    const val EXTRA = "datapipelines.fixture.unfamiliar"
    const val REVISED = "Changed explanation for the editor."
    private val CONTROLS = listOf("window-days", "enabled", "wait-seconds", "stance", "note")

    /** The entries that this catalog marks editable beside the activity window, one of each type and one of no known ID. */
    val EDITABLE = CONTROLS.map { "datapipelines.fixture.$it" } + EXTRA
    const val LITERAL = "<img src=x onerror=alert(1)>"

    private fun type(name: String): Class<*> = Class.forName(PACKAGE + name)

    fun initializer(revised: Boolean): ApplicationContextInitializer<ConfigurableApplicationContext> =
        ApplicationContextInitializer { context ->
            val source = resource("/catalog-types.yml")
            val entries =
                source
                    .substringAfter("settings:\n")
                    .split(ENTRY)
                    .drop(1)
                    .map { it.trimEnd() }
            val editable =
                entries
                    .filter { it.substringBefore('\n').substringAfterLast('.') in CONTROLS }
                    .map(::eligible)
            val extra = editable.first().replace("datapipelines.fixture.window-days", EXTRA).replace("FIXTURE_WINDOW_DAYS", "EDITOR_EXTRA")
            val shipped = resource("/config/settings.yml")
            val activity = shipped.substringAfter(ENTRY + ACTIVITY).substringBefore("\n\n")
            val consumer = Class.forName("co.datapipelines.web.configuration.ActivityWindow")
            val adapter =
                Class
                    .forName("co.datapipelines.web.configuration.ActivityWindowAdapter")
                    .constructors
                    .single()
                    .newInstance({ context.getBeanProvider(consumer).ifAvailable })
            val managed = editable + extra
            val registry =
                type("SettingsAdapterRegistry")
                    .getConstructor(List::class.java)
                    .newInstance(managed.map { fixtureAdapter(it.substringBefore('\n')) } + adapter)
            val loader = type("SettingsCatalogLoader").getConstructor(type("SettingsAdapterRegistry")).newInstance(registry)
            val definitions =
                listOf(entries.first(), entries.single { "access-token" in it.substringBefore('\n') }, ACTIVITY + activity) + managed
            val release =
                if (revised) {
                    val updated =
                        (ACTIVITY + activity)
                            .replace("    version: 1", "    version: 2")
                            .replace("    policy: BOTH", "    policy: DEFINITION_ONLY")
                            .replace(Regex("    example_help: .*"), "    example_help: $REVISED")
                    definitions + updated
                } else {
                    definitions
                }
            val text = "settings:\n" + release.joinToString("\n\n") { ENTRY + it } + "\n"
            val catalog = loader.javaClass.getMethod("load", ByteArray::class.java).invoke(loader, text.toByteArray())
            register(context, "SettingsAdapterRegistry", registry)
            register(context, "SettingsCatalog", catalog)
        }

    private fun resource(path: String): String =
        requireNotNull(ConfigurationEditorFixture::class.java.getResourceAsStream(path)).use { it.readBytes().decodeToString() }

    private fun eligible(entry: String): String {
        val block =
            entry
                .replace("policy: DEFINITION_ONLY", "policy: BOTH")
                .replace(Regex("    scope: .*"), "    scope: installation")
                .replace(Regex("    owner: .*"), "    owner: database")
                .replace(Regex("    change_via: .*"), "    change_via: configuration")
                .replace(Regex("    apply_mode: .*"), "    apply_mode: next_request")
                .replace(Regex("    instructions: .*"), "")
                .replace(Regex("    dependencies: .*"), "")
                .replace("example_help: Shows a greeting.", "example_help: '$LITERAL'")
        return block
            .replace(
                Regex("(?s)    default:\n.*?    minimum_reader_version:"),
                "    default: {kind: literal, value: relaxed}\n    minimum_reader_version:",
            ).trimEnd()
    }

    private fun fixtureAdapter(id: String): Any {
        val port = type("SettingAdapter")
        val actual = AtomicReference<Any>()
        return Proxy.newProxyInstance(port.classLoader, arrayOf(port)) { proxy, method, args ->
            when (method.name) {
                "getSettingId", "toString" -> id
                "hashCode" -> id.hashCode()
                "equals" -> proxy === args[0]
                "validate" -> emptyList<String>()
                "snapshot", "encode" -> args[0]
                "activate" -> actual.set(args[0])
                "readBack" -> actual.get()
                else -> error("Unexpected adapter operation: ${method.name}")
            }
        }
    }

    private fun register(
        context: ConfigurableApplicationContext,
        name: String,
        instance: Any,
    ) {
        val definition = RootBeanDefinition(type(name))
        definition.instanceSupplier = Supplier { instance }
        definition.isPrimary = true
        (context as GenericApplicationContext).registerBeanDefinition("editor$name", definition)
    }
}
