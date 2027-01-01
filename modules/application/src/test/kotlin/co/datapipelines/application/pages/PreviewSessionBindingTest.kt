package co.datapipelines.application.pages

import co.datapipelines.auth.AuthErrorCodes
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LiveSessionAssurance
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LiveSessionAuthorityOutcome
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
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
import io.kotest.matchers.types.shouldBeInstanceOf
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
    private val signIn: UUID = UUID.randomUUID()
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
        decoded.ceremonyId shouldBe signIn

        val wrongSub = sessionClaims(UUID.randomUUID().toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec, 1)
        val expired = sessionClaims(actorId.toString(), nowSec - 100L, (nowSec - 1L) * 1_000L, nowSec - 10L, 1)
        val futureMfa = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec + 50L, 1)
        val noMfa = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, null, null)
        every { jwtService.validate("wrong-sub") } returns wrongSub
        every { jwtService.validate("expired") } returns expired
        every { jwtService.validate("future-mfa") } returns futureMfa
        every { jwtService.validate("no-mfa") } returns noMfa
        val noSignIn = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec, 1, signInId = null)
        val badSignIn = sessionClaims(actorId.toString(), nowSec, (nowSec + 60L) * 1_000L, nowSec, 1, signInId = "not-uuid")
        every { jwtService.validate("no-sign-in") } returns noSignIn
        every { jwtService.validate("bad-sign-in") } returns badSignIn
        for (tok in listOf("wrong-sub", "expired", "future-mfa", "no-mfa", "no-sign-in", "bad-sign-in")) {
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
                ceremonyId = signIn,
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
                parts.toMutableList().apply { this[12] = "not-uuid" },
                parts.dropLast(1).toMutableList().apply { this[0] = "v1" },
            )
        for (bad in badCases) {
            PreviewSessionBinding.verify(signPayload(bad.joinToString("|"), subkey), subkey).shouldBeNull()
        }
    }

    @Test
    fun `OIDC binding with maximum epochs and revision fits the preview store`() {
        val claims =
            PreviewSessionClaims(
                actorId = actorId,
                workspaceId = workspaceId,
                channel = PagesChannel.REST,
                loginMethod = LoginMethod.OIDC,
                mfaEpoch = Int.MAX_VALUE,
                mfaAtSec = nowSec,
                jwtIatSec = nowSec,
                sessionAuthAtSec = nowSec,
                sessionExpiresAtMillis = (nowSec + 300L) * 1_000L,
                providerPin = ProviderPin(providerId, Long.MAX_VALUE),
                ceremonyId = signIn,
            )
        val key = PreviewSessionBinding.subkey(realJwtService)
        val value = PreviewSessionBinding.encode(claims, key)
        (value.length <= 256) shouldBe true
        PreviewSessionBinding.verify(value, key) shouldBe claims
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
        val live =
            LiveSessionAuthority(
                userId = actorId,
                isActive = true,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = MfaFactorStatus.ACTIVE,
                factorEpoch = 1,
                holdsDirectoryLogin = true,
                holdsSignIn = true,
            )
        every { mfaRepo.readLiveSessionAuthority(actorId, any(), any(), any()) } returns live.copy(holdsSignIn = false)
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, 1, null) } returns live
        val activeProvider = mockk<AuthProviderRow>()
        every { activeProvider.isUsableForSystem(any()) } returns true
        every { activeProvider.revision } returns 7L
        every { provRepo.findProviderById(providerId) } returns activeProvider

        val authority = EditorialSessionAuthority(userRepo, wsRepo, mfaRepo, null, provRepo, fixedClock)
        val goodOidc = sessionPrincipal(LoginMethod.OIDC, ProviderPin(providerId, 7L), (nowSec + 300L) * 1_000L)
        authority.hasVerifiedSiteManage(goodOidc, workspaceId) shouldBe true
        verifyRevocationOnlyRefusal(authority, mfaRepo, live, goodOidc)
        authority.hasVerifiedSiteManage(null, workspaceId) shouldBe false
        // A session that names no sign-in, or one that is not this member's live one, manages nothing (#1239).
        authority.hasVerifiedSiteManage(goodOidc.copy(ceremonyId = null), workspaceId) shouldBe false
        authority.hasVerifiedSiteManage(goodOidc.copy(ceremonyId = UUID.randomUUID()), workspaceId) shouldBe false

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

    private fun verifyRevocationOnlyRefusal(
        authority: EditorialSessionAuthority,
        mfaRepo: MfaRepository,
        live: LiveSessionAuthority,
        goodOidc: AuthenticatedPrincipal,
    ) {
        val unverified = goodOidc.copy(mfaEpoch = null, revocationEpoch = 1)
        every { mfaRepo.mode } returns ManagementMfaMode.NOT_REQUIRED
        every { mfaRepo.readLiveSessionAuthority(actorId, signIn, null, 1) } returns live
        every { mfaRepo.readLiveSessionAuthorityForShare(actorId, signIn, null, 1) } returns live
        LiveSessionAssurance.check(mfaRepo, actorId, null, 1, signIn).shouldBeInstanceOf<LiveSessionAuthorityOutcome.Valid>()
        authority.hasVerifiedSiteManage(unverified, workspaceId) shouldBe false
        LiveSessionAssurance.checkForShare(mfaRepo, actorId, null, 1, signIn).shouldBeInstanceOf<LiveSessionAuthorityOutcome.Valid>()
        shouldThrow<DatapipelinesException> {
            authority.authorizeSiteManage(unverified, workspaceId, insideTransaction = true)
        }.code shouldBe AuthErrorCodes.MFA_REQUIRED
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
            ceremonyId = signIn,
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
        signInId: String? = signIn.toString(),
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
        every { claims[JwtService.SIGN_IN_CLAIM] } returns signInId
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
