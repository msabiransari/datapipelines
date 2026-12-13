package co.datapipelines.auth

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** Unit tests for [BidiSanitizer] (#1237, dp-auth-spec §8). */
class BidiSanitizerTest {
    @Test
    fun `strips Unicode bidirectional override, embedding, and isolate control characters`() {
        val spoofed = "Alice \u202Egpj.exe\u202C \u2066RTL\u2069 \u202Aemb\u202B\u202D\u2067\u2068"

        BidiSanitizer.sanitize(spoofed) shouldBe "Alice gpj.exe RTL emb"
    }

    @Test
    fun `preserves ordinary ASCII and international UTF-8 labels unchanged`() {
        val clean = "María García (ops@example.com)"

        BidiSanitizer.sanitize(clean) shouldBe clean
    }
}
