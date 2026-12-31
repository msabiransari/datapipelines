package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.boot.context.properties.bind.PropertySourcesPlaceholdersResolver
import org.springframework.boot.context.properties.source.ConfigurationPropertySources
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.core.env.MapPropertySource
import org.springframework.core.env.MutablePropertySources
import org.springframework.core.io.FileSystemResource

/** Bind the deployed list without inheriting credentials or overrides from the build host. */
class ShippedGoogleProviderOriginsTest {
    private val http = ProviderMetadataHttpClient(ObjectMapper())

    private fun google(value: String? = null): Set<String> {
        val sources = MutablePropertySources()
        if (value != null) sources.addFirst(MapPropertySource("override", mapOf("DATAPIPELINES_AUTH_GOOGLE_APPROVED_ORIGINS" to value)))
        val yaml = FileSystemResource(RepoFiles.file("modules/app/src/main/resources/application.yml"))
        YamlPropertySourceLoader().load("application", yaml).forEach(sources::addLast)
        val providers =
            Binder(ConfigurationPropertySources.from(sources), PropertySourcesPlaceholdersResolver(sources))
                .bind("datapipelines.auth.oidc.providers", Bindable.listOf(AuthProperties.Provider::class.java))
                .get()
        val google = providers.single { it.name == "google" }
        google.issuerUri shouldBe ISSUER
        google.pictureHosts shouldBe listOf("lh3.googleusercontent.com")
        providers.filter { it.name != "google" }.forEach { it.approvedOrigins shouldBe emptyList<String>() }
        google.approvedOrigins shouldBe (value ?: DEFAULTS).split(',').filter(String::isNotEmpty)
        return google.approvedOrigins.toSet() + http.extractOrigin(google.issuerUri)
    }

    @Test
    fun `Google defaults cover all four discovered endpoints`() {
        val origins = google()
        listOf(AUTHORIZATION, TOKEN, KEYS, INFO).forEach { endpoint ->
            http.validateEndpointUri(endpoint, origins).toString() shouldBe endpoint
        }
    }

    @Test
    fun `an explicit empty list keeps only the issuer`() {
        val origins = google("")
        origins shouldBe setOf(ISSUER)
        shouldThrow<ProviderMetadataException> { http.validateEndpointUri(TOKEN, origins) }.reasonCode shouldBe "origin_not_allowlisted"
    }

    @Test
    fun `a single override replaces the defaults`() {
        val origins = google("https://oauth2.googleapis.com")
        http.validateEndpointUri(TOKEN, origins).toString() shouldBe TOKEN
        shouldThrow<ProviderMetadataException> { http.validateEndpointUri(KEYS, origins) }.reasonCode shouldBe "origin_not_allowlisted"
    }

    private companion object {
        const val ISSUER = "https://accounts.google.com"
        const val AUTHORIZATION = "https://accounts.google.com/o/oauth2/v2/auth"
        const val TOKEN = "https://oauth2.googleapis.com/token"
        const val KEYS = "https://www.googleapis.com/oauth2/v3/certs"
        const val INFO = "https://openidconnect.googleapis.com/v1/userinfo"
        const val DEFAULTS = "https://oauth2.googleapis.com,https://www.googleapis.com,https://openidconnect.googleapis.com"
    }
}
