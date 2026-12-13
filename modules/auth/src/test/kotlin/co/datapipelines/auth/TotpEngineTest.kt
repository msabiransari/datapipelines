package co.datapipelines.auth

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.time.Instant

/**
 * Unit tests for [TotpEngine] (#1237, dp-auth-spec §4): RFC 6238 SHA-1 vectors, ±1 step window,
 * strict monotonic `lastAcceptedStep` replay rejection, input validation, and `otpauth://` URI.
 */
class TotpEngineTest {
    @Test
    fun `matches RFC 6238 SHA-1 test vectors for 6-digit codes`() {
        // RFC 6238 Appendix B ASCII key "12345678901234567890" -> Base32 GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ
        val rfcSeed = "GEZDGNBVGY3TQOJQGEZDGNBVGY3TQOJQ"
        TotpEngine.codeAt(rfcSeed, 59L / 30L) shouldBe "287082"
        TotpEngine.codeAt(rfcSeed, 1_111_111_109L / 30L) shouldBe "081804"
        TotpEngine.codeAt(rfcSeed, 1_234_567_890L / 30L) shouldBe "005924"
    }

    @Test
    fun `accepts current step and plus or minus one step and rejects outside the window`() {
        val seed = TotpEngine.generateBase32Seed()
        val now = Instant.ofEpochSecond(1_700_000_100L)
        val center = TotpEngine.stepFor(now)

        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center - 1), now) shouldBe (center - 1)
        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center), now) shouldBe center
        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center + 1), now) shouldBe (center + 1)

        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center - 2), now).shouldBeNull()
        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center + 2), now).shouldBeNull()
    }

    @Test
    fun `enforces strictly monotonic lastAcceptedStep to reject replays and older steps`() {
        val seed = TotpEngine.generateBase32Seed()
        val now = Instant.ofEpochSecond(1_700_000_100L)
        val center = TotpEngine.stepFor(now)

        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center), now, lastAcceptedStep = center).shouldBeNull()
        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center - 1), now, lastAcceptedStep = center).shouldBeNull()
        TotpEngine.verify(seed, TotpEngine.codeAt(seed, center + 1), now, lastAcceptedStep = center) shouldBe (center + 1)
    }

    @Test
    fun `rejects blank, short, long, and non-digit submissions cleanly`() {
        val seed = TotpEngine.generateBase32Seed()
        val now = Instant.ofEpochSecond(1_700_000_100L)

        listOf("", "   ", "12345", "1234567", "12345a", "abcdef").forEach { bad ->
            TotpEngine.verify(seed, bad, now).shouldBeNull()
        }
    }

    @Test
    fun `builds standards-compliant otpauth URI with issuer and encoded email`() {
        val seed = "JBSWY3DPEHPK3PXPJBSWY3DPEHPK3PXP"
        val uri = TotpEngine.otpauthUri("alice+ops@example.com", seed)

        uri shouldContain "otpauth://totp/Datapipelines:alice%2Bops%40example.com?"
        uri shouldContain "secret=$seed"
        uri shouldContain "issuer=Datapipelines"
        uri shouldContain "algorithm=SHA1&digits=6&period=30"
    }
}
