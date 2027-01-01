package co.datapipelines.auth.oauth

import co.datapipelines.auth.business.BusinessAuthSchema
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.util.Date
import java.util.UUID

/**
 * The issuer keys of each side and the host commands that change them, on real PostgreSQL under the runtime login (#1239
 * §A.4). Both sides run the same cases over their own tables.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class IssuerKeyStoresIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("issuer_key_stores_1239") }
    private val jdbc by lazy { NamedParameterJdbcTemplate(schema.runtime) }
    private val transactions by lazy { TransactionTemplate(DataSourceTransactionManager(requireNotNull(schema.runtime.dataSource))) }

    @BeforeEach
    fun empty() {
        OauthSide.entries.flatMap { listOf(it.table("oauth_issuer_key_commands"), it.table("oauth_signing_keys")) }.forEach {
            schema.migrator.update("DELETE FROM $it")
        }
    }

    private fun <T : Any> tx(work: () -> T): T = requireNotNull(transactions.execute { work() })

    private inner class Rig(
        val side: OauthSide,
    ) {
        val rows = IssuerSigningKeyRepository(jdbc, side)
        val commands = IssuerKeyCommandRepository(jdbc, side)
        val factory = IssuerKeyFactory(BoundSealer, side)
        val issuer = IssuerSigningKeys(rows, factory)

        fun sign(seconds: Long = 60): IssuedToken =
            tx {
                issuer.openForMint(issuer.prepareFirst()) shouldBe true
                issuer.sign(claims(seconds)).shouldNotBeNull()
            }

        fun command(
            action: IssuerKeyAction,
            kid: String,
            acceptedSecondsAgo: Long = 0,
        ): NewIssuerKeyCommand {
            val now = commands.primaryNow().minusSeconds(acceptedSecondsAgo)
            return NewIssuerKeyCommand(
                commandId = UUID.randomUUID(),
                commandDigest = OpaqueSecrets.codeDigest("command"),
                action = action,
                deploymentId = UUID.randomUUID(),
                targetKid = kid,
                expectedKeyRevision = 1,
                reasonCode = "scheduled",
                operatorRef = "host:alpha",
                evidenceDigest = OpaqueSecrets.codeDigest("evidence"),
                evidenceValidFrom = now.minusSeconds(5),
                evidenceValidUntil = now.plusSeconds(60),
                acceptedAt = now,
                correlationId = "test",
            )
        }
    }

    private fun claims(seconds: Long): JWTClaimsSet =
        JWTClaimsSet
            .Builder()
            .subject("subject")
            .expirationTime(Date.from(Instant.now().plusSeconds(seconds)))
            .build()

    @ParameterizedTest
    @EnumSource(OauthSide::class)
    fun `the first mint creates the one signer, a rotation keeps its tokens provable and a revocation does not`(side: OauthSide) {
        val rig = Rig(side)
        rig.issuer
            .publicKeys()
            .keys
            .shouldBeEmpty()
        val token = rig.sign()
        token.kid.startsWith(side.kidPrefix) shouldBe true
        token.toString() shouldNotContain token.value
        rig.issuer.prepareFirst().shouldBeNull()
        rig.sign().kid shouldBe token.kid

        val published = rig.issuer.publicKeys().keys
        published.map { it.keyID } shouldContainExactly listOf(token.kid)
        withClue("no private material is published") { published.none { it.isPrivate } shouldBe true }
        val proof = rig.issuer.verificationKey(token.kid).shouldNotBeNull()
        SignedJWT
            .parse(token.value)
            .verify(
                RSASSAVerifier(proof.key.toRSAPublicKey()),
            ) shouldBe true
        rig.issuer.pinOf(token.signingKeyId) shouldBe IssuerKeyPin(token.kid, stands = true)

        tx { rig.rows.rotateOut(token.kid) } shouldBe 1
        rig.rows.find(token.kid)?.state shouldBe IssuerKeyState.VERIFYING
        rig.issuer.verificationKey(token.kid).shouldNotBeNull()
        // A side that lost its signer never starts again by itself.
        tx { rig.issuer.openForMint(rig.issuer.prepareFirst()) } shouldBe false

        tx { rig.rows.revoke(token.kid) } shouldBe 1
        rig.issuer.verificationKey(token.kid).shouldBeNull()
        rig.issuer.pinOf(token.signingKeyId)?.stands shouldBe false
        rig.issuer
            .publicKeys()
            .keys
            .shouldBeEmpty()

        tx {
            rig.rows.insertSigner(rig.factory.prepare())
            true
        }
        val next = rig.sign()
        tx { rig.rows.rotateOut(next.kid) } shouldBe 1
        spend(side, next.kid)
        rig.issuer.verificationKey(next.kid).shouldBeNull()
        rig.rows.retireSpentVerifiers(10) shouldBe 1
        // Rotated out in the normal way: what it signed still stands, although nothing new can be proved with it.
        rig.issuer.pinOf(next.signingKeyId)?.stands shouldBe true
        rig.issuer.pinOf(UUID.randomUUID()).shouldBeNull()
    }

    private fun spend(
        side: OauthSide,
        kid: String,
    ) {
        val sql = "UPDATE ${side.table("oauth_signing_keys")} SET last_issued_expires_at = now() - INTERVAL '1 minute' WHERE kid = ?"
        schema.migrator.update(sql, kid) shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(OauthSide::class)
    fun `a host command is accepted once, a revocation goes first and a finished one is not taken again`(side: OauthSide) {
        val rig = Rig(side)
        val kid =
            rig.rows
                .currentSigner()
                ?.key
                ?.kid ?: tx {
                rig.factory
                    .prepare()
                    .also(rig.rows::insertSigner)
                    .kid
            }
        val rotate = rig.command(IssuerKeyAction.ROTATE, kid, acceptedSecondsAgo = 30)
        val revoke = rig.command(IssuerKeyAction.REVOKE, kid)
        rig.commands.accept(rotate) shouldBe true
        rig.commands.accept(rotate) shouldBe false
        rig.commands.accept(revoke) shouldBe true
        rig.commands.pending(10) shouldContainExactly listOf(revoke.commandId, rotate.commandId)

        val taken = tx { rig.commands.takePending(revoke.commandId).shouldNotBeNull() }
        taken.action shouldBe IssuerKeyAction.REVOKE
        taken.jwtType shouldBe side.jwtType
        taken.operatorRef shouldBe "host:alpha"
        taken.progress shouldBe IssuerKeyProgress.ACCEPTED
        rig.commands.keyApplied(revoke.commandId, IssuerKeyProgress.KEY_APPLIED, 2, kid, null) shouldBe 1
        rig.commands.finish(revoke.commandId, IssuerKeyCommandState.APPLIED, null) shouldBe 1
        rig.commands.finish(revoke.commandId, IssuerKeyCommandState.CONFLICT, "late") shouldBe 0
        tx { rig.commands.takePending(revoke.commandId) == null } shouldBe true
        val done = rig.commands.find(revoke.commandId).shouldNotBeNull()
        done.state shouldBe IssuerKeyCommandState.APPLIED
        done.resultKeyRevision shouldBe 2
        done.replacementKid shouldBe kid
        rig.commands.pending(10) shouldContainExactly listOf(rotate.commandId)
        rig.commands.find(UUID.randomUUID()).shouldBeNull()
    }
}
