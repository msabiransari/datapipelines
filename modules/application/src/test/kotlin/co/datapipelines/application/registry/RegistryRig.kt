package co.datapipelines.application.registry

import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.business.BusinessScenario
import co.datapipelines.application.business.BusinessTestBed
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.FenceTarget
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** A fence as stored: its epoch and whether it is closed; null epoch when no row exists. */
internal data class FenceRead(
    val epoch: Long?,
    val closed: Boolean,
)

/**
 * The registry services of both sides over one [BusinessTestBed], built twice: with the active transition façade a
 * verified runtime supplies, and with the inactive form production declares today (#1293 round 2, R2-D3). Also a stub
 * issuer that can be made to fail, the super administrator a System command needs, and reads of the rows every row of
 * the brief inspects.
 */
internal class RegistryRig(
    val bed: BusinessTestBed = BusinessTestBed.shared,
) : AutoCloseable {
    val biz = BusinessScenario(bed)
    val callers = RegistryCallers(biz)
    val mapper = ObjectMapper()
    val jdbc = JdbcTemplate(bed.dataSource)
    private val named = NamedParameterJdbcTemplate(bed.dataSource)
    val providerRepo = AuthProviderRepository(jdbc, mapper)
    val registryRepo = BusinessProviderRegistryRepository(jdbc)
    val digester = RegistryRequestDigester(ByteArray(DIGEST_KEY_BYTES) { (it + 7).toByte() })

    /** The discovery endpoint can answer 500, with discovery and key-set requests counted independently. */
    val issuerFails = AtomicBoolean(false)
    val issuerRequests = AtomicInteger(0)
    val issuerJwksRequests = AtomicInteger(0)

    @Volatile var onIssuerRequest: () -> Unit = {}
    private val issuer: HttpServer = startIssuer()
    val issuerBase = "http://127.0.0.1:${issuer.address.port}"
    private val httpClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)

    init {
        ensureUserAndMfaTables()
    }

    val system: SystemAuthProviderService = systemOver(bed.authority)
    val inactiveSystem: SystemAuthProviderService = systemOver(bed.inactiveAuthority)
    val business: BusinessAuthRegistryService = businessOver(bed.authority)
    val inactiveBusiness: BusinessAuthRegistryService = businessOver(bed.inactiveAuthority)

    fun systemOver(authority: AuthorityTransitionRuntime) =
        SystemAuthProviderService(
            repository = providerRepo,
            userRepository = UserRepository(named),
            mfaRepository = MfaRepository(named),
            metadata =
                SystemProviderMetadataDeps(
                    authProperties = AuthProperties(baseUrl = "https://dp.example.com", local = AuthProperties.Local(enabled = true)),
                    metadataHttpClient = httpClient,
                    secretSealer = SEALER,
                    objectMapper = mapper,
                ),
            transactionManager = bed.transactionManager,
            authority = authority,
            digester = digester,
        )

    /** [trustedOrigins] are the operator's configured key-set and native-redirect origins (R5-D5); none by default. */
    fun businessOver(
        authority: AuthorityTransitionRuntime,
        trustedOrigins: BusinessTrustedOrigins = BusinessTrustedOrigins(),
    ) = BusinessAuthRegistryService(
        authProviderRepo = providerRepo,
        installationRepo = bed.repositories.installation,
        identityRepo = bed.repositories.identity,
        registryRepo = registryRepo,
        metadataHttpClient = httpClient,
        objectMapper = mapper,
        transactionManager = bed.transactionManager,
        authority = authority,
        access = bed.runtime.registryAccess,
        digester = digester,
        trustedOrigins = trustedOrigins,
    )

    fun reset() {
        bed.reset()
        bed.migrator.execute("TRUNCATE public.users CASCADE")
        bed.controlled.clear()
        issuerFails.set(false)
        issuerRequests.set(0)
        issuerJwksRequests.set(0)
        onIssuerRequest = {}
    }

    override fun close() {
        issuer.stop(0)
    }

    // ---- System -----------------------------------------------------------------------------------------------------

    fun superAdmin(): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        bed.migrator.update(
            "INSERT INTO public.users (id, email, display_name, is_admin, is_active, kind) VALUES (?, ?, 'Admin', TRUE, TRUE, 'human')",
            id,
            "admin-$id@example.com",
        )
        bed.migrator.update("INSERT INTO public.member_authenticators (member_id, status, epoch) VALUES (?, 'ACTIVE', 1)", id)
        return AuthenticatedPrincipal(
            userId = id,
            email = "admin-$id@example.com",
            displayName = "Admin",
            authMethod = AuthMethod.OIDC,
            superAdmin = true,
            mfaEpoch = 1,
        )
    }

    fun createProvider(
        admin: AuthenticatedPrincipal,
        registrationId: String = "corp-${UUID.randomUUID().toString().take(8)}",
    ): ProviderView =
        system
            .createProvider(
                admin,
                ProviderCreateCommand(
                    registrationId = registrationId,
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    displayName = "Corp",
                    issuerUri = "$issuerBase/corp",
                    clientId = "dp-client",
                    clientSecret = "dp-secret",
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            .value

    /** The provider row's state, revision and update time, as the brief's "byte-identical" asks. */
    fun providerRow(id: UUID): String =
        bed.migrator.queryForObject(
            "SELECT state || '|' || system_enabled || '|' || revision || '|' || updated_at FROM public.auth_providers WHERE id = ?",
            String::class.java,
            id,
        ) ?: "absent"

    fun registryRevision(): Long =
        bed.migrator.queryForObject("SELECT registry_revision FROM public.auth_registry_state", Long::class.java) ?: -1L

    // ---- shared reads -----------------------------------------------------------------------------------------------

    fun fence(target: FenceTarget): FenceRead {
        val rows =
            bed.migrator.queryForList(
                "SELECT epoch, closed FROM public.write_fences WHERE fence_key = ?",
                bed.digests.fenceKey(target).bytes(),
            )
        return rows.singleOrNull()?.let { FenceRead((it["epoch"] as Number).toLong(), it["closed"] as Boolean) } ?: FenceRead(null, false)
    }

    fun count(
        table: String,
        where: String = "TRUE",
        vararg args: Any,
    ): Long = bed.migrator.queryForObject("SELECT count(*) FROM $table WHERE $where", Long::class.java, *args) ?: 0L

    fun text(
        sql: String,
        vararg args: Any,
    ): String? = bed.migrator.queryForList(sql, String::class.java, *args).singleOrNull()

    private fun ensureUserAndMfaTables() {
        bed.migrator.execute(
            """
            ALTER TABLE public.users
                ADD COLUMN IF NOT EXISTS email TEXT,
                ADD COLUMN IF NOT EXISTS display_name TEXT,
                ADD COLUMN IF NOT EXISTS is_admin BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS is_active BOOLEAN NOT NULL DEFAULT TRUE,
                ADD COLUMN IF NOT EXISTS kind TEXT NOT NULL DEFAULT 'human',
                ADD COLUMN IF NOT EXISTS password_hash TEXT,
                ADD COLUMN IF NOT EXISTS must_change_password BOOLEAN NOT NULL DEFAULT FALSE,
                ADD COLUMN IF NOT EXISTS created_at TIMESTAMPTZ NOT NULL DEFAULT NOW(),
                ADD COLUMN IF NOT EXISTS updated_at TIMESTAMPTZ NOT NULL DEFAULT NOW();
            CREATE TABLE IF NOT EXISTS public.member_authenticators (
                member_id UUID PRIMARY KEY REFERENCES public.users(id) ON DELETE CASCADE,
                status TEXT NOT NULL,
                epoch INT NOT NULL DEFAULT 1
            );
            GRANT SELECT, INSERT, UPDATE, DELETE ON public.users, public.member_authenticators TO dp_runtime;
            """.trimIndent(),
        )
    }

    private fun startIssuer(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/corp/.well-known/openid-configuration") { ex ->
            issuerRequests.incrementAndGet()
            onIssuerRequest()
            val failing = issuerFails.get()
            val body =
                if (failing) {
                    "{}".toByteArray()
                } else {
                    """
                    {"issuer":"$base/corp","authorization_endpoint":"$base/corp/auth","token_endpoint":"$base/corp/token",
                     "userinfo_endpoint":"$base/corp/userinfo","jwks_uri":"$base/corp/jwks"}
                    """.trimIndent().toByteArray()
                }
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(if (failing) HTTP_ERROR else HTTP_OK, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/corp/jwks") { ex ->
            issuerJwksRequests.incrementAndGet()
            val body = """{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(HTTP_OK, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }

    companion object {
        private const val DIGEST_KEY_BYTES = 32
        private const val HTTP_OK = 200
        private const val HTTP_ERROR = 500

        val SEALER =
            object : SecretSealer {
                override fun seal(
                    plaintext: String,
                    aad: String,
                ): ByteArray = "v1:$aad:$plaintext".toByteArray()

                override fun open(
                    sealed: ByteArray,
                    aad: String,
                ): String = String(sealed).removePrefix("v1:$aad:")

                override fun currentKeyVersion(): Int = 1
            }

        /** The seeded provider every Business test binds to. */
        val SEEDED_PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
    }
}
