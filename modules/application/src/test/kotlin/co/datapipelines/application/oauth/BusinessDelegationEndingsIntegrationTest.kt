package co.datapipelines.application.oauth

import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.DelegationSubjectOutcome
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.EligibilityAnswerV1
import co.datapipelines.authorization.ResourceGrantOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.time.Instant
import java.time.temporal.ChronoUnit

/**
 * Everything a person's Business confirmation rests on ends the backend's use of it at once, at pickup, exchange and use
 * (#1239 §A.2 for #1296; client-administration R4).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessDelegationEndingsIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `whatever a delegation stands on refuses its next step from the moment it ends`() {
        ENDINGS.forEach { ending ->
            val world = BusinessDelegationWorld(rig)
            val subject = world.subject().subjectToken
            val delegated = world.exchanged(subject)
            val prepared = world.prepared()
            withClue("before: ${ending.name}") { world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Active>() }
            ending.end(world)
            withClue("after: ${ending.name}") {
                world.exchange(subject) shouldBe TokenOutcome.Refused(ending.exchange)
                (world.verify(delegated) is BusinessGrantVerdict.Active) shouldBe false
                if (!ending.registryOnly) {
                    (world.pickup(prepared = prepared) is DelegationSubjectOutcome.Issued) shouldBe false
                }
            }
        }
    }

    @Test
    fun `a withdrawal that meets an exchange ends whatever the exchange issued, in either order`() {
        listOf(true, false).forEach { exchangeFirst ->
            val world = BusinessDelegationWorld(rig)
            val subject = world.subject().subjectToken
            val own =
                world.people.replicaA.issuer.resourceGrants
                    .issue(world.session)
                    .shouldBeInstanceOf<ResourceGrantOutcome.Active>()
            val exchange = "exchange" to { world.exchange(subject) as Any }
            val withdrawal = "withdrawal" to { world.withdraw() as Any }
            val requests = if (exchangeFirst) listOf(exchange, withdrawal) else listOf(withdrawal, exchange)
            val family = "authorization_id = '${world.consent.authorizationId}'"
            val met = RequestLockWatch(rig.bed).queued("SELECT 1 FROM business_auth.oauth_families WHERE $family FOR UPDATE", requests)
            met.seen.map { it.name } shouldBe requests.map { it.first }
            met.seen.map { it.table }.toSet() shouldBe setOf("business_auth.oauth_families")
            met.seen.first().behind shouldBe RequestLockWatch.HOLDER
            withClue("exchange first: $exchangeFirst") {
                met.results[if (exchangeFirst) 1 else 0] shouldBe DelegationWithdrawalOutcome.Ended
                val exchanged = met.results[if (exchangeFirst) 0 else 1]
                val children =
                    "grant_type = 'token_exchange' AND family_id = (SELECT id FROM business_auth.oauth_families WHERE $family)"
                if (exchangeFirst) {
                    val child = exchanged.shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
                    world.verify(child).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
                    world.people.count("oauth_grants", "$children AND state = 'REVOKED'") shouldBe 1
                } else {
                    exchanged shouldBe BusinessDelegationWorld.REFUSED
                }
                world.people.count("oauth_grants", children) shouldBe if (exchangeFirst) 1 else 0
                world.people.count("oauth_families", "$family AND state = 'CLOSED'") shouldBe 1
                withClue("the person's own access is another family") {
                    world
                        .verify(own.grant.accessToken, EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY)
                        .shouldBeInstanceOf<BusinessGrantVerdict.Active>()
                }
            }
        }
    }

    @Test
    fun `a person who is not eligible any more is given nothing new`() {
        val world = BusinessDelegationWorld(rig)
        val subject = world.subject().subjectToken
        val asked = world.people.asked.size
        world.exchanged(subject)
        withClue("the evaluator is asked at the exchange too") { (world.people.asked.size > asked) shouldBe true }
        world.people.eligibility = { EligibilityAnswerV1.Answered(emptyList()) }
        world.exchange(subject) shouldBe BusinessDelegationWorld.REFUSED
        world.pickup().shouldBeInstanceOf<DelegationSubjectOutcome.Denied>()
    }

    @Test
    fun `no credential outlives the earliest end it rests on`() {
        LIMITS.forEach { (name, limit) ->
            val world = BusinessDelegationWorld(rig)
            val end = Instant.now().plusSeconds(SHORT_SECONDS).truncatedTo(ChronoUnit.MICROS)
            limit(world, end)
            val subject = world.subject()
            withClue(name) {
                (subject.expiresAt > end) shouldBe false
                val issued = world.claims(world.exchanged(subject.subjectToken))
                (issued.expirationTime.toInstant() > end) shouldBe false
            }
        }
        val world = BusinessDelegationWorld(rig)
        val short = world.confirm(seconds = SHORT_SECONDS)
        val picked = world.pickup(generation = 1, named = short).shouldBeInstanceOf<DelegationSubjectOutcome.Issued>()
        (picked.subject.expiresAt > short.expiresAt) shouldBe false
    }

    @Test
    fun `whoever cannot answer causes an outage that spends nothing`() {
        OUTAGES.forEach { (name, outage) ->
            val world = BusinessDelegationWorld(rig)
            val subject = world.subject().subjectToken
            val delegated = world.exchanged(subject)
            val assertion = world.assertion()
            val prepared = world.prepared()
            val restore = outage(world)
            withClue(name) {
                world.exchange(subject, assertion) shouldBe TokenOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
                world.verify(delegated).shouldBeInstanceOf<BusinessGrantVerdict.Impaired>()
                world.pickup(prepared = prepared).shouldBeInstanceOf<DelegationSubjectOutcome.Unavailable>()
                restore()
                world.exchange(subject, assertion).shouldBeInstanceOf<TokenOutcome.Issued>()
                world.subject().generation shouldBe 2
            }
        }
    }

    /** [registryOnly] ends live in the confirmation's own registry, which refuses such a pickup before it asks the issuer. */
    private class Ending(
        val name: String,
        val exchange: OauthError = OauthError.INVALID_GRANT,
        val registryOnly: Boolean = false,
        val end: (BusinessDelegationWorld) -> Unit,
    )

    private companion object {
        const val SHORT_SECONDS = 90L

        fun statement(
            sql: String,
            argument: (BusinessDelegationWorld) -> Any,
        ): (BusinessDelegationWorld) -> Unit = { it.sql(sql, argument(it)) }

        val ENDINGS =
            listOf(
                Ending("the person withdraws", registryOnly = true) { it.consents.live.clear() },
                Ending("the confirmation is revised", registryOnly = true) { w ->
                    w.consents.live.computeIfPresent(w.consent.authorizationId) { _, now -> now.copy(authorizationRevision = 2) }
                },
                Ending("the backend is enabled again", registryOnly = true) { w ->
                    w.consents.live.computeIfPresent(w.consent.authorizationId) { _, now -> now.copy(enableEpoch = 2) }
                },
                Ending(
                    "the family is closed",
                    end =
                        statement(
                            "UPDATE business_auth.oauth_families SET state = 'CLOSED', closed_at = now(), " +
                                "close_cause = 'member_withdrawal' WHERE authorization_id = ?",
                        ) { it.consent.authorizationId },
                ),
                Ending(
                    "the session ends",
                    end =
                        statement(
                            "UPDATE business_auth.sessions SET state = 'REVOKED', ended_at = now() WHERE sid = ?",
                        ) { it.session.sid },
                ),
                Ending(
                    "the session moves to another context",
                    end =
                        statement("UPDATE business_auth.sessions SET context_revision = context_revision + 1 WHERE sid = ?") {
                            it.session.sid
                        },
                ),
                Ending("the assignment ends") { w ->
                    val command = BusinessAdminCommand.RevokeAssignment(w.consent.assignmentId, BusinessScope.BUSINESS, 1L, "left")
                    w.people.biz.applied(command, w.people.entries.admin)
                },
                Ending(
                    "the identity link moves",
                    end =
                        statement("UPDATE business_auth.identity_links SET revision = revision + 1 WHERE id = ?") { it.person.linkId },
                ),
                Ending(
                    "the backend is disabled",
                    OauthError.INVALID_CLIENT,
                    end =
                        statement("UPDATE business_auth.oauth_delegation_clients SET state = 'DISABLED' WHERE id = ?") { it.backend.id },
                ),
                Ending(
                    "the backend's owner is disabled",
                    OauthError.INVALID_CLIENT,
                    end = statement("UPDATE business_auth.principals SET status = 'DISABLED' WHERE id = ?") { it.owner },
                ),
                Ending("the backend's owner was away in between") { it.ownerEpoch = 2 },
                Ending(
                    "the backend is given its owner's new epoch",
                    end = {
                        it.ownerEpoch = 2
                        it.sql("UPDATE business_auth.oauth_delegation_clients SET owner_epoch = 2 WHERE id = ?", it.backend.id)
                    },
                ),
                Ending(
                    "the backend's key is retired",
                    OauthError.INVALID_CLIENT,
                    end =
                        statement(
                            "UPDATE business_auth.oauth_delegation_keys SET state = 'RETIRED', retired_at = now(), revision = 2 " +
                                "WHERE id = ?",
                        ) { it.backend.keyId },
                ),
                Ending(
                    "the operation's approval ends",
                    end =
                        statement(
                            "UPDATE business_auth.oauth_delegation_operations SET state = 'ENDED', ended_at = now() WHERE id = ?",
                        ) { it.backend.operationId },
                ),
                Ending(
                    "the operation's approval is revised",
                    end =
                        statement("UPDATE business_auth.oauth_delegation_operations SET revision = 2 WHERE id = ?") {
                            it.backend.operationId
                        },
                ),
                Ending(
                    "the installation is restored",
                    end =
                        statement("UPDATE business_auth.installation SET restore_epoch = restore_epoch + 1 WHERE restore_epoch > ?") {
                            -1L
                        },
                ),
            )

        val LIMITS: List<Pair<String, (BusinessDelegationWorld, Instant) -> Unit>> =
            listOf(
                "the key" to { w, end ->
                    w.sql(
                        "UPDATE business_auth.oauth_delegation_keys SET valid_until = ?::timestamptz WHERE id = ?",
                        "$end",
                        w.backend.keyId,
                    )
                },
                "the operation" to { w, end ->
                    w.sql(
                        "UPDATE business_auth.oauth_delegation_operations SET valid_until = ?::timestamptz WHERE id = ?",
                        "$end",
                        w.backend.operationId,
                    )
                },
                "the session" to { w, end ->
                    w.sql("UPDATE business_auth.sessions SET expires_at = ?::timestamptz WHERE sid = ?", "$end", w.session.sid)
                },
            )

        /** Each one breaks one dependency and returns what repairs it. */
        val OUTAGES: List<Pair<String, (BusinessDelegationWorld) -> () -> Unit>> =
            listOf(
                "the confirmations" to { w ->
                    w.consents.unavailable = true
                    val repair = { w.consents.unavailable = false }
                    repair
                },
                "the owner's epoch" to { w ->
                    w.ownerEpoch = null
                    val repair = { w.ownerEpoch = 1 }
                    repair
                },
                "the side" to { w ->
                    w.people.side.epoch = null
                    val repair = { w.people.side.epoch = 1 }
                    repair
                },
            )
    }
}
