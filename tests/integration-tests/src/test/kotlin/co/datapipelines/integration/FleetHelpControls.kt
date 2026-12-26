package co.datapipelines.integration

import co.datapipelines.application.configuration.SettingAdapter
import co.datapipelines.application.configuration.SettingsAdapterRegistry
import co.datapipelines.application.configuration.SettingsCatalog
import co.datapipelines.web.configuration.ActivityWindow
import co.datapipelines.web.ui.DocsCatalogSource
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import org.springframework.context.Lifecycle
import org.springframework.context.support.GenericApplicationContext
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy

/** Test-only barriers after real reader captures and real document preparation. */
internal class FleetHelpControls(
    options: List<String>,
) {
    private val release = FleetHelpRelease.entries.firstOrNull { it.option in options }
    private val web = FleetGate("web-help")
    private val mcp = FleetGate("mcp-help")
    private val preparation = FleetGate("prepare-documents")
    val gates = if (release == null) emptyList() else listOf(web, mcp, preparation)

    init {
        if ("fail-first-documents" in options) preparation.fail(true)
    }

    fun catalog(
        context: GenericApplicationContext,
        window: () -> ActivityWindow?,
    ): Pair<SettingsAdapterRegistry, SettingsCatalog>? = release?.catalog(context, window)

    fun decorate(
        bean: Any,
        name: String,
    ): Any =
        when {
            release == null -> {
                bean
            }

            bean is DocsCatalogSource -> {
                DocsCatalogSource { bean.capture().also { web.pass() } }
            }

            name == "installedManualPreparation" -> {
                gated(bean, "co.datapipelines.web.ui.InstalledManualPreparation", "render", preparation)
            }

            name == "docSetSource" -> {
                gated(bean, "co.datapipelines.mcp.docs.DocSetSource", "capture", mcp)
            }

            else -> {
                bean
            }
        }

    fun command(
        command: List<String>,
        context: GenericApplicationContext,
    ): JsonNode? =
        when (command.first()) {
            "stop-help-subscription" -> {
                val subscription = context.getBean("configurationHintListenerContainer") as Lifecycle
                subscription.stop()
                JSON.createObjectNode().put("running", subscription.isRunning)
            }

            "private-help-value-bound" -> {
                val adapter = context.getBean(FleetHelpRelease.PRIVATE_KEY, SettingAdapter::class.java)
                JSON.createObjectNode().put("matches", adapter.readBack() == FleetHelpRelease.PRIVATE_VALUE)
            }

            else -> {
                null
            }
        }

    // The booted child links the MCP types. The test overlay needs only the public interface methods.
    private fun gated(
        delegate: Any,
        interfaceName: String,
        methodName: String,
        gate: FleetGate,
    ): Any {
        val source = delegate.javaClass.interfaces.single { it.name == interfaceName }
        return Proxy.newProxyInstance(source.classLoader, arrayOf(source)) { _, method, args ->
            val result =
                try {
                    method.invoke(delegate, *args.orEmpty())
                } catch (failure: InvocationTargetException) {
                    throw failure.targetException
                }
            if (method.name == methodName) gate.pass()
            result
        }
    }

    private companion object {
        val JSON = ObjectMapper()
    }
}
