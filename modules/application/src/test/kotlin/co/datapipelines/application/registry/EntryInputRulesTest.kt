package co.datapipelines.application.registry

import co.datapipelines.authorization.EntryKind
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** #1338: the exact origins and returns an entry approval takes, and the host restriction specific to browser origins. */
class EntryInputRulesTest {
    @Test
    fun `only native returns accept IPv6 literals and trailing dots`() {
        listOf(
            "https://[2001:db8::1]",
            "https://[2001:db8::1]:8443",
            "https://[::ffff:203.0.113.5]",
            "https://app.example.test.",
        ).forEach { origin ->
            withClue(origin) {
                EntryInputRules.canonicalOrigin(origin).shouldBeNull()
                EntryInputRules.isExactReturn(EntryKind.BROWSER, "$origin/cb") shouldBe false
                EntryInputRules.originOfReturn(EntryKind.BROWSER, "$origin/cb").shouldBeNull()
                EntryInputRules.pairRefusal(EntryKind.BROWSER, origin, "$origin/cb") shouldBe "entry_redirect_invalid"
                EntryInputRules.pairRefusal(EntryKind.BROWSER, origin, "https://app.example.test/cb") shouldBe "entry_origin_invalid"
                EntryInputRules.pairRefusal(EntryKind.NATIVE, null, "$origin/cb").shouldBeNull()
                EntryInputRules.originOfReturn(EntryKind.NATIVE, "$origin/cb") shouldBe origin
            }
        }
    }

    @Test
    fun `native returns still require one bounded exact HTTPS address and no origin`() {
        val callback = "https://app.example.test/cb"
        listOf(
            "https://app.example.test:65536/cb",
            "https://app.example.test:123456/cb",
            "http://app.example.test/cb",
            "https://u@app.example.test/cb",
            "https://*.example.test/cb",
            "$callback*",
            "$callback#",
            "$callback next",
            "https:///cb",
            callback.padEnd(EntryInputRules.MAX_REDIRECT + 1, 'a'),
        ).forEach { redirect ->
            withClue(redirect) {
                EntryInputRules.pairRefusal(EntryKind.NATIVE, null, redirect) shouldBe "entry_redirect_invalid"
                EntryInputRules.pairRefusal(EntryKind.BROWSER, "https://app.example.test", redirect) shouldBe "entry_redirect_invalid"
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
                EntryInputRules.originOfReturn(EntryKind.BROWSER, "$origin/cb?next=1") shouldBe origin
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
            .forEach { withClue(it) { EntryInputRules.isExactReturn(EntryKind.BROWSER, it) shouldBe false } }
        EntryInputRules.pairRefusal(EntryKind.NATIVE, "https://a.test", "https://a.test/cb") shouldBe "native_origin_forbidden"
        EntryInputRules.pairRefusal(EntryKind.BROWSER, "https://a.test", "https://b.test/cb") shouldBe "entry_redirect_origin_mismatch"
    }
}
