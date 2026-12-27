package co.datapipelines.integration

import co.datapipelines.integration.OauthAnswers.FOUND
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE
import co.datapipelines.integration.OauthAnswers.UNAVAILABLE_TOKEN
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refused
import co.datapipelines.integration.OauthAnswers.refusedByApplication
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.restassured.response.Response
import org.springframework.jdbc.core.JdbcTemplate

/**
 * One request an installation with an activated issuer would serve (#1239 §A.4): real inputs, made by such a server over the
 * same database. A stock server answers it with [refused] and changes nothing; the activated one then gives [active].
 */
class InactiveRequest internal constructor(
    val name: String,
    val refused: (Response) -> Unit,
    val active: (Response) -> Unit,
    /**
     * Where the stock server notes that the client has proved itself, when it does so before it knows that it can do no more.
     * Such a request is sent with a fresh assertion each time; every other one is sent again exactly as it was.
     */
    val spent: String? = null,
    internal val send: (LivePeer) -> Response,
) {
    override fun toString() = name
}

/** Every row the issuer of either side stores, as a digest for each, so that a comparison shows no content. */
internal class OauthStores(
    private val owner: JdbcTemplate,
) {
    fun read(): Map<String, List<String>> =
        TABLES.associateWith { table ->
            owner.query("SELECT md5(t::text) FROM $table t ORDER BY 1", { row, _ -> row.getString(1) })
        }

    /** [block] leaves every store as it was, except for one new row in [spent] when a case names it. */
    fun <T> unchanged(
        spent: String? = null,
        block: () -> T,
    ): T {
        val before = read()
        val result = block()
        val after = read()
        TABLES.filter { it != spent }.forEach { withClue(it) { after[it] shouldBe before[it] } }
        if (spent != null) {
            val kept = before.getValue(spent)
            withClue(spent) {
                after.getValue(spent) shouldContainAll kept
                after.getValue(spent).size shouldBe kept.size + 1
            }
        }
        return result
    }

    private companion object {
        val EACH_SIDE =
            listOf(
                "oauth_attempts",
                "oauth_codes",
                "oauth_grants",
                "oauth_families",
                "oauth_assertion_ids",
                "oauth_signing_keys",
                "oauth_revocations",
                "oauth_revocation_targets",
                "oauth_issuer_key_commands",
            )
        val TABLES =
            listOf("public", "business_auth").flatMap { side -> EACH_SIDE.map { "$side.$it" } } +
                listOf("opening_grants", "sessions", "session_bearers", "page_proofs", "oauth_sign_in_proofs").map { "business_auth.$it" } +
                listOf("write_fences", "write_transitions", "write_transition_fences", "write_transition_decisions").map { "public.$it" }
    }
}

/** What the answers of a stock and of an activated server look like. */
internal object InactiveAnswers {
    private val CREDENTIALS = listOf("dpa_", "eyJ", "access_token", "subject_token", "session_bearer", "page_proof")

    fun nothingOfValue(answer: Response) {
        answer.cookies().filterValues(String::isNotEmpty) shouldBe emptyMap()
        val told = answer.body.asString() + answer.header("Location").orEmpty()
        CREDENTIALS.forEach { told shouldNotContain it }
    }

    /** Sent back to [redirect], which was verified, with nothing but the reason. */
    fun returnedUnavailable(
        answer: Response,
        redirect: String,
        state: String,
    ) {
        val parameters = returned(answer, redirect)
        parameters["error"] shouldBe "temporarily_unavailable"
        parameters["state"] shouldBe state
        parameters shouldNotContainKey "code"
    }

    fun returnedCode(
        answer: Response,
        redirect: String,
    ) {
        returned(answer, redirect) shouldContainKey "code"
    }

    fun tokenUnavailable(answer: Response) {
        refused(answer) shouldBe UNAVAILABLE_TOKEN
    }

    fun openUnavailable(answer: Response) {
        refusedByApplication(answer) shouldBe (UNAVAILABLE to "application.unavailable")
    }

    fun issued(answer: Response) {
        accessToken(answer)
    }

    fun ok(answer: Response) {
        answer.statusCode shouldBe OK
    }

    fun replayed(answer: Response) {
        refused(answer) shouldBe INVALID_GRANT
    }

    private fun returned(
        answer: Response,
        redirect: String,
    ): Map<String, String> {
        answer.statusCode shouldBe FOUND
        return OauthLiveClient.returned(answer.header("Location").shouldNotBeNull(), redirect)
    }
}

/** One request for each System row of the table, for one person, one service and one delegation backend of their own. */
internal class InactiveSystemRequests(
    private val pair: OauthLivePair,
    private val installation: OauthLiveInstallation,
) {
    private val person = LivePerson(pair, installation)
    private val service = installation.service()

    fun all(): List<InactiveRequest> = authorizations() + redemptions() + services() + delegations() + endings()

    private fun authorizations(): List<InactiveRequest> {
        val redirect = OauthLiveInstallation.NATIVE_REDIRECT
        val native = installation.nativeClient().also { installation.admission(it, person.id) }
        val installed = OauthLiveClient(native, pair.one.port, person.address, origin = null, redirect = redirect)
        return listOf(
            authorization("a browser application asks for a code", OauthLiveClient.REDIRECT) { at ->
                person.at.via(at.port).authorize(person.browser.cookies)
            },
            authorization("an installed application asks for a code", redirect) { at ->
                installed.via(at.port).authorize(person.browser.cookies)
            },
        )
    }

    private fun authorization(
        name: String,
        redirect: String,
        send: (LivePeer) -> Response,
    ) = InactiveRequest(
        name,
        { InactiveAnswers.returnedUnavailable(it, redirect, OauthLiveClient.STATE) },
        { InactiveAnswers.returnedCode(it, redirect) },
        send = send,
    )

    private fun redemptions(): List<InactiveRequest> {
        val code = person.code()
        return listOf(
            InactiveRequest("a code nobody redeemed yet", InactiveAnswers::tokenUnavailable, InactiveAnswers::issued) { at ->
                person.at.via(at.port).redeem(code)
            },
        )
    }

    private fun services(): List<InactiveRequest> {
        val assertion = service.assertion()
        return listOf(
            InactiveRequest("a service asks for a token", InactiveAnswers::tokenUnavailable, InactiveAnswers::issued) { at ->
                service.token(at.port, person.address, assertion)
            },
        )
    }

    private fun delegations(): List<InactiveRequest> {
        accessToken(person.at.redeem(person.code()))
        val first = OauthLiveDelegation(installation, person)
        val second = OauthLiveDelegation(installation, person)
        val pickup = first.code(pair.one.port)
        val subject = second.subject(pair.one.port)
        val assertion = second.backend.assertion()
        return listOf(
            authorization("a confirmed delegation is picked up", OauthLiveClient.REDIRECT) { at -> first.authorize(at.port) },
            InactiveRequest("a pickup code is redeemed", InactiveAnswers::tokenUnavailable, {
                InactiveAnswers.ok(it)
                it.jsonPath().getString("subject_token").shouldNotBeNull()
            }) { at -> first.redeem(at.port, pickup) },
            InactiveRequest("a backend exchanges a subject token", InactiveAnswers::tokenUnavailable, InactiveAnswers::issued) { at ->
                second.exchange(at.port, subject, assertion)
            },
        )
    }

    private fun endings(): List<InactiveRequest> {
        val spent = person.code()
        val replayed = accessToken(person.at.redeem(spent))
        val revoked = accessToken(service.token(pair.one.port, person.address))
        return listOf(
            InactiveRequest("a redeemed code is presented again", InactiveAnswers::tokenUnavailable, {
                InactiveAnswers.replayed(it)
                ended(replayed)
            }) { at -> person.at.via(at.port).redeem(spent) },
            InactiveRequest("a service revokes its own token", InactiveAnswers::tokenUnavailable, {
                InactiveAnswers.ok(it)
                ended(revoked)
            }, spent = "public.oauth_assertion_ids") { at -> service.revoke(at.port, person.address, revoked) },
        )
    }

    private fun ended(token: String) {
        installation.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'REVOKED'") shouldBe 1
    }
}

/** One request for each Business row of the table. */
internal class InactiveBusinessRequests(
    private val pair: OauthLivePair,
    private val business: BusinessLiveInstallation,
    private val signIns: BusinessLiveSignIns,
) {
    private val app = business.application()
    private val installed = business.nativeApplication()
    private val service = business.service().at
    private val address = pair.address()

    fun all(): List<InactiveRequest> = signIn() + redemptions() + openings() + services() + endings()

    private fun signIn(): List<InactiveRequest> {
        val person = business.member(app)
        val sent = signIns.send(app, pair.one)
        val unavailable = { answer: Response -> InactiveAnswers.returnedUnavailable(answer, app.redirect, BusinessLiveClient.STATE) }
        return listOf(
            InactiveRequest("a Business application asks for a code", unavailable, {
                it.statusCode shouldBe FOUND
                it.header("Location") shouldStartWith pair.idp.issuer(signIns.provider)
            }) { at -> app.authorize(at.port) },
            InactiveRequest("a page lists its providers", ::listed, ::listed) { at -> app.providers(at.port) },
            InactiveRequest("the provider sends the browser back", unavailable, {
                InactiveAnswers.returnedCode(it, app.redirect)
            }) { at -> signIns.comeBack(sent, person.subject, at) },
        )
    }

    /** The preserved read: public configuration, the same whether or not anything can be issued. */
    private fun listed(answer: Response) {
        InactiveAnswers.ok(answer)
        answer.jsonPath().getList<String>("providers.label") shouldBe listOf("Live sign-in")
    }

    private fun redemptions(): List<InactiveRequest> {
        val code = signIns.code(app, business.member(app))
        val native = signIns.code(installed, business.member(installed))
        return listOf(
            InactiveRequest("a page redeems its code", InactiveAnswers::tokenUnavailable, {
                accessToken(it) shouldStartWith "dpa_open_"
            }) { at -> app.redeem(at.port, code) },
            InactiveRequest("an installed application redeems its code", InactiveAnswers::tokenUnavailable, InactiveAnswers::issued) { at ->
                installed.redeem(at.port, native)
            },
        )
    }

    private fun openings(): List<InactiveRequest> {
        val first = signIns.opening(app, business.member(app))
        val person = business.member(app)
        val earlier = app.open(pair.one.port, signIns.opening(app, person))
        val second = signIns.opening(app, person)
        return listOf(
            InactiveRequest("a page opens a session", InactiveAnswers::openUnavailable, InactiveAnswers::ok) { at ->
                app.open(at.port, first)
            },
            InactiveRequest("a page opens a session in place of its earlier one", InactiveAnswers::openUnavailable, {
                InactiveAnswers.ok(it)
                business.sessions(person).last() shouldBe "ACTIVE"
                business.sessions(person).count { state -> state == "ACTIVE" } shouldBe 1
            }) { at -> app.open(at.port, second, BusinessLiveSignIns.held(app, earlier)) },
        )
    }

    private fun services(): List<InactiveRequest> {
        val opened = app.open(pair.one.port, signIns.opening(app, business.member(app)))
        val delegation = BusinessLiveDelegation(business, pair.script, pair.one, signIns.session(pair.one, app, opened))
        val subject = delegation.subject()
        val own = service.assertion()
        val backend = delegation.backend.assertion()
        return listOf(
            InactiveRequest("a Business service asks for a token", InactiveAnswers::tokenUnavailable, InactiveAnswers::issued) { at ->
                service.token(at.port, address, own)
            },
            InactiveRequest(
                "a Business backend exchanges a subject token",
                InactiveAnswers::tokenUnavailable,
                InactiveAnswers::issued,
            ) { at ->
                delegation.backend.exchange(at.port, address, subject, backend)
            },
        )
    }

    private fun endings(): List<InactiveRequest> {
        val spent = signIns.code(installed, business.member(installed))
        val replayed = accessToken(installed.redeem(pair.one.port, spent))
        val revoked = accessToken(service.token(pair.one.port, address))
        return listOf(
            InactiveRequest("a redeemed Business code is presented again", InactiveAnswers::tokenUnavailable, {
                InactiveAnswers.replayed(it)
                ended(replayed)
            }) { at -> installed.redeem(at.port, spent) },
            InactiveRequest("a Business service revokes its own token", InactiveAnswers::tokenUnavailable, {
                InactiveAnswers.ok(it)
                ended(revoked)
            }, spent = "business_auth.oauth_assertion_ids") { at -> service.revoke(at.port, address, revoked) },
        )
    }

    private fun ended(token: String) {
        business.count("oauth_grants", "id = '${OauthLiveClient.claims(token)["jti"]}' AND state = 'REVOKED'") shouldBe 1
    }
}
