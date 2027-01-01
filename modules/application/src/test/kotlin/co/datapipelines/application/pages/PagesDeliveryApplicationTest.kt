package co.datapipelines.application.pages

import co.datapipelines.pages.LivePreviewAuthResult
import co.datapipelines.pages.LivePreviewAuthorizationPort
import co.datapipelines.pages.MeasureResult
import co.datapipelines.pages.MeasurementDeployment
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PreviewConsumeResult
import co.datapipelines.pages.PreviewCookieResult
import co.datapipelines.pages.PreviewHandoffPort
import co.datapipelines.pages.PreviewMintResult
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RefusingLivePreviewAuthorizationPort
import co.datapipelines.pages.StaticSelection
import co.datapipelines.pages.StaticSizeKey
import io.mockk.mockk
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcOperations
import java.sql.Connection
import java.util.UUID

class PagesDeliveryApplicationTest {
    @Test
    fun `LivePreviewCommand refuses stock 503, missing role 403, delegated denial, and missing preview origin 409`() {
        val req = LivePreviewMintRequest(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())

        val stockRes = command(authPort = RefusingLivePreviewAuthorizationPort).mint(req) as LivePreviewMintOutcome.Refused
        assertEquals(503, stockRes.status)
        assertEquals(PagesErrorCodes.PAGE_UNAVAILABLE, stockRes.code)

        val roleRes =
            command(authPort = LivePreviewAuthorizationPort { _, _, _, _, _ -> LivePreviewAuthResult.RoleDenied })
                .mint(req) as LivePreviewMintOutcome.Refused
        assertEquals(403, roleRes.status)
        assertEquals("auth.role_required", roleRes.code)

        val delRes =
            command(
                authPort =
                    LivePreviewAuthorizationPort { _, _, _, _, _ ->
                        LivePreviewAuthResult.DelegatedDenied(403, "auth.delegation.consent_required", "Consent required")
                    },
            ).mint(req) as LivePreviewMintOutcome.Refused
        assertEquals(403, delRes.status)
        assertEquals("auth.delegation.consent_required", delRes.code)

        val admittedAuth =
            LivePreviewAuthorizationPort { _, _, _, _, _ ->
                LivePreviewAuthResult.Admitted(UUID.randomUUID(), "sess-1", PagesChannel.UI, true, null)
            }
        val noOriginRes = command(previewOrigin = null, authPort = admittedAuth).mint(req) as LivePreviewMintOutcome.Refused
        assertEquals(409, noOriginRes.status)
        assertEquals(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, noOriginRes.code)
    }

    private fun command(
        previewOrigin: NormalizedOrigin? = NormalizedOrigin.parse("https://preview.example.test"),
        authPort: LivePreviewAuthorizationPort,
    ): LivePreviewCommand =
        LivePreviewCommand(
            jdbc = mockk<JdbcOperations>(relaxed = true),
            compilation = mockk<DesignCompilation>(relaxed = true),
            compatibility = mockk<DesignCompatibility>(relaxed = true),
            presentation = PagesPresentations.productionDefault("USD"),
            authoringEnabled = true,
            installationId = UUID.randomUUID(),
            previewOrigin = previewOrigin,
            handoffPort = stubHandoffPort(),
            authPort = authPort,
        )

    @Test
    fun `CanonicalSizeRefreshService enforces failure backoff, retirement quiescence, and cleanup`() {
        val siteId = UUID.randomUUID()
        val key = StaticSizeKey(siteId, UUID.randomUUID(), 1, "a".repeat(64))
        var retired = false
        var nowNanos = 1_000_000_000L
        var attempts = 0
        val admission =
            object : MeasurementAdmission {
                override fun capture(route: StaticSizeKey): StaticSelection? {
                    attempts++
                    return null
                }

                override fun current(
                    db: Connection,
                    route: StaticSizeKey,
                ): StaticSelection? = null

                override fun publish(
                    key: StaticSizeKey,
                    write: (Connection) -> Boolean,
                ): Boolean = false
            }
        val deployment = MeasurementDeployment("b".repeat(64), 65_536L, PagesPresentationFingerprint("b".repeat(64)))
        val worker = CanonicalSizeWorker(admission, deployment, Pages.renderer())
        var cleanups = 0
        val service =
            CanonicalSizeRefreshService(
                worker = worker,
                listPendingKeys = { listOf(key) },
                listActiveRetainedKeys = { mapOf(siteId to emptySet()) },
                runCleanupTx = {
                    cleanups++
                    1
                },
                isRetired = { retired },
                initialBackoffMs = 5_000L,
                nanoClock = { nowNanos },
            )

        // First tick attempts key, fails -> sets 5s backoff and runs cleanup.
        val r1 = service.tick()
        assertEquals(1, r1.attempted)
        assertEquals(0, r1.published)
        assertEquals(1, r1.deferred)
        assertEquals(1, r1.reclaimed)
        assertFalse(r1.quiesced)
        assertEquals(1, attempts)

        // Second tick 1s later defers due to backoff (zero new attempts).
        nowNanos += 1_000_000_000L
        val r2 = service.tick()
        assertEquals(0, r2.attempted)
        assertEquals(1, r2.deferred)
        assertEquals(1, attempts)

        // After backoff expires (6s later), attempts again.
        nowNanos += 6_000_000_000L
        val r3 = service.tick()
        assertEquals(1, r3.attempted)
        assertEquals(2, attempts)

        // Once retired, quiesces completely with zero attempts and zero cleanups.
        retired = true
        val beforeCleanups = cleanups
        val r4 = service.tick()
        assertTrue(r4.quiesced)
        assertEquals(0, r4.attempted)
        assertEquals(0, r4.reclaimed)
        assertEquals(beforeCleanups, cleanups)
    }

    private fun stubHandoffPort(): PreviewHandoffPort =
        object : PreviewHandoffPort {
            override fun currentGeneration(): Long = 1L

            override fun mint(
                snapshot: PreviewSnapshot,
                ttlSeconds: Long,
            ): PreviewMintResult = PreviewMintResult.Minted("tok", snapshot.expiresAtEpochSeconds, 1L)

            override fun consume(
                token: String,
                nowEpochSeconds: Long,
                cookieTtlSeconds: Long,
            ): PreviewConsumeResult = PreviewConsumeResult.InvalidOrExpired

            override fun lookupCookie(
                cookieToken: String,
                nowEpochSeconds: Long,
            ): PreviewCookieResult = PreviewCookieResult.InvalidOrExpired

            override fun isHealthy(): Boolean = true
        }
}
