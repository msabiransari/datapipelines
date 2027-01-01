package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignOutEvidence
import co.datapipelines.auth.oauth.SystemSignOut
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * One server-side sign-in per completed management sign-in, on real PostgreSQL (#1239 §A.1, §A.4): the cookie follows it, a
 * logout ends every copy of that cookie and no other device's, and a factor change ends every sign-in of the old epoch.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SystemSignInIntegrationTest {
    private lateinit var fx: ProviderPinFixture

    @BeforeAll
    fun open() {
        fx = ProviderPinFixture("system_sign_in_1239", poolSize = 4)
    }

    @AfterAll
    fun close() = fx.close()

    private class Device(
        val cookie: String,
        val principal: AuthenticatedPrincipal,
    ) {
        val signIn: UUID = checkNotNull(principal.ceremonyId) { "a new session names its sign-in" }
        val evidence = SignOutEvidence(signIn, principal.userId)
    }

    /** A real password sign-in of [member] through the challenge, as one more device. */
    private fun signIn(member: User): Device {
        val raw = fx.mfa.beginPrimaryLogin(member, LoginMethod.PWD, "local").rawToken
        return device(verified(fx.completeChallenge(raw, member.id)))
    }

    private fun device(cookie: String) = Device(cookie, fx.present(cookie).principal.shouldNotBeNull())

    private fun verified(result: MfaService.VerifyResult): String =
        result.shouldBeInstanceOf<MfaService.VerifyResult.Verified>().session.jwt

    private fun row(signIn: UUID): Map<String, Any?> =
        fx.owner.queryForMap("SELECT * FROM public.oauth_system_ceremonies WHERE id = ?", signIn)

    private fun receipt(id: Any?): Map<String, Any?> = fx.owner.queryForMap("SELECT * FROM public.oauth_revocations WHERE id = ?", id)

    private fun logoutAudits(member: UUID): Int =
        checkNotNull(
            fx.owner.queryForObject(
                "SELECT count(*) FROM public.audit_log WHERE event = 'auth.logout' AND user_id = ?",
                Int::class.java,
                member,
            ),
        )

    private fun refusedCode(cookie: String): String? =
        fx
            .present(cookie)
            .also { it.principal.shouldBeNull() }
            .error
            ?.code

    @Test
    fun `a completed sign-in is recorded with the cookie's own expiry, member, method and factor epoch`() {
        val member = fx.localMember()
        val device = signIn(member)

        val stored = row(device.signIn)
        stored["member_id"] shouldBe member.id
        stored["login_method"] shouldBe "pwd"
        stored["factor_epoch"] shouldBe 1
        stored["state"] shouldBe "LIVE"
        val expiresAt = (stored["expires_at"] as java.sql.Timestamp).toInstant()
        expiresAt shouldBe Instant.ofEpochMilli(checkNotNull(device.principal.sessionExpiresAtMillis))
        val lifetime = Duration.between((stored["created_at"] as java.sql.Timestamp).toInstant(), expiresAt)
        lifetime shouldBe Duration.ofHours(AuthProperties().jwt.ttlHours)
    }

    @Test
    fun `a cookie that names no sign-in must prove again, and the same member's recorded session is admitted`() {
        val member = fx.localMember()
        val now = Instant.now().epochSecond
        refusedCode(fx.jwt.issue(member, null, LoginMethod.PWD, now, 1, now)) shouldBe AuthErrorCodes.MFA_REQUIRED
        // Another member's live sign-in is no sign-in of this one.
        val other = signIn(fx.localMember())
        refusedCode(fx.jwt.issue(member, null, LoginMethod.PWD, now, 1, now, ceremonyId = other.signIn)) shouldBe
            AuthErrorCodes.SESSION_INVALID

        fx.present(fx.session(member, LoginMethod.PWD)).principal?.userId shouldBe member.id
    }

    @Test
    fun `a sign-in past its expiry ends the session although the row still says LIVE`() {
        val device = signIn(fx.localMember())
        fx.owner.update(
            "UPDATE public.oauth_system_ceremonies SET created_at = now() - INTERVAL '9 hours', expires_at = now() - INTERVAL '1 second' " +
                "WHERE id = ?",
            device.signIn,
        )
        row(device.signIn)["state"] shouldBe "LIVE"
        refusedCode(device.cookie) shouldBe AuthErrorCodes.SESSION_INVALID
    }

    @Test
    fun `a logout ends every copy of its cookie, keeps the second device, and a repeat joins the one receipt and audit row`() {
        val member = fx.localMember()
        val first = signIn(member)
        val second = signIn(member)
        first.signIn shouldNotBe second.signIn

        val ended = fx.signOut.end(first.evidence, "127.0.0.1", "test").shouldBeInstanceOf<SystemSignOut.Outcome.Ended>()
        refusedCode(first.cookie) shouldBe AuthErrorCodes.SESSION_INVALID
        fx.present(second.cookie).principal?.ceremonyId shouldBe second.signIn

        fx.signOut.end(first.evidence, "127.0.0.1", "test") shouldBe SystemSignOut.Outcome.Joined(ended.receiptId)
        logoutAudits(member.id) shouldBe 1
        val closed = row(first.signIn)
        closed["state"] shouldBe "CLOSED"
        closed["close_cause"] shouldBe "logout"
        closed["receipt_id"] shouldBe ended.receiptId
        // Nothing derived from it, so its receipt is already settled.
        val receipt = receipt(ended.receiptId)
        receipt["state"] shouldBe "SETTLED"
        receipt["trigger_kind"] shouldBe "sign_in_closure"
        receipt["ceremony_id"] shouldBe first.signIn
        row(second.signIn)["state"] shouldBe "LIVE"
    }

    @Test
    fun `two logouts of one cookie at the same time write one receipt and one audit row`() {
        val member = fx.localMember()
        val device = signIn(member)
        val start = CountDownLatch(1)
        val workers = Executors.newFixedThreadPool(2)
        try {
            val calls =
                List(2) {
                    workers.submit<SystemSignOut.Outcome> {
                        start.await(WAIT_SECONDS, TimeUnit.SECONDS)
                        fx.signOut.end(device.evidence, "127.0.0.1", "test")
                    }
                }
            start.countDown()
            val outcomes = calls.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
            outcomes.count { it is SystemSignOut.Outcome.Ended } shouldBe 1
            outcomes.count { it is SystemSignOut.Outcome.Joined } shouldBe 1
            outcomes.map { it.receiptId }.toSet().size shouldBe 1
        } finally {
            workers.shutdownNow()
        }
        logoutAudits(member.id) shouldBe 1
    }

    @Test
    fun `evidence of another member's sign-in ends nothing`() {
        val device = signIn(fx.localMember())
        val stranger = fx.localMember()
        fx.signOut.end(SignOutEvidence(device.signIn, stranger.id), null, null) shouldBe SystemSignOut.Outcome.Unknown
        row(device.signIn)["state"] shouldBe "LIVE"
        logoutAudits(stranger.id) shouldBe 0
    }

    @Test
    fun `a sign-in with a derived family leaves its receipt pending and retires its waiting attempt and unspent code`() {
        val member = fx.localMember()
        val device = signIn(member)
        val lineage = seedLineage(member.id, device.signIn)
        val (attempt, code) = seedPending(member.id, device.signIn)

        val ended = fx.signOut.end(device.evidence, null, null).shouldBeInstanceOf<SystemSignOut.Outcome.Ended>()

        refusedCode(device.cookie) shouldBe AuthErrorCodes.SESSION_INVALID
        receipt(ended.receiptId)["state"] shouldBe "PENDING"
        val family = fx.owner.queryForMap("SELECT state FROM public.oauth_families WHERE id = ?", lineage)
        // The worker closes the family through its fence; the sign-out itself only records that it is due.
        family["state"] shouldBe "OPEN"
        fx.owner.queryForMap("SELECT state FROM public.oauth_attempts WHERE id = ?", attempt)["state"] shouldBe "REFUSED"
        fx.owner.queryForMap("SELECT state FROM public.oauth_codes WHERE id = ?", code)["state"] shouldBe "CLOSED"
    }

    @Test
    fun `a same-factor step-up keeps the sign-in and its expiry, and another sign-in cannot answer it`() {
        val member = fx.localMember()
        val asking = signIn(member)
        val other = signIn(member)
        val step = fx.mfa.beginStepUpChallenge(asking.principal, null).rawToken

        fx.completeChallenge(step, member.id, other.principal) shouldBe MfaService.VerifyResult.MissingOrExpired
        val stepped = device(verified(fx.completeChallenge(step, member.id, asking.principal)))

        stepped.signIn shouldBe asking.signIn
        stepped.principal.sessionExpiresAtMillis shouldBe asking.principal.sessionExpiresAtMillis
        row(asking.signIn)["revision"] shouldBe 1L
    }

    @Test
    fun `a step-up whose sign-in ended while the code was being typed is refused`() {
        val member = fx.localMember()
        val device = signIn(member)
        val step = fx.mfa.beginStepUpChallenge(device.principal, null).rawToken
        fx.signOut.end(device.evidence, null, null)

        fx.completeChallenge(step, member.id, device.principal) shouldBe MfaService.VerifyResult.MissingOrExpired
    }

    @Test
    fun `replacing the factor ends every sign-in of the old epoch under one receipt and continues under a new one`() {
        val member = fx.localMember()
        val replacing = signIn(member)
        val other = signIn(member)

        val renewed = device(replaceFactor(member, replacing.principal))

        renewed.signIn shouldNotBe replacing.signIn
        row(renewed.signIn)["factor_epoch"] shouldBe 2
        listOf(replacing, other).forEach { old ->
            withClue(old.signIn) {
                row(old.signIn)["close_cause"] shouldBe "factor_replaced"
                // The old epoch answers first: that cookie's factor is gone.
                refusedCode(old.cookie) shouldBe AuthErrorCodes.MFA_REQUIRED
            }
        }
        val receipts = listOf(replacing, other).map { row(it.signIn)["receipt_id"] }.toSet()
        receipts.size shouldBe 1
        val receipt = receipt(receipts.single())
        receipt["trigger_kind"] shouldBe "factor_reset"
        receipt["origin_kind"] shouldBe "member"
        receipt["retired_factor_epoch"] shouldBe 1
        receipt["state"] shouldBe "SETTLED"
    }

    @Test
    fun `an assisted reset ends the sign-ins too and records who reset the factor`() {
        val origins =
            mapOf(
                MfaService.ISSUED_VIA_HOST_BOOTSTRAP to "host",
                MfaService.ISSUED_VIA_ADMIN_RECOVERY to "administrator",
            )
        origins.forEach { (via, origin) ->
            withClue(via) {
                val member = fx.localMember()
                val device = signIn(member)
                fx.mfa.recoverMember(member.id, actorUserId = null, issuedVia = via).shouldNotBeNull()

                val closed = row(device.signIn)
                closed["close_cause"] shouldBe "factor_reset"
                receipt(closed["receipt_id"])["origin_kind"] shouldBe origin
                refusedCode(device.cookie) shouldBe AuthErrorCodes.MFA_REQUIRED
            }
        }
    }

    @Test
    fun `a reset that rolls back leaves the sign-in live and no receipt`() {
        val member = fx.localMember()
        val device = signIn(member)
        val before = fx.owner.queryForObject("SELECT count(*) FROM public.oauth_revocations", Int::class.java)
        TransactionTemplate(checkNotNull(fx.transactions.transactionManager)).execute { status ->
            fx.mfa.recoverMember(member.id, actorUserId = null, issuedVia = MfaService.ISSUED_VIA_HOST_BOOTSTRAP)
            status.setRollbackOnly()
        }
        fx.owner.queryForObject("SELECT count(*) FROM public.oauth_revocations", Int::class.java) shouldBe before
        fx.present(device.cookie).principal?.ceremonyId shouldBe device.signIn
    }

    private fun replaceFactor(
        member: User,
        principal: AuthenticatedPrincipal,
    ): String {
        val started =
            fx.mfa
                .startReplacement(principal, fx.nextCode(member.id), "password-not-read", "127.0.0.1")
                .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()
        val code = TotpEngine.codeAt(started.display.manualSecret, Instant.now().epochSecond / TotpEngine.PERIOD_SECONDS)
        return verified(fx.mfa.verifyReplacement(principal, started.rawTxToken, code, "127.0.0.1"))
    }

    /** One open code family of [member] under [signIn], with the client it was issued to. */
    private fun seedLineage(
        member: UUID,
        signIn: UUID,
    ): UUID {
        val client = UUID.randomUUID()
        fx.owner.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                "owner_epoch) " +
                "VALUES (?, 'serving_browser', 'browser', 'App', 'https://dp.example/api/v1/data/w', 'https://app.example', " +
                "'[\"https://app.example/callback\"]'::jsonb, ?, 1)",
            client,
            member,
        )
        val family = UUID.randomUUID()
        fx.owner.update(
            "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, ceremony_id, factor_epoch, created_at, expires_at) " +
                "VALUES (?, 'code_child', ?, ?, ?, 1, now(), now() + INTERVAL '5 minutes')",
            family,
            client,
            member,
            signIn,
        )
        return family
    }

    /** A waiting attempt and an unspent code of [signIn]; their registry parents are not needed to retire them. */
    private fun seedPending(
        member: UUID,
        signIn: UUID,
    ): Pair<UUID, UUID> {
        val attempt = UUID.randomUUID()
        val code = UUID.randomUUID()
        fx.connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SET session_replication_role = replica")
                statement.execute(
                    """
                    INSERT INTO public.oauth_attempts (id, purpose, locator_digest, client_id, client_incarnation, resource,
                        redirect_uri, origin, state_sealed, encryption_key_version, code_challenge, provider_id, entry_id,
                        pins_json, member_id, ceremony_id, factor_epoch, authorization_epoch, created_at, expires_at)
                    VALUES ('$attempt', 'ordinary', sha256('$attempt'), gen_random_uuid(), 1, 'https://dp.example/api/v1/data/w',
                        'https://app.example/callback', 'https://app.example', '\\x01', 1, '$CHALLENGE', gen_random_uuid(),
                        gen_random_uuid(), '{}', '$member', '$signIn', 1, 1, now(), now() + INTERVAL '5 minutes')
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    INSERT INTO public.oauth_codes (id, code_digest, purpose, client_id, client_incarnation, resource, redirect_uri,
                        code_challenge, provider_id, entry_id, member_id, ceremony_id, factor_epoch, workspace_id, admission_id,
                        pins_json, authorization_epoch, created_at, expires_at)
                    VALUES ('$code', sha256('$code'), 'ordinary', gen_random_uuid(), 1, 'https://dp.example/api/v1/data/w',
                        'https://app.example/callback', '$CHALLENGE', gen_random_uuid(), gen_random_uuid(), '$member', '$signIn', 1,
                        gen_random_uuid(), gen_random_uuid(), '{}', 1, now(), now() + INTERVAL '60 seconds')
                    """.trimIndent(),
                )
            }
        }
        return attempt to code
    }

    private companion object {
        val CHALLENGE = "a".repeat(43)
        const val WAIT_SECONDS = 30L
    }
}
