package co.datapipelines.auth.oauth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.BadSqlGrammarException
import java.util.UUID

/**
 * The rows of one System authorization, from the attempt to the grant, on real PostgreSQL under the runtime login (#1239
 * §A.1, §A.2): each is spent once, found only by a digest, and judged on the primary's clock.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemGrantStoresIntegrationTest {
    private val f by lazy { IssuerStoreFixture("issuer_grant_stores_1239") }

    @Test
    fun `an attempt is found by its locator only and reads back as it was stored`() {
        val (locator, stored) = f.attempt()
        val found = f.attempts.findByLocator(OpaqueSecrets.locatorDigest(locator)).shouldNotBeNull()
        found.id shouldBe stored.id
        found.purpose shouldBe OauthPurpose.ORDINARY
        found.clientId shouldBe f.browser
        found.redirectUri shouldBe IssuerStoreFixture.REDIRECT
        found.origin shouldBe IssuerStoreFixture.ORIGIN
        found.entryId shouldBe f.entry
        found.workspaceId.shouldBeNull()
        found.signIn.shouldBeNull()
        found.pending shouldBe true
        f.attempts.findByLocator(OpaqueSecrets.locatorDigest(OpaqueSecrets.generate())).shouldBeNull()
        found.toString() shouldNotContain IssuerStoreFixture.REDIRECT
        stored.toString() shouldNotContain IssuerStoreFixture.REDIRECT
    }

    @Test
    fun `an attempt follows its browser's login and takes a member once`() {
        val (locator, _) = f.attempt()
        val digest = OpaqueSecrets.locatorDigest(locator)
        val (first, second, third) = List(3) { UUID.randomUUID() }
        f.attempts.bindLogin(digest, first) shouldBe true
        f.attempts.bindLogin(digest, second) shouldBe true
        // The replaced login no longer reaches it, a continued one does.
        f.attempts.completeLogin(first, f.signIn()) shouldBe false
        f.attempts.moveLogin(second, third) shouldBe true
        val signIn = f.signIn()
        f.attempts.completeLogin(third, signIn) shouldBe true
        f.attempts.completeLogin(third, f.signIn()) shouldBe false
        f.attempts.bindLogin(digest, first) shouldBe false
        f.attempts.findByLocator(digest)?.signIn shouldBe signIn
    }

    @Test
    fun `an attempt is settled once and never after its end`() {
        val (_, used) = f.attempt()
        f.attempts.settle(used.id, consumed = true) shouldBe true
        f.attempts.settle(used.id, consumed = false) shouldBe false
        val (locator, late) = f.attempt()
        f.age("oauth_attempts", late.id, "1 hour")
        f.attempts.settle(late.id, consumed = true) shouldBe false
        f.attempts.findByLocator(OpaqueSecrets.locatorDigest(locator))?.pending shouldBe false
        f.attempts.bindLogin(OpaqueSecrets.locatorDigest(locator), UUID.randomUUID()) shouldBe false
    }

    @Test
    fun `a code is stored by digest, reads back whole and is spent on one family`() {
        val signIn = f.signIn()
        val code = f.code(signIn)
        code.signIn shouldBe signIn
        code.workspaceId shouldBe f.workspace
        code.admissionId shouldBe f.admission
        code.state shouldBe OauthCodeState.ISSUED
        code.current shouldBe true
        f.codes.findByDigest(OpaqueSecrets.codeDigest("${code.id}"))?.id shouldBe code.id
        f.codes.findByDigest(OpaqueSecrets.locatorDigest("${code.id}")).shouldBeNull()

        val family = UUID.randomUUID()
        val now = f.attempts.primaryNow()
        f.grants.insertFamily(family, SystemGrantType.AUTHORIZATION_CODE, f.browser, f.member, signIn, now, now.plusSeconds(60))
        f.codes.consume(code.id, family) shouldBe true
        f.codes.consume(code.id, family) shouldBe false
        val spent = f.inTransaction { f.codes.findForUpdate(code.id).shouldNotBeNull() }
        spent.state shouldBe OauthCodeState.CONSUMED
        spent.mintedFamilyId shouldBe family
        spent.toString() shouldNotContain IssuerStoreFixture.REDIRECT
    }

    @Test
    fun `an expired code is no longer current and cannot be spent`() {
        val code = f.code(f.signIn())
        f.age("oauth_codes", code.id, "1 hour")
        f.codes.find(code.id)?.current shouldBe false
        f.codes.consume(code.id, UUID.randomUUID()) shouldBe false
    }

    @Test
    fun `a member grant keeps its sign-in, entry and originating authority`() {
        val signIn = f.signIn()
        val row = f.memberGrant(signIn)
        val stored = f.grants.find(row.id).shouldNotBeNull()
        stored.row.copy(issuedAt = row.issuedAt, expiresAt = row.expiresAt) shouldBe row
        stored.usable shouldBe true
        stored.familyOpen shouldBe true
        f.families.findFamily(row.familyId)?.kind shouldBe OauthTargetKind.CODE_CHILD
        val authorities = f.inTransaction { f.grants.authoritiesOf(row.id) }
        authorities.map { it.action to it.live } shouldContainExactly listOf("dashboard.read" to true)
        f.inTransaction { f.grants.findForShare(row.id).shouldNotBeNull() }.revision shouldBe stored.revision
        f.grants.find(UUID.randomUUID()).shouldBeNull()
        f.families.findFamily(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `a grant past its end is active but no longer usable`() {
        val row = f.memberGrant(f.signIn())
        f.age("oauth_grants", row.id, "1 hour", created = "issued_at")
        val stored = f.grants.find(row.id).shouldNotBeNull()
        stored.active shouldBe true
        stored.usable shouldBe false
    }

    @Test
    fun `one sign-in has one originating authority per tuple and an ended one stays ended`() {
        val signIn = f.signIn()
        val first = f.authority(signIn)
        f.authority(signIn).id shouldBe first.id
        f.authority(f.signIn()).id shouldNotBe first.id
        f.authority(signIn, "dashboard.execute").id shouldNotBe first.id
        val receipts = OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM)
        receipts.endAuthority(first.id, "member_withdrawal") shouldBe 1
        receipts.endAuthority(first.id, "member_withdrawal") shouldBe 0
        val again = f.authority(signIn)
        again.id shouldBe first.id
        again.live shouldBe false
    }

    @Test
    fun `a service grant has no sign-in, and the database refuses one that claims it`() {
        val now = f.attempts.primaryNow()
        val family = UUID.randomUUID()
        f.grants.insertFamily(family, SystemGrantType.CLIENT_CREDENTIALS, f.service, f.serviceUser, null, now, now.plusSeconds(900))
        val admission = UUID.randomUUID()
        f.owner.update(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope) VALUES (?, ?, ?, 'system')",
            admission,
            f.service,
            f.serviceUser,
        )
        val row =
            SystemGrantRow(
                id = UUID.randomUUID(),
                type = SystemGrantType.CLIENT_CREDENTIALS,
                familyId = family,
                codeId = null,
                clientId = f.service,
                clientIncarnation = 1,
                ownerUserId = f.member,
                ownerEpoch = 1,
                subjectUserId = f.serviceUser,
                audience = IssuerStoreFixture.RESOURCE,
                scope = "system",
                workspaceId = null,
                role = null,
                admissionId = admission,
                admissionRevision = 1,
                entry = null,
                clientKid = f.serviceKey.keyID,
                signingKeyId = f.signer().id,
                pinsJson = "{}",
                authorizationEpoch = 1,
                issuedAt = now,
                expiresAt = now.plusSeconds(900),
            )
        f.grants.insertGrant(row, emptyList())
        f.grants
            .find(row.id)
            .shouldNotBeNull()
            .row.entry
            .shouldBeNull()
        f.credentials.findAdmissionForShare(admission)?.scope shouldBe "system"
        val claimed = row.copy(id = UUID.randomUUID(), entry = GrantEntryPin(f.signIn(), f.entry, IssuerStoreFixture.PROVIDER))
        shouldThrow<DataIntegrityViolationException> { f.grants.insertGrant(claimed, emptyList()) }
    }

    @Test
    fun `a service key is exact, and every person and place is judged as it stands now`() {
        val c = f.credentials
        c.findServiceKey(f.service, "service-key")?.usable shouldBe true
        c.findServiceKeyForShare(f.service, "service-key")?.publicJwkJson.shouldNotBeNull()
        c.findServiceKey(f.service, "another").shouldBeNull()
        c.findServiceKey(f.browser, "service-key").shouldBeNull()
        c.findServiceForShare(f.service) shouldBe ClientServiceRow(f.serviceUser, 1, true)
        c.findServiceForShare(f.browser).shouldBeNull()
        c.isActiveHumanForShare(f.member) shouldBe true
        c.isActiveHumanForShare(f.serviceUser) shouldBe false
        c.isMemberForShare(f.workspace, f.member) shouldBe true
        c.isMemberForShare(f.workspace, f.serviceUser) shouldBe false
        c.isActiveWorkspaceForShare(f.workspace) shouldBe true
        c.isActiveWorkspaceForShare(UUID.randomUUID()) shouldBe false
        c.owesPasswordChangeForShare(f.member) shouldBe false
        // An account that cannot be read is treated as one that owes the change.
        c.owesPasswordChangeForShare(UUID.randomUUID()) shouldBe true
        val admission = c.findAdmissionForShare(f.admission).shouldNotBeNull()
        admission.active shouldBe true
        admission.roleCeiling shouldBe "author"
    }

    @Test
    fun `an assertion id is spent once per client and never after its end`() {
        val c = f.credentials
        val jti = OpaqueSecrets.assertionDigest("one")
        val end = f.attempts.primaryNow().plusSeconds(60)
        f.spentAssertions.consumeAssertion(f.service, jti, end) shouldBe true
        f.spentAssertions.consumeAssertion(f.service, jti, end) shouldBe false
        f.spentAssertions.consumeAssertion(f.browser, jti, end) shouldBe true
        f.spentAssertions.consumeAssertion(f.service, OpaqueSecrets.assertionDigest("late"), end.minusSeconds(120)) shouldBe false
    }

    @Test
    fun `the provenance of a write is written once on its own side and the runtime login cannot change it`() {
        val grant = f.memberGrant(f.signIn())
        val provenance = OauthWriteProvenanceRepository(f.jdbc, OauthSide.SYSTEM)
        val decision = UUID.randomUUID()
        provenance.insert(OauthWriteProvenance(decision, grant.id, OpaqueSecrets.codeDigest("pins")))
        provenance.find(decision)?.grantId shouldBe grant.id
        OauthWriteProvenanceRepository(f.jdbc, OauthSide.BUSINESS).find(decision).shouldBeNull()
        shouldThrow<DataIntegrityViolationException> {
            provenance.insert(OauthWriteProvenance(decision, grant.id, OpaqueSecrets.codeDigest("other")))
        }
        val change = "UPDATE public.oauth_write_provenance SET pins_digest = sha256('x') WHERE decision_id = :id"
        shouldThrow<BadSqlGrammarException> { f.jdbc.update(change, mapOf("id" to decision)) }
    }

    @Test
    fun `purposes and grant types have one wire form each`() {
        OauthPurpose.entries.map { OauthPurpose.fromWire(it.wire) } shouldContainExactly OauthPurpose.entries
        shouldThrow<IllegalArgumentException> { OauthPurpose.fromWire("pickup") }
        shouldThrow<IllegalArgumentException> { SystemGrantType.fromWire("implicit") }
        SystemGrantType.entries.map { SystemGrantType.fromWire(it.wire) } shouldContainExactly SystemGrantType.entries
    }
}
