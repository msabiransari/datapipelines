package co.datapipelines.integration

import co.datapipelines.application.registry.ProviderRevokeCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthAttributes
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthException
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.User
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * #1293 round 5, rows P8 and P9 on two replicas of one deployment: a provider disabled on replica 1 ends, on replica 2,
 * exactly the sessions pinned to it (R5-D4); and the last-sign-in-method rule counts only the other providers usable now
 * (R5-D12), so an expired provider does not keep the last usable one changeable.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderPinProviderRegistryContractTest {
    private val contractDb by lazy { SharedE2e.scratchDatabase("provider_pin_contract_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(contractDb) }
    private val encKey by lazy { RegistryContractReplica.newKeyBase64() }
    private val jwtKey = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7 + 1).toByte() })

    @BeforeAll
    fun setupDatabase() = harness.provisionAndMigrate()

    @BeforeEach
    fun resetState() = harness.reset()

    @Test
    fun `P8 - disabling P on replica 1 makes replica 2 refuse the session pinned to P and keep the one pinned to Q`() {
        val props = AuthProperties(baseUrl = "http://localhost:8080", local = AuthProperties.Local(enabled = true))
        withTwoReplicas(props) { r1, r2 ->
            val admin = RegistryContractFixtures.seedSuperAdmin(harness)
            val q = insertProvider("idp-q", expired = false)
            val jwt = JwtService(JwtProperties(jwtKey), props)
            val user = checkNotNull(r2.userRepo.findById(admin.userId))
            val onP = session(jwt, user, ProviderPin(P, 1L))
            val onQ = session(jwt, user, ProviderPin(q, 1L))
            val filter2 = sessionFilter(jwt, r2, props)

            withClue("before") {
                present(filter2, onP).first.shouldNotBeNull().providerPin shouldBe ProviderPin(P, 1L)
                present(filter2, onQ).first.shouldNotBeNull().providerPin shouldBe ProviderPin(q, 1L)
            }
            r1.systemService
                .updateProvider(admin, P, ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()

            withClue("after") {
                val (principal, error) = present(filter2, onP)
                principal.shouldBeNull()
                error.shouldNotBeNull().code shouldBe AuthErrorCodes.SESSION_INVALID
                present(filter2, onQ).first.shouldNotBeNull().providerPin shouldBe ProviderPin(q, 1L)
            }
        }
    }

    @Test
    fun `P9 - with local sign-in off, an expired B does not let A be disabled or revoked`() {
        val props = AuthProperties(baseUrl = "http://localhost:8080", local = AuthProperties.Local(enabled = false))
        withTwoReplicas(props) { r1, _ ->
            val admin = RegistryContractFixtures.seedSuperAdmin(harness)
            insertProvider("idp-b", expired = true)
            val before = providerState(P)
            val outcomes =
                mapOf(
                    "disable" to
                        r1.systemService.updateProvider(admin, P, ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED)),
                    "revoke" to r1.systemService.revokeProvider(admin, P, ProviderRevokeCommand(1L, reason = "p9")),
                )
            outcomes.forEach { (name, outcome) ->
                withClue(name) {
                    outcome.shouldBeRefused(HTTP_CONFLICT, "last_system_auth_method_required")
                    providerState(P) shouldBe before
                    transitions() shouldBe 0L
                }
            }
        }
    }

    @Test
    fun `P9 control - with B not expired, disabling A is not refused for the last sign-in method`() {
        val props = AuthProperties(baseUrl = "http://localhost:8080", local = AuthProperties.Local(enabled = false))
        withTwoReplicas(props) { r1, _ ->
            val admin = RegistryContractFixtures.seedSuperAdmin(harness)
            insertProvider("idp-b", expired = false)

            val outcome = r1.systemService.updateProvider(admin, P, ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED))

            outcome.shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>().value.state shouldBe AuthProviderRow.STATE_DISABLED
        }
    }

    private fun <T> withTwoReplicas(
        props: AuthProperties,
        block: (RegistryContractReplica, RegistryContractReplica) -> T,
    ): T =
        harness.onTwoReplicas { b1, b2 ->
            RegistryContractReplica(b1, harness.digests, encKey, props).use { r1 ->
                RegistryContractReplica(b2, harness.digests, encKey, props).use { r2 -> block(r1, r2) }
            }
        }

    /** A second active, System-enabled OIDC provider at revision 1; its metadata expired a minute ago or valid for an hour. */
    private fun insertProvider(
        registration: String,
        expired: Boolean,
    ): UUID {
        val id = UUID.randomUUID()
        harness.migrator.update(
            """
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
                callback_uri, client_id, credential_ref, credential_version, owner_id, current_version, revision,
                metadata_expires_at, created_at, updated_at
            ) VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, ?, ?, ?, ?, ?, 'contract-client', 'contract-cred', 1, 'system', 1, 1,
                      NOW() + (? * INTERVAL '1 minute'), NOW(), NOW())
            """.trimIndent(),
            id,
            registration,
            "Provider $registration",
            "https://$registration.example",
            "https://$registration.example/.well-known/openid-configuration",
            "https://$registration.example/jwks",
            "http://localhost:8080/login/oauth2/code/$registration",
            if (expired) -1 else MINUTES_VALID,
        )
        return id
    }

    private fun session(
        jwt: JwtService,
        user: User,
        pin: ProviderPin,
    ): String {
        val now = Instant.now().epochSecond
        return jwt.issue(user, null, LoginMethod.OIDC, now, 1, now, providerId = pin.id, providerRevision = pin.revision)
    }

    /** Replica 2's `JwtAuthenticationFilter` with its provider repository, built by name for the reason [present] gives. */
    private fun sessionFilter(
        jwt: JwtService,
        replica: RegistryContractReplica,
        props: AuthProperties,
    ): Any {
        val type = Class.forName("co.datapipelines.auth.JwtAuthenticationFilter")
        val constructor = type.constructors.single { it.parameterCount == FILTER_PARAMETERS }
        val clock: () -> Instant = Instant::now
        return constructor.newInstance(
            jwt,
            replica.mfaRepo,
            props,
            ClientAddressResolver(emptyList()),
            clock,
            replica.providerRepo,
            BusinessRequestAuthorizer.NONE,
        )
    }

    /**
     * Runs replica 2's real `JwtAuthenticationFilter` over a request carrying [session] and returns the principal it
     * installed and the error it recorded. `tests/integration-tests` compiles without the servlet and Spring Security APIs
     * (they reach it only at run time through `modules:auth`), and its build file is outside this lane's fence, so the
     * request, the chain and the security context are reached by name.
     */
    private fun present(
        filter: Any,
        session: String,
    ): Pair<AuthenticatedPrincipal?, AuthException?> {
        val holder = Class.forName("org.springframework.security.core.context.SecurityContextHolder")
        holder.getMethod("clearContext").invoke(null)
        val cookieType = Class.forName("jakarta.servlet.http.Cookie")
        val cookies =
            java.lang.reflect.Array
                .newInstance(cookieType, 1)
        val cookie = cookieType.getConstructor(String::class.java, String::class.java).newInstance(SESSION_COOKIE, session)
        java.lang.reflect.Array
            .set(cookies, 0, cookie)
        val request = mock("MockHttpServletRequest", "GET", "/api/v1/whoami")
        request.javaClass.getMethod("setCookies", cookies.javaClass).invoke(request, cookies)
        filter.javaClass
            .getMethod("doFilter", servletType("ServletRequest"), servletType("ServletResponse"), servletType("FilterChain"))
            .invoke(filter, request, mock("MockHttpServletResponse"), mock("MockFilterChain"))
        val context = holder.getMethod("getContext").invoke(null)
        val authentication = context.javaClass.getMethod("getAuthentication").invoke(context)
        val principal = authentication?.let { it.javaClass.getMethod("getPrincipal").invoke(it) } as? AuthenticatedPrincipal
        holder.getMethod("clearContext").invoke(null)
        val error = request.javaClass.getMethod("getAttribute", String::class.java).invoke(request, AuthAttributes.AUTH_ERROR)
        return principal to error as? AuthException
    }

    private fun mock(
        simpleName: String,
        vararg args: String,
    ): Any {
        val type = Class.forName("org.springframework.mock.web.$simpleName")
        return type.getConstructor(*Array(args.size) { String::class.java }).newInstance(*args)
    }

    private fun servletType(simpleName: String): Class<*> = Class.forName("jakarta.servlet.$simpleName")

    private fun providerState(id: UUID): Map<String, Any?> =
        harness.migrator.queryForMap("SELECT state, revision, revoked_at, system_enabled FROM public.auth_providers WHERE id = ?", id)

    private fun transitions(): Long =
        requireNotNull(harness.migrator.queryForObject("SELECT count(*) FROM public.write_transitions", Long::class.java))

    private companion object {
        val P: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val HTTP_CONFLICT = 409
        const val FILTER_PARAMETERS = 7
        const val SESSION_COOKIE = OidcSuccessHandler.SESSION_COOKIE
        const val MINUTES_VALID = 60
    }
}
