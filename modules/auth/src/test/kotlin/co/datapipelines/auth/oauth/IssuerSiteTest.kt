package co.datapipelines.auth.oauth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource

/** Which origins share the issuer's site, so that a page there sends the issuer's `SameSite=Strict` cookie (#1239 §A.2). */
class IssuerSiteTest {
    @ParameterizedTest(name = "{0} and {1}: {2}")
    @CsvSource(
        // one registrable domain, whatever the port and the case
        "https://dp.example.test, https://app.example.test, true",
        "https://dp.example.test, https://dp.example.test:8443, true",
        "https://dp.example.test:8443, https://app.example.test, true",
        "https://dp.example.test, https://DP.Example.TEST, true",
        "https://dp.example.test, https://example.test, true",
        "https://dp.example.test, https://app.other-site.test, false",
        // A-labels are ordinary labels
        "https://xn--bcher-kva.example.test, https://app.example.test, true",
        "https://xn--bcher-kva.example.test, https://xn--bcher-kva.other.test, false",
        // the public suffix list decides where a registrable domain starts
        "https://a.b.example.co.uk, https://c.example.co.uk, true",
        "https://a.b.example.co.uk, https://evil.co.uk, false",
        "https://tenant-a.example.co.uk, https://tenant-b.other.co.uk, false",
        "https://alice.github.io, https://bob.github.io, false",
        "https://alice.github.io, https://alice.github.io, true",
        // no registrable domain: only the very same host
        "https://127.0.0.1, https://127.0.0.1, true",
        "https://127.0.0.1:8443, https://127.0.0.1, true",
        "https://127.0.0.1, https://127.0.0.2, false",
        "https://10.0.0.1, https://127.0.0.1, false",
        "https://[::1], https://[::1]:8443, true",
        "https://[::1], https://[::2], false",
        "https://localhost, https://localhost, true",
        "https://localhost, https://app.localhost, false",
        "https://co.uk, https://co.uk, true",
        "https://co.uk, https://x.co.uk, false",
        // a page that is not HTTPS is on another site, and so is anything without a host
        "https://dp.example.test, http://dp.example.test, false",
        "https://dp.example.test, http://app.example.test, false",
        "https://dp.example.test, null, false",
        "https://dp.example.test, https://, false",
        "https://dp.example.test, 'https://app example.test', false",
    )
    fun `an origin is on the issuer's site only with the same registrable domain`(
        issuer: String,
        origin: String,
        same: Boolean,
    ) {
        IssuerEndpoints(issuer).sameSite(origin) shouldBe same
    }

    @Test
    fun `an issuer that is not a plain HTTPS origin is refused before any comparison`() {
        listOf("http://dp.example.test", "https://bücher.example.test").forEach { issuer ->
            shouldThrow<IllegalArgumentException> { IssuerEndpoints(issuer) }
        }
    }
}
