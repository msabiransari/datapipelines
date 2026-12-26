package co.datapipelines.config

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.net.JarURLConnection
import java.util.jar.JarFile

/**
 * Runs the packaged settings catalog loader and manual renderer from this module's runtime classpath. `app` has no project
 * edge to `application`, so the calls are reflective. A missing resource, class or method fails the probe.
 */
internal object SettingsCatalogProbe {
    private const val PACKAGE = "co.datapipelines.application.configuration"
    const val RESOURCE = "config/settings.yml"

    /** Keeps a decimal as written, so a default of `0.10` is compared as `0.10` and not as `0.1`. */
    private val JSON =
        ObjectMapper()
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
            .configure(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES, false)

    /** One descriptor of the catalog's public projection, read as JSON. */
    data class Setting(
        val key: String,
        val aliases: List<String>,
        val default: JsonNode,
        val editable: Boolean,
        val changeVia: String,
    )

    /** The catalog resource's bytes and the number of entries with its name in the JAR that supplied it. */
    fun packaged(): Pair<ByteArray, Int> {
        val urls = javaClass.classLoader.getResources(RESOURCE).toList()
        val url = checkNotNull(urls.singleOrNull()) { "$RESOURCE is on the classpath ${urls.size} times, not once" }
        val connection = checkNotNull(url.openConnection() as? JarURLConnection) { "$RESOURCE does not come from a JAR but from $url" }
        val entries = JarFile(connection.jarFileURL.path).use { jar -> jar.entries().toList().count { it.name.endsWith("settings.yml") } }
        return url.readBytes() to entries
    }

    /** Loads [bytes] with the real loader, and with one adapter for each ID in [adapters]. */
    fun load(
        bytes: ByteArray,
        adapters: List<String> = emptyList(),
    ): Any {
        val port = type("SettingAdapter")
        val registrations =
            adapters.map { id ->
                Proxy.newProxyInstance(port.classLoader, arrayOf(port)) { _, method, _ -> answer(method.name, id) }
            }
        val registry = invoke { type("SettingsAdapterRegistry").getConstructor(List::class.java).newInstance(registrations) }
        val loader = type("SettingsCatalogLoader").getConstructor(type("SettingsAdapterRegistry")).newInstance(registry)
        return invoke { loader.javaClass.getMethod("load", ByteArray::class.java).invoke(loader, bytes) }
    }

    fun settings(catalog: Any): List<Setting> {
        val projection = type("SettingsProjection").getField("INSTANCE").get(null)
        val projected = invoke { projection.javaClass.getMethod("of", type("SettingsCatalog")).invoke(projection, catalog) }
        return JSON.valueToTree<JsonNode>(projected).map { node ->
            Setting(
                key = node.get("key").textValue(),
                aliases = node.get("aliases").map { it.textValue() },
                default = node.get("default"),
                editable = node.get("ui_editable").booleanValue(),
                changeVia = node.get("change_via").textValue(),
            )
        }
    }

    fun render(
        catalog: Any,
        document: String,
    ): String {
        val renderer = type("SettingsReferenceRenderer").getField("INSTANCE").get(null)
        val render = renderer.javaClass.getMethod("render", type("SettingsCatalog"), String::class.java)
        return invoke { render.invoke(renderer, catalog, document) } as String
    }

    private fun answer(
        method: String,
        id: String,
    ): Any = if (method == "getSettingId") id else error("The loader called $method on an adapter")

    private fun type(name: String): Class<*> = Class.forName("$PACKAGE.$name")

    private fun invoke(call: () -> Any?): Any =
        try {
            checkNotNull(call())
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
}
