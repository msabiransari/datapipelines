package co.datapipelines.application.oauth

import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.MfaFactorReset
import co.datapipelines.auth.MfaFactorResetHooksConfiguration
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.MfaService
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.OauthGrantReference
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.SystemGrantVerdict
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.time.Instant
import java.util.HexFormat
import java.util.UUID

/**
 * Everything a member's confirmation rests on ends the backend's use of it at once, at all four places it is asked: pickup,
 * redemption, exchange and use (#1239 §A.2; client-administration R4).
 */
class SystemDelegationEndingsIntegrationTest {
    /** #1239 round 3, A3: a sign-in without a code ends its delegation at a logout and at a reset, each in its own run. */
    @Test
    fun `a logout or a reset ends what a sign-in without a code delegated`() {
        val endings =
            listOf<Pair<String, (SystemDelegationWorld) -> Unit>>(
                "the member signs out" to { w -> w.base.signOut(w.signIn) },
                "the member's factor is reset" to { w -> w.reset() },
            )
        endings.forEach { (name, end) ->
            SystemDelegationWorld(withoutCode = true).use { world ->
                val code = world.pickupCode()
                val subject = world.subject().subjectToken
                val delegated = world.exchange(subject).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                withClue("before: $name") { world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
                end(world)
                withClue("after: $name") {
                    world.authorize().shouldBeInstanceOf<AuthorizeOutcome.Return>().error shouldBe OauthError.ACCESS_DENIED
                    world.token(world.redemption(code)) shouldBe SystemDelegationWorld.REFUSED
                    world.exchange(subject) shouldBe SystemDelegationWorld.REFUSED
                    (world.verify(delegated) is SystemGrantVerdict.Active) shouldBe false
                    world.base.count("oauth_system_ceremonies", "id = '${world.signIn.pin.ceremonyId}' AND state = 'CLOSED'") shouldBe 1
                }
            }
        }
    }

    /** The shipped assisted recovery of the member's factor, with the shipped hook list, in one transaction. */
    private fun SystemDelegationWorld.reset() {
        val jdbc = base.fixture.jdbc
        val hooks = MfaFactorResetHooksConfiguration().let { listOf(it.oauthFactorResetHook(it.systemSignInClosing(jdbc))) }
        val now = Instant.now()
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(UUID.randomUUID().toString().toByteArray()))
        TransactionTemplate(DataSourceTransactionManager(requireNotNull(jdbc.jdbcTemplate.dataSource))).executeWithoutResult {
            MfaFactorReset.executeInTransaction(
                repository = MfaRepository(jdbc),
                auditLogger = AuditLogger(jdbc, ObjectMapper()),
                resetHooks = hooks,
                targetMemberId = base.member,
                actorUserId = null,
                issuedVia = MfaService.ISSUED_VIA_ADMIN_RECOVERY,
                tokenDigest = digest,
                now = now,
                expiresAt = now.plusSeconds(RESET_SECONDS),
            )
        }
    }

    @Test
    fun `whatever a delegation stands on refuses its next step from the moment it ends`() {
        ENDINGS.forEach { (name, end) ->
            SystemDelegationWorld().use { world ->
                val code = world.pickupCode()
                val subject = world.subject().subjectToken
                val delegated = world.exchange(subject).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                withClue("before: $name") { world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Active>() }
                end(world)
                withClue("after: $name") {
                    world.authorize().shouldBeInstanceOf<AuthorizeOutcome.Return>().error shouldBe OauthError.ACCESS_DENIED
                    world.token(world.redemption(code)) shouldBe SystemDelegationWorld.REFUSED
                    world.exchange(subject) shouldBe TokenOutcome.Refused(refusedWith(name))
                    (world.verify(delegated) is SystemGrantVerdict.Active) shouldBe false
                }
                withClue("a run it already started may not go on after: $name") {
                    (world.original(delegated) is SystemGrantVerdict.Active) shouldBe false
                }
            }
        }
    }

    @Test
    fun `a withdrawal that meets an exchange ends whatever the exchange issued, in either order`() {
        listOf(true, false).forEach { exchangeFirst ->
            SystemDelegationWorld().use { world ->
                val subject = world.subject().subjectToken
                val exchange = "exchange" to { world.exchange(subject) as Any }
                val withdrawal = "withdrawal" to { world.withdraw() as Any }
                val requests = if (exchangeFirst) listOf(exchange, withdrawal) else listOf(withdrawal, exchange)
                val met =
                    RequestLockWatch(requireNotNull(world.base.owner.dataSource), world.base.owner, world.base.wire)
                        .queued("SELECT 1 FROM public.oauth_families WHERE id = '${world.consent.familyId}' FOR UPDATE", requests)
                met.seen.map { it.name } shouldBe requests.map { it.first }
                // The second meets the first at the family, or before it at the originating authority the first already holds.
                met.seen.first().table shouldBe "public.oauth_families"
                met.seen.map { it.behind } shouldBe listOf(RequestLockWatch.HOLDER, requests.first().first)
                withClue("exchange first: $exchangeFirst") {
                    met.results[if (exchangeFirst) 1 else 0] shouldBe DelegationWithdrawalOutcome.Ended
                    val exchanged = met.results[if (exchangeFirst) 0 else 1]
                    if (exchangeFirst) {
                        val child = exchanged.shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                        world.verify(child).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
                        world.children() shouldBe mapOf("REVOKED" to 1L)
                    } else {
                        exchanged shouldBe SystemDelegationWorld.REFUSED
                        world.children() shouldBe emptyMap()
                    }
                    world.base.count("oauth_families", "id = '${world.consent.familyId}' AND state = 'CLOSED'") shouldBe 1
                    withClue("the member's own token is another family") {
                        world.verify(world.memberBearer).shouldBeInstanceOf<SystemGrantVerdict.Active>()
                    }
                }
            }
        }
    }

    @Test
    fun `an expired credential lets its own run finish and starts nothing new`() {
        SystemDelegationWorld().use { world ->
            val delegated = world.delegated()
            world.base.owner.update(
                "UPDATE public.oauth_grants SET issued_at = now() - INTERVAL '20 minutes', expires_at = now() - INTERVAL '10 minutes' " +
                    "WHERE generation IS NOT NULL",
            )
            world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
            world.original(delegated).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            withClue("a new pickup ends the runs of the generation before it") {
                world.subject()
                world.original(delegated) shouldBe SystemGrantVerdict.Refused("generation_replaced")
            }
        }
    }

    @Test
    fun `no credential outlives the earliest end it rests on`() {
        SystemDelegationWorld().use { world ->
            val end = Instant.now().plusSeconds(SHORT_SECONDS)
            world.base.change(world.backend) { it.copy(expiresAt = end) }
            val subject = world.subject()
            (subject.expiresAt > end) shouldBe false
            val issued = world.exchange(subject.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>()
            (world.claims(issued.accessToken).expirationTime.toInstant() > end) shouldBe false
        }
    }

    @Test
    fun `a registry that cannot answer is an outage that spends nothing`() {
        SystemDelegationWorld().use { world ->
            val code = world.pickupCode()
            val subject = world.subject().subjectToken
            val delegated = world.exchange(subject).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            val outage = TokenOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            val assertion = world.assertion()
            world.base.consents.unavailable = true
            world.authorize().shouldBeInstanceOf<AuthorizeOutcome.Return>().error shouldBe OauthError.TEMPORARILY_UNAVAILABLE
            world.token(world.redemption(code)) shouldBe outage
            world.exchange(subject, assertion) shouldBe outage
            world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Unavailable>()
            world.base.consents.unavailable = false
            world.exchange(subject, assertion).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.token(world.redemption(code)).shouldBeInstanceOf<TokenOutcome.Subject>().generation shouldBe 2
        }
    }

    /** What the exchanges of this confirmation issued, by state. */
    private fun SystemDelegationWorld.children(): Map<String, Long> =
        base.owner
            .query(
                "SELECT state, COUNT(*) AS issued FROM public.oauth_grants WHERE family_id = ? " +
                    "AND grant_type = 'token_exchange' GROUP BY state",
                { rs, _ -> rs.getString("state") to rs.getLong("issued") },
                consent.familyId,
            ).toMap()

    private fun SystemDelegationWorld.original(bearer: String): SystemGrantVerdict {
        val id = UUID.fromString(claims(bearer).jwtid)
        val verifier = SystemGrantVerification(base.replicaB.parts)
        return verifier.verifyOriginal(OauthGrantReference(RegistrySide.SYSTEM, id), target(), SystemDelegationWorld.ACTION)
    }

    private companion object {
        const val SHORT_SECONDS = 90L
        const val RESET_SECONDS = 900L
        const val BACKEND_DISABLED = "the backend is disabled"
        const val BACKEND_KEY_RETIRED = "the backend's key is retired"

        /** These two no longer authenticate at all; everything else ends what the backend was handed. */
        fun refusedWith(ending: String) =
            if (ending == BACKEND_DISABLED || ending == BACKEND_KEY_RETIRED) OauthError.INVALID_CLIENT else OauthError.INVALID_GRANT

        fun SystemDelegationWorld.sql(
            statement: String,
            vararg values: Any,
        ) {
            check(base.owner.update(statement, *values) >= 1) { "the change reached a row" }
        }

        val ENDINGS: List<Pair<String, (SystemDelegationWorld) -> Unit>> =
            listOf(
                "the member withdraws" to { w ->
                    w.base.consents.live
                        .clear()
                },
                "the confirmation is revised" to { w ->
                    w.base.consents.live[w.consent.authorizationId] = w.consent.copy(authorizationRevision = 2)
                },
                "the family is closed" to { w ->
                    w.sql(
                        "UPDATE public.oauth_families SET state = 'CLOSED', closed_at = now(), close_cause = 'member_withdrawal' " +
                            "WHERE kind = 'consent'",
                    )
                },
                "the member signs out" to { w -> w.base.signOut(w.signIn) },
                "the originating action ends" to { w ->
                    w.sql(
                        "UPDATE public.oauth_system_origin_authorities SET state = 'ENDED', ended_at = now(), " +
                            "end_cause = 'member_withdrawal', revision = revision + 1 WHERE id = ?",
                        w.consent.originAuthorityId,
                    )
                },
                "the application loses the action" to { w -> w.changeActions(w.base.browser) { emptyList() } },
                "the backend loses the action" to { w -> w.changeActions(w.backend) { emptyList() } },
                "the application's admission moves" to { w ->
                    w.sql("UPDATE public.oauth_system_admissions SET revision = 2 WHERE client_id = ?", w.base.browser)
                },
                "the backend's admission moves" to { w ->
                    w.sql("UPDATE public.oauth_system_admissions SET revision = 2 WHERE client_id = ?", w.backend)
                },
                "the application is replaced" to { w ->
                    w.sql("UPDATE public.oauth_system_clients SET incarnation = 2 WHERE id = ?", w.base.browser)
                },
                BACKEND_DISABLED to { w ->
                    w.sql("UPDATE public.oauth_system_clients SET state = 'DISABLED' WHERE id = ?", w.backend)
                },
                BACKEND_KEY_RETIRED to { w ->
                    w.sql(
                        "UPDATE public.oauth_system_delegation_keys SET state = 'RETIRED', retired_at = now(), revision = 2 " +
                            "WHERE client_id = ?",
                        w.backend,
                    )
                },
            )
    }
}
