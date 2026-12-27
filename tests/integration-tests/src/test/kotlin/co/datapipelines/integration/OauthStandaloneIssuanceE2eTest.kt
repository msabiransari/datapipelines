package co.datapipelines.integration

import co.datapipelines.application.configurationstore.ConfigurationConnections
import co.datapipelines.application.oauth.BusinessOauthActivation
import co.datapipelines.application.oauth.BusinessOauthIssuer
import co.datapipelines.auth.oauth.BusinessSignInBackend
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.web.BusinessEndpoints
import co.datapipelines.auth.oauth.web.BusinessOauthHttpConfiguration
import co.datapipelines.auth.oauth.web.BusinessProtocolFilter
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.OK
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refused
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeIn
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.restassured.response.Response
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.function.Supplier
import javax.sql.DataSource

/**
 * The System issuer on an installation without Business (#1239 §A.4): its database never had the Business schema, and two
 * servers issue, end and settle System grants over it without once naming that schema.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthStandaloneIssuanceE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("oauth_standalone_1239") }
    private val statements = RecordedStatements()
    private val pair by lazy {
        val shape =
            LivePairShape(PROVIDER, "standalone-client", SETTINGS) { _, context ->
                context.registerBean(RecordingPools::class.java, Supplier { RecordingPools(statements) })
            }
        OauthLivePair(database, shape)
    }
    private val owner by lazy { JdbcTemplate(DriverManagerDataSource(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password)) }
    private val closures by lazy {
        OauthLiveClosures(pair, owner, OauthSide.SYSTEM) { at, bearer -> OauthLiveWrites.system(at, bearer, installation.workspace) }
    }
    private lateinit var installation: OauthLiveInstallation

    @BeforeAll
    fun start() {
        DpAdminCli.migrateWithSplitLogins(database)
        businessSchema() shouldBe null
        pair.start()
        installation = OauthLiveInstallation(owner, pair.script, PROVIDER)
    }

    @AfterAll
    fun stop() {
        pair.close()
    }

    @Test
    fun `both servers issue to a person and to a service, and neither ever names the Business schema`() {
        val person = LivePerson(pair, installation)
        val service = installation.service()
        listOf(
            accessToken(person.at.via(pair.two.port).redeem(person.code())),
            accessToken(service.token(pair.one.port, pair.address())),
        ).forEach { token -> pair.both.forEach { verify(it, token).shouldBeInstanceOf<SystemGrantVerdict.Active>() } }
        pair.both.forEach { it.maintain() }

        pair.both.forEach { peer ->
            withClue(peer.name) {
                BUSINESS_BEANS.forEach { peer.context.getBeanNamesForType(it).toList() shouldBe emptyList() }
                businessOauthBeans(peer) shouldBe emptyList()
                probe(peer)
            }
        }
        withClue("the recorder sees what these pools send") { statements.matching(PROBE).size shouldBe 2 * pair.both.size }
        statements.matching("oauth_grants").shouldNotBeEmpty()
        statements.matching("business_auth") shouldBe emptyList()
        businessSchema() shouldBe null
    }

    @Test
    fun `every Business route answers as where it was never installed`() {
        BUSINESS_ROUTES.forEach { (method, path) ->
            pair.both.forEach { peer ->
                val answer =
                    OauthLiveClient
                        .from(peer.port, null)
                        .redirects()
                        .follow(false)
                        .request(method, path)
                withClue("$method $path at ${peer.name}") {
                    answer.statusCode shouldBeIn ABSENT
                    answer.header("Access-Control-Allow-Origin") shouldBe null
                    answer.cookies().filterValues(String::isNotEmpty).keys - E2eSession.CSRF_COOKIE shouldBe emptySet()
                }
            }
        }
    }

    // ------------------------------------------------------------------ one closure per cause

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

    /** Runs [proof] on a fresh cause beside a sibling grant, another client's token and the signing keys, all untouched. */
    private fun leavingOthersAlone(
        trigger: String,
        proof: (LiveCause) -> Unit,
    ) {
        val stranger = installation.service()
        val foreign = accessToken(stranger.token(pair.one.port, pair.address()))
        val (cause, sibling) = if (trigger == REVOKE) revocation() else replay()
        val keys = owner.queryForList(KEYS)

        closures.recordsOnlyItsOwn(sibling, stranger.id) { proof(cause) }

        pair.both.forEach { peer ->
            verify(peer, cause.bearer).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
            listOf(sibling, foreign).forEach { verify(peer, it).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
        }
        owner.queryForList(KEYS) shouldBe keys
    }

    /** A service that ends one of its two tokens, each time with a fresh assertion. */
    private fun revocation(): Pair<LiveCause, String> {
        val service = installation.service()
        val token = accessToken(service.token(pair.one.port, pair.address()))
        val sibling = accessToken(service.token(pair.one.port, pair.address()))
        val cause =
            LiveCause(REVOKE, "service", token, LiveHolder(service.id, service.account), ::ended) { peer ->
                service.revoke(peer.port, pair.address(), token)
            }
        return cause to sibling
    }

    /** A person's application that presents a code it has redeemed already. */
    private fun replay(): Pair<LiveCause, String> {
        val person = LivePerson(pair, installation)
        val sibling = accessToken(person.at.redeem(person.code()))
        val code = person.code()
        val token = accessToken(person.at.redeem(code))
        val holder = LiveHolder(person.client, person.id)
        return LiveCause(REPLAY, "code_child", token, holder, { refused(it) shouldBe INVALID_GRANT }) { peer ->
            person.at.via(peer.port, pair.address()).redeem(code)
        } to sibling
    }

    private fun verify(
        at: LivePeer,
        token: String,
    ): SystemGrantVerdict = OauthLiveWrites.verify(at, token, installation.workspace)

    /** One harmless statement through each pool the server itself uses. */
    private fun probe(peer: LivePeer) =
        listOf(peer.context.getBean(DataSource::class.java), peer.context.getBean(ConfigurationConnections::class.java).dataSource)
            .forEach { JdbcTemplate(it).execute("SELECT 1 AS $PROBE") }

    /** Any other part of the Business issuer, by the packages it lives in. */
    private fun businessOauthBeans(peer: LivePeer): List<String> =
        peer.context.beanDefinitionNames
            .mapNotNull { peer.context.getType(it) }
            .filter { it.packageName.startsWith("co.datapipelines.") && ".oauth" in it.packageName && it.simpleName.startsWith("Business") }
            .map { it.name }

    private fun businessSchema(): String? = owner.queryForObject("SELECT to_regnamespace('business_auth')::text", String::class.java)

    private companion object {
        const val PROVIDER = "standalone"
        const val REVOKE = "token_revoke"
        const val REPLAY = "code_replay"
        const val PROBE = "recorded_probe_1239"
        const val KEYS = "SELECT kid, state, revision FROM public.oauth_signing_keys ORDER BY kid"
        val BUSINESS_BEANS =
            listOf(
                BusinessOauthIssuer::class.java,
                BusinessOauthActivation::class.java,
                BusinessSignInBackend::class.java,
                BusinessProtocolFilter::class.java,
                BusinessEndpoints::class.java,
                BusinessOauthHttpConfiguration::class.java,
            )

        /** How management answers a path nobody registered, as the issuer-off control of the public contract suite has it. */
        val ABSENT = listOf(302, 401, 403, 404)
        val BUSINESS_ROUTES =
            listOf(
                "GET" to OauthPaths.BUSINESS_PROVIDERS,
                "GET" to "${OauthPaths.BUSINESS_CALLBACK}/$PROVIDER",
                "POST" to OauthPaths.BUSINESS_OPEN,
                "OPTIONS" to OauthPaths.BUSINESS_OPEN,
                "GET" to OauthPaths.BUSINESS_RESOURCE_METADATA,
                "GET" to OauthPaths.BUSINESS_KEYS,
            )
        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
                "datapipelines.auth.rate-limit.login-per-minute" to "1000",
            )

        fun ended(answer: Response) {
            answer.statusCode shouldBe OK
            answer.body.asString() shouldBe "{}"
        }
    }
}
