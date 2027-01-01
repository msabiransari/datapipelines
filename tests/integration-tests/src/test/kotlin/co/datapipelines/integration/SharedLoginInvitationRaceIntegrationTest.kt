package co.datapipelines.integration

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.SessionInvalidException
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.util.Base64
import java.util.UUID

/**
 * A pending workspace invitation against the changes that race its consumption or its creation, on two replicas over
 * real PostgreSQL (#1337 A.2): only the live System human of the invited address turns it into a membership.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginInvitationRaceIntegrationTest {
    private val harness by lazy { BusinessMetadataContractHarness(SharedE2e.scratchDatabase("shared_login_invite_1337")) }
    private val props = AuthProperties()
    private val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(32) { (it * 7 + 1).toByte() })), props)

    @BeforeAll
    fun startDatabase() = harness.provisionAndMigrate()

    @BeforeEach
    fun resetDatabase() = harness.reset()

    @Test
    fun `an identity reset and a completing sign-in leave the invitation to whichever commits first`() {
        raceCompletionAgainst { users, target, actor -> users.resetIdentity(target, actor) }
    }

    @Test
    fun `a disable and a completing sign-in leave the invitation to whichever commits first`() {
        raceCompletionAgainst { users, target, actor -> users.deactivate(target, actor) }
    }

    private fun raceCompletionAgainst(change: (UserService, UUID, UUID) -> Boolean) {
        listOf(true, false).forEach { changeFirst ->
            harness.reset()
            harness.onTwoReplicas { one, two ->
                val admin = one.systemUserService()
                val claimed = admin.claimFederatedLogin(INVITED, "I", null, REGISTRATION, SUBJECT, credential(SUBJECT))
                invite(one, admin)
                val signIn = SystemSignInScenario(two, two.systemUserService(), jwt, props)
                signIn.enroll(claimed.user) // before the race: enrolling inside it would queue on the held row by itself
                val changes = { change(admin, claimed.user.id, UUID.randomUUID()) }
                val completes = { runCatching { signIn.complete(claimed.user, claimed.bindingPin.shouldNotBeNull(), PROVIDER_PIN) } }
                val hold = "SELECT id FROM public.users WHERE id = '${claimed.user.id}' FOR UPDATE"

                withClue("changeFirst=$changeFirst") {
                    if (changeFirst) {
                        val (changed, completed) = harness.race(hold, first = changes, second = completes)
                        changed shouldBe true
                        completed.exceptionOrNull().shouldBeInstanceOf<SessionInvalidException>()
                        memberships(claimed.user) shouldBe 0L
                        invitations() shouldBe 1L
                        successAudits(claimed.user) shouldBe 0L
                    } else {
                        harness.race(hold, first = completes, second = changes).second shouldBe true
                        memberships(claimed.user) shouldBe 1L
                        invitations() shouldBe 0L
                    }
                }
            }
        }
    }

    @Test
    fun `an invitation created while Business reserves the address gets the ordinary answer and is never consumed`() {
        harness.onTwoReplicas { one, two ->
            val biz = BusinessContractScenario(harness, one)
            val person = biz.human(biz.administrator())
            val users = one.systemUserService()
            val (workspaces, admin) = workspace(one, users)
            val add = { workspaces.addMember(admin, WORKSPACE, INVITED, WorkspaceRole.AUTHOR) }
            val expected = WorkspaceService.AddMemberOutcome.Invited(INVITED, WorkspaceRole.AUTHOR)

            TransactionTemplate(two.transactionManager).executeWithoutResult {
                two.enrollment.reservePending(attempt(person)).principalId shouldBe person
                add() shouldBe expected
            }
            add() shouldBe expected

            invitations() shouldBe 1L
            shouldThrow<DirectoryReservationConflictException> {
                users.claimFederatedLogin(INVITED, "I", null, REGISTRATION, "other", credential("other"))
            }
            invitations() shouldBe 1L
            count("SELECT count(*) FROM public.users WHERE email = '$INVITED'") shouldBe 0L
        }
    }

    // ---- support ----------------------------------------------------------------------------------------------------

    private fun invite(
        replica: BusinessContractReplica,
        users: UserService,
    ) {
        // The invited person already has an account, so the invitation is one the disabled state left pending.
        val (_, admin) = workspace(replica, users)
        harness.migrator.update(
            "INSERT INTO public.workspace_invitations (workspace_id, email, role, invited_by) " +
                "SELECT id, ?, 'author', ? FROM public.workspaces WHERE name = ?",
            INVITED,
            admin.userId,
            WORKSPACE,
        ) shouldBe 1
    }

    private fun workspace(
        replica: BusinessContractReplica,
        users: UserService,
    ): Pair<WorkspaceService, AuthenticatedPrincipal> {
        val admin = users.createLocalAccount("race-admin@example.test", "Race Admin")
        harness.migrator.update("INSERT INTO public.workspaces (id, name, display_name) VALUES (gen_random_uuid(), ?, 'Race')", WORKSPACE)
        val principal = AuthenticatedPrincipal(admin.id, admin.email, admin.displayName, AuthMethod.OIDC, superAdmin = true)
        return SystemSignInScenario(replica, users, jwt, props).workspaces to principal
    }

    private fun attempt(principal: UUID) =
        VerifiedBusinessEnrollmentAttempt(
            attemptId = UUID.randomUUID(),
            linkId = UUID.randomUUID(),
            principalId = principal,
            providerId = PROVIDER_PIN.id,
            providerRevision = PROVIDER_PIN.revision,
            issuer = ISSUER,
            subject = "business-subject",
            verifiedEmail = INVITED,
        )

    private fun credential(subject: String) =
        VerifiedCredentialInput(PROVIDER_PIN.id, PROVIDER_PIN.revision, NamespaceKind.OIDC_ISSUER, ISSUER, subject)

    private fun memberships(user: User) = count("SELECT count(*) FROM public.workspace_members WHERE user_id = '${user.id}'")

    private fun invitations() = count("SELECT count(*) FROM public.workspace_invitations WHERE email = '$INVITED'")

    private fun successAudits(user: User) =
        count("SELECT count(*) FROM public.audit_log WHERE event = 'auth.login.success' AND user_id = '${user.id}'")

    private fun count(sql: String): Long = harness.migrator.queryForObject(sql, Long::class.java) ?: 0L

    private companion object {
        val PROVIDER_PIN = ProviderPin(UUID.fromString("00000000-0000-4000-8000-00000000a001"), 1L)
        const val ISSUER = "https://idp.example"
        const val REGISTRATION = "idp-example"
        const val SUBJECT = "sub-invited"
        const val INVITED = "invited@example.test"
        const val WORKSPACE = "invitation-race"
    }
}
