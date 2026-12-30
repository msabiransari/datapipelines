package co.datapipelines.pages

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Path
import java.time.Instant
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PagesDeliveryContractsTest {
    @Test
    fun `build digest is deterministic, detects archive changes, and rejects duplicate entries`(
        @TempDir dir: Path,
    ) {
        val comp1 = writeJar(dir.resolve("c1.jar").toFile(), listOf("a/One.class" to "v1", "t/page.ftl" to "hello"))
        val pages1 = writeJar(dir.resolve("p1.jar").toFile(), listOf("b/Two.class" to "v1"))
        val d1 = PagesBuildDigest.computeFromArchives(comp1, pages1)
        val d1Again = PagesBuildDigest.computeFromArchives(comp1, pages1)
        assertEquals(d1, d1Again)
        assertEquals(64, d1.length)

        val comp2 = writeJar(dir.resolve("c2.jar").toFile(), listOf("a/One.class" to "v2", "t/page.ftl" to "hello"))
        val d2 = PagesBuildDigest.computeFromArchives(comp2, pages1)
        assertNotEquals(d1, d2)

        assertThrows(IllegalArgumentException::class.java) {
            PagesBuildDigest.computeFromEntries(
                listOf("components/same.class" to "a".toByteArray(), "components/same.class" to "b".toByteArray()),
            )
        }
    }

    @Test
    fun `presentation fingerprint changes on currency setting and on build digest`() {
        val digestA = "a".repeat(64)
        val digestB = "b".repeat(64)
        val fpA = PagesPresentationFingerprint(digestA)
        val fpB = PagesPresentationFingerprint(digestB)

        val noCurrency = PagesPresentations.productionDefault(null)
        val usd = PagesPresentations.productionDefault("USD")
        val aed = PagesPresentations.productionDefault("AED")

        assertEquals(fpA.fingerprint(noCurrency), fpA.fingerprint(PagesPresentations.productionDefault("  ")))
        assertNotEquals(fpA.fingerprint(noCurrency), fpA.fingerprint(usd))
        assertNotEquals(fpA.fingerprint(usd), fpA.fingerprint(aed))
        assertNotEquals(fpA.fingerprint(usd), fpB.fingerprint(usd))
    }

    @Test
    fun `normalized origin strips default ports, normalizes IDNA and rejects bad inputs`() {
        val httpsDefault = NormalizedOrigin.parse("HTTPS://Example.COM:443")
        assertEquals("https://example.com", httpsDefault.url)
        assertEquals("example.com", httpsDefault.authority)
        assertEquals(443, httpsDefault.effectivePort)
        assertFalse(httpsDefault.isLoopback)

        val httpCustom = NormalizedOrigin.parse("http://127.0.0.1:18080")
        assertEquals("http://127.0.0.1:18080", httpCustom.url)
        assertTrue(httpCustom.isLoopback)

        val httpDefault = NormalizedOrigin.parse("http://localhost:80")
        assertEquals("http://localhost", httpDefault.url)
        assertTrue(httpDefault.isLoopback)

        val idna = NormalizedOrigin.parse("https://bücher.example")
        assertEquals("xn--bcher-kva.example", idna.host)

        val bad =
            listOf(
                "",
                "https://example.com/",
                "https://example.com/path",
                "https://user@example.com",
                "https://example.com?a=1",
                "https://example.com#frag",
                "https://example.com.",
                "https://example.com:0",
                "https://example.com:0443",
                "https://example.com:70000",
                "ftp://example.com",
            )
        for (raw in bad) {
            assertThrows(IllegalArgumentException::class.java, { NormalizedOrigin.parse(raw) }, "Expected failure for $raw")
        }
        assertNull(NormalizedOrigin.normalizeAuthority("bad/host", "https"))
    }

    @Test
    fun `ingress config, preview snapshot, and preview recovery codecs round-trip strictly`() {
        val inst = UUID.randomUUID()
        val ws = UUID.randomUUID()
        val site = UUID.randomUUID()
        val page = UUID.randomUUID()
        val config =
            PagesIngressCodec.create(
                installationId = inst,
                generation = 2L,
                platformOrigin = NormalizedOrigin.parse("https://app.example.test"),
                previewOrigin = NormalizedOrigin.parse("https://preview.example.test"),
                customerOrigins = listOf(CustomerOriginEntry(ws, site, NormalizedOrigin.parse("https://site.example.test"))),
                listeners =
                    listOf(
                        IngressListener("external", IngressListener.ListenerRole.EXTERNAL, "0.0.0.0", 8080, listOf("127.0.0.1/32")),
                        IngressListener("probe", IngressListener.ListenerRole.PROBE, "127.0.0.1", 8080, listOf("127.0.0.1/32")),
                    ),
            )
        val decodedConfig = PagesIngressCodec.decode(PagesIngressCodec.encode(config))
        assertEquals(config, decodedConfig)
        assertEquals(PagesHostClass.PLATFORM, decodedConfig.classifyAuthority("app.example.test"))
        assertEquals(PagesHostClass.PREVIEW, decodedConfig.classifyAuthority("preview.example.test"))
        assertEquals(PagesHostClass.CUSTOMER, decodedConfig.classifyAuthority("site.example.test"))
        assertEquals(PagesHostClass.UNKNOWN, decodedConfig.classifyAuthority("other.example.test"))

        val snapshot =
            PreviewSnapshot(
                handoffId = UUID.randomUUID(),
                installationId = inst,
                workspaceId = ws,
                siteId = site,
                pageId = page,
                pageVersion = 3,
                bodyHash = "c".repeat(64),
                actorId = UUID.randomUUID(),
                sessionId = "sess-123",
                channel = PagesChannel.UI,
                query = mapOf("q" to "abc"),
                positions = mapOf("list1" to 2),
                detail = "hello-world",
                createdAtEpochSeconds = 1_700_000_000L,
                expiresAtEpochSeconds = 1_700_000_060L,
                recoveryGeneration = 4L,
            )
        assertEquals(snapshot, PreviewSnapshotCodec.decode(PreviewSnapshotCodec.encode(snapshot)))

        val recovery =
            PreviewRecoveryRecord(
                installationId = inst,
                generation = 4L,
                redisRunId = "run12345",
                admittedAt = Instant.parse("2026-12-30T10:00:00Z"),
                scriptDigests = PreviewRedisScripts.previewDigestMap(),
            )
        assertEquals(recovery, PreviewRecoveryCodec.decode(PreviewRecoveryCodec.encode(recovery)))
        assertEquals("4:run12345", recovery.admissionMarkerValue)
        assertEquals(3, PreviewRedisScripts.previewScripts().size)
        assertEquals(40, PreviewRedisScripts.script(PreviewRedisScripts.PAGES_ADMISSION).sha1Hex.length)
    }

    private fun writeJar(
        target: File,
        entries: List<Pair<String, String>>,
    ): File {
        ZipOutputStream(target.outputStream()).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return target
    }
}
