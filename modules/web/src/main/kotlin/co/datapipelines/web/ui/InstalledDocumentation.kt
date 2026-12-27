package co.datapipelines.web.ui

import co.datapipelines.application.configuration.ConfigurationAdmissionDecision
import co.datapipelines.application.configuration.ConfigurationParticipant
import co.datapipelines.application.configuration.ConfigurationSnapshot
import co.datapipelines.application.configuration.ConfigurationUnavailableException
import co.datapipelines.application.configuration.SettingsCatalogLoader
import co.datapipelines.application.configuration.SettingsProjection
import co.datapipelines.application.configuration.SettingsReferenceRenderer
import co.datapipelines.mcp.docs.DocRenderer
import co.datapipelines.mcp.docs.DocSet
import co.datapipelines.mcp.docs.DocSetSource
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.web.server.ResponseStatusException

/** The website documentation view captured by one request. */
fun interface DocsCatalogSource {
    fun capture(): DocsCatalog
}

/** Builds the manual for a public projection alongside the independently prepared website document. */
fun interface InstalledManualPreparation {
    fun render(fields: List<Map<String, Any>>): DocSet
}

/** Joins both renderers in the single configuration publication. The read-side beans defer access to the coordinator. */
@Configuration(proxyBeanMethods = false)
class InstalledDocumentation {
    @Bean
    fun documentationParticipant(manual: InstalledManualPreparation): ConfigurationParticipant =
        DocumentPreparation(manual, DocsCatalog(javaClass.classLoader))

    @Bean
    fun installedManualPreparation(renderer: DocRenderer): InstalledManualPreparation {
        val fixedManual by lazy(renderer::render)
        return InstalledManualPreparation { fields -> renderer.withConfiguration(fixedManual, fields) }
    }

    @Bean
    fun docsCatalogSource(configuration: ObjectProvider<ConfigurationAdmissionDecision>): DocsCatalogSource =
        DocsCatalogSource { view(configuration).website }

    @Bean
    fun docSetSource(configuration: ObjectProvider<ConfigurationAdmissionDecision>): DocSetSource =
        DocSetSource { view(configuration).manual }

    private fun view(configuration: ObjectProvider<ConfigurationAdmissionDecision>): DocumentationView =
        configuration.getObject().reference().view(ID) as DocumentationView

    private data class DocumentationView(
        val website: DocsCatalog,
        val manual: DocSet,
    )

    private class DocumentPreparation(
        private val manual: InstalledManualPreparation,
        private val website: DocsCatalog,
    ) : ConfigurationParticipant {
        override val id: String = ID
        private val release = SettingsCatalogLoader.loadPackagedReference()

        override fun prepare(candidate: ConfigurationSnapshot): Any {
            val fields = SettingsProjection.forInstalledHelp(candidate.target.catalog, release)
            return DocumentationView(
                website.withConfiguration(fields) { SettingsReferenceRenderer.render(release, fields, it) },
                manual.render(fields),
            )
        }
    }

    companion object {
        /** Stable publication slot for both prepared representations. */
        const val ID = "public-documentation"
    }
}

/** Defaults to no-store before admission and before the handler classifies a successful response. */
internal inline fun <T> captureDocumentation(
    response: HttpServletResponse,
    capture: () -> T,
): T {
    response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store")
    return try {
        capture()
    } catch (failure: ConfigurationUnavailableException) {
        throw ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, failure.message, failure)
    }
}
