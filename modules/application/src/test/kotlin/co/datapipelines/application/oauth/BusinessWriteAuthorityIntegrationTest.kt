package co.datapipelines.application.oauth

import co.datapipelines.application.admission.SettledWriteExecutionOutcome
import co.datapipelines.application.business.SampleWrite
import co.datapipelines.application.registry.EntryWorld
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.DelegationWithdrawalOutcome
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.contextFor
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** Writes under a Business OAuth grant through the shipped F02 admission, and what may be told of them later (#1239 §A.4). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessWriteAuthorityIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    private fun over(block: (BusinessWriteRig) -> Unit) = BusinessWriteRig.use(BusinessDelegationWorld(rig), block)

    @Test
    fun `an admitted write stores the grant that admitted it and links its whole lineage`() =
        over { writes ->
            val grant = writes.verified()
            val command = writes.command(grant, "w1")
            val record = writes.admitted(command).record
            record.fenceEpochs.keys shouldBe command.fenceTargets.map(writes.digests::fenceKey).toSet()
            withClue("the stored context names no grant; the provenance does") {
                writes.assembly.store
                    .findAdmission(record.decisionId)
                    ?.authority shouldBe record.authority.copy(oauthGrant = null)
            }
            writes.provenance("decision_id = '${record.decisionId}' AND grant_id = '${grant.reference.grantId}'") shouldBe 1
        }

    @Test
    fun `a write is refused when its grant or its context is not what it says`() =
        over { writes ->
            val command = writes.command(writes.verified(), "w1")
            val authority = command.authority
            val reference = requireNotNull(authority.oauthGrant)
            listOf(
                "wrong_side_grant" to authority.copy(oauthGrant = reference.copy(side = RegistrySide.SYSTEM)),
                "grant_missing" to authority.copy(oauthGrant = reference.copy(grantId = UUID.randomUUID())),
                "invalid_resource_workspace" to authority.copy(resourceWorkspaceId = "not-an-id"),
                "context_mismatch" to authority.copy(roleId = UUID.randomUUID().toString()),
                "context_mismatch" to authority.copy(sessionRevision = 99),
                "context_mismatch" to authority.copy(audience = "https://api.example.test/other"),
            ).forEach { (reason, altered) ->
                withClue(reason) { writes.admit(command.copy(authority = altered)) shouldBe WriteAdmissionOutcome.Denied(reason = reason) }
            }
            writes.admit(command.copy(fenceTargets = command.fenceTargets.drop(1).toSet())) shouldBe
                WriteAdmissionOutcome.Conflict(code = "application.context_changed", reason = "fence_set_drift")
            writes.admissions() shouldBe 0
            writes.provenance() shouldBe 0
        }

    @Test
    fun `what ended between the check and the admission admits nothing`() =
        over { writes ->
            val bearer = writes.bearer()
            val command = writes.command(writes.verified(bearer), "w1")
            writes.revoke(bearer) shouldBe RevokeOutcome.Done
            writes.admit(command) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            val session = writes.world.verified(writes.world.people.session(writes.world.person))
            val second = writes.command(writes.verified(writes.bearer(session)), "w2")
            writes.world.sql("UPDATE business_auth.sessions SET state = 'REVOKED', ended_at = now() WHERE sid = ?", session.sid)
            writes.admit(second).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            writes.admissions() shouldBe 0
        }

    @Test
    fun `a new token of the same session reads the same result until a revocation ends them all`() =
        over { writes ->
            val bearer = writes.bearer()
            val first = writes.verified(bearer)
            val decision = writes.admitted(writes.command(first, "w1")).record.decisionId
            val fresh = writes.command(writes.verified(), "w1")
            withClue("a natural expiry of the first token does not hide the result") {
                writes.world.sql(
                    "UPDATE business_auth.oauth_grants SET issued_at = now() - INTERVAL '14 minutes', " +
                        "expires_at = now() - INTERVAL '1 minute' WHERE id = ?",
                    first.reference.grantId,
                )
                val again = writes.admitted(fresh)
                again.replayed shouldBe true
                again.record.decisionId shouldBe decision
                writes.admissions() shouldBe 1
            }
            writes.world.sql(
                "UPDATE business_auth.oauth_grants SET issued_at = now(), expires_at = now() + INTERVAL '10 minutes' WHERE id = ?",
                first.reference.grantId,
            )
            writes.revoke(bearer) shouldBe RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            writes.disclosure(fresh, decision) shouldBe LiveAuthorityVerdict.Denied("grant_ended")
            writes.admit(fresh).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        }

    @Test
    fun `a write that committed is told again to a fresh token and after a restart, and is never run again`() {
        val world = BusinessDelegationWorld(rig)
        lateinit var first: SettledWriteExecutionOutcome.Committed
        BusinessWriteRig.use(world) { rig ->
            rig.writes().use { writes ->
                first = rig.write(writes, rig.bearer(), "w1")
                first.replayed shouldBe false
                listOf(writes.runs.get(), writes.leases) shouldBe listOf(1, 1)
                rig.write(writes, rig.bearer(), "w1") shouldBe first.copy(replayed = true)
                listOf(writes.runs.get(), writes.leases) shouldBe listOf(1, 1)
            }
        }
        BusinessWriteRig.use(world) { rig ->
            rig.writes().use { writes ->
                rig.write(writes, rig.bearer(), "w1") shouldBe first.copy(replayed = true)
                listOf(writes.runs.get(), writes.leases) shouldBe listOf(0, 0)
                withClue("another write runs here, so the count can move") {
                    rig.write(writes, rig.bearer(), "w2").replayed shouldBe false
                    writes.runs.get() shouldBe 1
                }
                rig.admissions() shouldBe 2
            }
        }
    }

    @Test
    fun `a result is withheld from another session, after altered pins and without provenance`() =
        over { writes ->
            val command = writes.command(writes.verified(), "w1")
            val decision = writes.admitted(command).record.decisionId
            val world = writes.world
            val other = world.verified(world.people.session(world.person))
            writes.disclosure(writes.command(writes.verified(writes.bearer(other)), "w1"), decision) shouldBe
                LiveAuthorityVerdict.Denied("original_context_mismatch")
            val owner = rig.bed.migrator
            val digest = owner.queryForObject("SELECT pins_digest FROM business_auth.oauth_write_provenance", ByteArray::class.java)
            world.sql("UPDATE business_auth.oauth_write_provenance SET pins_digest = ?", ByteArray(32))
            writes.disclosure(command, decision) shouldBe LiveAuthorityVerdict.Denied("original_pins_changed")
            world.sql("UPDATE business_auth.oauth_write_provenance SET pins_digest = ?", digest)
            writes.disclosure(command, decision).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
            world.sql("DELETE FROM business_auth.oauth_write_provenance")
            writes.disclosure(command, decision) shouldBe LiveAuthorityVerdict.Denied("oauth_provenance_missing")
        }

    @Test
    fun `an ordinary Business write needs no grant, and learns nothing of one that had one`() =
        over { writes ->
            val session = writes.world.session
            val selected = requireNotNull(session.selection)
            val sample =
                SampleWrite(
                    subject = selected.principalId,
                    clientId = session.clientId,
                    assignmentId = selected.assignmentId,
                    roleId = selected.roleId,
                    sid = session.sid,
                    audience = EntryWorld.AUDIENCE,
                )
            val ordinary =
                sample.command(
                    rig.bed,
                    writes.world.people.biz
                        .now(),
                )
            val own = writes.admitted(ordinary).record.decisionId
            writes.provenance() shouldBe 0
            writes.disclosure(ordinary, own).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()

            val command = writes.command(writes.verified(), "w1")
            val decision = writes.admitted(command).record.decisionId
            val withoutGrant = command.copy(authority = command.authority.copy(oauthGrant = null))
            writes.disclosure(withoutGrant, decision) shouldBe LiveAuthorityVerdict.Denied("oauth_grant_missing")
        }

    @Test
    fun `an adapter that cannot judge OAuth grants refuses them`() {
        val world = BusinessDelegationWorld(rig)
        rig.bed.withOauthWrites(BusinessOauthFacade::provenanceHook) { assembly ->
            val writes = BusinessWriteRig(world, assembly)
            writes.admit(writes.command(writes.verified(), "w1")) shouldBe
                WriteAdmissionOutcome.Denied(reason = "oauth_grant_not_judged")
        }
    }

    @Test
    fun `a backend writes as itself for the person, the confirmed operation only, until they withdraw`() =
        over { writes ->
            val world = writes.world
            val grant = writes.delegated()
            grant.contextFor(writes.operation(resourceId = "card-2")) shouldBe null
            val command = writes.command(grant, "d1")
            val record = writes.admitted(command).record
            Triple(record.authority.callerKind, record.authority.callerId, record.authority.subjectId) shouldBe
                Triple(WriteCallerKind.DELEGATED, world.backend.id.toString(), world.person.principalId.toString())
            record.authority.clientId shouldBe world.session.clientId.toString()

            withClue("an altered operation never matches the confirmed one") {
                val moved = command.copy(retryKey = "d2", authority = command.authority.copy(resourceId = "card-2"))
                writes.admit(moved) shouldBe WriteAdmissionOutcome.Denied(reason = "operation_outside_grant")
            }
            withClue("the withdrawal is in force at once and ends when the admitted write settled") {
                world.withdraw() shouldBe DelegationWithdrawalOutcome.Settling
                writes.disclosure(command, record.decisionId).shouldBeInstanceOf<LiveAuthorityVerdict.Denied>()
                writes.admit(command.copy(retryKey = "d3")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
                writes.settleWrites()
                world.withdraw() shouldBe DelegationWithdrawalOutcome.Ended
            }
            withClue("the person's own access goes on") {
                world
                    .verify(writes.bearer(), EntryWorld.AUDIENCE, BusinessBearerMode.ORDINARY)
                    .shouldBeInstanceOf<BusinessGrantVerdict.Active>()
            }
        }

    private fun BusinessWriteRig.revoke(bearer: String): RevokeOutcome =
        world.people.replicaB.issuer.oauth
            .revoke(RevokeRequest(bearer, world.people.app.clientId, null), UUID.randomUUID().toString())
}
