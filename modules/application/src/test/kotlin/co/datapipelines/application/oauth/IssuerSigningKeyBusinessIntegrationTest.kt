package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessTestBed
import co.datapipelines.application.transition.StoredOauthClosures
import co.datapipelines.auth.oauth.OauthSide
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** The Business issuer's keys (#1239 §A.4): their own store, type and lifecycle, and none of them outlives a restore. */
class IssuerSigningKeyBusinessIntegrationTest {
    private fun onBusiness(block: BusinessTestBed.(IssuerKeyReplica) -> Unit) {
        val bed = BusinessTestBed.shared
        bed.reset()
        clear(bed)
        bed.block(IssuerKeyReplica(NamedParameterJdbcTemplate(bed.dataSource), bed.transactionManager, OauthSide.BUSINESS))
        clear(bed)
    }

    private fun clear(bed: BusinessTestBed) = IssuerKeyReplica.clear(bed.migrator, "business_auth")

    @Test
    fun `a Business key is created, revoked and replaced without touching the System side`() {
        onBusiness { replica ->
            val lifecycle = replica.lifecycle(recovery, ScriptedHostEvidence())
            val stolen = SignedJWT.parse(replica.mint().shouldNotBeNull())
            stolen.header.type.type shouldBe "dp-business+jwt"
            val kid = stolen.header.keyID
            val command =
                IssuerKeyCommand.Revoke(UUID.randomUUID(), IssuerKeyReplica.DEPLOYMENT, OauthSide.BUSINESS, kid, 1, "compromised")
            lifecycle
                .submit(
                    command,
                    IssuerKeyAuthority(ScriptedHostEvidence.VALID),
                    "corr-business",
                ).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()

            lifecycle.applyPending() shouldBe IssuerKeyReport(applied = 1)
            StoredOauthClosures.businessKey(migrator, kid)

            replica.keys.verificationKey(kid).shouldBeNull()
            SignedJWT.parse(replica.mint().shouldNotBeNull()).header.keyID shouldNotBe kid
            migrator.queryForObject("SELECT count(*) FROM public.oauth_signing_keys", Int::class.java) shouldBe 0
            migrator.queryForObject(
                "SELECT count(*) FROM business_auth.oauth_revocations WHERE state = 'SETTLED' AND trigger_kind = 'signing_key_retirement'",
                Int::class.java,
            ) shouldBe 1
        }
    }

    @Test
    fun `a rotated verifier whose last token expired proves nothing before any purge has run`() {
        onBusiness { replica ->
            val kid = SignedJWT.parse(replica.mint(seconds = 900).shouldNotBeNull()).header.keyID
            replica.tx { replica.repository.rotateOut(kid) } shouldBe 1
            replica.keys.verificationKey(kid).shouldNotBeNull()
            migrator.update("UPDATE business_auth.oauth_signing_keys SET last_issued_expires_at = clock_timestamp()")

            replica.keys.verificationKey(kid).shouldBeNull()
            migrator.queryForObject("SELECT state FROM business_auth.oauth_signing_keys", String::class.java) shouldBe "VERIFYING"
        }
    }

    @Test
    fun `after a restore the old Business key neither signs nor verifies nor is published`() {
        onBusiness { replica ->
            val kid = SignedJWT.parse(replica.mint().shouldNotBeNull()).header.keyID
            replica.keys.verificationKey(kid).shouldNotBeNull()
            migrator.update("UPDATE business_auth.installation SET restore_epoch = restore_epoch + 1")

            replica.mint().shouldBeNull()
            replica.keys.verificationKey(kid).shouldBeNull()
            replica.keys
                .publicKeys()
                .keys.size shouldBe 0
        }
    }
}
