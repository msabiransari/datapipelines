package co.datapipelines.integration

import co.datapipelines.application.oauth.BusinessHumanPolicies
import co.datapipelines.application.transition.OauthClosureReport
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import io.kotest.matchers.ints.shouldBeInRange
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.support.GenericApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One running server; its connections carry [name], so an observer can tell whose request is waiting. */
internal class LivePeer(
    val name: String,
    val port: Int,
    val context: ConfigurableApplicationContext,
) {
    val runtime: OauthLiveRuntime get() = context.getBean(OauthLiveRuntime::class.java)
    val issuers by lazy { LiveIssuerSpecs(context) }

    /** One turn of this server's closure worker over the receipts of [side]. Nothing schedules one in these servers. */
    fun maintain(side: OauthSide = OauthSide.SYSTEM): OauthClosureReport {
        val receipts = OauthRevocationRepository(context.getBean(NamedParameterJdbcTemplate::class.java), side)
        return runtime.recovery.oauthMaintenance(listOf(receipts)).runOnce()
    }

    /** One turn of this server's recovery: issuer-key commands first, then the writes a closure waits for. */
    fun recover() = runtime.recovery.runtime.tick()
}

/** What a pair of servers has in common besides its database. */
internal class LivePairShape(
    val provider: String,
    val providerClient: String,
    val settings: Map<String, String>,
    /** Business is on when the policies of its people are given. */
    val people: BusinessHumanPolicies? = null,
    /** The public origin both servers share, so that each issues and accepts the other's tokens. */
    val baseUrl: String = OauthLiveApp.BASE_URL,
    /** The settings of one server only, by its name, over [settings]: a mode an installation's servers may differ in. */
    val serverSettings: Map<String, Map<String, String>> = emptyMap(),
    /** What a suite adds to one server, by its name. Kept last: suites pass it as a trailing lambda. */
    val beans: (String, GenericApplicationContext) -> Unit = { _, _ -> },
)

/**
 * One installation served by two running applications (#1239): the packaged application over HTTP and one PostgreSQL primary,
 * each with pools and caches of its own. Only the parts later lanes deliver are scripted, in [script].
 */
internal class OauthLivePair(
    val database: SharedE2e.SharedPostgresRef,
    private val shape: LivePairShape,
    val key: String = RegistryContractReplica.newKeyBase64(),
) : AutoCloseable {
    val script = OauthLiveScript()
    val idp = OidcSignInStubIdp()
    val locks = OauthLockWatch(database)
    private val addresses = AtomicInteger()
    private val running = mutableListOf<LivePeer>()
    val one: LivePeer get() = running[0]
    val two: LivePeer get() = running[1]
    val both: List<LivePeer> get() = listOf(one, two)

    /** Starts both servers; [close] stops whichever of them started. */
    fun start() = repeat(2) { boot(NAMES[it]) }

    /** One more server of the installation, for a case that ends it. */
    fun boot(name: String): LivePeer {
        val app =
            LiveRegistryApp(
                database.named(name),
                key,
                listOf(LiveRegistryApp.Provider(shape.provider, idp.issuer(shape.provider), shape.providerClient)),
                shape =
                    OauthLiveApp.shape(script, shape.settings + shape.serverSettings[name].orEmpty(), shape.people, shape.baseUrl) {
                        shape.beans(name, it)
                    },
            )
        return LivePeer(name, app.port, app.started()).also { running += it }
    }

    /** A caller nobody else in the suite is, as the trusted proxy in front of the servers names it. */
    fun address(): String = addresses.incrementAndGet().let { "198.51.${BASE_OCTET + it / OCTET}.${it % OCTET}" }

    override fun close() {
        running.asReversed().forEach { it.context.close() }
        idp.close()
    }

    private companion object {
        val NAMES = listOf("server-one", "server-two")
        const val BASE_OCTET = 100
        const val OCTET = 250
    }
}

/** What the suites read from an answer of the protocol routes. */
internal object OauthAnswers {
    const val OK = 200
    const val FOUND = 302
    const val BAD_REQUEST = 400
    const val UNAUTHORIZED = 401
    const val FORBIDDEN = 403
    const val CONFLICT = 409
    const val TOO_MANY = 429
    const val UNAVAILABLE = 503
    private const val WINDOW_SECONDS = 60
    private const val ROOM_SECONDS = 20

    val UNAVAILABLE_TOKEN = UNAVAILABLE to "temporarily_unavailable"
    val INVALID_GRANT = BAD_REQUEST to "invalid_grant"
    val INVALID_CLIENT = UNAUTHORIZED to "invalid_client"

    /** The status and error of a refusal by a protocol route. */
    fun refused(answer: Response): Pair<Int, String?> = answer.statusCode to answer.jsonPath().getString("error")

    /** The status and error code of a refusal in the application's own error shape. */
    fun refusedByApplication(answer: Response): Pair<Int, String?> = answer.statusCode to answer.jsonPath().getString("error.code")

    fun limited(answer: Response) {
        answer.statusCode shouldBe TOO_MANY
        answer.header("Retry-After").shouldNotBeNull().toInt() shouldBeInRange 1..WINDOW_SECONDS
    }

    fun accessToken(answer: Response): String {
        answer.statusCode shouldBe OK
        return answer.jsonPath().getString("access_token").shouldNotBeNull()
    }

    /** The budgets count by calendar minute: a run that would cross into the next one starts there instead. */
    fun withinOneWindow() {
        val left = WINDOW_SECONDS - Instant.now().epochSecond % WINDOW_SECONDS
        if (left < ROOM_SECONDS) Thread.sleep(TimeUnit.SECONDS.toMillis(left) + 1)
    }

    /** The next calendar minute, in which every budget is whole again. */
    fun nextWindow() = Thread.sleep(TimeUnit.SECONDS.toMillis(WINDOW_SECONDS - Instant.now().epochSecond % WINDOW_SECONDS) + 1)
}

/** One person signed in to management at the first server, admitted to [client], reaching the servers from [address]. */
internal class LivePerson(
    private val pair: OauthLivePair,
    private val installation: OauthLiveInstallation,
    val client: UUID = installation.browserClient(),
    val address: String = pair.address(),
) {
    val email = "grants-${UUID.randomUUID().toString().take(EMAIL_CHARS)}@example.test"
    val id = installation.person(email, PASSWORD)
    val browser = OauthLiveBrowser(pair.one.port, pair.database)
    val at = OauthLiveClient(client, pair.one.port, address)

    init {
        installation.admit(id, listOf(client))
        browser.finish(email, browser.login(email, PASSWORD)).location shouldBe "/dashboard"
    }

    /** A code this person's application was sent back with. */
    fun code(): String {
        val answer = at.authorize(browser.cookies)
        answer.statusCode shouldBe OauthAnswers.FOUND
        return OauthLiveClient.returned(answer.header("Location"))["code"].shouldNotBeNull()
    }

    fun grants(state: String): Int = installation.count("oauth_grants", "subject_user_id = '$id' AND state = '$state'")

    fun codes(state: String): Int = installation.count("oauth_codes", "member_id = '$id' AND state = '$state'")

    /** The closure receipts naming this person, as trigger and state. */
    fun receipts(): List<String> = installation.receipts(id)

    private companion object {
        const val PASSWORD = "Grants-Test-Passphrase-1"
        const val EMAIL_CHARS = 12
    }
}
