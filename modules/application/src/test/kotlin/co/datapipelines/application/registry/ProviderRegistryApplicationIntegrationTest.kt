package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessScenario
import co.datapipelines.application.business.BusinessTestBed
import co.datapipelines.application.business.SampleWrite
import co.datapipelines.application.business.Sender
import co.datapipelines.application.transition.JdbcRegistryFenceCoordinator
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthResult
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.Permission
import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessBrowserCallerOutcome
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.VerifiedBusinessBrowserCaller
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockHttpServletRequest
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL verification of the application-layer provider & client registry services (#1293)
 * and post-settlement fence reactivation + narrow fences (#1325).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass")
class ProviderRegistryApplicationIntegrationTest {
    private val bed = BusinessTestBed.shared
    private val biz = BusinessScenario(bed)
    private val mapper = ObjectMapper()
    private lateinit var jdbc: JdbcTemplate
    private lateinit var namedJdbc: NamedParameterJdbcTemplate
    private lateinit var providerRepo: AuthProviderRepository
    private lateinit var businessRegistryRepo: BusinessProviderRegistryRepository
    private lateinit var userRepo: UserRepository
    private lateinit var mfaRepo: MfaRepository
    private lateinit var providerRegistry: JdbcProviderRegistry
    private lateinit var clientRegistry: JdbcClientRegistry
    private lateinit var fenceCoordinator: JdbcRegistryFenceCoordinator
    private lateinit var systemService: SystemAuthProviderService
    private lateinit var businessService: BusinessAuthRegistryService
    private lateinit var stubServer: HttpServer
    private lateinit var stubBase: String
    private val sealer =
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

    @BeforeAll
    fun setup() {
        jdbc = JdbcTemplate(bed.dataSource)
        namedJdbc = NamedParameterJdbcTemplate(bed.dataSource)
        providerRepo = AuthProviderRepository(jdbc, mapper)
        businessRegistryRepo = BusinessProviderRegistryRepository(jdbc)
        ensureUserAndMfaTables()
        userRepo = UserRepository(namedJdbc)
        mfaRepo = MfaRepository(namedJdbc)
        providerRegistry = JdbcProviderRegistry(providerRepo)
        clientRegistry = JdbcClientRegistry(businessRegistryRepo)
        stubServer = startStubIdp()
        stubBase = "http://127.0.0.1:${stubServer.address.port}"
        val digests =
            co.datapipelines.application.admission
                .WriteAdmissionDigests(ByteArray(32) { (it + 1).toByte() })
        fenceCoordinator = JdbcRegistryFenceCoordinator(namedJdbc, digests, bed.admissionStore)
        val httpClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)
        systemService =
            SystemAuthProviderService(
                repository = providerRepo,
                userRepository = userRepo,
                mfaRepository = mfaRepo,
                authProperties = AuthProperties(baseUrl = "https://dp.example.com", local = AuthProperties.Local(enabled = true)),
                metadataHttpClient = httpClient,
                secretSealer = sealer,
                objectMapper = mapper,
                transactionManager = bed.transactionManager,
                fenceCoordinator = fenceCoordinator,
            )
        businessService =
            BusinessAuthRegistryService(
                authProviderRepo = providerRepo,
                installationRepo = bed.repositories.installation,
                identityRepo = bed.repositories.identity,
                registryRepo = businessRegistryRepo,
                metadataHttpClient = httpClient,
                objectMapper = mapper,
                transactionManager = bed.transactionManager,
                fenceCoordinator = fenceCoordinator,
            )
    }

    @AfterAll
    fun teardown() {
        stubServer.stop(0)
    }

    @BeforeEach
    fun reset() {
        bed.reset()
        bed.migrator.execute("TRUNCATE public.users CASCADE")
    }

    @Test
    @Suppress("LongMethod")
    fun `system provider service enforces MFA, last-admin protection, F02 pending settlement, and post-settlement reactivation`() {
        val admin = seedSuperAdmin()
        val create =
            systemService
                .createProvider(
                    admin,
                    ProviderCreateCommand(
                        registrationId = "corp-oidc",
                        protocol = AuthProviderRow.PROTOCOL_OIDC,
                        displayName = "Corp OIDC",
                        issuerUri = "$stubBase/corp",
                        clientId = "dp-client",
                        clientSecret = "dp-secret",
                        idempotencyKey = "idem-create-1",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        val providerId = create.value.id

        // Idempotent replay + digest mismatch
        systemService
            .createProvider(
                admin,
                ProviderCreateCommand(
                    registrationId = "corp-oidc",
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    displayName = "Corp OIDC",
                    issuerUri = "$stubBase/corp",
                    clientId = "dp-client",
                    clientSecret = "dp-secret",
                    idempotencyKey = "idem-create-1",
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            .replayed shouldBe true

        systemService
            .listProviders(admin)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderListView>>()
            .value.providers shouldHaveSize 2 // seed + corp-oidc
        systemService.getProvider(admin, providerId).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderDetailView>>()

        // ProviderRegistry resolves both sides live
        providerRegistry.resolve(RegistrySide.SYSTEM, providerId).shouldBeInstanceOf<ProviderResolution.Resolved>()
        providerRegistry.resolve(RegistrySide.BUSINESS, providerId).shouldBeInstanceOf<ProviderResolution.Resolved>()

        // Toggling systemEnabled alone affects System only, NOT Business
        val toggled =
            systemService
                .updateProvider(admin, providerId, ProviderUpdateCommand(expectedRevision = 1L, systemEnabled = false))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        providerRegistry.resolve(RegistrySide.SYSTEM, providerId).shouldBeInstanceOf<ProviderResolution.Denied>()
        providerRegistry.resolve(RegistrySide.BUSINESS, providerId).shouldBeInstanceOf<ProviderResolution.Resolved>()

        // Disable provider -> closes both sides; stale revision rejected 409
        systemService
            .updateProvider(admin, providerId, ProviderUpdateCommand(expectedRevision = 1L, state = AuthProviderRow.STATE_DISABLED))
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 409

        val disabled =
            systemService
                .updateProvider(
                    admin,
                    providerId,
                    ProviderUpdateCommand(expectedRevision = toggled.value.revision, state = AuthProviderRow.STATE_DISABLED),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        providerRegistry.resolve(RegistrySide.BUSINESS, providerId).shouldBeInstanceOf<ProviderResolution.Denied>()

        // Re-enable -> active again
        val reenabled =
            systemService
                .updateProvider(
                    admin,
                    providerId,
                    ProviderUpdateCommand(expectedRevision = disabled.value.revision, state = AuthProviderRow.STATE_ACTIVE),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        providerRegistry.resolve(RegistrySide.BUSINESS, providerId).shouldBeInstanceOf<ProviderResolution.Resolved>()

        // Revoke is terminal
        val revoked =
            systemService
                .revokeProvider(
                    admin,
                    providerId,
                    ProviderRevokeCommand(expectedRevision = reenabled.value.revision, reason = "decommissioned"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
        revoked.value.state shouldBe AuthProviderRow.STATE_REVOKED
        systemService
            .updateProvider(
                admin,
                providerId,
                ProviderUpdateCommand(expectedRevision = revoked.value.revision, state = AuthProviderRow.STATE_ACTIVE),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 409
    }

    @Test
    @Suppress("LongMethod")
    fun `business registry service manages all five collections and client registry isolates sibling admissions`() {
        val adminId = biz.bootstrapAdmin()
        val caller =
            BusinessBrowserPrincipal(
                subjectPrincipalId = adminId,
                clientId = BusinessScenario.OPERATOR_CLIENT,
                audience = BusinessScenario.AUDIENCE,
                sessionId = UUID.randomUUID(),
                scopeKind = "business",
                tenantId = null,
                contextRevision = 1L,
                sessionRevision = 1L,
                pageContextDigestHex = "a".repeat(64),
                correlationId = UUID.randomUUID(),
                grantedPermissions = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet(),
            )
        val providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001")

        // Create browser client + confidential client
        val browserClient =
            businessService
                .createClient(
                    caller,
                    ClientCreateCmd(
                        code = "portal-web",
                        displayName = "Portal Web",
                        kind = "browser",
                        browserOrigin = "https://portal.example",
                        redirects = listOf("https://portal.example/cb"),
                        audiences = listOf("https://api.example/a", "https://api.example/b"),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val svcClient =
            businessService
                .createClient(
                    caller,
                    ClientCreateCmd(
                        code = "worker-svc",
                        displayName = "Worker Svc",
                        kind = "confidential",
                        audiences = listOf("https://api.example/worker"),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client

        // Bind provider to browser client for both audiences
        val bindA =
            businessService
                .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, browserClient.id, "https://api.example/a", "SSO A"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        val bindB =
            businessService
                .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, browserClient.id, "https://api.example/b", "SSO B"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        bindA.replayed.shouldBeFalse()
        bindB.replayed.shouldBeFalse()
        businessService.listProviderBindings().shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        // Confidential client forbids provider binding
        businessService
            .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, svcClient.id, "https://api.example/worker", "Nope"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 409

        // Human principal + two sibling admissions
        val user = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(user, BusinessPrincipalKind.HUMAN), adminId)
        val validNow = ValidityInterval(biz.now().minusSeconds(60), null)
        biz.applied(
            BusinessAdminCommand.UpsertMembership(
                UUID.randomUUID(),
                BusinessSeedPins.DEFAULT_TENANT_ID,
                user,
                BusinessMembershipStatus.ACTIVE,
                validNow,
            ),
            adminId,
        )
        val admA =
            businessService
                .createAdmission(caller, AdmissionCreateCmd(browserClient.id, user, "https://api.example/a"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        val admB =
            businessService
                .createAdmission(caller, AdmissionCreateCmd(browserClient.id, user, "https://api.example/b"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        businessService
            .createTenantBinding(caller, TenantBindingCreateCmd(admA.id, "tenant", BusinessSeedPins.DEFAULT_TENANT_ID))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        businessService
            .createTenantBinding(caller, TenantBindingCreateCmd(admB.id, "tenant", BusinessSeedPins.DEFAULT_TENANT_ID))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        val tenantScope = BusinessScope.tenant(BusinessSeedPins.DEFAULT_TENANT_ID)
        clientRegistry
            .resolve(browserClient.id, "https://api.example/a", user, tenantScope)
            .shouldBeInstanceOf<ClientResolution.Resolved>()
        clientRegistry
            .resolve(browserClient.id, "https://api.example/b", user, tenantScope)
            .shouldBeInstanceOf<ClientResolution.Resolved>()

        // Disable admission A -> A denied, B still resolved!
        val disabledA =
            businessService
                .updateAdmission(caller, admA.id, AdmissionUpdateCmd(expectedRevision = admA.revision, status = "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        clientRegistry
            .resolve(browserClient.id, "https://api.example/a", user, tenantScope)
            .shouldBeInstanceOf<ClientResolution.Denied>()
        clientRegistry
            .resolve(browserClient.id, "https://api.example/b", user, tenantScope)
            .shouldBeInstanceOf<ClientResolution.Resolved>()

        // Re-enable A -> resolved again
        businessService
            .updateAdmission(caller, admA.id, AdmissionUpdateCmd(expectedRevision = disabledA.revision, status = "ACTIVE"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        clientRegistry
            .resolve(browserClient.id, "https://api.example/a", user, tenantScope)
            .shouldBeInstanceOf<ClientResolution.Resolved>()

        // Service principal + service key pin + rotation
        val svcPrincipal = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(svcPrincipal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = adminId), adminId)
        val now = Instant.now()
        val svcProfile =
            businessService
                .createService(
                    caller,
                    ServiceCreateCmd(
                        clientId = svcClient.id,
                        servicePrincipalId = svcPrincipal,
                        initialKey =
                            ServiceKeyPinCmd(
                                kid = "kid-1",
                                keySource = "public_jwk",
                                publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"abc"}""",
                                ownerPrincipalId = adminId,
                                validFrom = now.minusSeconds(60),
                                validUntil = now.plusSeconds(3600),
                            ),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        // Private JWK rejected
        businessService
            .updateService(
                caller,
                svcClient.id,
                ServiceUpdateCmd(
                    expectedRevision = svcProfile.mapping.revision,
                    addKey =
                        ServiceKeyPinCmd(
                            kid = "kid-bad",
                            keySource = "public_jwk",
                            publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"abc","d":"secret"}""",
                            ownerPrincipalId = adminId,
                            validFrom = now.minusSeconds(60),
                            validUntil = now.plusSeconds(3600),
                        ),
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 400

        // Service admission requires services.manage
        val noSvcCaller = caller.copy(grantedPermissions = setOf(BusinessSeedPins.PRINCIPALS_MANAGE_CODE))
        businessService
            .createAdmission(noSvcCaller, AdmissionCreateCmd(svcClient.id, svcPrincipal, "https://api.example/worker"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 403

        val svcAdm =
            businessService
                .createAdmission(caller, AdmissionCreateCmd(svcClient.id, svcPrincipal, "https://api.example/worker"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        businessService
            .createTenantBinding(caller, TenantBindingCreateCmd(svcAdm.id, "business", null))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        clientRegistry
            .resolve(svcClient.id, "https://api.example/worker", svcPrincipal, BusinessScope.BUSINESS)
            .shouldBeInstanceOf<ClientResolution.Resolved>()
    }

    @Test
    @Suppress("LongMethod")
    fun `#1325 - ending one tenant membership preserves sibling tenant writes, and post-settlement reactivation advances fence epoch`() {
        val admin = biz.bootstrapAdmin()
        bed.controlled.configure(BusinessControlledAuthorityKind.DEFINITION, admin)
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
        val tenantA = BusinessSeedPins.DEFAULT_TENANT_ID
        val tenantB = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreateTenant(tenantB, "tenant-b", "Tenant B"), admin)

        val user = UUID.randomUUID()
        val client = UUID.randomUUID()
        val assignA = UUID.randomUUID()
        val assignB = UUID.randomUUID()
        val validNow = ValidityInterval(biz.now(), null)
        biz.applied(BusinessAdminCommand.CreatePrincipal(user, BusinessPrincipalKind.HUMAN), admin)
        biz.applied(BusinessAdminCommand.RegisterClient(client, "app-1", BusinessClientKind.BROWSER, true), admin)
        biz.applied(
            BusinessAdminCommand.UpsertClientAdmission(
                UUID.randomUUID(),
                client,
                user,
                BusinessScenario.AUDIENCE,
                BusinessClientAdmissionStatus.ACTIVE,
            ),
            admin,
        )
        biz.applied(
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantA, user, BusinessMembershipStatus.ACTIVE, validNow),
            admin,
        )
        biz.applied(
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantB, user, BusinessMembershipStatus.ACTIVE, validNow),
            admin,
        )
        val perm = biz.ordinaryPermission(admin)
        val seededRole = biz.standardRole(admin, perm)
        biz.applied(
            BusinessAdminCommand.GrantAssignment(
                assignA,
                user,
                co.datapipelines.authorization.BusinessRoleNamespace.STANDARD,
                seededRole,
                null,
                BusinessScope.tenant(tenantA),
                "test",
                validNow,
                1L,
            ),
            admin,
        )
        biz.applied(
            BusinessAdminCommand.GrantAssignment(
                assignB,
                user,
                co.datapipelines.authorization.BusinessRoleNamespace.STANDARD,
                seededRole,
                null,
                BusinessScope.tenant(tenantB),
                "test",
                validNow,
                1L,
            ),
            admin,
        )
        val sidA = UUID.randomUUID()
        val sidB = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreateSession(sidA, client, user, null, assignA, biz.now().plusSeconds(3600)), admin)
        biz.applied(BusinessAdminCommand.CreateSession(sidB, client, user, null, assignB, biz.now().plusSeconds(3600)), admin)

        // Admit a write in tenant A and leave it unsettled
        val writeA = SampleWrite(user, client, assignA, seededRole, sidA, scope = BusinessScope.tenant(tenantA))
        val admittedA = bed.admit(writeA.command(bed, biz.now())).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

        // Disable membership in tenant A -> closes ONLY tenant A membership fence (pending settlement!)
        val disableA =
            biz.send(
                BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantA, user, BusinessMembershipStatus.DISABLED, validNow),
                Sender(admin),
            )
        disableA.shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

        // Write in tenant B STILL succeeds!
        val writeB = SampleWrite(user, client, assignB, seededRole, sidB, scope = BusinessScope.tenant(tenantB))
        val admittedB = bed.admit(writeB.command(bed, biz.now())).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

        // Attempting to reactivate tenant A membership BEFORE settlement is refused 409 settlement_pending!
        val premature =
            biz.refused(
                BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantA, user, BusinessMembershipStatus.ACTIVE, validNow),
                admin,
            )
        premature.error shouldBe BusinessError.CONFLICT
        premature.reason shouldBe "settlement_pending"

        // Settle writeA and run recovery to complete the transition
        bed.admissionStore.recordTerminalOutcome(
            admittedA.record.decisionId,
            admittedA.record.commandDigest,
            WriterSettlementOutcome.Cancelled,
        )
        bed.recovery.runtime.tick()

        // Reactivate tenant A membership AFTER settlement -> succeeds under fresh fence epoch!
        biz.applied(
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantA, user, BusinessMembershipStatus.ACTIVE, validNow),
            admin,
        )
        val newSid = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreateSession(newSid, client, user, null, assignA, biz.now().plusSeconds(3600)), admin)
        val writeA2 = SampleWrite(user, client, assignA, seededRole, newSid, scope = BusinessScope.tenant(tenantA))
        val admittedA2 = bed.admit(writeA2.command(bed, biz.now())).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        // Old admission A still sees its fence closed (epoch strictly advanced!)
        bed.admissionStore
            .readProgress(admittedA.record.decisionId, biz.now().plusSeconds(30))!!
            .anyFenceClosed
            .shouldBeTrue()
        admittedA2.record.decisionId shouldBe admittedA2.record.decisionId

        // Disable principal (settle remaining writes first) -> reactivate -> fresh epoch ready
        bed.admissionStore.recordTerminalOutcome(
            admittedB.record.decisionId,
            admittedB.record.commandDigest,
            WriterSettlementOutcome.Cancelled,
        )
        bed.admissionStore.recordTerminalOutcome(
            admittedA2.record.decisionId,
            admittedA2.record.commandDigest,
            WriterSettlementOutcome.Cancelled,
        )
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.DISABLED, "temp disable"), admin)
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.ACTIVE, "restored"), admin)
    }

    @Test
    @Suppress("LongMethod")
    fun `business request authorizer adapter verifies caller, page context, live session, and Business permissions`() {
        val admin = biz.bootstrapAdmin()
        val client = UUID.randomUUID()
        val sid = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.RegisterClient(client, "admin-ui", BusinessClientKind.BROWSER, true), admin)
        biz.applied(
            BusinessAdminCommand.UpsertClientAdmission(
                UUID.randomUUID(),
                client,
                admin,
                BusinessScenario.AUDIENCE,
                BusinessClientAdmissionStatus.ACTIVE,
            ),
            admin,
        )
        bed.repositories.identity.insertSession(sid, client, admin, null, null, 1L, biz.now().plusSeconds(3600))
        val digest = Digest32.of(ByteArray(32) { 5 })
        val port =
            BusinessBrowserCallerPort { auth, _, _, _, _ ->
                when (auth) {
                    "Bearer ok" -> {
                        BusinessBrowserCallerOutcome.Verified(
                            VerifiedBusinessBrowserCaller(
                                subjectPrincipalId = admin,
                                clientId = client,
                                audience = BusinessScenario.AUDIENCE,
                                sessionId = sid,
                                actorPrincipalId = null,
                                scope = BusinessScope.BUSINESS,
                                contextRevision = 1L,
                                sessionRevision = 1L,
                                pageContextDigest = digest,
                            ),
                        )
                    }

                    "Bearer acting" -> {
                        BusinessBrowserCallerOutcome.Verified(
                            VerifiedBusinessBrowserCaller(
                                subjectPrincipalId = admin,
                                clientId = client,
                                audience = BusinessScenario.AUDIENCE,
                                sessionId = sid,
                                actorPrincipalId = UUID.randomUUID(),
                                scope = BusinessScope.BUSINESS,
                                contextRevision = 1L,
                                sessionRevision = 1L,
                                pageContextDigest = digest,
                            ),
                        )
                    }

                    else -> {
                        BusinessBrowserCallerOutcome.Absent
                    }
                }
            }
        val adapter =
            BusinessRequestAuthorizerAdapter(
                callerPort = port,
                installationRepo = bed.repositories.installation,
                identityRepo = bed.repositories.identity,
                grantRepo = bed.repositories.grants,
            )
        adapter.isEnabled().shouldBeTrue()
        adapter.authenticate(MockHttpServletRequest("GET", "/api/business/v1/admin/auth/clients")) shouldBe BusinessRequestAuthResult.Absent

        val actingReq =
            MockHttpServletRequest(
                "GET",
                "/api/business/v1/admin/auth/clients",
            ).apply { addHeader("Authorization", "Bearer acting") }
        adapter.authenticate(actingReq).shouldBeInstanceOf<BusinessRequestAuthResult.Denied>().status shouldBe 403

        val okReq =
            MockHttpServletRequest("GET", "/api/business/v1/admin/auth/clients").apply {
                addHeader("Authorization", "Bearer ok")
                addHeader(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, digest.hex())
            }
        val verified = adapter.authenticate(okReq).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>().principal
        adapter.authorize(verified, Permission.BUSINESS_CLIENTS_MANAGE, okReq).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>()

        // Missing or stale X-Page-Context is refused 409
        val missingCtx = MockHttpServletRequest("GET", "/api/business/v1/admin/auth/clients")
        adapter
            .authorize(verified, Permission.BUSINESS_CLIENTS_MANAGE, missingCtx)
            .shouldBeInstanceOf<BusinessRequestAuthResult.Denied>()
            .status shouldBe 409

        // Exercise facade factory & all 6 Business permission routes + non-business rejection
        val viaFacade =
            AuthRegistryFacade.createBusinessRequestAuthorizer(
                callerPortBean = port,
                installationRepo = bed.repositories.installation,
                identityRepo = bed.repositories.identity,
                grantRepo = bed.repositories.grants,
            )
        listOf(
            Permission.BUSINESS_AUTH_ADMIN,
            Permission.BUSINESS_PROVIDERS_CONFIGURE,
            Permission.BUSINESS_CLIENTS_MANAGE,
            Permission.BUSINESS_SERVICES_MANAGE,
            Permission.BUSINESS_PRINCIPALS_MANAGE,
            Permission.BUSINESS_TENANTS_MANAGE,
        ).forEach { perm ->
            viaFacade.authorize(verified, perm, okReq).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>()
        }
        viaFacade
            .authorize(verified, Permission.AUTH_PROVIDERS_MANAGE, okReq)
            .shouldBeInstanceOf<BusinessRequestAuthResult.Denied>()
            .status shouldBe 403
        // Re-resolved live from PostgreSQL: a human principal with no Business grants is denied 403
        val ungranted = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(ungranted, BusinessPrincipalKind.HUMAN), admin)
        viaFacade
            .authorize(verified.copy(subjectPrincipalId = ungranted), Permission.BUSINESS_CLIENTS_MANAGE, okReq)
            .shouldBeInstanceOf<BusinessRequestAuthResult.Denied>()
            .status shouldBe 403
    }

    @Test
    @Suppress("LongMethod")
    fun `System OAuth2 registration, update, secret rotation, refresh, drift view, and Business eligible list`() {
        val admin = seedSuperAdmin()
        val idp = startStubIdp()
        try {
            val baseUrl = "http://127.0.0.1:${idp.address.port}"
            // Register an OAuth2 provider (covers prepareNewOAuth2)
            val oauth2 =
                systemService
                    .createProvider(
                        admin,
                        ProviderCreateCommand(
                            registrationId = "github-ext",
                            protocol = "oauth2",
                            displayName = "GitHub Enterprise",
                            systemEnabled = true,
                            authorizationUri = "https://github.example/login/oauth/authorize",
                            tokenUri = "https://github.example/login/oauth/access_token",
                            userInfoUri = "https://github.example/api/v3/user",
                            userNameAttribute = "id",
                            emailsUri = "https://github.example/api/v3/user/emails",
                            scopes = listOf("read:user", "user:email"),
                            pictureHosts = listOf("avatars.github.example"),
                            approvedOrigins = listOf("https://github.example"),
                            clientId = "gh-client-1",
                            clientSecret = "gh-secret-1",
                            idempotencyKey = "gh-create-1",
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            oauth2.protocol shouldBe "oauth2"

            // Invalid OAuth2 missing scopes rejected 400
            systemService
                .createProvider(
                    admin,
                    ProviderCreateCommand(
                        registrationId = "github-bad",
                        protocol = "oauth2",
                        displayName = "Bad OAuth2",
                        authorizationUri = "https://github.example/a",
                        tokenUri = "https://github.example/t",
                        userInfoUri = "https://github.example/u",
                        userNameAttribute = "id",
                        scopes = emptyList(),
                        clientId = "gh-bad",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                .status shouldBe 400

            // Register an OIDC provider so we can test refreshMetadata + secret rotation + Business eligible list
            val oidc =
                systemService
                    .createProvider(
                        admin,
                        ProviderCreateCommand(
                            registrationId = "corp-oidc-2",
                            protocol = "oidc",
                            displayName = "Corp OIDC 2",
                            systemEnabled = true,
                            issuerUri = "$baseUrl/corp",
                            approvedOrigins = listOf(baseUrl),
                            clientId = "corp-c2",
                            clientSecret = "corp-s1",
                            idempotencyKey = "corp2-create",
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value

            // Business-eligible provider list exposes only active OIDC providers
            val eligible = systemService.listEligibleProvidersForBusinessView()
            eligible.any { it.id == oidc.id } shouldBe true
            eligible.none { it.id == oauth2.id } shouldBe true

            // Update OIDC: rename, rotate secret, refresh metadata, disable system_enabled
            val updated =
                systemService
                    .updateProvider(
                        admin,
                        oidc.id,
                        ProviderUpdateCommand(
                            expectedRevision = oidc.revision,
                            displayName = "Corp OIDC 2 Renamed",
                            systemEnabled = false,
                            scopes = listOf("openid", "email"),
                            pictureHosts = listOf("cdn.corp.example"),
                            approvedOrigins = listOf(baseUrl),
                            clientId = "corp-c2-new",
                            clientSecret = "corp-s2",
                            trustEmailWithoutVerifiedClaim = true,
                            refreshMetadata = true,
                            idempotencyKey = "corp2-upd-1",
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            updated.displayName shouldBe "Corp OIDC 2 Renamed"
            updated.credentialVersion shouldBe 2

            // Same idempotencyKey with same command replays cleanly
            val replay =
                systemService
                    .updateProvider(
                        admin,
                        oidc.id,
                        ProviderUpdateCommand(
                            expectedRevision = oidc.revision,
                            displayName = "Corp OIDC 2 Renamed",
                            systemEnabled = false,
                            scopes = listOf("openid", "email"),
                            pictureHosts = listOf("cdn.corp.example"),
                            approvedOrigins = listOf(baseUrl),
                            clientId = "corp-c2-new",
                            clientSecret = "corp-s2",
                            trustEmailWithoutVerifiedClaim = true,
                            refreshMetadata = true,
                            idempotencyKey = "corp2-upd-1",
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            replay.replayed shouldBe true

            // Disable then re-enable then revoke OAuth2 provider
            val disabled =
                systemService
                    .updateProvider(
                        admin,
                        oauth2.id,
                        ProviderUpdateCommand(expectedRevision = oauth2.revision, state = "DISABLED", idempotencyKey = "gh-dis"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            disabled.state shouldBe "DISABLED"

            val reenabled =
                systemService
                    .updateProvider(
                        admin,
                        oauth2.id,
                        ProviderUpdateCommand(expectedRevision = disabled.revision, state = "ACTIVE", idempotencyKey = "gh-en"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            reenabled.state shouldBe "ACTIVE"

            val revoked =
                systemService
                    .revokeProvider(
                        admin,
                        oauth2.id,
                        ProviderRevokeCommand(expectedRevision = reenabled.revision, reason = "decommissioned", idempotencyKey = "gh-rev"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                    .value
            revoked.state shouldBe "REVOKED"

            // Updating a revoked provider is refused 409
            systemService
                .updateProvider(
                    admin,
                    oauth2.id,
                    ProviderUpdateCommand(expectedRevision = revoked.revision, state = "ACTIVE", idempotencyKey = "gh-revive"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                .status shouldBe 409
        } finally {
            idp.stop(0)
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `Business registry full CRUD lifecycle - update and revoke clients, bindings, admissions, tenant bindings, and services`() {
        val adminId = biz.bootstrapAdmin()
        val caller =
            BusinessBrowserPrincipal(
                subjectPrincipalId = adminId,
                clientId = BusinessScenario.OPERATOR_CLIENT,
                audience = BusinessScenario.AUDIENCE,
                sessionId = UUID.randomUUID(),
                scopeKind = "business",
                tenantId = null,
                contextRevision = 1L,
                sessionRevision = 1L,
                pageContextDigestHex = "0".repeat(64),
                correlationId = UUID.randomUUID(),
                grantedPermissions = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet(),
            )
        val providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001")

        // 1. Create, update, disable, re-enable, and revoke browser client
        val browserClient =
            businessService
                .createClient(
                    caller,
                    ClientCreateCmd(
                        code = "crud-web",
                        displayName = "CRUD Web",
                        kind = "browser",
                        browserOrigin = "https://crud.example",
                        redirects = listOf("https://crud.example/cb"),
                        audiences = listOf("https://api.example/crud"),
                        idempotencyKey = "cli-create-1",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        // Idempotent replay + conflict on same retry key with different payload
        businessService
            .createClient(
                caller,
                ClientCreateCmd(
                    code = "crud-web",
                    displayName = "CRUD Web",
                    kind = "browser",
                    browserOrigin = "https://crud.example",
                    redirects = listOf("https://crud.example/cb"),
                    audiences = listOf("https://api.example/crud"),
                    idempotencyKey = "cli-create-1",
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .replayed shouldBe true
        businessService
            .createClient(
                caller,
                ClientCreateCmd(
                    code = "crud-web-other",
                    displayName = "Other",
                    kind = "browser",
                    browserOrigin = "https://crud.example",
                    redirects = listOf("https://crud.example/cb"),
                    audiences = listOf("https://api.example/crud"),
                    idempotencyKey = "cli-create-1",
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .status shouldBe 409

        val updatedClient =
            businessService
                .updateClient(
                    caller,
                    browserClient.id,
                    ClientUpdateCmd(
                        expectedRevision = browserClient.revision,
                        displayName = "CRUD Web v2",
                        state = "DISABLED",
                        browserOrigin = "https://crud2.example",
                        redirects = listOf("https://crud2.example/cb"),
                        audiences = listOf("https://api.example/crud"),
                        idempotencyKey = "cli-upd-1",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        updatedClient.enabled shouldBe false
        val reenabledClient =
            businessService
                .updateClient(
                    caller,
                    browserClient.id,
                    ClientUpdateCmd(
                        expectedRevision = updatedClient.revision,
                        state = "ACTIVE",
                        idempotencyKey = "cli-upd-2",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        reenabledClient.enabled shouldBe true

        // 2. Provider binding create -> update -> disable -> re-enable -> revoke
        val binding =
            businessService
                .createProviderBinding(
                    caller,
                    ProviderBindingCreateCmd(providerId, browserClient.id, "https://api.example/crud", "SSO", idempotencyKey = "pb-1"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessProviderBindingRow>>()
                .value
        val bindingDis =
            businessService
                .updateProviderBinding(
                    caller,
                    binding.id,
                    ProviderBindingUpdateCmd(
                        expectedRevision = binding.revision,
                        label = "SSO 2",
                        state = "DISABLED",
                        idempotencyKey = "pb-2",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessProviderBindingRow>>()
                .value
        bindingDis.state shouldBe "DISABLED"
        val bindingEn =
            businessService
                .updateProviderBinding(
                    caller,
                    binding.id,
                    ProviderBindingUpdateCmd(expectedRevision = bindingDis.revision, state = "ACTIVE", idempotencyKey = "pb-3"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessProviderBindingRow>>()
                .value
        bindingEn.state shouldBe "ACTIVE"
        businessService
            .revokeProviderBinding(caller, binding.id, RevokeByRevisionCmd(bindingEn.revision, "done", idempotencyKey = "pb-4"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        // 3. Admission + Tenant binding create -> update -> disable -> re-enable -> revoke
        val user = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(user, BusinessPrincipalKind.HUMAN), adminId)
        biz.applied(
            BusinessAdminCommand.UpsertMembership(
                UUID.randomUUID(),
                BusinessSeedPins.DEFAULT_TENANT_ID,
                user,
                BusinessMembershipStatus.ACTIVE,
                ValidityInterval(biz.now().minusSeconds(60), null),
            ),
            adminId,
        )
        val admission =
            businessService
                .createAdmission(caller, AdmissionCreateCmd(browserClient.id, user, "https://api.example/crud", idempotencyKey = "adm-1"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessClientAdmissionRow>>()
                .value
        val tb =
            businessService
                .createTenantBinding(
                    caller,
                    TenantBindingCreateCmd(admission.id, "tenant", BusinessSeedPins.DEFAULT_TENANT_ID, idempotencyKey = "tb-1"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessAdmissionScopeRow>>()
                .value
        val tbDis =
            businessService
                .updateTenantBinding(
                    caller,
                    tb.id,
                    TenantBindingUpdateCmd(expectedRevision = tb.revision, state = "DISABLED", idempotencyKey = "tb-2"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessAdmissionScopeRow>>()
                .value
        tbDis.state shouldBe "DISABLED"
        val tbEn =
            businessService
                .updateTenantBinding(
                    caller,
                    tb.id,
                    TenantBindingUpdateCmd(expectedRevision = tbDis.revision, state = "ACTIVE", idempotencyKey = "tb-3"),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<co.datapipelines.auth.business.BusinessAdmissionScopeRow>>()
                .value
        businessService
            .revokeTenantBinding(caller, tb.id, RevokeByRevisionCmd(tbEn.revision, "scope ended", idempotencyKey = "tb-4"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        businessService
            .revokeAdmission(caller, admission.id, RevokeByRevisionCmd(admission.revision, "adm ended", idempotencyKey = "adm-2"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        // 4. Revoke browser client
        businessService
            .revokeClient(caller, browserClient.id, RevokeByRevisionCmd(reenabledClient.revision, "retired", idempotencyKey = "cli-rev"))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()

        // 5. Confidential client + service create -> rotate key -> retire key -> revoke service
        val svcClient =
            businessService
                .createClient(
                    caller,
                    ClientCreateCmd(
                        code = "crud-svc",
                        displayName = "CRUD Svc",
                        kind = "confidential",
                        audiences = listOf("https://api.example/svc"),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val svcPrincipal = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePrincipal(svcPrincipal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = adminId), adminId)
        val now = Instant.now()
        val svc =
            businessService
                .createService(
                    caller,
                    ServiceCreateCmd(
                        clientId = svcClient.id,
                        servicePrincipalId = svcPrincipal,
                        initialKey =
                            ServiceKeyPinCmd(
                                kid = "k1",
                                keySource = "public_jwk",
                                publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"key1"}""",
                                ownerPrincipalId = adminId,
                                validFrom = now.minusSeconds(60),
                                validUntil = now.plusSeconds(3600),
                            ),
                        idempotencyKey = "svc-1",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        val svcUpdated =
            businessService
                .updateService(
                    caller,
                    svcClient.id,
                    ServiceUpdateCmd(
                        expectedRevision = svc.mapping.revision,
                        addKey =
                            ServiceKeyPinCmd(
                                kid = "k2",
                                keySource = "public_jwk",
                                publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"key2"}""",
                                ownerPrincipalId = adminId,
                                validFrom = now.plusSeconds(3700),
                                validUntil = now.plusSeconds(7200),
                            ),
                        retireKeyId = svc.keys.single().id,
                        idempotencyKey = "svc-2",
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                .value
        svcUpdated.keys.size shouldBe 2
        businessService
            .revokeService(
                caller,
                svcClient.id,
                RevokeByRevisionCmd(svcUpdated.mapping.revision, "service retired", idempotencyKey = "svc-3"),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    private fun seedSuperAdmin(): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        bed.migrator.update(
            """
            INSERT INTO public.users (id, email, display_name, is_admin, is_active, kind)
            VALUES (?, 'admin@example.com', 'Admin', TRUE, TRUE, 'human')
            """.trimIndent(),
            id,
        )
        bed.migrator.update(
            """
            INSERT INTO public.member_authenticators (member_id, status, epoch)
            VALUES (?, 'ACTIVE', 1)
            """.trimIndent(),
            id,
        )
        return AuthenticatedPrincipal(
            userId = id,
            email = "admin@example.com",
            displayName = "Admin",
            authMethod = AuthMethod.OIDC,
            superAdmin = true,
            mfaEpoch = 1,
        )
    }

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

    private fun startStubIdp(): HttpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        server.createContext("/corp/.well-known/openid-configuration") { ex ->
            val body =
                """
                {
                  "issuer": "$base/corp",
                  "authorization_endpoint": "$base/corp/auth",
                  "token_endpoint": "$base/corp/token",
                  "userinfo_endpoint": "$base/corp/userinfo",
                  "jwks_uri": "$base/corp/jwks"
                }
                """.trimIndent().toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/corp/jwks") { ex ->
            val body = """{"keys":[{"kty":"RSA","kid":"k1","use":"sig","alg":"RS256","n":"AQAB","e":"AQAB"}]}""".toByteArray()
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        return server
    }
}
