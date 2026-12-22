package co.datapipelines.integration

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderNamespaceResolver
import co.datapipelines.auth.AuthProviderNamespaceRow
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.ClientAddressResolver
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.JwtAuthenticationFilter
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LocalPasswordService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MailNotices
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.NamespaceResolution
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.ProviderNamespaceAdapterEvidence
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.UnknownMemberEmailException
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.WorkspaceInvitationRepository
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.spyk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.core.context.SecurityContextHolder
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Acceptance and security proofs for the shared human login directory (#1337):
 * namespace resolution & adapter isolation, pairwise client-ID refusal, returning bound logins on contact
 * change, identity-reset session/binding invalidation, transactional local-user rollback, reserved address
 * refusals on both sides and SQL, workspace invitation oracle-freedom, and School A6 multi-method Business links.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginDirectoryAcceptanceIntegrationTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("shared_login_dir_1337") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val defaultProviderId: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")

    @BeforeAll
    fun initDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun resetDatabase() {
        harness.reset()
    }

    @Test
    fun `trusted alias adapter merges shared opaque subject, disputed mapping fails closed, independent providers stay separate`() {
        val now = Instant.now()
        val oidcProvider = sampleProvider(UUID.randomUUID(), "alias-oidc", AuthProviderRow.PROTOCOL_OIDC, "https://alias.example")
        val oauthProvider = sampleProvider(UUID.randomUUID(), "alias-oauth", AuthProviderRow.PROTOCOL_OAUTH2, null)
        val trustedAlias =
            ProviderNamespaceAdapter { provider, _ ->
                if (provider.registrationId.startsWith("alias-")) {
                    ProviderNamespaceAdapterEvidence.Verified(
                        namespaceKind = NamespaceKind.OIDC_ISSUER,
                        namespaceValue = "https://alias.example",
                        namespaceRule = "trusted_alias_adapter",
                        evidenceSource = "synthetic_trusted_alias",
                    )
                } else {
                    ProviderNamespaceAdapterEvidence.Unsupported
                }
            }
        val rOidc = AuthProviderNamespaceResolver.resolveNamespace(oidcProvider, adapter = trustedAlias)
        val rOauth = AuthProviderNamespaceResolver.resolveNamespace(oauthProvider, adapter = trustedAlias)
        rOidc.shouldBeInstanceOf<NamespaceResolution.Verified>().row.namespaceValue shouldBe "https://alias.example"
        rOauth.shouldBeInstanceOf<NamespaceResolution.Verified>().row.namespaceValue shouldBe "https://alias.example"

        val disputedAdapter =
            ProviderNamespaceAdapter { _, _ -> ProviderNamespaceAdapterEvidence.Disputed("ambiguous_subject_space") }
        AuthProviderNamespaceResolver
            .resolveNamespace(oauthProvider, adapter = disputedAdapter)
            .shouldBeInstanceOf<NamespaceResolution.Disputed>()

        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            replica.authProviders.insertProvider(oidcProvider)
            replica.authProviders.upsertProviderNamespace(rOidc.row)
            replica.authProviders.insertProvider(oauthProvider)
            replica.authProviders.upsertProviderNamespace(rOauth.row)

            val sysService = replica.systemUserService()
            val cred1 = VerifiedCredentialInput(oidcProvider.id, 1L, NamespaceKind.OIDC_ISSUER, "https://alias.example", "opaque-42")
            sysService.claimFederatedLogin("alias-sys@example.test", "Sys", null, "alias-oidc", "opaque-42", cred1).created.shouldBeTrue()
            val cred2 = VerifiedCredentialInput(oauthProvider.id, 1L, NamespaceKind.OIDC_ISSUER, "https://alias.example", "opaque-42")
            shouldThrow<DirectoryReservationConflictException> {
                sysService.claimFederatedLogin("alias-other@example.test", "Other", null, "alias-oauth", "opaque-42", cred2)
            }

            // Independent provider with matching subject text stays allowed under its own verified namespace.
            val indep = sampleProvider(UUID.randomUUID(), "indep-oidc", AuthProviderRow.PROTOCOL_OIDC, "https://indep.example")
            replica.authProviders.insertProvider(indep)
            val indepNs = AuthProviderNamespaceResolver.resolveNamespace(indep).shouldBeInstanceOf<NamespaceResolution.Verified>()
            replica.authProviders.upsertProviderNamespace(indepNs.row)
            val indepPrincipal = biz.human(admin)
            val linkId = biz.stageVerifiedPendingLink(indepPrincipal, "indep@example.test", "opaque-42", indep.id, "https://indep.example")
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
            biz.number("SELECT count(*) FROM public.auth_identity_bindings WHERE subject = 'opaque-42'") shouldBe 2L
        }
        check(now.isAfter(Instant.EPOCH))
    }

    @Test
    fun `pairwise client-id change refuses split when any binding exists while benign rotation commits`() {
        val current = sampleProvider(UUID.randomUUID(), "pw-oidc", AuthProviderRow.PROTOCOL_OIDC, "https://pw.example", clientId = "cid-1")
        val currentNs = AuthProviderNamespaceResolver.resolveNamespace(current).shouldBeInstanceOf<NamespaceResolution.Verified>().row
        val pairwiseMeta = mapOf("subject_types_supported" to listOf("pairwise"))

        val changedClient = current.copy(clientId = "cid-2", revision = 2L)
        val changedNs = AuthProviderNamespaceResolver.resolveNamespace(changedClient).shouldBeInstanceOf<NamespaceResolution.Verified>().row
        AuthProviderNamespaceResolver.checkRevisionCompatibility(
            previous = current,
            previousNamespace = currentNs,
            next = changedClient,
            nextNamespace = changedNs,
            hasAnyBinding = true,
            metadata = pairwiseMeta,
        ) shouldBe "pairwise_subject_space_change_refused"

        // Benign display-name / secret rotation keeps clientId and namespace identical -> allowed.
        val benign = current.copy(displayName = "Rotated Display", revision = 2L)
        val benignNs = AuthProviderNamespaceResolver.resolveNamespace(benign).shouldBeInstanceOf<NamespaceResolution.Verified>().row
        AuthProviderNamespaceResolver
            .checkRevisionCompatibility(
                previous = current,
                previousNamespace = currentNs,
                next = benign,
                nextNamespace = benignNs,
                hasAnyBinding = true,
                metadata = pairwiseMeta,
            ).shouldBeNull()
    }

    @Test
    fun `returning bound login retains canonical email on contact change and reset invalidates session and subject`() {
        harness.openReplica().use { replica ->
            val sysService = replica.systemUserService()
            val cred = VerifiedCredentialInput(defaultProviderId, 1L, NamespaceKind.OIDC_ISSUER, "https://idp.example", "sub-returning-1")
            val first = sysService.claimFederatedLogin("canon@example.test", "Canon", null, "idp-example", "sub-returning-1", cred)
            first.created.shouldBeTrue()
            val bindingId = first.bindingId.shouldNotBeNull()
            val bindingRev = first.bindingRevision.shouldNotBeNull()

            // Returning login by verified credential retains UUID & canonical email even if contact email changed.
            val returning = sysService.refreshReturningFederated(cred, "Canon Renamed", null)
            returning.user.id shouldBe first.user.id
            returning.user.email shouldBe "canon@example.test"
            returning.user.displayName shouldBe "Canon Renamed"

            // Session JWT carrying binding pin passes before reset, then fails immediately after resetIdentity.
            val props = AuthProperties()
            val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))), props)
            val nowSec = Instant.now().epochSecond
            harness.migrator.update(
                "INSERT INTO public.member_authenticators (member_id, status, epoch, secret_sealed, encryption_key_version, enrolled_at) " +
                    "VALUES (?, 'ACTIVE', 1, E'\\\\x01'::bytea, 1, NOW())",
                first.user.id,
            )
            val token =
                jwt.issue(
                    user = first.user,
                    activeWorkspace = null,
                    loginMethod = LoginMethod.OIDC,
                    authTimeEpochSecond = nowSec,
                    mfaEpoch = 1,
                    mfaAtEpochSecond = nowSec,
                    providerId = defaultProviderId,
                    providerRevision = 1L,
                    authBindingId = bindingId,
                    authBindingRevision = bindingRev,
                )
            val filter =
                JwtAuthenticationFilter(
                    jwtService = jwt,
                    mfaRepository = replica.mfaRepository,
                    authProperties = props,
                    clientAddressResolver = ClientAddressResolver(emptyList()),
                    providerRepository = replica.authProviders,
                    sharedLoginDirectory = replica.sharedDirectory,
                )
            presentJwt(filter, token).shouldNotBeNull()

            sysService.resetIdentity(first.user.id, UUID.randomUUID())

            presentJwt(filter, token).shouldBeNull()
            // Tombstoned subject cannot be re-claimed by anyone.
            shouldThrow<DirectoryReservationConflictException> {
                sysService.claimFederatedLogin("canon@example.test", "Canon", null, "idp-example", "sub-returning-1", cred)
            }
            // Fresh new subject for the same reset account succeeds cleanly.
            val newCred = VerifiedCredentialInput(defaultProviderId, 1L, NamespaceKind.OIDC_ISSUER, "https://idp.example", "sub-reclaim-2")
            val reclaimed = sysService.claimFederatedLogin("canon@example.test", "Canon Reclaimed", null, "idp-example", "sub-reclaim-2", newCred)
            reclaimed.user.id shouldBe first.user.id
            reclaimed.bindingId shouldBe replica.sharedDirectory.findActiveSystemBinding(first.user.id)?.id
        }
    }

    @Test
    fun `injected password-write failure rolls back auth_identities, users, and sends zero notices`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val noticesSent = AtomicInteger()
            val notices =
                object : MailNotices {
                    override fun onLocalUserCreated(
                        user: co.datapipelines.auth.User,
                        oneTimePassword: String,
                    ) {
                        noticesSent.incrementAndGet()
                    }
                }
            val named = NamedParameterJdbcTemplate(replica.dataSource)
            val failingUsers =
                spyk(UserRepository(named)).also {
                    every { it.setPassword(any(), any(), any()) } throws IllegalStateException("injected password write failure")
                }
            val props = AuthProperties()
            val cache = AuthCache(props)
            val userService =
                co.datapipelines.auth.UserService(
                    failingUsers,
                    cache,
                    props,
                    replica.auditLogger,
                    replica.sharedDirectory,
                    replica.mfaRepository,
                )
            val hasher =
                object : SecretHasher {
                    override fun hash(plaintext: String): String = "stub-hash:$plaintext"

                    override fun verify(
                        hash: String,
                        plaintext: String,
                    ): Boolean = hash == "stub-hash:$plaintext"
                }
            val localService =
                LocalPasswordService(
                    userRepository = failingUsers,
                    userService = userService,
                    hasher = hasher,
                    authCache = cache,
                    auditLogger = replica.auditLogger,
                    authProperties = props,
                    mailNotices = notices,
                    transactionManager = replica.transactionManager,
                )

            shouldThrow<IllegalStateException> {
                localService.createLocalUser("atomic-fail@example.test", "Atomic Fail", UUID.randomUUID())
            }
            biz.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = 'atomic-fail@example.test'") shouldBe 0L
            biz.number("SELECT count(*) FROM public.users WHERE email = 'atomic-fail@example.test'") shouldBe 0L
            noticesSent.get() shouldBe 0
        }
    }

    @Test
    fun `reserved addresses are refused through System, Business, and direct SQL while ordinary emails succeed`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val principal = biz.human(admin)
            val sysService = replica.systemUserService()

            listOf("system@system.invalid", "SYSTEM@SYSTEM.INVALID", "abc@keys.invalid", "ABC@KEYS.INVALID").forEach { reserved ->
                shouldThrow<DirectoryReservationConflictException> {
                    sysService.createLocalAccount(reserved, "Reserved")
                }
                shouldThrow<BusinessSetupException> {
                    replica.enrollment.reservePending(
                        VerifiedBusinessEnrollmentAttempt(
                            attemptId = UUID.randomUUID(),
                            linkId = UUID.randomUUID(),
                            principalId = principal,
                            providerId = defaultProviderId,
                            providerRevision = 1L,
                            issuer = "https://idp.example",
                            subject = "sub-$reserved",
                            verifiedEmail = reserved,
                        ),
                    )
                }
                shouldThrow<DataIntegrityViolationException> {
                    harness.migrator.update(
                        """
                        INSERT INTO public.auth_identities (
                            id, normalized_email, side, local_account_id, state, ever_active, generation, revision
                        ) VALUES (gen_random_uuid(), ?, 'system', gen_random_uuid(), 'ACTIVE', TRUE,
                                  nextval('public.auth_directory_generation_seq'), 1)
                        """.trimIndent(),
                        reserved.lowercase(),
                    )
                }
            }
            sysService.createLocalAccount("ordinary.person@example.test", "Ordinary").email shouldBe "ordinary.person@example.test"
        }
    }

    @Test
    fun `workspace invitation matrix gives 200 only to active System humans and identical 202 to disabled, unreserved and Business`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val bizAdmin = biz.administrator()
            val bizPerson = biz.human(bizAdmin)
            biz.stageVerifiedPendingLink(bizPerson, email = "biz-owned@example.test", subject = "sub-biz-owned")

            val sysService = replica.systemUserService()
            val wsAdmin = sysService.createLocalAccount("ws-admin@example.test", "WS Admin")
            val activeSys = sysService.createLocalAccount("active-sys@example.test", "Active Sys")
            val disabledSys = sysService.createLocalAccount("disabled-sys@example.test", "Disabled Sys")
            sysService.deactivate(disabledSys.id, wsAdmin.id)

            val named = NamedParameterJdbcTemplate(replica.dataSource)
            val wsRepo = WorkspaceRepository(named)
            val invRepo = WorkspaceInvitationRepository(named)
            val wsService =
                WorkspaceService(
                    workspaceRepository = wsRepo,
                    apiKeyRepository = co.datapipelines.auth.ApiKeyRepository(named),
                    userRepository = replica.userRepository,
                    authCache = AuthCache(AuthProperties()),
                    lastUsedWorkspaceStore = null,
                    auditLogger = AuditLogger(named, ObjectMapper()),
                    invitationRepository = invRepo,
                    authProperties = AuthProperties(),
                    userService = sysService,
                )
            val wsId = UUID.randomUUID()
            harness.migrator.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (?, 'inv-matrix', 'Inv Matrix')", wsId)
            val adminPrincipal =
                AuthenticatedPrincipal(
                    userId = wsAdmin.id,
                    email = wsAdmin.email,
                    displayName = wsAdmin.displayName,
                    authMethod = co.datapipelines.auth.AuthMethod.LOCAL,
                    superAdmin = true,
                )

            // Active System human -> Added (200), preserving existing role on re-add.
            wsService
                .addMember(adminPrincipal, "inv-matrix", activeSys.email, WorkspaceRole.AUTHOR)
                .shouldBeInstanceOf<WorkspaceService.AddMemberOutcome.Added>()
                .row.role shouldBe WorkspaceRole.AUTHOR
            wsService
                .addMember(adminPrincipal, "inv-matrix", activeSys.email, WorkspaceRole.VIEWER)
                .shouldBeInstanceOf<WorkspaceService.AddMemberOutcome.Added>()
                .row.role shouldBe WorkspaceRole.AUTHOR

            // Disabled System, unreserved, and Business-reserved -> identical 202 Invited through list/retry/revoke.
            listOf("disabled-sys@example.test", "unreserved@example.test", "biz-owned@example.test").forEach { email ->
                wsService.addMember(adminPrincipal, "inv-matrix", email, WorkspaceRole.VIEWER) shouldBe
                    WorkspaceService.AddMemberOutcome.Invited(email, WorkspaceRole.VIEWER)
                wsService.addMember(adminPrincipal, "inv-matrix", email, WorkspaceRole.PROMOTER) shouldBe
                    WorkspaceService.AddMemberOutcome.Invited(email, WorkspaceRole.PROMOTER)
                wsService.membersWithInvitations(adminPrincipal, "inv-matrix").invitations.any { it.email == email }.shouldBeTrue()
                wsService.revokeInvitation(adminPrincipal, "inv-matrix", email)
                wsService.membersWithInvitations(adminPrincipal, "inv-matrix").invitations.any { it.email == email }.shouldBeFalse()
            }

            // Reserved addresses are refused as 404.
            shouldThrow<UnknownMemberEmailException> {
                wsService.addMember(adminPrincipal, "inv-matrix", "system@system.invalid", WorkspaceRole.VIEWER)
            }
            shouldThrow<UnknownMemberEmailException> {
                wsService.addMember(adminPrincipal, "inv-matrix", "k1@keys.invalid", WorkspaceRole.VIEWER)
            }

            // Disabled System user cannot consume pending invitations during login.
            wsService.addMember(adminPrincipal, "inv-matrix", disabledSys.email, WorkspaceRole.AUTHOR)
            val reloadedDisabled = replica.userRepository.findById(disabledSys.id).shouldNotBeNull()
            wsService.workspaceForLogin(reloadedDisabled, disabledSys.email, LoginMethod.LOCAL)
            invRepo.find(wsId, disabledSys.email).shouldNotBeNull()
        }
    }

    @Test
    fun `School A6 allows two distinct verified Business methods for one principal and revoking one preserves both reservations`() {
        harness.openReplica().use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val admin = biz.administrator()
            val principal = biz.human(admin)
            val secondProvider = sampleProvider(UUID.randomUUID(), "school-idp-2", AuthProviderRow.PROTOCOL_OIDC, "https://idp2.example")
            replica.authProviders.insertProvider(secondProvider)
            val ns2 = AuthProviderNamespaceResolver.resolveNamespace(secondProvider).shouldBeInstanceOf<NamespaceResolution.Verified>()
            replica.authProviders.upsertProviderNamespace(ns2.row)

            val link1 = biz.stageVerifiedPendingLink(principal, "student@school.test", "stu-1", defaultProviderId, "https://idp.example")
            val link2 = biz.stageVerifiedPendingLink(principal, "student@personal.test", "stu-2", secondProvider.id, "https://idp2.example")
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(link1, 1L), admin)
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(link2, 1L), admin)

            biz.applied(BusinessAdminCommand.RevokeIdentityLink(link1, 2L, "method_removed"), admin)

            // Both email reservations and both bindings remain owned by the Business principal (binding1 tombstoned, binding2 ACTIVE).
            biz.number("SELECT count(*) FROM public.auth_identities WHERE side = 'business' AND local_account_id = '$principal'") shouldBe 2L
            biz.text("SELECT state FROM public.auth_identity_bindings WHERE subject = 'stu-1'") shouldBe "REVOKED"
            biz.text("SELECT state FROM public.auth_identity_bindings WHERE subject = 'stu-2'") shouldBe "ACTIVE"
        }
    }

    private fun presentJwt(
        filter: JwtAuthenticationFilter,
        token: String,
    ): AuthenticatedPrincipal? {
        SecurityContextHolder.clearContext()
        val req = MockHttpServletRequest("GET", "/api/v1/whoami").apply { setCookies(Cookie("dp_session", token)) }
        filter.doFilter(req, MockHttpServletResponse(), MockFilterChain())
        val principal = SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
        SecurityContextHolder.clearContext()
        return principal
    }

    private fun sampleProvider(
        id: UUID,
        regId: String,
        protocol: String,
        issuerUri: String?,
        clientId: String = "cid-$regId",
    ): AuthProviderRow {
        val now = Instant.now()
        return AuthProviderRow(
            id = id,
            registrationId = regId,
            protocol = protocol,
            state = AuthProviderRow.STATE_ACTIVE,
            systemEnabled = true,
            displayName = regId,
            issuerUri = issuerUri,
            discoveryUri = issuerUri?.let { "$it/.well-known/openid-configuration" },
            jwksUri = issuerUri?.let { "$it/jwks" },
            authorizationUri = "https://auth.example/$regId/authorize",
            tokenUri = "https://auth.example/$regId/token",
            userInfoUri = "https://api.example/$regId/userinfo",
            userNameAttribute = "sub",
            emailsUri = if (protocol == AuthProviderRow.PROTOCOL_OAUTH2) "https://api.example/$regId/emails" else null,
            scopes = listOf("openid", "email"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = true,
            approvedRedirects = listOf("https://dp.example/login/oauth2/code/$regId"),
            approvedOrigins = listOf("https://auth.example"),
            callbackUri = "https://dp.example/login/oauth2/code/$regId",
            clientId = clientId,
            credentialRef = "sealed:provider:$id:v1",
            credentialVersion = 1,
            clientSecretSealed = null,
            encryptionKeyVersion = null,
            ownerId = "test",
            currentVersion = 1L,
            revision = 1L,
            metadataExpiresAt = now.plusSeconds(3600),
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )
    }
}
