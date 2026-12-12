package co.datapipelines.auth

import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test

/**
 * #1237 r2 C8: a value that carries a live secret never prints it from `toString` — a stray log
 * line, a failed-assertion message or a debugger view must not leak a pre-session token, a
 * replacement transaction token or a session JWT. Synthetic secrets only.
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

    private companion object {
        const val PRE_SESSION_TOKEN = "synthetic-pre-session-token-c8-0001"
        const val TX_TOKEN = "synthetic-replace-tx-token-c8-0002"
        const val SEED = "JBSWY3DPEHPK3PXPSYNTHETICC8"
        const val SESSION_JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJzeW50aGV0aWMtYzgifQ.c3ludGhldGljLXNpZ25hdHVyZQ"
    }
}
