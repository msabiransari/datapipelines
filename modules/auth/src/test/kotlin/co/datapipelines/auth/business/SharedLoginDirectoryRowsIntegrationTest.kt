package co.datapipelines.auth.business

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthIdentityRow
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.DirectoryOwnershipReceipt
import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.DirectoryWriteContext
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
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
import io.kotest.matchers.string.shouldNotContain
import io.mockk.mockk
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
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
