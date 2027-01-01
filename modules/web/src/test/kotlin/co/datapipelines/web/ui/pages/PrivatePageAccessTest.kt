package co.datapipelines.web.ui.pages

import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.util.UUID

class PrivatePageAccessTest {
    private val member = UUID.randomUUID()
    private val workspace = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val principal =
        AuthenticatedPrincipal(
            member,
            "reader@test.invalid",
            "Reader",
            AuthMethod.OIDC,
            workspace = WorkspaceContext(workspace, "pages", WorkspaceRole.WORKSPACE_ADMIN),
            mfaEpoch = 1,
            ceremonyId = signIn,
            sessionExpiresAtMillis = Long.MAX_VALUE,
        )
    private val live =
        LiveSessionAuthority(
            userId = member,
            isActive = true,
            isAdmin = false,
            kind = UserKind.HUMAN,
            factorStatus = MfaFactorStatus.ACTIVE,
            factorEpoch = 1,
            holdsDirectoryLogin = true,
            holdsSignIn = true,
        )
    private val factors = mockk<MfaRepository>()
    private val view = mockk<LensedView>()
    private val access =
        PrivatePageAccess(
            mockk<WorkspaceRepository> {
                every { findById(workspace) } returns Workspace(workspace, "pages", "Pages", false, member, false, Instant.now(), null)
                every { roleOf(workspace, member) } returns WorkspaceRole.WORKSPACE_ADMIN
            },
            factors,
            mockk(),
            PromoterLens { view },
        )

    @AfterEach
    fun clear() = SecurityContextHolder.clearContext()

    private fun read(session: AuthenticatedPrincipal): LensedView? {
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(session, null, emptyList())
        return access.view(workspace)
    }

    @Test
    fun `a verified session reads with its own live sign-in`() {
        every { factors.readLiveSessionAuthority(member, signIn, 1, null) } returns live
        read(principal) shouldBe view
        verify(exactly = 1) { factors.readLiveSessionAuthority(member, signIn, 1, null) }
    }

    @Test
    fun `ending the sign-in ends access`() {
        every { factors.readLiveSessionAuthority(member, signIn, 1, null) } returns live andThen live.copy(holdsSignIn = false)
        read(principal) shouldBe view
        read(principal).shouldBeNull()
    }

    @Test
    fun `a session without a sign-in gets no view`() {
        every { factors.readLiveSessionAuthority(member, null, 1, null) } returns live
        read(principal.copy(ceremonyId = null)).shouldBeNull()
    }

    @Test
    fun `a live revocation epoch alone gets no view`() {
        val unverified = principal.copy(mfaEpoch = null, revocationEpoch = 1)
        every { factors.mode } returns ManagementMfaMode.NOT_REQUIRED
        every { factors.readLiveSessionAuthority(member, signIn, null, 1) } returns live
        LiveSessionAssurance.check(factors, member, null, 1, signIn).shouldBeInstanceOf<LiveSessionAuthorityOutcome.Valid>()
        read(unverified).shouldBeNull()
    }
}
