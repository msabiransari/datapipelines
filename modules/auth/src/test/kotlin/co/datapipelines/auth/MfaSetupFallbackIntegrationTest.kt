package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.security.SecureRandom
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** Exercises both manual-only ceremonies against the migrated metadata schema. */
class MfaSetupFallbackIntegrationTest {
    @Test
    fun `oversized provisioning URI still allows enrollment and replacement with the manual key`() {
        val dataSource = SharedPostgres.dataSource()
        val jdbc = NamedParameterJdbcTemplate(dataSource)
        val users = UserRepository(jdbc)
        val service = createService(users, jdbc, DataSourceTransactionManager(dataSource))
        val identity = UUID.randomUUID().toString()
        val user =
            users.insertHumanFixture(
                // The longest storable address (320 characters, #1337); each letter is nine characters of the encoded URI.
                identity + "漢".repeat(270) + "@example.test",
                "Long account",
                null,
                "test",
                identity,
                isAdmin = false,
            )

        try {
            val key = enroll(service, user)
            replace(service, user, key)
        } finally {
            val tables = listOf("member_mfa_challenges", "member_mfa_enrollment_authorizations", "member_authenticators")
            for (table in tables) {
                jdbc.jdbcTemplate.update("DELETE FROM public.$table WHERE member_id = ?", user.id)
            }
            jdbc.jdbcTemplate.update("DELETE FROM public.users WHERE id = ?", user.id)
        }
    }

    private fun enroll(
        service: MfaService,
        user: User,
    ): String {
        val authorization =
            checkNotNull(service.recoverMember(user.id, actorUserId = null, issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP))
        val login = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        val display =
            service
                .startEnrollment(login.rawToken, authorization.enrollmentToken, null)
                .shouldBeInstanceOf<MfaService.EnrollStartResult.DisplayOnce>()
                .display
        assertManualOnly(display, user)
        val otherLogin = service.beginPrimaryLogin(user, LoginMethod.OIDC, user.provider)
        service.startEnrollment(otherLogin.rawToken, authorization.enrollmentToken, null) shouldBe
            MfaService.EnrollStartResult.Rejected(exhausted = false)

        val code = TotpEngine.codeAt(display.manualSecret, TotpEngine.stepFor(NOW))
        service.verifyEnrollment(login.rawToken, code, null, null, null).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
        return display.manualSecret
    }

    private fun replace(
        service: MfaService,
        user: User,
        oldKey: String,
    ) {
        val principal =
            AuthenticatedPrincipal(
                userId = user.id,
                email = user.email,
                displayName = user.displayName,
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.OIDC,
                primaryAtEpochSeconds = NOW.epochSecond,
            )
        val step = TotpEngine.stepFor(NOW)
        val challenge =
            service
                .startReplacement(principal, TotpEngine.codeAt(oldKey, step + 1), currentPassword = null, clientIp = null)
                .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()
        assertManualOnly(challenge.display, user)
        val code = TotpEngine.codeAt(challenge.display.manualSecret, step)
        service.verifyReplacement(principal, challenge.rawTxToken, code, null).shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
        service.verifyReplacement(principal, challenge.rawTxToken, code, null) shouldBe MfaService.VerifyResult.MissingOrExpired
    }

    private fun assertManualOnly(
        display: MfaService.EnrollmentDisplay,
        user: User,
    ) {
        (display.qrDataUri == null) shouldBe true
        display.manualSecret.length shouldBe 32
        (display.otpauthUri == TotpEngine.otpauthUri(user.email, display.manualSecret)) shouldBe true
    }

    private fun createService(
        users: UserRepository,
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: DataSourceTransactionManager,
    ): MfaService {
        val properties = AuthProperties()
        val cache = AuthCache(properties)
        val audit = mockk<AuditLogger>(relaxUnitFun = true)
        val workspaces = mockk<WorkspaceService>()
        every { workspaces.workspaceForLogin(any(), any(), any()) } returns null
        val jwtKey = ByteArray(32).also(SecureRandom()::nextBytes)
        val jwt = JwtService(JwtProperties(Base64.getEncoder().encodeToString(jwtKey)), properties)
        val repository = MfaRepository(jdbc)
        val userService = UserService(users, cache, properties, audit)
        val completion = MfaLoginCompletion(repository, workspaces, userService, jwt, audit, transactionManager)
        return MfaService(
            repository = repository,
            userRepository = users,
            authCache = cache,
            localPasswordService = mockk<LocalPasswordService>(),
            secretHasher = mockk<SecretHasher>(),
            sealer = MfaSealer(TestMfaSupport.sealer),
            loginCompletion = completion,
            admissionLimiter = TestMfaSupport.permissiveLimiter,
            auditLogger = audit,
            authProperties = properties,
            transactionManager = transactionManager,
            clock = { NOW },
        )
    }

    private companion object {
        val NOW: Instant = Instant.parse("2026-12-12T12:00:00Z")
    }
}
