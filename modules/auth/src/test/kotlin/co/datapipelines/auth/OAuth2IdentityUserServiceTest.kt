package co.datapipelines.auth

import ch.qos.logback.classic.Logger
import co.datapipelines.logcapture.SnapshotListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.maps.shouldNotContainKey
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.slf4j.LoggerFactory
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest
import org.springframework.security.oauth2.core.AuthorizationGrantType
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import java.time.Instant
import java.util.UUID
import kotlin.time.TimeSource

/**
 * [OAuth2IdentityUserService] against the GitHub-shaped stub over real HTTP (#655): the
 * OIDC-shaped attributes it hands [OidcSuccessHandler], the verified-PRIMARY rule, and every
 * malformed emails answer as the named [OAuth2IdentityUserService.INVALID_EMAILS_RESPONSE].
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OAuth2IdentityUserServiceTest {
    private val stub = OAuth2ProviderStub()

    @BeforeEach
    fun reset() {
        stub.recorded.clear()
        stub.user = OAuth2ProviderStub.GITHUB_USER
        stub.emails = OAuth2ProviderStub.VERIFIED_PRIMARY
        stub.emailsStatus = OK
        stub.userDelayMillis = 0
        stub.emailsDelayMillis = 0
    }

    @AfterAll
    fun close() = stub.close()

    private fun service(
        emailsUri: String? = "${stub.base}${OAuth2ProviderStub.EMAILS}",
        registered: AuthProviderRow? = null,
        namespaceState: String? = AuthProviderNamespaceRow.STATE_VERIFIED,
    ) = OAuth2IdentityUserService(
        AuthProperties(
            oidc =
                AuthProperties.Oidc(
                    listOf(AuthProperties.Provider(name = "github", protocol = "oauth2", emailsUri = emailsUri)),
                    providerReadTimeoutSeconds = 1,
                ),
        ),
        providerRepository =
            registered?.let { row ->
                val id = row.id
                val revision = row.revision
                val namespace =
                    namespaceState?.let { state ->
                        mockk<AuthProviderNamespaceRow> { every { isVerified } returns (state == AuthProviderNamespaceRow.STATE_VERIFIED) }
                    }
                mockk<AuthProviderRepository> {
                    every { findProviderByRegistrationId("github") } returns row
                    every { findProviderNamespace(id, revision) } returns namespace
                }
            },
    )

    private fun request(nameAttribute: String = "id"): OAuth2UserRequest {
        val registration =
            ClientRegistration
                .withRegistrationId("github")
                .clientId("gh-client")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://dp.example.com/login/oauth2/code/github")
                .authorizationUri("${stub.base}${OAuth2ProviderStub.AUTHORIZE}")
                .tokenUri("${stub.base}${OAuth2ProviderStub.TOKEN}")
                .userInfoUri("${stub.base}${OAuth2ProviderStub.USER}")
                .userNameAttributeName(nameAttribute)
                .build()
        val token = OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER, OAuth2ProviderStub.ACCESS_TOKEN, Instant.now(), null)
        return OAuth2UserRequest(registration, token)
    }

    private fun failureOf(block: () -> Unit): String = shouldThrow<OAuth2AuthenticationException>(block).error.errorCode

    @Test
    fun `a delayed emails response fails within the configured read timeout`() {
        stub.emailsDelayMillis = DELAY_MILLIS
        val start = TimeSource.Monotonic.markNow()
        val result = runCatching { service().loadUser(request()) }
        val elapsed = start.elapsedNow().inWholeMilliseconds
        println("emails timeout elapsed_ms=$elapsed")
        elapsed shouldBeLessThan BUDGET_MILLIS
        val failure = result.exceptionOrNull().shouldBeInstanceOf<OAuth2AuthenticationException>()
        failure.error.errorCode shouldBe OAuth2IdentityUserService.INVALID_EMAILS_RESPONSE
        failure.error.description shouldContain "emails endpoint read failed (ResourceAccessException)"
    }

    @Test
    fun `a delayed user-info response fails within the configured read timeout`() {
        stub.userDelayMillis = DELAY_MILLIS
        val start = TimeSource.Monotonic.markNow()
        val result = runCatching { service().loadUser(request()) }
        val elapsed = start.elapsedNow().inWholeMilliseconds
        println("oauth2 user-info timeout elapsed_ms=$elapsed")
        elapsed shouldBeLessThan BUDGET_MILLIS
        val failure = result.exceptionOrNull().shouldBeInstanceOf<OAuth2AuthenticationException>()
        failure.error.errorCode shouldBe OAuth2IdentityUserService.INVALID_USER_INFO_RESPONSE
    }

    @Test
    fun `the principal carries the OIDC-shaped keys - sub as a string, the verified primary, name and picture`() {
        val user = service().loadUser(request())

        user.attributes["sub"] shouldBe "4242"
        user.name shouldBe "4242"
        user.attributes["email"] shouldBe "Octo-Alice@Datapipelines.CO" // lowercased by the handler, not here
        user.attributes["email_verified"] shouldBe true
        user.attributes["name"] shouldBe "Alice Octo"
        user.attributes["picture"] shouldBe "https://avatars.githubusercontent.com/u/4242?v=4"
    }

    @Test
    fun `with an emails-uri the public user email is discarded even when no primary row exists`() {
        stub.emails = """[{"email":"other@datapipelines.co","primary":false,"verified":true}]"""

        val user = service().loadUser(request())

        user.attributes shouldNotContainKey "email"
        user.attributes shouldNotContainKey "email_verified"
    }

    @Test
    fun `an unverified primary is passed on as email_verified false - and a non-boolean verified flag fails closed`() {
        stub.emails = """[{"email":"a@datapipelines.co","primary":true,"verified":false}]"""
        service().loadUser(request()).attributes["email_verified"] shouldBe false

        stub.emails = """[{"email":"a@datapipelines.co","primary":true,"verified":"true"}]"""
        service().loadUser(request()).attributes["email_verified"] shouldBe false
    }

    @Test
    fun `without an emails-uri the user-info attributes are passed through and nothing else is read`() {
        val user = service(emailsUri = null).loadUser(request())

        user.attributes["email"] shouldBe "public-alias@elsewhere.example"
        stub.requestsTo(OAuth2ProviderStub.EMAILS).size shouldBe 0
    }

    @Test
    fun `a non-2xx emails answer is the named error and its description never carries the token`() {
        stub.emailsStatus = SERVER_ERROR
        stub.emails = """{"message":"boom"}"""

        val failure = shouldThrow<OAuth2AuthenticationException> { service().loadUser(request()) }

        failure.error.errorCode shouldBe OAuth2IdentityUserService.INVALID_EMAILS_RESPONSE
        failure.error.description shouldContain "HTTP 500"
        failure.error.description shouldNotContain OAuth2ProviderStub.ACCESS_TOKEN
    }

    @Test
    fun `malformed emails answers are the named error - an object, a non-object row, two primaries, a primary with no address`() {
        val malformed =
            listOf(
                """{"email":"a@b.co","primary":true,"verified":true}""",
                """["a@b.co"]""",
                """[{"email":"a@b.co","primary":true,"verified":true},{"email":"c@b.co","primary":true,"verified":true}]""",
                """[{"primary":true,"verified":true}]""",
            )
        malformed.forEach { body ->
            stub.emails = body
            failureOf { service().loadUser(request()) } shouldBe OAuth2IdentityUserService.INVALID_EMAILS_RESPONSE
        }
    }

    @Test
    fun `a user-info answer without the configured subject attribute is a named authentication failure, not a 500`() {
        failureOf { service().loadUser(request(nameAttribute = "uuid")) } shouldBe OAuth2IdentityUserService.INVALID_USER_INFO_RESPONSE
    }

    @Test
    fun `with a registry row the email proof comes only from the row's emails endpoint (#1337 r11 D2)`() {
        val emails = "${stub.base}${OAuth2ProviderStub.EMAILS}"

        // The row's endpoint is read even when the configuration names none.
        val pinned = service(emailsUri = null, registered = registryRow(emails)).loadUser(request())
        pinned.attributes["email"] shouldBe "Octo-Alice@Datapipelines.CO"
        pinned.attributes["email_verified"] shouldBe true
        stub.requestsTo(OAuth2ProviderStub.EMAILS).size shouldBe 1
        stub.recorded.clear()

        // A row that names no emails endpoint gives no email evidence: the public user-info address is not proof.
        val none = service(emailsUri = null, registered = registryRow(null)).loadUser(request())
        none.attributes shouldNotContainKey "email"
        none.attributes shouldNotContainKey "email_verified"
        stub.requestsTo(OAuth2ProviderStub.EMAILS).size shouldBe 0
    }

    @Test
    fun `a configured emails endpoint that disagrees with the registry row gives no email evidence and logs no address`() {
        val emails = "${stub.base}${OAuth2ProviderStub.EMAILS}"
        val logs = SnapshotListAppender().apply { start() }
        val logger = LoggerFactory.getLogger(OAuth2IdentityUserService::class.java) as Logger
        logger.addAppender(logs)
        val user =
            try {
                service(emailsUri = emails, registered = registryRow("$emails/elsewhere")).loadUser(request())
            } finally {
                logger.detachAppender(logs)
            }

        user.attributes shouldNotContainKey "email"
        user.attributes shouldNotContainKey "email_verified"
        stub.requestsTo(OAuth2ProviderStub.EMAILS).size shouldBe 0
        val line = logs.messages().single { it.contains("auth.oauth2.emails_uri_mismatch") }
        line shouldContain "registration_id=github"
        line shouldNotContain "@"
    }

    /** #1337 r14 N2: the access token goes nowhere, not even to user-info, while the registration's namespace is not verified. */
    @Test
    fun `an unverified registration gets no user-info and no emails request, and the log names the registration only`() {
        val emails = "${stub.base}${OAuth2ProviderStub.EMAILS}"
        val logs = SnapshotListAppender().apply { start() }
        val logger = LoggerFactory.getLogger(OAuth2IdentityUserService::class.java) as Logger
        logger.addAppender(logs)
        val states = listOf(AuthProviderNamespaceRow.STATE_QUARANTINED, AuthProviderNamespaceRow.STATE_DISPUTED, null)
        try {
            states.forEach { state ->
                failureOf {
                    service(emailsUri = null, registered = registryRow(emails), namespaceState = state).loadUser(request())
                } shouldBe OAuth2IdentityUserService.REGISTRATION_UNAVAILABLE
            }
        } finally {
            logger.detachAppender(logs)
        }

        stub.recorded.size shouldBe 0
        logs.messages() shouldBe List(states.size) { "event=auth.provider.sign_in_refused registration_id=github" }
    }

    private fun registryRow(emailsUri: String?): AuthProviderRow =
        mockk<AuthProviderRow> {
            every { id } returns UUID.fromString("00000000-0000-4000-8000-000000000655")
            every { revision } returns 1L
            every { this@mockk.emailsUri } returns emailsUri
        }

    private companion object {
        const val OK = 200
        const val SERVER_ERROR = 500

        /** The stub holds its answer this long: only the client's read timeout can end the request inside [BUDGET_MILLIS]. */
        const val DELAY_MILLIS = 30_000L

        /** Far above the one-second read timeout, so a loaded machine stays inside it; far below [DELAY_MILLIS] (#1393). */
        const val BUDGET_MILLIS = 10_000L
    }
}
