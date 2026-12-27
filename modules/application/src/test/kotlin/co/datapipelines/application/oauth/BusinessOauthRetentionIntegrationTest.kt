package co.datapipelines.application.oauth

import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.OauthRetentionPurge
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** The purge of expired Business evidence as the runtime login, over V7's own keys and grants (#1239, metadata-db §8.8). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessOauthRetentionIntegrationTest {
    private val rig = RegistryRig()
    private val purge = OauthRetentionPurge(NamedParameterJdbcTemplate(rig.bed.dataSource), OauthSide.BUSINESS)

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `an old sign-in goes with everything it produced and only the session row remains`() {
        val world = signedInAndGranted()
        purge.purgeOnce() shouldBe NOTHING
        age("29 days")
        purge.purgeOnce() shouldBe
            NOTHING + mapOf("callback_records_erased" to 1, "session_bearers" to 1, "page_proofs" to 1, "opening_grants" to 1)
        age("2 days")
        purge.purgeOnce() shouldBe NOTHING + mapOf("grants" to 1, "codes" to 1, "attempts" to 1, "families" to 1)
        purge.purgeOnce() shouldBe NOTHING
        world.signInSessions() shouldBe 1
    }

    @Test
    fun `evidence a session was opened with stays with that session, and its attempt with it`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val browser = world.begin()
        world.callback(browser, world.upstream.signsIn(world.issuer, "newcomer"))
        val unused = "SELECT count(*) FROM business_auth.oauth_codes WHERE evidence_proof_id IS NOT NULL"
        rig.bed.migrator.queryForObject(unused, Long::class.java) shouldBe 1
        age("31 days")
        withClue("nothing was opened with it, so it goes") {
            purge.purgeOnce() shouldBe NOTHING + mapOf("sign_in_proofs_closed" to 1, "codes" to 1, "sign_in_proofs" to 1, "attempts" to 1)
        }
        val code = world.begin().let { world.callback(it, world.upstream.signsIn(world.issuer, "newcomer")) }
        code.shouldBeInstanceOf<AuthorizeOutcome.Code>()
        val opening = world.exchange(world.codeRequest(code.code))
        opening.shouldBeInstanceOf<TokenOutcome.Issued>()
        world.open(opening.accessToken)
        age("31 days")
        val removed = purge.purgeOnce()
        listOf(removed["sign_in_proofs"], removed["attempts"], removed["codes"], removed["families"]) shouldBe listOf(0, 0, 1, 1)
        world.count("sessions", "evidence_proof_id IS NOT NULL") shouldBe 1
    }

    @Test
    fun `what a callback verified is erased at its end and the rows that held it stay`() {
        val world = BusinessPeopleWorld(rig, onboarding = true)
        val rows = SignInRows(rig)
        val desk = LinkSignInDesk(world)
        val linked = world.begin()
        world.code(world.member(), browser = linked)
        val abandoned = desk.completed(desk.session(world.member())).browser
        val newcomer = world.begin()
        val code =
            world
                .callback(
                    newcomer,
                    world.upstream.signsIn(world.issuer, "newcomer"),
                ).shouldBeInstanceOf<AuthorizeOutcome.Code>()
                .code
        world.open(world.exchange(world.codeRequest(code)).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken)
        val proof = rows.proofsOf(newcomer).single()
        purge.purgeOnce() shouldBe NOTHING
        listOf(linked, abandoned).forEach { rows.endAttemptIn(it, -1) }
        rows.passStoredEnds(newcomer, proof)
        purge.purgeOnce() shouldBe NOTHING + mapOf("sign_in_proofs_closed" to 1, "callback_records_erased" to 2)
        rows.proof(proof).let { listOf(it.state, it.holdsEvidence) } shouldBe listOf("CLOSED", false)
        listOf(linked, abandoned).map(rows::attempt).forEach { attempt ->
            listOf(attempt.state, attempt.holdsRecord, attempt.keyVersion) shouldBe listOf("CONSUMED", false, null)
        }
        purge.purgeOnce() shouldBe NOTHING
        world.count("sessions", "evidence_proof_id = '$proof'") shouldBe 1
    }

    @Test
    fun `a family an unsettled receipt waits for is kept while it waits`() {
        val world = signedInAndGranted()
        age("31 days")
        val receipt = waitingReceipt()
        val held = purge.purgeOnce()
        listOf(held["grants"], held["families"]) shouldBe listOf(0, 0)
        rig.bed.migrator.update("DELETE FROM business_auth.oauth_revocation_targets WHERE revocation_id = ?", receipt)
        purge.purgeOnce()["families"] shouldBe 1
        world.count("oauth_grants") shouldBe 0
    }

    /** A pending receipt whose one target is the family. */
    private fun waitingReceipt(): UUID {
        val id = UUID.randomUUID()
        rig.bed.migrator.update(
            "INSERT INTO business_auth.oauth_revocations (id, trigger_kind, command_key, command_digest, origin_kind, " +
                "origin_operator_ref, correlation_id, next_attempt_at, created_at) VALUES " +
                "(?, 'signing_key_retirement', sha256('key'), sha256('digest'), 'host', 'operator', 'test', now(), now())",
            id,
        )
        rig.bed.migrator.update(
            "INSERT INTO business_auth.oauth_revocation_targets (revocation_id, target_kind, target_id, target_revision) " +
                "SELECT ?, 'code_child', id::text, 1 FROM business_auth.oauth_families",
            id,
        ) shouldBe 1
        return id
    }

    private fun signedInAndGranted(): BusinessPeopleWorld {
        val world = BusinessPeopleWorld(rig)
        val session = world.verify(world.session(world.member())).shouldBeInstanceOf<BrowserSessionVerdict.Active>().session
        world.replicaA.issuer.resourceGrants
            .issue(session)
        world.count("oauth_grants") shouldBe 1
        return world
    }

    private fun age(by: String) {
        TABLES.forEach { (table, columns) ->
            rig.bed.migrator.update(
                "UPDATE business_auth.$table SET " + columns.joinToString { "$it = $it - INTERVAL '$by'" },
            )
        }
    }

    private companion object {
        val TABLES =
            mapOf(
                "oauth_attempts" to listOf("created_at", "expires_at", "consumed_at"),
                "oauth_sign_in_proofs" to listOf("created_at", "expires_at", "consumed_at"),
                "oauth_codes" to listOf("created_at", "expires_at", "consumed_at"),
                "opening_grants" to listOf("created_at", "expires_at", "consumed_at"),
                "oauth_families" to listOf("created_at", "expires_at", "closed_at"),
                "oauth_grants" to listOf("issued_at", "expires_at"),
                "session_bearers" to listOf("created_at", "expires_at", "closed_at"),
                "page_proofs" to listOf("created_at", "closed_at"),
                "sessions" to listOf("created_at", "expires_at", "last_activity_at"),
            )
        val NOTHING =
            listOf(
                "sign_in_proofs_closed",
                "callback_records_erased",
                "assertion_ids",
                "session_bearers",
                "page_proofs",
                "opening_grants",
                "grants",
                "codes",
                "sign_in_proofs",
                "attempts",
                "families",
                "signing_keys_retired",
            ).associateWith { 0 }
    }
}
