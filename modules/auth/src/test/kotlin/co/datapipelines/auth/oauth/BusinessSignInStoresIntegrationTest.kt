package co.datapipelines.auth.oauth

import co.datapipelines.auth.business.BusinessAuthSchema
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The rows one Business sign-in leaves behind (#1239 §A.2), under the runtime login: attempt, code, opening grant, sealed
 * proofs, session, bearers and page proof. Foreign keys are dropped here only; whom a row names is the application's concern.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessSignInStoresIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("business_sign_in_stores_1239") }
    private val owner get() = schema.migrator
    private val jdbc by lazy { NamedParameterJdbcTemplate(schema.runtime) }
    private val transactions by lazy { TransactionTemplate(DataSourceTransactionManager(requireNotNull(schema.runtime.dataSource))) }
    private val attempts by lazy { BusinessAttemptRepository(jdbc) }
    private val codes by lazy { BusinessCodeRepository(jdbc) }
    private val openings by lazy { BusinessOpeningRepository(jdbc) }
    private val proofs by lazy { BusinessSignInProofRepository(jdbc) }
    private val sessions by lazy { BusinessProtocolSessionRepository(jdbc) }

    @BeforeAll
    fun dropForeignKeys() {
        listOf(
            "oauth_attempts",
            "oauth_codes",
            "oauth_families",
            "oauth_sign_in_proofs",
            "opening_grants",
            "sessions",
            "session_bearers",
            "page_proofs",
        ).forEach { table ->
            owner
                .queryForList(
                    "SELECT conname FROM pg_constraint WHERE conrelid = 'business_auth.$table'::regclass AND contype = 'f'",
                    String::class.java,
                ).forEach { owner.execute("ALTER TABLE business_auth.$table DROP CONSTRAINT $it") }
        }
    }

    @Test
    fun `an attempt is found by its upstream state and spent once`() {
        val made = attempt()
        val found = attempts.findByUpstreamState(made.upstreamStateDigest).shouldNotBeNull()
        found.request shouldBe made.request
        found.epochs shouldBe made.epochs
        found.pending shouldBe true
        found.consumedAt.shouldBeNull()
        found.expiresAt shouldBe made.expiresAt
        listOf(found.browserDigest, found.stateSealed, found.upstreamSealed).map { it.toList() } shouldBe
            listOf(made.browserDigest, made.stateSealed, made.upstreamSealed).map { it.toList() }
        attempts.findByUpstreamState(digest()).shouldBeNull()

        listOf(attempts.complete(made.id, RECORD), attempts.refuse(made.id)) shouldBe listOf(true, false)
        val spent = attempts.findByBrowser(made.browserDigest).shouldNotBeNull()
        listOf(spent.id, spent.state, spent.pending) shouldBe listOf(made.id, "CONSUMED", false)
        val refused = attempt()
        listOf(attempts.refuse(refused.id), attempts.complete(refused.id, RECORD)) shouldBe listOf(true, false)
        attempts.find(refused.id)?.let { listOf(it.state, it.verifiedSealed) } shouldBe listOf("REFUSED", null)
        listOf(made.toString(), found.toString()).forEach { it shouldNotContain made.request.codeChallenge.shouldNotBeNull() }
    }

    @Test
    fun `a completed attempt holds what its callback verified until that is taken once`() {
        val made = attempt()
        attempts.find(made.id)?.verifiedSealed.shouldBeNull()
        attempts.complete(made.id, RECORD) shouldBe true
        requireNotNull(transactions.execute { attempts.findForUpdate(made.id) })
            .verifiedSealed
            ?.toList() shouldBe RECORD.sealed.toList()
        listOf(attempts.eraseVerified(made.id), attempts.eraseVerified(made.id)) shouldBe listOf(true, false)
        attempts.find(made.id)?.let { listOf(it.state, it.verifiedSealed) } shouldBe listOf("CONSUMED", null)
    }

    @Test
    fun `a link attempt has its four pins and no challenge, and its intent starts one only`() {
        val pin = BusinessLinkPin(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), 3)
        val made = newAttempt(link = pin)
        attempts.insert(made) shouldBe true
        attempts.find(made.id)?.let { listOf(it.link, it.request.codeChallenge) } shouldBe listOf(pin, null)
        attempts.insert(newAttempt(link = pin)) shouldBe false
        attempts.insert(newAttempt(link = pin.copy(intentId = UUID.randomUUID()))) shouldBe true
    }

    @Test
    fun `an expired attempt is never spent`() {
        val made = attempt()
        age("oauth_attempts", made.id)
        attempts.find(made.id)?.pending shouldBe false
        attempts.complete(made.id, RECORD) shouldBe false
    }

    @Test
    fun `a code keeps the exact link or the sealed evidence and is spent once`() {
        val linked = BusinessCodeHolder.Linked(UUID.randomUUID(), UUID.randomUUID(), 3)
        val made = code(linked)
        val found = codes.findByDigest(made.codeDigest).shouldNotBeNull()
        found.holder shouldBe linked
        found.request shouldBe made.attempt.request
        found.attemptId shouldBe made.attempt.id
        found.epochs shouldBe made.attempt.epochs
        listOf(found.current, found.state == OauthCodeState.ISSUED) shouldBe listOf(true, true)
        val family = UUID.randomUUID()
        listOf(codes.consume(made.id, family), codes.consume(made.id, UUID.randomUUID())) shouldBe listOf(true, false)
        val spent = requireNotNull(transactions.execute { codes.findForUpdate(made.id) })
        listOf(spent.state, spent.mintedFamilyId) shouldBe listOf(OauthCodeState.CONSUMED, family)

        val unbound = BusinessCodeHolder.Unbound(UUID.randomUUID())
        codes.find(code(unbound).id)?.holder shouldBe unbound
        listOf(made.toString(), found.toString()).forEach { it shouldNotContain linked.principalId.toString() }
        shouldThrow<DataIntegrityViolationException> { code(unbound, attempt(origin = null)) }
    }

    @Test
    fun `an expired code mints nothing`() {
        val made = code(BusinessCodeHolder.Linked(UUID.randomUUID(), UUID.randomUUID(), 1))
        age("oauth_codes", made.id)
        codes.find(made.id)?.current shouldBe false
        codes.consume(made.id, UUID.randomUUID()) shouldBe false
    }

    @Test
    fun `an opening grant opens one session within its minute`() {
        val used = opening(UUID.randomUUID())
        val stored = openings.findByDigest(used.second).shouldNotBeNull()
        stored.row shouldBe used.first
        stored.usable shouldBe true
        stored.toString() shouldNotContain used.first.origin
        val sid = UUID.randomUUID()
        listOf(openings.consume(used.first.id, sid), openings.consume(used.first.id, UUID.randomUUID())) shouldBe listOf(true, false)
        openings.findByDigest(used.second)?.usable shouldBe false

        val blocked = opening(null)
        openings
            .findByDigest(blocked.second)
            ?.row
            ?.principalId
            .shouldBeNull()
        openings.consume(blocked.first.id, null) shouldBe true
        val late = opening(UUID.randomUUID())
        age("opening_grants", late.first.id)
        openings.consume(late.first.id, UUID.randomUUID()) shouldBe false
        openings.findByDigest(digest()).shouldBeNull()
        val now = now()
        shouldThrow<DataIntegrityViolationException> { opening(null, now, now.plusSeconds(61)) }
    }

    @Test
    fun `onboarding and link proofs are used once and a status proof is only read`() {
        val onboarding = proof("managed_onboarding")
        val link = linkProof()
        listOf(onboarding, link).forEach { (row, digest) ->
            val stored = proofs.findByDigest(digest).shouldNotBeNull()
            stored.row shouldBe row
            stored.usable shouldBe true
            stored.toString() shouldNotContain row.clientId.toString()
            listOf(proofs.consume(row.id), proofs.consume(row.id)) shouldBe listOf(true, false)
            proofs.find(row.id)?.let { listOf(it.usable, it.evidenceSealed) } shouldBe listOf(false, null)
        }
        val status =
            proof("transition_status") {
                copy(principalId = UUID.randomUUID(), identityLinkId = UUID.randomUUID(), transitionId = UUID.randomUUID())
            }
        proofs.consume(status.first.id) shouldBe false
        proofs.find(status.first.id)?.usable shouldBe true
        age("oauth_sign_in_proofs", status.first.id)
        proofs.find(status.first.id)?.usable shouldBe false
        val late = proof("managed_onboarding")
        age("oauth_sign_in_proofs", late.first.id)
        proofs.consume(late.first.id) shouldBe false
    }

    @Test
    fun `a link attempt and its intent give one proof and other purposes are not counted`() {
        val (first, _) = linkProof()
        proofs.hasLinkProof(first.attemptId, UUID.randomUUID()) shouldBe true
        proofs.hasLinkProof(UUID.randomUUID(), first.intentId.shouldNotBeNull()) shouldBe true
        proofs.hasLinkProof(UUID.randomUUID(), UUID.randomUUID()) shouldBe false
        val sameAttempt = linkProof { copy(attemptId = first.attemptId) }
        val sameIntent = linkProof { copy(intentId = first.intentId) }
        listOf(sameAttempt, sameIntent).forEach { proofs.find(it.first.id).shouldBeNull() }
        val onboarding = proof("managed_onboarding") { copy(attemptId = first.attemptId) }
        proofs.find(onboarding.first.id)?.usable shouldBe true
    }

    @Test
    fun `a proof that names what another purpose needs is refused by the store`() {
        shouldThrow<DataIntegrityViolationException> { proof("managed_onboarding") { copy(transitionId = UUID.randomUUID()) } }
        shouldThrow<DataIntegrityViolationException> { proof("identity_link") }
        shouldThrow<DataIntegrityViolationException> { proof("transition_status") { copy(principalId = UUID.randomUUID()) } }
        shouldThrow<DataIntegrityViolationException> { proof("managed_onboarding") { copy(expiresAt = createdAt.plusSeconds(301)) } }
    }

    @Test
    fun `every state a session can open in reads back as written`() {
        val person = UUID.randomUUID()
        val link = UUID.randomUUID()
        val base = session("UNBOUND").copy(evidenceProofId = UUID.randomUUID())
        val known = session("NO_ACCESS").copy(subjectPrincipalId = person, identityLinkId = link)
        val rows =
            listOf(
                base,
                known,
                known.copy(sid = UUID.randomUUID(), state = "CHOOSING"),
                known.copy(sid = UUID.randomUUID(), state = "ACTIVE", selectedAssignmentId = UUID.randomUUID()),
                known.copy(
                    sid = UUID.randomUUID(),
                    state = "ACTING",
                    selectedAssignmentId = UUID.randomUUID(),
                    actorPrincipalId = UUID.randomUUID(),
                ),
            )
        rows.forEach { row ->
            val locator = digest()
            sessions.insert(row, locator)
            val stored = sessions.findByLocator(locator).shouldNotBeNull()
            stored shouldBe StoredProtocolSession(row, live = true, lastActivityAt = row.createdAt, selectedTenantId = null)
            transactions.execute { sessions.findForShare(row.sid) } shouldBe stored
            transactions.execute { sessions.findForUpdate(row.sid) } shouldBe stored
        }
        val native = rows[3].copy(sid = UUID.randomUUID(), origin = null)
        sessions.insert(native, null)
        sessions.find(native.sid)?.row shouldBe native
        shouldThrow<DataIntegrityViolationException> { sessions.insert(base.copy(sid = UUID.randomUUID()), null) }
        shouldThrow<DataIntegrityViolationException> {
            sessions.insert(known.copy(sid = UUID.randomUUID(), state = "ACTIVE"), digest())
        }
    }

    @Test
    fun `a session is live only inside its idle time its absolute end and an open state`() {
        fun opened() = active().also { sessions.insert(it, digest()) }.sid

        fun live(sid: UUID) = sessions.find(sid)?.live
        val idle = opened()
        owner.update("UPDATE business_auth.sessions SET last_activity_at = now() - INTERVAL '29 minutes' WHERE sid = ?", idle)
        live(idle) shouldBe true
        owner.update("UPDATE business_auth.sessions SET last_activity_at = now() - INTERVAL '31 minutes' WHERE sid = ?", idle)
        live(idle) shouldBe false
        val over = opened()
        owner.update(
            "UPDATE business_auth.sessions SET created_at = now() - INTERVAL '2 hours', expires_at = now() - INTERVAL '1 second' " +
                "WHERE sid = ?",
            over,
        )
        live(over) shouldBe false
        val ended = opened()
        owner.update("UPDATE business_auth.sessions SET state = 'ENDED', ended_at = now() WHERE sid = ?", ended)
        live(ended) shouldBe false
    }

    @Test
    fun `a session made by an administrative command is never a protocol session`() {
        val sid = UUID.randomUUID()
        owner.update(
            "INSERT INTO business_auth.sessions (sid, client_id, subject_principal_id, subject_kind, session_revision, " +
                "context_revision, restore_epoch, state, expires_at) " +
                "VALUES (?, gen_random_uuid(), gen_random_uuid(), 'human', 1, 1, 1, 'ACTIVE', now() + INTERVAL '1 hour')",
            sid,
        )
        sessions.find(sid).shouldBeNull()
    }

    @Test
    fun `a session keeps its newest bearers and drops the oldest`() {
        val row = active().also { sessions.insert(it, digest()) }
        val bearer = SessionBearerRow(row.sid, row.clientId, 1, 1, 1)
        val start = now().minusSeconds(60)
        val digests =
            (0..SessionLimits.MAX_BEARERS).map { index ->
                digest().also { sessions.addBearer(bearer, it, start.plusMillis(index.toLong()), start.plusSeconds(600)) }
            }
        sessions.findBearer(digests.first()).shouldBeNull()
        digests.drop(1).forEach { sessions.findBearer(it) shouldBe bearer }
        val expired = digest()
        sessions.addBearer(bearer, expired, start.minusSeconds(60), start)
        sessions.findBearer(expired).shouldBeNull()
        sessions.findBearer(digests.last()) shouldBe bearer
    }

    @Test
    fun `a session has one live page proof and the earlier one ends with it`() {
        val row = active().also { sessions.insert(it, digest()) }
        sessions.livePageProof(row.sid).shouldBeNull()
        listOf(1L, 2L).forEach { revision ->
            sessions.replacePageProof(row, SealedPageProof(UUID.randomUUID(), revision, byteArrayOf(revision.toByte())), digest(), 1, now())
            val live = sessions.livePageProof(row.sid).shouldNotBeNull()
            live.contextRevision shouldBe revision
            live.sealed.toList() shouldBe listOf(revision.toByte())
        }
        owner.queryForObject(
            "SELECT count(*) FROM business_auth.page_proofs WHERE session_id = ? AND state = 'CLOSED'",
            Int::class.java,
            row.sid,
        ) shouldBe 1
    }

    @Test
    fun `an ended session takes its family and its credentials with it`() {
        val row = active().also { sessions.insert(it, digest()) }
        sessions.openFamily(row.sid).shouldBeNull()
        val family = family(row.sid)
        sessions.openFamily(row.sid) shouldBe family
        val bearer = digest()
        sessions.addBearer(SessionBearerRow(row.sid, row.clientId, 1, 1, 1), bearer, now(), now().plusSeconds(600))
        listOf(sessions.end(row.sid), sessions.end(row.sid)) shouldBe listOf(true, false)
        sessions.find(row.sid)?.live shouldBe false
        sessions.findBearer(bearer).shouldBeNull()
        sessions.openFamily(row.sid).shouldBeNull()
        owner.queryForObject("SELECT close_cause FROM business_auth.oauth_families WHERE id = ?", String::class.java, family) shouldBe
            "session_closed"
    }

    @Test
    fun `a withheld session keeps its revisions and names the transition it waits for`() {
        val row = active().also { sessions.insert(it, digest()) }
        val initiator = row.subjectPrincipalId.shouldNotBeNull()
        sessions.blockingTransition(row.sid, initiator, null).shouldBeNull()
        listOf(sessions.markPending(row.sid), sessions.markPending(row.sid)) shouldBe listOf(true, false)
        val held = sessions.find(row.sid).shouldNotBeNull()
        held.row shouldBe row.copy(state = "PENDING_TRANSITION")
        val transition = logout(row.sid, initiator)
        sessions.blockingTransition(row.sid, initiator, null) shouldBe transition
        sessions.blockingTransition(row.sid, initiator, transition) shouldBe transition
        sessions.blockingTransition(row.sid, initiator, UUID.randomUUID()).shouldBeNull()
        sessions.blockingTransition(row.sid, UUID.randomUUID(), transition).shouldBeNull()
        sessions.blockingTransition(UUID.randomUUID(), initiator, null).shouldBeNull()
        sessions.findByTransition(transition)?.row?.sid shouldBe row.sid
        sessions.findByTransition(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `a session that ends takes the unspent evidence it was opened with and no other`() {
        val (own, used, foreign) = List(3) { proof("managed_onboarding").first.id }
        proofs.consume(used) shouldBe true
        val consumedAt = consumedAt(used)
        val rows = listOf(own, used).map { session("UNBOUND").copy(evidenceProofId = it) }
        rows.forEach { sessions.insert(it, digest()) }
        rows.map { sessions.end(it.sid) } shouldBe listOf(true, true)
        val state = "SELECT state FROM business_auth.oauth_sign_in_proofs WHERE id = ?"
        listOf(own, used, foreign).map { owner.queryForObject(state, String::class.java, it) } shouldBe
            listOf("CLOSED", "CONSUMED", "ISSUED")
        proofs.find(own)?.evidenceSealed.shouldBeNull()
        proofs.find(foreign)?.evidenceSealed.shouldNotBeNull()
        consumedAt(used) shouldBe consumedAt
    }

    private fun consumedAt(proofId: UUID): Instant? =
        owner
            .queryForObject(
                "SELECT consumed_at FROM business_auth.oauth_sign_in_proofs WHERE id = ?",
                java.sql.Timestamp::class.java,
                proofId,
            )?.toInstant()

    @Test
    fun `the purge takes what is over for a day and leaves what still counts`() {
        val row = active().also { sessions.insert(it, digest()) }
        val bearer = SessionBearerRow(row.sid, row.clientId, 1, 1, 1)
        val day = Duration.ofHours(25)
        val old = digest()
        sessions.addBearer(bearer, old, now().minus(day).minusSeconds(60), now().minus(day))
        val live = digest()
        sessions.addBearer(bearer, live, now(), now().plusSeconds(60))
        val attempt = attempt()
        owner.update(
            "UPDATE business_auth.oauth_attempts SET created_at = created_at - INTERVAL '26 hours', " +
                "expires_at = expires_at - INTERVAL '26 hours' WHERE id = ?",
            attempt.id,
        )
        val removed = OauthRetentionPurge(jdbc, OauthSide.BUSINESS).purgeOnce()
        listOf(removed["session_bearers"], removed["attempts"]) shouldBe listOf(1, 1)
        attempts.find(attempt.id).shouldBeNull()
        sessions.findBearer(live) shouldBe bearer
    }

    private fun family(sid: UUID): UUID =
        UUID.randomUUID().also {
            owner.update(
                "INSERT INTO business_auth.oauth_families (id, kind, client_id, session_id, created_at, expires_at) " +
                    "VALUES (?, 'code_child', ?, ?, now(), now() + INTERVAL '1 hour')",
                it,
                UUID.randomUUID(),
                sid,
            )
        }

    private fun logout(
        sid: UUID,
        caller: UUID,
    ): UUID =
        UUID.randomUUID().also {
            owner.update(
                """
                INSERT INTO public.write_transitions (transition_id, command_id, command_digest, caller_kind, caller_id, client_id,
                    subject_id, sid, action, namespace, scope, target_ref, target_pins_json, original_proof_digest, proof_digest,
                    proof_expires_at, proof_kind, expected_revision, pending_revision, active_revision)
                VALUES (?, ?, ?, 'human', ?, 'client', ?, ?, 'session.logout', 'business', 'business', 'session',
                    '{"v": 1, "action": "session.logout"}', ?, ?, now() + INTERVAL '1 minute', 'browser', 1, 2, 1)
                """.trimIndent(),
                it,
                digest(),
                digest(),
                caller.toString(),
                caller.toString(),
                sid,
                digest(),
                digest(),
            )
        }

    @Test
    fun `each kind of opaque value has its own digest`() {
        val digests =
            listOf(
                OpaqueSecrets::upstreamStateDigest,
                OpaqueSecrets::openingDigest,
                OpaqueSecrets::sessionLocatorDigest,
                OpaqueSecrets::sessionBearerDigest,
                OpaqueSecrets::pageProofDigest,
                OpaqueSecrets::signInProofDigest,
            ).map { it("same-value").toList() }
        digests.toSet().size shouldBe digests.size
        digests.forEach { it.size shouldBe DIGEST_BYTES }
    }

    private fun attempt(origin: String? = ORIGIN): NewBusinessAttempt = newAttempt(origin).also { attempts.insert(it) shouldBe true }

    private fun newAttempt(
        origin: String? = ORIGIN,
        link: BusinessLinkPin? = null,
    ): NewBusinessAttempt {
        val now = now()
        val entry = BusinessEntryPin(UUID.randomUUID(), 2, UUID.randomUUID(), 3, UUID.randomUUID(), 4)
        return NewBusinessAttempt(
            id = UUID.randomUUID(),
            browserDigest = digest(),
            upstreamStateDigest = digest(),
            request =
                BusinessRequestPin(
                    clientId = UUID.randomUUID(),
                    clientRevision = 5,
                    resource = "https://api.example.test/entry",
                    redirectUri = "$ORIGIN/back",
                    origin = origin,
                    codeChallenge = "c".repeat(43).takeIf { link == null },
                    entry = entry,
                ),
            stateSealed = byteArrayOf(1),
            upstreamSealed = byteArrayOf(2),
            encryptionKeyVersion = 1,
            pinsJson = "{}",
            epochs = BusinessEpochPin(6, 7),
            createdAt = now,
            expiresAt = now.plusSeconds(600),
            link = link,
        )
    }

    private fun code(
        holder: BusinessCodeHolder,
        from: NewBusinessAttempt = attempt(),
    ): NewBusinessCode {
        val now = now()
        val stored = attempts.find(from.id).shouldNotBeNull()
        return NewBusinessCode(UUID.randomUUID(), digest(), stored, holder, "{}", now, now.plusSeconds(60)).also(codes::insert)
    }

    private fun opening(
        principal: UUID?,
        from: Instant = now(),
        until: Instant = from.plusSeconds(60),
    ): Pair<OpeningGrantRow, ByteArray> {
        val ids = List(4) { UUID.randomUUID() }
        val row = OpeningGrantRow(ids[0], ids[1], ids[2], ids[3], ORIGIN, "https://api.example.test/entry", principal, 1, from, until)
        return (row to digest()).also { (stored, digest) -> openings.insert(stored, digest, digest()) }
    }

    private fun linkProof(change: SignInProofRow.() -> SignInProofRow = { this }): Pair<SignInProofRow, ByteArray> =
        proof("identity_link") {
            copy(
                principalId = UUID.randomUUID(),
                intentId = UUID.randomUUID(),
                sessionId = UUID.randomUUID(),
                sessionRevision = 4,
            ).change()
        }

    private fun proof(
        purpose: String,
        change: SignInProofRow.() -> SignInProofRow = { this },
    ): Pair<SignInProofRow, ByteArray> {
        val now = now()
        val row =
            SignInProofRow(
                id = UUID.randomUUID(),
                purpose = purpose,
                clientId = UUID.randomUUID(),
                origin = ORIGIN,
                providerId = UUID.randomUUID(),
                providerRevision = 1,
                attemptId = UUID.randomUUID(),
                principalId = null,
                identityLinkId = null,
                intentId = null,
                sessionId = null,
                sessionRevision = null,
                transitionId = null,
                epochs = BusinessEpochPin(1, 1),
                createdAt = now,
                expiresAt = now.plusSeconds(300),
            ).change()
        val digest = digest()
        proofs.insert(row, SignInProofSecrets(digest, digest(), byteArrayOf(9), 1))
        return row to digest
    }

    private fun active() =
        session("ACTIVE").copy(
            subjectPrincipalId = UUID.randomUUID(),
            identityLinkId = UUID.randomUUID(),
            selectedAssignmentId = UUID.randomUUID(),
        )

    private fun session(state: String): ProtocolSessionRow {
        val now = now()
        return ProtocolSessionRow(
            sid = UUID.randomUUID(),
            clientId = UUID.randomUUID(),
            state = state,
            subjectPrincipalId = null,
            actorPrincipalId = null,
            selectedAssignmentId = null,
            origin = ORIGIN,
            entryId = UUID.randomUUID(),
            identityLinkId = null,
            evidenceProofId = null,
            pinsJson = "{\"v\": 1}",
            sessionRevision = 1,
            contextRevision = 1,
            restoreEpoch = 1,
            createdAt = now,
            expiresAt = now + Duration.ofHours(1),
        )
    }

    /** Moves a row an hour back without touching the length of its life. */
    private fun age(
        table: String,
        id: UUID,
    ) = owner.update(
        "UPDATE business_auth.$table SET created_at = created_at - INTERVAL '1 hour', expires_at = expires_at - INTERVAL '1 hour' " +
            "WHERE id = ?",
        id,
    )

    private fun now(): Instant = requireNotNull(owner.queryForObject("SELECT now()", java.sql.Timestamp::class.java)).toInstant()

    private fun digest(): ByteArray = OpaqueSecrets.openingDigest(UUID.randomUUID().toString())

    private companion object {
        const val ORIGIN = "https://app.example.test"
        const val DIGEST_BYTES = 32
        val RECORD = SealedCallback(byteArrayOf(5, 6, 7), 1)
    }
}
