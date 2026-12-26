package co.datapipelines.integration

import co.datapipelines.application.registry.ProviderRevokeCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthException
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginMethod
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
        assertLastMethodKept { insertProvider("idp-b", expired = true) }
    }

    /** #1337 r14 N2: nobody can sign in through B while its namespace is not verified at its revision. */
    @Test
    fun `P9 - with local sign-in off, a B without a verified namespace does not let A be disabled or revoked`() {
        assertLastMethodKept {
            insertProvider("idp-b", expired = false, namespace = "QUARANTINED")
            insertProvider("idp-c", expired = false, namespace = null)
        }
    }

    private fun assertLastMethodKept(others: () -> Unit) {
        val props = AuthProperties(baseUrl = "http://localhost:8080", local = AuthProperties.Local(enabled = false))
        withTwoReplicas(props) { r1, _ ->
            val admin = RegistryContractFixtures.seedSuperAdmin(harness)
            others()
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

    /**
     * A second active, System-enabled OIDC provider at revision 1; its metadata expired a minute ago or valid for an hour,
     * with its namespace row in the state [namespace], or without one when null.
     */
    private fun insertProvider(
        registration: String,
        expired: Boolean,
        namespace: String? = "VERIFIED",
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
        namespace?.let { state ->
            harness.migrator.update(
                "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                    "subject_rule_id, evidence_revision, state) VALUES (?, 1, 'oidc_issuer', ?, 'oidc:sub:v1', 'rev:1', ?)",
                id,
                "https://$registration.example",
                state,
            )
        }
        return id
    }

    private fun session(
        jwt: JwtService,
        user: User,
        pin: ProviderPin,
    ): String {
        val now = Instant.now().epochSecond
        return jwt.issue(
            user,
            null,
            LoginMethod.OIDC,
            now,
            1,
            now,
            providerId = pin.id,
            providerRevision = pin.revision,
            ceremonyId = E2eSession.openSignIn(harness.migrator, user.id),
        )
    }

    /** Replica 2's real filter; these sessions name a provider and no credential, so no login directory is wired (#1337). */
    private fun sessionFilter(
        jwt: JwtService,
        replica: RegistryContractReplica,
        props: AuthProperties,
    ): Any = SessionFilterProbe.filter(jwt, replica.mfaRepo, props, replica.providerRepo, directory = null)

    private fun present(
        filter: Any,
        session: String,
    ): Pair<AuthenticatedPrincipal?, AuthException?> = SessionFilterProbe.present(filter, session)

    private fun providerState(id: UUID): Map<String, Any?> =
        harness.migrator.queryForMap("SELECT state, revision, revoked_at, system_enabled FROM public.auth_providers WHERE id = ?", id)

    private fun transitions(): Long =
        requireNotNull(harness.migrator.queryForObject("SELECT count(*) FROM public.write_transitions", Long::class.java))

    private companion object {
        val P: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val HTTP_CONFLICT = 409
        const val MINUTES_VALID = 60
    }
}
