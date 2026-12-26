package co.datapipelines.integration

import co.datapipelines.application.transition.OauthClosureReport
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.ClientSideVerdict
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One installation served by two running applications (#1239 §A, first failing case): what one of them issued, the other
 * redeems, refuses, revokes and settles, in either order of arrival. Both are the packaged application over HTTP and one
 * PostgreSQL primary; only the parts later lanes deliver are scripted.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthGrantsContractTest {
    private class Peer(
        val port: Int,
        val context: ConfigurableApplicationContext,
    )

    /** One person signed in to management at the first server, admitted to [client], reaching the servers from [address]. */
    private inner class Person(
        val client: UUID = installation.browserClient(),
        val address: String = address(),
    ) {
        val email = "grants-${UUID.randomUUID().toString().take(EMAIL_CHARS)}@example.test"
        val id = installation.person(email, PASSWORD)
        val browser = OauthLiveBrowser(one.port, database)
        val at = OauthLiveClient(client, one.port, address)

        init {
            installation.admit(id, listOf(client))
            browser.finish(email, browser.login(email, PASSWORD)).location shouldBe "/dashboard"
        }

        /** A code this person's application was sent back with. */
        fun code(): String {
            val answer = at.authorize(browser.cookies)
            answer.statusCode shouldBe FOUND
            return OauthLiveClient.returned(answer.header("Location"))["code"].shouldNotBeNull()
        }

        fun grants(state: String): Int = installation.count("oauth_grants", "subject_user_id = '$id' AND state = '$state'")

        fun codes(state: String): Int = installation.count("oauth_codes", "member_id = '$id' AND state = '$state'")

        /** The closure receipts naming this person, as trigger and state. */
        fun receipts(): List<String> = receiptsOf(id)
    }

    private val database by lazy { SharedE2e.scratchDatabase("oauth_grants_contract_1239") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val key = RegistryContractReplica.newKeyBase64()
    private val script = OauthLiveScript()
    private val idp = OidcSignInStubIdp()
    private val locks by lazy { OauthLockWatch(database) }
    private val addresses = AtomicInteger()
    private lateinit var one: Peer
    private lateinit var two: Peer
    private lateinit var installation: OauthLiveInstallation

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        one = boot()
        two = boot()
        installation = OauthLiveInstallation(harness.migrator, script, PROVIDER)
    }

    @AfterAll
    fun stop() {
        if (::two.isInitialized) two.context.close()
        if (::one.isInitialized) one.context.close()
        idp.close()
    }

    // ------------------------------------------------------------------ one code, two servers

    @Test
    fun `a code issued by one server is redeemed once at the other, and presenting it again closes what it issued`() {
        val person = Person()
        val code = person.code()
        val sibling = person.at.redeem(person.code())
        sibling.statusCode shouldBe OK

        person.at
            .via(two.port)
            .redeem(code)
            .statusCode shouldBe OK
        person.grants(ACTIVE) shouldBe 2

        refused(person.at.redeem(code)) shouldBe (BAD_REQUEST to "invalid_grant")
        person.grants(ACTIVE) shouldBe 1
        person.grants(REVOKED) shouldBe 1
        // The third presentation finds the same receipt and the same transition.
        refused(person.at.via(two.port).redeem(code)) shouldBe (BAD_REQUEST to "invalid_grant")
        person.receipts() shouldBe listOf("code_replay SETTLED")
        transitions(person.id) shouldBe listOf("code_child")
        person.grants(ACTIVE) shouldBe 1
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `of two simultaneous redemptions of one code the first wins, and the second closes the family`(firstAtOne: Boolean) {
        val person = Person()
        val code = person.code()
        val servers = if (firstAtOne) listOf(one, two) else listOf(two, one)

        val (first, second) =
            locks.queued(
                "SELECT id FROM public.oauth_codes WHERE member_id = '${person.id}' FOR UPDATE",
                servers.map { peer -> { person.at.via(peer.port).redeem(code) } },
            )

        first.statusCode shouldBe OK
        refused(second) shouldBe (BAD_REQUEST to "invalid_grant")
        person.codes("CONSUMED") shouldBe 1
        person.grants(ACTIVE) + person.grants(REVOKED) shouldBe 1
        person.grants(REVOKED) shouldBe 1
        person.receipts() shouldBe listOf("code_replay SETTLED")
    }

    // ------------------------------------------------------------------ redemption against its ends

    @Test
    fun `a client switched off during a redemption waits for it, and a redemption that waits for the switch is refused`() {
        val client = installation.browserClient()
        val person = Person(client)
        val early = person.code()
        val late = person.code()
        val off = "UPDATE public.oauth_system_clients SET state = 'DISABLED', revision = revision + 1 WHERE id = '$client'"

        val (minted, _) = whileMinting({ person.at.redeem(early) }) { harness.migrator.update(off) }
        minted.statusCode shouldBe OK
        person.grants(ACTIVE) shouldBe 1

        harness.migrator.update("UPDATE public.oauth_system_clients SET state = 'ACTIVE' WHERE id = ?", client)
        val refusal = locks.queued(off, listOf({ person.at.via(two.port).redeem(late) })).single()
        refusal.statusCode shouldBeInRange BAD_REQUEST..UNAUTHORIZED
        person.grants(ACTIVE) shouldBe 1
        person.codes("CONSUMED") shouldBe 1
    }

    @Test
    fun `a sign-out during a redemption waits for it and ends its grant, and a redemption behind a sign-out is refused`() {
        val person = Person()
        val code = person.code()
        val (minted, signedOut) = whileMinting({ person.at.redeem(code) }) { person.browser.signOut(two.port) }
        minted.statusCode shouldBe OK
        signedOut.statusCode shouldBe FOUND
        // The sign-out saw the grant it waited for: its receipt owes the closure, which either server completes.
        person.receipts() shouldBe listOf("sign_in_closure PENDING")
        maintain(one) shouldBe OauthClosureReport(settled = 1)
        person.grants(ACTIVE) shouldBe 0
        person.grants(REVOKED) shouldBe 1
        person.receipts() shouldBe listOf("sign_in_closure SETTLED")

        val other = Person()
        val unused = other.code()
        val (left, refusal) =
            locks.queued(
                "SELECT id FROM public.oauth_system_ceremonies WHERE member_id = '${other.id}' FOR UPDATE",
                listOf({ other.browser.signOut() }, { other.at.via(two.port).redeem(unused) }),
            )
        left.statusCode shouldBe FOUND
        refused(refusal) shouldBe (BAD_REQUEST to "invalid_grant")
        installation.count("oauth_grants", "subject_user_id = '${other.id}'") shouldBe 0
        other.at.authorize(other.browser.cookies).header("Location") shouldBe "/login"
    }

    // ------------------------------------------------------------------ services

    @Test
    fun `one service assertion presented at both servers at once issues one token`() {
        val service = installation.service()
        val assertion = service.assertion()
        val address = address()
        val answers =
            locks.queued(
                "SELECT id FROM public.oauth_system_clients WHERE id = '${service.id}' FOR UPDATE",
                listOf(one, two).map { peer -> { service.token(peer.port, address, assertion) } },
            )
        answers.map { it.statusCode } shouldContainExactlyInAnyOrder listOf(OK, UNAUTHORIZED)
        refused(answers.single { it.statusCode != OK }).second shouldBe "invalid_client"
        installation.count("oauth_grants", "client_id = '${service.id}'") shouldBe 1
    }

    @Test
    fun `a service revokes its own token at the other server, and neither a sibling token nor another service is touched`() {
        val service = installation.service()
        val stranger = installation.service()
        val address = address()
        val token = service.token(one.port, address).accessToken()
        service.token(one.port, address).statusCode shouldBe OK
        stranger.token(two.port, address).statusCode shouldBe OK

        // Another service learns nothing and ends nothing.
        stranger.revoke(two.port, address, token).statusCode shouldBe OK
        states(service) shouldBe mapOf(ACTIVE to 2)
        receiptsOf(service.account) shouldBe emptyList()

        repeat(2) { service.revoke(two.port, address, token).statusCode shouldBe OK }
        states(service) shouldBe mapOf(ACTIVE to 1, REVOKED to 1)
        states(stranger) shouldBe mapOf(ACTIVE to 1)
        receiptsOf(service.account) shouldBe listOf("token_revoke SETTLED")
        transitions(service.account) shouldBe listOf("service")
    }

    // ------------------------------------------------------------------ a reset accepted by the host command

    @Test
    fun `a factor reset by the host command denies at once, and another server settles what it left`() {
        val person = Person()
        val pending = person.code()
        person.at.redeem(person.code()).statusCode shouldBe OK

        val reset =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", person.id.toString()),
                db = database,
                extraProps = mapOf("datapipelines.db.encryption-key" to key),
            )
        withClue(reset.stderr) { reset.exitCode shouldBe 0 }
        person.receipts() shouldBe listOf("factor_reset PENDING")
        // The command is gone; both servers refuse the old sign-in and its code before anything is settled.
        listOf(one, two).forEach { refused(person.at.via(it.port).redeem(pending)) shouldBe (BAD_REQUEST to "invalid_grant") }
        person.at.authorize(person.browser.cookies).header("Location") shouldBe "/login"

        maintain(two) shouldBe OauthClosureReport(settled = 1)
        person.grants(ACTIVE) shouldBe 0
        person.receipts() shouldBe listOf("factor_reset SETTLED")
        // Settled is settled: another turn, at the other server, finds nothing to repeat.
        maintain(one) shouldBe OauthClosureReport()
        transitions(person.id) shouldBe listOf("code_child", "origin_authority")
    }

    // ------------------------------------------------------------------ a side that is not open

    @Test
    fun `while the side cannot be proven open nothing is issued at either server, and the same code works afterwards`() {
        val person = Person()
        val code = person.code()
        val service = installation.service()
        val before = totals()
        listOf(ClientSideVerdict.Closed("test"), ClientSideVerdict.Unavailable("test")).forEach { verdict ->
            script.side = verdict
            try {
                listOf(one, two).forEach { peer ->
                    withClue("$verdict at ${peer.port}") {
                        refused(person.at.via(peer.port).redeem(code)) shouldBe (UNAVAILABLE to "temporarily_unavailable")
                        refused(service.token(peer.port, person.address)) shouldBe (UNAVAILABLE to "temporarily_unavailable")
                        val returned =
                            OauthLiveClient.returned(
                                person.at
                                    .via(peer.port)
                                    .authorize(person.browser.cookies)
                                    .header("Location"),
                            )
                        returned["error"] shouldBe "temporarily_unavailable"
                        returned shouldNotContainKey "code"
                    }
                }
            } finally {
                script.side = ClientSideVerdict.Open
            }
        }
        totals() shouldBe before
        person.at
            .via(two.port)
            .redeem(code)
            .statusCode shouldBe OK
        service.token(two.port, person.address).statusCode shouldBe OK
    }

    // ------------------------------------------------------------------ the shared minute budgets

    @Test
    fun `an address spends one budget over both servers and every charged route, and a fresh address is not affected`() {
        val address = address()
        val foreign = OauthLiveClient(UUID.randomUUID(), one.port, address)
        withinOneWindow()
        repeat(ADDRESS_LIMIT) { turn ->
            val peer = if (turn % 2 == 0) one else two
            val answer = if (turn % 3 == 0) foreign.via(peer.port).revoke("x.y.z") else foreign.via(peer.port).authorize()
            answer.statusCode shouldBeInRange OK..UNAUTHORIZED
        }
        listOf(foreign.via(two.port).authorize(), foreign.revoke("x.y.z"), foreign.redeem("A".repeat(CODE_CHARS))).forEach(::limited)
        foreign.via(one.port, address()).authorize().statusCode shouldBe BAD_REQUEST
        // Neither discovery nor management pays from it.
        OauthLiveClient.from(two.port, address).get("/.well-known/oauth-authorization-server").statusCode shouldBe OK
        OauthLiveClient.from(two.port, address).get("/login").statusCode shouldBe OK
    }

    @Test
    fun `a client spends one budget over both servers from any address, and its sibling is not affected`() {
        val client = installation.browserClient()
        val sibling = installation.browserClient()
        val code = "A".repeat(CODE_CHARS)
        withinOneWindow()
        repeat(CLIENT_LIMIT) { turn ->
            val at = OauthLiveClient(client, if (turn % 2 == 0) one.port else two.port, address())
            val answer = if (turn % 3 == 0) at.revoke("x.y.z") else at.redeem(code)
            answer.statusCode shouldBe if (turn % 3 == 0) OK else BAD_REQUEST
        }
        limited(OauthLiveClient(client, one.port, address()).redeem(code))
        limited(OauthLiveClient(client, two.port, address()).revoke("x.y.z"))
        refused(OauthLiveClient(sibling, two.port, address()).redeem(code)) shouldBe (BAD_REQUEST to "invalid_grant")
        installation.count("oauth_revocations", "origin_client_id = '$client'") shouldBe 0
    }

    // ------------------------------------------------------------------ helpers

    private fun boot(): Peer {
        val app =
            LiveRegistryApp(
                database,
                key,
                listOf(LiveRegistryApp.Provider(PROVIDER, idp.issuer(PROVIDER), "grants-client")),
                shape = OauthLiveApp.shape(script, SETTINGS),
            )
        return Peer(app.port, app.started())
    }

    /** A caller nobody else in this suite is, as the trusted proxy in front of both servers names it. */
    private fun address(): String = "198.51.${100 + addresses.incrementAndGet() / OCTET}.${addresses.get() % OCTET}"

    /** Runs [request] up to its admission, then [ending] until it waits for that transaction, then both to their end. */
    private fun <T> whileMinting(
        request: () -> Response,
        ending: () -> T,
    ): Pair<Response, T> {
        val reached = CountDownLatch(1)
        val release = CountDownLatch(1)
        script.duringMint = {
            script.duringMint = {}
            reached.countDown()
            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "nobody let the redemption go on" }
        }
        val minting = CompletableFuture.supplyAsync(request)
        try {
            check(reached.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the redemption never reached its admission" }
            val closing = CompletableFuture.supplyAsync(ending)
            locks.awaitBlocked(closing)
            release.countDown()
            return minting.get(WAIT_SECONDS, TimeUnit.SECONDS) to closing.get(WAIT_SECONDS, TimeUnit.SECONDS)
        } finally {
            script.duringMint = {}
            release.countDown()
        }
    }

    private fun maintain(peer: Peer): OauthClosureReport {
        val receipts = OauthRevocationRepository(peer.context.getBean(NamedParameterJdbcTemplate::class.java), OauthSide.SYSTEM)
        return peer.context
            .getBean(WriteRecoveryAssembly::class.java)
            .oauthMaintenance(listOf(receipts))
            .runOnce()
    }

    private fun receiptsOf(userId: UUID): List<String> =
        harness.migrator.query(
            "SELECT trigger_kind || ' ' || state FROM public.oauth_revocations WHERE subject_user_id = ? ORDER BY created_at",
            { row, _ -> row.getString(1) },
            userId,
        )

    /** What the closures of [userId] ended, one entry per finished transition. */
    private fun transitions(userId: UUID): List<String> =
        harness.migrator.query(
            "SELECT t.target_kind FROM public.oauth_revocation_targets t JOIN public.oauth_revocations r ON r.id = t.revocation_id " +
                "JOIN public.write_transitions w ON w.transition_id = t.transition_id WHERE r.subject_user_id = ? " +
                "AND w.completed_at IS NOT NULL ORDER BY t.target_kind",
            { row, _ -> row.getString(1) },
            userId,
        )

    private fun states(service: OauthLiveService): Map<String, Int> =
        listOf(ACTIVE, REVOKED)
            .associateWith { installation.count("oauth_grants", "client_id = '${service.id}' AND state = '$it'") }
            .filterValues { it > 0 }

    private fun totals(): Map<String, Int> =
        listOf("oauth_attempts", "oauth_codes", "oauth_families", "oauth_grants", "oauth_revocations", "write_transitions")
            .associateWith { installation.count(it) }

    private fun refused(answer: Response): Pair<Int, String?> = answer.statusCode to answer.jsonPath().getString("error")

    private fun limited(answer: Response) {
        answer.statusCode shouldBe TOO_MANY
        answer.header("Retry-After").toInt() shouldBeInRange 1..WINDOW_SECONDS
    }

    private fun Response.accessToken(): String {
        statusCode shouldBe OK
        return jsonPath().getString("access_token").shouldNotBeNull()
    }

    /** The budgets count by calendar minute: a run that would cross into the next one starts there instead. */
    private fun withinOneWindow() {
        val left = WINDOW_SECONDS - Instant.now().epochSecond % WINDOW_SECONDS
        if (left < ROOM_SECONDS) Thread.sleep(TimeUnit.SECONDS.toMillis(left) + 1)
    }

    private companion object {
        const val PROVIDER = "grants"
        const val PASSWORD = "Grants-Test-Passphrase-1"
        const val ACTIVE = "ACTIVE"
        const val REVOKED = "REVOKED"
        const val EMAIL_CHARS = 12
        const val CODE_CHARS = 43
        const val OCTET = 250
        const val WAIT_SECONDS = 20L
        const val WINDOW_SECONDS = 60
        const val ROOM_SECONDS = 20
        const val ADDRESS_LIMIT = 9
        const val CLIENT_LIMIT = 12
        const val OK = 200
        const val FOUND = 302
        const val BAD_REQUEST = 400
        const val UNAUTHORIZED = 401
        const val TOO_MANY = 429
        const val UNAVAILABLE = 503

        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to ADDRESS_LIMIT.toString(),
                "datapipelines.auth.oauth.token-per-client" to CLIENT_LIMIT.toString(),
                "datapipelines.auth.rate-limit.login-per-minute" to "1000",
                "datapipelines.auth.trusted-proxies" to "127.0.0.1/32,::1/128",
            )
    }
}
