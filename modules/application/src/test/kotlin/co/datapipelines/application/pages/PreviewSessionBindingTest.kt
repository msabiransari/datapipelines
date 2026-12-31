package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.MfaFactorStatus
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.SessionClaims
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.Workspace
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceMembership
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.PagesChannel
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.Base64
import java.util.Date
import java.util.UUID

class PreviewSessionBindingTest {
    private val actorId: UUID = UUID.randomUUID()
    private val workspaceId: UUID = UUID.randomUUID()
    private val providerId: UUID = UUID.randomUUID()
    private val nowSec: Long = 1_750_000_000L
    private val fixedClock: Clock = Clock.fixed(Instant.ofEpochSecond(nowSec), ZoneOffset.UTC)
    private val jwtSecret: String = Base64.getEncoder().encodeToString(ByteArray(32) { (it + 3).toByte() })
    private val realJwtService: JwtService = JwtService(JwtProperties(secret = jwtSecret), AuthProperties(), fixedClock)

    @Test
    fun `bindFromSessionCookie validates PWD and OIDC sessions and rejects invalid claims`() {
        val props = AuthProperties()
        val jwtService = mockk<JwtService>()
        every { jwtService.deriveSubkey(any()) } returns PreviewSessionBinding.subkey(realJwtService)
        val principal = sessionPrincipal(LoginMethod.OIDC, ProviderPin(providerId, 5L), (nowSec + 600L) * 1_000L)

        PreviewSessionBinding
            .bindFromSessionCookie(null, principal, workspaceId, PagesChannel.UI, jwtService, props, fixedClock)
            .shouldBeNull()
        every { jwtService.validate("bad-jwt") } throws IllegalArgumentException("bad jwt")
        PreviewSessionBinding
            .bindFromSessionCookie("bad-jwt", principal, workspaceId, PagesChannel.UI, jwtService, props, fixedClock)
            .shouldBeNull()

        val oidcClaims =
            sessionClaims(
                sub = actorId.toString(),
                iat = nowSec - 30L,
                expMs = (nowSec + 600L) * 1_000L,
                mfaAt = nowSec - 10L,
                mfaEpoch = 2,
                amr = "oidc",
                providerId = providerId.toString(),
                providerRev = 5L,
            )
        every { jwtService.validate("good-oidc") } returns oidcClaims
        val encoded =
            PreviewSessionBinding
                .bindFromSessionCookie("good-oidc", principal, workspaceId, PagesChannel.REST, jwtService, props, fixedClock)
                .shouldNotBeNull()
        val subkey = PreviewSessionBinding.subkey(realJwtService)
        val decoded = PreviewSessionBinding.verify(encoded, subkey).shouldNotBeNull()
        decoded.actorId shouldBe actorId
        decoded.workspaceId shouldBe workspaceId
        decoded.channel shouldBe PagesChannel.REST
        decoded.loginMethod shouldBe LoginMethod.OIDC
        decoded.mfaEpoch shouldBe 2
        decoded.providerPin shouldBe ProviderPin(providerId, 5L)

        val wrongSub = sessionClaims(UUID.randomUUID().toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec, 1)
        val expired = sessionClaims(actorId.toString(), nowSec - 100L, (nowSec - 1L) * 1_000L, nowSec - 10L, 1)
        val futureMfa = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec + 50L, 1)
        val noMfa = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, null, null)
        every { jwtService.validate("wrong-sub") } returns wrongSub
        every { jwtService.validate("expired") } returns expired
        every { jwtService.validate("future-mfa") } returns futureMfa
        every { jwtService.validate("no-mfa") } returns noMfa
        for (tok in listOf("wrong-sub", "expired", "future-mfa", "no-mfa")) {
            PreviewSessionBinding
                .bindFromSessionCookie(tok, principal, workspaceId, PagesChannel.UI, jwtService, props, fixedClock)
                .shouldBeNull()
        }
    }

    @Test
    fun `verify rejects tampered, malformed, unknown channel, unknown login method, bad timestamps, and bad provider pins`() {
        val subkey = PreviewSessionBinding.subkey(realJwtService)
        val claims =
            PreviewSessionClaims(
                actorId = actorId,
                workspaceId = workspaceId,
                channel = PagesChannel.UI,
                loginMethod = LoginMethod.PWD,
                mfaEpoch = 1,
                mfaAtSec = nowSec,
                jwtIatSec = nowSec,
                sessionAuthAtSec = nowSec,
                sessionExpiresAtMillis = (nowSec + 300L) * 1_000L,
                providerPin = null,
            )
        val valid = PreviewSessionBinding.encode(claims, subkey)
        PreviewSessionBinding.verify(valid, subkey).shouldNotBeNull().loginMethod shouldBe LoginMethod.PWD
        PreviewSessionBinding.verify(null, subkey).shouldBeNull()
        PreviewSessionBinding.verify("short|only", subkey).shouldBeNull()
        PreviewSessionBinding.verify(valid + "x", subkey).shouldBeNull()

        val parts = valid.split('|').dropLast(1)
        val badCases =
            listOf(
                parts.toMutableList().apply { this[3] = "Z" },
                parts.toMutableList().apply { this[4] = "X" },
                parts.toMutableList().apply { this[5] = "0" },
                parts.toMutableList().apply { this[6] = "nan" },
                parts.toMutableList().apply {
                    this[10] = "not-uuid"
                    this[11] = "1"
                },
                parts.toMutableList().apply {
                    this[10] = parts[1]
                    this[11] = ""
                },
            )
        for (bad in badCases) {
            PreviewSessionBinding.verify(signPayload(bad.joinToString("|"), subkey), subkey).shouldBeNull()
        }
    }

    @Test
    fun `EditorialSessionAuthority verifies hasVerifiedSiteManage, session expiry, and OIDC provider pin freshness`() {
        val userRepo = mockk<UserRepository>()
        val wsRepo = mockk<WorkspaceRepository>()
        val mfaRepo = mockk<MfaRepository>()
        val provRepo = mockk<AuthProviderRepository>()
        every { userRepo.findById(actorId) } returns
            User(
                id = actorId,
                email = "a@test",
                displayName = "Admin",
                provider = "oidc",
                providerSubject = "sub",
                isActive = true,
                isAdmin = false,
                createdAt = Instant.now(),
                updatedAt = Instant.now(),
            )
        every { wsRepo.findById(workspaceId) } returns
            Workspace(workspaceId, "ws", "WS", false, actorId, false, Instant.now(), null)
        every { wsRepo.membershipsOf(actorId) } returns
            listOf(WorkspaceMembership(workspaceId, "ws", WorkspaceRole.WORKSPACE_ADMIN, Instant.now()))
        every { mfaRepo.readLiveSessionAuthority(actorId) } returns
            LiveSessionAuthority(
                userId = actorId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
            )
        val activeProvider = mockk<AuthProviderRow>()
        every { activeProvider.isUsableForSystem(any()) } returns true
        every { activeProvider.revision } returns 7L
        every { provRepo.findProviderById(providerId) } returns activeProvider

        val authority = EditorialSessionAuthority(userRepo, wsRepo, mfaRepo, null, provRepo, fixedClock)
        val goodOidc = sessionPrincipal(LoginMethod.OIDC, ProviderPin(providerId, 7L), (nowSec + 300L) * 1_000L)
        authority.hasVerifiedSiteManage(goodOidc, workspaceId) shouldBe true
        authority.hasVerifiedSiteManage(null, workspaceId) shouldBe false

        val expiredPrincipal = sessionPrincipal(LoginMethod.PWD, null, (nowSec - 1L) * 1_000L)
        shouldThrow<DatapipelinesException> { authority.authorizeSiteManage(expiredPrincipal, workspaceId) }.code shouldBe
            AuthErrorCodes.SESSION_EXPIRED

        val noPinOidc = sessionPrincipal(LoginMethod.OIDC, null, (nowSec + 300L) * 1_000L)
        shouldThrow<DatapipelinesException> { authority.authorizeSiteManage(noPinOidc, workspaceId) }.code shouldBe
            AuthErrorCodes.SESSION_INVALID
        every { activeProvider.revision } returns 8L
        shouldThrow<DatapipelinesException> { authority.authorizeSiteManage(goodOidc, workspaceId) }.code shouldBe
            AuthErrorCodes.SESSION_INVALID
        authority.hasVerifiedSiteManage(goodOidc, workspaceId) shouldBe false
    }

    private fun sessionPrincipal(
        loginMethod: LoginMethod,
        providerPin: ProviderPin?,
        expiresAtMillis: Long,
    ): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = actorId,
            email = "a@test",
            displayName = "Admin",
            authMethod = AuthMethod.OIDC,
            workspaceName = "ws",
            workspace = WorkspaceContext(workspaceId, "ws", WorkspaceRole.WORKSPACE_ADMIN, false, false),
            mfaEpoch = 1,
            loginMethod = loginMethod,
            providerPin = providerPin,
            sessionExpiresAtMillis = expiresAtMillis,
        )

    @Suppress("LongParameterList")
    private fun sessionClaims(
        sub: String,
        iat: Long,
        expMs: Long,
        mfaAt: Long?,
        mfaEpoch: Int?,
        amr: String? = "pwd",
        providerId: String? = null,
        providerRev: Long? = null,
    ): SessionClaims {
        val claims = mockk<SessionClaims>()
        every { claims.subject } returns sub
        every { claims.expiration } returns Date(expMs)
        every { claims["iat"] } returns iat
        every { claims[JwtService.MFA_AT_CLAIM] } returns mfaAt
        every { claims[JwtService.MFA_EPOCH_CLAIM] } returns mfaEpoch
        every { claims[JwtService.AMR_CLAIM] } returns amr
        every { claims[JwtService.PROVIDER_ID_CLAIM] } returns providerId
        every { claims[JwtService.PROVIDER_REV_CLAIM] } returns providerRev
        return claims
    }

    private fun signPayload(
        payload: String,
        subkey: ByteArray,
    ): String {
        val mac =
            javax.crypto.Mac.getInstance("HmacSHA256").run {
                init(javax.crypto.spec.SecretKeySpec(subkey, "HmacSHA256"))
                Base64
                    .getUrlEncoder()
                    .withoutPadding()
                    .encodeToString(doFinal(payload.toByteArray(Charsets.UTF_8)))
            }
        return "$payload|$mac"
    }
}
