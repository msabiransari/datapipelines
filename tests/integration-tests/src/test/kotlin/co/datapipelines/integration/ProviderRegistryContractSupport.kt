package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.registry.BusinessAuthRegistryService
import co.datapipelines.application.registry.ClientRegistryRuntime
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.registry.ProviderRegistryRuntime
import co.datapipelines.application.registry.RegistryRequestDigester
import co.datapipelines.application.registry.SystemAuthProviderService
import co.datapipelines.application.registry.SystemProviderMetadataDeps
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderConfigImporter
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ProviderRegistry
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.time.Duration
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Lightweight, real-PostgreSQL replica of the #1293 registry stack under the least-privilege
 * `dp_runtime` login, with statement counting and its own Hikari pool (no `@SpringBootTest`).
 */
internal class RegistryContractReplica(
    val baseReplica: BusinessContractReplica,
    digests: WriteAdmissionDigests,
    encryptionKeyBase64: String,
    val authProperties: AuthProperties =
        AuthProperties(
            baseUrl = "http://localhost:8080",
            local = AuthProperties.Local(enabled = true),
        ),
    namespaceAdapter: ProviderNamespaceAdapter = ProviderNamespaceAdapter.DEFAULT,
) : AutoCloseable {
    val statements = baseReplica.statements
    val jdbc = baseReplica.jdbc
    private val named = NamedParameterJdbcTemplate(baseReplica.dataSource)
    val txManager = baseReplica.transactionManager
    val mapper = ObjectMapper()
    val sealer: SecretSealer = createAesSealer(mapOf(1 to Base64.getDecoder().decode(encryptionKeyBase64)), activeVersion = 1)
    val metadataClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)
    val providerRepo = AuthProviderRepository(jdbc, mapper)
    val userRepo = UserRepository(named)
    val mfaRepo = MfaRepository(named)
    val businessRegistryRepo = BusinessProviderRegistryRepository(jdbc)
    val providerRegistry: ProviderRegistry = ProviderRegistryRuntime.create(providerRepo).providerRegistry
    private val entryRepo = AuthEntryRepository(jdbc)
    private val businessEntryRepo = BusinessEntryRepository(jdbc)
    val clientRegistry: ClientRegistry =
        ClientRegistryRuntime.create(businessRegistryRepo, EntryRegistryRuntime.create(entryRepo, businessEntryRepo)).clientRegistry

    /** The digest key is the deployment's, so two replicas of one deployment agree on every request digest (R2-D9). */
    private val digester = RegistryRequestDigester(digests.keyPin.bytes())

    val systemService =
        SystemAuthProviderService(
            repository = providerRepo,
            userRepository = userRepo,
            mfaRepository = mfaRepo,
            metadata = SystemProviderMetadataDeps(authProperties, metadataClient, sealer, mapper),
            transactionManager = txManager,
            authority = baseReplica.authority,
            digester = digester,
            sharedLoginDirectory = baseReplica.sharedDirectory,
            namespaceAdapter = namespaceAdapter,
            entryRepository = entryRepo,
        )

    val businessService =
        BusinessAuthRegistryService(
            registryRepo = businessRegistryRepo,
            authProviderRepo = providerRepo,
            installationRepo = baseReplica.repositories.installation,
            identityRepo = baseReplica.repositories.identity,
            metadataHttpClient = metadataClient,
            objectMapper = mapper,
            transactionManager = txManager,
            authority = baseReplica.authority,
            access = baseReplica.runtime.registryAccess,
            digester = digester,
            entryRepository = businessEntryRepo,
            entryApprovals = entryRepo,
        )

    val configImporter =
        AuthProviderConfigImporter(
            repository = providerRepo,
            authProperties = authProperties,
            metadataHttpClient = metadataClient,
            secretSealer = sealer,
            objectMapper = mapper,
            transactionManager = txManager,
        )

    override fun close() {
        // Pool lifecycle is owned by baseReplica.
    }

    companion object {
        fun newKeyBase64(): String = Base64.getEncoder().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })

        fun createAesSealer(
            keysByVersion: Map<Int, ByteArray>,
            activeVersion: Int,
        ): SecretSealer =
            object : SecretSealer {
                private val rng = SecureRandom()

                override fun seal(
                    plaintext: String,
                    aad: String,
                ): ByteArray {
                    val key = keysByVersion.getValue(activeVersion)
                    val nonce = ByteArray(12).also(rng::nextBytes)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                    val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
                    return byteArrayOf(activeVersion.toByte()) + nonce + ct
                }

                override fun open(
                    sealed: ByteArray,
                    aad: String,
                ): String {
                    require(sealed.size > 13) { "Ciphertext truncated" }
                    val version = sealed[0].toInt() and 0xFF
                    val key = requireNotNull(keysByVersion[version]) { "Unknown key version $version" }
                    val nonce = sealed.copyOfRange(1, 13)
                    val ct = sealed.copyOfRange(13, sealed.size)
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
                    cipher.updateAAD(aad.toByteArray(Charsets.UTF_8))
                    return String(cipher.doFinal(ct), Charsets.UTF_8)
                }

                override fun currentKeyVersion(): Int = activeVersion
            }
    }
}

internal object RegistryContractFixtures {
    fun seedSuperAdmin(
        harness: BusinessMetadataContractHarness,
        email: String = "super-${UUID.randomUUID().toString().take(8)}@registry.test",
        mfaEpoch: Int = 1,
    ): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        harness.migrator.update(
            SharedE2e.withHumanDirectory(
                """
                INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind, password_hash)
                VALUES (?, ?, 'Super Admin', 'local', ?, TRUE, TRUE, 'human', '${'$'}argon2id${'$'}v=19${'$'}m=19456,t=2,p=1${'$'}stub')
                """.trimIndent(),
            ),
            id,
            email,
            "local-$id",
        )
        harness.migrator.update(
            """
            INSERT INTO public.member_authenticators (
                member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step, enrolled_at
            ) VALUES (?, 'ACTIVE', ?, ?, 1, 1, NOW())
            """.trimIndent(),
            id,
            mfaEpoch,
            ByteArray(40) { (it + 1).toByte() },
        )
        return AuthenticatedPrincipal(
            userId = id,
            email = email,
            displayName = "Super Admin",
            authMethod = AuthMethod.OIDC,
            superAdmin = true,
            mfaEpoch = mfaEpoch,
        )
    }

    /**
     * The administrator as a live Business caller (#1293 round 2, R2-D7): admitted to the operator client with a session
     * opened under its own assignment, so the service's check of stored rows inside the write finds them. The caller
     * value's permission list stays empty; the service never reads it.
     */
    fun businessAdminCaller(
        biz: BusinessContractScenario,
        adminId: UUID,
    ): BusinessBrowserPrincipal {
        val client = BusinessContractScenario.OPERATOR_CLIENT
        if (biz.number("SELECT count(*) FROM business_auth.clients WHERE id = '$client'") == 0L) {
            biz.applied(BusinessAdminCommand.RegisterClient(client, "operator", BusinessClientKind.BROWSER), adminId)
        }
        val admitted = "SELECT count(*) FROM business_auth.client_admissions WHERE client_id = '$client' AND principal_id = '$adminId'"
        if (biz.number(admitted) == 0L) biz.admitted(adminId, client, adminId)
        val assignment =
            UUID.fromString(
                biz.text("SELECT id::text FROM business_auth.assignments WHERE principal_id = ? AND status = 'ACTIVE'", adminId),
            )
        val sid = UUID.randomUUID()
        biz.approved(BusinessAdminCommand.CreateSession(sid, client, adminId, null, assignment, biz.now().plus(SESSION_LIFE)), adminId)
        val revisions =
            requireNotNull(biz.text("SELECT context_revision || '/' || session_revision FROM business_auth.sessions WHERE sid = ?", sid))
        return BusinessBrowserPrincipal(
            subjectPrincipalId = adminId,
            clientId = client,
            audience = BusinessContractScenario.AUDIENCE,
            sessionId = sid,
            scopeKind = "business",
            tenantId = null,
            contextRevision = revisions.substringBefore('/').toLong(),
            sessionRevision = revisions.substringAfter('/').toLong(),
            pageContextDigestHex = "c".repeat(64),
            correlationId = UUID.randomUUID(),
            grantedPermissions = emptySet(),
        )
    }

    private val SESSION_LIFE: Duration = Duration.ofHours(1)

    fun startMultiIssuerIdp(): MultiIssuerStubIdp = MultiIssuerStubIdp()
}

internal class MultiIssuerStubIdp : AutoCloseable {
    private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    fun issuer(slug: String): String = "$baseUrl/$slug"

    init {
        server.createContext("/") { ex ->
            val path = ex.requestURI.path
            val body =
                when {
                    path.endsWith("/.well-known/openid-configuration") -> {
                        val slug = path.removeSuffix("/.well-known/openid-configuration").trimStart('/')
                        val iss = "$baseUrl/$slug"
                        """
                        {
                          "issuer": "$iss",
                          "authorization_endpoint": "$iss/auth",
                          "token_endpoint": "$iss/token",
                          "userinfo_endpoint": "$iss/userinfo",
                          "jwks_uri": "$iss/jwks"
                        }
                        """.trimIndent()
                    }

                    path.endsWith("/jwks") -> {
                        """{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}"""
                    }

                    else -> {
                        null
                    }
                }
            if (body == null) {
                ex.sendResponseHeaders(404, -1)
                ex.close()
            } else {
                val bytes = body.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
    }

    override fun close() = server.stop(0)
}
