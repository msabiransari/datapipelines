package co.datapipelines.auth

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import co.datapipelines.persistence.ScheduledJob
import com.fasterxml.jackson.databind.ObjectMapper
import com.sun.net.httpserver.HttpServer
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import io.mockk.clearMocks
import io.mockk.every
import io.mockk.spyk
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * #1411: Background OIDC provider metadata renewal integration suite (R1–R9 auth side, R14).
 */
@Suppress("LargeClass", "TooManyFunctions")
class ProviderMetadataRenewalIntegrationTest {
    private val mapper = ObjectMapper()
    private val openResources = mutableListOf<AutoCloseable>()

    @AfterEach
    fun cleanup() {
        openResources.asReversed().forEach { runCatching { it.close() } }
        openResources.clear()
    }

    private fun <T : AutoCloseable> track(resource: T): T = resource.also { openResources += it }

    private fun newFixture(
        tag: String,
        poolSize: Int = 1,
        spyRepositories: Boolean = false,
        clock: () -> Instant = Instant::now,
    ): ProviderPinFixture =
        track(
            ProviderPinFixture(
                name = "renew_${tag}_${UUID.randomUUID().toString().take(8)}",
                poolSize = poolSize,
                spyRepositories = spyRepositories,
                clock = clock,
            ),
        )

    private fun importProvider(
        fx: ProviderPinFixture,
        stub: FourOrigins,
        http: ProviderMetadataHttpClient,
        name: String = "corp",
    ): AuthProviderRow {
        val entry =
            AuthProperties.Provider(
                name = name,
                clientId = "$name-client",
                clientSecret = "$name-secret",
                issuerUri = stub.issuer,
                approvedOrigins = stub.extras,
            )
        val props = AuthProperties(baseUrl = "https://dp.example.com", oidc = AuthProperties.Oidc(providers = listOf(entry)))
        AuthProviderConfigImporter(fx.providers, props, http, TestMfaSupport.sealer, mapper, fx.transactionManager)
            .importOnceOrCheckDrift()
            .importedCount shouldBe 1
        return requireNotNull(fx.providers.findProviderByRegistrationId(name))
    }

    @Test
    fun `R1 - renewing before expiry keeps sign-in, sessions and in-flight requests valid past original expiry without bumping revision`() {
        val offset = AtomicReference(Duration.ofHours(-23).minusMinutes(58))
        val testClock: () -> Instant = { Instant.now().plus(offset.get()).truncatedTo(ChronoUnit.MICROS) }
        val fx = newFixture("r1", clock = testClock)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = testClock)
        val imported = importProvider(fx, stub, http, "corp-r1")
        val originalExpiry = requireNotNull(imported.metadataExpiresAt)
        val initialRegistryRev = fx.providers.readRegistryState().registryRevision
        val initialNamespace = requireNotNull(fx.providers.findProviderNamespace(imported.id, imported.revision))
        val initialVersionCount = fx.providers.listProviderVersions(imported.id).size
        val auditCountBefore = fx.providers.listAudit(imported.id).size

        offset.set(Duration.ZERO)
        val member = fx.member(imported)
        val memberInFlight = fx.member(imported)
        val memberFresh = fx.member(imported)
        val session = completeLogin(fx, imported, member)
        val cookieRepo = CookieOAuth2AuthorizationRequestRepository(fx.jwt, mapper, providerRepository = fx.providers, clock = testClock)
        val registrations = RegistryClientRegistrationRepository(fx.providers, TestMfaSupport.sealer, clock = testClock)
        val savedBefore = saveAuthzCookie(cookieRepo, imported)

        val control = fx.present(session)
        control.error.shouldBeNull()
        control.principal.shouldNotBeNull().providerPin shouldBe ProviderPin(imported.id, imported.revision)

        val renewalStartedAt = testClock()
        ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = testClock).renewOnce()

        offset.set(Duration.ofMinutes(3))
        val regAfter = registrations.findByRegistrationId(imported.registrationId)
        val sessionAfter = fx.present(session)
        val (removedBefore, pinIdBefore, pinRevBefore) = removeAuthzCookie(cookieRepo, imported.registrationId, savedBefore)
        assertSoftly {
            regAfter.shouldNotBeNull()
            sessionAfter.error.shouldBeNull()
            sessionAfter.principal.shouldNotBeNull()
            removedBefore.shouldNotBeNull()
        }
        sessionAfter.principal.shouldNotBeNull().providerPin shouldBe ProviderPin(imported.id, imported.revision)

        verifyCallbackReachesMfa(fx, imported, memberInFlight, pinIdBefore, pinRevBefore)
        val savedAfter = saveAuthzCookie(cookieRepo, imported)
        val (removedAfter, pinIdAfter, pinRevAfter) = removeAuthzCookie(cookieRepo, imported.registrationId, savedAfter)
        removedAfter.shouldNotBeNull()
        verifyCallbackReachesMfa(fx, imported, memberFresh, pinIdAfter, pinRevAfter)

        val renewedRow = requireNotNull(fx.providers.findProviderById(imported.id))
        assertR1DbInvariants(
            fx,
            imported,
            renewedRow,
            originalExpiry,
            renewalStartedAt,
            initialRegistryRev,
            initialNamespace,
            initialVersionCount,
            auditCountBefore,
        )
        assertControlUpdateInvalidatesPin(fx, cookieRepo, renewedRow, session)
    }

    private fun assertControlUpdateInvalidatesPin(
        fx: ProviderPinFixture,
        cookieRepo: CookieOAuth2AuthorizationRequestRepository,
        renewedRow: AuthProviderRow,
        session: String,
    ) {
        val savedBeforeBump = saveAuthzCookie(cookieRepo, renewedRow)
        fx.providers.updateProvider(renewedRow.copy(displayName = "Bumped"))
        val (removedAfterBump, _, _) = removeAuthzCookie(cookieRepo, renewedRow.registrationId, savedBeforeBump)
        removedAfterBump.shouldBeNull()
        val sessionAfterBump = fx.present(session)
        sessionAfterBump.principal.shouldBeNull()
        sessionAfterBump.error.shouldNotBeNull()
    }

    @Test
    fun `R2 - renews only active non-reserved OIDC providers within 12 hours of expiry and leaves oauth2 usable`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r2", clock = now::get)
        val stubActive = track(FourOrigins())
        val stubDisabled = track(FourOrigins())
        val stubRevoked = track(FourOrigins())
        val stubReserved = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val active = importProvider(fx, stubActive, http, "corp-active")
        val disabled = insertOidcRow(fx, stubDisabled, "corp-disabled", baseTime, state = AuthProviderRow.STATE_DISABLED)
        val revoked =
            insertOidcRow(
                fx,
                stubRevoked,
                "corp-revoked",
                baseTime,
                state = AuthProviderRow.STATE_REVOKED,
                systemEnabled = false,
                revokedAt = baseTime,
            )
        val reserved = insertOidcRow(fx, stubReserved, "temp-reserved", baseTime)
        plantReservedName(fx, reserved.id, "local")
        val github = insertOAuth2Row(fx, "github", baseTime)

        listOf(stubActive, stubDisabled, stubRevoked, stubReserved).forEach { it.resetCounts() }
        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)

        // At T + 11 h 59 min: zero requests, row unchanged.
        now.set(baseTime.plus(Duration.ofHours(11).plusMinutes(59)))
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(0, 0, 0, 0)
        stubActive.discoveryReads.get() shouldBe 0
        stubActive.keyReads.get() shouldBe 0
        fx.providers.findProviderById(active.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))

        // At T + 13 h: active renewed to T + 37 h; disabled, revoked, reserved, and oauth2 receive zero requests.
        now.set(baseTime.plus(Duration.ofHours(13)))
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)
        fx.providers.findProviderById(active.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(37))
        stubDisabled.discoveryReads.get() shouldBe 0
        stubRevoked.discoveryReads.get() shouldBe 0
        stubReserved.discoveryReads.get() shouldBe 0
        fx.providers.findProviderById(disabled.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))
        fx.providers.findProviderById(revoked.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))
        fx.providers.findProviderById(reserved.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))

        val registrations = RegistryClientRegistrationRepository(fx.providers, TestMfaSupport.sealer, clock = now::get)
        val ghReg = registrations.findByRegistrationId(github.registrationId)
        ghReg.shouldNotBeNull()
        fx.providers
            .findProviderById(github.id)
            ?.metadataExpiresAt
            .shouldBeNull()
    }

    @Test
    fun `R3 - failed renewals keep the prior pin until expiry, deny after expiry, and recover when healthy`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r3", clock = now::get)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, timeoutSeconds = 1L, allowLoopbackHttp = true, clock = now::get)
        val row = importProvider(fx, stub, http, "corp-r3")
        val originalExpiry = requireNotNull(row.metadataExpiresAt)
        val auditCountBefore = fx.providers.listAudit(row.id).size
        val registry = SimpleMeterRegistry()
        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, meterRegistry = registry, clock = now::get)
        val registrations = RegistryClientRegistrationRepository(fx.providers, TestMfaSupport.sealer, clock = now::get)

        now.set(baseTime.plus(Duration.ofHours(13)))

        // 1. 500 error
        stub.discoveryStatus = 500
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "metadata_fetch_failed", expectedTicks = 1.0)

        // 2. Timeout (stub never answers within 1 s)
        stub.resetHealthy()
        val releaseTimeout = CountDownLatch(1)
        stub.onDiscoveryRequest = { releaseTimeout.await(10, TimeUnit.SECONDS) }
        try {
            assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "metadata_fetch_failed", expectedTicks = 2.0)
        } finally {
            releaseTimeout.countDown()
        }

        // 3. Wrong issuer
        stub.resetHealthy()
        stub.discoveryBody = stub.defaultDiscoveryBody(issuerUri = "https://other.issuer.example")
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "issuer_mismatch", expectedTicks = 3.0)

        // 4. Empty key set
        stub.resetHealthy()
        stub.jwksBody = """{"keys":[]}"""
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "empty_jwks", expectedTicks = 4.0)

        // At T + 23 h: sign-in still answers; at T + 25 h: denied.
        now.set(baseTime.plus(Duration.ofHours(23)))
        registrations.findByRegistrationId(row.registrationId).shouldNotBeNull()
        now.set(baseTime.plus(Duration.ofHours(25)))
        registrations.findByRegistrationId(row.registrationId).shouldBeNull()

        // Stub healthy again: next tick restores sign-in with the same revision.
        stub.resetHealthy()
        val outcome = renewal.renewOnce()
        outcome shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)
        val recovered = requireNotNull(fx.providers.findProviderById(row.id))
        recovered.revision shouldBe row.revision
        recovered.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(49))
        registrations.findByRegistrationId(row.registrationId).shouldNotBeNull()
        failedTickCount(registry) shouldBe 4.0
    }

    @Test
    fun `R4 - discovery naming a replaced or unapproved endpoint is refused before requesting any key set`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r4", clock = now::get)
        val stub = track(FourOrigins())
        val fifthServerReads = AtomicInteger()
        val fifthServer =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { ex ->
                    fifthServerReads.incrementAndGet()
                    ex.sendResponseHeaders(200, -1)
                    ex.close()
                }
                start()
            }
        track(AutoCloseable { fifthServer.stop(0) })
        val fifthOrigin = "http://127.0.0.1:${fifthServer.address.port}"

        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val row = importProvider(fx, stub, http, "corp-r4")
        val originalExpiry = requireNotNull(row.metadataExpiresAt)
        val originalOrigins = row.approvedOrigins
        val auditCountBefore = fx.providers.listAudit(row.id).size
        val registry = SimpleMeterRegistry()
        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, meterRegistry = registry, clock = now::get)
        now.set(baseTime.plus(Duration.ofHours(13)))

        // (a1) Key-set at another path on the key server.
        stub.resetCounts()
        stub.discoveryBody = stub.defaultDiscoveryBody(jwksUri = "${stub.extras[1]}/other-keys")
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "metadata_endpoints_changed", 1.0)
        stub.discoveryReads.get() shouldBe 1
        stub.keyServerOtherReads.get() shouldBe 0
        stub.keyReads.get() shouldBe 0

        // (a2) Key-set on the approved user-info server.
        stub.resetCounts()
        stub.discoveryBody = stub.defaultDiscoveryBody(jwksUri = "${stub.extras[2]}/keys")
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "metadata_endpoints_changed", 2.0)
        stub.discoveryReads.get() shouldBe 1
        stub.infoServerReads.get() shouldBe 0
        stub.keyReads.get() shouldBe 0

        // (b) Key-set on a fifth, unapproved server.
        stub.resetCounts()
        stub.discoveryBody = stub.defaultDiscoveryBody(jwksUri = "$fifthOrigin/keys")
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "origin_not_allowlisted", 3.0)
        stub.discoveryReads.get() shouldBe 1
        fifthServerReads.get() shouldBe 0
        fx.providers.findProviderById(row.id)?.approvedOrigins shouldBe originalOrigins

        // (c) Another token address on an approved server.
        stub.resetCounts()
        stub.discoveryBody = stub.defaultDiscoveryBody(tokenUri = "${stub.extras[0]}/other-token")
        assertFailureTick(fx, renewal, registry, row, originalExpiry, auditCountBefore, "metadata_endpoints_changed", 4.0)
        stub.discoveryReads.get() shouldBe 1
        stub.keyReads.get() shouldBe 0
        stub.tokenServerReads.get() shouldBe 0

        // (d) Restored stored document: stored key-set gets one GET and expiry advances.
        stub.resetCounts()
        stub.resetHealthy()
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)
        stub.discoveryReads.get() shouldBe 1
        stub.keyReads.get() shouldBe 1
        fx.providers.findProviderById(row.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(37))
        fx.providers.listAudit(row.id).size shouldBe auditCountBefore + 1
    }

    @Test
    fun `R5 - four-origin provider renews with one GET at discovery and one at keys and none at token or userinfo`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r5", clock = now::get)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        importProvider(fx, stub, http, "corp-r5")
        stub.resetCounts()

        now.set(baseTime.plus(Duration.ofHours(13)))
        ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get).renewOnce() shouldBe
            ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)

        stub.discoveryReads.get() shouldBe 1
        stub.keyReads.get() shouldBe 1
        stub.tokenServerReads.get() shouldBe 0
        stub.infoServerReads.get() shouldBe 0
        stub.keyServerOtherReads.get() shouldBe 0
    }

    @Test
    fun `R6 - two replicas racing for the same due provider commit one renewal and one audit row`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r6", poolSize = 4, clock = now::get)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val row = importProvider(fx, stub, http, "corp-r6")
        now.set(baseTime.plus(Duration.ofHours(13)))

        val bothArrived = CountDownLatch(2)
        val release = CountDownLatch(1)
        stub.onDiscoveryRequest = {
            bothArrived.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }

        val replicaA = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        val replicaB = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        val futureA = CompletableFuture.supplyAsync { replicaA.renewOnce() }
        val futureB = CompletableFuture.supplyAsync { replicaB.renewOnce() }
        check(bothArrived.await(15, TimeUnit.SECONDS))
        release.countDown()

        val outcomes = listOf(futureA.get(15, TimeUnit.SECONDS), futureB.get(15, TimeUnit.SECONDS))
        val after = requireNotNull(fx.providers.findProviderById(row.id))
        val renewAudits = fx.providers.listAudit(row.id).filter { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
        assertSoftly {
            renewAudits.size shouldBe 1
            outcomes.sumOf { it.renewed } shouldBe 1
            outcomes.sumOf { it.skipped } shouldBe 1
            outcomes.sumOf { it.failed } shouldBe 0
            after.revision shouldBe row.revision
            after.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(37))
        }
    }

    @Test
    fun `R7 - concurrent update, disable or revoke aborts renewal write and audit failure rolls back atomically`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r7", poolSize = 4, spyRepositories = true, clock = now::get)
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)

        val mutations =
            listOf<Pair<String, (AuthProviderRow) -> Unit>>(
                "updated" to { r -> fx.providers.updateProvider(r.copy(displayName = "Admin Updated")) },
                "disabled" to { r -> fx.disable(r) },
                "revoked" to { r -> revokeRow(fx, r.id) },
            )
        mutations.forEachIndexed { idx, (_, mutate) ->
            assertAbortedOnConcurrentMutation(fx, http, now, baseTime, "r7-$idx", mutate)
        }
        assertAuditFailureRollsBack(fx, http, now, baseTime)
    }

    @Suppress("LongParameterList")
    private fun assertAbortedOnConcurrentMutation(
        fx: ProviderPinFixture,
        http: ProviderMetadataHttpClient,
        now: AtomicReference<Instant>,
        baseTime: Instant,
        regId: String,
        mutate: (AuthProviderRow) -> Unit,
    ) {
        val caseStub = track(FourOrigins())
        now.set(baseTime)
        val row = insertOidcRow(fx, caseStub, regId, baseTime)
        now.set(baseTime.plus(Duration.ofHours(13)))
        val arrived = CountDownLatch(1)
        val release = CountDownLatch(1)
        caseStub.onDiscoveryRequest = {
            arrived.countDown()
            check(release.await(15, TimeUnit.SECONDS))
        }
        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        val future = CompletableFuture.supplyAsync { renewal.renewOnce() }
        check(arrived.await(15, TimeUnit.SECONDS))
        mutate(row)
        release.countDown()
        val outcome = future.get(15, TimeUnit.SECONDS)
        outcome.renewed shouldBe 0
        outcome.skipped shouldBe 1
        fx.providers
            .listAudit(row.id)
            .filter { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
            .size shouldBe 0
        revokeRow(fx, row.id)
    }

    private fun assertAuditFailureRollsBack(
        fx: ProviderPinFixture,
        http: ProviderMetadataHttpClient,
        now: AtomicReference<Instant>,
        baseTime: Instant,
    ) {
        val stub = track(FourOrigins())
        now.set(baseTime)
        val txRow = insertOidcRow(fx, stub, "r7-tx", baseTime)
        val oldExpiry = requireNotNull(txRow.metadataExpiresAt)
        now.set(baseTime.plus(Duration.ofHours(13)))
        every {
            fx.providers.appendAudit(any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } throws IllegalStateException("simulated audit failure")

        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 0, 0, 1)

        val observedExpiry =
            fx.owner
                .queryForObject(
                    "SELECT metadata_expires_at FROM public.auth_providers WHERE id = ?",
                    java.sql.Timestamp::class.java,
                    txRow.id,
                )?.toInstant()
        observedExpiry shouldBe oldExpiry
        fx.owner.queryForObject(
            "SELECT count(*) FROM public.auth_registry_audit WHERE provider_id = ? AND action = ?",
            Int::class.java,
            txRow.id,
            ProviderMetadataRenewal.AUDIT_ACTION,
        ) shouldBe 0

        clearMocks(fx.providers, answers = true, recordedCalls = false)
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)
        fx.providers.findProviderById(txRow.id)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(37))
        fx.providers
            .listAudit(txRow.id)
            .filter { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
            .size shouldBe 1
    }

    private fun revokeRow(
        fx: ProviderPinFixture,
        providerId: UUID,
    ) {
        fx.owner.update(
            "UPDATE public.auth_providers SET state = 'REVOKED', system_enabled = FALSE, revoked_at = clock_timestamp() WHERE id = ?",
            providerId,
        )
    }

    @Test
    fun `R8 - rotated keys at stored jwks_uri renew and record new digest in audit while snapshot keeps published version digests`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r8", clock = now::get)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val row = importProvider(fx, stub, http, "corp-r8")
        val initialSnapshot = requireNotNull(fx.providers.findProviderSnapshot(row.id))

        now.set(baseTime.plus(Duration.ofHours(13)))
        stub.jwksBody = FourOrigins.ROTATED_JWKS_BODY
        val expectedNewDigest = sha256Hex(FourOrigins.ROTATED_JWKS_BODY.toByteArray())
        expectedNewDigest shouldNotBe initialSnapshot.jwksDigest

        ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get).renewOnce() shouldBe
            ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)

        val audit = fx.providers.listAudit(row.id).first { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
        mapper.readTree(audit.detailsJson).path("jwks_digest").asText() shouldBe expectedNewDigest

        val afterSnapshot = requireNotNull(fx.providers.findProviderSnapshot(row.id))
        afterSnapshot.provider.currentVersion shouldBe row.currentVersion
        afterSnapshot.jwksDigest shouldBe initialSnapshot.jwksDigest
        afterSnapshot.metadataDigest shouldBe initialSnapshot.metadataDigest
        fx.providers.listProviderVersions(row.id).size shouldBe 1
    }

    @Test
    fun `R9 auth - a Business-only OIDC provider renews and remains eligible for Business past original expiry`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime)
        val fx = newFixture("r9", clock = now::get)
        val stub = track(FourOrigins())
        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val bizOnly = insertOidcRow(fx, stub, "biz-only", baseTime, systemEnabled = false)

        now.set(baseTime.plus(Duration.ofHours(13)))
        ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get).renewOnce() shouldBe
            ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)

        val pastOriginalExpiry = baseTime.plus(Duration.ofHours(25))
        val refreshed = requireNotNull(fx.providers.findProviderById(bizOnly.id))
        refreshed.isEligibleForBusiness(pastOriginalExpiry) shouldBe true
        refreshed.isUsableForSystem(pastOriginalExpiry) shouldBe false
    }

    @Test
    fun `R14a - twelve due providers are paged ten at a time in database id order wrapping cleanly`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime.plus(Duration.ofHours(14)))
        val fx = newFixture("r14a", spyRepositories = true, clock = now::get)
        val server = track(MultiPathOidcStub())
        val rows =
            (1..12).map { i ->
                server.setFailing("p$i", true)
                insertMultiPathOidcRow(fx, server, "p$i", baseTime)
            }
        val dbOrderIds = dbOrderedIds(fx)
        dbOrderIds.size shouldBe 12
        val idToReg = rows.associate { it.id to it.registrationId }
        val dbOrderRegs = dbOrderIds.map { requireNotNull(idToReg[it]) }

        val seenPageSizes = mutableListOf<Int>()
        every { fx.providers.listDueOidcProviders(any(), any(), any()) } answers {
            val result = callOriginal()
            seenPageSizes += result.size
            result
        }

        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val renewal = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)

        renewal.renewOnce()
        seenPageSizes shouldBe listOf(10)
        server.requestedNames() shouldBe dbOrderRegs.take(10)

        server.clearRequests()
        renewal.renewOnce()
        server.requestedNames() shouldBe dbOrderRegs.drop(10) + dbOrderRegs.take(8)
    }

    @Test
    fun `R14b - monotonic 60 s budget bounds each pass while cursor rotates past failures to renew healthy provider`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val civil = AtomicReference(baseTime.plus(Duration.ofHours(14))) // 10 hours left
        val monoNanos = AtomicLong(1_000_000_000_000L)
        val fx = newFixture("r14b", spyRepositories = true, clock = civil::get)
        val server = track(MultiPathOidcStub())
        val rows = (1..4).map { i -> insertMultiPathOidcRow(fx, server, "t$i", baseTime) }
        val dbOrderIds = dbOrderedIds(fx)
        val idToReg = rows.associate { it.id to it.registrationId }
        val orderedRegs = dbOrderIds.map { requireNotNull(idToReg[it]) }
        val failingRegs = orderedRegs.take(3)
        val healthyReg = orderedRegs.last()
        val civilSteppedBack = AtomicBoolean(false)

        failingRegs.forEachIndexed { idx, reg ->
            server.setFailing(reg, true)
            server.setHook(reg) {
                monoNanos.addAndGet(Duration.ofSeconds(15).toNanos())
                if (idx == 0 && civilSteppedBack.compareAndSet(false, true)) {
                    civil.set(civil.get().minus(Duration.ofHours(1)))
                }
            }
        }
        server.setFailing(healthyReg, false)

        every { fx.providers.listDueOidcProviders(any(), any(), any()) } answers {
            val result = callOriginal()
            monoNanos.addAndGet(Duration.ofSeconds(35).toNanos())
            result
        }

        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = civil::get)
        val renewal =
            ProviderMetadataRenewal(
                fx.providers,
                http,
                fx.transactionManager,
                clock = civil::get,
                nowNanos = monoNanos::get,
            )

        // Pass 1: list (+35s), p0 (+15s -> 50s), p1 (+15s -> 65s >= 60s -> stop). p2 and healthy not asked.
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(2, 0, 0, 2)
        server.requestedNames() shouldBe listOf(orderedRegs[0], orderedRegs[1])

        // Pass 2: list (+35s), p2 (+15s -> 50s), healthy (+0s -> 50s, renewed!), p0 (+15s -> 65s -> stop). p1 not asked.
        server.clearRequests()
        val expectedHealthyExpiry = civil.get().plus(Duration.ofHours(24))
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(3, 1, 0, 2)
        server.requestedNames() shouldBe listOf(orderedRegs[2], healthyReg, orderedRegs[0])
        fx.providers.findProviderByRegistrationId(healthyReg)?.metadataExpiresAt shouldBe expectedHealthyExpiry
        failingRegs.forEach { reg ->
            fx.providers.findProviderByRegistrationId(reg)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))
        }
    }

    @Test
    fun `R14c - unexpected exception on one provider is contained and remaining healthy sibling still renews`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime.plus(Duration.ofHours(14)))
        val fx = newFixture("r14c", clock = now::get)
        val server = track(MultiPathOidcStub())
        val rows = (1..2).map { i -> insertMultiPathOidcRow(fx, server, "c$i", baseTime) }
        val dbOrderIds = dbOrderedIds(fx)
        val idToReg = rows.associate { it.id to it.registrationId }
        val failingId = dbOrderIds.first()
        val healthyId = dbOrderIds.last()
        val failingIssuer = requireNotNull(fx.providers.findProviderById(failingId)?.issuerUri)

        val realHttp = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val spyHttp = spyk(realHttp)
        every { spyHttp.renewOidcMetadata(eq(failingIssuer), any(), any(), any(), any()) } throws IllegalStateException("unexpected boom")

        val registry = SimpleMeterRegistry()
        val renewal = ProviderMetadataRenewal(fx.providers, spyHttp, fx.transactionManager, meterRegistry = registry, clock = now::get)

        val logs1 = capturedLogs { renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(2, 1, 0, 1) }
        logs1.single { it.level == Level.WARN }.formattedMessage shouldContain "reason=IllegalStateException"
        failedTickCount(registry) shouldBe 1.0
        fx.providers.findProviderById(healthyId)?.metadataExpiresAt shouldBe now.get().plus(Duration.ofHours(24))
        fx.providers.findProviderById(failingId)?.metadataExpiresAt shouldBe baseTime.plus(Duration.ofHours(24))

        // Tick 2: asks the failing row alone (healthy is no longer due).
        server.clearRequests()
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 0, 0, 1)
        server.requestedNames() shouldBe emptyList()
        failedTickCount(registry) shouldBe 2.0
        idToReg[failingId].shouldNotBeNull()
    }

    @Test
    fun `R14d - a fresh ProviderMetadataRenewal instance starts at the lowest due id and skips already renewed rows`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime.plus(Duration.ofHours(14)))
        val fx = newFixture("r14d", clock = now::get)
        val server = track(MultiPathOidcStub())
        val rows = (1..3).map { i -> insertMultiPathOidcRow(fx, server, "d$i", baseTime) }
        val dbOrderIds = dbOrderedIds(fx)
        val idToReg = rows.associate { it.id to it.registrationId }
        val orderedRegs = dbOrderIds.map { requireNotNull(idToReg[it]) }

        // p0 and p2 fail; p1 succeeds.
        server.setFailing(orderedRegs[0], true)
        server.setFailing(orderedRegs[1], false)
        server.setFailing(orderedRegs[2], true)

        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val firstInstance = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        firstInstance.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(3, 1, 0, 2)

        // Restart: new instance starts from lowest due id (p0), then p2, and never asks renewed p1 again.
        server.clearRequests()
        val restarted = ProviderMetadataRenewal(fx.providers, http, fx.transactionManager, clock = now::get)
        restarted.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(2, 0, 0, 2)
        server.requestedNames() shouldBe listOf(orderedRegs[0], orderedRegs[2])
    }

    @Test
    fun `R14e - a page returned at exactly 60 s starts nothing and changes nothing, and the next prompt pass renews normally`() {
        val baseTime = Instant.parse("2026-12-26T12:00:00Z")
        val now = AtomicReference(baseTime.plus(Duration.ofHours(14)))
        val monoNanos = AtomicLong(5_000_000_000_000L)
        val fx = newFixture("r14e", spyRepositories = true, clock = now::get)
        val stub = track(FourOrigins())
        val row = insertOidcRow(fx, stub, "late-page", baseTime)
        val originalExpiry = requireNotNull(row.metadataExpiresAt)
        stub.resetCounts()

        val observedCursors = mutableListOf<UUID?>()
        val listDelayNanos = AtomicLong(Duration.ofSeconds(60).toNanos())
        every { fx.providers.listDueOidcProviders(any(), any(), any()) } answers {
            observedCursors += secondArg<UUID?>()
            val result = callOriginal()
            monoNanos.addAndGet(listDelayNanos.get())
            result
        }

        val http = ProviderMetadataHttpClient(objectMapper = mapper, allowLoopbackHttp = true, clock = now::get)
        val renewal =
            ProviderMetadataRenewal(
                fx.providers,
                http,
                fx.transactionManager,
                clock = now::get,
                nowNanos = monoNanos::get,
            )

        // Pass 1: list read takes exactly 60 s -> zero requests, no audit row, expiry & cursor unchanged, returns normally.
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(0, 0, 0, 0)
        stub.discoveryReads.get() shouldBe 0
        stub.keyReads.get() shouldBe 0
        fx.providers.findProviderById(row.id)?.metadataExpiresAt shouldBe originalExpiry
        fx.providers
            .listAudit(row.id)
            .filter { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
            .size shouldBe 0

        // Pass 2: list read prompt -> cursor was still null, one discovery + one JWKS GET, one renewal, one audit row.
        listDelayNanos.set(0L)
        renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 1, 0, 0)
        observedCursors shouldBe listOf(null, null)
        stub.discoveryReads.get() shouldBe 1
        stub.keyReads.get() shouldBe 1
        fx.providers.findProviderById(row.id)?.metadataExpiresAt shouldBe now.get().plus(Duration.ofHours(24))
        fx.providers
            .listAudit(row.id)
            .filter { it.action == ProviderMetadataRenewal.AUDIT_ACTION }
            .size shouldBe 1
    }

    // ---- helpers ----------------------------------------------------------------------------------------------------

    private fun completeLogin(
        fx: ProviderPinFixture,
        provider: AuthProviderRow,
        member: User,
    ): String {
        val cb = fx.callbackFor(provider, member)
        return fx
            .completeChallenge(fx.rawTx(cb), member.id)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
            .session.jwt
    }

    private fun verifyCallbackReachesMfa(
        fx: ProviderPinFixture,
        provider: AuthProviderRow,
        member: User,
        pinId: String?,
        pinRev: String?,
    ) {
        val cb = fx.callback(provider.registrationId, member.email, pinId, pinRev, subject = member.providerSubject)
        val challenge = fx.challenge(fx.rawTx(cb))
        val row = fx.owner.queryForMap("SELECT provider_id, provider_revision FROM public.member_mfa_challenges WHERE id = ?", challenge.id)
        row["provider_id"] shouldBe provider.id
        row["provider_revision"] shouldBe provider.revision
        val jwt =
            fx
                .completeChallenge(fx.rawTx(cb), member.id)
                .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
                .session.jwt
        fx
            .present(jwt)
            .principal
            .shouldNotBeNull()
            .providerPin shouldBe ProviderPin(provider.id, provider.revision)
    }

    @Suppress("LongParameterList")
    private fun assertR1DbInvariants(
        fx: ProviderPinFixture,
        imported: AuthProviderRow,
        renewedRow: AuthProviderRow,
        originalExpiry: Instant,
        renewalStartedAt: Instant,
        initialRegistryRev: Long,
        initialNamespace: AuthProviderNamespaceRow,
        initialVersionCount: Int,
        auditCountBefore: Int,
    ) {
        val renewedExpiry = requireNotNull(renewedRow.metadataExpiresAt)
        Duration.between(renewalStartedAt, renewedExpiry).toHours() shouldBeGreaterThanOrEqual 23L
        renewedExpiry.isAfter(originalExpiry.plus(Duration.ofHours(23))) shouldBe true
        renewedRow.revision shouldBe imported.revision
        renewedRow.trustRevision shouldBe imported.trustRevision
        renewedRow.currentVersion shouldBe imported.currentVersion
        fx.providers.readRegistryState().registryRevision shouldBe initialRegistryRev
        fx.providers.findProviderNamespace(imported.id, imported.revision) shouldBe initialNamespace
        fx.providers.listProviderVersions(imported.id).size shouldBe initialVersionCount

        val audits = fx.providers.listAudit(imported.id)
        audits.size shouldBe auditCountBefore + 1
        val renewAudit = audits.first()
        renewAudit.action shouldBe ProviderMetadataRenewal.AUDIT_ACTION
        renewAudit.outcome shouldBe ProviderMetadataRenewal.AUDIT_OUTCOME_ALLOWED
        renewAudit.reasonCode shouldBe ProviderMetadataRenewal.AUDIT_REASON_RENEWED
        renewAudit.actorUserId.shouldBeNull()
        renewAudit.beforeRevision shouldBe imported.revision
        renewAudit.afterRevision shouldBe imported.revision
        val details = mapper.readTree(renewAudit.detailsJson)
        details.path("metadata_digest").asText().length shouldBe 64
        details.path("jwks_digest").asText().length shouldBe 64
        details.path("previous_expires_at").asText() shouldBe originalExpiry.toString()
        details.path("new_expires_at").asText() shouldBe renewedExpiry.toString()
    }

    @Suppress("LongParameterList")
    private fun assertFailureTick(
        fx: ProviderPinFixture,
        renewal: ProviderMetadataRenewal,
        registry: SimpleMeterRegistry,
        row: AuthProviderRow,
        originalExpiry: Instant,
        auditCountBefore: Int,
        expectedReason: String,
        expectedTicks: Double,
    ) {
        val logs = capturedLogs { renewal.renewOnce() shouldBe ProviderMetadataRenewal.RenewalOutcome(1, 0, 0, 1) }
        fx.providers.findProviderById(row.id)?.metadataExpiresAt shouldBe originalExpiry
        fx.providers.listAudit(row.id).size shouldBe auditCountBefore
        val warn = logs.single { it.level == Level.WARN }.formattedMessage
        warn shouldContain "event=auth.provider_metadata_renewal_failed"
        warn shouldContain "provider_id=${row.id}"
        warn shouldContain "registration_id=${row.registrationId}"
        warn shouldContain "reason=$expectedReason"
        warn shouldContain "expires_at=$originalExpiry"
        failedTickCount(registry) shouldBe expectedTicks
    }

    private fun failedTickCount(registry: SimpleMeterRegistry): Double =
        registry.counter(ScheduledJob.FAILED_TICK_METER, ScheduledJob.JOB_TAG, ScheduledJob.PROVIDER_METADATA_RENEWAL.tag).count()

    private fun capturedLogs(block: () -> Unit): List<ILoggingEvent> {
        val logger = LoggerFactory.getLogger(ProviderMetadataRenewal::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            block()
        } finally {
            logger.detachAppender(appender)
        }
        return appender.list.toList()
    }

    @Suppress("LongParameterList")
    private fun insertOidcRow(
        fx: ProviderPinFixture,
        stub: FourOrigins,
        regId: String,
        fetchedAt: Instant,
        state: String = AuthProviderRow.STATE_ACTIVE,
        systemEnabled: Boolean = true,
        revokedAt: Instant? = null,
    ): AuthProviderRow {
        val id = UUID.randomUUID()
        val inserted =
            fx.providers.insertProvider(
                AuthProviderRow(
                    id = id,
                    registrationId = regId,
                    protocol = AuthProviderRow.PROTOCOL_OIDC,
                    state = state,
                    systemEnabled = systemEnabled,
                    displayName = regId,
                    issuerUri = stub.issuer,
                    discoveryUri = "${stub.issuer}/.well-known/openid-configuration",
                    jwksUri = stub.keys,
                    authorizationUri = stub.authorization,
                    tokenUri = stub.token,
                    userInfoUri = stub.info,
                    userNameAttribute = "sub",
                    emailsUri = null,
                    scopes = listOf("openid"),
                    pictureHosts = emptyList(),
                    trustEmailWithoutVerifiedClaim = false,
                    approvedRedirects = listOf("https://dp.example.com/login/oauth2/code/$regId"),
                    approvedOrigins = (stub.extras + stub.issuer).sorted(),
                    callbackUri = "https://dp.example.com/login/oauth2/code/$regId",
                    clientId = "$regId-client",
                    credentialRef = "sealed:provider:$id:v1",
                    credentialVersion = 1,
                    clientSecretSealed = null,
                    encryptionKeyVersion = null,
                    ownerId = "test",
                    currentVersion = 1L,
                    revision = 1L,
                    metadataExpiresAt = fetchedAt.plus(Duration.ofHours(24)),
                    revokedAt = revokedAt,
                    createdAt = fetchedAt,
                    updatedAt = fetchedAt,
                ),
            )
        fx.providers.upsertProviderNamespace(
            AuthProviderNamespaceRow(
                providerId = id,
                providerRevision = 1L,
                namespaceKind = NamespaceKind.OIDC_ISSUER,
                namespaceValue = stub.issuer,
                subjectRuleId = ProviderNamespaceAdapterEvidence.DEFAULT_OIDC_RULE,
                evidenceRevision = "oidc:${ProviderNamespaceAdapterEvidence.DEFAULT_OIDC_RULE}:rev:1",
                state = AuthProviderNamespaceRow.STATE_VERIFIED,
                createdAt = fetchedAt,
                updatedAt = fetchedAt,
            ),
        )
        return inserted
    }

    private fun insertMultiPathOidcRow(
        fx: ProviderPinFixture,
        server: MultiPathOidcStub,
        regId: String,
        fetchedAt: Instant,
    ): AuthProviderRow {
        val id = UUID.randomUUID()
        val issuer = "${server.baseUrl}/$regId"
        return fx.providers.insertProvider(
            AuthProviderRow(
                id = id,
                registrationId = regId,
                protocol = AuthProviderRow.PROTOCOL_OIDC,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = true,
                displayName = regId,
                issuerUri = issuer,
                discoveryUri = "$issuer/.well-known/openid-configuration",
                jwksUri = "$issuer/jwks",
                authorizationUri = "$issuer/auth",
                tokenUri = "$issuer/token",
                userInfoUri = "$issuer/userinfo",
                userNameAttribute = "sub",
                emailsUri = null,
                scopes = listOf("openid"),
                pictureHosts = emptyList(),
                trustEmailWithoutVerifiedClaim = false,
                approvedRedirects = listOf("https://dp.example.com/login/oauth2/code/$regId"),
                approvedOrigins = listOf(server.baseUrl),
                callbackUri = "https://dp.example.com/login/oauth2/code/$regId",
                clientId = "$regId-client",
                credentialRef = "sealed:provider:$id:v1",
                credentialVersion = 1,
                clientSecretSealed = null,
                encryptionKeyVersion = null,
                ownerId = "test",
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = fetchedAt.plus(Duration.ofHours(24)),
                revokedAt = null,
                createdAt = fetchedAt,
                updatedAt = fetchedAt,
            ),
        )
    }

    private fun insertOAuth2Row(
        fx: ProviderPinFixture,
        regId: String,
        createdAt: Instant,
    ): AuthProviderRow {
        val id = UUID.randomUUID()
        val inserted =
            fx.providers.insertProvider(
                AuthProviderRow(
                    id = id,
                    registrationId = regId,
                    protocol = AuthProviderRow.PROTOCOL_OAUTH2,
                    state = AuthProviderRow.STATE_ACTIVE,
                    systemEnabled = true,
                    displayName = "GitHub",
                    issuerUri = null,
                    discoveryUri = null,
                    jwksUri = null,
                    authorizationUri = "https://github.com/login/oauth/authorize",
                    tokenUri = "https://github.com/login/oauth/access_token",
                    userInfoUri = "https://api.github.com/user",
                    userNameAttribute = "id",
                    emailsUri = "https://api.github.com/user/emails",
                    scopes = listOf("read:user", "user:email"),
                    pictureHosts = emptyList(),
                    trustEmailWithoutVerifiedClaim = false,
                    approvedRedirects = listOf("https://dp.example.com/login/oauth2/code/$regId"),
                    approvedOrigins = emptyList(),
                    callbackUri = "https://dp.example.com/login/oauth2/code/$regId",
                    clientId = "gh-client",
                    credentialRef = "sealed:provider:$id:v1",
                    credentialVersion = 1,
                    clientSecretSealed = TestMfaSupport.sealer.seal("gh-secret", id.toString()),
                    encryptionKeyVersion = TestMfaSupport.sealer.currentKeyVersion(),
                    ownerId = "test",
                    currentVersion = 1L,
                    revision = 1L,
                    metadataExpiresAt = null,
                    revokedAt = null,
                    createdAt = createdAt,
                    updatedAt = createdAt,
                ),
            )
        fx.providers.upsertProviderNamespace(
            AuthProviderNamespaceRow(
                providerId = id,
                providerRevision = 1L,
                namespaceKind = NamespaceKind.OAUTH2_PROVIDER,
                namespaceValue = "github",
                subjectRuleId = "oauth2:github:id:v1",
                evidenceRevision = "oauth2:github:v1:rev:1",
                state = AuthProviderNamespaceRow.STATE_VERIFIED,
                createdAt = createdAt,
                updatedAt = createdAt,
            ),
        )
        return inserted
    }

    private fun plantReservedName(
        fx: ProviderPinFixture,
        providerId: UUID,
        reserved: String,
    ) {
        fx.owner.execute("ALTER TABLE public.auth_providers DISABLE TRIGGER trg_auth_providers_reserved_registration_id")
        try {
            fx.owner.update("UPDATE public.auth_providers SET registration_id = ? WHERE id = ?", reserved, providerId)
        } finally {
            fx.owner.execute("ALTER TABLE public.auth_providers ENABLE TRIGGER trg_auth_providers_reserved_registration_id")
        }
    }

    private fun dbOrderedIds(fx: ProviderPinFixture): List<UUID> =
        fx.owner.queryForList("SELECT id FROM public.auth_providers ORDER BY id ASC", UUID::class.java).map { checkNotNull(it) }

    private fun saveAuthzCookie(
        repository: CookieOAuth2AuthorizationRequestRepository,
        provider: AuthProviderRow,
    ): String {
        val response = MockHttpServletResponse()
        val authz =
            OAuth2AuthorizationRequest
                .authorizationCode()
                .authorizationUri(requireNotNull(provider.authorizationUri))
                .clientId(provider.clientId)
                .redirectUri(provider.callbackUri)
                .state("state-${UUID.randomUUID()}")
                .attributes(
                    mapOf(
                        "registration_id" to provider.registrationId,
                        CookieOAuth2AuthorizationRequestRepository.ATTR_PROVIDER_ID to provider.id.toString(),
                        CookieOAuth2AuthorizationRequestRepository.ATTR_PROVIDER_REVISION to provider.revision.toString(),
                    ),
                ).build()
        repository.saveAuthorizationRequest(authz, MockHttpServletRequest(), response)
        return requireNotNull(response.getCookie(AUTHZ_COOKIE)).value
    }

    private fun removeAuthzCookie(
        repository: CookieOAuth2AuthorizationRequestRepository,
        registrationId: String,
        cookieValue: String,
    ): Triple<OAuth2AuthorizationRequest?, String?, String?> {
        val request = MockHttpServletRequest("GET", "/login/oauth2/code/$registrationId")
        request.setCookies(Cookie(AUTHZ_COOKIE, cookieValue))
        val removed = repository.removeAuthorizationRequest(request, MockHttpServletResponse())
        val pinId = request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_ID) as? String
        val pinRev = request.getAttribute(CookieOAuth2AuthorizationRequestRepository.REQUEST_ATTR_PROVIDER_REVISION) as? String
        return Triple(removed, pinId, pinRev)
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    /** Multi-path local OIDC server for R14: serves `/<name>/.well-known/openid-configuration` and `/<name>/jwks`. */
    private class MultiPathOidcStub : AutoCloseable {
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        private val failing = mutableMapOf<String, Boolean>()
        private val hooks = mutableMapOf<String, () -> Unit>()
        private val requests = CopyOnWriteArrayList<String>()

        init {
            server.createContext("/") { ex ->
                val path = ex.requestURI.path
                val name = path.removePrefix("/").substringBefore('/')
                when {
                    path.endsWith("/.well-known/openid-configuration") -> {
                        requests += name
                        hooks[name]?.invoke()
                        val fail = failing[name] == true
                        val issuer = "$baseUrl/$name"
                        val body =
                            if (fail) {
                                "{}"
                            } else {
                                """{"issuer":"$issuer","authorization_endpoint":"$issuer/auth","token_endpoint":"$issuer/token",""" +
                                    """"jwks_uri":"$issuer/jwks","userinfo_endpoint":"$issuer/userinfo"}"""
                            }
                        val bytes = body.toByteArray()
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(if (fail) 500 else 200, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }

                    path.endsWith("/jwks") -> {
                        val bytes = FourOrigins.DEFAULT_JWKS_BODY.toByteArray()
                        ex.responseHeaders.add("Content-Type", "application/json")
                        ex.sendResponseHeaders(200, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }

                    else -> {
                        ex.sendResponseHeaders(404, -1)
                        ex.close()
                    }
                }
            }
            server.start()
        }

        fun setFailing(
            name: String,
            fail: Boolean,
        ) {
            failing[name] = fail
        }

        fun setHook(
            name: String,
            hook: () -> Unit,
        ) {
            hooks[name] = hook
        }

        fun requestedNames(): List<String> = requests.toList()

        fun clearRequests() = requests.clear()

        override fun close() = server.stop(0)
    }

    private companion object {
        const val AUTHZ_COOKIE = "dp_oauth2_authz"
    }
}
