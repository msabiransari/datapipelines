package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.oauth.OauthRetentionPurge
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import java.util.UUID

/** The purge of expired OAuth evidence as the runtime login, over V81's own keys and grants (#1239, metadata-db §8.8). */
class OauthRetentionPurgeIntegrationTest {
    private val owner = SharedPostgres.ownerJdbc

    @BeforeEach
    fun emptyEvidence() {
        owner.execute(
            "TRUNCATE public.oauth_grant_authorities, public.oauth_write_provenance, public.oauth_grants, public.oauth_codes, " +
                "public.oauth_attempts, public.oauth_assertion_ids, public.oauth_families, public.oauth_system_origin_authorities, " +
                "public.oauth_system_ceremonies",
        )
    }

    @Test
    fun `an expired sign-in and all it produced go in one tick, children first, and a second tick finds nothing`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            seed.codeChild(signIn)
            seed.consent(signIn, seed.authority(signIn))
            val fresh = seed.signIn()
            val freshChild = seed.codeChild(fresh)
            age(FAMILIES, "ceremony_id = '$signIn'", "31 days")
            age(AUTHORITIES, "ceremony_id = '$signIn'", "31 days")
            age(CEREMONIES, "id = '$signIn'", "31 days")

            val first = OauthRetentionPurge(f.jdbc).purgeOnce()

            first shouldBe NOTHING + mapOf("families" to 2, "origin_authorities" to 1, "sign_ins" to 1)
            count(CEREMONIES, "id = '$fresh'") shouldBe 1
            count(FAMILIES, "id = '$freshChild'") shouldBe 1
            OauthRetentionPurge(f.jdbc).purgeOnce() shouldBe NOTHING
        }
    }

    @Test
    fun `evidence inside its horizon stays, and a sign-in stays while anything it produced does`() {
        onCleanFixture { f ->
            val seed = SignInLineageSeed(f.jdbc)
            val signIn = seed.signIn()
            seed.codeChild(signIn)
            age(CEREMONIES, "id = '$signIn'", "31 days")
            age(FAMILIES, "ceremony_id = '$signIn'", "29 days")
            OauthRetentionPurge(f.jdbc).purgeOnce() shouldBe NOTHING
        }
    }

    @Test
    fun `a family an unsettled receipt waits for is kept until the receipt settles`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val fence = OauthFences.service("system", seed.familyId).fenceTargets("system").single()
            val write = f.admit("held", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val closures = f.assembly.oauthClosures(OauthRevocationRepository(f.jdbc, OauthSide.SYSTEM))
            closures.begin(seed.revoke("held")).shouldBeInstanceOf<OauthClosureOutcome.Closed>().settled shouldBe false
            age(FAMILIES, "id = '${seed.familyId}'", "31 days")
            age(GRANTS, "id = '${seed.grantId}'", "31 days")
            OauthRetentionPurge(f.jdbc).purgeOnce() shouldBe NOTHING

            f.writer.commit(write.decisionId)
            f.expediteAll()
            f.runtime.tick()
            closures.begin(seed.revoke("held")).shouldBeInstanceOf<OauthClosureOutcome.Closed>().settled shouldBe true
            OauthRetentionPurge(f.jdbc).purgeOnce() shouldBe NOTHING + mapOf("grants" to 1, "families" to 1)
        }
    }

    @Test
    fun `a grant that admitted a write keeps its provenance and its family for good`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            val write = f.admit("provenance").shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            owner.update(
                "INSERT INTO public.oauth_write_provenance (decision_id, grant_id, pins_digest, created_at) " +
                    "VALUES (?, ?, sha256('pins'), now())",
                write.decisionId,
                seed.grantId,
            )
            age(FAMILIES, "id = '${seed.familyId}'", "400 days")
            age(GRANTS, "id = '${seed.grantId}'", "400 days")
            OauthRetentionPurge(f.jdbc).purgeOnce() shouldBe NOTHING
        }
    }

    @Test
    fun `a tick is bounded and the next one continues from the same predicate`() {
        onCleanFixture { f ->
            val seed = OauthClosureSeed()
            repeat(ASSERTIONS) {
                owner.update(
                    "INSERT INTO public.oauth_assertion_ids (client_id, jti_digest, consumed_at, expires_at) " +
                        "VALUES (?, sha256(?::text::bytea), now() - INTERVAL '10 minutes', now() - INTERVAL '5 minutes')",
                    seed.clientId,
                    UUID.randomUUID().toString(),
                )
            }
            val purge = OauthRetentionPurge(f.jdbc, batchSize = 2, maxBatchesPerTick = 2)
            purge.purgeOnce()["assertion_ids"] shouldBe 4
            purge.purgeOnce()["assertion_ids"] shouldBe ASSERTIONS - 4
        }
    }

    private fun age(
        table: String,
        where: String,
        by: String,
    ) {
        val issued = if (table == GRANTS) "issued_at" else "created_at"
        owner.update(
            "UPDATE public.$table SET expires_at = now() - INTERVAL '$by', $issued = now() - INTERVAL '$by' - INTERVAL '10 minutes' " +
                "WHERE $where",
        )
    }

    private fun count(
        table: String,
        where: String,
    ): Int? = owner.queryForObject("SELECT count(*) FROM public.$table WHERE $where", Int::class.java)

    private companion object {
        const val FAMILIES = "oauth_families"
        const val GRANTS = "oauth_grants"
        const val AUTHORITIES = "oauth_system_origin_authorities"
        const val CEREMONIES = "oauth_system_ceremonies"
        const val ASSERTIONS = 5
        val NOTHING =
            listOf("assertion_ids", "grants", "codes", "attempts", "families", "origin_authorities", "sign_ins", "signing_keys_retired")
                .associateWith { 0 }
    }
}
