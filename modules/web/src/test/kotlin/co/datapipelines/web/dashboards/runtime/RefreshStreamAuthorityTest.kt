package co.datapipelines.web.dashboards.runtime

import co.datapipelines.auth.ApiKey
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.ApiKeyRepository
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.web.sse.StreamBindingDirectory
import co.datapipelines.web.sse.StreamVerdict
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID

class RefreshStreamAuthorityTest {
    private val userId = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val opening = WorkspaceContext(UUID.randomUUID(), "alpha", WorkspaceRole.VIEWER)
    private val liveness = mockk<PrincipalLiveness>()
    private val workspaces = mockk<WorkspaceService>()
    private val users = mockk<UserService>()
    private val apiKeys = mockk<ApiKeyRepository>()
    private val mfaRepository = mockk<MfaRepository>()
    private val directory = StreamBindingDirectory(userId)
    private val authority = RefreshStreamAuthority(liveness, workspaces, users, apiKeys, mfaRepository, directory.port)
    private val subscriber =
        AuthenticatedPrincipal(
            userId = userId,
            email = "viewer@example.test",
            displayName = "Viewer",
            authMethod = AuthMethod.OIDC,
            workspace = opening,
            mfaEpoch = 1,
            ceremonyId = signIn,
        )

    private fun establishLiveSubscriber(
        factorStatus: MfaFactorStatus? = MfaFactorStatus.ACTIVE,
        factorEpoch: Int? = 1,
    ) {
        every { liveness.check(userId, null) } returns null
        every { mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = userId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = factorStatus,
                factorEpoch = factorEpoch,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
        every { users.snapshot(userId) } returns
            User(
                id = userId,
                email = "viewer@example.test",
                displayName = "Viewer",
                provider = "test",
                providerSubject = "viewer",
                isActive = true,
                isAdmin = false,
                createdAt = Instant.EPOCH,
                updatedAt = Instant.EPOCH,
            )
    }

    @Test
    fun `a different authorized workspace cannot keep an opening workspace stream alive`() {
        establishLiveSubscriber()
        val workspaceB = WorkspaceContext(UUID.randomUUID(), "beta", WorkspaceRole.VIEWER)
        every { workspaces.contextFor(any(), "alpha") } returns workspaceB
        every { workspaces.resolveForSession(any(), "alpha") } returns workspaceB

        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED

        verify(exactly = 1) { workspaces.contextFor(any(), "alpha") }
        verify(exactly = 0) { workspaces.resolveForSession(any(), any()) }
    }

    @Test
    fun `a same name replacement with a different workspace identity is refused`() {
        establishLiveSubscriber()
        val replacement = WorkspaceContext(UUID.randomUUID(), opening.name, WorkspaceRole.VIEWER)
        every { workspaces.contextFor(any(), opening.name) } returns replacement
        every { workspaces.resolveForSession(any(), opening.name) } returns replacement

        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED

        verify(exactly = 0) { workspaces.resolveForSession(any(), any()) }
    }

    @Test
    fun `a stream without an opening workspace context is refused`() {
        establishLiveSubscriber()

        authority.access(subscriber.copy(workspace = null)).verdict shouldBe StreamVerdict.REVOKED

        verify(exactly = 0) { workspaces.contextFor(any(), any()) }
    }

    @Test
    fun `an absent or unauthorized opening membership is refused`() {
        establishLiveSubscriber()
        every { workspaces.contextFor(any(), opening.name) } returns null

        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED
    }

    @Test
    fun `a same workspace remains authorized and derives execution projection from its current role`() {
        establishLiveSubscriber()
        every { workspaces.contextFor(any(), opening.name) } returns opening.copy(role = WorkspaceRole.AUTHOR)
        every { workspaces.resolveForSession(any(), opening.name) } returns opening.copy(role = WorkspaceRole.AUTHOR)

        authority.access(subscriber) shouldBe RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = true)
    }

    @Test
    fun `a workspace store failure remains a safe refusal`() {
        establishLiveSubscriber()
        every { workspaces.contextFor(any(), opening.name) } throws IllegalStateException("store unavailable")

        authority.access(subscriber) shouldBe RefreshStreamAccess(StreamVerdict.REVOKED, executionRead = false)
    }

    @Test
    fun `live MFA assurance allows matching epoch and revokes reset epoch, inactive factor, missing epoch, or DB failure (#1237 r9 C1)`() {
        every { workspaces.contextFor(any(), opening.name) } returns opening.copy(role = WorkspaceRole.AUTHOR)

        establishLiveSubscriber(factorStatus = MfaFactorStatus.ACTIVE, factorEpoch = 1)
        authority.access(subscriber) shouldBe RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = true)

        establishLiveSubscriber(factorStatus = MfaFactorStatus.ACTIVE, factorEpoch = 2)
        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED

        establishLiveSubscriber(factorStatus = MfaFactorStatus.INACTIVE, factorEpoch = 1)
        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED

        establishLiveSubscriber(factorStatus = MfaFactorStatus.ACTIVE, factorEpoch = 1)
        authority.access(subscriber.copy(mfaEpoch = null)).verdict shouldBe StreamVerdict.REVOKED

        every {
            mfaRepository.readLiveSessionAuthority(userId, signIn, any(), any())
        } throws DataAccessResourceFailureException("primary down")
        authority.access(subscriber).verdict shouldBe StreamVerdict.REVOKED
    }

    @Test
    fun `a transport-key subscriber stays allowed and never calls readLiveSessionAuthority (#1237 r9 C1)`() {
        val keyId = "dpk_DASHBOARDKEY"
        val keySubscriber =
            AuthenticatedPrincipal(
                userId = userId,
                email = "key@keys.invalid",
                displayName = "Dash Key",
                authMethod = AuthMethod.API_KEY,
                keyId = keyId,
                workspace = opening,
                keyRole = KeyRole.DASHBOARD_VIEWER,
            )
        every { apiKeys.findById(keyId) } returns
            ApiKey(
                id = keyId,
                userId = userId,
                name = "dash",
                keyHash = "hash",
                isRevoked = false,
                createdAt = Instant.EPOCH,
                lastUsedAt = null,
                expiresAt = null,
                workspaceId = opening.id,
                workspaceName = opening.name,
                kind = ApiKeyKind.DASHBOARD,
                role = KeyRole.DASHBOARD_VIEWER,
                createdBy = userId,
            )
        every { liveness.check(userId, PrincipalLiveness.Pin(opening.id, opening.name)) } returns null

        authority.access(keySubscriber) shouldBe RefreshStreamAccess(StreamVerdict.ALLOWED, executionRead = false)
        verify(exactly = 0) { mfaRepository.readLiveSessionAuthority(any(), any(), any(), any()) }
        verify(exactly = 0) { directory.port.findBindingForSide(any(), any()) }
    }

    /** #1338 r6 S1 (C2S-2): a provider session's refresh stream needs its live binding; a password one reads none. */
    @Test
    fun `a provider session's refresh stream needs its live binding and a password session's stream reads no binding`() {
        establishLiveSubscriber()
        every { workspaces.contextFor(any(), opening.name) } returns opening

        directory.assertEveryRow(subscriber, authority::verdict)
    }
}
