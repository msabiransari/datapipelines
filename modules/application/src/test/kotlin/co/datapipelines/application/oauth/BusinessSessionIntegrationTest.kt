package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.ClientEndpoint
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OriginStanding
import co.datapipelines.auth.oauth.ProvidersOutcome
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserProofProfile
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSessionState
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.EligibilityRequestV1
import co.datapipelines.authorization.EligibleCandidate
import co.datapipelines.authorization.ResourceGrantOutcome
import co.datapipelines.authorization.TenantAccessVerdict
import co.datapipelines.authorization.VerifiedBusinessSession
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Which session a sign-in opens, which proofs reach it, and the resource grants it gives (#1239 §A.2/§A.3). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSessionIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `several choices wait for the person, one eligible choice selects itself, and none opens nothing`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.linked()
        world.open(world.opening(person)) shouldBe BusinessOpenOutcome.Refused
        val business = world.assign(person.principalId, BusinessScope.BUSINESS)
        world.biz.multiTenant(world.entries.admin)
        val admission = rig.bed.migrator.queryForObject(ADMISSION, UUID::class.java, person.principalId)
        val tenant = world.tenantOf(person, requireNotNull(admission))
        val choosing = world.session(person)
        choosing.state shouldBe "CHOOSING"
        choosing.selected shouldBe null
        val session = world.verify(choosing).shouldBeInstanceOf<BrowserSessionVerdict.Restricted>().session
        world.grant(session) shouldBe ResourceGrantOutcome.Restricted(BusinessSessionState.CHOOSING)
        world.eligibility = { request ->
            EligibilityAnswerV1.Answered(
                request.candidates.filter { it.assignmentId == business }.map {
                    EligibleCandidate(it.assignmentId, it.scope, request.primaryTime.minusSeconds(1), request.primaryTime.plusSeconds(600))
                },
            )
        }
        val selected = world.session(person)
        selected.selected?.assignmentId shouldBe business
        withClue("the session ends with the eligibility it was selected under") {
            selected.sessionExpiresAt.isBefore(choosing.sessionExpiresAt) shouldBe true
        }
        world.eligibility = { EligibilityAnswerV1.Answered(emptyList()) }
        world.open(world.opening(person)) shouldBe BusinessOpenOutcome.Refused
        withClue("the hook was asked about exactly the two live assignments and the verified link") {
            val request = world.asked.last()
            request.candidates.map { it.scope.tenantId }.toSet() shouldBe setOf(null, tenant)
            request.binding.identityLinkId shouldBe person.linkId
            request.binding.providerBindingId shouldBe world.pair.binding.id
        }
    }

    @Test
    fun `an eligibility nobody can vouch for opens nothing and leaves the opening credential`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val everyone = world.eligibility
        val opening = world.opening(person)
        val answers =
            listOf<(EligibilityRequestV1) -> EligibilityAnswerV1>(
                { EligibilityAnswerV1.Unavailable("domain_down") },
                { error("the evaluator broke") },
                { request ->
                    val later = request.primaryTime.plusSeconds(60)
                    val foreign =
                        EligibleCandidate(UUID.randomUUID(), BusinessScope.BUSINESS, request.primaryTime, later)
                    EligibilityAnswerV1.Answered(listOf(foreign))
                },
            )
        answers.forEach { answer ->
            world.eligibility = answer
            world.open(opening) shouldBe BusinessOpenOutcome.Unavailable
        }
        world.signInSessions() shouldBe 0
        world.eligibility = everyone
        world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
    }

    @Test
    fun `every proof of a browser session must be its own`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val opened = world.session(person)
        val other = world.session(person)
        world.verify(opened, BrowserProofProfile.BOOTSTRAP, bearer = null, page = null).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        withClue(
            "another origin",
        ) { world.verify(opened, origin = "https://evil.example.test").shouldBeInstanceOf<BrowserSessionVerdict.Denied>() }
        withClue("no origin") { world.verify(opened, origin = null).shouldBeInstanceOf<BrowserSessionVerdict.Denied>() }
        withClue("another client") { world.verify(opened, clientId = UUID.randomUUID()).shouldBeInstanceOf<BrowserSessionVerdict.Denied>() }
        withClue("no bearer") { world.verify(opened, bearer = null).shouldBeInstanceOf<BrowserSessionVerdict.Denied>() }
        withClue("the bearer of the same person's other session") {
            world.verify(opened, bearer = other.sessionBearer).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        }
        withClue("another page") { world.verify(opened, page = other.pageProof) shouldBe BrowserSessionVerdict.Conflict("earlier_context") }
        withClue("no page") { world.verify(opened, page = null) shouldBe BrowserSessionVerdict.Conflict("earlier_context") }
        rig.bed.migrator.update("UPDATE business_auth.sessions SET context_revision = context_revision + 1 WHERE entry_id IS NOT NULL")
        withClue("the session moved on") { world.verify(opened) shouldBe BrowserSessionVerdict.Conflict("earlier_context") }
    }

    @Test
    fun `an idle or expired session is over, and its verification never keeps it alive`() {
        val world = BusinessPeopleWorld(rig)
        val opened = world.session(world.member())
        val before = activity()
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        activity() shouldBe before
        rig.bed.migrator.update(
            "UPDATE business_auth.sessions SET created_at = created_at - interval '31 minutes', " +
                "last_activity_at = last_activity_at - interval '31 minutes', " +
                "expires_at = expires_at - interval '31 minutes' WHERE entry_id IS NOT NULL",
        )
        world.verify(opened) shouldBe BrowserSessionVerdict.Denied("session_not_live")
    }

    @Test
    fun `a session gives resource grants that carry its sign-in and stand on another replica`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val session = world.verify(world.session(person)).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        val first = world.grant(session).shouldBeInstanceOf<ResourceGrantOutcome.Active>().grant
        val claims = SignedJWT.parse(first.accessToken).jwtClaimsSet
        claims.subject shouldBe person.principalId.toString()
        claims.getStringClaim("principal_type") shouldBe "human"
        claims.getStringClaim("sid") shouldBe session.sid.toString()
        claims.getLongClaim("session_revision") shouldBe 1
        claims.getLongClaim("context_revision") shouldBe 1
        (claims.getClaim("actor") == null && claims.getClaim("tenant_id") == null) shouldBe true
        val grant = world.verifyGrant(first.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant
        grant.subjectKind shouldBe BusinessPrincipalKind.HUMAN
        grant.session?.sid shouldBe session.sid
        grant.lineage shouldBe session.lineage
        grant.selection shouldBe session.selection
        world.replicaA.issuer.grantVerifier
            .verify(first.accessToken, EntryWorld.AUDIENCE, BusinessBearerMode.DELEGATED)
            .shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        withClue("a grant beside another never ends it") {
            world.grant(session).shouldBeInstanceOf<ResourceGrantOutcome.Active>()
            world.verifyGrant(first.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        }
    }

    @Test
    fun `a grant follows its session, its context, its link and its assignment`() {
        val world = BusinessPeopleWorld(rig)
        val moved = world.granted(world.member())
        change("UPDATE business_auth.sessions SET context_revision = 2 WHERE sid = ?", moved.first.sid)
        world.verifyGrant(moved.second) shouldBe BusinessGrantVerdict.Conflict("session_context_moved")
        world.grant(moved.first) shouldBe ResourceGrantOutcome.Conflict("session_moved")

        val linked = world.member()
        val second = world.link(linked.principalId, "${linked.subject}-second")
        val byFirst = world.granted(linked)
        val bySecond = world.granted(linked.copy(linkId = second, subject = "${linked.subject}-second"))
        withClue("each session pins the link it came through") {
            byFirst.first.lineage?.identityLinkId shouldBe linked.linkId
            bySecond.first.lineage?.identityLinkId shouldBe second
        }
        change("UPDATE business_auth.identity_links SET revision = revision + 1 WHERE id = ?", linked.linkId)
        world.verifyGrant(byFirst.second) shouldBe BusinessGrantVerdict.Denied("identity_link_moved")
        world.verifyGrant(bySecond.second).shouldBeInstanceOf<BusinessGrantVerdict.Active>()

        val left = world.member()
        val assigned = world.granted(left)
        world.biz.applied(
            BusinessAdminCommand.RevokeAssignment(world.biz.assignmentOf(left.principalId), BusinessScope.BUSINESS, 1L, "left"),
            world.entries.admin,
        )
        world.verifyGrant(assigned.second).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.grant(assigned.first).shouldBeInstanceOf<ResourceGrantOutcome.Denied>()
    }

    @Test
    fun `a removed tenant is not a choice, and a removal nobody can read is an outage`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.linked()
        world.biz.multiTenant(world.entries.admin)
        val admission = requireNotNull(rig.bed.migrator.queryForObject(ADMISSION, UUID::class.java, person.principalId))
        val tenant = world.tenantOf(person, admission)
        world.tenantAccess = { _, _ -> TenantAccessVerdict.Unavailable("removals_unreadable") }
        val opening = world.opening(person)
        world.open(opening) shouldBe BusinessOpenOutcome.Unavailable
        world.tenantAccess = { _, _ -> TenantAccessVerdict.Allowed(1) }
        val opened = world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        opened.selected?.tenantId shouldBe tenant
        val session = world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        val token =
            world
                .grant(session)
                .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
                .grant.accessToken
        SignedJWT.parse(token).jwtClaimsSet.getStringClaim("tenant_id") shouldBe tenant.toString()
        world.tenantAccess = { _, at -> if (at == tenant) TenantAccessVerdict.Denied("removed") else TenantAccessVerdict.Allowed(1) }
        world.verifyGrant(token).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(opened).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        world.open(world.opening(person)) shouldBe BusinessOpenOutcome.Refused
    }

    @Test
    fun `a native application gets one resource grant and no browser session`() {
        val world = BusinessPeopleWorld(rig)
        val native = world.nativeApp()
        val person = world.linked(world.app, native)
        val none = world.code(person, native)
        world.exchange(world.codeRequest(none, native)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.assign(person.principalId, BusinessScope.BUSINESS)
        val code = world.code(person, native)
        val issued = world.exchange(world.codeRequest(code, native)).shouldBeInstanceOf<TokenOutcome.Issued>()
        issued.accessToken.startsWith("dpa_") shouldBe false
        val grant = world.verifyGrant(issued.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant
        grant.clientId shouldBe native.clientId
        world.signInSessions("origin IS NULL AND locator_digest IS NULL") shouldBe 1
        withClue("a second presentation of the code ends that grant") {
            world.exchange(world.codeRequest(code, native)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
            world.verifyGrant(issued.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        }
    }

    @Test
    fun `a native application is never given a choice between assignments`() {
        val world = BusinessPeopleWorld(rig)
        val native = world.nativeApp()
        val person = world.linked(native)
        world.assign(person.principalId, BusinessScope.BUSINESS)
        world.biz.multiTenant(world.entries.admin)
        world.tenantOf(person, requireNotNull(rig.bed.migrator.queryForObject(ADMISSION, UUID::class.java, person.principalId)))
        val code = world.code(person, native)
        world.exchange(world.codeRequest(code, native)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        world.signInSessions() shouldBe 0
    }

    @Test
    fun `a restored installation keeps nothing of an earlier epoch`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val (session, token) = world.granted(person)
        val opening = world.opening(person)
        val code = world.code(person)
        val waiting = world.begin()
        change("UPDATE business_auth.installation SET restore_epoch = restore_epoch + 1 WHERE restore_epoch > ?", -1L)
        world.verifyGrant(token).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.grant(session).shouldBeInstanceOf<ResourceGrantOutcome.Denied>()
        world.open(opening) shouldBe BusinessOpenOutcome.Refused
        world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_GRANT)
        val denied = AuthorizeOutcome.Return(world.app.redirect, OauthError.ACCESS_DENIED, BusinessPeopleWorld.STATE)
        world.callback(waiting, world.signedIn(person)) shouldBe denied
    }

    /**
     * The rows of a sign-in at another site are made by the same issuer on an address of that site, under every normal
     * constraint. Everything in them equals what is registered and what is asked, so only the site itself can refuse.
     */
    @Test
    fun `an application registered on another site gets nothing at any step`() {
        val world = BusinessPeopleWorld(rig)
        val pair = world.entries.pair("elsewhere", origin = "https://app.other-site.test")
        val away = SignInApp(pair.client.id, pair.origin, pair.redirect)
        val there = world.replicaAt("https://dp.other-site.test")
        val person = world.linked(world.app, away)
        world.assign(person.principalId, BusinessScope.BUSINESS)

        fun code() =
            world
                .callback(
                    world.begin(away, there),
                    world.signedIn(person),
                    replica = there,
                ).shouldBeInstanceOf<AuthorizeOutcome.Code>()
                .code

        fun opening() = world.exchange(world.codeRequest(code(), away), there).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
        val attempt = world.begin(away, there)
        val code = code()
        val opening = opening()
        val opened = world.open(opening(), pair.origin, replica = there).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        world.verify(opened, origin = pair.origin, replica = there).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        val before = openedSignIns(world)
        val contacted = world.upstream.exchanges.get()
        val here = world.replicaA
        val answers = mutableListOf<Any>()
        val reasons =
            reasonsDuring {
                answers += world.authorize(world.authorizeRequest(away))
                answers += world.callback(attempt, world.signedIn(person))
                answers += world.exchange(world.codeRequest(code, away))
                answers += world.open(opening, pair.origin)
                answers += world.verify(opened, origin = pair.origin)
            }
        assertSoftly {
            answers shouldBe
                listOf(
                    AuthorizeOutcome.Local(OauthError.INVALID_REQUEST),
                    AuthorizeOutcome.Local(OauthError.INVALID_REQUEST),
                    TokenOutcome.Refused(OauthError.INVALID_CLIENT),
                    BusinessOpenOutcome.Refused,
                    BrowserSessionVerdict.Denied(OTHER_SITE),
                )
            reasons shouldBe List(answers.size) { OTHER_SITE }
            withClue("the provider was not contacted, and nothing was made or spent") {
                world.upstream.exchanges.get() shouldBe contacted
                openedSignIns(world) shouldBe before
                world.count("oauth_codes", "client_id = '${away.clientId}' AND state = 'ISSUED'") shouldBe 1
                world.count("opening_grants", "client_id = '${away.clientId}' AND consumed_at IS NULL") shouldBe 1
            }
            withClue("nobody pays for it and no answer names its origin") {
                here.payer(away) shouldBe ClientBudget.Unknown
                here.issuer.signIn.openingClient(opening) shouldBe ClientBudget.Unknown
                here.issuer.signIn.origin(pair.origin) shouldBe OriginStanding.UNKNOWN
                here.issuer.signIn.providers(away.clientId, EntryWorld.AUDIENCE) shouldBe ProvidersOutcome.Refused
            }
        }
        withClue("the issuer on that site serves the same rows, and this one serves its own application") {
            there.payer(away) shouldBe ClientBudget.Registered(away.clientId, pair.origin)
            there.issuer.signIn.openingClient(opening) shouldBe ClientBudget.Registered(away.clientId, pair.origin)
            there.issuer.signIn.origin(pair.origin) shouldBe OriginStanding.REGISTERED
            world.exchange(world.codeRequest(code, away), there).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.open(opening, pair.origin, replica = there).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
            here.payer(world.app) shouldBe ClientBudget.Registered(world.app.clientId, world.app.origin)
            world.verify(world.session(person)).shouldBeInstanceOf<BrowserSessionVerdict.Active>()
        }
    }

    @Test
    fun `what was issued for an application's earlier origin is worth nothing after it moved`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val code = world.code(person)
        val opening = world.opening(person)
        withClue("the siblings of both are taken while the application is where it was") { world.session(person) }
        world.replicaA.issuer.signIn
            .openingClient(opening) shouldBe ClientBudget.Registered(world.app.clientId, world.app.origin)

        val moved = world.moveApp("https://moved.example.test")
        rig.text("SELECT browser_origin FROM business_auth.clients WHERE id = ?", moved.clientId) shouldBe moved.origin
        world.count("client_entries", "client_id = '${moved.clientId}' AND status = 'ACTIVE'") shouldBe 1
        world.replicaA.issuer.signIn
            .openingClient(opening) shouldBe ClientBudget.Unknown
        val reasons =
            reasonsDuring {
                world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_REQUEST)
                world.open(opening) shouldBe BusinessOpenOutcome.Refused
            }
        reasons shouldBe listOf("origin_mismatch", "registration_moved")
        world.count("oauth_codes", "state = 'ISSUED'") shouldBe 1
        world.count("opening_grants", "consumed_at IS NULL") shouldBe 1
        withClue("a sign-in at the new origin opens from the new origin") {
            val fresh = world.exchange(world.codeRequest(world.code(person, moved), moved)).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.open(fresh.accessToken, requireNotNull(moved.origin)).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
        }
    }

    @Test
    fun `a registration read elsewhere refuses a live entry's code and opening before either is spent`() {
        val world = BusinessPeopleWorld(rig)
        val person = world.member()
        val code = world.code(person)
        val opening = world.opening(person)
        val waiting = world.begin()
        val contacted = world.upstream.exchanges.get()
        world.registration.origin = "https://moved.example.test"
        val reasons =
            reasonsDuring {
                world.callback(waiting, world.signedIn(person)) shouldBe AuthorizeOutcome.Local(OauthError.INVALID_REQUEST)
                world.exchange(world.codeRequest(code)) shouldBe TokenOutcome.Refused(OauthError.INVALID_REQUEST)
                world.open(opening) shouldBe BusinessOpenOutcome.Refused
            }
        reasons shouldBe listOf("registration_moved", "origin_mismatch", "registration_moved")
        world.upstream.exchanges.get() shouldBe contacted
        world.replicaA.issuer.signIn
            .openingClient(opening) shouldBe ClientBudget.Unknown
        world.registration.origin = null
        withClue("the same three with the registration where it was") {
            world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.open(opening).shouldBeInstanceOf<BusinessOpenOutcome.Opened>()
            world.callback(waiting, world.signedIn(person)).shouldBeInstanceOf<AuthorizeOutcome.Code>()
        }
        withClue("a registration that moves while the provider answers issues no code") {
            val late = world.begin()
            val codes = world.count("oauth_codes")
            world.upstream.onVerify = { world.registration.origin = "https://moved.example.test" }
            val refused =
                reasonsDuring {
                    world.callback(late, world.signedIn(person)) shouldBe
                        atReturn(world, OauthError.ACCESS_DENIED, BusinessPeopleWorld.STATE)
                }
            refused shouldBe listOf("registration_moved")
            world.count("oauth_codes") shouldBe codes
        }
    }

    private fun change(
        sql: String,
        argument: Any,
    ) {
        rig.bed.migrator.update(sql, argument)
    }

    private fun activity(): String? =
        rig.bed.migrator.queryForObject(
            "SELECT string_agg(last_activity_at::text, ',') FROM business_auth.sessions WHERE entry_id IS NOT NULL",
            String::class.java,
        )

    private fun BusinessPeopleWorld.grant(session: VerifiedBusinessSession): ResourceGrantOutcome =
        replicaB.issuer.resourceGrants.issue(session)

    private fun BusinessPeopleWorld.verifyGrant(token: String): BusinessGrantVerdict =
        replicaA.issuer.grantVerifier.verify(token, EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY)

    /** A live session of [person] with one resource grant. */
    private fun BusinessPeopleWorld.granted(person: LinkedPerson): Pair<VerifiedBusinessSession, String> {
        val session = verify(session(person)).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        return session to grant(session).shouldBeInstanceOf<ResourceGrantOutcome.Active>().grant.accessToken
    }

    /** Who pays for a token request of [app]. */
    private fun BusinessIssuerReplica.payer(app: SignInApp): ClientBudget =
        issuer.oauth.clientBudget(app.clientId, null, ClientEndpoint.TOKEN)

    private companion object {
        const val OTHER_SITE = "origin_not_same_site"
        const val ADMISSION = "SELECT id FROM business_auth.client_admissions WHERE principal_id = ?"
    }
}
