package co.datapipelines.web.ui

import co.datapipelines.pages.HtmxRuntimeProvider
import co.datapipelines.pages.RuntimeAsset
import java.security.MessageDigest

/**
 * Web's single htmx distribution as the Pages runtime asset (#1347, implementation record line 75): the verified bytes
 * of the one packaged `static/vendor/htmx/htmx.min.js` and their SHA-256. P7 wires it to the site asset handler at
 * the runtime digest path; Pages components receive only the selected URL. Web keeps no second copy.
 */
class PagesHtmxRuntime(
    private val loader: ClassLoader = PagesHtmxRuntime::class.java.classLoader,
) : HtmxRuntimeProvider {
    private val asset: RuntimeAsset by lazy { load() }

    override fun runtime(): RuntimeAsset = asset

    private fun load(): RuntimeAsset {
        val bytes =
            loader.getResourceAsStream(RESOURCE)?.use { it.readBytes() }
                ?: error("The packaged htmx runtime $RESOURCE is missing")
        check(bytes.isNotEmpty()) { "The packaged htmx runtime $RESOURCE is empty" }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        return RuntimeAsset(bytes, digest)
    }

    companion object {
        /** The classpath resource of Web's one htmx file. */
        const val RESOURCE: String = "static/vendor/htmx/htmx.min.js"
    }
}
