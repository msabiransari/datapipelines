package co.datapipelines.integration

import co.datapipelines.application.oauth.IssuerKeyCommand
import co.datapipelines.application.oauth.IssuerKeyOutcome
import co.datapipelines.application.oauth.SystemOauthFacade
import co.datapipelines.application.transition.OauthClosureReport
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.integration.OauthAnswers.BAD_REQUEST
import co.datapipelines.integration.OauthAnswers.FOUND
import co.datapipelines.integration.OauthAnswers.INVALID_CLIENT
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.UNAUTHORIZED
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE_TOKEN
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.limited
import co.datapipelines.integration.OauthAnswers.refused
import io.kotest.assertions.withClue
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID

/**
 * One installation served by two running applications (#1239 §A, first failing case): what one of them issued, the other
 * redeems, refuses, revokes and settles, in either order of arrival. Both are the packaged application over HTTP and one
 * PostgreSQL primary; only the parts later lanes deliver are scripted.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthGrantsContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("oauth_grants_contract_1239") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val limiter by lazy { LiveLimiter() }
    private val pair by lazy { OauthLivePair(database, LivePairShape(PROVIDER, "grants-client", SETTINGS + limiter.settings)) }
    private val keys by lazy { OauthLiveKeys(pair, harness.migrator) }

    /** One verifier per server, kept for the whole suite, so that whatever it remembers is what a running server remembers. */
    private val verifiers by lazy { pair.both.associate { it.name to SystemOauthFacade.grantVerifier(it.issuers.system) } }
    private lateinit var installation: OauthLiveInstallation

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        pair.start()
        installation = OauthLiveInstallation(harness.migrator, pair.script, PROVIDER)
    }

    @AfterAll
    fun stop() {
        pair.close()
        limiter.close()
    }

    // ------------------------------------------------------------------ one code, two servers

    @Test
    fun `a code issued by one server is redeemed once at the other, and presenting it again closes what it issued`() {
        val person = person()
        val code = person.code()
        person.at.redeem(person.code()).statusCode shouldBe OK

        accessToken(person.at.via(pair.two.port).redeem(code))
        person.grants(ACTIVE) shouldBe 2

        refused(person.at.redeem(code)) shouldBe INVALID_GRANT
        person.grants(ACTIVE) shouldBe 1
        person.grants(REVOKED) shouldBe 1
        // The third presentation finds the same receipt and the same transition.
        refused(person.at.via(pair.two.port).redeem(code)) shouldBe INVALID_GRANT
        person.receipts() shouldBe listOf("code_replay SETTLED")
        installation.transitions(person.id) shouldBe listOf("code_child")
        person.grants(ACTIVE) shouldBe 1
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `of two simultaneous redemptions of one code the first wins, and the second closes the family`(firstAtOne: Boolean) {
        val person = person()
        val code = person.code()

        val met =
            pair.locks.queued(
                "SELECT id FROM public.oauth_codes WHERE member_id = '${person.id}' FOR UPDATE",
                servers(firstAtOne).map { peer -> PeerRequest(peer.name) { person.at.via(peer.port).redeem(code) } },
            )

        met.peers shouldBe servers(firstAtOne).map { it.name }
        val (first, second) = met.results
        first.statusCode shouldBe OK
        refused(second) shouldBe INVALID_GRANT
        person.codes("CONSUMED") shouldBe 1
        person.grants(ACTIVE) shouldBe 0
        person.grants(REVOKED) shouldBe 1
        person.receipts() shouldBe listOf("code_replay SETTLED")
    }

    // ------------------------------------------------------------------ redemption against its ends

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `of a redemption and the switch that turns its client off, the one ahead decides`(redemptionFirst: Boolean) {
        val person = person()
        val sibling = person()
        val code = person.code()
        val row = "public.oauth_system_clients WHERE id = '${person.client}'"
        val redemption = PeerRequest<Any>(pair.two.name) { person.at.via(pair.two.port).redeem(code) }
        val switch =
            PeerRequest<Any>(ADMINISTRATOR) {
                administrator().update("UPDATE ${row.replace("WHERE", "SET state = 'DISABLED', revision = revision + 1 WHERE")}")
            }
        val requests = if (redemptionFirst) listOf(redemption, switch) else listOf(switch, redemption)

        val met = pair.locks.queued("SELECT id FROM $row FOR UPDATE", requests)

        met.peers shouldBe requests.map { it.peer }
        met.seen.first().behind shouldBe null
        met.results[requests.indexOf(switch)] shouldBe 1
        val answer = met.results[requests.indexOf(redemption)] as Response
        if (redemptionFirst) accessToken(answer) else refused(answer) shouldBe INVALID_GRANT
        person.grants(ACTIVE) shouldBe if (redemptionFirst) 1 else 0
        person.codes("CONSUMED") shouldBe if (redemptionFirst) 1 else 0
        person.codes("ISSUED") shouldBe if (redemptionFirst) 0 else 1
        accessToken(sibling.at.via(pair.two.port).redeem(sibling.code()))
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a sign-out ends the grant of a redemption ahead of it, and refuses one behind it`(redemptionFirst: Boolean) {
        val person = person()
        val code = person.code()
        val (ahead, behind) = pair.both
        val requests =
            listOf<(LivePeer) -> Response>({ person.at.via(it.port).redeem(code) }, { person.browser.signOut(it.port) })
                .let { if (redemptionFirst) it else it.reversed() }
                .zip(listOf(ahead, behind)) { request, peer -> PeerRequest(peer.name) { request(peer) } }

        val met =
            pair.locks.queued("SELECT id FROM public.oauth_system_ceremonies WHERE member_id = '${person.id}' FOR UPDATE", requests)

        met.peers shouldBe listOf(ahead.name, behind.name)
        val (redemption, signOut) = if (redemptionFirst) met.results else met.results.reversed()
        signOut.statusCode shouldBe FOUND
        if (redemptionFirst) {
            accessToken(redemption)
            // The sign-out saw the grant it waited for: its receipt owes the closure, which either server completes.
            person.receipts() shouldBe listOf("sign_in_closure PENDING")
            pair.one.maintain() shouldBe OauthClosureReport(settled = 1)
            person.grants(REVOKED) shouldBe 1
            person.receipts() shouldBe listOf("sign_in_closure SETTLED")
        } else {
            refused(redemption) shouldBe INVALID_GRANT
            installation.count("oauth_grants", "subject_user_id = '${person.id}'") shouldBe 0
        }
        person.grants(ACTIVE) shouldBe 0
        person.at.authorize(person.browser.cookies).header("Location") shouldBe "/login"
    }

    // ------------------------------------------------------------------ services

    /** The one ahead has spent the assertion when it comes to the held signing key; the other waits for what it spent. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `one service assertion presented at both servers at once issues one token, to the request ahead`(firstAtOne: Boolean) {
        val service = installation.service()
        val assertion = service.assertion()
        val address = pair.address()
        val met =
            pair.locks.queued(
                "SELECT id FROM public.oauth_signing_keys WHERE state = 'SIGNING' FOR UPDATE",
                servers(firstAtOne).map { peer -> PeerRequest(peer.name) { service.token(peer.port, address, assertion) } },
            )
        met.peers shouldBe servers(firstAtOne).map { it.name }
        met.seen.map { it.behind } shouldBe listOf(null, 0)
        met.results.first().statusCode shouldBe OK
        refused(met.results.last()) shouldBe INVALID_CLIENT
        installation.grants(service) shouldBe mapOf(ACTIVE to 1)
        installation.count("oauth_assertion_ids", "client_id = '${service.id}'") shouldBe 1
    }

    @Test
    fun `a service revokes its own token at the other server, and neither a sibling token nor another service is touched`() {
        val service = installation.service()
        val stranger = installation.service()
        val address = pair.address()
        val token = accessToken(service.token(pair.one.port, address))
        accessToken(service.token(pair.one.port, address))
        accessToken(stranger.token(pair.two.port, address))

        // Another service learns nothing and ends nothing.
        ended(stranger.revoke(pair.two.port, address, token))
        installation.grants(service) shouldBe mapOf(ACTIVE to 2)
        installation.receipts(service.account) shouldBe emptyList()

        repeat(2) { ended(service.revoke(pair.two.port, address, token)) }
        installation.grants(service) shouldBe mapOf(ACTIVE to 1, REVOKED to 1)
        installation.grants(stranger) shouldBe mapOf(ACTIVE to 1)
        installation.receipts(service.account) shouldBe listOf("token_revoke SETTLED")
        installation.transitions(service.account) shouldBe listOf("service")
    }

    /** Both take the service's own registration row: the mint for its authority, the revocation to spend its assertion. */
    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a service that revokes one token while it is issued another loses only the first`(revocationFirst: Boolean) {
        val service = installation.service()
        val stranger = installation.service()
        val (one, two) = pair.both
        val ending = accessToken(service.token(one.port, pair.address()))
        val untouched = accessToken(stranger.token(one.port, pair.address()))
        val revocation = PeerRequest(one.name) { service.revoke(one.port, pair.address(), ending) }
        val mint = PeerRequest(two.name) { service.token(two.port, pair.address()) }
        val requests = if (revocationFirst) listOf(revocation, mint) else listOf(mint, revocation)

        val met =
            pair.locks.queued("SELECT id FROM public.oauth_system_clients WHERE id = '${service.id}' FOR UPDATE", requests)

        met.peers shouldBe requests.map { it.peer }
        withClue("both wait for the same row, neither for the other") { met.seen.map { it.behind } shouldBe listOf(null, null) }
        ended(met.results[requests.indexOf(revocation)])
        val issued = accessToken(met.results[requests.indexOf(mint)])
        installation.grants(service) shouldBe mapOf(ACTIVE to 1, REVOKED to 1)
        installation.receipts(service.account) shouldBe listOf("token_revoke SETTLED")
        verify(one, ending).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
        verify(one, issued).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        verify(one, untouched).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        installation.receipts(stranger.account) shouldBe emptyList()
    }

    // ------------------------------------------------------------------ a reset accepted by the host command

    @Test
    fun `a factor reset by the host command denies at once, and another server settles what it left`() {
        val person = person()
        val pending = person.code()
        accessToken(person.at.redeem(person.code()))

        val reset =
            DpAdminCli.run(
                args = arrayOf("mfa-bootstrap", "--member", person.id.toString()),
                db = database,
                extraProps = mapOf("datapipelines.db.encryption-key" to pair.key),
            )
        withClue(reset.stderr) { reset.exitCode shouldBe 0 }
        person.receipts() shouldBe listOf("factor_reset PENDING")
        // The command is gone; both servers refuse the old sign-in and its code before anything is settled.
        pair.both.forEach { refused(person.at.via(it.port).redeem(pending)) shouldBe INVALID_GRANT }
        person.at.authorize(person.browser.cookies).header("Location") shouldBe "/login"

        pair.two.maintain() shouldBe OauthClosureReport(settled = 1)
        person.grants(ACTIVE) shouldBe 0
        person.receipts() shouldBe listOf("factor_reset SETTLED")
        // Settled is settled: another turn, at the other server, finds nothing to repeat.
        pair.one.maintain() shouldBe OauthClosureReport()
        // One for the grant, and one for what each of the two codes had authorized.
        installation.transitions(person.id) shouldBe listOf("code_child", "origin_authority", "origin_authority")
    }

    // ------------------------------------------------------------------ a signing key that ends

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a retired signing key ends what it signed at both servers, whichever came first`(verificationFirst: Boolean) {
        val (one, two) = pair.both
        val service = installation.service()
        val sibling = accessToken(service.token(one.port, pair.address()))
        keys.rotate(OauthLiveKeys.kidOf(sibling))
        val token = accessToken(service.token(one.port, pair.address()))
        val kid = OauthLiveKeys.kidOf(token)
        kid shouldNotBe OauthLiveKeys.kidOf(sibling)
        val before = keys.rows()
        val retirement = keys.revocation(kid)
        keys.submit(retirement).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
        keys.status(retirement).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
        verify(one, token).shouldBeInstanceOf<SystemGrantVerdict.Active>()

        if (verificationFirst) {
            verify(two, token).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            retireWhile(kid) { verify(one, token).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
        } else {
            // The other server has never seen this token, and it is not asked about it before the key is gone.
            two.recover()
        }

        applied(retirement).replacementKid shouldNotBe kid
        keys.rows() shouldBe before + 1
        pair.both.forEach { peer ->
            withClue(peer.name) {
                verify(peer, token).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
                verify(peer, sibling).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            }
        }
    }

    // ------------------------------------------------------------------ registrations that are missing

    @Test
    fun `without an approved entry a well-formed request is denied and writes nothing, and with it the same request succeeds`() {
        val person = person(installation.unenteredBrowserClient())
        val before = totals()
        pair.both.forEach { peer ->
            val answer = person.at.via(peer.port).authorize(person.browser.cookies)
            returned(answer) shouldBe DENIED
        }
        totals() shouldBe before

        installation.enter(person.client)
        accessToken(person.at.via(pair.two.port).redeem(person.code()))
    }

    @Test
    fun `without the backend's registration a delegation is denied and writes nothing, and with it the same request succeeds`() {
        val person = person()
        accessToken(person.at.redeem(person.code()))
        val delegation = OauthLiveDelegation(installation, person, registered = false)
        val before = totals()
        pair.both.forEach { returned(delegation.authorize(it.port)) shouldBe DENIED }
        totals() shouldBe before

        delegation.register()
        accessToken(delegation.exchange(pair.two.port, delegation.subject(pair.one.port)))
    }

    // ------------------------------------------------------------------ a side that is not open

    @Test
    fun `while the side cannot be proven open nothing is issued at either server, and the same code works afterwards`() {
        val person = person()
        val code = person.code()
        val service = installation.service()
        val before = totals()
        listOf(ClientSideVerdict.Closed("test"), ClientSideVerdict.Unavailable("test")).forEach { verdict ->
            pair.script.side = verdict
            try {
                pair.both.forEach { peer ->
                    withClue("$verdict at ${peer.name}") {
                        refused(person.at.via(peer.port).redeem(code)) shouldBe UNAVAILABLE_TOKEN
                        refused(service.token(peer.port, person.address)) shouldBe UNAVAILABLE_TOKEN
                        returned(person.at.via(peer.port).authorize(person.browser.cookies)) shouldBe "temporarily_unavailable"
                    }
                }
            } finally {
                pair.script.side = ClientSideVerdict.Open
            }
        }
        totals() shouldBe before
        accessToken(person.at.via(pair.two.port).redeem(code))
        accessToken(service.token(pair.two.port, person.address))
    }

    // ------------------------------------------------------------------ the shared minute budgets

    @Test
    fun `an address spends one budget over both servers and every charged route, and a fresh address is not affected`() {
        val address = pair.address()
        val foreign = OauthLiveClient(UUID.randomUUID(), pair.one.port, address)
        limiter.empty()
        repeat(ADDRESS_LIMIT) { turn ->
            val at = foreign.via(peer(turn).port)
            val answer = if (turn % 3 == 0) at.revoke(MALFORMED) else at.authorize()
            answer.statusCode shouldBeInRange OK..UNAUTHORIZED
        }
        listOf(foreign.via(pair.two.port).authorize(), foreign.revoke(MALFORMED), foreign.redeem(UNKNOWN_CODE)).forEach(::limited)
        foreign.via(pair.one.port, pair.address()).authorize().statusCode shouldBe BAD_REQUEST
        // Neither discovery nor management pays from it.
        OauthLiveClient.from(pair.two.port, address).get("/.well-known/oauth-authorization-server").statusCode shouldBe OK
        OauthLiveClient.from(pair.two.port, address).get("/login").statusCode shouldBe OK
    }

    @Test
    fun `a client spends one budget over both servers from any address, and its sibling is not affected`() {
        val client = installation.browserClient()
        val sibling = installation.browserClient()
        limiter.empty()
        repeat(CLIENT_LIMIT) { turn ->
            refused(OauthLiveClient(client, peer(turn).port, pair.address()).redeem(UNKNOWN_CODE)) shouldBe INVALID_GRANT
        }
        pair.both.forEach { limited(OauthLiveClient(client, it.port, pair.address()).redeem(UNKNOWN_CODE)) }
        // A token that is not the client's costs it nothing, so the answer stays the one every such token gets.
        ended(OauthLiveClient(client, pair.two.port, pair.address()).revoke(MALFORMED))
        refused(OauthLiveClient(sibling, pair.two.port, pair.address()).redeem(UNKNOWN_CODE)) shouldBe INVALID_GRANT
        installation.count("oauth_revocations", "origin_client_id = '$client'") shouldBe 0
    }

    @Test
    fun `a service pays once for each token of its own it ends, and for nothing else it presents`() {
        val service = installation.service()
        val stranger = installation.service()
        val foreign = accessToken(stranger.token(pair.one.port, pair.address()))
        val own = List(CLIENT_LIMIT + 1) { turn -> mintedWithoutBudget(service, turn) }
        limiter.empty()
        repeat(PROBES) { turn ->
            listOf(stranger.assertion(), MALFORMED, foreign).forEach { probe ->
                ended(service.revoke(peer(turn).port, pair.address(), probe))
            }
        }
        installation.grants(service) shouldBe mapOf(ACTIVE to CLIENT_LIMIT + 1)

        own.dropLast(1).forEachIndexed { turn, token -> ended(service.revoke(peer(turn).port, pair.address(), token)) }
        limited(service.revoke(pair.one.port, pair.address(), own.last()))

        installation.grants(service) shouldBe mapOf(ACTIVE to 1, REVOKED to CLIENT_LIMIT)
        val receipts = List(CLIENT_LIMIT) { "token_revoke SETTLED" }
        installation.receipts(service.account) shouldBe receipts
        withClue("what is over already is told again for nothing") {
            ended(service.revoke(pair.two.port, pair.address(), own.first()))
            installation.receipts(service.account) shouldBe receipts
        }
        ended(stranger.revoke(pair.two.port, pair.address(), foreign))
        installation.grants(stranger) shouldBe mapOf(REVOKED to 1)
    }

    @Test
    fun `an address pays for every revocation it sends, whatever the token is`() {
        val service = installation.service()
        val stranger = installation.service()
        val address = pair.address()
        val token = accessToken(service.token(pair.one.port, pair.address()))
        limiter.empty()
        ended(service.revoke(pair.one.port, address, token))
        installation.grants(service) shouldBe mapOf(REVOKED to 1)
        repeat(ADDRESS_LIMIT - 1) { turn -> ended(service.revoke(peer(turn).port, address, stranger.assertion())) }
        limited(service.revoke(pair.two.port, address, stranger.assertion()))
        ended(service.revoke(pair.two.port, pair.address(), stranger.assertion()))
        accessToken(service.token(pair.two.port, address))
    }

    @Test
    fun `without the limiter's store nothing protected happens, and the same inputs work once it is back`() {
        val person = person()
        val code = person.code()
        val service = installation.service()
        val token = accessToken(service.token(pair.one.port, person.address))
        val minting = service.assertion()
        val ending = service.assertion(OauthLiveClient.REVOKE)
        val before = totals()

        limiter.cut {
            pair.both.forEach { peer ->
                val at = person.at.via(peer.port)
                mapOf(
                    "authorize" to at.authorize(person.browser.cookies),
                    "redeem" to at.redeem(code),
                    "token" to service.token(peer.port, person.address, minting),
                    "revoke" to service.revoke(peer.port, person.address, token, ending),
                ).forEach { (route, answer) ->
                    withClue("$route at ${peer.name}") {
                        refused(answer) shouldBe UNAVAILABLE_TOKEN
                        answer.cookies() shouldBe emptyMap()
                    }
                }
            }
        }
        totals() shouldBe before

        limiter.awaitBack { OauthLiveClient(UUID.randomUUID(), pair.one.port, pair.address()).authorize() }
        person.code()
        accessToken(person.at.via(pair.two.port).redeem(code))
        accessToken(service.token(pair.two.port, person.address, minting))
        ended(service.revoke(pair.two.port, person.address, token, ending))
        installation.grants(service) shouldBe mapOf(ACTIVE to 1, REVOKED to 1)
    }

    // ------------------------------------------------------------------ helpers

    private fun person(client: UUID = installation.browserClient()) = LivePerson(pair, installation, client)

    private fun servers(firstAtOne: Boolean): List<LivePeer> = if (firstAtOne) pair.both else pair.both.reversed()

    private fun peer(turn: Int): LivePeer = pair.both[turn % 2]

    private fun administrator() =
        JdbcTemplate(DriverManagerDataSource(database.named(ADMINISTRATOR).jdbcUrl, MetadataLogins.MIGRATOR, database.password))

    /** A token whose cost to its service is forgotten again before that could end its allowance. */
    private fun mintedWithoutBudget(
        service: OauthLiveService,
        turn: Int,
    ): String {
        if (turn % CLIENT_LIMIT == 0) limiter.empty()
        return accessToken(service.token(peer(turn).port, pair.address()))
    }

    /** What a protected route of [at] would learn from [token], asked with the one verifier that server keeps. */
    private fun verify(
        at: LivePeer,
        token: String,
    ): SystemGrantVerdict =
        verifiers.getValue(at.name).verify(
            token,
            OauthLiveClient.RESOURCE,
            SystemUseTarget(installation.workspace, "dashboard-1", 1, WriteChannel.REST, "dashboard.op"),
            OauthLiveInstallation.READ,
        )

    /** Runs [meanwhile] while the second server's turn is in the middle of retiring [kid], then lets that turn finish. */
    private fun retireWhile(
        kid: String,
        meanwhile: () -> Unit,
    ) = pair.locks.line { line ->
        line.hold("SELECT id FROM public.oauth_signing_keys WHERE kid = '$kid' FOR UPDATE")
        val turn = line.enter(PeerRequest(pair.two.name) { pair.two.recover() })
        meanwhile()
        turn.isDone shouldBe false
        line.release()
        turn.join()
        line.seen.map { it.peer to it.behind } shouldBe listOf(pair.two.name to null)
    }

    private fun applied(command: IssuerKeyCommand): IssuerKeyOutcome.Applied =
        keys.status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()

    private fun totals(): Map<String, Int> =
        listOf(
            "oauth_attempts",
            "oauth_codes",
            "oauth_families",
            "oauth_grants",
            "oauth_assertion_ids",
            "oauth_revocations",
            "write_transitions",
        ).associateWith { installation.count(it) }

    /** The error a request was sent back with; a code never comes with one. */
    private fun returned(answer: Response): String? {
        answer.statusCode shouldBe FOUND
        val parameters = OauthLiveClient.returned(answer.header("Location"))
        parameters shouldNotContainKey "code"
        return parameters["error"]
    }

    /** The one answer of a revocation, whether or not there was something to end. */
    private fun ended(answer: Response) {
        answer.statusCode shouldBe OK
        answer.body.asString() shouldBe "{}"
    }

    private companion object {
        const val PROVIDER = "grants"
        const val ACTIVE = "ACTIVE"
        const val REVOKED = "REVOKED"
        const val DENIED = "access_denied"
        const val ADMINISTRATOR = "administrator"
        const val MALFORMED = "x.y.z"
        val UNKNOWN_CODE = "A".repeat(43)
        const val PROBES = 5
        const val ADDRESS_LIMIT = 9
        const val CLIENT_LIMIT = 12

        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to ADDRESS_LIMIT.toString(),
                "datapipelines.auth.oauth.token-per-client" to CLIENT_LIMIT.toString(),
                "datapipelines.auth.rate-limit.login-per-minute" to "1000",
                "datapipelines.auth.trusted-proxies" to "127.0.0.1/32,::1/128",
            )
    }
}
