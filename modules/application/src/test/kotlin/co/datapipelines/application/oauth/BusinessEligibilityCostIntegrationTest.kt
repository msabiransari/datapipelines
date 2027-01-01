package co.datapipelines.application.oauth

import co.datapipelines.application.business.statementsOnly
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.VerifiedBusinessSession
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.system.measureNanoTime

/** How often the domain is asked, what its interval ends, and what each check costs the primary (#1239, design §11.3). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessEligibilityCostIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `the domain is asked once at each issuance and never at a use`() {
        val world = BusinessPeopleWorld(rig)
        val native = world.nativeApp()
        val person = world.linked(world.app, native).also { world.assign(it.principalId, BusinessScope.BUSINESS) }
        val opening = world.asks(0, "the browser's sign-in and its opening grant") { world.opening(person) }
        val opened = world.asks(1, "the open") { world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>() }
        val session = world.asks(0, "a session check") { world.active(opened) }
        val token = world.asks(1, "a resource grant") { world.token(session) }
        world.asks(0, "ten uses") { repeat(10) { world.use(token).shouldBeInstanceOf<BusinessGrantVerdict.Active>() } }
        val code = world.asks(0, "the native sign-in") { world.code(person, native) }
        world.asks(1, "the native exchange") {
            world.exchange(world.codeRequest(code, native)).shouldBeInstanceOf<TokenOutcome.Issued>()
        }
        val delegation = BusinessDelegationWorld(rig)
        val prepared = delegation.people.asks(1, "a delegation's preparation") { delegation.prepared() }
        val subject =
            delegation.people.asks(0, "its pickup") {
                delegation.pickup(prepared = prepared).shouldBeInstanceOf<DelegationSubjectOutcome.Issued>().subject
            }
        val delegated = delegation.people.asks(1, "a delegated exchange") { delegation.exchanged(subject.subjectToken) }
        delegation.people.asks(0, "a delegated use") { delegation.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Active>() }
    }

    @Test
    fun `an eligibility that ran out overnight ends every issuance and every use without an event`() {
        val world = BusinessPeopleWorld(rig)
        val native = world.nativeApp()
        val person = world.linked(world.app, native).also { world.assign(it.principalId, BusinessScope.BUSINESS) }
        val waitingOpening = world.opening(person)
        val waitingCode = world.code(person, native)
        val midnight = world.primaryNow().plusSeconds(SECONDS_TO_MIDNIGHT)
        world.eligibility = { it.until(midnight) }
        val opened = world.session(person)
        val session = world.active(opened)
        val token = world.token(session)
        opened.sessionExpiresAt.isAfter(midnight) shouldBe false
        world.passes(midnight)
        world.use(token).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        world.replicaB.issuer.resourceGrants
            .issue(session)
            .shouldBeInstanceOf<ResourceGrantOutcome.Denied>()
        world.open(waitingOpening) shouldBe BusinessOpenOutcome.Refused
        world.exchange(world.codeRequest(waitingCode, native)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
    }

    @Test
    fun `an eligibility that ran out overnight ends a backend's exchange and use`() {
        val world = BusinessDelegationWorld(rig)
        val midnight = world.people.primaryNow().plusSeconds(SECONDS_TO_MIDNIGHT)
        val subject = world.subject()
        world.people.eligibility = { it.until(midnight) }
        val delegated = world.exchanged(subject.subjectToken)
        world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        world.people.passes(midnight)
        world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.exchange(subject.subjectToken) shouldBe BusinessDelegationWorld.REFUSED
        world.pickup().shouldBeInstanceOf<DelegationSubjectOutcome.Denied>()
    }

    @Test
    fun `a hundred checks and a hundred grants stay inside their budgets for one client and for sixteen`() {
        val world = BusinessPeopleWorld(rig)
        val session = world.active(world.session(world.member()))
        val use = { token: String -> world.use(token).shouldBeInstanceOf<BusinessGrantVerdict.Active>() }
        listOf(1, CLIENTS).forEach { clients ->
            val token = world.token(session)
            measured("use, $clients client(s)", clients, world, USE, 0) { use(token) }
            measured("grant, $clients client(s)", clients, world, GRANT, REQUESTS) { world.token(session) }
        }
        val token = world.token(session)
        val ended = world.token(session)
        val id = UUID.fromString(SignedJWT.parse(ended).jwtClaimsSet.jwtid)
        rig.bed.migrator.update("UPDATE business_auth.oauth_grants SET state = 'REVOKED', revoked_at = now() WHERE id = ?", id) shouldBe 1
        measured("denial, $CLIENTS client(s)", CLIENTS, world, USE, 0) {
            world.use(ended).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        }
        world.side.verdict = ClientSideVerdict.Unavailable("clearance_unreadable")
        measured("outage, $CLIENTS client(s)", CLIENTS, world, USE, 0) {
            world.use(token).shouldBeInstanceOf<BusinessGrantVerdict.Impaired>()
        }
        world.side.verdict = ClientSideVerdict.Open
        withClue("the first request after the outage passes, and so does the denied grant's sibling") { use(token) }
    }

    // ---- measuring ---------------------------------------------------------------------------------------------------

    /** The most statements one request may send, and the slowest its 95th percentile may be for one client and for sixteen. */
    private class Budget(
        val statements: Int,
        val alone: Long,
        val together: Long,
    )

    private fun measured(
        what: String,
        clients: Int,
        world: BusinessPeopleWorld,
        budget: Budget,
        asks: Int,
        request: () -> Unit,
    ) {
        val asked = world.asked.size
        val nanos = mutableListOf<Long>()
        val statements =
            rig.bed.dataSource
                .record { nanos += timed(clients, request) }
                .statementsOnly()
                .size
        val sorted = nanos.map { it / NANOS_PER_MS }.sorted()
        println(
            "oauth-cost | $what | first ${nanos.first() / NANOS_PER_MS} ms | median ${sorted[REQUESTS / 2]} ms | " +
                "p95 ${sorted[P95]} ms | statements/request ${statements / REQUESTS} | domain reads ${world.asked.size - asked}",
        )
        withClue(what) {
            nanos.size shouldBe REQUESTS
            world.asked.size - asked shouldBe asks
            statements shouldBeLessThanOrEqualTo budget.statements * REQUESTS
            sorted[P95] shouldBeLessThanOrEqualTo if (clients == 1) budget.alone else budget.together
        }
    }

    private fun timed(
        clients: Int,
        request: () -> Unit,
    ): List<Long> {
        val pool = Executors.newFixedThreadPool(clients)
        try {
            return pool.invokeAll(List(REQUESTS) { Callable { measureNanoTime(request) } }).map { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun <T> BusinessPeopleWorld.asks(
        times: Int,
        what: String,
        step: () -> T,
    ): T {
        val before = asked.size
        val result = step()
        withClue(what) { asked.size - before shouldBe times }
        return result
    }

    private fun EligibilityRequestV1.until(end: Instant): EligibilityAnswerV1 =
        EligibilityAnswerV1.Answered(candidates.map { EligibleCandidate(it.assignmentId, it.scope, primaryTime.minusSeconds(60), end) })

    private fun BusinessPeopleWorld.primaryNow(): Instant =
        requireNotNull(rig.bed.migrator.queryForObject("SELECT clock_timestamp()", java.sql.Timestamp::class.java)).toInstant()

    private fun BusinessPeopleWorld.passes(end: Instant) {
        while (!primaryNow().isAfter(end)) Thread.sleep(POLL_MS)
    }

    private fun BusinessPeopleWorld.active(opened: BusinessOpenOutcome.Opened): VerifiedBusinessSession =
        verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session

    private fun BusinessPeopleWorld.token(session: VerifiedBusinessSession): String =
        replicaB.issuer.resourceGrants
            .issue(session)
            .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
            .grant.accessToken

    private fun BusinessPeopleWorld.use(token: String): BusinessGrantVerdict =
        replicaA.issuer.grantVerifier.verify(token, EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY)

    private companion object {
        const val REQUESTS = 100
        const val CLIENTS = 16
        const val P95 = 94
        const val NANOS_PER_MS = 1_000_000L
        const val SECONDS_TO_MIDNIGHT = 4L
        const val POLL_MS = 100L
        val USE = Budget(statements = 25, alone = 250, together = 1_000)

        /** Two transactions around one domain read; each reads the chosen assignment for the session and again for the choice. */
        val GRANT = Budget(statements = 60, alone = 500, together = 2_000)
    }
}
