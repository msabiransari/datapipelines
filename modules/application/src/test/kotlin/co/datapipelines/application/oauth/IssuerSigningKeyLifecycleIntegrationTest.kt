package co.datapipelines.application.oauth

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.transition.OauthFences
import co.datapipelines.application.transition.TransitionFixture
import co.datapipelines.application.transition.onCleanFixture
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.oauth.IssuerKeyAction
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.WriteAdmissionOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The issuer signing keys and their host-only lifecycle over real PostgreSQL on two replicas (#1239 §A.4, R5-1): the first
 * key, rotation, emergency revocation, a replacement that failed, and who may ask for any of it.
 */
class IssuerSigningKeyLifecycleIntegrationTest {
    private class Rig(
        val f: TransitionFixture,
    ) {
        val one = IssuerKeyReplica(f.jdbc, f.txManager, OauthSide.SYSTEM)
        val two = replica()
        val evidence = ScriptedHostEvidence()
        val lifecycle = one.lifecycle(f.assembly, evidence)
        val other = two.lifecycle(f.assembly, evidence)
        val valid = IssuerKeyAuthority(ScriptedHostEvidence.VALID)

        private fun replica(): IssuerKeyReplica {
            val source = SharedPostgres.dataSource()
            return IssuerKeyReplica(NamedParameterJdbcTemplate(source), DataSourceTransactionManager(source), OauthSide.SYSTEM)
        }

        fun signer(): String = requireNotNull(one.repository.currentSigner()).key.kid

        fun rotate(
            kid: String,
            revision: Long = 1,
            id: UUID = UUID.randomUUID(),
        ) = IssuerKeyCommand.Rotate(id, IssuerKeyReplica.DEPLOYMENT, OauthSide.SYSTEM, kid, revision, "scheduled")

        fun revoke(
            kid: String,
            revision: Long = 1,
            id: UUID = UUID.randomUUID(),
        ) = IssuerKeyCommand.Revoke(id, IssuerKeyReplica.DEPLOYMENT, OauthSide.SYSTEM, kid, revision, "compromised")

        fun submit(command: IssuerKeyCommand) = lifecycle.submit(command, valid, "corr-key")

        fun status(command: IssuerKeyCommand) = lifecycle.status(command, valid)

        fun commands(): Int = f.count("oauth_issuer_key_commands", "TRUE").toInt()

        fun keyRow(kid: String): Map<String, Any?> =
            f.jdbc.queryForMap(
                "SELECT state, retire_cause, private_key_sealed IS NULL AS erased FROM public.oauth_signing_keys WHERE kid = :kid",
                mapOf("kid" to kid),
            )

        fun audited(event: String): Int = f.count("audit_log", "event = '$event' AND details_json->>'correlation_id' = 'corr-key'").toInt()
    }

    private fun onRig(block: Rig.() -> Unit) {
        IssuerKeyReplica.clear()
        SharedPostgres.ownerJdbc.update("DELETE FROM public.audit_log WHERE event LIKE 'auth.oauth_issuer_key.%'")
        onCleanFixture { Rig(it).block() }
        IssuerKeyReplica.clear()
    }

    /** Verifies [token] as a resource server on [replica] does: by the key its header names, read from the primary now. */
    private fun verifies(
        replica: IssuerKeyReplica,
        token: String,
    ): Boolean {
        val jwt = SignedJWT.parse(token)
        val key = replica.keys.verificationKey(jwt.header.keyID) ?: return false
        return jwt.verify(RSASSAVerifier(key.key))
    }

    @Test
    fun `the first authorized mint creates the one key and nothing else does`() {
        onRig {
            one.keys
                .publicKeys()
                .keys
                .shouldBeEmpty()
            shouldThrow<IllegalStateException> {
                one.tx {
                    one.keys.openForMint(one.keys.prepareFirst()) shouldBe true
                    error("the mint is refused after the key was opened")
                }
            }
            f.count("oauth_signing_keys", "TRUE") shouldBe 0
            one.mint().shouldNotBeNull()
            f.count("oauth_signing_keys", "state = 'SIGNING'") shouldBe 1
        }
    }

    @Test
    fun `two replicas minting for the first time share one key`() {
        onRig {
            val barrier = CyclicBarrier(2)
            val pool = Executors.newFixedThreadPool(2)
            val tokens =
                try {
                    listOf(one, two)
                        .map { replica ->
                            pool.submit(
                                Callable {
                                    val first = replica.keys.prepareFirst().shouldNotBeNull()
                                    barrier.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                    replica.mint(first = first)
                                },
                            )
                        }.map { it.get(WAIT_SECONDS, TimeUnit.SECONDS).shouldNotBeNull() }
                } finally {
                    pool.shutdownNow()
                }
            tokens.map { SignedJWT.parse(it).header.keyID }.toSet() shouldBe setOf(signer())
            tokens.forEach { token ->
                verifies(one, token) shouldBe true
                verifies(two, token) shouldBe true
                SignedJWT
                    .parse(token)
                    .header.type.type shouldBe "dp-system+jwt"
            }
            f.count("oauth_signing_keys", "TRUE") shouldBe 1
            val published =
                two.keys
                    .publicKeys()
                    .keys
                    .single()
            published.keyID shouldBe signer()
            published.isPrivate shouldBe false
        }
    }

    @Test
    fun `a rotation keeps what the old key signed and signs with one new key on both replicas`() {
        onRig {
            val old = requireNotNull(one.mint())
            val oldKid = signer()
            val command = rotate(oldKid)
            submit(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>().keyDenied shouldBe false
            keyRow(oldKid)["state"] shouldBe "SIGNING"

            val reports = listOf(lifecycle, other).map { it.applyPending() }

            reports.sumOf { it.applied } shouldBe 1
            val applied = status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
            applied.targetKid shouldBe oldKid
            applied.keyRevision shouldBe 2
            applied.replacementKid shouldBe signer()
            applied.receiptId.shouldBeNull()
            signer() shouldNotBe oldKid
            keyRow(oldKid) shouldBe mapOf("state" to "VERIFYING", "retire_cause" to null, "erased" to true)
            verifies(two, old) shouldBe true
            SignedJWT.parse(two.mint()).header.keyID shouldBe signer()
            two.keys
                .publicKeys()
                .keys
                .map { it.keyID } shouldContainExactlyInAnyOrder listOf(oldKid, signer())
            audited(IssuerKeyAudit.ACCEPTED) shouldBe 1
            audited(IssuerKeyAudit.ROTATED) shouldBe 1
            submit(command) shouldBe applied
            commands() shouldBe 1
        }
    }

    @Test
    fun `a rotated key is retired once its last token expired and is refused from then on`() {
        onRig {
            val short = requireNotNull(one.mint(seconds = 1))
            val oldKid = signer()
            submit(rotate(oldKid))
            lifecycle.applyPending().applied shouldBe 1
            verifies(two, short) shouldBe true
            TransitionFixture.awaitDatabasePast(one.now().plusSeconds(2))

            two.keys
                .publicKeys()
                .keys
                .map { it.keyID } shouldContainExactly listOf(signer())
            one.tx { one.repository.retireSpentVerifiers(10) } shouldBe 1

            keyRow(oldKid) shouldBe mapOf("state" to "RETIRED", "retire_cause" to "rotated", "erased" to true)
            verifies(two, short) shouldBe false
        }
    }

    @Test
    fun `a revoked key is refused on both replicas at once and its command waits for the writes it admitted`() {
        onRig {
            val stolen = requireNotNull(one.mint())
            val kid = signer()
            verifies(two, stolen) shouldBe true
            val fence = OauthFences.signingKey("system", "dp-system+jwt", kid).fenceTargets("system").single()
            val write = f.admit("held", extraFences = setOf(fence)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            val command = revoke(kid)
            submit(command)

            lifecycle.applyPending() shouldBe IssuerKeyReport(waiting = 1)

            verifies(one, stolen) shouldBe false
            verifies(two, stolen) shouldBe false
            keyRow(kid) shouldBe mapOf("state" to "RETIRED", "retire_cause" to "revoked", "erased" to true)
            f.admit("late", extraFences = setOf(fence)) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            val pending = status(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
            pending.keyDenied shouldBe true
            pending.replacementKid shouldBe signer()
            verifies(two, requireNotNull(two.mint())) shouldBe true

            f.writer.commit(write.decisionId)
            f.expediteAll()
            f.runtime.tick()
            other.applyPending() shouldBe IssuerKeyReport(applied = 1)

            val applied = status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
            applied.receiptId shouldBe pending.receiptId
            f.count(
                "oauth_revocations",
                "id = '${applied.receiptId}' AND state = 'SETTLED' AND origin_operator_ref = 'host:alpha'",
            ) shouldBe
                1
            f.count("oauth_revocation_targets", "revocation_id = '${applied.receiptId}'") shouldBe 1
            audited(IssuerKeyAudit.REVOKED) shouldBe 1
        }
    }

    @Test
    fun `a revocation whose replacement cannot be prepared still denies the key and later installs exactly one`() {
        onRig {
            val stolen = requireNotNull(one.mint())
            val kid = signer()
            val command = revoke(kid)
            submit(command)
            one.sealer.failing = true

            lifecycle.applyPending() shouldBe IssuerKeyReport(waiting = 1)

            verifies(two, stolen) shouldBe false
            two.mint().shouldBeNull()
            f.count("oauth_signing_keys", "TRUE") shouldBe 1
            status(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>().replacementKid.shouldBeNull()

            lifecycle.applyPending() shouldBe IssuerKeyReport(waiting = 1)
            other.applyPending() shouldBe IssuerKeyReport(applied = 1)

            val applied = status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
            applied.replacementKid shouldBe signer()
            f.count("oauth_signing_keys", "TRUE") shouldBe 2
            keyRow(kid)["state"] shouldBe "RETIRED"
            requireNotNull(two.mint()).let { verifies(one, it) shouldBe true }
            audited(IssuerKeyAudit.REPLACED) shouldBe 1
        }
    }

    @Test
    fun `a revoked retained verifier needs no replacement and leaves the signer alone`() {
        onRig {
            val old = requireNotNull(one.mint())
            val oldKid = signer()
            submit(rotate(oldKid))
            lifecycle.applyPending()
            val current = signer()
            val command = revoke(oldKid, revision = 2)
            submit(command)

            lifecycle.applyPending() shouldBe IssuerKeyReport(applied = 1)

            status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>().replacementKid.shouldBeNull()
            verifies(two, old) shouldBe false
            signer() shouldBe current
            f.count("oauth_signing_keys", "TRUE") shouldBe 2
        }
    }

    @Test
    fun `a command whose key moved ends as a conflict and changes nothing`() {
        onRig {
            one.mint()
            val kid = signer()
            val stale = rotate(kid, revision = 9)
            val twice = rotate(kid)
            submit(stale)
            submit(twice)
            lifecycle.applyPending() shouldBe IssuerKeyReport(applied = 1, conflicts = 1)
            val late = rotate(kid)
            submit(late)

            lifecycle.applyPending() shouldBe IssuerKeyReport(conflicts = 1)

            status(stale) shouldBe IssuerKeyOutcome.Conflict(stale.commandId, "key_changed")
            status(late) shouldBe IssuerKeyOutcome.Conflict(late.commandId, "key_changed")
            f.count("oauth_signing_keys", "TRUE") shouldBe 2
            audited(IssuerKeyAudit.CONFLICT) shouldBe 2
        }
    }

    @Test
    fun `evidence that does not cover the exact command leaves no trace`() {
        onRig {
            one.mint()
            val command = revoke(signer())
            val otherSide = command.copy(side = OauthSide.BUSINESS, targetKid = "business-${UUID.randomUUID()}")
            val now = one.now()
            val ok = { from: Long, until: Long -> evidence.operator(command, now.plusSeconds(from), now.plusSeconds(until)) }
            val refused = IssuerKeyOutcome.Denied("evidence_refused")
            val shapes: List<(VerifiedHostOperator) -> VerifiedHostOperator?> =
                listOf(
                    { null },
                    { ok(-60, -30) },
                    { ok(30, 60) },
                    { evidence.operator(command, it.validFrom, it.validUntil, deployment = UUID.randomUUID()) },
                    { evidence.operator(command, it.validFrom, it.validUntil, side = OauthSide.BUSINESS) },
                    { evidence.operator(command, it.validFrom, it.validUntil, digest = ByteArray(32)) },
                    { evidence.operator(command, it.validFrom, it.validUntil, kid = "system-${UUID.randomUUID()}") },
                    { evidence.operator(command, it.validFrom, it.validUntil, revision = 2) },
                    { evidence.operator(command, it.validFrom, it.validUntil, action = IssuerKeyAction.ROTATE) },
                    { evidence.operator(command, it.validFrom, it.validUntil, digest = otherSide.digest()) },
                )
            shapes.forEach { shape ->
                evidence.shape = shape
                submit(command) shouldBe refused
                status(command) shouldBe refused
            }
            evidence.shape = { it }
            lifecycle.submit(command, IssuerKeyAuthority("forged"), "corr-key") shouldBe refused
            val elsewhere = one.lifecycle(f.assembly, evidence, deployment = UUID.randomUUID())
            elsewhere.submit(command, valid, "corr-key") shouldBe refused
            submit(revoke("system-${UUID.randomUUID()}")) shouldBe IssuerKeyOutcome.Denied("key_unknown")
            val business =
                IssuerKeyCommand.Revoke(
                    UUID.randomUUID(),
                    IssuerKeyReplica.DEPLOYMENT,
                    OauthSide.BUSINESS,
                    "business-x",
                    1,
                    "test",
                )
            submit(business) shouldBe IssuerKeyOutcome.Denied("side_disabled")

            commands() shouldBe 0
            f.count("audit_log", "event LIKE 'auth.oauth_issuer_key.%'") shouldBe 0
            lifecycle.applyPending() shouldBe IssuerKeyReport()
            submit(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
        }
    }

    @Test
    fun `one command id is one request of one operator, and evidence that expired after acceptance changes nothing`() {
        onRig {
            one.mint()
            val command = revoke(signer())
            submit(command)
            val stored = commandRow(command.commandId)
            submit(
                IssuerKeyCommand.Rotate(command.commandId, command.deploymentId, OauthSide.SYSTEM, command.targetKid, 1, "scheduled"),
            ) shouldBe
                IssuerKeyOutcome.Conflict(command.commandId, "command_changed")
            evidence.operator = "host:beta"
            submit(command) shouldBe IssuerKeyOutcome.Denied("operator_mismatch")
            status(command) shouldBe IssuerKeyOutcome.Denied("operator_mismatch")
            evidence.operator = "host:alpha"
            submit(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
            commandRow(command.commandId) shouldBe stored

            evidence.shape = { null }
            lifecycle.applyPending() shouldBe IssuerKeyReport(applied = 1)
            keyRow(command.targetKid)["state"] shouldBe "RETIRED"
        }
    }

    @Test
    fun `an operator who never saw the answer asks again with new evidence and joins the one acceptance`() {
        onRig {
            one.mint()
            val command = revoke(signer())
            val first = evidence.fresh()
            lifecycle.submit(command, first, "corr-key")
            val stored = acceptance(command.commandId)
            stored.evidence shouldBe HexFormat.of().formatHex(ScriptedHostEvidence.evidenceDigest(first))
            TransitionFixture().use { restarted ->
                val rebuilt =
                    IssuerKeyReplica(
                        restarted.jdbc,
                        restarted.txManager,
                        OauthSide.SYSTEM,
                    ).lifecycle(restarted.assembly, evidence)
                val again = evidence.fresh()
                ScriptedHostEvidence.evidenceDigest(again).toList() shouldNotBe ScriptedHostEvidence.evidenceDigest(first).toList()
                rebuilt.submit(command, again, "corr-again").shouldBeInstanceOf<IssuerKeyOutcome.Pending>()
                acceptance(command.commandId) shouldBe stored
                commands() shouldBe 1
                f.count("audit_log", "event = '${IssuerKeyAudit.ACCEPTED}'") shouldBe 1
                rebuilt.applyPending() shouldBe IssuerKeyReport(applied = 1)
            }
            keyRow(command.targetKid)["state"] shouldBe "RETIRED"
        }
    }

    @Test
    fun `the recovery tick applies a command whose evidence has expired since, without the Business schema`() {
        onRig {
            f.jdbc.jdbcTemplate.queryForObject("SELECT to_regnamespace('business_auth') IS NULL", Boolean::class.java) shouldBe true
            val token = requireNotNull(one.mint())
            val kid = signer()
            val command = revoke(kid)
            val end = one.now().plusSeconds(1)
            evidence.shape = { evidence.operator(command, it.validFrom, end) }
            submit(command).shouldBeInstanceOf<IssuerKeyOutcome.Pending>().keyDenied shouldBe false
            TransitionFixture.awaitDatabasePast(end)
            submit(command) shouldBe IssuerKeyOutcome.Denied("evidence_refused")
            verifies(two, token) shouldBe true

            f.issuerKeys = lifecycle
            f.runtime.tick().failed shouldBe 0

            evidence.shape = { it }
            status(command).shouldBeInstanceOf<IssuerKeyOutcome.Applied>().replacementKid shouldBe signer()
            keyRow(kid)["state"] shouldBe "RETIRED"
            verifies(two, token) shouldBe false
            verifies(one, requireNotNull(two.mint())) shouldBe true
        }
    }

    @Test
    fun `the recovery tick applies accepted commands first and a host process applies none`() {
        onRig {
            one.mint()
            val command = revoke(signer())
            submit(command)
            val host =
                IssuerSigningKeyLifecycle(
                    IssuerKeyReplica.DEPLOYMENT,
                    listOf(two.stores),
                    evidence,
                    two.transactions,
                    AuditLogger(two.jdbc, ObjectMapper()),
                )
            host.isActive shouldBe false
            host.applyPending() shouldBe IssuerKeyReport()
            host.status(command, valid).shouldBeInstanceOf<IssuerKeyOutcome.Pending>().keyDenied shouldBe false

            f.issuerKeys = lifecycle
            f.runtime.tick().failed shouldBe 0

            host.status(command, valid).shouldBeInstanceOf<IssuerKeyOutcome.Applied>()
        }
    }

    @Test
    fun `nothing a host caller or the audit trail receives carries key material or the evidence`() {
        onRig {
            one.mint()
            val command = rotate(signer())
            val sealed = requireNotNull(one.repository.currentSigner()).sealed.decodeToString()
            val secret = Regex("\"d\":\"([^\"]+)\"").find(sealed).shouldNotBeNull().groupValues[1]
            val seen = listOf(submit(command).toString(), lifecycle.applyPending().toString(), status(command).toString(), valid.toString())
            val rows =
                f.jdbc.queryForList(
                    "SELECT details_json::text FROM audit_log WHERE event LIKE 'auth.oauth_issuer_key.%'",
                    emptyMap<String, Any>(),
                    String::class.java,
                ) +
                    commandRow(command.commandId)
            rows shouldHaveSize 3
            (seen + rows).forEach { text ->
                requireNotNull(text) shouldNotContain secret
                text shouldNotContain ScriptedHostEvidence.VALID
            }
        }
    }

    private data class Acceptance(
        val evidence: String,
        val at: String,
    )

    /** What the stored command keeps of its one acceptance. */
    private fun Rig.acceptance(id: UUID): Acceptance =
        requireNotNull(
            f.jdbc.queryForObject(
                "SELECT encode(evidence_digest, 'hex') AS evidence, accepted_at::text AS at " +
                    "FROM public.oauth_issuer_key_commands WHERE command_id = :id",
                mapOf("id" to id),
            ) { rs, _ -> Acceptance(rs.getString("evidence"), rs.getString("at")) },
        )

    private fun Rig.commandRow(id: UUID): String =
        requireNotNull(
            f.jdbc.queryForObject(
                "SELECT to_jsonb(c)::text FROM public.oauth_issuer_key_commands c WHERE command_id = :id",
                mapOf("id" to id),
                String::class.java,
            ),
        )

    private companion object {
        const val WAIT_SECONDS = 30L
    }
}
