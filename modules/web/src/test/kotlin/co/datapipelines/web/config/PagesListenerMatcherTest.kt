package co.datapipelines.web.config

import co.datapipelines.pages.CustomerOriginEntry
import co.datapipelines.pages.IngressListener
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.PagesHostClass
import co.datapipelines.pages.PagesIngressCodec
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import java.util.UUID

/**
 * Unit tests for [PagesListenerMatcher] and [co.datapipelines.pages.PagesIngressConfig.classifyHostHeader] (#1353-r3.2).
 */
class PagesListenerMatcherTest {
    @Test
    fun `substitutes Downward pod IP token and fails closed when unset or non-IP`() {
        val probe =
            IngressListener(
                name = "probe",
                role = IngressListener.ListenerRole.PROBE,
                bind = "\$(DP_PAGES_POD_IP)",
                port = 8080,
                trustedPeers = listOf("10.244.1.0/24"),
            )
        val probeShell = probe.copy(name = "probe2", bind = "\${DP_PAGES_POD_IP}")
        val external =
            IngressListener(
                name = "external",
                role = IngressListener.ListenerRole.EXTERNAL,
                bind = "0.0.0.0",
                port = 8080,
                trustedPeers = listOf("10.96.2.10/32"),
            )

        assertThrows(IllegalStateException::class.java) { PagesListenerMatcher.from(listOf(probe, external), null) }
        assertThrows(IllegalStateException::class.java) { PagesListenerMatcher.from(listOf(probe, external), "not-an-ip") }
        assertThrows(IllegalStateException::class.java) { PagesListenerMatcher.from(listOf(probeShell, external), "") }

        val matcher = PagesListenerMatcher.from(listOf(probe, probeShell, external), "10.244.0.15")
        assertEquals("10.244.0.15", matcher.resolvedListeners.first { it.name == "probe" }.bind)
        assertEquals("10.244.0.15", matcher.resolvedListeners.first { it.name == "probe2" }.bind)
    }

    @Test
    fun `enforces distinct non-loopback probe and external peers on the same port`() {
        val listeners =
            listOf(
                IngressListener("probe", IngressListener.ListenerRole.PROBE, "\$(DP_PAGES_POD_IP)", 8080, listOf("172.20.0.3/32")),
                IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("172.20.0.4/32")),
            )
        val matcher = PagesListenerMatcher.from(listeners, "172.20.0.1")

        // Allowed non-loopback CNI probe peer -> ADMIT_PROBE for GET/HEAD /health and /ready, REFUSE /info and POST.
        assertEquals(
            PagesListenerMatcher.ProbeDecision.ADMIT_PROBE,
            matcher.classifyProbe(mockReq("GET", "/health", "172.20.0.3", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )
        assertEquals(
            PagesListenerMatcher.ProbeDecision.ADMIT_PROBE,
            matcher.classifyProbe(mockReq("HEAD", "/ready", "172.20.0.3", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )
        assertEquals(
            PagesListenerMatcher.ProbeDecision.REFUSE_PROBE,
            matcher.classifyProbe(mockReq("GET", "/info", "172.20.0.3", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )
        assertEquals(
            PagesListenerMatcher.ProbeDecision.REFUSE_PROBE,
            matcher.classifyProbe(mockReq("POST", "/health", "172.20.0.3", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )

        // Denied node peer and denied edge peer on the same probe authority -> REFUSE_PROBE.
        assertEquals(
            PagesListenerMatcher.ProbeDecision.REFUSE_PROBE,
            matcher.classifyProbe(mockReq("GET", "/health", "172.20.0.2", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )
        assertEquals(
            PagesListenerMatcher.ProbeDecision.REFUSE_PROBE,
            matcher.classifyProbe(mockReq("GET", "/ready", "172.20.0.4", "172.20.0.1", 8080), "172.20.0.1:8080"),
        )

        // External host header -> NOT_PROBE; external trustedPeers allows edgeIp and refuses nodeIp/cniProbeIp.
        assertEquals(
            PagesListenerMatcher.ProbeDecision.NOT_PROBE,
            matcher.classifyProbe(mockReq("GET", "/about", "172.20.0.4", "172.20.0.1", 8080), "site.example.test"),
        )
        assertTrue(matcher.isTrustedExternalPeer("172.20.0.4"))
        assertTrue(matcher.isTrustedExternalPeer("::ffff:172.20.0.4"))
        assertFalse(matcher.isTrustedExternalPeer("172.20.0.3"))
        assertFalse(matcher.isTrustedExternalPeer("172.20.0.2"))
        assertFalse(matcher.isTrustedExternalPeer("not-an-ip"))
    }

    @Test
    fun `supports IPv6, non-byte CIDR prefix, loopback info path, and refuses malformed listener specs`() {
        val ipv6Probe =
            IngressListener("probe6", IngressListener.ListenerRole.PROBE, "::1", 8080, listOf("::1/128"))
        val cidrExt =
            IngressListener("ext", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("10.10.0.0/20", "fd00:1234::/32"))
        val matcher = PagesListenerMatcher.from(listOf(ipv6Probe, cidrExt), null)

        assertEquals(
            PagesListenerMatcher.ProbeDecision.ADMIT_PROBE,
            matcher.classifyProbe(mockReq("GET", "/info", "::1", "::1", 8080), "[::1]:8080"),
        )
        assertTrue(matcher.isTrustedExternalPeer("10.10.15.254"))
        assertFalse(matcher.isTrustedExternalPeer("10.10.16.1"))
        assertTrue(matcher.isTrustedExternalPeer("fd00:1234:abcd::1"))
        assertFalse(matcher.isTrustedExternalPeer("fd00:5678::1"))

        assertThrows(IllegalStateException::class.java) {
            PagesListenerMatcher.from(listOf(IngressListener("bad", IngressListener.ListenerRole.PROBE, "example.com", 8080)), null)
        }
        assertThrows(IllegalStateException::class.java) {
            PagesListenerMatcher.from(
                listOf(IngressListener("bad", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("10.0.0.0/33"))),
                null,
            )
        }
    }

    @Test
    fun `classifyHostHeader uses each configured origin declared scheme without trusting forwarded headers`() {
        val config =
            PagesIngressCodec.create(
                installationId = UUID.randomUUID(),
                generation = 1L,
                platformOrigin = NormalizedOrigin.parse("https://app.localhost:8443"),
                previewOrigin = NormalizedOrigin.parse("https://preview.localhost:8443"),
                customerOrigins =
                    listOf(
                        CustomerOriginEntry(
                            UUID.randomUUID(),
                            UUID.randomUUID(),
                            NormalizedOrigin.parse("https://site.localhost:8443"),
                        ),
                    ),
                listeners =
                    listOf(
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                    ),
            )

        assertEquals(PagesHostClass.CUSTOMER to "site.localhost:8443", config.classifyHostHeader("site.localhost:8443"))
        assertEquals(PagesHostClass.PREVIEW to "preview.localhost:8443", config.classifyHostHeader("preview.localhost:8443"))
        assertEquals(PagesHostClass.PLATFORM to "app.localhost:8443", config.classifyHostHeader("app.localhost:8443"))
        assertEquals(PagesHostClass.UNKNOWN to null, config.classifyHostHeader("evil.localhost:8443"))
        assertEquals(PagesHostClass.UNKNOWN to null, config.classifyHostHeader(null))
    }

    @Test
    fun `only the admitted probe learns the running identity`() {
        val config =
            PagesIngressCodec.create(
                installationId = UUID.randomUUID(),
                generation = 1L,
                platformOrigin = NormalizedOrigin.parse("https://app.localhost"),
                previewOrigin = NormalizedOrigin.parse("https://preview.localhost"),
                customerOrigins =
                    listOf(
                        CustomerOriginEntry(UUID.randomUUID(), UUID.randomUUID(), NormalizedOrigin.parse("https://site.localhost")),
                    ),
                listeners =
                    listOf(
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("172.20.0.4/32")),
                        IngressListener("probe", IngressListener.ListenerRole.PROBE, "172.20.0.1", 8080, listOf("172.20.0.3/32")),
                    ),
            )
        val filter = PagesHostClassifierFilter(config, io.mockk.mockk(relaxed = true))
        val header = "X-DP-Pages-Instance-Id"

        fun observe(
            host: String,
            peer: String,
            path: String,
        ): String? {
            val req = mockReq("GET", path, peer, "172.20.0.1", 8080)
            req.addHeader("Host", host)
            val response =
                org.springframework.mock.web
                    .MockHttpServletResponse()
            filter.doFilter(req, response) { _, _ -> }
            return response.getHeader(header)
        }
        val probeId = observe("172.20.0.1:8080", "172.20.0.3", "/ready")
        assertTrue(!probeId.isNullOrBlank())
        assertEquals(probeId, UUID.fromString(probeId).toString())
        assertEquals(probeId, observe("172.20.0.1:8080", "172.20.0.3", "/health"))
        for (peer in listOf("172.20.0.2", "172.20.0.4")) assertEquals(null, observe("172.20.0.1:8080", peer, "/ready"))
        for (host in listOf("app.localhost", "site.localhost", "preview.localhost", "unknown.localhost")) {
            assertEquals(null, observe(host, "172.20.0.4", "/about"))
        }
    }

    private fun mockReq(
        method: String,
        uri: String,
        remoteAddr: String,
        localAddr: String,
        localPort: Int,
    ): MockHttpServletRequest =
        MockHttpServletRequest(method, uri).apply {
            this.remoteAddr = remoteAddr
            this.localAddr = localAddr
            this.localPort = localPort
        }
}
