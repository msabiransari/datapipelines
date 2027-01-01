package co.datapipelines.integration

import co.datapipelines.application.registry.ProviderUpdateCommand
import co.datapipelines.application.registry.ProviderView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderNamespaceResolver
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.DirectoryUnavailableException
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LocalPasswordService
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.MailNotices
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderNamespaceAdapter
import co.datapipelines.auth.ProviderNamespaceAdapterEvidence
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataIntegrityViolationException
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The shared human login directory on real PostgreSQL under the runtime login (#1337): one namespace for reviewed
 * aliases, returning and reset sign-ins, all-or-nothing local creation, reserved addresses, the invitation matrix and
 * two methods of one Business human.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginDirectoryAcceptanceIntegrationTest {
    private val harness by lazy { BusinessMetadataContractHarness(SharedE2e.scratchDatabase("shared_login_dir_1337")) }
    private val jwtKey = Base64.getEncoder().encodeToString(ByteArray(32) { (it * 5 + 3).toByte() })

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @BeforeEach
    fun resetDatabase() = harness.reset()

    // ---- namespaces -------------------------------------------------------------------------------------------------

    @Test
    fun `a reviewed alias shares its issuer's subjects and an independent provider keeps its own`() {
        onDeployment {
            val alias = provider("alias-oauth", AuthProviderRow.PROTOCOL_OAUTH2)
            register(alias) { aliasContract(alias) }
            val independent = provider("independent-oauth", AuthProviderRow.PROTOCOL_OAUTH2)
            register(independent)
            val owner = claim("owner@example.test", credential("opaque-42")).user

            val throughAlias = credential("opaque-42", alias.id)
            users.refreshReturningFederated(throughAlias, "Owner", null).user.id shouldBe owner.id
            refusal { claim("other@example.test", throughAlias) } shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE

            val ownSpace = VerifiedCredentialInput(independent.id, 1L, NamespaceKind.OAUTH2_PROVIDER, "synthetic", "opaque-42")
            claim("other@example.test", ownSpace, independent.registrationId).user.id shouldNotBe owner.id
            biz.number("SELECT count(*) FROM public.auth_identity_bindings WHERE subject = 'opaque-42'") shouldBe 2L
        }
    }

    @Test
    fun `a disputed or unclassified mapping owns no subject however alike the text is`() {
        onDeployment {
            val disputed = provider("disputed-oauth", AuthProviderRow.PROTOCOL_OAUTH2)
            register(disputed) { ProviderNamespaceAdapterEvidence.DisputedEvidence("ambiguous_subject_space") }
            val unclassified = provider("unclassified-oauth", AuthProviderRow.PROTOCOL_OAUTH2)
            register(unclassified) { ProviderNamespaceAdapterEvidence.Unclassified }
            claim("owner@example.test", credential("opaque-42"))

            listOf(disputed, unclassified).forEach { provider ->
                withClue(provider.registrationId) {
                    refusal { claim("other@example.test", credential("opaque-42", provider.id)) } shouldBe
                        SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
                    val invented = VerifiedCredentialInput(provider.id, 1L, NamespaceKind.OAUTH2_PROVIDER, "${provider.id}", "opaque-42")
                    refusal { claim("other@example.test", invented) } shouldBe SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
                }
            }
            biz.number("SELECT count(*) FROM public.auth_identity_bindings") shouldBe 1L
            biz.number("SELECT count(*) FROM public.users WHERE email = 'other@example.test'") shouldBe 0L
        }
    }

    @Test
    fun `a client change that moves the subject space is refused while any subject is reserved and a rename commits`() {
        // The shipped OIDC contract without a metadata pin: this deployment's provider was never discovered.
        val shipped = ProviderNamespaceAdapter { _, _ -> ProviderNamespaceAdapterEvidence.OidcContract() }
        onDeployment {
            RegistryContractReplica(
                replica,
                harness.digests,
                RegistryContractReplica.newKeyBase64(),
                namespaceAdapter = shipped,
            ).use { registry ->
                val operator = RegistryContractFixtures.seedSuperAdmin(harness)
                val update = { command: ProviderUpdateCommand ->
                    registry.systemService.updateProvider(operator, DEFAULT_PROVIDER, command)
                }
                val owner = claim("owner@example.test", credential("pairwise-1")).user

                update(ProviderUpdateCommand(1L, clientId = "other-client"))
                    .shouldBeRefused(HTTP_CONFLICT, "client_id_changes_subject_space")
                biz.text("SELECT revision || '/' || client_id FROM public.auth_providers WHERE id = ?", DEFAULT_PROVIDER) shouldBe
                    "1/contract-client"
                users.refreshReturningFederated(credential("pairwise-1"), "Owner", null).user.id shouldBe owner.id

                update(ProviderUpdateCommand(1L, displayName = "Renamed"))
                    .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ProviderView>>()
                val rotated = credential("pairwise-1").copy(providerRevision = 2L)
                users.refreshReturningFederated(rotated, "Owner", null).user.id shouldBe owner.id
                refusal { users.refreshReturningFederated(credential("pairwise-1"), "Owner", null) } shouldBe
                    SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED

                // A tombstone still names the old space: a reset does not open the way for the split.
                users.resetIdentity(owner.id, operator.userId) shouldBe true
                update(ProviderUpdateCommand(2L, clientId = "other-client"))
                    .shouldBeRefused(HTTP_CONFLICT, "client_id_changes_subject_space")
            }
        }
    }

    // ---- System sign-in ---------------------------------------------------------------------------------------------

    @Test
    fun `a returning sign-in keeps its canonical address and a reset ends its session and its subject for good`() {
        onDeployment {
            val old = credential("sub-returning-1")
            val first = claim("canon@example.test", old)
            first.created shouldBe true
            val returning = users.refreshReturningFederated(old, "Renamed", null)
            (returning.user.id to returning.user.email) shouldBe (first.user.id to "canon@example.test")
            returning.user.displayName shouldBe "Renamed"

            val session = session(first.user, first.bindingPin.shouldNotBeNull().id, first.bindingPin.shouldNotBeNull().revision)
            present(session).first.shouldNotBeNull().userId shouldBe first.user.id
            withClue("a session that names no credential") {
                present(session(first.user, null, null)).let { (principal, error) ->
                    principal.shouldBeNull()
                    error.shouldNotBeNull().code shouldBe AuthErrorCodes.SESSION_INVALID
                }
            }

            users.resetIdentity(first.user.id, UUID.randomUUID()) shouldBe true

            present(session).first.shouldBeNull()
            refusal { users.refreshReturningFederated(old, "Renamed", null) } shouldBe SharedLoginDirectoryReasons.BINDING_REVOKED
            refusal { claim("canon@example.test", old) } shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
            refusal { claim("someone@example.test", old) } shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE

            val reclaimed = claim("canon@example.test", credential("sub-reclaim-2"))
            (reclaimed.user.id to reclaimed.created) shouldBe (first.user.id to false)
            reclaimed.bindingPin?.id shouldBe replica.sharedDirectory.findActiveSystemBinding(first.user.id)?.id
            present(session).first.shouldBeNull()
        }
    }

    @Test
    fun `a disabled account keeps its keys and enabling it revives no old session`() {
        onDeployment {
            val first = claim("disabled@example.test", credential("sub-disabled"))
            val pin = first.bindingPin.shouldNotBeNull()
            val session = session(first.user, pin.id, pin.revision)
            val actor = UUID.randomUUID()

            users.deactivate(first.user.id, actor) shouldBe true
            refusal { users.refreshReturningFederated(credential("sub-disabled"), "x", null) } shouldBe
                SharedLoginDirectoryReasons.BINDING_INACTIVE
            refusal { users.createLocalAccount("disabled@example.test", "Taker") } shouldBe
                SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE

            users.activate(first.user.id, actor) shouldBe true
            present(session).first.shouldBeNull()
            users.refreshReturningFederated(credential("sub-disabled"), "x", null).user.id shouldBe first.user.id
        }
    }

    @Test
    fun `a hold stops new claims on every replica and never a returning sign-in, a disable or a reset`() {
        harness.onTwoReplicas { one, two ->
            val first = one.systemUserService()
            val second = two.systemUserService()
            val credential = credential("sub-held")
            val owner = first.claimFederatedLogin("held@example.test", "Held", null, REGISTRATION, "sub-held", credential).user
            second.refreshReturningFederated(credential, "Held", null).user.id shouldBe owner.id

            harness.migrator.update("UPDATE public.auth_directory_readiness SET phase = 'HELD', hold_reason = 'test_hold'")

            listOf(first, second).forEach { users ->
                shouldThrow<DirectoryUnavailableException> { users.createLocalAccount("new@example.test", "New") }.reasonCode shouldBe
                    SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
                users.refreshReturningFederated(credential, "Held", null).user.id shouldBe owner.id
            }
            second.deactivate(owner.id, UUID.randomUUID()) shouldBe true
            shouldThrow<DirectoryUnavailableException> { first.activate(owner.id, UUID.randomUUID()) }
            first.resetIdentity(owner.id, UUID.randomUUID()) shouldBe true
            harness.migrator.queryForObject("SELECT count(*) FROM public.auth_identities", Long::class.java) shouldBe 1L
        }
    }

    @Test
    fun `a reset and a sign-in on two replicas leave one closed credential whichever commits first`() {
        listOf(false, true).forEach { resetFirst ->
            harness.reset()
            harness.onTwoReplicas { one, two ->
                val credential = credential("sub-race")
                val owner =
                    one
                        .systemUserService()
                        .claimFederatedLogin("race@example.test", "R", null, REGISTRATION, "sub-race", credential)
                val pin = owner.bindingPin.shouldNotBeNull()
                val reset = { one.systemUserService().resetIdentity(owner.user.id, UUID.randomUUID()) }
                val signIn = { runCatching { two.systemUserService().refreshReturningFederated(credential, "R", null) } }
                val hold = "SELECT id FROM public.auth_identities WHERE local_account_id = '${owner.user.id}' FOR UPDATE"
                val attempt =
                    if (resetFirst) {
                        harness.race(hold, first = { reset() }, second = { signIn() }).second
                    } else {
                        harness.race(hold, first = { signIn() }, second = { reset() }).first
                    }
                withClue("resetFirst=$resetFirst") {
                    attempt.isSuccess shouldBe !resetFirst
                    val live = two.sharedDirectory.findBindingForSide(pin.id, LoginSide.SYSTEM)
                    pin.matches(live, owner.user.id) shouldBe false
                    two.sharedDirectory.findActiveSystemBinding(owner.user.id).shouldBeNull()
                }
            }
        }
    }

    // ---- local creation and reserved addresses ----------------------------------------------------------------------

    @Test
    fun `a failure between the user and its password leaves no reservation, no user, no audit row and no notice`() {
        onDeployment {
            val notices = AtomicInteger()
            val local = localPasswords(notices)
            harness.migrator.execute(FAIL_PASSWORD_WRITE)
            try {
                shouldThrow<DataAccessException> { local.createLocalUser("atomic@example.test", "Atomic", UUID.randomUUID()) }
            } finally {
                harness.migrator.execute(ALLOW_PASSWORD_WRITE)
            }
            biz.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = 'atomic@example.test'") shouldBe 0L
            biz.number("SELECT count(*) FROM public.users WHERE email = 'atomic@example.test'") shouldBe 0L
            notices.get() shouldBe 0

            local
                .createLocalUser("atomic@example.test", "Atomic", UUID.randomUUID())
                .shouldBeInstanceOf<LocalPasswordService.CreateResult.Success>()
            biz.number("SELECT count(*) FROM public.users WHERE email = 'atomic@example.test' AND password_hash IS NOT NULL") shouldBe 1L
            notices.get() shouldBe 2
        }
    }

    @Test
    fun `reserved addresses are refused by both sides and by the database while an ordinary one is accepted`() {
        onDeployment {
            val principal = biz.human(biz.administrator())
            listOf(UserService.SYSTEM_ACTOR_EMAIL, "SYSTEM@System.Invalid", "abc@keys.invalid", " ABC@KEYS.INVALID ").forEach { reserved ->
                withClue(reserved) {
                    shouldThrow<RuntimeException> { users.createLocalAccount(reserved, "Reserved") }
                    refusal { claim(reserved, credential("sub-reserved")) } shouldBe SharedLoginDirectoryReasons.INVALID_OR_RESERVED_EMAIL
                    shouldThrow<BusinessSetupException> {
                        replica.enrollment.reservePending(attempt(principal, reserved, "sub-r"))
                    }.code shouldBe SharedLoginDirectoryReasons.INVALID_OR_RESERVED_EMAIL
                    shouldThrow<DataIntegrityViolationException> { insertIdentity(reserved.trim().lowercase()) }
                }
            }
            biz.number("SELECT count(*) FROM public.auth_identities") shouldBe 0L

            users.createLocalAccount("ordinary.person+tag@example.test", "Ordinary").email shouldBe "ordinary.person+tag@example.test"
            replica.enrollment.reservePending(attempt(principal, "business.person@example.test", "sub-b")).principalId shouldBe principal
            insertIdentity("direct@example.test") shouldBe 1
        }
    }

    // ---- invitations ------------------------------------------------------------------------------------------------

    @Test
    fun `an active System human is added and every other address gets the same invitation`() {
        onDeployment {
            val bizPerson = biz.human(biz.administrator())
            biz.stageVerifiedPendingLink(bizPerson, email = "biz-owned@example.test", subject = "sub-biz-owned")
            val admin = users.createLocalAccount("ws-admin@example.test", "WS Admin")
            val active = users.createLocalAccount("active@example.test", "Active")
            val disabled = users.createLocalAccount("disabled@example.test", "Disabled")
            users.deactivate(disabled.id, admin.id)
            harness.migrator.update(
                "INSERT INTO public.workspaces (id, name, display_name) VALUES (gen_random_uuid(), ?, 'Matrix')",
                MATRIX,
            )
            val principal = AuthenticatedPrincipal(admin.id, admin.email, admin.displayName, AuthMethod.OIDC, superAdmin = true)
            val signIn = signIn()
            val workspaces = signIn.workspaces
            val add = { email: String, role: WorkspaceRole -> workspaces.addMember(principal, MATRIX, email, role) }
            val pending = { workspaces.membersWithInvitations(principal, MATRIX).invitations.map { it.email to it.role } }

            listOf(WorkspaceRole.AUTHOR, WorkspaceRole.VIEWER).forEach { asked ->
                val added = add(active.email, asked).shouldBeInstanceOf<WorkspaceService.AddMemberOutcome.Added>()
                added.row.role shouldBe WorkspaceRole.AUTHOR
            }
            listOf(disabled.email, "unreserved@example.test", "biz-owned@example.test").forEach { email ->
                withClue(email) {
                    listOf(WorkspaceRole.VIEWER, WorkspaceRole.PROMOTER).forEach { role ->
                        add(email, role) shouldBe WorkspaceService.AddMemberOutcome.Invited(email, role)
                        pending() shouldBe listOf(email to role)
                    }
                    workspaces.revokeInvitation(principal, MATRIX, email)
                    pending() shouldBe emptyList()
                    add(email, WorkspaceRole.AUTHOR) shouldBe WorkspaceService.AddMemberOutcome.Invited(email, WorkspaceRole.AUTHOR)
                    workspaces.revokeInvitation(principal, MATRIX, email)
                }
            }
            listOf(UserService.SYSTEM_ACTOR_EMAIL, "k1@keys.invalid").forEach { reserved ->
                shouldThrow<WorkspaceService.UnknownMemberEmailException> { add(reserved, WorkspaceRole.VIEWER) }
            }
            biz.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = 'unreserved@example.test'") shouldBe 0L

            // Only the active human whose canonical address was invited turns the invitation into a membership.
            add(disabled.email, WorkspaceRole.AUTHOR)
            val stored = requireNotNull(replica.userRepository.findById(disabled.id))
            shouldThrow<SessionInvalidException> { signIn.complete(stored) }
            signIn.complete(active)
            pending() shouldBe listOf(disabled.email to WorkspaceRole.AUTHOR)
            users.activate(disabled.id, admin.id)
            val enabled = requireNotNull(replica.userRepository.findById(disabled.id))
            signIn.complete(enabled).activeWorkspace shouldBe MATRIX
            pending() shouldBe emptyList()

            // A person who did not exist when invited joins with the first completed sign-in; a Business address never does.
            listOf("unreserved@example.test", "biz-owned@example.test").forEach { add(it, WorkspaceRole.PROMOTER) }
            val newcomer = claim("unreserved@example.test", credential("sub-newcomer"))
            pending().size shouldBe 2
            signIn.complete(newcomer.user, newcomer.bindingPin, ProviderPin(DEFAULT_PROVIDER, 1L)).activeWorkspace shouldBe MATRIX
            refusal { claim("biz-owned@example.test", credential("sub-other")) } shouldBe
                SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE
            pending() shouldBe listOf("biz-owned@example.test" to WorkspaceRole.PROMOTER)
        }
    }

    // ---- Business ---------------------------------------------------------------------------------------------------

    @Test
    fun `one Business human holds two methods and removing one or closing the account leaves both reserved`() {
        onDeployment {
            val admin = biz.administrator()
            val person = biz.human(admin)
            val second = provider("school-idp-2", AuthProviderRow.PROTOCOL_OIDC)
            register(second)
            val links =
                listOf(
                    biz.stageVerifiedPendingLink(person, "student@school.test", "stu-1"),
                    biz.stageVerifiedPendingLink(person, "student@personal.test", "stu-2", second.id, requireNotNull(second.issuerUri)),
                )
            links.forEach { biz.applied(BusinessAdminCommand.ActivateIdentityLink(it, 1L), admin) }

            biz.applied(BusinessAdminCommand.RevokeIdentityLink(links.first(), 2L, "method_removed"), admin)

            replica.sharedDirectory
                .findBusinessIdentitiesByPrincipal(person)
                .map { it.normalizedEmail }
                .sorted() shouldBe
                listOf("student@personal.test", "student@school.test")
            val states = replica.sharedDirectory.findBusinessBindingsByPrincipal(person).associate { it.subject to it.state.wire }
            states shouldBe mapOf("stu-1" to "REVOKED", "stu-2" to "ACTIVE")
            refusal { claim("student@school.test", credential("fresh")) } shouldBe SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE
            refusal { claim("free@example.test", credential("stu-1")) } shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        }
    }

    // ---- support ----------------------------------------------------------------------------------------------------

    /** One replica with its scenario and the System account service. */
    private inner class Deployment(
        val replica: BusinessContractReplica,
    ) {
        val biz = BusinessContractScenario(harness, replica)
        val users = replica.systemUserService()
        private val props = AuthProperties()
        private val jwt = JwtService(JwtProperties(jwtKey), props)
        private val filter =
            SessionFilterProbe.filter(jwt, replica.mfaRepository, props, replica.authProviders, replica.sharedDirectory)

        fun claim(
            email: String,
            credential: VerifiedCredentialInput,
            registration: String = REGISTRATION,
        ) = users.claimFederatedLogin(email, "Person", null, registration, credential.subject, credential)

        /** Commits [row] with the mapping the resolver derives from [evidence], as the registry writers do. */
        fun register(
            row: AuthProviderRow,
            evidence: () -> ProviderNamespaceAdapterEvidence = { testContract(row) },
        ) {
            val resolution = AuthProviderNamespaceResolver.resolveNamespace(null, row, evidence())
            replica.authProviders.insertProvider(row)
            replica.authProviders.upsertProviderNamespace(AuthProviderNamespaceResolver.toNamespaceRow(row, resolution, Instant.now()))
        }

        fun session(
            user: User,
            bindingId: UUID?,
            bindingRevision: Long?,
        ): String {
            harness.migrator.update(ENROLL_FACTOR, user.id)
            val now = Instant.now().epochSecond
            return jwt.issue(
                user = user,
                loginMethod = LoginMethod.OIDC,
                mfaAtEpochSeconds = now,
                mfaEpoch = 1,
                primaryAtEpochSeconds = now,
                providerId = DEFAULT_PROVIDER,
                providerRevision = 1L,
                bindingId = bindingId,
                bindingRevision = bindingRevision,
                ceremonyId = E2eSession.openSignIn(harness.migrator, user.id),
            )
        }

        fun present(session: String) = SessionFilterProbe.present(filter, session)

        fun localPasswords(notices: AtomicInteger) =
            LocalPasswordService(
                userRepository = replica.userRepository,
                userService = users,
                secretHasher = PlainHasher,
                authCache = AuthCache(props),
                auditLogger = replica.auditLogger,
                authProperties = props,
                mailNotices = CountingNotices(notices),
                transactionManager = replica.transactionManager,
            )

        fun signIn() = SystemSignInScenario(replica, users, jwt, props)
    }

    private fun onDeployment(block: Deployment.() -> Unit) = harness.openReplica().use { Deployment(it).block() }

    /** The typed reason of a refused System command; the message never names the address. */
    private fun refusal(command: () -> Unit): String = shouldThrow<DirectoryReservationConflictException>(command).reasonCode

    private fun insertIdentity(email: String): Int = harness.migrator.update(INSERT_IDENTITY, email)

    private fun attempt(
        principal: UUID,
        email: String,
        subject: String,
    ) = VerifiedBusinessEnrollmentAttempt(
        attemptId = UUID.randomUUID(),
        linkId = UUID.randomUUID(),
        principalId = principal,
        providerId = DEFAULT_PROVIDER,
        providerRevision = 1L,
        issuer = DEFAULT_ISSUER,
        subject = subject,
        verifiedEmail = email,
    )

    private fun credential(
        subject: String,
        providerId: UUID = DEFAULT_PROVIDER,
    ) = VerifiedCredentialInput(providerId, 1L, NamespaceKind.OIDC_ISSUER, DEFAULT_ISSUER, subject)

    /** A test contract for a synthetic provider: test adapters live in test sources only (r3 D2). */
    private fun testContract(row: AuthProviderRow): ProviderNamespaceAdapterEvidence =
        if (row.protocol == AuthProviderRow.PROTOCOL_OIDC) {
            ProviderNamespaceAdapterEvidence.OidcContract()
        } else {
            independentContract(row)
        }

    private fun independentContract(row: AuthProviderRow) =
        ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract(
            contractVersion = "oauth2:synthetic:v1",
            providerAdapterId = "synthetic",
            authorizationUri = requireNotNull(row.authorizationUri),
            tokenUri = requireNotNull(row.tokenUri),
            userInfoUri = requireNotNull(row.userInfoUri),
            subjectAttribute = requireNotNull(row.userNameAttribute),
        )

    private fun aliasContract(row: AuthProviderRow) =
        ProviderNamespaceAdapterEvidence.VerifiedOidcAliasContract(
            adapterId = "synthetic-alias",
            contractVersion = "v1",
            canonicalIssuerUri = DEFAULT_ISSUER,
            expectedAuthorizationUri = requireNotNull(row.authorizationUri),
            expectedTokenUri = requireNotNull(row.tokenUri),
            expectedUserInfoUri = requireNotNull(row.userInfoUri),
            expectedUserNameAttribute = requireNotNull(row.userNameAttribute),
            allowedClientIds = setOf(row.clientId),
            trustPinDigest = "a".repeat(64),
        )

    private fun provider(
        registration: String,
        protocol: String,
    ): AuthProviderRow {
        val id = UUID.randomUUID()
        val now = Instant.now()
        val base = "https://$registration.example"
        val oidc = protocol == AuthProviderRow.PROTOCOL_OIDC
        return AuthProviderRow(
            id = id,
            registrationId = registration,
            protocol = protocol,
            state = AuthProviderRow.STATE_ACTIVE,
            systemEnabled = true,
            displayName = registration,
            issuerUri = base.takeIf { oidc },
            discoveryUri = "$base/.well-known/openid-configuration".takeIf { oidc },
            jwksUri = "$base/jwks".takeIf { oidc },
            authorizationUri = "$base/authorize",
            tokenUri = "$base/token",
            userInfoUri = "$base/userinfo",
            userNameAttribute = "sub",
            emailsUri = null,
            scopes = listOf("email"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = false,
            approvedRedirects = emptyList(),
            approvedOrigins = emptyList(),
            callbackUri = "http://localhost:8080/login/oauth2/code/$registration",
            clientId = "client-$registration",
            credentialRef = "contract-cred",
            credentialVersion = 1,
            clientSecretSealed = null,
            encryptionKeyVersion = null,
            ownerId = "test",
            currentVersion = 1L,
            revision = 1L,
            metadataExpiresAt = null,
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )
    }

    private object PlainHasher : SecretHasher {
        override fun hash(raw: String): String = "plain:$raw"

        override fun verify(
            encodedHash: String,
            raw: String,
        ): Boolean = encodedHash == hash(raw)
    }

    private class CountingNotices(
        private val sent: AtomicInteger,
    ) : MailNotices {
        override fun welcome(
            user: User,
            oneTimePassword: String,
        ) {
            sent.incrementAndGet()
        }

        override fun passwordReset(
            user: User,
            oneTimePassword: String,
            resetId: UUID,
        ) {
            sent.incrementAndGet()
        }

        override fun newUser(
            user: User,
            createdBy: String,
            workspace: String?,
        ) {
            sent.incrementAndGet()
        }
    }

    private companion object {
        val DEFAULT_PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val DEFAULT_ISSUER = "https://idp.example"
        const val REGISTRATION = "idp-example"
        const val MATRIX = "invitation-matrix"
        const val HTTP_CONFLICT = 409
        const val INSERT_IDENTITY =
            "INSERT INTO public.auth_identities (id, normalized_email, side, local_account_id, state, ever_active, generation, revision) " +
                "VALUES (gen_random_uuid(), ?, 'business', gen_random_uuid(), 'ACTIVE', TRUE, " +
                "nextval('public.auth_directory_generation_seq'), 1)"
        const val ENROLL_FACTOR =
            "INSERT INTO public.member_authenticators (member_id, status, epoch, secret_sealed, encryption_key_version, " +
                "last_accepted_step, enrolled_at) VALUES (?, 'ACTIVE', 1, decode(repeat('01', 40), 'hex'), 1, 1, NOW()) " +
                "ON CONFLICT DO NOTHING"
        const val FAIL_PASSWORD_WRITE =
            "CREATE FUNCTION public.fail_password_write_1337() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''injected password failure''; END'; " +
                "CREATE TRIGGER fail_password_write_1337 BEFORE UPDATE OF password_hash ON public.users " +
                "FOR EACH ROW EXECUTE FUNCTION public.fail_password_write_1337()"
        const val ALLOW_PASSWORD_WRITE =
            "DROP TRIGGER fail_password_write_1337 ON public.users; DROP FUNCTION public.fail_password_write_1337()"
    }
}
