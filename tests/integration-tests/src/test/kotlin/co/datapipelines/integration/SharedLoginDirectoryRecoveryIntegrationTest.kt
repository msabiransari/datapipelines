package co.datapipelines.integration

import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * What the shared login directory holds after a lost connection, a lost answer and a restored backup (#1337 A.2): the
 * reservation, the account and the link always move together, and a repeat never makes a second owner.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginDirectoryRecoveryIntegrationTest {
    private val harness by lazy { BusinessMetadataContractHarness(SharedE2e.scratchDatabase("shared_login_recovery_1337")) }

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @BeforeEach
    fun resetDatabase() = harness.reset()

    @Test
    fun `a connection lost before commit leaves nothing and the same sign-in then succeeds on the other replica`() {
        harness.onTwoReplicas { one, two ->
            val seenInside = mutableListOf<Long>()
            runCatching {
                TransactionTemplate(one.transactionManager).executeWithoutResult {
                    one.systemUserService().signUp()
                    seenInside += requireNotNull(one.jdbc.queryForObject(OWNED_ROWS, Long::class.java))
                    val backend = requireNotNull(one.jdbc.queryForObject("SELECT pg_backend_pid()", Int::class.java))
                    harness.terminate(backend)
                }
            }.isFailure shouldBe true

            // The claim had written its rows inside the lost transaction, so the zero below is a rollback.
            seenInside shouldBe listOf(OWNED_BY_ONE_SIGN_UP)
            ownedRows() shouldBe 0L

            two.systemUserService().signUp().created shouldBe true
            ownedRows() shouldBe OWNED_BY_ONE_SIGN_UP
        }
    }

    @Test
    fun `an answer lost after commit is repeated on the other replica with the same receipt and no second row`() {
        harness.onTwoReplicas { one, two ->
            val biz = BusinessContractScenario(harness, one)
            val attempt = attempt(biz.human(biz.administrator()))
            val committed = one.enrollment.reservePending(attempt)
            val rows = ownedRows()

            val repeated = two.enrollment.reservePending(attempt)

            repeated.copy(correlationId = committed.correlationId) shouldBe committed
            ownedRows() shouldBe rows
            biz.number("SELECT count(*) FROM business_auth.identity_links WHERE id = '${attempt.linkId}'") shouldBe 1L
        }
    }

    @Test
    fun `a restored backup brings back exactly the accounts and keys it was taken with`() {
        val kept = harness.openReplica().use { it.systemUserService().signUp() }
        val checkpoint = harness.checkpoint()
        harness.openReplica().use { it.systemUserService().signUp("later@example.test", "sub-later").created shouldBe true }

        harness.restore(checkpoint)

        harness.openReplica().use { replica ->
            val users = replica.systemUserService()
            ownedRows() shouldBe OWNED_BY_ONE_SIGN_UP
            unmatchedRows() shouldBe 0L
            users.refreshReturningFederated(credential(SUBJECT), "Kept", null).user.id shouldBe kept.user.id
            shouldThrow<DirectoryReservationConflictException> { users.signUp(EMAIL, "sub-other") }

            val pin = kept.bindingPin.shouldNotBeNull()
            users.resetIdentity(kept.user.id, UUID.randomUUID()) shouldBe true
            pin.matches(replica.sharedDirectory.findBindingForSide(pin.id, LoginSide.SYSTEM), kept.user.id) shouldBe false
            replica.sharedDirectory.findActiveSystemBinding(kept.user.id).shouldBeNull()
        }
    }

    // ---- support ----------------------------------------------------------------------------------------------------

    private fun UserService.signUp(
        email: String = EMAIL,
        subject: String = SUBJECT,
    ) = claimFederatedLogin(email, "Person", null, "idp-example", subject, credential(subject))

    private fun credential(subject: String) = VerifiedCredentialInput(PROVIDER, 1L, NamespaceKind.OIDC_ISSUER, ISSUER, subject)

    private fun attempt(principal: UUID) =
        VerifiedBusinessEnrollmentAttempt(
            attemptId = UUID.randomUUID(),
            linkId = UUID.randomUUID(),
            principalId = principal,
            providerId = PROVIDER,
            providerRevision = 1L,
            issuer = ISSUER,
            subject = "business-subject",
            verifiedEmail = EMAIL,
        )

    private fun BusinessMetadataContractHarness.terminate(backend: Int) {
        // Only the owner of the scratch cluster may end another login's connection.
        onOwner { it.queryForObject("SELECT pg_terminate_backend(?)", Boolean::class.java, backend) } shouldBe true
    }

    private fun ownedRows(): Long = harness.migrator.queryForObject(OWNED_ROWS, Long::class.java) ?: 0L

    private fun unmatchedRows(): Long = harness.migrator.queryForObject(UNMATCHED_ROWS, Long::class.java) ?: 0L

    private companion object {
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val ISSUER = "https://idp.example"
        const val EMAIL = "recovery@example.test"
        const val SUBJECT = "sub-recovery"

        /** One identity, one binding and one human user. */
        const val OWNED_BY_ONE_SIGN_UP = 3L
        const val OWNED_ROWS =
            "SELECT (SELECT count(*) FROM public.auth_identities) + (SELECT count(*) FROM public.auth_identity_bindings) + " +
                "(SELECT count(*) FROM public.users WHERE kind = 'human')"
        const val UNMATCHED_ROWS =
            "SELECT count(*) FROM public.auth_identities i FULL JOIN (SELECT * FROM public.users WHERE kind = 'human') u " +
                "ON u.id = i.local_account_id WHERE i.id IS NULL OR u.id IS NULL"
    }
}
