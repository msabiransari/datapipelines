package co.datapipelines.application.registry

import co.datapipelines.authorization.EntryKind
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** #1338: the exact origins and returns an entry approval takes, and only hosts the approval and client tables store. */
class EntryInputRulesTest {
    @Test
    fun `an IPv6 literal, a trailing dot and a port no host has are refused as origin and as return`() {
        listOf(
            "https://[2001:db8::1]",
            "https://[2001:db8::1]:8443",
            "https://[::ffff:203.0.113.5]",
            "https://app.example.test.",
            "https://app.example.test:65536",
            "https://app.example.test:123456",
        ).forEach { origin ->
            withClue(origin) {
                EntryInputRules.canonicalOrigin(origin).shouldBeNull()
                EntryInputRules.isExactReturn("$origin/cb") shouldBe false
                EntryInputRules.originOfReturn("$origin/cb").shouldBeNull()
                EntryInputRules.pairRefusal(EntryKind.BROWSER, origin, "$origin/cb") shouldBe "entry_redirect_invalid"
                EntryInputRules.pairRefusal(EntryKind.BROWSER, origin, "https://app.example.test/cb") shouldBe "entry_origin_invalid"
                EntryInputRules.pairRefusal(EntryKind.NATIVE, null, "$origin/cb") shouldBe "entry_redirect_invalid"
            }
        }
    }

    @Test
    fun `an IPv4 address and a DNS name, with or without a port, keep working for both kinds`() {
        listOf(
            "https://203.0.113.5",
            "https://203.0.113.5:8443",
            "https://app.example.test",
            "https://app.example.test:65535",
            "https://a",
        ).forEach { origin ->
            withClue(origin) {
                EntryInputRules.canonicalOrigin(origin) shouldBe origin
                EntryInputRules.originOfReturn("$origin/cb?next=1") shouldBe origin
                EntryInputRules.pairRefusal(EntryKind.BROWSER, origin, "$origin/cb").shouldBeNull()
                EntryInputRules.pairRefusal(EntryKind.NATIVE, null, "$origin/cb").shouldBeNull()
            }
        }
        // A client's stored origin may carry the default port or capitals; both canonicalise to the same origin.
        EntryInputRules.canonicalOrigin("https://App.Example.test:443") shouldBe "https://app.example.test"
    }

    @Test
    fun `anything but one exact HTTPS origin or return is refused`() {
        listOf(
            null,
            "http://app.example.test",
            "https://app.example.test/",
            "https://u@app.example.test",
            "https://*.example.test",
            "https://",
        ).forEach { withClue(it) { EntryInputRules.canonicalOrigin(it).shouldBeNull() } }
        listOf(null, "", "/cb", "http://app.example.test/cb", "https://app.example.test/cb#f", "https://app.example.test/ cb", "app:/cb")
            .forEach { withClue(it) { EntryInputRules.isExactReturn(it) shouldBe false } }
        EntryInputRules.pairRefusal(EntryKind.NATIVE, "https://a.test", "https://a.test/cb") shouldBe "native_origin_forbidden"
        EntryInputRules.pairRefusal(EntryKind.BROWSER, "https://a.test", "https://b.test/cb") shouldBe "entry_redirect_origin_mismatch"
    }
}
