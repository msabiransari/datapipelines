package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderMetadataRenewal
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * #1411 R9 (application side): after background metadata renewal, past original expiry:
 * - a System-enabled OIDC provider resolves for SYSTEM and BUSINESS with unchanged revisions,
 *   and an entry approval made before renewal still reads ACTIVE (not SUPERSEDED);
 * - a Business-only OIDC provider resolves for BUSINESS while SYSTEM still answers `provider_system_disabled`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderMetadataRenewalBusinessIntegrationTest {
    private val rig = RegistryRig()
    private val bizStub = startSecondIssuer()

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() {
        bizStub.stop(0)
        rig.close()
    }

    @Test
    fun `R9 application - renewed System and Business-only providers resolve past original expiry without superseding approvals`() {
        val admin = rig.superAdmin()
        val sysProvider = rig.createProvider(admin, "sys-biz")
        val approval = rig.entries.approve(admin, sysProvider.id, "https://app.example", "https://app.example/cb")
        val bizIssuer = "http://127.0.0.1:${bizStub.address.port}/biz"
        val bizCreated =
            rig.system
                .createProvider(
                    admin,
                    ProviderCreateCommand(
                        registrationId = "biz-only",
                        protocol = AuthProviderRow.PROTOCOL_OIDC,
                        displayName = "Biz Only",
                        issuerUri = bizIssuer,
                        clientId = "biz-client",
                        clientSecret = "biz-secret",
                        systemEnabled = false,
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                .value

        val initialExpiry =
            requireNotNull(rig.providerRepo.findProviderById(sysProvider.id)?.metadataExpiresAt)
        val now = AtomicReference(initialExpiry.minus(Duration.ofHours(10)))
        val registry = JdbcProviderRegistry(rig.providerRepo, clock = now::get)

        val sysBefore = registry.resolve(RegistrySide.SYSTEM, sysProvider.id).shouldBeInstanceOf<ProviderResolution.Resolved>().provider
        val bizBefore = registry.resolve(RegistrySide.BUSINESS, sysProvider.id).shouldBeInstanceOf<ProviderResolution.Resolved>().provider

        val http = ProviderMetadataHttpClient(objectMapper = rig.mapper, allowLoopbackHttp = true, clock = now::get)
        val renewal = ProviderMetadataRenewal(rig.providerRepo, http, rig.bed.transactionManager, clock = now::get)
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(2, 2, 0, 0)

        // Advance past the original expiry (initialExpiry + 1 h).
        now.set(initialExpiry.plus(Duration.ofHours(1)))

        val sysAfter = registry.resolve(RegistrySide.SYSTEM, sysProvider.id).shouldBeInstanceOf<ProviderResolution.Resolved>().provider
        val bizAfter = registry.resolve(RegistrySide.BUSINESS, sysProvider.id).shouldBeInstanceOf<ProviderResolution.Resolved>().provider
        sysAfter.revisions shouldBe sysBefore.revisions
        bizAfter.revisions shouldBe bizBefore.revisions

        val approvals =
            rig.system
                .listEntryApprovals(admin, sysProvider.id, cursor = null)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryPage<EntryApprovalView>>>()
                .value.items
        approvals.single { it.approvalId == approval.approvalId }.state shouldBe EntryStates.ACTIVE

        // Business-only row resolves for BUSINESS while SYSTEM still answers provider_system_disabled.
        registry.resolve(RegistrySide.BUSINESS, bizCreated.id).shouldBeInstanceOf<ProviderResolution.Resolved>()
        val sysDenied = registry.resolve(RegistrySide.SYSTEM, bizCreated.id).shouldBeInstanceOf<ProviderResolution.Denied>()
        sysDenied.reason shouldBe "provider_system_disabled"
    }

    private fun startSecondIssuer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/biz/.well-known/openid-configuration") { ex ->
            val bytes =
                """
                {"issuer":"$base/biz","authorization_endpoint":"$base/biz/auth","token_endpoint":"$base/biz/token",
                 "userinfo_endpoint":"$base/biz/userinfo","jwks_uri":"$base/biz/jwks"}
                """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/biz/jwks") { ex ->
            val bytes = """{"keys":[{"kty":"RSA","kid":"biz-1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        return server
    }
}
