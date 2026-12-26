package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.net.InetSocketAddress
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

class ConfigImportSeveralOriginsIntegrationTest {
    private val mapper = ObjectMapper()
    private val sealer = TestMfaSupport.sealer
    private val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)
    private lateinit var jdbc: JdbcTemplate
    private lateinit var ds: DriverManagerDataSource
    private lateinit var providerRepo: AuthProviderRepository

    @BeforeEach
    fun initSchema() {
        val scratch = SharedPostgres.scratchDatabase("several_origins")
        MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
        ds = DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password)
        jdbc = JdbcTemplate(ds)

        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val bizV1 =
            MetadataLogins.migration(File(root, "modules/app/src/main/resources/db/business-auth/V1__business_metadata.sql").readText())
        val bizV2 =
            MetadataLogins.migration(
                File(root, "modules/app/src/main/resources/db/business-auth/V2__business_provider_registry.sql").readText(),
            )
        val bizV3 =
            MetadataLogins.migration(
                File(root, "modules/app/src/main/resources/db/business-auth/V3__business_shared_login_directory.sql").readText(),
            )
        val reconcile =
            File(root, "modules/app/src/main/resources/db/reconciliation/V78__shared_login_directory_reconcile.sql").readText()
        DriverManager.getConnection(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE SCHEMA IF NOT EXISTS business_auth")
                RepoFiles.MIGRATION_PATHS.forEach { path -> stmt.execute(MetadataLogins.migration(RepoFiles.read(path))) }
                stmt.execute(bizV1)
                stmt.execute(bizV2)
                stmt.execute(bizV3)
                stmt.execute(reconcile)
            }
        }
        providerRepo = AuthProviderRepository(jdbc, mapper)
    }

    private fun runImport(vararg entries: AuthProperties.Provider): AuthProviderConfigImporter.ImportSummary {
        val props = AuthProperties(baseUrl = "https://dp.example.com", oidc = AuthProperties.Oidc(providers = entries.toList()))
        return AuthProviderConfigImporter(providerRepo, props, http, sealer, mapper, DataSourceTransactionManager(ds))
            .importOnceOrCheckDrift()
    }

    @Test
    fun `pre-change import digest stays stable without extra origins`() {
        val github =
            AuthProperties.Provider(
                name = "github",
                protocol = AuthProperties.Provider.PROTOCOL_OAUTH2,
                clientId = "gh-1",
                clientSecret = "gh-s",
                authorizationUri = "https://github.com/login/oauth/authorize",
                tokenUri = "https://github.com/login/oauth/access_token",
                userInfoUri = "https://api.github.com/user",
                emailsUri = "https://api.github.com/user/emails",
                userNameAttribute = "id",
                scopes = listOf("read:user", "user:email"),
            )
        val corp =
            AuthProperties.Provider(
                name = "corp",
                clientId = "c-1",
                clientSecret = "s-1",
                issuerUri = "https://idp.example.test/realms/corp",
            )
        providerRepo.markConfigImported("62b806738b5d47411903b90dceda99f16fe21fd63cd73e258cec5cf31560c2cd")
        val original = runImport(github, corp)
        original.importedCount shouldBe 0
        original.driftDetected shouldBe false
        val changed = corp.copy(approvedOrigins = listOf("https://keys.example.test"))
        runImport(github, changed).driftDetected shouldBe true
        runImport(github.copy(approvedOrigins = changed.approvedOrigins), corp).driftDetected shouldBe true
        countProviders() shouldBe 0
    }

    private fun provider(
        stub: FourOrigins,
        origins: List<String> = stub.extras,
    ) = AuthProperties.Provider(
        name = "corp",
        clientId = "corp-client",
        clientSecret = "test-secret",
        issuerUri = stub.issuer,
        approvedOrigins = origins,
    )

    @Test
    fun `imports four origins once and reports later changes without replacing sign-in metadata`() {
        FourOrigins().use { stub ->
            val entry = provider(stub)
            runImport(entry).importedCount shouldBe 1
            providerRepo.isRegistryInitialized() shouldBe true
            val row = requireNotNull(providerRepo.findProviderByRegistrationId(entry.name))
            row.approvedOrigins shouldBe (stub.extras + stub.issuer).sorted()
            row.tokenUri shouldBe stub.token
            row.jwksUri shouldBe stub.keys
            row.userInfoUri shouldBe stub.info
            checkRegistration(stub, entry)
            http.fetchOidcMetadata(requireNotNull(row.issuerUri), requireNotNull(row.discoveryUri), row.approvedOrigins.toSet())

            val versions = providerRepo.listProviderVersions(row.id)
            versions.size shouldBe 1
            val restart = runImport(entry)
            restart.importedCount shouldBe 0
            restart.driftDetected shouldBe false
            val changed = runImport(entry.copy(approvedOrigins = stub.extras.drop(1)))
            changed.importedCount shouldBe 0
            changed.driftDetected shouldBe true
            providerRepo.findProviderByRegistrationId(entry.name) shouldBe row
            providerRepo.listProviderVersions(row.id) shouldBe versions
        }
    }

    private fun countProviders() = jdbc.queryForObject("SELECT count(*) FROM public.auth_providers", Int::class.java)

    private fun checkEmpty() {
        countProviders() shouldBe 0
        providerRepo.isRegistryInitialized() shouldBe false
    }

    @Test
    fun `each missing approval blocks import before writing and a corrected retry succeeds`() {
        FourOrigins().use { stub ->
            val fields = listOf("token_endpoint", "jwks_uri", "userinfo_endpoint")
            stub.extras.zip(fields).forEach { (missing, field) ->
                val failure = shouldThrow<ProviderMetadataException> { runImport(provider(stub, stub.extras - missing)) }
                failure.reasonCode shouldBe "origin_not_allowlisted"
                failure.message shouldContain "Endpoint '$field' origin '$missing' is not allowlisted"
                failure.message shouldContain "corp"
                failure.message shouldContain "approved-origins"
                checkEmpty()
                stub.keyReads.get() shouldBe 0
            }
            val entry = provider(stub)
            runImport(entry).importedCount shouldBe 1
            stub.keyReads.get() shouldBe 1
            jdbc.queryForObject(
                "SELECT count(*) FROM public.auth_registry_audit WHERE action = 'provider.config_import'",
                Int::class.java,
            ) shouldBe 1
            checkRegistration(stub, entry)
        }
    }

    @Test
    fun `rejects invalid origins and preserves distinct non-default ports`() {
        FourOrigins().use { stub ->
            val host = "http://127.0.0.1"
            shouldThrow<ProviderMetadataException> { runImport(provider(stub, stub.extras + "https://h/path")) }
            checkEmpty()
            listOf(":0", ":", ":65536").forEach { suffix ->
                shouldThrow<IllegalArgumentException> { runImport(provider(stub, stub.extras + "$host$suffix")) }
                checkEmpty()
            }
            val entry = provider(stub, stub.extras + listOf("https://h", "https://h:443", host))
            runImport(entry).importedCount shouldBe 1
            val row = requireNotNull(providerRepo.findProviderByRegistrationId(entry.name))
            row.approvedOrigins shouldBe (stub.extras + listOf(stub.issuer, host, "https://h")).sorted()
            val equivalent = entry.copy(approvedOrigins = row.approvedOrigins.reversed() - stub.issuer)
            runImport(equivalent).driftDetected shouldBe false
        }
    }

    private fun checkRegistration(
        stub: FourOrigins,
        entry: AuthProperties.Provider,
    ) {
        val registrations = RegistryClientRegistrationRepository(providerRepo, sealer)
        val registration = requireNotNull(registrations.findByRegistrationId(entry.name))
        registration.clientSecret shouldBe entry.clientSecret
        registration.redirectUri shouldBe "https://dp.example.com/login/oauth2/code/${entry.name}"
        registration.providerDetails.authorizationUri shouldBe stub.authorization
        registration.providerDetails.tokenUri shouldBe stub.token
        registration.providerDetails.jwkSetUri shouldBe stub.keys
        registration.providerDetails.userInfoEndpoint.uri shouldBe stub.info
    }
}

private class FourOrigins : AutoCloseable {
    private val servers = List(4) { HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0) }
    private val addresses = servers.map { "http://127.0.0.1:${it.address.port}" }
    val issuer = addresses.first()
    val extras = addresses.drop(1)
    val authorization = "$issuer/auth"
    val token = "${extras[0]}/token"
    val keys = "${extras[1]}/keys"
    val info = "${extras[2]}/info"
    val keyReads = AtomicInteger()

    init {
        servers.first().createContext("/.well-known/openid-configuration") { exchange ->
            exchange.json(
                """
                {"issuer":"$issuer","authorization_endpoint":"$authorization","token_endpoint":"$token",
                "jwks_uri":"$keys","userinfo_endpoint":"$info"}
                """.trimIndent(),
            )
        }
        servers[2].createContext("/keys") { exchange ->
            keyReads.incrementAndGet()
            exchange.json("""{"keys":[{"kty":"RSA","kid":"stub","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}""")
        }
        servers.forEach { it.start() }
    }

    private fun HttpExchange.json(body: String) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(200, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    override fun close() = servers.forEach { it.stop(0) }
}
