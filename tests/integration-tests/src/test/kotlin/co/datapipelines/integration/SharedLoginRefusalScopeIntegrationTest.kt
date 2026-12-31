package co.datapipelines.integration

import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.IdentityMismatchException
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.ProviderSignInGate
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.auth.business.VerifiedConfiguredSetupIntent
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * What a refused or aborted directory command leaves behind (#1337). A sign-in claims its login inside
 * the provider gate's transaction, so a refusal there must still let the caller answer, and is audited once either way.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginRefusalScopeIntegrationTest {
    private val harness by lazy { BusinessMetadataContractHarness(SharedE2e.scratchDatabase("shared_login_refusal_1337")) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @BeforeEach
    fun resetDatabase() = harness.reset()

    @Test
    fun `a claim refused under the provider gate is an answer the gate still commits`() {
        harness.openReplica().use { replica ->
            val users = replica.systemUserService()
            users.claim(OWNER, "sub-owner")
            val gate = ProviderSignInGate(replica.authProviders, replica.transactionManager)

            val decision =
                gate.underPin(PROVIDER_PIN, REGISTRATION) {
                    val refused = runCatching { users.claim("other@example.test", "sub-owner") }.exceptionOrNull()
                    replica.jdbc.update("UPDATE public.users SET display_name = 'After the refusal' WHERE email = ?", OWNER) shouldBe 1
                    refused.shouldBeInstanceOf<DirectoryReservationConflictException>().reasonCode
                }

            decision shouldBe ProviderSignInGate.Decision.Held(SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE)
            count("SELECT count(*) FROM public.users WHERE display_name = 'After the refusal'") shouldBe 1L
            count("SELECT count(*) FROM public.auth_identities WHERE normalized_email = 'other@example.test'") shouldBe 0L
            refusals() shouldBe 1L
        }
    }

    @Test
    fun `a refusal is audited once when the transaction it was called in rolls back`() {
        harness.openReplica().use { replica ->
            val users = replica.systemUserService()
            users.claim(OWNER, "sub-owner")

            TransactionTemplate(replica.transactionManager).executeWithoutResult { outer ->
                shouldThrow<DirectoryReservationConflictException> { users.claim("other@example.test", "sub-owner") }
                outer.setRollbackOnly()
            }

            refusals() shouldBe 1L
        }
    }

    @Test
    fun `a second login never joins an account that already has one`() {
        harness.openReplica().use { replica ->
            val users = replica.systemUserService()
            val owner = users.claim(OWNER, "sub-owner").user

            shouldThrow<IdentityMismatchException> { users.claim(OWNER, "sub-second") }
            // The directory refuses on its own rows too, even when the account row looks like one waiting for its first login.
            harness.migrator.update(
                "UPDATE public.users SET provider = 'bootstrap', provider_subject = email WHERE id = ?",
                owner.id,
            ) shouldBe 1
            shouldThrow<DirectoryReservationConflictException> { users.claim(OWNER, "sub-second") }.reasonCode shouldBe
                SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE

            count("SELECT count(*) FROM public.auth_identity_bindings") shouldBe 1L
            count("SELECT count(*) FROM public.auth_identity_bindings WHERE subject = 'sub-owner' AND state = 'ACTIVE'") shouldBe 1L
        }
    }

    @Test
    fun `an aborted attempt frees its own keys and never the address its setup declared`() {
        harness.openReplica().use { replica ->
            BusinessContractScenario(harness, replica)
            val users = replica.systemUserService()
            val target = UUID.randomUUID()
            replica.operators.reserveConfiguredSetup(
                VerifiedConfiguredSetupIntent(UUID.randomUUID(), "op-setup", "ev-setup", "configured_setup"),
                target,
                DECLARED,
            ) {
                replica.repositories.identity.insertPrincipal(target, "human")
                target
            }

            val first = replica.enrollment.reservePending(attempt(target))
            replica.enrollment.abortPending(first.attemptId, first.generation)

            count("SELECT count(*) FROM public.auth_identity_bindings") shouldBe 0L
            count("SELECT count(*) FROM public.auth_identities WHERE normalized_email = '$DECLARED' AND side = 'business'") shouldBe 1L
            shouldThrow<DirectoryReservationConflictException> { users.claim(DECLARED, "sub-system") }
            // The declared person can still start again, with the credential the first attempt released.
            replica.enrollment.reservePending(attempt(target)).principalId shouldBe target
        }
    }

    @Test
    fun `eight sign-ins of one new person at once make one account`() {
        harness.onTwoReplicas { one, two ->
            val start = CountDownLatch(1)
            val signIns =
                List(SIGN_INS) { n ->
                    val users = (if (n % 2 == 0) one else two).systemUserService()
                    CompletableFuture.supplyAsync {
                        check(start.await(BOUND_SECONDS, TimeUnit.SECONDS))
                        val created = users.claim(OWNER, "sub-owner")
                        // The next one of the same person finds the credential and refreshes the account it names.
                        users.refreshReturningFederated(credential("sub-owner"), "Person", null).user.id shouldBe created.user.id
                        created
                    }
                }
            start.countDown()
            val results = signIns.map { it.get(BOUND_SECONDS, TimeUnit.SECONDS) }

            results.count { it.created } shouldBe 1
            results.map { it.user.id }.distinct().size shouldBe 1
            count("SELECT count(*) FROM public.auth_identities WHERE side = 'system'") shouldBe 1L
            refusals() shouldBe 0L
        }
    }

    private fun attempt(principal: UUID) =
        VerifiedBusinessEnrollmentAttempt(
            attemptId = UUID.randomUUID(),
            linkId = UUID.randomUUID(),
            principalId = principal,
            providerId = PROVIDER_PIN.id,
            providerRevision = PROVIDER_PIN.revision,
            issuer = ISSUER,
            subject = "sub-business",
            verifiedEmail = DECLARED,
        )

    private fun UserService.claim(
        email: String,
        subject: String,
    ) = claimFederatedLogin(
        email = email,
        displayName = "Person",
        pictureUrl = null,
        provider = REGISTRATION,
        providerSubject = subject,
        credential = credential(subject),
    )

    private fun credential(subject: String) =
        VerifiedCredentialInput(PROVIDER_PIN.id, PROVIDER_PIN.revision, NamespaceKind.OIDC_ISSUER, ISSUER, subject)

    private fun refusals() = count("SELECT count(*) FROM public.auth_directory_audit WHERE outcome = 'CONFLICT'")

    private fun count(sql: String): Long = harness.migrator.queryForObject(sql, Long::class.java) ?: 0L

    private companion object {
        val PROVIDER_PIN = ProviderPin(UUID.fromString("00000000-0000-4000-8000-00000000a001"), 1L)
        const val ISSUER = "https://idp.example"
        const val REGISTRATION = "idp-example"
        const val SIGN_INS = 8
        const val BOUND_SECONDS = 30L
        const val DECLARED = "declared@example.test"
        const val OWNER = "owner@example.test"
    }
}
