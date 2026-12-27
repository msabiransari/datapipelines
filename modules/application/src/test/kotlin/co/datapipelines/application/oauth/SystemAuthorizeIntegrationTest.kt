package co.datapipelines.application.oauth

import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.ManagementSession
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.ClientSideVerdict
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * `GET /oauth2/authorize` behind its route, over the shipped schema and two replicas (#1239 §A.1): what may leave the server,
 * what a refusal writes, and who may continue an attempt.
 */
class SystemAuthorizeIntegrationTest {
    @Test
    fun `a live sign-in gets one code bound to its verified request and only digests are stored`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val code =
                world.replicaA.backend
                    .authorize(world.authorizeRequest(), signIn)
                    .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            code.redirectUri shouldBe SystemOauthWorld.REDIRECT
            code.state shouldBe SystemOauthWorld.STATE
            world.count("oauth_attempts", "state = 'CONSUMED' AND redirect_uri = '${SystemOauthWorld.REDIRECT}'") shouldBe 1
            val row = world.owner.queryForMap("SELECT * FROM public.oauth_codes")
            row["state"] shouldBe "ISSUED"
            row["member_id"] shouldBe world.member
            row["ceremony_id"] shouldBe signIn.pin.ceremonyId
            row["workspace_id"] shouldBe world.workspace
            row["code_digest"] shouldBe OpaqueSecrets.codeDigest(code.code)
            row.values.none { code.code in it.toString() } shouldBe true
            world.audits(SystemAuthorizationFlow.CODE_ISSUED) shouldBe 1
        }
    }

    @Test
    fun `an unverified client, return or resource never leaves this server and writes nothing`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val refusals =
                listOf(
                    world.authorizeRequest(clientId = UUID.randomUUID()) to OauthError.INVALID_REQUEST,
                    world.authorizeRequest(clientId = world.service) to OauthError.INVALID_REQUEST,
                    world.authorizeRequest(redirect = "${SystemOauthWorld.REDIRECT}/") to OauthError.INVALID_REQUEST,
                    world.authorizeRequest(resource = "https://dp.example.test/api/business/v1/") to OauthError.INVALID_TARGET,
                )
            refusals.forEach { (request, error) ->
                world.replicaA.backend.authorize(request, signIn) shouldBe AuthorizeOutcome.Local(error)
            }
            world.owner.update("UPDATE public.oauth_system_clients SET state = 'DISABLED' WHERE id = ?", world.browser)
            world.replicaB.backend.authorize(world.authorizeRequest(), signIn) shouldBe AuthorizeOutcome.Local(OauthError.INVALID_REQUEST)
            world.assertNothingWritten()
        }
    }

    @Test
    fun `a verified request is refused at its own return for every authority that does not hold`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val foreign = signIn.copy(loginMethod = LoginMethod.OIDC, providerPin = ProviderPin(UUID.randomUUID(), 1))
            val ended = world.signIn()
            world.signOut(ended)
            val requests =
                listOf(
                    Triple(world.authorizeRequest(scope = "system"), signIn, OauthError.INVALID_SCOPE),
                    Triple(world.authorizeRequest(workspaceId = world.otherWorkspace), signIn, OauthError.ACCESS_DENIED),
                    Triple(world.authorizeRequest(providerId = UUID.randomUUID()), signIn, OauthError.ACCESS_DENIED),
                    Triple(world.authorizeRequest(), foreign, OauthError.ACCESS_DENIED),
                    Triple(world.authorizeRequest(), ended, OauthError.ACCESS_DENIED),
                    Triple(world.authorizeRequest(), signIn.copy(pin = signIn.pin.copy(factorEpoch = 2)), OauthError.ACCESS_DENIED),
                )
            requests.forEach { (request, presented, error) ->
                world.replicaA.backend.authorize(request, presented) shouldBe returned(error)
            }
            world.ownerEpoch = 2
            world.replicaA.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.ACCESS_DENIED)
            world.ownerEpoch = 1
            world.owner.update("UPDATE public.users SET must_change_password = TRUE WHERE id = ?", world.member)
            world.replicaA.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.ACCESS_DENIED)
            world.assertNothingWritten()
        }
    }

    @Test
    fun `an entry and its approval cannot change between their check and the code or grant they allow`() {
        SystemOauthWorld().use { world ->
            val held = mutableListOf<Boolean>()
            world.registryHeld() shouldBe false
            world.access.onMint = { held += world.registryHeld() }
            val code = world.code()
            world.replicaB.backend
                .token(world.codeRequest(code), "corr")
                .shouldBeInstanceOf<TokenOutcome.Issued>()
            held shouldBe listOf(true, true)
        }
    }

    @Test
    fun `two admissions need the workspace to be named and each then gets its own`() {
        SystemOauthWorld().use { world ->
            world.admit(world.browser, world.member, world.otherWorkspace, listOf(SystemOauthWorld.action(SystemOauthWorld.READ)))
            val signIn = world.signIn()
            world.replicaA.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.ACCESS_DENIED)
            listOf(world.workspace, world.otherWorkspace).forEach { workspace ->
                world.replicaA.backend
                    .authorize(world.authorizeRequest(workspaceId = workspace), signIn)
                    .shouldBeInstanceOf<AuthorizeOutcome.Code>()
                world.count("oauth_codes", "workspace_id = '$workspace'") shouldBe 1
            }
        }
    }

    @Test
    fun `issuance that is not proven open answers unavailable at the verified return and writes nothing`() {
        SystemOauthWorld(active = false).use { world ->
            world.replicaA.backend.authorize(world.authorizeRequest(), null) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
            world.replicaA.backend.authorize(world.authorizeRequest(), world.signIn()) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
            world.assertNothingWritten()
        }
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val verdicts =
                listOf(
                    ClientSideVerdict.Closed("held"),
                    ClientSideVerdict.Stale("moved"),
                    ClientSideVerdict.Unavailable("unreadable"),
                )
            verdicts.forEach { verdict ->
                world.side.verdict = verdict
                listOf(world.replicaA, world.replicaB).forEach { replica ->
                    replica.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
                }
            }
            world.side.verdict = ClientSideVerdict.Open
            world.side.epoch = null
            world.replicaA.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
            world.side.epoch = 1
            world.access.onMint = { world.side.epoch = 2 }
            world.replicaA.backend.authorize(world.authorizeRequest(), signIn) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
            world.assertNothingWritten()
        }
    }

    @Test
    fun `a request without a sign-in waits for exactly that browser's login and continues once on either replica`() {
        SystemOauthWorld().use { world ->
            val waiting =
                world.replicaA.backend
                    .authorize(
                        world.authorizeRequest(),
                        null,
                    ).shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
            val signIn = world.signIn()
            world.replicaB.backend.resume(waiting.locator, signIn) shouldBe AuthorizeOutcome.NothingToResume

            world.completeLogin(waiting.locator, signIn.pin)
            val stranger = world.signIn()
            val foreign =
                listOf(null to signIn, waiting.locator to null, OpaqueSecrets.generate() to signIn, waiting.locator to stranger)
            foreign.forEach { (locator, by) ->
                world.replicaB.backend.resume(locator, by) shouldBe AuthorizeOutcome.NothingToResume
            }
            world.count("oauth_codes") shouldBe 0

            world.side.verdict = ClientSideVerdict.Closed("held")
            world.replicaB.backend.resume(waiting.locator, signIn) shouldBe returned(OauthError.TEMPORARILY_UNAVAILABLE)
            world.side.verdict = ClientSideVerdict.Open
            val code =
                world.replicaB.backend
                    .resume(waiting.locator, signIn)
                    .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            code.state shouldBe SystemOauthWorld.STATE
            code.redirectUri shouldBe SystemOauthWorld.REDIRECT
            world.replicaA.backend.resume(waiting.locator, signIn) shouldBe AuthorizeOutcome.NothingToResume
            world.count("oauth_codes") shouldBe 1
        }
    }

    @Test
    fun `an attempt whose entry or epoch ended meanwhile is refused once and never again usable`() {
        SystemOauthWorld().use { world ->
            val changes =
                listOf<() -> Unit>(
                    { world.owner.update("UPDATE public.auth_providers SET system_enabled = false WHERE id = ?", world.provider) },
                    { world.side.epoch = 2 },
                )
            changes.forEach { change ->
                val waiting =
                    world.replicaA.backend
                        .authorize(world.authorizeRequest(), null)
                        .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
                val signIn = world.signIn()
                world.completeLogin(waiting.locator, signIn.pin)
                change()
                world.replicaB.backend.resume(waiting.locator, signIn) shouldBe returned(OauthError.ACCESS_DENIED)
                world.owner.update("UPDATE public.auth_providers SET system_enabled = true WHERE id = ?", world.provider)
                world.side.epoch = 1
                world.replicaB.backend.resume(waiting.locator, signIn) shouldBe AuthorizeOutcome.NothingToResume
            }
            world.count("oauth_attempts", "state = 'REFUSED'") shouldBe 2
            world.count("oauth_codes") shouldBe 0
        }
    }

    @Test
    fun `the management session is read once, and only for a request that is verified and well formed`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val other = world.client("mcp_browser", "browser", SystemOauthWorld.ORIGIN, listOf(SystemOauthWorld.REDIRECT))
            val unread =
                listOf(
                    world.authorizeRequest(clientId = UUID.randomUUID()) to AuthorizeOutcome.Local(OauthError.INVALID_REQUEST),
                    world.authorizeRequest(clientId = world.service) to AuthorizeOutcome.Local(OauthError.INVALID_REQUEST),
                    world.authorizeRequest(
                        redirect = "${SystemOauthWorld.REDIRECT}/",
                    ) to AuthorizeOutcome.Local(OauthError.INVALID_REQUEST),
                    world.authorizeRequest(resource = BUSINESS) to AuthorizeOutcome.Local(OauthError.INVALID_TARGET),
                    world.authorizeRequest(scope = "system") to returned(OauthError.INVALID_SCOPE),
                    world.authorizeRequest(clientId = other, workspaceId = world.workspace) to returned(OauthError.INVALID_REQUEST),
                )
            unread.forEach { (request, answer) ->
                sessions(signIn).forEach { session ->
                    world.replicaA.backend.authorize(request, session) shouldBe answer
                    session.reads shouldBe 0
                }
            }
            world.assertNothingWritten()

            val (present, absent, unavailable) = sessions(signIn)
            world.replicaA.backend
                .authorize(world.authorizeRequest(), present)
                .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            world.replicaA.backend
                .authorize(world.authorizeRequest(), absent)
                .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
            world.replicaA.backend.authorize(world.authorizeRequest(), unavailable) shouldBe LATER
            listOf(present, absent, unavailable).map { it.reads } shouldBe listOf(1, 1, 1)
            world.count("oauth_attempts") shouldBe 2
        }
    }

    @Test
    fun `a pickup reads the management session once, after its client, its return and its selectors`() {
        SystemDelegationWorld().use { world ->
            val base = world.base
            val other = base.client("mcp_browser", "browser", SystemOauthWorld.ORIGIN, listOf(SystemOauthWorld.REDIRECT))
            val before = base.count("oauth_attempts")
            val unread =
                listOf(
                    world.pickupRequest().copy(clientId = UUID.randomUUID()) to OauthError.INVALID_REQUEST,
                    world.pickupRequest().copy(redirectUri = "${SystemOauthWorld.REDIRECT}/") to OauthError.INVALID_REQUEST,
                    world.pickupRequest().copy(clientId = other) to OauthError.INVALID_TARGET,
                    world.pickupRequest { it.copy(channel = "FAX") } to OauthError.INVALID_REQUEST,
                )
            unread.forEach { (request, error) ->
                sessions(world.signIn).forEach { session ->
                    base.replicaA.backend.authorize(request, session) shouldBe AuthorizeOutcome.Local(error)
                    session.reads shouldBe 0
                }
            }
            val (present, absent, unavailable) = sessions(world.signIn)
            val reasons =
                reasonsDuring {
                    base.replicaA.backend.authorize(world.pickupRequest(), absent) shouldBe returned(OauthError.ACCESS_DENIED)
                }
            reasons shouldBe listOf("pickup_without_sign_in")
            base.replicaA.backend.authorize(world.pickupRequest(), unavailable) shouldBe LATER
            base.count("oauth_attempts") shouldBe before
            val code =
                base.replicaA.backend
                    .authorize(world.pickupRequest(), present)
                    .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            world.token(world.redemption(code.code)).shouldBeInstanceOf<TokenOutcome.Subject>()
            listOf(present, absent, unavailable).map { it.reads } shouldBe listOf(1, 1, 1)
        }
    }

    @Test
    fun `a continued attempt reads the management session once, and only while its own request still stands`() {
        SystemDelegationWorld().use { delegation ->
            val world = delegation.base
            val signIn = world.signIn()
            val unbound = world.waiting()
            val completed = world.waiting().also { world.completeLogin(it, signIn.pin) }
            world.replicaB.backend
                .resume(completed, signIn)
                .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            val pickup = world.waiting().also { world.completeLogin(it, signIn.pin) }
            delegation.pickupCode()
            world.owner.update(
                "UPDATE public.oauth_attempts SET purpose = 'system_delegation_pickup', selectors_json = (SELECT selectors_json FROM " +
                    "public.oauth_attempts WHERE purpose = 'system_delegation_pickup' LIMIT 1), workspace_id = ? WHERE locator_digest = ?",
                world.workspace,
                OpaqueSecrets.locatorDigest(pickup),
            ) shouldBe 1
            listOf(null, OpaqueSecrets.generate(), unbound, completed, pickup).forEach { locator ->
                sessions(signIn).forEach { session ->
                    world.replicaB.backend.resume(locator, session) shouldBe AuthorizeOutcome.NothingToResume
                    session.reads shouldBe 0
                }
            }

            val bound = world.waiting().also { world.completeLogin(it, signIn.pin) }
            world.owner.update("UPDATE public.oauth_system_clients SET state = 'DISABLED' WHERE id = ?", world.browser)
            sessions(signIn).forEach { session ->
                world.replicaB.backend.resume(bound, session) shouldBe AuthorizeOutcome.Local(OauthError.INVALID_REQUEST)
                session.reads shouldBe 0
            }
            world.owner.update("UPDATE public.oauth_system_clients SET state = 'ACTIVE' WHERE id = ?", world.browser)
            val (present, absent, unavailable) = sessions(signIn)
            val stranger = CountingSession(world.signIn())
            world.replicaB.backend.resume(bound, absent) shouldBe AuthorizeOutcome.NothingToResume
            world.replicaB.backend.resume(bound, unavailable) shouldBe LATER
            world.replicaB.backend.resume(bound, stranger) shouldBe AuthorizeOutcome.NothingToResume
            world.replicaB.backend
                .resume(bound, present)
                .shouldBeInstanceOf<AuthorizeOutcome.Code>()
            listOf(present, absent, unavailable, stranger).map { it.reads } shouldBe listOf(1, 1, 1, 1)
        }
    }

    /** What a browser may present: a live sign-in, none, and one that nobody can judge now. */
    private fun sessions(signIn: PresentedSignIn) =
        listOf(CountingSession(signIn), CountingSession(null), CountingSession(ManagementSession.Unavailable))

    private fun SystemOauthWorld.waiting(): String =
        replicaA.backend
            .authorize(authorizeRequest(), null)
            .shouldBeInstanceOf<AuthorizeOutcome.LoginRequired>()
            .locator

    private fun returned(error: OauthError) = AuthorizeOutcome.Return(SystemOauthWorld.REDIRECT, error, SystemOauthWorld.STATE)

    private fun SystemOauthWorld.assertNothingWritten() {
        count("oauth_attempts") shouldBe 0
        count("oauth_codes") shouldBe 0
    }

    private fun SystemOauthWorld.completeLogin(
        locator: String,
        pin: SignInPin,
    ) {
        val challenge = UUID.randomUUID()
        replicaB.parts.attempts.bindLogin(OpaqueSecrets.locatorDigest(locator), challenge) shouldBe true
        replicaB.parts.attempts.completeLogin(challenge, pin) shouldBe true
    }

    private companion object {
        const val BUSINESS = "https://dp.example.test/api/business/v1/"
        val LATER = AuthorizeOutcome.Local(OauthError.TEMPORARILY_UNAVAILABLE)
    }
}
