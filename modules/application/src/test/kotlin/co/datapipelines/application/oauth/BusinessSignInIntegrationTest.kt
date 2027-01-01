package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.ProviderBindingUpdateCmd
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.transition.StoredOauthClosures
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.ProvidersOutcome
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.UpstreamStart
import co.datapipelines.auth.oauth.UpstreamVerdict
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.string.shouldStartWith
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** A person's sign-in at a Business application, from authorize to one open session, over two replicas (#1239 §A.2). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a linked person signs in on two replicas and their browser holds one active session`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val browser = world.begin()
        withClue("the client's own state stays on this server") { browser.upstreamState shouldNotContain BusinessPeopleWorld.STATE }
        val returned = world.callback(browser, world.signedIn(person)).shouldBeInstanceOf<AuthorizeOutcome.Code>()
        returned.redirectUri shouldBe world.app.redirect
        returned.state shouldBe BusinessPeopleWorld.STATE
        val opening = world.exchange(world.codeRequest(returned.code)).shouldBeInstanceOf<TokenOutcome.Issued>()
        opening.accessToken shouldStartWith "dpa_open_"
        opening.expiresInSeconds shouldBe 60
        withClue("a code alone opens nothing") { world.signInSessions() shouldBe 0 }
        val opened = world.open(opening.accessToken).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        opened.state shouldBe "ACTIVE"
        opened.selected?.principalId shouldBe person.principalId
        val session = world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        session.subjectPrincipalId shouldBe person.principalId
        session.lineage?.identityLinkId shouldBe person.linkId
        session.lineage?.providerId shouldBe world.entries.provider.id
        withClue("an opening credential opens once") { world.open(opening.accessToken) shouldBe BusinessOpenOutcome.Refused }
        world.signInSessions() shouldBe 1
        world.count("audit_events", "action IN ('business.oauth_code.issued', 'business.session.opened')") shouldBe 2
    }

    @Test
    fun `an unregistered return or client is answered here, and everything later at the verified return`() {
        val world = BusinessPeopleWorld(rig)
        val local =
            mapOf(
                world.authorizeRequest(redirect = "https://school.example.test/other") to OauthError.INVALID_REQUEST,
                world.authorizeRequest(at = world.app.copy(clientId = UUID.randomUUID())) to OauthError.INVALID_REQUEST,
                world.authorizeRequest(resource = "https://api.example.test/other") to OauthError.INVALID_TARGET,
            )
        local.forEach { (request, error) -> withClue(request) { world.authorize(request) shouldBe AuthorizeOutcome.Local(error) } }
        val returned =
            mapOf(
                world.authorizeRequest(scope = "business") to OauthError.INVALID_SCOPE,
                world.authorizeRequest(workspaceId = UUID.randomUUID()) to OauthError.INVALID_REQUEST,
                world.authorizeRequest(providerId = UUID.randomUUID()) to OauthError.ACCESS_DENIED,
            )
        returned.forEach { (request, error) -> withClue(request) { world.authorize(request) shouldBe atReturn(world, error) } }
        world.upstream.start = { UpstreamStart.Unavailable("provider_unreachable") }
        world.authorize(world.authorizeRequest()) shouldBe atReturn(world, OauthError.TEMPORARILY_UNAVAILABLE)
        world.count("oauth_attempts") shouldBe 0
    }

    @Test
    fun `an answer counts only once, in the browser and at the provider it was sent from`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val browser = world.begin()
        val stranger = world.begin()
        val refused = AuthorizeOutcome.Local(OauthError.INVALID_REQUEST)
        val code = world.signedIn(person)
        world.callback(browser, code, locator = null) shouldBe refused
        world.callback(browser, code, locator = stranger.attempt) shouldBe refused
        world.callback(browser, code, registrationId = "another") shouldBe refused
        rig.bed.migrator.update(
            "INSERT INTO public.auth_providers SELECT (jsonb_populate_record(p, jsonb_build_object('id', gen_random_uuid(), " +
                "'registration_id', 'second', 'issuer_uri', p.issuer_uri || '/second'))).* FROM public.auth_providers p WHERE id = ?",
            world.entries.provider.id,
        ) shouldBe 1
        world.callback(browser, code, registrationId = "second") shouldBe refused
        world.callback(Browser(browser.attempt, "unknown-state"), code) shouldBe refused
        withClue("none of those touched the attempt") {
            world.callback(browser, code).shouldBeInstanceOf<AuthorizeOutcome.Code>()
        }
        world.callback(browser, code) shouldBe refused
        world.count("oauth_codes") shouldBe 1
    }

    @Test
    fun `a cancelled, refused or unlinked identity ends the attempt with access denied, and an outage does not`() {
        val world = BusinessPeopleWorld(rig)
        val answers =
            listOf(
                null,
                world.upstream.answers(UpstreamVerdict.Refused("token_nonce_mismatch")),
                world.upstream.signsIn(world.issuer, "nobody-linked"),
                world.upstream.signsIn("https://other.example", "sub-elsewhere"),
            )
        answers.forEach { answer ->
            val browser = world.begin()
            world.callback(browser, answer) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
            withClue("the attempt is over") { world.callback(browser, answer) shouldBe AuthorizeOutcome.Local(OauthError.INVALID_REQUEST) }
        }
        val person = world.member()
        val waiting = world.begin()
        val outage = world.upstream.answers(UpstreamVerdict.Unavailable("provider_unreachable"))
        world.callback(waiting, outage) shouldBe atReturn(world, OauthError.TEMPORARILY_UNAVAILABLE)
        world.callback(waiting, world.signedIn(person)).shouldBeInstanceOf<AuthorizeOutcome.Code>()
        world.count("identity_links") shouldBe 1
    }

    @Test
    fun `a sign-in that had begun stops when its provider binding ends`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val atCallback = world.begin()
        val code = world.code(person)
        val opening = world.opening(person)
        val opened = world.session(person)
        world.entries.updateBinding(world.pair) { ProviderBindingUpdateCmd(expectedRevision = it, state = "DISABLED") }
        world.callback(atCallback, world.signedIn(person)) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
        world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.open(opening) shouldBe BusinessOpenOutcome.Refused
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        world.authorize() shouldBe atReturn(world, OauthError.ACCESS_DENIED)
    }

    @Test
    fun `a sign-in that had begun stops when its own link is revoked`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val code = world.code(person)
        val opening = world.opening(person)
        val atCallback = world.begin()
        world.biz.applied(BusinessAdminCommand.RevokeIdentityLink(person.linkId, 2L, "left"), world.entries.admin)
        world.callback(atCallback, world.signedIn(person)) shouldBe atReturn(world, OauthError.ACCESS_DENIED)
        world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.open(opening) shouldBe BusinessOpenOutcome.Refused
        world.signInSessions() shouldBe 0
    }

    @Test
    fun `a code is exchanged only by its own request and origin, and a second presentation ends what it opened`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val code = world.code(person)
        val wrong =
            listOf(
                world.codeRequest(code, verifier = "w".repeat(43)) to OauthError.INVALID_GRANT,
                world.codeRequest(code, redirect = "https://school.example.test/other") to OauthError.INVALID_GRANT,
                world.codeRequest(code, resource = "https://api.example.test/other") to OauthError.INVALID_TARGET,
                world.codeRequest(code, origin = null) to OauthError.INVALID_REQUEST,
                world.codeRequest(code, origin = "https://evil.example.test") to OauthError.INVALID_REQUEST,
            )
        wrong.forEach { (request, error) -> withClue(error) { world.exchange(request) shouldBe TokenOutcome.Refused(error) } }
        val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>()
        val opened = world.open(opening.accessToken).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        world.exchange(world.codeRequest(code), world.replicaB) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.verify(opened) shouldBe BrowserSessionVerdict.Denied("session_family_ended")
        val family = rig.text("SELECT id::text FROM business_auth.oauth_families WHERE close_cause = 'code_replayed'").shouldNotBeNull()
        StoredOauthClosures.businessFamily(rig.bed.migrator, "code_child", family)
    }

    @Test
    fun `a replay before the opening leaves an opening credential that opens nothing`() {
        val world = BusinessPeopleWorld(rig)
        val code = world.code(world.member())
        val opening = world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.open(opening) shouldBe BusinessOpenOutcome.Refused
        world.signInSessions() shouldBe 0
    }

    @Test
    fun `an opening credential opens nothing from another origin and is not lost by the attempt`() {
        val world = BusinessPeopleWorld(rig)
        val opening = world.opening(world.member())
        world.open(opening, origin = "https://evil.example.test") shouldBe BusinessOpenOutcome.Refused
        world.signInSessions() shouldBe 0
        world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.open(opening) shouldBe BusinessOpenOutcome.Refused
        world.signInSessions() shouldBe 1
    }

    @Test
    fun `the sign-in providers of a client are its approved bindings, and stay readable while issuance is closed`() {
        val world = BusinessPeopleWorld(rig, active = false)
        val signIn = world.replicaA.issuer.signIn
        val listed = signIn.providers(world.app.clientId, EntryWorld.AUDIENCE).shouldBeInstanceOf<ProvidersOutcome.Listed>()
        listed.origin shouldBe world.app.origin
        listed.providers.map { it.providerId to it.label } shouldBe listOf(world.entries.provider.id to "school")
        signIn.providers(UUID.randomUUID(), EntryWorld.AUDIENCE) shouldBe ProvidersOutcome.Refused
        signIn.providers(world.app.clientId, "https://api.example.test/other") shouldBe ProvidersOutcome.Refused
        world.authorize() shouldBe
            atReturn(world, OauthError.TEMPORARILY_UNAVAILABLE)
        world.count("oauth_attempts") shouldBe 0
    }

    private fun atReturn(
        world: BusinessPeopleWorld,
        error: OauthError,
    ) = AuthorizeOutcome.Return(world.app.redirect, error, BusinessPeopleWorld.STATE)
}
