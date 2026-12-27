package co.datapipelines.auth.oauth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Duration
import java.util.UUID

/**
 * Revocation receipts, what they close, and the purge of what is over, on real PostgreSQL under the runtime login (#1239
 * §A.4): a receipt settles only once it names every target and each of them is settled.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class OauthReceiptStoresIntegrationTest {
    private val f by lazy { IssuerStoreFixture("issuer_receipt_stores_1239") }
    private val receipts by lazy { OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM) }

    private fun open(
        trigger: OauthTrigger,
        origin: OauthOrigin,
        key: String = UUID.randomUUID().toString(),
    ): OauthReceiptRow =
        f.inTransaction {
            receipts.openOrLock(
                NewOauthReceipt(UUID.randomUUID(), trigger, OpaqueSecrets.codeDigest(key), OpaqueSecrets.codeDigest("d"), origin, "test"),
            )
        }

    private fun revocation(key: String = UUID.randomUUID().toString()) =
        open(OauthTrigger.TOKEN_REVOKE, OauthOrigin("client", clientId = f.browser, subjectId = f.member), key)

    private fun closureOf(signIn: SignInPin) =
        open(OauthTrigger.SIGN_IN_CLOSURE, OauthOrigin("member", subjectId = f.member, ceremonyId = signIn.ceremonyId))

    /** A transition of the write fences in [state]. */
    private fun transition(state: String): UUID =
        UUID.randomUUID().also { id ->
            val ended = if (state == "pending") "NULL" else "clock_timestamp()"
            f.owner.update(
                """
                INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, caller_id, client_id,
                    subject_id, action, namespace, scope, target_ref, target_pins_json, original_proof_digest, proof_kind,
                    proof_digest, proof_expires_at, expected_revision, pending_revision, active_revision, state, created_at,
                    completed_at)
                VALUES (?, sha256(?::text::bytea), sha256('d'), 'human', 's', 'c', 's', 'access.reduce', 'system', 'system', 't',
                    '{"v": 1, "action": "access.reduce"}', sha256('o'), 'admin', sha256((?::text || 'p')::bytea),
                    clock_timestamp() + INTERVAL '1 minute', 1, 2, 1, '$state', now(), $ended)
                """.trimIndent(),
                id,
                id,
                id,
            )
        }

    private fun settle(transition: UUID) =
        f.owner.update(
            "UPDATE public.write_transitions SET state = 'failed', completed_at = clock_timestamp() WHERE transition_id = ?",
            transition,
        )

    @Test
    fun `a repeated command joins its receipt`() {
        val first = revocation("same")
        val again = revocation("same")
        again.id shouldBe first.id
        receipts.find(first.id)?.origin shouldBe OauthOrigin("client", clientId = f.browser, subjectId = f.member)
        receipts.findByCommandKey(OpaqueSecrets.codeDigest("same"))?.id shouldBe first.id
        receipts.findByCommandKey(OpaqueSecrets.codeDigest("other")).shouldBeNull()
        first.state shouldBe OauthRevocationRepository.STATE_PENDING
    }

    @Test
    fun `a receipt settles only when it is sealed and each of its targets is settled`() {
        val grant = f.memberGrant(f.signIn())
        val receipt = revocation()
        val transition = transition("pending")
        receipts.attachTarget(receipt.id, OauthTargetKind.CODE_CHILD, "${grant.familyId}", 1, transition)
        f.families.hasUnsettledClosure(grant.familyId) shouldBe true
        f.inTransaction { receipts.reconcile(receipt.id) } shouldBe false
        settle(transition)
        // Every target it names so far is settled, but it may still name more.
        f.inTransaction { receipts.reconcile(receipt.id) } shouldBe false
        receipts.targetsOf(receipt.id).map { it.settled } shouldContainExactly listOf(true)
        receipts.seal(receipt.id) shouldBe 1
        receipts.seal(receipt.id) shouldBe 0
        f.inTransaction { receipts.reconcile(receipt.id) } shouldBe true
        receipts.find(receipt.id)?.state shouldBe OauthRevocationRepository.STATE_SETTLED
        f.families.hasUnsettledClosure(grant.familyId) shouldBe false
    }

    @Test
    fun `a receipt that names nothing settles empty, one with a target does not`() {
        val empty = revocation()
        receipts.settleEmpty(empty.id) shouldBe 1
        receipts.find(empty.id)?.sealed shouldBe true
        val held = revocation()
        receipts.attachTarget(held.id, OauthTargetKind.SERVICE, "${UUID.randomUUID()}", 1, transition("pending"))
        receipts.settleEmpty(held.id) shouldBe 0
    }

    @Test
    fun `a due receipt has one holder and comes back after a delay`() {
        val receipt = revocation()
        val lease = receipts.lease(1, Duration.ofMinutes(1), receipt.id).single()
        lease.receiptId shouldBe receipt.id
        receipts.lease(1, Duration.ofMinutes(1), receipt.id).shouldBeEmpty()
        receipts.release(lease.copy(leaseId = UUID.randomUUID()), Duration.ofSeconds(1), Duration.ofMinutes(1)) shouldBe 0
        receipts.release(lease, Duration.ofMinutes(1), Duration.ofMinutes(5)) shouldBe 1
        // Not due yet for the worker, but a caller waiting for exactly this one may take it.
        receipts.lease(100, Duration.ofMinutes(1)).map { it.receiptId }.contains(receipt.id) shouldBe false
        receipts.lease(1, Duration.ofMinutes(1), receipt.id).single().receiptId shouldBe receipt.id
    }

    @Test
    fun `a sign-in closure finds every family and authority of that sign-in and no other`() {
        val signIn = f.signIn()
        val grant = f.memberGrant(signIn)
        val authority = f.authority(signIn)
        f.memberGrant(f.signIn())
        val receipt = closureOf(signIn)
        val found = receipts.unattachedTargets(receipt, 10)
        found.map { it.kind to it.id } shouldContainExactlyInAnyOrder
            listOf(OauthTargetKind.CODE_CHILD to "${grant.familyId}", OauthTargetKind.ORIGIN_AUTHORITY to "${authority.id}")
        receipts.attachTarget(receipt.id, OauthTargetKind.CODE_CHILD, "${grant.familyId}", 1, transition("pending"))
        receipts.unattachedTargets(receipt, 10).map { it.kind } shouldContainExactly listOf(OauthTargetKind.ORIGIN_AUTHORITY)
    }

    @Test
    fun `a factor change reaches the sign-ins of its epoch and before, a withdrawal reaches one authority`() {
        val old = f.signIn(epoch = 7)
        val current = f.signIn(epoch = 8)
        val reached = f.authority(old)
        val kept = f.authority(current)
        val reset = open(OauthTrigger.FACTOR_RESET, OauthOrigin("member", subjectId = f.member, retiredFactorEpoch = 7))
        val ids = receipts.unattachedTargets(reset, 1_000).map { it.id }
        ids.contains("${reached.id}") shouldBe true
        ids.contains("${kept.id}") shouldBe false
        val withdrawal = open(OauthTrigger.ACTION_WITHDRAWAL, OauthOrigin("member", subjectId = f.member, authorityId = kept.id))
        receipts.unattachedTargets(withdrawal, 10).map { it.id } shouldContainExactly listOf("${kept.id}")
        receipts.unattachedTargets(revocation(), 10).shouldBeEmpty()
    }

    @Test
    fun `closing a family revokes its grants once and keeps the first cause`() {
        val grant = f.memberGrant(f.signIn())
        val family = receipts.closable(OauthTargetKind.CODE_CHILD, "${grant.familyId}").shouldNotBeNull()
        family.open shouldBe true
        family.subjectId shouldBe f.member
        receipts.closable(OauthTargetKind.SERVICE, "${grant.familyId}").shouldBeNull()
        receipts.closeFamily(grant.familyId, "token_revoked") shouldBe 1
        receipts.closeFamily(grant.familyId, "code_replayed") shouldBe 0
        val stored = f.grants.find(grant.id).shouldNotBeNull()
        stored.active shouldBe false
        stored.familyOpen shouldBe false
        f.count("public.oauth_families", "id = '${grant.familyId}' AND close_cause = 'token_revoked'") shouldBe 1
    }

    @Test
    fun `signing keys and authorities are closable by their own names, and only System has authorities`() {
        val signer = f.signer()
        receipts.closable(OauthTargetKind.SIGNING_KEY, signer.kid)?.open shouldBe true
        val authority = f.authority(f.signIn())
        receipts.closable(OauthTargetKind.ORIGIN_AUTHORITY, "${authority.id}")?.clientId shouldBe f.browser
        val business = OauthRevocationRepository(f.jdbc, OauthSide.BUSINESS)
        business.closable(OauthTargetKind.ORIGIN_AUTHORITY, "${authority.id}").shouldBeNull()
        business.closable(OauthTargetKind.SIGNING_KEY, signer.kid).shouldBeNull()
        shouldThrow<IllegalArgumentException> { business.endAuthority(authority.id, "sign_in_closed") }
    }

    @Test
    fun `the purge removes a finished lineage child first and keeps what a write or an open receipt needs`() {
        val finished = f.signIn()
        val old = f.memberGrant(finished)
        val proof = f.memberGrant(f.signIn())
        OauthWriteProvenanceRepository(f.jdbc, OauthSide.SYSTEM)
            .insert(OauthWriteProvenance(UUID.randomUUID(), proof.id, OpaqueSecrets.codeDigest("pins")))
        val awaited = f.memberGrant(f.signIn())
        receipts.attachTarget(revocation().id, OauthTargetKind.CODE_CHILD, "${awaited.familyId}", 1, transition("pending"))
        val kept = listOf(proof, awaited)
        (kept + old).forEach { f.age("oauth_grants", it.id, "31 days", "issued_at") }
        (kept + old).forEach { f.age("oauth_families", it.familyId, "31 days") }
        f.spentAssertions.consumeAssertion(f.service, OpaqueSecrets.assertionDigest("spent"), f.attempts.primaryNow().plusSeconds(1))
        f.owner.update(
            "UPDATE public.oauth_assertion_ids SET consumed_at = now() - INTERVAL '2 minutes', expires_at = now() - INTERVAL '1 minute'",
        )

        val removed = OauthRetentionPurge(f.jdbc).purgeOnce()

        removed["assertion_ids"] shouldBe 1
        removed["grants"] shouldBe 1
        f.grants.find(old.id).shouldBeNull()
        kept.forEach { f.grants.find(it.id).shouldNotBeNull() }
        // The code still names the family it minted, so the family waits for the code's own horizon.
        f.count("public.oauth_families", "id = '${old.familyId}'") shouldBe 1
        f.age("oauth_codes", requireNotNull(old.codeId), "31 days")
        OauthRetentionPurge(f.jdbc).purgeOnce()["families"] shouldBe 1
        kept.forEach { f.count("public.oauth_families", "id = '${it.familyId}'") shouldBe 1 }
        shouldThrow<IllegalArgumentException> { OauthRetentionPurge(f.jdbc, evidence = Duration.ofHours(1)) }
        shouldThrow<IllegalArgumentException> { OauthRetentionPurge(f.jdbc, batchSize = 0) }
    }
}
