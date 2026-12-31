package co.datapipelines.auth

import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.auth.business.BusinessReductionPin
import co.datapipelines.auth.business.BusinessReductionTarget
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL verification of [AuthProviderRepository], [AuthProviderConfigImporter],
 * and [BusinessProviderRegistryRepository] (#1293) under least-privilege [MetadataLogins.RUNTIME].
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderRegistryRepositoriesIntegrationTest {
    private val scratch: SharedPostgres.DatabaseRef by lazy { SharedPostgres.scratchDatabase("provider_registry_auth") }
    private lateinit var migratorJdbc: JdbcTemplate
    private lateinit var runtimeDs: DriverManagerDataSource
    private lateinit var runtimeJdbc: JdbcTemplate
    private lateinit var tx: TransactionTemplate
    private lateinit var providerRepo: AuthProviderRepository
    private lateinit var installationRepo: BusinessInstallationRepository
    private lateinit var identityRepo: BusinessIdentityRepository
    private lateinit var businessRegistryRepo: BusinessProviderRegistryRepository
    private val mapper = ObjectMapper()
    private val sealer =
        object : SecretSealer {
            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray = "v1:$aad:$plaintext".toByteArray()

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String {
                val decoded = String(sealed)
                val prefix = "v1:$aad:"
                require(decoded.startsWith(prefix)) { "AAD mismatch" }
                return decoded.removePrefix(prefix)
            }

            override fun currentKeyVersion(): Int = 1
        }

    @BeforeAll
    fun initSchema() {
        MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
        migratorJdbc = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
        runtimeDs = DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password)
        runtimeJdbc = JdbcTemplate(runtimeDs)
        tx = TransactionTemplate(DataSourceTransactionManager(runtimeDs))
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
        providerRepo = AuthProviderRepository(runtimeJdbc, mapper)
        installationRepo = BusinessInstallationRepository(runtimeJdbc)
        identityRepo = BusinessIdentityRepository(runtimeJdbc)
        businessRegistryRepo = BusinessProviderRegistryRepository(runtimeJdbc)
    }

    @BeforeEach
    fun clean() {
        migratorJdbc.execute(
            """
            TRUNCATE business_auth.provider_bindings, business_auth.client_redirects, business_auth.client_audiences,
                     business_auth.admission_scopes, business_auth.service_keys, business_auth.service_mappings,
                     business_auth.client_admissions, business_auth.clients, business_auth.memberships,
                     business_auth.identity_link_attempts, business_auth.identity_link_intents,
                     business_auth.identity_links, business_auth.principals, business_auth.sessions,
                     public.auth_identity_bindings, public.auth_identities, public.auth_provider_namespaces,
                     public.auth_registry_audit, public.auth_registry_commands, public.auth_provider_versions,
                     public.auth_providers, public.users CASCADE;
            UPDATE public.auth_registry_state
               SET initialized = FALSE, initialized_at = NULL, config_import_digest = NULL,
                   config_drift_detected = FALSE, config_drift_summary = NULL, registry_revision = 1
             WHERE singleton_key = 1;
            """.trimIndent(),
        )
    }

    @Test
    @Suppress("LongMethod")
    fun `auth provider repository round-trips state, versions, commands, audit, and filters`() {
        val actorId = SharedPostgres.insertHumanUser(migratorJdbc, email = "provider-repo-actor@example.com")

        providerRepo.ensureRegistryStateSeeded()
        providerRepo.readRegistryState().initialized.shouldBeFalse()
        tx.execute {
            providerRepo.lockRegistryStateForUpdate().registryRevision shouldBe 1L
            providerRepo.bumpRegistryRevision() shouldBe 2L
        }
        providerRepo.markConfigImported("a".repeat(64)).initialized.shouldBeTrue()
        providerRepo.recordConfigDrift(true, "drift-detected").configDriftDetected.shouldBeTrue()

        val now = Instant.now()
        val providerId = UUID.randomUUID()
        val inserted =
            providerRepo.insertProvider(
                AuthProviderRow(
                    id = providerId,
                    registrationId = "corp-oidc",
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    state = AuthProviderRow.STATE_ACTIVE,
                    systemEnabled = true,
                    displayName = "Corp OIDC",
                    issuerUri = "https://idp.example/corp",
                    discoveryUri = "https://idp.example/corp/.well-known/openid-configuration",
                    jwksUri = "https://idp.example/corp/jwks",
                    authorizationUri = "https://idp.example/corp/auth",
                    tokenUri = "https://idp.example/corp/token",
                    userInfoUri = "https://idp.example/corp/userinfo",
                    userNameAttribute = "sub",
                    emailsUri = null,
                    scopes = listOf("openid", "email"),
                    pictureHosts = listOf("avatars.example"),
                    trustEmailWithoutVerifiedClaim = false,
                    approvedRedirects = listOf("https://dp.example/login/oauth2/code/corp-oidc"),
                    approvedOrigins = listOf("https://idp.example"),
                    callbackUri = "https://dp.example/login/oauth2/code/corp-oidc",
                    clientId = "dp-client",
                    credentialRef = "sealed:provider:$providerId:v1",
                    credentialVersion = 1,
                    clientSecretSealed = sealer.seal("top-secret", providerId.toString()),
                    encryptionKeyVersion = 1,
                    ownerId = actorId.toString(),
                    currentVersion = 1L,
                    revision = 1L,
                    metadataExpiresAt = now.plusSeconds(3600),
                    revokedAt = null,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        inserted.isActive.shouldBeTrue()
        inserted.isMetadataExpired(now).shouldBeFalse()
        inserted.isUsableForSystem(now).shouldBeTrue()
        inserted.isEligibleForBusiness(now).shouldBeTrue()
        inserted.toString().contains("top-secret").shouldBeFalse()

        providerRepo.findProviderById(providerId).shouldNotBeNull()
        providerRepo.findProviderByRegistrationId("corp-oidc").shouldNotBeNull()
        providerRepo.findProviderByIssuerUri("https://idp.example/corp").shouldNotBeNull()
        providerRepo.listProviders(10, 0) shouldHaveSize 1
        providerRepo.listActiveSystemProviders() shouldHaveSize 1
        providerRepo.listEligibleBusinessProviders() shouldHaveSize 1
        providerRepo.countActiveSystemProviders() shouldBe 1L

        tx.execute {
            providerRepo.findProviderByIdForUpdate(providerId).shouldNotBeNull()
            providerRepo.findProviderByIdForShare(providerId).shouldNotBeNull()
        }

        val updated = providerRepo.updateProvider(inserted.copy(displayName = "Corp Updated", systemEnabled = false))
        updated.revision shouldBe 2L
        updated.isUsableForSystem(now).shouldBeFalse()
        updated.isEligibleForBusiness(now).shouldBeTrue()
        providerRepo.countActiveSystemProviders() shouldBe 0L

        providerRepo.insertProviderVersion(
            providerId = providerId,
            revision = updated.revision,
            metadataDigest = "b".repeat(64),
            metadataMap = mapOf("issuer" to "https://idp.example/corp"),
            jwksDigest = "c".repeat(64),
            validatedAt = now,
            expiresAt = now.plusSeconds(3600),
        )
        providerRepo.findLatestProviderVersion(providerId)?.metadataDigest shouldBe "b".repeat(64)
        providerRepo.listProviderVersions(providerId) shouldHaveSize 1

        // R2-D9: the identity key is a SHA-256 hex digest; a raw caller key never reaches the table.
        shouldThrow<DataIntegrityViolationException> {
            providerRepo.insertCommand(
                commandIdentityKey = "cmd-1",
                actorUserId = actorId,
                commandKind = "provider.update",
                requestDigest = "d".repeat(64),
                state = "PENDING",
                transitionId = null,
                resultRef = providerId.toString(),
                resultRevision = 2L,
                correlationId = UUID.randomUUID(),
            )
        }
        val key = "c".repeat(64)
        val cmd =
            providerRepo.insertCommand(
                commandIdentityKey = key,
                actorUserId = actorId,
                commandKind = "provider.update",
                requestDigest = "d".repeat(64),
                state = "PENDING",
                transitionId = null,
                resultRef = providerId.toString(),
                resultRevision = 2L,
                correlationId = UUID.randomUUID(),
            )
        cmd.state shouldBe "PENDING"
        providerRepo.findCommand(key)?.state shouldBe "PENDING"
        providerRepo.completeCommand(key, "APPLIED", null, providerId.toString(), 2L) shouldBe 1
        providerRepo.findCommand(key)?.state shouldBe "APPLIED"

        providerRepo.appendAudit(
            correlationId = UUID.randomUUID(),
            actorUserId = actorId,
            providerId = providerId,
            action = "provider.update",
            outcome = "ALLOWED",
            reasonCode = "updated",
            beforeRevision = 1L,
            afterRevision = 2L,
            details = mapOf("displayName" to "Corp Updated"),
        )
        providerRepo.listAudit(providerId = null, limit = 10) shouldHaveSize 1
        providerRepo.listAudit(providerId = providerId, limit = 10) shouldHaveSize 1
    }

    @Test
    fun `round-2 reads find a receipt by its transition, settle it once, and pin only System rows`() {
        val actorId = SharedPostgres.insertHumanUser(migratorJdbc, email = "provider-repo-actor@example.com")
        providerRepo.ensureRegistryStateSeeded()
        val provider = insertSampleProvider(actorId)
        val transitionId = UUID.randomUUID()
        val receipt =
            providerRepo.insertCommand(
                "e".repeat(64),
                actorId,
                "provider.update",
                "d".repeat(64),
                "PENDING",
                transitionId,
                null,
                null,
                UUID.randomUUID(),
            )
        tx.execute {
            providerRepo.findCommandByTransition(transitionId, forUpdate = true)?.id shouldBe receipt.id
            providerRepo.lockRegistryStateForShare()?.registryRevision shouldBe 1L
        }
        providerRepo.findCommandByTransition(UUID.randomUUID()).shouldBeNull()
        providerRepo.settleCommand(receipt.id, "APPLIED", "provider:${provider.id}:DISABLED:2") shouldBe 1
        providerRepo.settleCommand(receipt.id, "REJECTED", null) shouldBe 0
        providerRepo.findCommand("e".repeat(64))?.state shouldBe "APPLIED"
        providerRepo.findCommand("e".repeat(64))?.resultRef shouldBe "provider:${provider.id}:DISABLED:2"
        // No transition row exists under this name: nothing is found and nothing waits.
        providerRepo.findTransitionId("registry:provider:none").shouldBeNull()
        providerRepo.transitionHasPendingWrites(transitionId).shouldBeFalse()
        (providerRepo.currentDbTime() > Instant.EPOCH).shouldBeTrue()

        val pin = providerRepo.findProviderPin(BusinessReductionTarget.PROVIDER, provider.id).shouldNotBeNull()
        pin shouldBe BusinessReductionPin(BusinessReductionTarget.PROVIDER, provider.id, AuthProviderRow.STATE_ACTIVE, 1L)
        providerRepo.matchesProviderPin(pin).shouldBeTrue()
        providerRepo.updateProvider(provider.copy(displayName = "Moved"))
        providerRepo.matchesProviderPin(pin).shouldBeFalse()
        providerRepo.matchesProviderPin(BusinessReductionPin(BusinessReductionTarget.CLIENT, provider.id, "ENABLED", 1L)).shouldBeFalse()
        shouldThrow<IllegalArgumentException> { providerRepo.findProviderPin(BusinessReductionTarget.CLIENT, provider.id) }
    }

    @Test
    fun `round-5 reads count only the other usable providers and pair a provider with the version its row names`() {
        val provider = insertSampleProvider(UUID.randomUUID())
        val now = Instant.now()

        // #1337 r14 N2: no namespace row, or one that is not verified, completes no sign-in, so it is no remaining method.
        providerRepo.countOtherUsableSystemProviders(UUID.randomUUID(), now) shouldBe 0L
        providerRepo.upsertProviderNamespace(namespaceOf(provider, AuthProviderNamespaceRow.STATE_QUARANTINED))
        providerRepo.countOtherUsableSystemProviders(UUID.randomUUID(), now) shouldBe 0L
        providerRepo.upsertProviderNamespace(namespaceOf(provider, AuthProviderNamespaceRow.STATE_VERIFIED))

        // R5-D12: the changing provider is left out, and a provider whose metadata has expired is not usable.
        providerRepo.countOtherUsableSystemProviders(provider.id, now) shouldBe 0L
        providerRepo.countOtherUsableSystemProviders(UUID.randomUUID(), now) shouldBe 1L
        providerRepo.countOtherUsableSystemProviders(UUID.randomUUID(), now.plusSeconds(EXPIRED_AFTER_SECONDS)) shouldBe 0L

        // R5-D8: one statement; no version row yet for current_version 1, then the named row's digests.
        val bare = providerRepo.findProviderSnapshot(provider.id).shouldNotBeNull()
        (bare.provider.id to bare.registryRevision) shouldBe (provider.id to 1L)
        (bare.versionPresent to bare.metadataDigest) shouldBe (false to null)
        val metadata = mapOf("issuer" to provider.issuerUri)
        providerRepo.insertProviderVersion(provider.id, 1L, "d".repeat(64), metadata, "e".repeat(64), now, null)
        providerRepo.insertProviderVersion(provider.id, 2L, "f".repeat(64), metadata, null, now, null)
        val named = providerRepo.findProviderSnapshot(provider.id).shouldNotBeNull()
        listOf(named.versionPresent, named.metadataDigest, named.jwksDigest) shouldBe listOf(true, "d".repeat(64), "e".repeat(64))
        providerRepo.findProviderSnapshot(UUID.randomUUID()).shouldBeNull()
    }

    private fun namespaceOf(
        provider: AuthProviderRow,
        state: String,
    ) = AuthProviderNamespaceRow(
        providerId = provider.id,
        providerRevision = provider.revision,
        namespaceKind = NamespaceKind.OIDC_ISSUER,
        namespaceValue = requireNotNull(provider.issuerUri),
        subjectRuleId = ProviderNamespaceAdapterEvidence.DEFAULT_OIDC_RULE,
        evidenceRevision = "oidc:rev:1",
        state = state,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private fun insertSampleProvider(actorId: UUID): AuthProviderRow {
        val now = Instant.now()
        val id = UUID.randomUUID()
        return providerRepo.insertProvider(
            AuthProviderRow(
                id = id,
                registrationId = "pin-oidc",
                protocol = AuthProviderRow.PROTOCOL_OIDC,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = true,
                displayName = "Pin OIDC",
                issuerUri = "https://idp.example/pin",
                discoveryUri = "https://idp.example/pin/.well-known/openid-configuration",
                jwksUri = "https://idp.example/pin/jwks",
                authorizationUri = "https://idp.example/pin/auth",
                tokenUri = "https://idp.example/pin/token",
                userInfoUri = "https://idp.example/pin/userinfo",
                userNameAttribute = "sub",
                emailsUri = null,
                scopes = listOf("openid"),
                pictureHosts = emptyList(),
                trustEmailWithoutVerifiedClaim = false,
                approvedRedirects = listOf("https://dp.example/login/oauth2/code/pin-oidc"),
                approvedOrigins = listOf("https://idp.example"),
                callbackUri = "https://dp.example/login/oauth2/code/pin-oidc",
                clientId = "dp-client",
                credentialRef = "sealed:provider:$id:v1",
                credentialVersion = 1,
                clientSecretSealed = sealer.seal("pin-secret", id.toString()),
                encryptionKeyVersion = 1,
                ownerId = actorId.toString(),
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = now.plusSeconds(3600),
                revokedAt = null,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    /** #1337 r17 X3 rule 1 (U5): the importer is a writer of `auth_providers`, so it refuses the four reserved names too. */
    @Test
    fun `config importer inserts nothing under a reserved registration ID`() {
        OidcDiscoveryStub().use { stub ->
            val reserved = UserService.RESERVED_PROVIDER_NAMES.sorted()
            val providers =
                (reserved + "corp").map { name ->
                    AuthProperties.Provider(name = name, clientId = "c-$name", clientSecret = "s-$name", issuerUri = stub.issuer)
                }
            val props = AuthProperties(baseUrl = "https://dp.example.com", oidc = AuthProperties.Oidc(providers = providers))
            val httpClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)

            val summary =
                AuthProviderConfigImporter(providerRepo, props, httpClient, sealer, mapper, DataSourceTransactionManager(runtimeDs))
                    .importOnceOrCheckDrift()

            summary.importedCount shouldBe 1
            reserved.forEach { name -> providerRepo.findProviderByRegistrationId(name) shouldBe null }
            migratorJdbc.queryForList("SELECT registration_id FROM public.auth_providers", String::class.java) shouldBe listOf("corp")
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `config importer imports once, reports drift without resurrection, and supports oauth2`() {
        OidcDiscoveryStub().use { stub ->
            val props =
                AuthProperties(
                    baseUrl = "https://dp.example.com",
                    oidc =
                        AuthProperties.Oidc(
                            providers =
                                listOf(
                                    AuthProperties.Provider(
                                        name = "corp",
                                        clientId = "c-1",
                                        clientSecret = "s-1",
                                        issuerUri = stub.issuer,
                                    ),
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
                                    ),
                                ),
                        ),
                )
            val httpClient = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true)
            val importer =
                AuthProviderConfigImporter(providerRepo, props, httpClient, sealer, mapper, DataSourceTransactionManager(runtimeDs))
            val first = importer.importOnceOrCheckDrift()
            first.importedCount shouldBe 2
            first.driftDetected.shouldBeFalse()

            // Disable corp in DB, then re-run importer with modified config -> must NOT resurrect corp, reports drift!
            val corp = providerRepo.findProviderByRegistrationId("corp")!!
            providerRepo.updateProvider(corp.copy(state = AuthProviderRow.STATE_DISABLED))

            val driftedProps =
                props.copy(
                    oidc =
                        AuthProperties.Oidc(
                            providers =
                                listOf(
                                    AuthProperties.Provider(
                                        name = "corp",
                                        clientId = "c-changed",
                                        clientSecret = "s-1",
                                        issuerUri = stub.issuer,
                                    ),
                                ),
                        ),
                )
            val second =
                AuthProviderConfigImporter(providerRepo, driftedProps, httpClient, sealer, mapper, DataSourceTransactionManager(runtimeDs))
                    .importOnceOrCheckDrift()
            second.importedCount shouldBe 0
            second.driftDetected.shouldBeTrue()
            providerRepo.findProviderByRegistrationId("corp")?.state shouldBe AuthProviderRow.STATE_DISABLED
        }
    }

    @Test
    @Suppress("LongMethod")
    fun `business provider registry repository round-trips all five collections and resolution snapshot`() {
        val now = Instant.now()
        val providerId = UUID.randomUUID()
        providerRepo.insertProvider(
            AuthProviderRow(
                id = providerId,
                registrationId = "biz-idp",
                protocol = AuthProviderRow.PROTOCOL_OIDC,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = false,
                displayName = "Biz IdP",
                issuerUri = "https://biz-idp.example",
                discoveryUri = "https://biz-idp.example/.well-known/openid-configuration",
                jwksUri = "https://biz-idp.example/jwks",
                authorizationUri = "https://biz-idp.example/auth",
                tokenUri = "https://biz-idp.example/token",
                userInfoUri = "https://biz-idp.example/userinfo",
                userNameAttribute = "sub",
                emailsUri = null,
                scopes = listOf("openid", "email"),
                pictureHosts = emptyList(),
                trustEmailWithoutVerifiedClaim = false,
                approvedRedirects = listOf("https://dp.example/login/oauth2/code/biz-idp"),
                approvedOrigins = listOf("https://biz-idp.example"),
                callbackUri = "https://dp.example/login/oauth2/code/biz-idp",
                clientId = "biz-client",
                credentialRef = "sealed:provider:$providerId:v1",
                credentialVersion = 1,
                clientSecretSealed = null,
                encryptionKeyVersion = null,
                ownerId = "system-admin",
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = now.plusSeconds(3600),
                revokedAt = null,
                createdAt = now,
                updatedAt = now,
            ),
        )

        val humanId = UUID.randomUUID()
        val svcId = UUID.randomUUID()
        identityRepo.insertPrincipal(humanId, "human", null)
        identityRepo.insertPrincipal(svcId, "service", humanId)
        val defaultTenant = co.datapipelines.auth.business.BusinessSeedConstants.DEFAULT_TENANT_ID
        identityRepo.upsertMembership(UUID.randomUUID(), defaultTenant, humanId, "ACTIVE", now.minusSeconds(60), null)

        val browserClientId = UUID.randomUUID()
        val browserClient =
            businessRegistryRepo.insertClientProfile(
                id = browserClientId,
                code = "portal-spa",
                displayName = "Portal SPA",
                kind = "browser",
                state = "ACTIVE",
                pkceMethod = "S256",
                tokenEndpointAuthMethod = "none",
                browserOrigin = "https://portal.example",
                defaultAudience = "https://api.example/biz",
            )
        browserClient.state shouldBe "ACTIVE"
        businessRegistryRepo.listClients(10, 0) shouldHaveSize 1
        val redirect = businessRegistryRepo.insertClientRedirect(browserClientId, "browser", "https://portal.example/cb")
        businessRegistryRepo.listActiveClientRedirects(browserClientId) shouldHaveSize 1
        // R2-D10: a dropped redirect is disabled, never deleted; the row stays with its revision advanced.
        businessRegistryRepo.setClientRedirectState(redirect.id, "DISABLED")?.state shouldBe "DISABLED"
        businessRegistryRepo.listActiveClientRedirects(browserClientId) shouldHaveSize 0
        businessRegistryRepo.listClientRedirects(browserClientId) shouldHaveSize 1
        businessRegistryRepo.setClientRedirectState(redirect.id, "ACTIVE")?.state shouldBe "ACTIVE"
        businessRegistryRepo.insertClientAudience(browserClientId, "https://api.example/biz")
        businessRegistryRepo.listActiveClientAudiences(browserClientId) shouldHaveSize 1
        businessRegistryRepo.hasApprovedAudience(browserClientId, "https://api.example/biz").shouldBeTrue()
        businessRegistryRepo
            .updateClientProfile(
                browserClientId,
                "Portal Updated",
                "ACTIVE",
                "https://portal.example",
                "https://api.example/biz",
            )?.displayName shouldBe "Portal Updated"

        val bindingId = UUID.randomUUID()
        businessRegistryRepo.insertProviderBinding(bindingId, providerId, browserClientId, "https://api.example/biz", "Corp SSO", "ACTIVE")
        businessRegistryRepo.findProviderBinding(bindingId).shouldNotBeNull()
        businessRegistryRepo.listProviderBindings(10, 0) shouldHaveSize 1
        businessRegistryRepo.findActiveProviderBindingIds(browserClientId, "https://api.example/biz", now) shouldContain bindingId
        businessRegistryRepo.countActiveBindingsForProvider(providerId) shouldBe 1L
        businessRegistryRepo.updateProviderBinding(bindingId, "Corp SSO 2", "ACTIVE")?.label shouldBe "Corp SSO 2"

        val admissionId = UUID.randomUUID()
        identityRepo.upsertClientAdmission(admissionId, browserClientId, humanId, "https://api.example/biz", "ACTIVE")
        businessRegistryRepo.findClientAdmissionById(admissionId).shouldNotBeNull()
        businessRegistryRepo.listClientAdmissions(10, 0) shouldHaveSize 1

        val scopeId = UUID.randomUUID()
        businessRegistryRepo.insertAdmissionScope(scopeId, admissionId, "tenant", defaultTenant, "ACTIVE")
        businessRegistryRepo.findAdmissionScope(scopeId).shouldNotBeNull()
        businessRegistryRepo.listAdmissionScopes(
            admissionId,
            allScopes = true,
            tenantIds = emptyList(),
            limit = 10,
            offset = 0,
        ) shouldHaveSize
            1
        businessRegistryRepo.listAdmissionScopes(null, allScopes = true, tenantIds = emptyList(), limit = 10, offset = 0) shouldHaveSize 1
        // R2-D7: a tenant-scoped caller sees only its tenants; the filter is in the query.
        businessRegistryRepo.listAdmissionScopes(
            null,
            allScopes = false,
            tenantIds = listOf(defaultTenant),
            limit = 10,
            offset = 0,
        ) shouldHaveSize
            1
        businessRegistryRepo.listAdmissionScopes(
            null,
            allScopes = false,
            tenantIds = listOf(UUID.randomUUID()),
            limit = 10,
            offset = 0,
        ) shouldHaveSize
            0
        businessRegistryRepo.listAdmissionScopes(null, allScopes = false, tenantIds = emptyList(), limit = 10, offset = 0) shouldHaveSize 0

        val snap =
            businessRegistryRepo.resolveClientAdmissionSnapshot(
                clientId = browserClientId,
                audience = "https://api.example/biz",
                principalId = humanId,
                scopeKind = "tenant",
                tenantId = defaultTenant,
            )
        snap.serviceState shouldBe "ENABLED"
        snap.client.shouldNotBeNull()
        snap.audienceApproved.shouldBeTrue()
        snap.admission.shouldNotBeNull()
        snap.admissionScope.shouldNotBeNull()
        snap.tenantActive.shouldBeTrue()
        snap.membershipCurrent.shouldBeTrue()

        // Confidential client + service key
        val svcClientId = UUID.randomUUID()
        businessRegistryRepo.insertClientProfile(
            id = svcClientId,
            code = "worker-svc",
            displayName = "Worker Svc",
            kind = "confidential",
            state = "ACTIVE",
            pkceMethod = null,
            tokenEndpointAuthMethod = "private_key_jwt",
            browserOrigin = null,
            defaultAudience = "https://api.example/worker",
        )
        identityRepo.bindServiceClient(svcClientId, svcId)
        businessRegistryRepo.listServiceMappings(10, 0) shouldHaveSize 1

        val keyId = UUID.randomUUID()
        businessRegistryRepo.insertServiceKey(
            id = keyId,
            clientId = svcClientId,
            kid = "k1",
            keySource = "public_jwk",
            publicKeyJwkJson = """{"kty":"OKP","crv":"Ed25519","x":"abc"}""",
            managedJwksUri = null,
            ownerPrincipalId = humanId,
            validFrom = now.minusSeconds(60),
            validUntil = now.plusSeconds(3600),
        )
        businessRegistryRepo.listServiceKeys(svcClientId) shouldHaveSize 1
        businessRegistryRepo.listActiveServiceKeys(svcClientId, now) shouldHaveSize 1
        tx.execute {
            businessRegistryRepo.findProviderBindingForUpdate(bindingId).shouldNotBeNull()
            businessRegistryRepo.findClientForUpdate(browserClientId).shouldNotBeNull()
            businessRegistryRepo.findClientForShare(browserClientId).shouldNotBeNull()
            businessRegistryRepo.findServiceKeyForUpdate(keyId).shouldNotBeNull()
            businessRegistryRepo.findServiceKeyByClientAndKidForUpdate(svcClientId, "k1").shouldNotBeNull()
            businessRegistryRepo.findClientAdmissionForUpdate(admissionId).shouldNotBeNull()
            businessRegistryRepo.findClientAdmissionForShare(admissionId).shouldNotBeNull()
            businessRegistryRepo.findAdmissionScopeForUpdate(scopeId).shouldNotBeNull()
        }
        businessRegistryRepo.retireServiceKey(keyId)?.state shouldBe "RETIRED"
        businessRegistryRepo.updateAdmissionScopeState(scopeId, "DISABLED")?.state shouldBe "DISABLED"
        businessRegistryRepo.updateClientAdmissionStatus(admissionId, "DISABLED")?.status shouldBe "DISABLED"
        businessRegistryRepo.findClient(UUID.randomUUID()).shouldBeNull()
    }

    private companion object {
        /** Past the sample provider's metadata expiry (one hour after it is written). */
        const val EXPIRED_AFTER_SECONDS = 7200L
    }
}
