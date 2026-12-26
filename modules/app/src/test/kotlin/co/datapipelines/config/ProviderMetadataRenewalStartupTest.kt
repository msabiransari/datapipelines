package co.datapipelines.config

import co.datapipelines.DatapipelinesApplication
import co.datapipelines.MetadataLogins
import co.datapipelines.OidcDiscoveryStub
import co.datapipelines.SharedPostgres
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import io.micrometer.core.instrument.MeterRegistry
import org.junit.jupiter.api.Test
import org.springframework.boot.builder.SpringApplicationBuilder
import org.springframework.context.ConfigurableApplicationContext
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.TimeUnit

/**
 * #1411 R12: after a long stop (metadata expired two days ago), restarting the full application renews
 * provider metadata on the first hourly tick without bumping `revision` or `trust_revision` and restores
 * the live `/oauth2/authorization/<registration>` 302 redirect (both Business off and on). When a second
 * configured provider's stub is unreachable on restart, the application still boots, counts the failed
 * renewal tick, leaves its expiry unchanged, and does not serve that provider's redirect.
 */
internal class ProviderMetadataRenewalStartupTest : ProviderUpgradeStartupBed() {
    private val http: HttpClient = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()

    @Test
    fun `R12 - recovers expired provider metadata on restart with Business off`() {
        val url = SharedPostgres.scratchDatabase("renewal_r12_sys")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        verifyRecoveryAfterStop(url, business = false)
    }

    @Test
    fun `R12 - recovers expired provider metadata on restart with Business on`() {
        val url = prepared("renewal_r12_biz", listOf(issuerX))
        verifyRecoveryAfterStop(url, business = true)
    }

    @Test
    fun `R12 - unreachable second provider does not block startup, increments failed tick and denies redirect`() {
        val url = SharedPostgres.scratchDatabase("renewal_r12_fail")
        MetadataLogins.provision(url, postgres.username, postgres.password)
        val secondStub = OidcDiscoveryStub()
        val secondIssuer = secondStub.issuerFor(PROVIDER_SECOND)
        val extraArgs =
            arrayOf(
                "--datapipelines.auth.oidc.providers[1].name=$PROVIDER_SECOND",
                "--datapipelines.auth.oidc.providers[1].client-id=client-second",
                "--datapipelines.auth.oidc.providers[1].client-secret=secret-second",
                "--datapipelines.auth.oidc.providers[1].issuer-uri=$secondIssuer",
                "--datapipelines.auth.oidc.providers[1].display-name=Second",
            )
        val config = settings(url, business = false) + extraArgs

        // First start: control 302 redirect for the second provider.
        try {
            startHeld(config).use { ctx ->
                val resp = getAuthzRedirect(ctx, PROVIDER_SECOND)
                resp.statusCode() shouldBe HTTP_FOUND
                resp.headers().firstValue("Location").orElse("") shouldStartWith "$secondIssuer/protocol/openid-connect/auth"
            }
        } finally {
            secondStub.close()
        }

        // Expire second provider by two days while its stub is closed.
        val db = owner(url)
        db.update(
            "UPDATE public.auth_providers SET metadata_expires_at = now() - interval '2 days' WHERE registration_id = ?",
            PROVIDER_SECOND,
        ) shouldBe 1
        val expiredBefore = metadataExpiresAt(url, PROVIDER_SECOND)

        // Second start: app starts; tick_failed{job=provider_metadata_renewal} reaches >= 1; expiry unchanged; no stub redirect.
        startHeld(config).use { ctx ->
            val registry = ctx.getBean(MeterRegistry::class.java)
            awaitWithin(POLL_SECONDS) {
                registry.counter("datapipelines.scheduled_jobs.tick_failed", "job", "provider_metadata_renewal").count() >= 1.0
            }
            metadataExpiresAt(url, PROVIDER_SECOND) shouldBe expiredBefore
            val resp = getAuthzRedirect(ctx, PROVIDER_SECOND)
            val location = resp.headers().firstValue("Location").orElse("")
            println("event=r12.failed_provider_authz status=${resp.statusCode()} location=$location")
            (resp.statusCode() == HTTP_FOUND && location.startsWith("$secondIssuer/protocol/openid-connect/auth")) shouldBe false
            resp.statusCode() shouldNotBe HTTP_OK
        }
    }

    private fun verifyRecoveryAfterStop(
        url: String,
        business: Boolean,
    ) {
        val config = settings(url, business)
        val expectedAuthPrefix = "$issuerX/protocol/openid-connect/auth"

        // Control, first start: live 302 to stub's authorization address.
        startHeld(config).use { ctx ->
            val resp = getAuthzRedirect(ctx, PROVIDER_X)
            resp.statusCode() shouldBe HTTP_FOUND
            resp.headers().firstValue("Location").orElse("") shouldStartWith expectedAuthPrefix
        }

        val db = owner(url)
        val before =
            db.queryForMap("SELECT revision, trust_revision FROM public.auth_providers WHERE registration_id = ?", PROVIDER_X)
        db.update(
            "UPDATE public.auth_providers SET metadata_expires_at = now() - interval '2 days' WHERE registration_id = ?",
            PROVIDER_X,
        ) shouldBe 1

        // Second start: first tick renews expiry without bumping revision or trust_revision and restores the 302.
        startHeld(config).use { ctx ->
            awaitWithin(POLL_SECONDS) {
                val exp = metadataExpiresAt(url, PROVIDER_X)
                exp != null && exp.isAfter(Instant.now())
            }
            val after =
                db.queryForMap("SELECT revision, trust_revision FROM public.auth_providers WHERE registration_id = ?", PROVIDER_X)
            after["revision"] shouldBe before["revision"]
            after["trust_revision"] shouldBe before["trust_revision"]

            val resp = getAuthzRedirect(ctx, PROVIDER_X)
            resp.statusCode() shouldBe HTTP_FOUND
            resp.headers().firstValue("Location").orElse("") shouldStartWith expectedAuthPrefix
        }
    }

    private fun startHeld(config: Array<String>): ConfigurableApplicationContext =
        SpringApplicationBuilder(DatapipelinesApplication::class.java).run(*config)

    private fun getAuthzRedirect(
        context: ConfigurableApplicationContext,
        registrationId: String,
    ): HttpResponse<String> {
        val port = context.environment.getRequiredProperty("local.server.port").toInt()
        val request =
            HttpRequest
                .newBuilder(URI("http://127.0.0.1:$port/oauth2/authorization/$registrationId"))
                .GET()
                .build()
        return http.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private fun metadataExpiresAt(
        url: String,
        registrationId: String,
    ): Instant? =
        owner(url)
            .queryForObject(
                "SELECT metadata_expires_at FROM public.auth_providers WHERE registration_id = ?",
                Timestamp::class.java,
                registrationId,
            )?.toInstant()

    private fun awaitWithin(
        seconds: Long,
        condition: () -> Boolean,
    ) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
        while (!condition()) {
            check(System.nanoTime() < deadline) { "condition not met within $seconds s" }
            Thread.sleep(POLL_MS)
        }
    }

    private companion object {
        const val PROVIDER_SECOND = "corp-second"
        const val HTTP_OK = 200
        const val HTTP_FOUND = 302
        const val POLL_SECONDS = 30L
        const val POLL_MS = 100L
    }
}
