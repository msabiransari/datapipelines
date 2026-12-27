package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.OidcDiscoveryStub
import co.datapipelines.SharedPostgres
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import java.net.InetSocketAddress
import java.net.URI

internal class SeveralOriginsStartupTest : ProviderUpgradeStartupBed() {
    @Test
    fun `fresh installation refuses an unapproved endpoint and boots after correction`() {
        val url = SharedPostgres.scratchDatabase("origins_fresh")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        SplitProvider().use { provider ->
            val failure = shouldThrow<Exception> { start(url, business = false, provider, approved = false) }
            val messages = generateSequence<Throwable>(failure) { it.cause }.joinToString { it.message.orEmpty() }
            messages shouldContain "is not allowlisted"
            messages shouldContain "approved-origins"
            start(url, business = false, provider, approved = true)
            verifyImport(url, provider)
        }
    }

    @Test
    fun `Business upgrade imports both providers with separate approvals before backfill`() {
        val url = prepared("origins_upgrade", listOf(issuerX))
        SplitProvider().use { provider ->
            start(url, business = true, provider, approved = true)
            verifyImport(url, provider)
        }
    }

    private fun start(
        url: String,
        business: Boolean,
        provider: SplitProvider,
        approved: Boolean,
    ) {
        val prefix = "--datapipelines.auth.oidc.providers[1]"
        val config =
            settings(url, business) +
                listOf(
                    "$prefix.name=split",
                    "$prefix.client-id=split-client",
                    "$prefix.client-secret=stub-secret",
                    "$prefix.issuer-uri=${provider.issuer}",
                    "$prefix.display-name=Split",
                )
        val origins = if (approved) arrayOf("$prefix.approved-origins=${provider.extras.joinToString(",")}") else emptyArray()
        SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*config, *origins).close()
    }

    private fun verifyImport(
        url: String,
        provider: SplitProvider,
    ) {
        val db = owner(url)
        count(db, "public.auth_providers") shouldBe 2L
        val expected = mapOf(issuerX to listOf(stub.issuer), provider.issuer to (provider.extras + provider.issuer).sorted())
        expected.forEach { (issuer, origins) ->
            db.queryForList(
                """
                SELECT jsonb_array_elements_text(p.approved_origins_json)
                FROM public.auth_providers p
                JOIN public.auth_provider_namespaces n ON n.provider_id = p.id AND n.provider_revision = p.revision
                WHERE p.issuer_uri = ? AND p.metadata_expires_at > now() AND n.state = 'VERIFIED'
                """.trimIndent(),
                String::class.java,
                issuer,
            ) shouldBe origins
        }
    }
}

/** Reuse the startup bed's key server implementation on a separate origin from discovery. */
private class SplitProvider : AutoCloseable {
    private val endpoints = List(3) { OidcDiscoveryStub() }
    val extras = endpoints.map { it.issuer }
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val issuer = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/.well-known/openid-configuration") { exchange ->
            val bytes =
                """
                {"issuer":"$issuer","authorization_endpoint":"$issuer/auth","token_endpoint":"${extras[0]}/token",
                "jwks_uri":"${extras[1]}/protocol/openid-connect/certs","userinfo_endpoint":"${extras[2]}/info"}
                """.trimIndent().toByteArray()
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
    }

    override fun close() {
        server.stop(0)
        endpoints.forEach { it.close() }
    }
}
