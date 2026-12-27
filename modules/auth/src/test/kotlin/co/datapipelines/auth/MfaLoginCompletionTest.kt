package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.SimpleTransactionStatus
import java.time.Instant
import java.util.UUID

class MfaLoginCompletionTest {
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `verified completion announces only a notice it takes`(taken: Boolean) {
        val user =
            User(
                id = UUID.randomUUID(),
                email = "member@example.test",
                displayName = "Member",
                provider = "member-provider",
                providerSubject = "subject",
                isActive = true,
                isAdmin = false,
                createdAt = Instant.EPOCH,
                updatedAt = Instant.EPOCH,
            )
        val challenge = mockk<MfaChallenge>()
        every { challenge.id } returns UUID.randomUUID()
        every { challenge.loginMethod } returns LoginMethod.OIDC
        every { challenge.provider } returns "original-transaction-provider"
        every { challenge.primaryAuthenticatedAt } returns Instant.EPOCH
        every { challenge.returnTo } returns "/dashboard"
        every { challenge.providerPin } returns null
        every { challenge.bindingPin } returns null

        val workspaces = mockk<WorkspaceService>()
        val workspace = mockk<WorkspaceContext>()
        every { workspace.name } returns "resolved"
        every { workspaces.workspaceForLogin(user, user.email, LoginMethod.OIDC) } returns workspace
        val users = mockk<UserService>(relaxUnitFun = true)
        val repository = mockk<MfaRepository>()
        every { repository.takeNewUserNotice(user.id) } returns taken
        val signIn = UUID.randomUUID()
        val jwt = mockk<JwtService>()
        every { jwt.issue(any(), any(), any(), any(), any(), any(), 1_000L, any(), any(), any(), any(), signIn) } returns "test-session"
        val txManager = mockk<PlatformTransactionManager>(relaxUnitFun = true)
        every { txManager.getTransaction(any()) } returns SimpleTransactionStatus()
        val signIns = mockk<SystemSignInOpener>()
        every { signIns.open(user.id, LoginMethod.OIDC, any(), 1, Instant.EPOCH) } returns SessionSignIn(signIn, 1_000L)
        val notices = RecordingNotices()

        MfaLoginCompletion(repository, workspaces, users, jwt, mockk(relaxUnitFun = true), txManager, signIns, notices)
            .completeLogin(user, challenge, factorEpoch = 1, now = Instant.EPOCH, sourceIp = null, userAgent = null)

        notices.calls shouldBe if (taken) listOf(Notice(user.id, "self-service via member-provider", "resolved")) else emptyList()
    }

    private data class Notice(
        val memberId: UUID,
        val createdBy: String,
        val workspace: String?,
    )

    private class RecordingNotices : MailNotices by MailNotices.NONE {
        val calls = mutableListOf<Notice>()

        override fun newUser(
            user: User,
            createdBy: String,
            workspace: String?,
        ) {
            calls += Notice(user.id, createdBy, workspace)
        }
    }
}
