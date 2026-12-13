package co.datapipelines.auth

import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1237 r2 C8 / r11 D2 group J: a value that carries a live secret never prints it from `toString` —
 * a stray log line, a failed-assertion message or a debugger view must not leak a pre-session token,
 * an enrollment display seed, a recovery token, a replacement transaction token or a session JWT.
 * Synthetic secrets only.
 */
class MfaSecretRedactionTest {
    @Test
    fun `PreSessionStarted redacts its raw token`() {
        val text =
            MfaService
                .PreSessionStarted(
                    rawToken = PRE_SESSION_TOKEN,
                    purpose = MfaChallengePurpose.entries.first(),
                    redirectPath = "/auth/mfa/challenge",
                ).toString()
        text shouldNotContain PRE_SESSION_TOKEN
        text shouldContain "[REDACTED]"
    }

    @Test
    fun `EnrollmentDisplay redacts its manual secret, otpauth URI and QR payload`() {
        val text =
            MfaService
                .EnrollmentDisplay(
                    manualSecret = SEED,
                    otpauthUri = "otpauth://totp/dp:member?secret=$SEED",
                    qrDataUri = "data:image/svg+xml;base64,SYNTHETICQR",
                    accountLabel = "Member (member@e2e.test)",
                ).toString()
        text shouldNotContain SEED
        text shouldNotContain "otpauth://"
        text shouldNotContain "SYNTHETICQR"
        text shouldContain "[REDACTED]"
    }

    @Test
    fun `RecoveryIssued redacts its enrollment token`() {
        val text =
            MfaService
                .RecoveryIssued(
                    memberId = UUID.fromString("00000000-0000-0000-0000-000000000001"),
                    epoch = 2,
                    enrollmentToken = RECOVERY_TOKEN,
                    expiresAt = Instant.parse("2026-12-12T12:15:00Z"),
                ).toString()
        text shouldNotContain RECOVERY_TOKEN
        text shouldContain "[REDACTED]"
    }

    @Test
    fun `ReplaceStartResult DisplayOnce redacts its transaction token and the seed it displays`() {
        val text =
            MfaService.ReplaceStartResult
                .DisplayOnce(
                    rawTxToken = TX_TOKEN,
                    display =
                        MfaService.EnrollmentDisplay(
                            manualSecret = SEED,
                            otpauthUri = "otpauth://totp/dp:member?secret=$SEED",
                            qrDataUri = "data:image/svg+xml;base64,AAAA",
                            accountLabel = "Member (member@e2e.test)",
                        ),
                ).toString()
        text shouldNotContain TX_TOKEN
        text shouldNotContain SEED
        text shouldNotContain "otpauth://"
        text shouldContain "[REDACTED]"
    }

    @Test
    fun `CompletedSession redacts its session JWT`() {
        val text =
            MfaLoginCompletion
                .CompletedSession(
                    jwt = SESSION_JWT,
                    activeWorkspace = "ws-a",
                    returnTo = "/dashboard",
                ).toString()
        text shouldNotContain SESSION_JWT
        text shouldNotContain "eyJ"
        text shouldContain "[REDACTED]"
    }

    @Test
    fun `MemberAuthenticator and MfaChallenge toString omit sealed secrets`() {
        val now = Instant.parse("2026-12-12T12:00:00Z")
        val memberId = UUID.fromString("00000000-0000-0000-0000-000000000002")
        val secretBytes = "synthetic-sealed-secret-bytes".toByteArray()
        val factorText =
            MemberAuthenticator(
                memberId = memberId,
                status = MfaFactorStatus.ACTIVE,
                epoch = 1,
                secretSealed = secretBytes,
                encryptionKeyVersion = 1,
                lastAcceptedStep = 10L,
                enrolledAt = now,
                resetAt = null,
                createdAt = now,
                updatedAt = now,
            ).toString()
        factorText shouldNotContain "secretSealed"
        factorText shouldContain "epoch=1"

        val challengeText =
            MfaChallenge(
                id = UUID.fromString("00000000-0000-0000-0000-000000000003"),
                memberId = memberId,
                purpose = MfaChallengePurpose.LOGIN_ENROLL,
                loginMethod = LoginMethod.PWD,
                provider = "local",
                primaryAuthenticatedAt = now,
                returnTo = "/dashboard",
                handoffId = null,
                enrollmentAuthId = null,
                pendingSecretSealed = secretBytes,
                pendingEncryptionKeyVersion = 1,
                authorizedFactorEpoch = null,
                failedAttempts = 0,
                maxAttempts = 5,
                expiresAt = now.plusSeconds(300),
                consumedAt = null,
                createdAt = now,
            ).toString()
        challengeText shouldNotContain "pendingSecretSealed"
        challengeText shouldContain "purpose=LOGIN_ENROLL"
    }

    private companion object {
        const val PRE_SESSION_TOKEN = "synthetic-pre-session-token-c8-0001"
        const val TX_TOKEN = "synthetic-replace-tx-token-c8-0002"
        const val RECOVERY_TOKEN = "synthetic-recovery-token-c8-0003"
        const val SEED = "JBSWY3DPEHPK3PXPSYNTHETICC8"
        val SESSION_JWT =
            listOf(
                "eyJhbGciOiJIUzI1NiJ9",
                "eyJzdWIiOiJzeW50aGV0aWMtYzgifQ",
                "c3ludGhldGljLXNpZ25hdHVyZQ",
            ).joinToString(".")
    }
}
