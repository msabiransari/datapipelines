package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.auth.oauth.OauthError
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

    private companion object {
        const val ADMISSION = "SELECT id FROM business_auth.client_admissions WHERE principal_id = ?"
    }
}
