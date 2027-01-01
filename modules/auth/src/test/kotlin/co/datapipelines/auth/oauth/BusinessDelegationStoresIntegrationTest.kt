package co.datapipelines.auth.oauth

import co.datapipelines.auth.business.BusinessAuthSchema
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * The delegation backends of the Business side and the families of people's confirmations on real PostgreSQL under the
 * runtime login (#1239 §A.2). The foreign keys of the family table are dropped here only: which session or application a
 * family names is the application module's concern.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessDelegationStoresIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("business_delegation_stores_1239") }
    private val jdbc by lazy { NamedParameterJdbcTemplate(schema.runtime) }
    private val transactions by lazy { TransactionTemplate(DataSourceTransactionManager(requireNotNull(schema.runtime.dataSource))) }
    private val delegations by lazy { BusinessDelegationRepository(jdbc) }
    private val confirmations by lazy { BusinessConsentFamilyRepository(jdbc) }
    private val owner = UUID.randomUUID()

    @BeforeAll
    fun seed() {
        schema.migrator
            .queryForList(
                "SELECT conname FROM pg_constraint WHERE conrelid = 'business_auth.oauth_families'::regclass AND contype = 'f'",
                String::class.java,
            ).forEach { schema.migrator.execute("ALTER TABLE business_auth.oauth_families DROP CONSTRAINT $it") }
        sql("INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')", owner)
    }

    @Test
    fun `a backend is live while it and its owner are active`() {
        val id = backend()
        val live = BusinessDelegationClientRow(id, AUDIENCE, owner, ownerEpoch = 4, live = true, revision = 1)
        delegations.findClient(id) shouldBe live
        held { delegations.findClientForShare(id) } shouldBe live
        sql("UPDATE business_auth.principals SET status = 'DISABLED' WHERE id = ?", owner)
        delegations.findClient(id)?.live shouldBe false
        sql("UPDATE business_auth.principals SET status = 'ACTIVE' WHERE id = ?", owner)
        sql("UPDATE business_auth.oauth_delegation_clients SET state = 'DISABLED', revision = 2 WHERE id = ?", id)
        delegations.findClient(id) shouldBe live.copy(live = false, revision = 2)
        delegations.findClient(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `a key belongs to its backend and is usable only inside its time and before it is retired`() {
        val id = backend()
        val other = backend()
        val live = key(id, "live", "now() - INTERVAL '1 hour'", "now() + INTERVAL '1 hour'")
        val over = key(id, "over", "now() - INTERVAL '2 hours'", "now() - INTERVAL '1 hour'")
        val early = key(id, "early", "now() + INTERVAL '1 hour'", "now() + INTERVAL '2 hours'")
        val retired = key(id, "retired", "now() - INTERVAL '1 hour'", "now() + INTERVAL '1 hour'")
        sql("UPDATE business_auth.oauth_delegation_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE id = ?", retired)
        val expected =
            mapOf(
                live to ("live" to true),
                over to ("over" to false),
                early to ("early" to false),
                retired to ("retired" to false),
            )
        expected.forEach { (keyId, named) ->
            withClue(named) {
                delegations.findKey(id, named.first)?.usable shouldBe named.second
                val row = held { delegations.findKeyForShare(id, keyId) }.shouldNotBeNull()
                (row.kid to row.usable) shouldBe named
            }
        }
        held { delegations.findKeyForShare(id, retired) }?.revision shouldBe 2
        delegations.findKey(other, "live").shouldBeNull()
        held { delegations.findKeyForShare(other, live) }.shouldBeNull()
        withClue("a service's key is looked up elsewhere") { BusinessCredentialRepository(jdbc).findServiceKey(id, "live").shouldBeNull() }
    }

    @Test
    fun `an approved operation reads back whole and is live only inside its time`() {
        val id = backend()
        val open = operation(id, "open", "NULL")
        val over = operation(id, "over", "now() - INTERVAL '1 minute'")
        val ended = operation(id, "ended", "NULL")
        sql("UPDATE business_auth.oauth_delegation_operations SET state = 'ENDED', ended_at = now() WHERE id = ?", ended)
        held { delegations.findOperationForShare(open) } shouldBe
            BusinessDelegationOperationRow(open, id, AUDIENCE, "open", 2, "rest", "cards.void", "card-1", null, 1, live = true, null)
        held { delegations.findOperationForShare(over) }.shouldNotBeNull().let {
            it.live shouldBe false
            it.validUntil.shouldNotBeNull()
        }
        held { delegations.findOperationForShare(ended) }?.live shouldBe false
        held { delegations.findOperationForShare(UUID.randomUUID()) }.shouldBeNull()
    }

    @Test
    fun `a confirmation has one family whose generations follow each other`() {
        val pins = pins()
        val id = UUID.randomUUID()
        val end = Instant.now().plusSeconds(600).truncatedTo(ChronoUnit.MICROS)
        confirmations.find(pins.authorizationId).shouldBeNull()
        confirmations.open(id, pins, Instant.now().minusSeconds(1)) shouldBe false
        confirmations.open(id, pins, end) shouldBe true
        confirmations.open(UUID.randomUUID(), pins, end) shouldBe false
        val opened = BusinessConsentFamily(id, pins, generation = 0, subjectTokenId = null, live = true, expiresAt = end)
        confirmations.find(pins.authorizationId) shouldBe opened

        val first = UUID.randomUUID()
        confirmations.advance(id, 0, first) shouldBe true
        withClue("a second pickup of the same generation loses") { confirmations.advance(id, 0, UUID.randomUUID()) shouldBe false }
        held { confirmations.findForUpdate(pins.authorizationId) } shouldBe opened.copy(generation = 1, subjectTokenId = first)
        val revocations = OauthRevocationRepository(jdbc, OauthSide.BUSINESS)
        transactions.executeWithoutResult { revocations.closeFamily(id, "member_withdrawal") }
        confirmations.find(pins.authorizationId)?.live shouldBe false
        confirmations.advance(id, 1, UUID.randomUUID()) shouldBe false
    }

    private fun <T : Any> held(read: () -> T?): T? = transactions.execute { read() }

    private fun pins() =
        BusinessConsentPins(
            authorizationId = UUID.randomUUID(),
            authorizationRevision = 3,
            principalId = owner,
            sid = UUID.randomUUID(),
            clientId = UUID.randomUUID(),
            delegationClientId = UUID.randomUUID(),
            delegationKeyId = UUID.randomUUID(),
            operationGrantId = UUID.randomUUID(),
        )

    private fun backend(): UUID =
        UUID.randomUUID().also {
            sql(
                "INSERT INTO business_auth.oauth_delegation_clients (id, label, audience, owner_principal_id, owner_epoch) " +
                    "VALUES (?, 'Backend', ?, ?, 4)",
                it,
                AUDIENCE,
                owner,
            )
        }

    private fun key(
        client: UUID,
        kid: String,
        from: String,
        until: String,
    ): UUID =
        UUID.randomUUID().also {
            sql(
                "INSERT INTO business_auth.oauth_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                    "VALUES (?, ?, ?, CAST(? AS jsonb), $from, $until)",
                it,
                client,
                kid,
                RSAKeyGenerator(2048)
                    .keyID(kid)
                    .generate()
                    .toPublicJWK()
                    .toJSONString(),
            )
        }

    private fun operation(
        client: UUID,
        name: String,
        until: String,
    ): UUID =
        UUID.randomUUID().also {
            sql(
                "INSERT INTO business_auth.oauth_delegation_operations (id, client_id, audience, operation_id, operation_version, " +
                    "channel, action, resource_id, policy_id, policy_digest, scope, valid_from, valid_until) " +
                    "VALUES (?, ?, ?, ?, 2, 'rest', 'cards.void', 'card-1', 'policy', decode(repeat('ab', 32), 'hex'), 'business', " +
                    "now() - INTERVAL '1 hour', $until)",
                it,
                client,
                AUDIENCE,
                name,
            )
        }

    private fun sql(
        statement: String,
        vararg values: Any,
    ) {
        check(schema.migrator.update(statement, *values) >= 1) { "the change reached a row" }
    }

    private companion object {
        const val AUDIENCE = "https://backend.example.test/api"
    }
}
