package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refused
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource

/**
 * A Business grant ends once per cause (#1239 §A.4), over HTTP and two running servers: a service revokes its own token, and an
 * installed application presents a code it has redeemed. The System half of the same proof is in [OauthStandaloneIssuanceE2eTest].
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessGrantClosuresE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_closures_1239") }
    private val pair by lazy {
        OauthLivePair(database, LivePairShape(PROVIDER, PROVIDER_CLIENT, SETTINGS, BusinessLivePolicies().policies))
    }
    private val signIns by lazy { BusinessLiveSignIns(pair, PROVIDER, PROVIDER_CLIENT) }
    private val closures by lazy {
        OauthLiveClosures(pair, business.owner, OauthSide.BUSINESS) { at, bearer -> OauthLiveWrites.business(at, bearer) }
    }
    private lateinit var business: BusinessLiveInstallation
    private lateinit var system: OauthLiveInstallation

    @BeforeAll
    fun start() {
        val harness = BusinessMetadataContractHarness(database)
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        pair.start()
        business =
            BusinessLiveInstallation(database, pair.one.context.getBean(WriteAdmissionDigests::class.java), pair.key, PROVIDER)
        system = OauthLiveInstallation(business.owner, pair.script, PROVIDER)
    }

    @AfterAll
    fun stop() {
        if (::business.isInitialized) business.close()
        pair.close()
    }

    @ParameterizedTest
    @ValueSource(strings = [REVOKE, REPLAY])
    fun `a write in flight holds the end of its grant, and every repetition finds the same end`(trigger: String) {
        leavingOthersAlone(trigger, closures::waitsForTheWrite)
    }

    @ParameterizedTest
    @ValueSource(strings = [REVOKE, REPLAY])
    fun `a grant that ended first admits no write, and nothing waits`(trigger: String) {
        leavingOthersAlone(trigger, closures::refusesALateWrite)
    }

    @ParameterizedTest
    @CsvSource("$REVOKE,true", "$REVOKE,false", "$REPLAY,true", "$REPLAY,false")
    fun `an end whose server is gone is finished by the others, whichever is asked first`(
        trigger: String,
        firstAtOne: Boolean,
    ) {
        val order = if (firstAtOne) pair.both else pair.both.reversed()
        leavingOthersAlone(trigger) { closures.survivesItsOrigin(it, order) }
    }

    /** Runs [proof] on a fresh cause beside a sibling grant, another client's token, a System token and every signing key. */
    private fun leavingOthersAlone(
        trigger: String,
        proof: (LiveCause) -> Unit,
    ) {
        val stranger = business.service().at
        val foreign = accessToken(stranger.token(pair.one.port, pair.address()))
        val otherSide = accessToken(system.service().token(pair.one.port, pair.address()))
        val (cause, sibling) = if (trigger == REVOKE) revocation() else replay()
        val keys = KEYS.map { business.owner.queryForList(it) }

        closures.recordsOnlyItsOwn(sibling, stranger.id) { proof(cause) }

        pair.both.forEach { peer ->
            verify(peer, cause.bearer).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
            listOf(sibling, foreign).forEach { verify(peer, it).shouldBeInstanceOf<BusinessGrantVerdict.Active>() }
            OauthLiveWrites.verify(peer, otherSide, system.workspace).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        }
        KEYS.map { business.owner.queryForList(it) } shouldBe keys
    }

    /** A service that ends one of its two tokens, each time with a fresh assertion. */
    private fun revocation(): Pair<LiveCause, String> {
        val registered = business.service()
        val service = registered.at
        val token = accessToken(service.token(pair.one.port, pair.address()))
        val sibling = accessToken(service.token(pair.one.port, pair.address()))
        val cause =
            LiveCause(REVOKE, "service", token, LiveHolder(service.id, registered.principalId), ::ended) { peer ->
                service.revoke(peer.port, pair.address(), token)
            }
        return cause to sibling
    }

    /** A person's installed application that presents a code it has redeemed already. */
    private fun replay(): Pair<LiveCause, String> {
        val app = business.nativeApplication()
        val person = business.member(app)
        val sibling = accessToken(app.redeem(pair.one.port, signIns.code(app, person)))
        val code = signIns.code(app, person)
        val token = accessToken(app.redeem(pair.one.port, code))
        val cause =
            LiveCause(REPLAY, "code_child", token, LiveHolder(app.id, person.principalId), { refused(it) shouldBe INVALID_GRANT }) { peer ->
                app.redeem(peer.port, code, pair.address())
            }
        return cause to sibling
    }

    private fun ended(answer: Response) {
        answer.statusCode shouldBe OK
        answer.body.asString() shouldBe "{}"
    }

    private fun verify(
        at: LivePeer,
        token: String,
    ): BusinessGrantVerdict =
        BusinessLiveSignIns.issuer(at).grantVerifier.verify(token, BusinessLiveClient.RESOURCE, BusinessBearerMode.ORDINARY)

    private companion object {
        const val PROVIDER = "closures"
        const val PROVIDER_CLIENT = "business-closures-client"
        const val REVOKE = "token_revoke"
        const val REPLAY = "code_replay"
        val KEYS = listOf("public", "business_auth").map { "SELECT kid, state, revision FROM $it.oauth_signing_keys ORDER BY kid" }
        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
            )
    }
}
