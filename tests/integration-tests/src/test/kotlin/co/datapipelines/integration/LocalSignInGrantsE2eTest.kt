package co.datapipelines.integration

import co.datapipelines.application.oauth.SystemOauthFacade
import co.datapipelines.auth.oauth.OauthPaths
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.integration.OauthAnswers.FOUND
import co.datapipelines.integration.OauthAnswers.INVALID_GRANT
import co.datapipelines.integration.OauthAnswers.accessToken
import co.datapipelines.integration.OauthAnswers.refused
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1239 round 3, A7: the whole chain on two whole applications of one installation, one database and one signing key, on a
 * loopback base URL. [local] does not require an authenticator (#1417); [requiring] does. A member signs in over HTTP at the
 * local application without a code and takes two codes and a token there, which its own typed verifier admits for the exact
 * audience, target and action. The requiring application refuses the saved cookie, the unspent second code (left `ISSUED`)
 * and the token; the local one then redeems that code and still admits the token. A recovery performed at the requiring
 * application ends the token at the local one, leaves another member's token alone, and a fresh sign-in works again.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalSignInGrantsE2eTest {
    private val database by lazy { SharedE2e.scratchDatabase("local_sign_in_grants_1239") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }
    private val pair by lazy {
        OauthLivePair(
            database,
            LivePairShape(
                PROVIDER,
                "local-grants-client",
                SETTINGS,
                baseUrl = BASE_URL,
                serverSettings = mapOf(LOCAL to mapOf(MFA_REQUIRED to DERIVED), REQUIRING to mapOf(MFA_REQUIRED to "true")),
            ),
        )
    }

    /** One verifier per application, kept for the whole class, as a running application keeps its own. */
    private val verifiers by lazy { pair.both.associate { it.name to SystemOauthFacade.grantVerifier(it.issuers.system) } }
    private lateinit var installation: OauthLiveInstallation
    private lateinit var local: LocalMfaApp
    private lateinit var requiring: LocalMfaApp

    @BeforeAll
    fun start() {
        harness.provisionAndMigrate()
        LiveRegistryApp.uninitialize(harness)
        pair.start()
        installation = OauthLiveInstallation(harness.migrator, pair.script, PROVIDER, RESOURCE)
        E2eSession.registerSignInDb(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password)
        local = LocalMfaApp(pair.one.context)
        requiring = LocalMfaApp(pair.two.context)
    }

    @AfterAll
    fun stop() = pair.close()

    @Test
    fun `a sign-in without a code at the local application holds what the requiring one refuses, until a recovery there`() {
        val person = person()
        val session = local.signIn(person.email).issuedSession()
        claimsOf(session).let {
            it.has("mfa_epoch") shouldBe false
            it["revocation_epoch"].intValue() shouldBe 0
        }
        val client = OauthLiveClient(installation.browser, pair.one.port, resource = RESOURCE)
        val first = code(client, session)
        val second = code(client, session)
        val token = accessToken(client.redeem(first))
        verify(pair.one, token).shouldBeInstanceOf<SystemGrantVerdict.Active>()

        requiring.read(session).shouldRequireMfa()
        refused(client.via(pair.two.port).redeem(second)) shouldBe INVALID_GRANT
        installation.count("oauth_codes", "member_id = '${person.id}' AND state = 'ISSUED'") shouldBe 1
        verify(pair.two, token) shouldBe SystemGrantVerdict.Refused("sign_in_not_live")

        accessToken(client.redeem(second))
        verify(pair.one, token).shouldBeInstanceOf<SystemGrantVerdict.Active>()

        val other = person()
        val otherToken = accessToken(client.redeem(code(client, local.signIn(other.email).issuedSession())))
        requiring.recover(administrator(), person).statusCode shouldBe LocalMfaApp.HTTP_OK

        verify(pair.one, token).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
        withClue("another member's token") { verify(pair.one, otherToken).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
        val fresh = accessToken(client.redeem(code(client, local.signIn(person.email).issuedSession())))
        verify(pair.one, fresh).shouldBeInstanceOf<SystemGrantVerdict.Active>()
    }

    @Test
    fun `a fixture-made record of each kind reads back as its cookie says, and a cookie naming no record is sent to sign in`() {
        val person = person()
        E2eMfa.seedActiveFactorForEmail(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password, person.email, pair.key)
        val withMfa = fixtureSession(person, mfa = true)
        val withoutCode = fixtureSession(person, mfa = false)
        mapOf(withMfa to (1 to null), withoutCode to (null to 1)).forEach { (cookie, account) ->
            val claims = claimsOf(cookie)
            val record =
                installation.owner.queryForMap(
                    "SELECT member_id, factor_epoch, revocation_epoch, state FROM public.oauth_system_ceremonies WHERE id = ?",
                    UUID.fromString(claims["sign_in"].textValue()),
                )
            withClue(claims) {
                record["member_id"] shouldBe person.id
                record["factor_epoch"] shouldBe account.first
                record["revocation_epoch"] shouldBe account.second
                record["state"] shouldBe "LIVE"
                claims["mfa_epoch"]?.intValue() shouldBe account.first
                claims["revocation_epoch"]?.intValue() shouldBe account.second
            }
        }
        requiring.read(withMfa).statusCode shouldBe LocalMfaApp.HTTP_OK
        local.read(withoutCode).statusCode shouldBe LocalMfaApp.HTTP_OK
        requiring.read(withoutCode).shouldRequireMfa()

        val unrecorded = fixtureSession(person, mfa = true, record = false)
        claimsOf(unrecorded).has("sign_in") shouldBe false
        pair.both.forEach { withClue(it.name) { LocalMfaApp(it.context).page(unrecorded).location() shouldBe SIGN_IN_AGAIN } }
    }

    /** A session cookie as the shared fixtures make one, with MFA at epoch 1 or without a code at revocation epoch 1. */
    private fun fixtureSession(
        person: LocalMfaApps.Member,
        mfa: Boolean,
        record: Boolean? = null,
    ): String =
        E2eSession.jwt(
            SharedApp.jwtSecret,
            person.id.toString(),
            person.email,
            workspace = null,
            includeMfaClaims = mfa,
            seedAuthenticator = false,
            loginMethod = "pwd",
            recordSignIn = record,
            revocationEpoch = 1.takeUnless { mfa },
        )

    /** A local password member admitted to the installation's browser client. */
    private fun person(): LocalMfaApps.Member {
        val email = "local-grants-${UUID.randomUUID().toString().take(EMAIL_CHARS)}@example.test"
        val id = installation.person(email, LocalMfaApps.PASSWORD)
        installation.admit(id, listOf(installation.browser))
        return LocalMfaApps.Member(id, email)
    }

    /** A session of an administrator signed in with MFA, which the requiring application admits. */
    private fun administrator(): String {
        val admin = person()
        harness.migrator.update("UPDATE public.users SET is_admin = TRUE WHERE id = ?", admin.id)
        E2eMfa.seedActiveFactorForEmail(database.jdbcUrl, MetadataLogins.MIGRATOR, database.password, admin.email, pair.key)
        return E2eSession.jwt(
            SharedApp.jwtSecret,
            admin.id.toString(),
            admin.email,
            workspace = null,
            seedAuthenticator = false,
            loginMethod = "pwd",
        )
    }

    private fun code(
        client: OauthLiveClient,
        session: String,
    ): String {
        val answer = client.authorize(mapOf(E2eSession.COOKIE to session))
        answer.statusCode shouldBe FOUND
        return OauthLiveClient.returned(answer.header("Location"))["code"].shouldNotBeNull()
    }

    /** What a protected route of [at] would learn from [token], asked with the one verifier that application keeps. */
    private fun verify(
        at: LivePeer,
        token: String,
    ): SystemGrantVerdict =
        verifiers.getValue(at.name).verify(
            token,
            RESOURCE,
            SystemUseTarget(installation.workspace, "dashboard-1", 1, WriteChannel.REST, "dashboard.op"),
            OauthLiveInstallation.READ,
        )

    private companion object {
        const val PROVIDER = "local-grants"
        const val LOCAL = "server-one"
        const val REQUIRING = "server-two"
        const val MFA_REQUIRED = "datapipelines.auth.mfa.required"
        const val EMAIL_CHARS = 12
        const val SIGN_IN_AGAIN = "/login?error=mfa_required"

        /** A loopback origin, which lets a development application run without an authenticator, and an HTTPS issuer. */
        const val BASE_URL = "https://localhost"
        const val RESOURCE = BASE_URL + OauthPaths.SYSTEM_RESOURCE

        val SETTINGS =
            mapOf(
                "datapipelines.auth.oauth.authorize-per-ip" to "1000",
                "datapipelines.auth.oauth.token-per-client" to "1000",
                "datapipelines.auth.rate-limit.login-per-minute" to "1000",
            )
    }
}
