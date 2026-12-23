package co.datapipelines.integration

import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.AdmissionUpdateCmd
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.ClientRegistryRuntime
import co.datapipelines.application.registry.EntryRegistryRuntime
import co.datapipelines.application.registry.ProviderBindingCreateCmd
import co.datapipelines.application.registry.ProviderCreateCommand
import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceKeyPinCmd
import co.datapipelines.application.registry.ServiceProfileView
import co.datapipelines.application.registry.ServiceUpdateCmd
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.ProviderResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource
import java.sql.DriverManager
import java.sql.SQLException
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import io.kotest.matchers.longs.shouldBeLessThanOrEqual as shouldBeLessThanOrEqualLong

/**
 * Full contract verification for #1293 (A01b shared identity provider & Business client registry)
 * and #1325 (post-settlement fence reactivation):
 *
 * - First failing case (now GREEN) across two independent replicas
 * - Equal-email isolation across issuers and client isolation
 * - System callback disablement fail-closed, restart no-resurrection & config drift audit
 * - SecretSealer AAD mismatch & key rotation (v1 -> v2)
 * - Service key rotation, non-overlap, private-key rejection & revoked owner invalidation
 * - Stale revision 409, MFA epoch denial, disabled System policy & local management recovery, last-admin protection
 * - Real PostgreSQL `dp_runtime` least-privilege split & pg_dump/pg_restore upgrade/rollback rehearsal
 * - #1325 sibling membership survival & post-settlement reactivation vs pre-settlement 409 refusal
 * - Two-replica lock-barrier races (pg_stat_activity `wait_event_type = 'Lock'` & `pg_blocking_pids`):
 *   parent disable vs child admission in both orders, competing last-provider removals, duplicate replay,
 *   immediate denial on replica 2, unavailable primary 503
 * - Bounded SQL count & cold/warm p50/p95 lookup benchmark at 1 and 100 bindings under fixed concurrency
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass")
class ProviderRegistryContractTest {
    private val contractDb by lazy { SharedE2e.scratchDatabase("provider_registry_contract_1293") }
    private val harness by lazy { BusinessMetadataContractHarness(contractDb) }
    private val encKey by lazy { RegistryContractReplica.newKeyBase64() }

    @BeforeAll
    fun setupDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun resetState() {
        harness.reset()
    }

    private fun <T> withTwoReplicas(
        authProperties: AuthProperties = defaultAuthProps(),
        block: (RegistryContractReplica, RegistryContractReplica) -> T,
    ): T =
        harness.onTwoReplicas { b1, b2 ->
            RegistryContractReplica(b1, harness.digests, encKey, authProperties).use { r1 ->
                RegistryContractReplica(b2, harness.digests, encKey, authProperties).use { r2 ->
                    block(r1, r2)
                }
            }
        }

    private fun defaultAuthProps(localEnabled: Boolean = true): AuthProperties =
        AuthProperties(
            baseUrl = "http://localhost:8080",
            local = AuthProperties.Local(enabled = localEnabled),
        )

    // ------------------------------------------------------------------ 1. First failing case (now GREEN)

    @Test
    fun `first failing case - disabling one client admission on replica 1 leaves second active on replica 2`() {
        withTwoReplicas { r1, r2 ->
            val biz = BusinessContractScenario(harness, r1.baseReplica)
            val admin = biz.administrator()
            val caller = RegistryContractFixtures.businessAdminCaller(biz, admin)
            val providerId = SEEDED_PROVIDER_ID

            val clientOne = createBrowserClient(r1, caller, "app-one", "https://one.example", "https://api.example/one")
            val clientTwo = createBrowserClient(r1, caller, "app-two", "https://two.example", "https://api.example/two")
            r1.businessService
                .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, clientOne, "https://api.example/one", "SSO 1"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r1.businessService
                .createProviderBinding(caller, ProviderBindingCreateCmd(providerId, clientTwo, "https://api.example/two", "SSO 2"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            // #1338: each interactive client enters only through its own approved exact pair and bound entry.
            val entries = RegistryContractEntries(harness, r1)
            val entryOne = entries.enter(caller, clientOne, providerId, "https://api.example/one")
            val entryTwo = entries.enter(caller, clientTwo, providerId, "https://api.example/two")

            val user = biz.human(admin)
            biz.applied(biz.membership(BusinessSeedPins.DEFAULT_TENANT_ID, user), admin)
            val scope = BusinessScope.tenant(BusinessSeedPins.DEFAULT_TENANT_ID)

            // Provider alone grants NEITHER admission before explicit client admissions exist
            r2.providerRegistry.resolve(RegistrySide.BUSINESS, providerId).shouldBeInstanceOf<ProviderResolution.Resolved>()
            r2.clientRegistry
                .resolve(
                    clientOne,
                    "https://api.example/one",
                    user,
                    scope,
                    entryOne,
                ).shouldBeInstanceOf<ClientResolution.Denied>()
            r2.clientRegistry
                .resolve(
                    clientTwo,
                    "https://api.example/two",
                    user,
                    scope,
                    entryTwo,
                ).shouldBeInstanceOf<ClientResolution.Denied>()

            val admOne = admitAndBindTenant(r1, caller, clientOne, user, "https://api.example/one")
            admitAndBindTenant(r1, caller, clientTwo, user, "https://api.example/two")

            // Both succeed on replica 2
            r2.clientRegistry
                .resolve(
                    clientOne,
                    "https://api.example/one",
                    user,
                    scope,
                    entryOne,
                ).shouldBeInstanceOf<ClientResolution.Resolved>()
            r2.clientRegistry
                .resolve(
                    clientTwo,
                    "https://api.example/two",
                    user,
                    scope,
                    entryTwo,
                ).shouldBeInstanceOf<ClientResolution.Resolved>()

            // Disable first admission on replica 1 -> immediate denial on replica 2; second stays active
            r1.businessService
                .updateAdmission(caller, admOne.id, AdmissionUpdateCmd(admOne.revision, "DISABLED"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r2.clientRegistry
                .resolve(
                    clientOne,
                    "https://api.example/one",
                    user,
                    scope,
                    entryOne,
                ).shouldBeInstanceOf<ClientResolution.Denied>()
            r2.clientRegistry
                .resolve(
                    clientTwo,
                    "https://api.example/two",
                    user,
                    scope,
                    entryTwo,
                ).shouldBeInstanceOf<ClientResolution.Resolved>()
        }
    }

    // ------------------------------------------------------------------ 2. Equal email across issuers & client isolation

    @Test
    fun `equal email across two issuers resolves distinct identities and never merges across issuers or clients`() {
        assertSecondIssuerWithTheSameEmailRefused()
        RegistryContractFixtures.startMultiIssuerIdp().use { idp ->
            withTwoReplicas { r1, r2 ->
                val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
                val p1 = createOidcProvider(r1, superAdmin, "idp-alpha", idp.issuer("alpha"), idp.baseUrl)
                val p2 = createOidcProvider(r1, superAdmin, "idp-beta", idp.issuer("beta"), idp.baseUrl)
                p1.issuerUri shouldNotBe p2.issuerUri

                // Distinct (issuer, subject) links for equal email on two principals
                val biz = BusinessContractScenario(harness, r1.baseReplica)
                val admin = biz.administrator()
                val u1 = biz.human(admin)
                val u2 = biz.human(admin)
                val link1Id =
                    biz.stageVerifiedPendingLink(
                        principalId = u1,
                        email = "u1-iso@example.test",
                        subject = "shared-sub",
                        providerId = p1.id,
                        issuer = p1.issuerUri!!,
                    )
                val link2Id =
                    biz.stageVerifiedPendingLink(
                        principalId = u2,
                        email = "u2-iso@example.test",
                        subject = "shared-sub",
                        providerId = p2.id,
                        issuer = p2.issuerUri!!,
                    )

                val l1 =
                    r2.baseReplica.repositories.identity
                        .findIdentityLink(link1Id)!!
                val l2 =
                    r2.baseReplica.repositories.identity
                        .findIdentityLink(link2Id)!!
                l1.principalId shouldBe u1
                l2.principalId shouldBe u2
                l1.issuer shouldBe p1.issuerUri
                l2.issuer shouldBe p2.issuerUri
                l1.principalId shouldNotBe l2.principalId

                // Client isolation: admission on client A never resolves for client B
                val caller = RegistryContractFixtures.businessAdminCaller(biz, admin)
                val cA = createBrowserClient(r1, caller, "iso-a", "https://a.example", "https://api.example/shared")
                val cB = createBrowserClient(r1, caller, "iso-b", "https://b.example", "https://api.example/shared")
                r1.businessService
                    .createProviderBinding(caller, ProviderBindingCreateCmd(p1.id, cA, "https://api.example/shared", "A SSO"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                r1.businessService
                    .createProviderBinding(caller, ProviderBindingCreateCmd(p2.id, cB, "https://api.example/shared", "B SSO"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                val entries = RegistryContractEntries(harness, r1, superAdmin)
                val entryA = entries.enter(caller, cA, p1.id, "https://api.example/shared")
                val entryB = entries.enter(caller, cB, p2.id, "https://api.example/shared")
                biz.applied(biz.membership(BusinessSeedPins.DEFAULT_TENANT_ID, u1), admin)
                admitAndBindTenant(r1, caller, cA, u1, "https://api.example/shared")

                val scope = BusinessScope.tenant(BusinessSeedPins.DEFAULT_TENANT_ID)
                r2.clientRegistry
                    .resolve(
                        cA,
                        "https://api.example/shared",
                        u1,
                        scope,
                        entryA,
                    ).shouldBeInstanceOf<ClientResolution.Resolved>()
                r2.clientRegistry.resolve(cB, "https://api.example/shared", u1, scope, entryB).shouldBeInstanceOf<ClientResolution.Denied>()
            }
        }
    }

    /**
     * W5 c (#1293 round 5): a person signs in through issuer A with a verified email; issuer B presenting the same verified
     * email is refused `identity_mismatch`, audited once, and the one `users` row keeps A's provider and subject.
     */
    private fun assertSecondIssuerWithTheSameEmailRefused() {
        LiveRegistryApp.uninitialize(harness)
        OidcSignInStubIdp().use { idp ->
            val live =
                LiveRegistryApp(
                    contractDb,
                    encKey,
                    listOf(
                        LiveRegistryApp.Provider(ISSUER_A, idp.issuer(ISSUER_A), "client-a"),
                        LiveRegistryApp.Provider(ISSUER_B, idp.issuer(ISSUER_B), "client-b"),
                    ),
                )
            live.started().use {
                idp.signIn(live.port, ISSUER_A, ISSUER_A, OidcSignInStubIdp.Identity("sub-a", SHARED_EMAIL, "client-a"))
                count("public.users WHERE email = '$SHARED_EMAIL'") shouldBe 1L

                val second = idp.signIn(live.port, ISSUER_B, ISSUER_B, OidcSignInStubIdp.Identity("sub-b", SHARED_EMAIL, "client-b"))

                second.statusCode() shouldBe HTTP_FOUND
                second.header("Location") shouldBe "/login?error=identity_mismatch"
                count("public.audit_log WHERE event = 'auth.login.identity_mismatch'") shouldBe 1L
                harness.migrator.queryForList(
                    "SELECT provider || '/' || provider_subject FROM public.users WHERE email = ?",
                    String::class.java,
                    SHARED_EMAIL,
                ) shouldBe listOf("$ISSUER_A/sub-a")
            }
        }
        harness.reset()
    }

    // ------------------------------------------------------------------ 3. Callback disablement, no resurrection & drift (W5 a, W5 b)

    @Test
    fun `W5 a - a disabled provider's callback sends no token request and creates nobody, and enabled it sends one`() {
        LiveRegistryApp.uninitialize(harness)
        OidcSignInStubIdp().use { idp ->
            val live = LiveRegistryApp(contractDb, encKey, listOf(LiveRegistryApp.Provider(BOOT, idp.issuer(BOOT), BOOT_CLIENT)))
            live.started().use {
                idp.signIn(live.port, BOOT, BOOT, OidcSignInStubIdp.Identity("sub-enabled", "enabled@w5a.example", BOOT_CLIENT))
                idp.tokenRequests(BOOT) shouldBe 1

                val started = idp.start(live.port, BOOT, BOOT, OidcSignInStubIdp.Identity("sub-disabled", DISABLED_EMAIL, BOOT_CLIENT))
                disableProvider(BOOT)
                val challenges = count("public.member_mfa_challenges")
                val refused = idp.callback(started)

                refused.statusCode() shouldBe HTTP_FOUND
                refused.header("Location") shouldBe "/login?error=oidc_error"
                idp.tokenRequests(BOOT) shouldBe 1
                count("public.users WHERE email = '$DISABLED_EMAIL'") shouldBe 0L
                count("public.member_mfa_challenges") shouldBe challenges
            }
        }
    }

    @Test
    fun `W5 b - a restart keeps a disabled provider disabled and records drift once, and an unchanged restart records none`() {
        LiveRegistryApp.uninitialize(harness)
        OidcSignInStubIdp().use { idp ->
            val configured = LiveRegistryApp.Provider(BOOT, idp.issuer(BOOT), BOOT_CLIENT, "Corp Boot")
            // The import digest covers the base URL, so every start of this case listens on the same port.
            val first = LiveRegistryApp(contractDb, encKey, listOf(configured))
            first.started().close()
            LiveRegistryApp(contractDb, encKey, listOf(configured), first.port).started().close()
            driftFlag() shouldBe false
            count("public.auth_registry_audit WHERE action = 'provider.config_drift'") shouldBe 0L

            disableProvider(BOOT)
            val drifted = listOf(configured.copy(displayName = "Corp Boot Drifted"))
            LiveRegistryApp(contractDb, encKey, drifted, first.port).started().close()

            providerState(BOOT) shouldBe AuthProviderRow.STATE_DISABLED
            driftFlag() shouldBe true
            count("public.auth_registry_audit WHERE action = 'provider.config_drift'") shouldBe 1L
        }
    }

    private fun disableProvider(registrationId: String) {
        withTwoReplicas { r1, _ ->
            val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
            val row = requireNotNull(r1.providerRepo.findProviderByRegistrationId(registrationId))
            r1.systemService
                .updateProvider(superAdmin, row.id, ProviderUpdateCommand(row.revision, state = AuthProviderRow.STATE_DISABLED))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        }
    }

    private fun providerState(registrationId: String): String? =
        harness.migrator.queryForObject(
            "SELECT state FROM public.auth_providers WHERE registration_id = ?",
            String::class.java,
            registrationId,
        )

    private fun driftFlag(): Boolean? =
        harness.migrator.queryForObject("SELECT config_drift_detected FROM public.auth_registry_state", Boolean::class.java)

    private fun count(from: String): Long = harness.migrator.queryForObject("SELECT count(*) FROM $from", Long::class.java) ?: -1L

    // ------------------------------------------------------------------ 4. SecretSealer AAD mismatch & key rotation

    @Test
    fun `SecretSealer rejects tampered AAD and rotates smoothly from key v1 to key v2`() {
        val keyV1 = Base64.getDecoder().decode(encKey)
        val keyV2 = Base64.getDecoder().decode(RegistryContractReplica.newKeyBase64())
        val sealerV1 = RegistryContractReplica.createAesSealer(mapOf(1 to keyV1), activeVersion = 1)
        val providerId = UUID.randomUUID()
        val aadV1 = "auth_provider:$providerId:1"
        val aadV2 = "auth_provider:$providerId:2"

        val sealed = sealerV1.seal("super-secret-value", aadV1)
        sealerV1.currentKeyVersion() shouldBe 1
        (sealed[0].toInt() and 0xFF) shouldBe 1
        sealerV1.open(sealed, aadV1) shouldBe "super-secret-value"

        // AAD mismatch on provider ID or credential version fails closed
        shouldThrow<Exception> { sealerV1.open(sealed, "auth_provider:${UUID.randomUUID()}:1") }
        shouldThrow<Exception> { sealerV1.open(sealed, aadV2) }

        // Key rotation: sealer with v1+v2 active=2 opens v1 ciphertext and seals new secret under v2
        val sealerV2 = RegistryContractReplica.createAesSealer(mapOf(1 to keyV1, 2 to keyV2), activeVersion = 2)
        sealerV2.currentKeyVersion() shouldBe 2
        sealerV2.open(sealed, aadV1) shouldBe "super-secret-value"
        val reSealed = sealerV2.seal("rotated-secret", aadV2)
        (reSealed[0].toInt() and 0xFF) shouldBe 2
        sealerV2.open(reSealed, aadV2) shouldBe "rotated-secret"
    }

    // ------------------------------------------------------------------ 5. Service key rotation, non-overlap & revoked owner

    @Test
    @Suppress("LongMethod")
    fun `service key rotation rejects private keys and overlap and revoked owner invalidates service admission immediately`() {
        withTwoReplicas { r1, r2 ->
            val biz = BusinessContractScenario(harness, r1.baseReplica)
            val admin = biz.administrator()
            val caller = RegistryContractFixtures.businessAdminCaller(biz, admin)
            val owner = biz.human(admin)
            val svcPrincipal = UUID.randomUUID()
            biz.applied(BusinessAdminCommand.CreatePrincipal(svcPrincipal, BusinessPrincipalKind.SERVICE, ownerPrincipalId = owner), admin)

            val svcClient =
                r1.businessService
                    .createClient(
                        caller,
                        ClientCreateCmd("svc-rot", "Service Rot", "confidential", audiences = listOf("https://api.example/svc")),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                    .value.client.id
            val now = Instant.now()
            val svc =
                r1.businessService
                    .createService(
                        caller,
                        ServiceCreateCmd(
                            clientId = svcClient,
                            servicePrincipalId = svcPrincipal,
                            initialKey =
                                ServiceKeyPinCmd(
                                    kid = "k1",
                                    keySource = "public_jwk",
                                    publicKeyJwkJson = TestJwks.rsa("k1"),
                                    ownerPrincipalId = owner,
                                    validFrom = now.minusSeconds(60),
                                    validUntil = now.plusSeconds(3600),
                                ),
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                    .value

            // Private key material ("d") rejected 400
            r1.businessService
                .updateService(
                    caller,
                    svcClient,
                    ServiceUpdateCmd(
                        expectedRevision = svc.mapping.revision,
                        addKey =
                            ServiceKeyPinCmd(
                                kid = "k-priv",
                                keySource = "public_jwk",
                                publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"pub","d":"private"}""",
                                ownerPrincipalId = owner,
                                validFrom = now.plusSeconds(3700),
                                validUntil = now.plusSeconds(7200),
                            ),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                .status shouldBe 400

            // Valid non-overlapping rotation succeeds
            val rotated =
                r1.businessService
                    .updateService(
                        caller,
                        svcClient,
                        ServiceUpdateCmd(
                            expectedRevision = svc.mapping.revision,
                            addKey =
                                ServiceKeyPinCmd(
                                    kid = "k2",
                                    keySource = "public_jwk",
                                    publicKeyJwkJson = TestJwks.rsa("k2"),
                                    ownerPrincipalId = owner,
                                    validFrom = now.plusSeconds(3700),
                                    validUntil = now.plusSeconds(7200),
                                ),
                        ),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ServiceProfileView>>()
                    .value
            rotated.keys.size shouldBe 2

            // Admit service -> resolved on replica 2 -> revoke owner principal -> immediately denied on replica 2!
            val adm =
                r1.businessService
                    .createAdmission(caller, AdmissionCreateCmd(svcClient, svcPrincipal, "https://api.example/svc"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                    .value
            r1.businessService
                .createTenantBinding(caller, TenantBindingCreateCmd(adm.id, "business", null))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            r2.clientRegistry
                .resolve(svcClient, "https://api.example/svc", svcPrincipal, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Resolved>()

            biz.applied(BusinessAdminCommand.SetPrincipalStatus(owner, BusinessPrincipalStatus.DISABLED, "owner left"), admin)
            r2.clientRegistry
                .resolve(svcClient, "https://api.example/svc", svcPrincipal, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Denied>()
        }
    }

    // ------------------------------------------------------------------ 6. Stale rev 409, MFA, last-admin & local recovery

    @Test
    fun `stale revision 409, MFA denial, last-admin protection when local off, and local recovery when System providers disabled`() {
        RegistryContractFixtures.startMultiIssuerIdp().use { idp ->
            // Case A: local auth OFF -> last active System provider cannot be disabled or revoked
            withTwoReplicas(defaultAuthProps(localEnabled = false)) { r1, _ ->
                val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
                val staleMfa = superAdmin.copy(mfaEpoch = 99)
                r1.systemService
                    .updateProvider(staleMfa, SEEDED_PROVIDER_ID, ProviderUpdateCommand(1L, displayName = "Blocked"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                    .status shouldBe 401

                // Stale revision -> 409
                r1.systemService
                    .updateProvider(superAdmin, SEEDED_PROVIDER_ID, ProviderUpdateCommand(99L, displayName = "Stale"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                    .status shouldBe 409

                // Sole active System provider cannot be disabled when local auth is off
                r1.systemService
                    .updateProvider(superAdmin, SEEDED_PROVIDER_ID, ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                    .status shouldBe 409
            }

            // Case B: local auth ON -> disabling the sole OIDC provider succeeds because local management recovery remains available
            withTwoReplicas(defaultAuthProps(localEnabled = true)) { r1, _ ->
                val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
                val disabled =
                    r1.systemService
                        .updateProvider(superAdmin, SEEDED_PROVIDER_ID, ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED))
                        .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                        .value
                disabled.state shouldBe AuthProviderRow.STATE_DISABLED
                // Local super admin can still register a replacement provider
                val replacement = createOidcProvider(r1, superAdmin, "recovery-idp", idp.issuer("rec"), idp.baseUrl)
                replacement.state shouldBe AuthProviderRow.STATE_ACTIVE
            }
        }
    }

    // ------------------------------------------------------------------ 7. Real PG privileges and the restore rehearsal (U7)

    @Test
    fun `dp_runtime has DML only on V77 and V2 tables and zero DDL`() {
        // Real PG privilege enforcement under dp_runtime
        DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.RUNTIME, contractDb.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT registry_revision FROM public.auth_registry_state").use { rs ->
                    rs.next() shouldBe true
                }
                st.executeQuery("SELECT count(*) FROM business_auth.provider_bindings").use { rs ->
                    rs.next() shouldBe true
                }
                shouldThrow<SQLException> {
                    st.execute("ALTER TABLE public.auth_providers ADD COLUMN illegal_col TEXT")
                }
                shouldThrow<SQLException> {
                    st.execute("ALTER TABLE business_auth.provider_bindings ADD COLUMN illegal_col TEXT")
                }
                shouldThrow<SQLException> {
                    st.execute("CREATE TABLE business_auth.illegal_table (id INT)")
                }
            }
        }
    }

    /**
     * U7 (#1293 round 5): a restored backup brings back no revoked binding, no retired key and no old session; a disabled
     * binding stays closed until a fresh session restores it at the closing epoch + 1.
     */
    @Test
    fun `U7 - a restored checkpoint with the quarantine step revives no revoked binding, retired key or old session`() {
        val checkpoint = RegistryRestoreRehearsal.checkpointed(harness)
        RegistryRestoreRehearsal.restoredAndQuarantined(harness, checkpoint)
    }

    // ------------------------------------------------------------------ 8. #1325 sibling survival & post-settlement reactivation

    @Test
    fun `#1325 - ending one tenant membership preserves sibling tenant writes and reactivation advances epoch only after settlement`() {
        withTwoReplicas { r1, r2 ->
            val biz = BusinessContractScenario(harness, r1.baseReplica)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val tenantA = biz.tenant(admin)
            val tenantB = biz.tenant(admin)
            val role = biz.ordinaryRole(admin)
            val client = biz.client(admin)

            val user = biz.human(admin)
            val mA = biz.membership(tenantA, user)
            val mB = biz.membership(tenantB, user)
            biz.applied(mA, admin)
            biz.applied(mB, admin)
            val gA = biz.grant(user, role, BusinessScope.tenant(tenantA))
            val gB = biz.grant(user, role, BusinessScope.tenant(tenantB))
            biz.applied(gA, admin)
            biz.applied(gB, admin)
            biz.admitted(admin, client, user)
            val sidA = biz.session(admin, client, user, gA.assignmentId)
            val sidB = biz.session(admin, client, user, gB.assignmentId)
            val hA = ContractHolder(user, role, gA.assignmentId, client, sidA, BusinessScope.tenant(tenantA))
            val hB = ContractHolder(user, role, gB.assignmentId, client, sidB, BusinessScope.tenant(tenantB))

            // Admit writes in both tenants
            biz.admit(hA, r1.baseReplica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val writeB = biz.admit(hB, r1.baseReplica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            // End membership A -> pending settlement for A, but B still admits a fresh write!
            biz
                .send(mA.copy(status = BusinessMembershipStatus.REVOKED), ContractSender(admin))
                .shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            val writeB2 = biz.admit(hB, r2.baseReplica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            // Settle A and also settle B writes before principal disable/reactivation
            biz.sweep(r1.baseReplica)
            r1.baseReplica.admissionStore.recordTerminalOutcome(
                writeB.record.decisionId,
                writeB.record.commandDigest,
                WriterSettlementOutcome.Cancelled,
            )
            r1.baseReplica.admissionStore.recordTerminalOutcome(
                writeB2.record.decisionId,
                writeB2.record.commandDigest,
                WriterSettlementOutcome.Cancelled,
            )

            // Admit one live write under B, then disable principal -> pending settlement
            biz.admit(hB, r1.baseReplica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            biz
                .send(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.DISABLED, "suspend"), ContractSender(admin))
                .shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            // Re-enabling BEFORE settlement is refused 409!
            biz
                .send(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.ACTIVE, "too early"), ContractSender(admin))
                .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()

            // Settle, then reactivate -> fresh fence epoch admits a new write on a fresh session while old sidB stays ended
            biz.sweep(r1.baseReplica)
            biz.applied(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.ACTIVE, "restored"), admin)
            biz.sessionState(sidB) shouldBe "REVOKED"
            val freshSidB = biz.session(admin, client, user, gB.assignmentId)
            biz.admit(hB.copy(sid = freshSidB), r2.baseReplica).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    // ------------------------------------------------------------------ 9. Two-replica lock-barrier races & unavailable primary

    @Test
    @Suppress("LongMethod")
    fun `two-replica lock-barrier races - parent disable vs child admission in both orders, duplicate replay, and unavailable primary`() {
        withTwoReplicas { r1, r2 ->
            val biz = BusinessContractScenario(harness, r1.baseReplica)
            val admin = biz.administrator()
            val caller = RegistryContractFixtures.businessAdminCaller(biz, admin)
            val user1 = biz.human(admin)
            val user2 = biz.human(admin)
            val c1 = createBrowserClient(r1, caller, "race-c1", "https://r1.example", "https://api.example/r1")
            val c2 = createBrowserClient(r1, caller, "race-c2", "https://r2.example", "https://api.example/r2")
            val c1Rev = r1.businessRegistryRepo.findClient(c1)!!.revision
            val c2Rev = r1.businessRegistryRepo.findClient(c2)!!.revision

            // Order 1: parent client disable acquires installation lock first -> child admission waits on PG lock and then fails closed!
            val (disableOutcome, childAfterDisable) =
                harness.race(
                    holdSql = "SELECT singleton_key FROM business_auth.installation FOR UPDATE",
                    first = {
                        r1.businessService.updateClient(
                            caller,
                            c1,
                            co.datapipelines.application.registry
                                .ClientUpdateCmd(c1Rev, state = "DISABLED", idempotencyKey = "race-dis-1"),
                        )
                    },
                    second = {
                        r2.businessService.createAdmission(
                            caller,
                            AdmissionCreateCmd(c1, user1, "https://api.example/r1", idempotencyKey = "race-adm-1"),
                        )
                    },
                )
            disableOutcome.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            childAfterDisable.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe 409

            // Order 2: child admission acquires lock first -> parent disable waits on PG lock, then disables client after child commits!
            val (childFirst, disableAfterChild) =
                harness.race(
                    holdSql = "SELECT singleton_key FROM business_auth.installation FOR UPDATE",
                    first = {
                        r1.businessService.createAdmission(
                            caller,
                            AdmissionCreateCmd(c2, user2, "https://api.example/r2", idempotencyKey = "race-adm-2"),
                        )
                    },
                    second = {
                        r2.businessService.updateClient(
                            caller,
                            c2,
                            co.datapipelines.application.registry
                                .ClientUpdateCmd(c2Rev, state = "DISABLED", idempotencyKey = "race-dis-2"),
                        )
                    },
                )
            childFirst.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            disableAfterChild.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            // Client is now disabled on replica 1 immediately
            r1.clientRegistry
                .resolve(c2, "https://api.example/r2", user2, BusinessScope.BUSINESS)
                .shouldBeInstanceOf<ClientResolution.Denied>()
                .reason shouldNotBe ClientRegistry.ENTRY_SELECTION_REQUIRED

            // Duplicate command replay on replica 2: same payload replays idempotently; different payload returns 409
            val replay =
                r2.businessService
                    .createAdmission(
                        caller,
                        AdmissionCreateCmd(c2, user2, "https://api.example/r2", idempotencyKey = "race-adm-2"),
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Replayed>()
            replay.state shouldBe "APPLIED"
            r2.businessService
                .createAdmission(caller, AdmissionCreateCmd(c2, user1, "https://api.example/r2", idempotencyKey = "race-adm-2"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                .status shouldBe 409
        }

        // Competing last-provider removals on two replicas (local auth OFF -> only one of two providers may be disabled)
        RegistryContractFixtures.startMultiIssuerIdp().use { idp ->
            withTwoReplicas(defaultAuthProps(localEnabled = false)) { r1, r2 ->
                val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
                val second = createOidcProvider(r1, superAdmin, "race-second", idp.issuer("race2"), idp.baseUrl)
                val (o1, o2) =
                    harness.race(
                        holdSql = "SELECT singleton_key FROM public.auth_registry_state FOR UPDATE",
                        first = {
                            r1.systemService.updateProvider(
                                superAdmin,
                                SEEDED_PROVIDER_ID,
                                ProviderUpdateCommand(1L, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "last-1"),
                            )
                        },
                        second = {
                            r2.systemService.updateProvider(
                                superAdmin,
                                second.id,
                                ProviderUpdateCommand(second.revision, state = AuthProviderRow.STATE_DISABLED, idempotencyKey = "last-2"),
                            )
                        },
                    )
                o1.shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                o2.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>().status shouldBe 409
            }
        }

        // Unavailable primary fails closed 503
        harness.openReplica().use { base ->
            val closedReplica = RegistryContractReplica(base, harness.digests, encKey, defaultAuthProps())
            base.close()
            val superAdmin = RegistryContractFixtures.seedSuperAdmin(harness)
            closedReplica.systemService
                .listProviders(superAdmin)
                .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                .status shouldBe 503
        }
    }

    // ------------------------------------------------------------------ 10. Bounded SQL & cold/warm p50/p95 benchmark

    @Test
    fun `registry lookup SQL count is bounded independent of sibling count and meets latency budgets at 1 and 100 bindings`() {
        withTwoReplicas { r1, r2 ->
            val biz = BusinessContractScenario(harness, r1.baseReplica)
            val admin = biz.administrator()
            val caller = RegistryContractFixtures.businessAdminCaller(biz, admin)
            val user = biz.human(admin)
            biz.applied(biz.membership(BusinessSeedPins.DEFAULT_TENANT_ID, user), admin)
            val scope = BusinessScope.tenant(BusinessSeedPins.DEFAULT_TENANT_ID)

            val clientOne = createBrowserClient(r1, caller, "bench-c0", "https://b0.example", "https://api.example/b0")
            r1.businessService
                .createProviderBinding(caller, ProviderBindingCreateCmd(SEEDED_PROVIDER_ID, clientOne, "https://api.example/b0", "B0"))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
            admitAndBindTenant(r1, caller, clientOne, user, "https://api.example/b0")
            val entries = RegistryContractEntries(harness, r1)
            val entry = entries.enter(caller, clientOne, SEEDED_PROVIDER_ID, "https://api.example/b0")

            val at1 = measureLookup(r2, entry, user, scope)
            val cold1 = measureColdLookup(entry, user, scope)

            // Seed 99 additional sibling bindings & admissions on the same principal
            for (i in 1..99) {
                val aud = "https://api.example/b$i"
                val cid = createBrowserClient(r1, caller, "bench-c$i", "https://b$i.example", aud)
                r1.businessService
                    .createProviderBinding(caller, ProviderBindingCreateCmd(SEEDED_PROVIDER_ID, cid, aud, "B$i"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
                admitAndBindTenant(r1, caller, cid, user, aud)
                entries.enter(caller, cid, SEEDED_PROVIDER_ID, aud)
            }

            val at100 = measureLookup(r2, entry, user, scope)
            val cold100 = measureColdLookup(entry, user, scope)

            println(
                "event=registry.benchmark " +
                    "at1_sql=${at1.sqlPerLookup} at1_cold_ms=${at1.coldMs} at1_p50_ms=${at1.p50Ms} at1_p95_ms=${at1.p95Ms} " +
                    "at100_sql=${at100.sqlPerLookup} at100_cold_ms=${at100.coldMs} at100_p50_ms=${at100.p50Ms} " +
                    "at100_p95_ms=${at100.p95Ms} " +
                    "cold1_n=${cold1.samples} cold1_sql=${cold1.sqlPerLookup} cold1_p50_ms=${cold1.p50Ms} cold1_p95_ms=${cold1.p95Ms} " +
                    "cold100_n=${cold100.samples} cold100_sql=${cold100.sqlPerLookup} " +
                    "cold100_p50_ms=${cold100.p50Ms} cold100_p95_ms=${cold100.p95Ms}",
            )
            // W6 (#1293 round 5): cold = the first lookup on a newly opened connection; no budget, a sample floor and the
            // warm statement count.
            listOf(cold1.samples, cold100.samples).forEach { it shouldBeGreaterThanOrEqual COLD_SAMPLES }
            listOf(cold1.sqlPerLookup, cold100.sqlPerLookup) shouldBe listOf(at1.sqlPerLookup, at100.sqlPerLookup)

            // Bounded SQL count independent of sibling count (identical at 1 and 100, entries included)
            at1.sqlPerLookup shouldBeLessThanOrEqual MAX_SQL_PER_LOOKUP
            at100.sqlPerLookup shouldBe at1.sqlPerLookup
            // Declared latency budgets (generous for CI PG16 while proving O(1) indexed lookup)
            at1.p95Ms shouldBeLessThanOrEqualLong MAX_P95_MS
            at100.p95Ms shouldBeLessThanOrEqualLong MAX_P95_MS
        }
    }

    // ------------------------------------------------------------------ Helpers

    private data class LookupMetrics(
        val sqlPerLookup: Int,
        val coldMs: Long,
        val p50Ms: Long,
        val p95Ms: Long,
    )

    private fun measureLookup(
        replica: RegistryContractReplica,
        entry: VerifiedEntryRequest,
        principalId: UUID,
        scope: BusinessScope,
    ): LookupMetrics {
        val before = replica.statements.read.get() + replica.statements.written.get()
        val coldStart = System.nanoTime()
        replica.clientRegistry
            .resolve(
                entry.clientId,
                entry.audience,
                principalId,
                scope,
                entry,
            ).shouldBeInstanceOf<ClientResolution.Resolved>()
        val coldMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - coldStart)
        val sqlPerLookup = (replica.statements.read.get() + replica.statements.written.get() - before).toInt()

        val pool = Executors.newFixedThreadPool(BENCH_CONCURRENCY)
        try {
            val samples =
                pool
                    .invokeAll(
                        (1..BENCH_ITERATIONS).map {
                            Callable {
                                val t0 = System.nanoTime()
                                replica.clientRegistry
                                    .resolve(entry.clientId, entry.audience, principalId, scope, entry)
                                    .shouldBeInstanceOf<ClientResolution.Resolved>()
                                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                            }
                        },
                    ).map { it.get(10, TimeUnit.SECONDS) }
                    .sorted()
            val p50 = samples[samples.size / 2]
            val p95 = samples[(samples.size * 95 / 100).coerceAtMost(samples.lastIndex)]
            return LookupMetrics(sqlPerLookup, coldMs, p50, p95)
        } finally {
            pool.shutdownNow()
        }
    }

    private data class ColdMetrics(
        val samples: Int,
        val sqlPerLookup: Int,
        val p50Ms: Long,
        val p95Ms: Long,
    )

    /** [COLD_SAMPLES] lookups, each the first on a connection opened for it; only the lookup is timed. */
    private fun measureColdLookup(
        entry: VerifiedEntryRequest,
        principalId: UUID,
        scope: BusinessScope,
    ): ColdMetrics {
        val counts = mutableSetOf<Int>()
        val samples =
            (1..COLD_SAMPLES)
                .map {
                    DriverManager.getConnection(contractDb.jdbcUrl, MetadataLogins.RUNTIME, contractDb.password).use { connection ->
                        val counting = StatementCountingDataSource(SingleConnectionDataSource(connection, true))
                        val registry =
                            ClientRegistryRuntime
                                .create(
                                    BusinessProviderRegistryRepository(JdbcTemplate(counting)),
                                    EntryRegistryRuntime.create(
                                        AuthEntryRepository(JdbcTemplate(counting)),
                                        BusinessEntryRepository(JdbcTemplate(counting)),
                                    ),
                                ).clientRegistry
                        val t0 = System.nanoTime()
                        registry
                            .resolve(
                                entry.clientId,
                                entry.audience,
                                principalId,
                                scope,
                                entry,
                            ).shouldBeInstanceOf<ClientResolution.Resolved>()
                        val elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                        counts += (counting.read.get() + counting.written.get()).toInt()
                        elapsed
                    }
                }.sorted()
        return ColdMetrics(
            samples = samples.size,
            sqlPerLookup = counts.single(),
            p50Ms = samples[samples.size / 2],
            p95Ms = samples[(samples.size * 95 / 100).coerceAtMost(samples.lastIndex)],
        )
    }

    private fun createOidcProvider(
        replica: RegistryContractReplica,
        actor: co.datapipelines.auth.AuthenticatedPrincipal,
        regId: String,
        issuerUri: String,
        approvedOrigin: String,
    ): ProviderView =
        replica.systemService
            .createProvider(
                actor,
                ProviderCreateCommand(
                    registrationId = regId,
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    displayName = "Provider $regId",
                    systemEnabled = true,
                    issuerUri = issuerUri,
                    approvedOrigins = listOf(approvedOrigin),
                    clientId = "cid-$regId",
                    clientSecret = "sec-$regId",
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
            .value

    private fun createBrowserClient(
        replica: RegistryContractReplica,
        caller: co.datapipelines.auth.BusinessBrowserPrincipal,
        code: String,
        origin: String,
        audience: String,
    ): UUID =
        replica.businessService
            .createClient(
                caller,
                ClientCreateCmd(
                    code = code,
                    displayName = "Client $code",
                    kind = "browser",
                    browserOrigin = origin,
                    redirects = listOf("$origin/callback"),
                    audiences = listOf(audience),
                ),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
            .value.client.id

    private fun admitAndBindTenant(
        replica: RegistryContractReplica,
        caller: co.datapipelines.auth.BusinessBrowserPrincipal,
        clientId: UUID,
        principalId: UUID,
        audience: String,
    ): BusinessClientAdmissionRow {
        val adm =
            replica.businessService
                .createAdmission(caller, AdmissionCreateCmd(clientId, principalId, audience))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        replica.businessService
            .createTenantBinding(caller, TenantBindingCreateCmd(adm.id, "tenant", BusinessSeedPins.DEFAULT_TENANT_ID))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return adm
    }

    private companion object {
        val SEEDED_PROVIDER_ID: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")

        /** The #1293 interactive admission budget; it still holds with the one joined #1338 entry lookup included. */
        const val MAX_SQL_PER_LOOKUP = 5
        const val MAX_P95_MS = 250L
        const val BENCH_CONCURRENCY = 4
        const val BENCH_ITERATIONS = 40
        const val BOOT = "corp-boot"
        const val BOOT_CLIENT = "boot-cid"
        const val DISABLED_EMAIL = "disabled@w5a.example"
        const val HTTP_FOUND = 302
        const val COLD_SAMPLES = 30
        const val ISSUER_A = "w5c-a"
        const val ISSUER_B = "w5c-b"
        const val SHARED_EMAIL = "same.person@w5c.example"
    }
}
