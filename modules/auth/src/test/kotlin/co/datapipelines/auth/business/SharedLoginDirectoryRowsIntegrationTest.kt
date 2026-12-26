package co.datapipelines.auth.business

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.AuthProviderNamespaceRow
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryOwnershipReceipt
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.DirectoryWriteContext
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderNamespaceBackfill
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.ReservedNamespace
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.VerifiedCredentialInput
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.time.Instant
import java.util.UUID

/** The stored rows of the shared login directory and of Business enrollment, statement by statement, on PostgreSQL (#1337). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginDirectoryRowsIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("login_directory_rows") }
    private val directory by lazy { SharedLoginDirectoryRepository(schema.runtime, ObjectMapper()) }
    private val identities by lazy { BusinessIdentityRepository(schema.runtime) }

    @BeforeEach
    fun emptyTables() {
        schema.migrator.execute(
            """
            TRUNCATE business_auth.identity_link_attempts, business_auth.identity_link_intents, business_auth.identity_links,
                     business_auth.principals, public.auth_identity_bindings, public.auth_identities,
                     public.auth_directory_audit CASCADE;
            UPDATE business_auth.installation SET service_state = 'ENABLED', setup_completed = FALSE, setup_completed_at = NULL;
            """,
        )
    }

    @Test
    fun `an address and a credential are each stored once and read back by side and owner`() {
        val account = UUID.randomUUID()
        val identity = identity(account, "ada@example.test").shouldNotBeNull()
        identity(UUID.randomUUID(), "ada@example.test").shouldBeNull()
        val binding = binding(identity, "sub-ada").shouldNotBeNull()
        binding(identity, "sub-ada").shouldBeNull()

        directory.findIdentityByEmailAndSide("ada@example.test", LoginSide.BUSINESS)?.id shouldBe identity.id
        directory.findIdentityByEmailAndSide("ada@example.test", LoginSide.SYSTEM).shouldBeNull()
        directory.findBindingsByAccount(LoginSide.BUSINESS, account).map { it.id } shouldContainExactly listOf(binding.id)
        directory.findBindingsByAccount(LoginSide.SYSTEM, account) shouldBe emptyList()
    }

    @Test
    fun `an unknown person witness reserves its subject under every namespace until recorded or source_removed`() {
        val source = UUID.randomUUID()
        val otherProvider = UUID.randomUUID()
        val claimCorp =
            VerifiedCredentialInput(BusinessAuthSchema.PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, BusinessAuthSchema.ISSUER, "sub-w")
        val claimOther = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OIDC_ISSUER, "https://other.example", "sub-w")
        val claimOauth = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OAUTH2_PROVIDER, otherProvider.toString(), "sub-w")
        try {
            schema.migrator.update(
                "INSERT INTO public.auth_directory_inventory (inventory_generation, source_kind, source_id, side, owner_id, " +
                    "raw_issuer, raw_subject, witnessed_issuer, witnessed_subject, disposition) " +
                    "VALUES (1, 'system_user', ?, 'system', ?, 'gone-reg', 'sub-w', 'gone-reg', 'sub-w', 'RECONCILED')",
                source,
                source,
            )
            // Unknown: no record row -> refuses every namespace kind and value.
            directory.isWitnessedCredentialUnbound(claimCorp) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOauth) shouldBe true

            // Registering a verified provider under the missing ID later does not resolve it without a record row (r16 W2).
            insertVerifiedProvider(otherProvider, "gone-reg", "https://other.example")
            directory.isWitnessedCredentialUnbound(claimCorp) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOauth) shouldBe true

            // Existing binding for the claim's own key is not blocked (supports exact retries).
            val existing = identity(UUID.randomUUID(), "holder@example.test").shouldNotBeNull()
            binding(existing, "sub-w").shouldNotBeNull()
            directory.isWitnessedCredentialUnbound(claimCorp) shouldBe false
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe true

            // Keyed by the record: seeded cutover registration ('idp-example') refuses only its recorded namespace.
            schema.migrator.update(
                "UPDATE public.auth_directory_inventory SET witnessed_issuer = 'idp-example' WHERE source_id = ?",
                source,
            )
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe false
            directory.isWitnessedCredentialUnbound(claimOauth) shouldBe false
            val claimCorp2 =
                VerifiedCredentialInput(BusinessAuthSchema.PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, BusinessAuthSchema.ISSUER, "sub-w2")
            val claimOther2 = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OIDC_ISSUER, "https://other.example", "sub-w2")
            schema.migrator.update(
                "UPDATE public.auth_directory_inventory SET witnessed_subject = 'sub-w2' WHERE source_id = ?",
                source,
            )
            directory.isWitnessedCredentialUnbound(claimCorp2) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOther2) shouldBe false

            schema.migrator.update(
                "UPDATE public.auth_directory_inventory SET witnessed_issuer = 'gone-reg', decision_audit_id = gen_random_uuid(), " +
                    "decision_revision = 2, decision_previous_disposition = 'CONFLICT_UNMAPPED_NAMESPACE', " +
                    "decision_outcome = 'source_removed', revision = 2 WHERE source_id = ?",
                source,
            )
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe false
        } finally {
            schema.migrator.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", source)
            schema.migrator.update("DELETE FROM public.auth_provider_namespaces WHERE provider_id = ?", otherProvider)
            schema.migrator.update("DELETE FROM public.auth_providers WHERE id = ?", otherProvider)
        }
    }

    /**
     * #1337 r17 X3 rules 2 and 3: a `local` or `bootstrap` witness reserves like any other unless it is a placeholder, a subject
     * that is the row's own address while no provider carries the name.
     */
    @Test
    fun `a local or bootstrap witness reserves its subject unless it is a placeholder`() {
        val source = UUID.randomUUID()
        val otherProvider = UUID.randomUUID()
        val claimOther = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OIDC_ISSUER, "https://other.example", "sub-w")
        val claimOauth = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OAUTH2_PROVIDER, otherProvider.toString(), "sub-w")
        val claimAddress = VerifiedCredentialInput(otherProvider, 1L, NamespaceKind.OIDC_ISSUER, "https://other.example", "w@example.test")
        try {
            schema.migrator.update(
                "INSERT INTO public.auth_directory_inventory (inventory_generation, source_kind, source_id, side, owner_id, " +
                    "normalized_email, raw_issuer, raw_subject, witnessed_issuer, witnessed_subject, disposition) " +
                    "VALUES (1, 'system_user', ?, 'system', ?, 'w@example.test', 'local', 'sub-w', 'local', 'sub-w', 'RECONCILED')",
                source,
                source,
            )
            // An external credential under an unknown registration: reserved under every namespace.
            directory.isWitnessedCredentialUnbound(claimOther) shouldBe true
            directory.isWitnessedCredentialUnbound(claimOauth) shouldBe true
            // A placeholder (subject = own address, no provider named `local` or `bootstrap`) reserves nothing.
            listOf("local", "bootstrap").forEach { name ->
                schema.migrator.update(
                    "UPDATE public.auth_directory_inventory SET witnessed_issuer = ?, witnessed_subject = 'w@example.test', " +
                        "raw_issuer = ?, raw_subject = 'w@example.test' WHERE source_id = ?",
                    name,
                    name,
                    source,
                )
                directory.isWitnessedCredentialUnbound(claimAddress) shouldBe false
            }
        } finally {
            schema.migrator.update("DELETE FROM public.auth_directory_inventory WHERE source_id = ?", source)
        }
    }

    @Test
    fun `only a reservation that was never active is deleted`() {
        val account = UUID.randomUUID()
        val identity = identity(account, "ada@example.test").shouldNotBeNull()
        val binding = binding(identity, "sub-ada").shouldNotBeNull()
        directory.deleteNeverActiveIdentity(identity.id) shouldBe false
        directory.deleteNeverActiveBinding(binding.id) shouldBe true
        directory.deleteNeverActiveIdentity(identity.id) shouldBe true

        val used = identity(account, "ada@example.test").shouldNotBeNull()
        val usedBinding = binding(used, "sub-ada").shouldNotBeNull()
        directory.updateBindingState(usedBinding.id, DirectoryReservationState.ACTIVE, everActive = true)
        directory.updateBindingState(usedBinding.id, DirectoryReservationState.QUARANTINED, everActive = false)?.everActive shouldBe true
        directory.deleteNeverActiveBinding(usedBinding.id) shouldBe false
        directory.updateIdentityState(used.id, DirectoryReservationState.REVOKED, everActive = false)?.revokedAt.shouldNotBeNull()
        directory.deleteNeverActiveIdentity(used.id) shouldBe false
    }

    @Test
    fun `a waiting address passes to the oldest attempt still bound to it`() {
        val identity = identity(UUID.randomUUID(), "ada@example.test").shouldNotBeNull()
        directory.handOverIdentityIntent(identity.id) shouldBe false
        val first = binding(identity, "sub-1").shouldNotBeNull()
        binding(identity, "sub-2").shouldNotBeNull()
        directory.handOverIdentityIntent(identity.id) shouldBe true
        val handed = directory.findIdentityByEmailAndSide("ada@example.test", LoginSide.BUSINESS).shouldNotBeNull()
        handed.intentId shouldBe first.intentId
        handed.revision shouldBe identity.revision + 1
    }

    @Test
    fun `a namespace is trusted only at the provider's current revision and reserved spaces include tombstones`() {
        val providers = AuthProviderRepository(schema.runtime, ObjectMapper())
        val namespace = directory.lockVerifiedNamespace(BusinessAuthSchema.PROVIDER, 1L).shouldNotBeNull()
        namespace.namespaceKind shouldBe NamespaceKind.OIDC_ISSUER
        namespace.isVerified shouldBe true
        directory.lockVerifiedNamespace(BusinessAuthSchema.PROVIDER, 2L).shouldBeNull()

        providers.findReservedNamespaces(BusinessAuthSchema.PROVIDER, namespace) shouldBe emptySet()
        val identity = identity(UUID.randomUUID(), "ada@example.test").shouldNotBeNull()
        val binding = binding(identity, "sub-ada").shouldNotBeNull()
        directory.updateBindingState(binding.id, DirectoryReservationState.REVOKED, everActive = false)
        val reserved = setOf(ReservedNamespace(NamespaceKind.OIDC_ISSUER, BusinessAuthSchema.ISSUER))
        providers.findReservedNamespaces(BusinessAuthSchema.PROVIDER, null) shouldBe reserved
        providers.findReservedNamespaces(UUID.randomUUID(), namespace) shouldBe reserved
        providers.findReservedNamespaces(UUID.randomUUID(), null) shouldBe emptySet()
    }

    @Test
    fun `readiness is read from its one row and an audit row is stored as given`() {
        val readiness = directory.readReadiness().shouldNotBeNull()
        readiness.isReady shouldBe true
        readiness.copy(outstandingConflicts = 1L).isReady shouldBe false

        val correlation = UUID.randomUUID()
        directory.appendAudit(
            correlationId = correlation,
            actorSide = "business",
            actorId = "test",
            action = "business_enrollment_abort",
            targetSide = null,
            targetAccountId = null,
            identityId = null,
            bindingId = null,
            generation = 7L,
            beforeRevision = null,
            afterRevision = null,
            outcome = "RELEASED",
            reasonCode = "terminal_never_active_released",
            details = mapOf("new_generation" to 7),
        )
        schema.migrator.queryForMap(
            "SELECT outcome, generation, details_json ->> 'new_generation' AS details " +
                "FROM public.auth_directory_audit WHERE correlation_id = ?",
            correlation,
        ) shouldBe mapOf("outcome" to "RELEASED", "generation" to 7L, "details" to "7")
    }

    @Test
    fun `an attempt moves from pending to confirmed to activated and never backwards`() {
        val attempt = stagedAttempt("ada@example.test", "sub-ada")
        val id = attempt.attemptId
        attempt.state shouldBe "PENDING"
        identities.findIdentityLinkAttempt(id) shouldBe attempt
        identities.findIdentityLinkAttemptByIdForUpdate(id) shouldBe attempt
        identities.findIdentityLinkAttemptByLinkIdForUpdate(attempt.linkId) shouldBe attempt
        identities.findIdentityLinkAttempt(UUID.randomUUID()).shouldBeNull()

        identities.activateIdentityLinkAttempt(id).shouldBeNull()
        identities.confirmIdentityLinkAttempt(id, "receipt-1")?.domainReceiptId shouldBe "receipt-1"
        identities.confirmIdentityLinkAttempt(id, "receipt-2").shouldBeNull()
        identities.activateIdentityLinkAttempt(id)?.state shouldBe "ACTIVATED"
        identities.abortIdentityLinkAttempt(id).shouldBeNull()
    }

    @Test
    fun `aborting drops the receipt and removes a link that was never active`() {
        val attempt = stagedAttempt("ada@example.test", "sub-ada")
        identities.confirmIdentityLinkAttempt(attempt.attemptId, "receipt-1")
        val aborted = identities.abortIdentityLinkAttempt(attempt.attemptId).shouldNotBeNull()
        aborted.state shouldBe "ABORTED"
        aborted.domainReceiptId.shouldBeNull()
        identities.deleteNeverActivePendingIdentityLink(attempt.linkId) shouldBe true

        val active = stagedAttempt("bob@example.test", "sub-bob")
        identities.activateIdentityLink(active.linkId, 2L)
        identities.deleteNeverActivePendingIdentityLink(active.linkId) shouldBe false
    }

    @Test
    fun `a raw target intent is stored apart from links and a link needs a provider and a shared binding`() {
        val person = person()
        val intent = identities.insertIdentityLinkIntent(UUID.randomUUID(), person, BusinessAuthSchema.ISSUER, "sub-raw", 3L)
        intent.status shouldBe "PENDING"
        intent.sourceRevision shouldBe 3L
        identities.findIdentityLinkIntent(intent.id) shouldBe intent
        identities.findIdentityLinkIntent(UUID.randomUUID()).shouldBeNull()
        identities.findIdentityLink(intent.id).shouldBeNull()

        val id = UUID.randomUUID()
        shouldThrow<BusinessSetupException> { identities.insertIdentityLink(id, person, BusinessAuthSchema.ISSUER, "sub-raw") }
            .code shouldBe "shared_binding_required"
        shouldThrow<BusinessSetupException> { identities.insertIdentityLink(id, person, "https://nobody.example", "sub-raw") }
            .code shouldBe "provider_not_found"
    }

    @Test
    fun `an intent moves only from the state it is in and a withdrawn one stays as a tombstone`() {
        val intent = identities.insertIdentityLinkIntent(UUID.randomUUID(), person(), BusinessAuthSchema.ISSUER, "sub-raw", 3L)
        identities.findIdentityLinkIntentForUpdate(intent.id) shouldBe intent
        identities.moveIdentityLinkIntent(intent.id, "CONVERTED", "PENDING") shouldBe false
        identities.moveIdentityLinkIntent(intent.id, "PENDING", "CONVERTED") shouldBe true

        val revoked = identities.revokeIdentityLinkIntent(intent.id, 5L, "admin_revoked").shouldNotBeNull()
        listOf(revoked.status, revoked.revision, revoked.sourceRevision) shouldBe listOf("REVOKED", intent.revision + 2, 5L)
        revoked.revokedAt.shouldNotBeNull()
        identities.revokeIdentityLinkIntent(intent.id, 6L, "again").shouldBeNull()
        identities.moveIdentityLinkIntent(intent.id, "PENDING", "CONVERTED") shouldBe false
        identities.findIdentityLinkIntentForUpdate(intent.id) shouldBe revoked
    }

    @Test
    fun `the start-up backfill writes a namespace only for a provider that has none and trusts only the pinned issuer`() {
        val providers = AuthProviderRepository(schema.migrator, ObjectMapper())
        val backfill =
            ProviderNamespaceBackfill(providers, DataSourceTransactionManager(requireNotNull(schema.migrator.dataSource)))
        val seeded = providers.findProviderNamespace(BusinessAuthSchema.PROVIDER, 1L).shouldNotBeNull()
        try {
            backfill.run() shouldBe 0
            providers.findProviderNamespace(BusinessAuthSchema.PROVIDER, 1L) shouldBe seeded

            // No validated metadata names the issuer: the provider's own configuration proves nothing.
            dropNamespace()
            backfill.run() shouldBe 1
            providers.findProviderNamespace(BusinessAuthSchema.PROVIDER, 1L)?.state shouldBe AuthProviderNamespaceRow.STATE_QUARANTINED

            dropNamespace()
            val digest = "a".repeat(64)
            providers.insertProviderVersion(
                BusinessAuthSchema.PROVIDER,
                1L,
                digest,
                mapOf("issuer" to BusinessAuthSchema.ISSUER),
                null,
                Instant.now(),
                null,
            )
            backfill.run() shouldBe 1
            val written = providers.findProviderNamespace(BusinessAuthSchema.PROVIDER, 1L).shouldNotBeNull()
            written.isVerified shouldBe true
            written.namespaceValue shouldBe BusinessAuthSchema.ISSUER
            written.evidenceRevision shouldContain digest
            providers.listAudit(BusinessAuthSchema.PROVIDER, 10).map { it.action }.distinct() shouldContainExactly
                listOf(ProviderNamespaceBackfill.ACTION)
        } finally {
            schema.migrator.update("DELETE FROM public.auth_provider_versions WHERE provider_id = ?", BusinessAuthSchema.PROVIDER)
            providers.upsertProviderNamespace(seeded)
        }
    }

    private fun dropNamespace() =
        schema.migrator.update("DELETE FROM public.auth_provider_namespaces WHERE provider_id = ?", BusinessAuthSchema.PROVIDER)

    @Test
    fun `configured setup answers the reservation or the directory's own reason`() {
        val target = UUID.randomUUID()
        val receipt =
            DirectoryOwnershipReceipt(
                side = LoginSide.BUSINESS,
                localAccountId = target,
                identityId = UUID.randomUUID(),
                identityRevision = 1L,
                identityState = DirectoryReservationState.PENDING,
                bindingId = null,
                bindingRevision = null,
                bindingState = null,
                generation = 9L,
                correlationId = UUID.randomUUID(),
            )
        val port = ScriptedDirectory()
        val setup = setupService(port)
        port.answer = { DirectoryReservationOutcome.Pending(receipt, it) }
        reserve(setup, target).generation shouldBe 9L
        port.commands.last().intentKind shouldBe ReservationIntentKind.BUSINESS_CONFIGURED_SETUP
        port.answer = { DirectoryReservationOutcome.Owned(receipt, it, createdIdentity = false, createdBinding = false) }
        reserve(setup, target).value shouldBe "written"

        val id = receipt.correlationId
        port.answer = { DirectoryReservationOutcome.Conflict("login_email_unavailable", id) }
        refusedSetup(setup, target) shouldBe "login_email_unavailable"
        port.answer = { DirectoryReservationOutcome.Denied("invalid_or_reserved_email", id) }
        refusedSetup(setup, target) shouldBe "invalid_or_reserved_email"
        port.answer = { DirectoryReservationOutcome.Impaired("directory_readiness_held", id) }
        refusedSetup(setup, target) shouldBe "directory_readiness_held"
        refusedSetup(setupService(null), target) shouldBe "directory_unavailable"

        schema.migrator.update("UPDATE business_auth.installation SET service_state = 'DISABLED'")
        refusedSetup(setup, target) shouldBe "service_disabled"
        schema.migrator.update(
            "UPDATE business_auth.installation SET service_state = 'ENABLED', setup_completed = TRUE, setup_completed_at = NOW()",
        )
        refusedSetup(setup, target) shouldBe "already_bootstrapped"
    }

    @Test
    fun `without the owning lanes both verifiers refuse and an attempt prints neither address nor subject`() {
        val attempt =
            VerifiedBusinessEnrollmentAttempt(
                attemptId = UUID.randomUUID(),
                linkId = UUID.randomUUID(),
                principalId = UUID.randomUUID(),
                providerId = BusinessAuthSchema.PROVIDER,
                providerRevision = 1L,
                issuer = BusinessAuthSchema.ISSUER,
                subject = "sub-ada",
                verifiedEmail = "ada@example.test",
            )
        attempt.toString() shouldNotContain "ada@example.test"
        attempt.toString() shouldNotContain "sub-ada"
        BusinessIdentityAttemptVerifier.FAIL_CLOSED.verifyAttempt(attempt) shouldBe
            AttemptVerificationResult.Refused("verifier_unavailable")
        val staged = stagedAttempt("ada@example.test", "sub-ada")
        BusinessDomainReceiptVerifier.FAIL_CLOSED.verifyCommittedReceipt(staged, "receipt") shouldBe
            DomainReceiptVerificationResult.Refused("verifier_unavailable")
    }

    private fun insertVerifiedProvider(
        id: UUID,
        registrationId: String,
        issuer: String,
    ) {
        schema.migrator.update(
            "INSERT INTO public.auth_providers (id, registration_id, protocol, state, system_enabled, display_name, " +
                "issuer_uri, discovery_uri, jwks_uri, callback_uri, client_id, credential_ref, owner_id) " +
                "VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, 'Later', ?, ?, ?, 'https://app.example/callback', 'cid', 'sealed:later:v1', 'test')",
            id,
            registrationId,
            issuer,
            "$issuer/.well-known/openid-configuration",
            "$issuer/jwks",
        )
        schema.migrator.update(
            "INSERT INTO public.auth_provider_namespaces (provider_id, provider_revision, namespace_kind, namespace_value, " +
                "subject_rule_id, evidence_revision, state) VALUES (?, 1, 'oidc_issuer', ?, 'oidc:sub:v1', 'test:1', 'VERIFIED')",
            id,
            issuer,
        )
    }

    private fun person(): UUID = UUID.randomUUID().also { identities.insertPrincipal(it, "human") }

    private fun identity(
        account: UUID,
        email: String,
    ): AuthIdentityRow? =
        directory.insertIdentityIfAbsent(
            id = UUID.randomUUID(),
            normalizedEmail = email,
            side = LoginSide.BUSINESS,
            localAccountId = account,
            state = DirectoryReservationState.PENDING,
            everActive = false,
            generation = directory.nextGeneration(),
            intentId = UUID.randomUUID(),
        )

    private fun binding(
        identity: AuthIdentityRow,
        subject: String,
    ): AuthIdentityBindingRow? =
        directory.insertBindingIfAbsent(
            id = UUID.randomUUID(),
            identityId = identity.id,
            side = identity.side,
            localAccountId = identity.localAccountId,
            credential =
                VerifiedCredentialInput(
                    BusinessAuthSchema.PROVIDER,
                    1L,
                    NamespaceKind.OIDC_ISSUER,
                    BusinessAuthSchema.ISSUER,
                    subject,
                ),
            state = DirectoryReservationState.PENDING,
            everActive = false,
            generation = directory.nextGeneration(),
            intentId = UUID.randomUUID(),
        )

    private fun stagedAttempt(
        email: String,
        subject: String,
    ): BusinessIdentityLinkAttemptRow {
        val person = person()
        val identity = identity(person, email).shouldNotBeNull()
        val binding = binding(identity, subject).shouldNotBeNull()
        val link = UUID.randomUUID()
        identities.insertIdentityLink(link, person, BusinessAuthSchema.ISSUER, subject, authBindingId = binding.id)
        return identities.insertIdentityLinkAttempt(
            attemptId = UUID.randomUUID(),
            linkId = link,
            principalId = person,
            providerId = BusinessAuthSchema.PROVIDER,
            providerRevision = 1L,
            authIdentityId = identity.id,
            authBindingId = binding.id,
            generation = binding.generation,
            expectedPinsJson = "{}",
        )
    }

    private fun setupService(port: SharedLoginDirectoryPort?) =
        BusinessSetupService(BusinessInstallationRepository(schema.runtime), identities, BusinessGrantRepository(schema.runtime), port)

    private fun reserve(
        setup: BusinessSetupService,
        target: UUID,
    ) = setup.reserveConfiguredSetup(
        VerifiedConfiguredSetupIntent(UUID.randomUUID(), "operator", "evidence-1", "configured_setup"),
        target,
        "owner@example.test",
    ) { "written" }

    private fun refusedSetup(
        setup: BusinessSetupService,
        target: UUID,
    ): String = shouldThrow<BusinessSetupException> { reserve(setup, target) }.code
}

/** Runs the caller's parent locks as the coordinator does, then answers what the test set. */
private class ScriptedDirectory(
    private val reads: SharedLoginDirectoryPort = mockk(),
) : SharedLoginDirectoryPort by reads {
    val commands = mutableListOf<DirectoryReservationCommand<*>>()
    var answer: (Any?) -> DirectoryReservationOutcome<Any?> = { error("No answer set") }

    @Suppress("UNCHECKED_CAST")
    override fun <T> execute(command: DirectoryReservationCommand<T>): DirectoryReservationOutcome<T> {
        commands += command
        command.lockParents()
        val value = command.sideLocalWrite(DirectoryWriteContext(null, null, false, false, 1L, null))
        return answer(value) as DirectoryReservationOutcome<T>
    }
}
