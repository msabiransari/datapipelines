package co.datapipelines.application.registry

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientResolution
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Credential pins of a confidential client (#1293 round 5, K1 and K2; R5-D5, R5-D6): a `public_jwk` pin is parsed into a
 * real public key or refused with no key row; a `managed_jwks` pin is fetched only from an origin the operator lists, its
 * key set must hold the pinned `kid`, and the SHA-256 of the served bytes is stored and returned by `resolve`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ServiceKeyPinRulesIntegrationTest {
    private val rig = RegistryRig()
    private val jwksRequests = AtomicInteger(0)

    @Volatile private var jwksBody = ByteArray(0)
    private var admin: UUID = UUID.randomUUID()
    private val keyServer: HttpServer = startKeyServer()
    private val keyOrigin = "http://127.0.0.1:${keyServer.address.port}"

    @BeforeEach
    fun reset() {
        rig.reset()
        jwksRequests.set(0)
        admin = rig.biz.bootstrapAdmin()
    }

    @AfterAll
    fun close() {
        keyServer.stop(0)
        rig.close()
    }

    @Test
    fun `K1 - four public verification keys are stored, eleven other submissions are refused with no key row`() {
        val accepted =
            mapOf(
                "RSA 2048" to TestJwks.rsa("k"),
                "EC P-256" to TestJwks.ec("k", "P-256"),
                "EC P-384" to TestJwks.ec("k", "P-384"),
                "EC P-521" to TestJwks.ec("k", "P-521"),
            )
        accepted.forEach { (case, jwk) ->
            withClue(case) {
                val pinned = pin(rig.business, publicJwk(jwk)).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                pinned.status shouldBe RegistryCommandOutcome.HTTP_CREATED
                rig.count("business_auth.service_keys", "client_id = ?", pinned.value.mapping.clientId) shouldBe 1L
            }
        }
        val refused = refusedCases()
        refused.forEach { (case, expected) ->
            withClue(case) {
                val client = confidentialClient()
                val rejected = pin(rig.business, publicJwk(expected.first), client).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                rejected.status shouldBe HTTP_BAD_REQUEST
                rejected.reason shouldBe expected.second
                rig.count("business_auth.service_keys", "client_id = ?", client) shouldBe 0L
            }
        }
        withClue("floor: four accepted, eleven refused") {
            accepted.size shouldBe ACCEPTED_FLOOR
            refused.size shouldBe REFUSED_FLOOR
        }
    }

    @Test
    fun `K2 a - with no approved key-set origin the pin is refused before any request reaches the key server`() {
        jwksBody = """{"keys":[${TestJwks.rsa("mk-1")}]}""".toByteArray()
        val client = confidentialClient()
        val rejected =
            pin(rig.business, managed("$keyOrigin/jwks", "mk-1"), client).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        rejected.status shouldBe HTTP_BAD_REQUEST
        rejected.reason shouldBe "managed_jwks_origin_not_approved"
        jwksRequests.get() shouldBe 0
        rig.count("business_auth.service_keys", "client_id = ?", client) shouldBe 0L
    }

    @Test
    fun `K2 b - a listed origin stores the digest of the served bytes and resolve returns it with the key`() {
        jwksBody = """{"keys":[${TestJwks.rsa("mk-1")},${TestJwks.ec("mk-2")}]}""".toByteArray()
        val expectedDigest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(jwksBody))
        val registry = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(managedJwks = setOf(keyOrigin)))
        val operator = rig.callers.live(admin)
        val client = confidentialClient()
        val principal = servicePrincipal()
        val created =
            registry
                .createService(operator, ServiceCreateCmd(client, principal, initialKey = managed("$keyOrigin/jwks", "mk-1", admin)))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
        created.status shouldBe RegistryCommandOutcome.HTTP_CREATED
        jwksRequests.get() shouldBe 1
        rig.text("SELECT managed_jwks_digest FROM business_auth.service_keys WHERE client_id = ?", client) shouldBe expectedDigest
        val admission =
            registry
                .createAdmission(operator, AdmissionCreateCmd(client, principal, AUDIENCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        registry
            .createTenantBinding(operator, TenantBindingCreateCmd(admission.id, "business", null))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val resolved =
            JdbcClientRegistry(rig.registryRepo)
                .resolve(client, AUDIENCE, principal, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Resolved>()
        val key = resolved.admission.serviceKeys.single()
        key.kid shouldBe "mk-1"
        key.managedJwksDigest shouldBe expectedDigest
    }

    @Test
    fun `K2 c - a served set without the pinned kid is refused managed_jwks_kid_missing with no row`() {
        jwksBody = """{"keys":[${TestJwks.rsa("other")}]}""".toByteArray()
        val registry = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(managedJwks = setOf(keyOrigin)))
        val client = confidentialClient()
        val rejected =
            pin(registry, managed("$keyOrigin/jwks", "mk-1"), client).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
        rejected.status shouldBe HTTP_BAD_REQUEST
        rejected.reason shouldBe "managed_jwks_kid_missing"
        jwksRequests.get() shouldBe 1
        rig.count("business_auth.service_keys", "client_id = ?", client) shouldBe 0L
    }

    @Test
    fun `K3 - the owner connection cannot store a managed_jwks row without a digest or a public_jwk row with one`() {
        val client = confidentialClient()
        val digest = "a".repeat(DIGEST_HEX)
        val rows =
            mapOf(
                "managed_jwks, null digest" to arrayOf<Any?>("managed_jwks", null, "$keyOrigin/jwks", null),
                "public_jwk, with a digest" to arrayOf<Any?>("public_jwk", TestJwks.rsa("k3"), null, digest),
            )
        rows.forEach { (case, row) ->
            withClue(case) {
                val failure =
                    shouldThrow<DataIntegrityViolationException> {
                        rig.bed.migrator.update(
                            """
                            INSERT INTO business_auth.service_keys (id, client_id, kid, key_source, public_key_jwk_json,
                                managed_jwks_uri, managed_jwks_digest, owner_principal_id, valid_from, valid_until)
                            VALUES (?, ?, 'k3', ?, ?::jsonb, ?, ?, ?, now(), now() + interval '1 hour')
                            """.trimIndent(),
                            UUID.randomUUID(),
                            client,
                            *row,
                            admin,
                        )
                    }
                failure.message shouldContain "chk_business_service_keys_material"
            }
        }
        rig.count("business_auth.service_keys", "client_id = ?", client) shouldBe 0L
    }

    /** Case → (submitted JWK JSON, refusal). The private-key and off-curve inputs are built from real generated keys. */
    private fun refusedCases(): Map<String, Pair<String, String>> {
        val rsa = TestJwks.rsa("k")
        val invalid = PublicJwkRules.INVALID_PUBLIC_KEY
        return mapOf(
            "RSA with d" to Pair(rsa.dropLast(1) + ""","d":"AQAB"}""", PublicJwkRules.PRIVATE_OR_SYMMETRIC),
            "kty oct" to Pair("""{"kty":"oct","kid":"k","k":"c2VjcmV0LXNlY3JldC1zZWNyZXQ"}""", PublicJwkRules.PRIVATE_OR_SYMMETRIC),
            "RSA 1024" to Pair(TestJwks.rsa("k", bits = RSA_WEAK_BITS), invalid),
            "unknown crv" to Pair(TestJwks.ec("k").replace("\"P-256\"", "\"secp256k1\""), invalid),
            "EC point off its curve" to Pair(offCurve(TestJwks.ec("k")), invalid),
            "missing n" to Pair(rsa.replace(Regex(""""n":"[^"]*","""), ""), invalid),
            "use enc" to Pair(rsa.dropLast(1) + ""","use":"enc"}""", invalid),
            "key_ops sign" to Pair(rsa.dropLast(1) + ""","key_ops":["sign"]}""", invalid),
            "kid differs" to Pair(TestJwks.rsa("another"), invalid),
            "alg HS256" to Pair(rsa.dropLast(1) + ""","alg":"HS256"}""", invalid),
            "JSON array" to Pair("[$rsa]", invalid),
        )
    }

    /** The same `x` with `y + 1`: still in the field, no longer on the curve. */
    private fun offCurve(ec: String): String {
        val y = requireNotNull(Regex(""""y":"([^"]*)"""").find(ec)) { "EC JWK without y" }.groupValues[1]
        val bytes = Base64.getUrlDecoder().decode(y)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1] + 1).toByte()
        return ec.replace(y, Base64.getUrlEncoder().withoutPadding().encodeToString(bytes))
    }

    private fun pin(
        registry: BusinessAuthRegistryService,
        key: (UUID) -> ServiceKeyPinCmd,
        client: UUID? = null,
    ): RegistryCommandOutcome<ServiceProfileView> {
        val target = client ?: confidentialClient()
        return registry.createService(rig.callers.live(admin), ServiceCreateCmd(target, servicePrincipal(), initialKey = key(admin)))
    }

    private fun publicJwk(json: String): (UUID) -> ServiceKeyPinCmd =
        { owner -> keyPin(owner).copy(keySource = "public_jwk", publicKeyJwkJson = json) }

    private fun managed(
        uri: String,
        kid: String,
    ): (UUID) -> ServiceKeyPinCmd = { owner -> managed(uri, kid, owner) }

    private fun managed(
        uri: String,
        kid: String,
        owner: UUID,
    ) = keyPin(owner).copy(kid = kid, keySource = "managed_jwks", managedJwksUri = uri)

    private fun keyPin(owner: UUID) =
        ServiceKeyPinCmd(
            kid = "k",
            keySource = "public_jwk",
            ownerPrincipalId = owner,
            validFrom = rig.biz.now().minusSeconds(60),
            validUntil = rig.biz.now().plusSeconds(3600),
        )

    private fun servicePrincipal(): UUID {
        val principal = UUID.randomUUID()
        rig.biz.applied(BusinessAdminCommand.CreatePrincipal(principal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        return principal
    }

    private fun confidentialClient(): UUID =
        rig.business
            .createClient(
                rig.callers.live(admin),
                ClientCreateCmd("k-${UUID.randomUUID().toString().take(8)}", "keys", "confidential", audiences = listOf(AUDIENCE)),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.id

    private fun startKeyServer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/jwks") { ex ->
            jwksRequests.incrementAndGet()
            val body = jwksBody
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(HTTP_OK, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }

    private companion object {
        const val AUDIENCE = "https://api.example/keys"
        const val HTTP_OK = 200
        const val HTTP_BAD_REQUEST = 400
        const val RSA_WEAK_BITS = 1024
        const val DIGEST_HEX = 64
        const val ACCEPTED_FLOOR = 4
        const val REFUSED_FLOOR = 11
    }
}
