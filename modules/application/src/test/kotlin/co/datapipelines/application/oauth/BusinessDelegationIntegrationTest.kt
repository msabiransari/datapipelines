package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.transition.StoredOauthClosures
import co.datapipelines.auth.oauth.BusinessConsentFamilyRepository
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.DelegationPickup
import co.datapipelines.authorization.DelegationPreparation
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.ResourceGrantOutcome
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * A person hands one confirmed operation to one backend from their Business session (#1239 §A.2 for #1296;
 * client-administration R4): pickup, exchange, use and withdrawal across two replicas. What ends a delegation is proven
 * separately.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessDelegationIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a confirmed operation reaches its backend, for its person, and names nothing else`() {
        val world = BusinessDelegationWorld(rig)
        val subject = world.subject()
        subject.generation shouldBe 1
        world.claims(subject.subjectToken).audience shouldBe listOf(SystemOauthWorld.ENDPOINTS.token)
        val issued = world.exchange(subject.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>()
        issued.exchanged shouldBe true
        issued.clientId shouldBe world.backend.id
        issued.scope shouldBe "business"
        val claims = world.claims(issued.accessToken)
        claims.audience shouldBe listOf(BusinessDelegationWorld.AUDIENCE)
        claims.getStringClaim("client_id") shouldBe world.backend.id.toString()
        claims.subject shouldBe world.person.principalId.toString()
        withClue("never longer than the subject token") { (claims.expirationTime.toInstant() > subject.expiresAt) shouldBe false }
        val grant = world.verify(issued.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant
        grant.subjectPrincipalId shouldBe world.person.principalId
        withClue("the application it was confirmed in, beside the backend that uses it") {
            grant.clientId shouldBe world.people.app.clientId
            grant.delegation.shouldNotBeNull().delegationClientId shouldBe world.backend.id
        }
        grant.delegation?.operation shouldBe BusinessDelegationWorld.OPERATION
        grant.delegation?.authorizationId shouldBe world.consent.authorizationId
        grant.selection.assignmentId shouldBe world.consent.assignmentId
        grant.session?.sid shouldBe world.session.sid
    }

    @Test
    fun `a delegated token is no person's token and a person's token is no delegated one`() {
        val world = BusinessDelegationWorld(rig)
        val delegated = world.exchanged(world.subject().subjectToken)
        world.verify(delegated, mode = BusinessBearerMode.ORDINARY) shouldBe BusinessGrantVerdict.Denied("bearer_mode_mismatch")
        world.verify(delegated, audience = EntryWorld.AUDIENCE).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(world.ordinary(), EntryWorld.AUDIENCE) shouldBe BusinessGrantVerdict.Denied("bearer_mode_mismatch")
    }

    @Test
    fun `only a subject token is exchanged and it opens no resource itself`() {
        val world = BusinessDelegationWorld(rig)
        world.exchange(world.ordinary()) shouldBe BusinessDelegationWorld.REFUSED
        world.exchange("not-a-token") shouldBe BusinessDelegationWorld.REFUSED
        val subject = world.subject().subjectToken
        world.verify(subject).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(subject, SystemOauthWorld.ENDPOINTS.token) shouldBe BusinessGrantVerdict.Denied("subject_token_opens_no_resource")
        val delegated = world.exchanged(subject)
        withClue("what an exchange returned is not exchanged again") {
            world.exchange(delegated) shouldBe BusinessDelegationWorld.REFUSED
        }
    }

    @Test
    fun `a new pickup replaces the old generation everywhere and extends nothing`() {
        val world = BusinessDelegationWorld(rig)
        val first = world.subject()
        val old = world.exchanged(first.subjectToken)
        val second = world.subject()
        second.generation shouldBe 2
        second.tokenId shouldNotBe first.tokenId
        second.familyId shouldBe first.familyId
        world.exchange(first.subjectToken) shouldBe BusinessDelegationWorld.REFUSED
        world.verify(old).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(world.exchanged(second.subjectToken)).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        val family = world.family()
        family.expiresAt shouldBe world.consent.expiresAt
        family.generation shouldBe 2
        family.subjectTokenId shouldBe second.tokenId
    }

    @Test
    fun `a generation is issued once and anything refused leaves no trace of it`() {
        val world = BusinessDelegationWorld(rig)
        val current = world.subject()
        val grants = world.people.count("oauth_grants")
        world.pickup(generation = 1) shouldBe DelegationSubjectOutcome.Conflict("generation_moved")
        world.pickup(generation = 3) shouldBe DelegationSubjectOutcome.Conflict("generation_moved")
        withClue("the caller's own failure takes the new token and the new generation back with it") {
            runCatching { world.pickup(inside = { error("the caller fails") }) }.isFailure shouldBe true
            world.consents.live[world.consent.authorizationId] = world.consent
        }
        world.family().generation shouldBe 1
        world.people.count("oauth_grants") shouldBe grants
        world.exchange(current.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>()
    }

    @Test
    fun `a pickup outside its caller's transaction issues nothing`() {
        val world = BusinessDelegationWorld(rig)
        world.consents.live[world.consent.authorizationId] = world.consent
        val digest = Digest32.of(ByteArray(Digest32.BYTE_LENGTH))
        val pickup = DelegationPickup(UUID.randomUUID(), digest, world.session, world.consent, world.prepared())
        world.people.replicaA.issuer.delegationSubjects
            .issueOrReplace(pickup)
            .shouldBeInstanceOf<DelegationSubjectOutcome.Unavailable>()
        world.family().generation shouldBe 0
    }

    @Test
    fun `a confirmation is picked up only from the session that gave it`() {
        val world = BusinessDelegationWorld(rig)
        val again = world.verified(world.people.session(world.person))
        val another = world.verified(world.people.session(world.people.member()))
        world.pickup(of = again) shouldBe DelegationSubjectOutcome.Denied("confirmed_in_another_session")
        world.pickup(of = another) shouldBe DelegationSubjectOutcome.Denied("confirmed_in_another_session")
        world.pickup(of = again, prepared = world.prepared()) shouldBe DelegationSubjectOutcome.Denied("prepared_for_another_session")
        val ready = world.prepared()
        world.sql("UPDATE business_auth.sessions SET context_revision = context_revision + 1 WHERE sid = ?", world.session.sid)
        world.pickup(prepared = ready) shouldBe DelegationSubjectOutcome.Conflict("session_moved")
        world.prepare() shouldBe DelegationPreparation.Conflict("session_moved")
    }

    @Test
    fun `an approval for another scope than the session's gives nothing`() {
        val world = BusinessDelegationWorld(rig)
        world.people.biz.multiTenant(world.people.entries.admin)
        val tenant = world.people.biz.tenant(world.people.entries.admin)
        val narrower = world.backend(scope = BusinessScope.tenant(tenant))
        world.pickup(generation = 1, named = world.confirm(narrower)) shouldBe DelegationSubjectOutcome.Denied("operation_outside_scope")
    }

    @Test
    fun `another backend, another key and a service get nothing from a subject token`() {
        val world = BusinessDelegationWorld(rig)
        val subject = world.subject().subjectToken
        val invalid = TokenOutcome.Refused(OauthError.INVALID_CLIENT)
        val otherKey = RSAKeyGenerator(2048).keyID(BusinessDelegationWorld.KID).generate()
        val other = world.backend(otherKey)
        world.exchange(subject, world.assertion(other.id, otherKey)) shouldBe BusinessDelegationWorld.REFUSED
        world.exchange(subject, world.assertion(key = otherKey)) shouldBe invalid
        world.exchange(subject, clientId = other.id) shouldBe invalid
        withClue("a delegation backend is not a service") {
            val asService = TokenRequest.ClientCredentials(null, world.assertion(), BusinessDelegationWorld.AUDIENCE, null, null)
            world.people.exchange(asService) shouldBe invalid
        }
        withClue("an assertion works once, whatever it was refused for") {
            val once = world.assertion()
            world.exchange("not-a-token", once) shouldBe BusinessDelegationWorld.REFUSED
            world.exchange(subject, once) shouldBe invalid
        }
        world.exchange(subject, resource = EntryWorld.AUDIENCE) shouldBe TokenOutcome.Refused(OauthError.INVALID_TARGET)
        world.exchange(subject, workspaceId = UUID.randomUUID()) shouldBe TokenOutcome.Refused(OauthError.INVALID_REQUEST)
        world.exchange(subject, scope = "tenant") shouldBe TokenOutcome.Refused(OauthError.INVALID_SCOPE)
        world.exchange(subject, scope = "business", clientId = world.backend.id).shouldBeInstanceOf<TokenOutcome.Issued>()
    }

    @Test
    fun `no application ends a person's confirmation by revoking its token`() {
        val world = BusinessDelegationWorld(rig)
        val subject = world.subject().subjectToken
        val delegated = world.exchanged(subject)
        val oauth = world.people.replicaA.issuer.oauth
        val refused = RevokeOutcome.Refused(OauthError.UNSUPPORTED_TOKEN_TYPE)
        val asBackend = world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke)
        oauth.revoke(RevokeRequest(delegated, null, asBackend), "corr") shouldBe refused
        withClue("the application itself holds only the subject token") {
            oauth.revoke(RevokeRequest(subject, world.people.app.clientId, null), "corr") shouldBe refused
        }
        world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
    }

    @Test
    fun `a person withdraws exactly one confirmation, before or after its first pickup`() {
        val world = BusinessDelegationWorld(rig)
        val ordinary = world.ordinary()
        world.withdraw { it.copy(subjectId = world.owner) } shouldBe DelegationWithdrawalOutcome.Unknown
        world.withdraw { it.copy(authorizationRevision = 2) } shouldBe DelegationWithdrawalOutcome.Unknown
        world.withdraw { it.copy(authorizationId = UUID.randomUUID()) } shouldBe DelegationWithdrawalOutcome.Unknown
        val delegated = world.exchanged(world.subject().subjectToken)
        val unused = world.confirm()
        world.withdraw { it.copy(authorizationId = unused.authorizationId) } shouldBe DelegationWithdrawalOutcome.Ended
        world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        world.pickup(generation = 1, named = unused) shouldBe DelegationSubjectOutcome.Denied("confirmation_over")
        val consent = world.family().id
        repeat(2) { world.withdraw() shouldBe DelegationWithdrawalOutcome.Ended }
        StoredOauthClosures.businessFamily(rig.bed.migrator, "consent", consent.toString())
        withClue("the family alone ends it, whatever the confirmation's registry still says") {
            world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        }
        world.verify(ordinary, EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
    }

    private fun BusinessDelegationWorld.family() =
        BusinessConsentFamilyRepository(NamedParameterJdbcTemplate(rig.bed.dataSource)).find(consent.authorizationId).shouldNotBeNull()

    /** The person's own resource token from the same session. */
    private fun BusinessDelegationWorld.ordinary(): String =
        people.replicaA.issuer.resourceGrants
            .issue(session)
            .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
            .grant.accessToken
}
