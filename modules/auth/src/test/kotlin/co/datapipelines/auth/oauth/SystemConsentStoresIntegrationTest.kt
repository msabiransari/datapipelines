package co.datapipelines.auth.oauth

import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The rows of one confirmed delegation on real PostgreSQL under the runtime login (#1239 §A.2): the confirmation's family,
 * its pickup attempt and code, the backend's key and the two grants of one generation.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemConsentStoresIntegrationTest {
    private val f by lazy { IssuerStoreFixture("issuer_consent_stores_1239") }
    private val confirmations by lazy { SystemConsentFamilyRepository(f.jdbc) }
    private val backend by lazy { f.client("serving_delegation", "delegation", null, "[]") }

    @Test
    fun `a family opens only under the live authority the member reviewed`() {
        val signIn = f.signIn()
        val authority = f.authority(signIn)
        val family = family(signIn, authority)
        val refused =
            mapOf(
                "another revision" to family(signIn, authority, revision = authority.revision + 1),
                "another member's sign-in" to family(f.signIn(), authority),
                "an end after the authority's own" to family(signIn, authority, seconds = 100_000),
            )
        refused.forEach { (name, other) -> withClue(name) { f.inTransaction { confirmations.open(other) } shouldBe false } }
        viewOf(authority) shouldBe 1
        f.inTransaction { confirmations.open(family) } shouldBe true
        viewOf(authority) shouldBe 2

        val stored = f.inTransaction { confirmations.findForUpdate(family.id).shouldNotBeNull() }
        stored.live shouldBe true
        stored.generation shouldBe 0
        stored.subjectTokenId.shouldBeNull()
        stored.signIn shouldBe signIn
        stored.authorizationId shouldBe family.authorizationId
        stored.backendClientId shouldBe backend
        stored.expiresAt shouldBe family.expiresAt
        shouldThrow<DataIntegrityViolationException> {
            f.inTransaction { confirmations.open(family(signIn, authority, authorization = family.authorizationId)) }
        }
    }

    @Test
    fun `the authority behind a family is read at its revision with the entry it came through`() {
        val signIn = f.signIn()
        val authority = f.authority(signIn)
        f.inTransaction { confirmations.originForShare(authority.id, authority.revision).shouldNotBeNull() }.live shouldBe true
        f.transactions.execute { confirmations.originForShare(authority.id, authority.revision + 1) }.shouldBeNull()
        confirmations.entryOfOrigin(authority.id) shouldBe f.entry
        confirmations.entryOfOrigin(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `each generation replaces the one before it and carries its own two grants`() {
        val signIn = f.signIn()
        val family = opened(signIn)
        val code = pickupCode(signIn, family)
        f.codes.consume(code.id, UUID.randomUUID()) shouldBe false
        f.codes.consumePickup(code.id) shouldBe true
        f.codes.consumePickup(code.id) shouldBe false

        val subject = subjectGrant(signIn, family, code)
        f.inTransaction { confirmations.advance(family.id, 0, subject.id) } shouldBe true
        withClue("a second pickup of the same generation loses") {
            f.inTransaction { confirmations.advance(family.id, 0, UUID.randomUUID()) } shouldBe false
        }
        val exchanged =
            subject.copy(
                id = UUID.randomUUID(),
                type = SystemGrantType.TOKEN_EXCHANGE,
                codeId = null,
                clientId = backend,
                audience = IssuerStoreFixture.RESOURCE,
                clientKid = KID,
                delegation = GrantDelegationPin(1, subject.id),
            )
        f.grants.insertGrant(exchanged, emptyList())
        val stored = f.grants.find(exchanged.id).shouldNotBeNull()
        stored.row.type shouldBe SystemGrantType.TOKEN_EXCHANGE
        stored.row.delegation shouldBe GrantDelegationPin(1, subject.id)
        stored.familyGeneration shouldBe 1
        f.grants
            .find(subject.id)
            .shouldNotBeNull()
            .row.delegation shouldBe GrantDelegationPin(1, null)
        f.inTransaction { confirmations.findForUpdate(family.id).shouldNotBeNull() }.subjectTokenId shouldBe subject.id
    }

    @Test
    fun `closing a confirmation's family changes what the member is shown, once`() {
        val signIn = f.signIn()
        val authority = f.authority(signIn)
        val family = family(signIn, authority)
        f.inTransaction { confirmations.open(family) } shouldBe true
        val before = viewOf(authority)
        val revocations = OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM)
        repeat(2) { f.transactions.executeWithoutResult { revocations.closeFamily(family.id, "member_withdrawal") } }
        viewOf(authority) shouldBe before + 1
        f.inTransaction { confirmations.findForUpdate(family.id).shouldNotBeNull() }.live shouldBe false
        f.inTransaction { confirmations.advance(family.id, 0, UUID.randomUUID()) } shouldBe false
    }

    @Test
    fun `a delegation key is found by its backend and name, and never as a service's key`() {
        val key = RSAKeyGenerator(2048).keyID(KID).generate()
        f.owner.update(
            "INSERT INTO public.oauth_system_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            backend,
            KID,
            key.toPublicJWK().toJSONString(),
        )
        f.credentials
            .findDelegationKey(backend, KID)
            .shouldNotBeNull()
            .usable shouldBe true
        f.inTransaction { f.credentials.findDelegationKeyForShare(backend, KID).shouldNotBeNull() }.revision shouldBe 1
        f.credentials.findServiceKey(backend, KID).shouldBeNull()
        f.credentials.findDelegationKey(f.service, f.serviceKey.keyID).shouldBeNull()
        f.owner.update(
            "UPDATE public.oauth_system_delegation_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE client_id = ?",
            backend,
        )
        f.credentials
            .findDelegationKey(backend, KID)
            .shouldNotBeNull()
            .usable shouldBe false
    }

    private fun viewOf(authority: OriginAuthorityRow): Int =
        requireNotNull(
            f.owner.queryForObject(
                "SELECT withdrawal_view_revision FROM public.oauth_system_origin_authorities WHERE id = ?",
                Int::class.java,
                authority.id,
            ),
        )

    private fun family(
        signIn: SignInPin,
        authority: OriginAuthorityRow,
        revision: Long = authority.revision,
        seconds: Long = 600,
        authorization: UUID = UUID.randomUUID(),
    ) = NewSystemConsentFamily(
        id = UUID.randomUUID(),
        authorizationId = authorization,
        authorizationRevision = 1,
        authorityId = authority.id,
        authorityRevision = revision,
        originClientId = f.browser,
        backendClientId = backend,
        signIn = signIn,
        expiresAt = Instant.now().plusSeconds(seconds).truncatedTo(ChronoUnit.MICROS),
    )

    private fun opened(signIn: SignInPin): NewSystemConsentFamily =
        family(signIn, f.authority(signIn)).also { check(f.inTransaction { confirmations.open(it) }) }

    private fun pickupCode(
        signIn: SignInPin,
        family: NewSystemConsentFamily,
    ): SystemCode {
        val locator = OpaqueSecrets.locatorDigest(OpaqueSecrets.generate())
        val now = f.attempts.primaryNow()
        val attempt =
            f.attempt().second.let { ordinary ->
                NewSystemAttempt(
                    id = UUID.randomUUID(),
                    purpose = OauthPurpose.SYSTEM_DELEGATION_PICKUP,
                    locatorDigest = locator,
                    clientId = ordinary.clientId,
                    clientIncarnation = 1,
                    resource = ordinary.resource,
                    redirectUri = ordinary.redirectUri,
                    origin = ordinary.origin,
                    stateSealed = ordinary.stateSealed,
                    encryptionKeyVersion = 1,
                    codeChallenge = ordinary.codeChallenge,
                    providerId = ordinary.providerId,
                    entryId = ordinary.entryId,
                    workspaceId = f.workspace,
                    pinsJson = "{\"v\": 1}",
                    authorizationEpoch = 1,
                    createdAt = now,
                    expiresAt = now.plusSeconds(600),
                    pickup = PickupBinding(signIn, "{\"kid\": \"$KID\"}"),
                )
            }
        f.attempts.insert(attempt)
        check(f.attempts.settle(attempt.id, consumed = true))
        val stored = requireNotNull(f.attempts.findByLocator(locator))
        stored.signIn shouldBe signIn
        val id = UUID.randomUUID()
        val end = now.plusSeconds(300)
        f.codes.insert(
            NewSystemCode(id, OpaqueSecrets.codeDigest("$id"), stored, signIn, f.workspace, f.admission, "{}", now, end, family.id),
        )
        return requireNotNull(f.codes.find(id)).also { it.consentFamilyId shouldBe family.id }
    }

    private fun subjectGrant(
        signIn: SignInPin,
        family: NewSystemConsentFamily,
        code: SystemCode,
    ): SystemGrantRow =
        f
            .memberGrant(signIn)
            .copy(
                id = UUID.randomUUID(),
                type = SystemGrantType.DELEGATION_SUBJECT,
                familyId = family.id,
                codeId = code.id,
                audience = "https://dp.example/oauth2/token",
                expiresAt = family.expiresAt,
                delegation = GrantDelegationPin(1, null),
            ).also { f.grants.insertGrant(it, emptyList()) }

    private companion object {
        const val KID = "backend-key-1"
    }
}
