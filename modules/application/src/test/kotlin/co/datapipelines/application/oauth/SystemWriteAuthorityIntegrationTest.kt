package co.datapipelines.application.oauth

import co.datapipelines.application.admission.AdmissionSamples
import co.datapipelines.application.admission.ScriptedWriter
import co.datapipelines.application.admission.VerifiedLeaseOutcome
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.PresentedSignIn
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.SystemWriteTarget
import co.datapipelines.authorization.VerifiedSystemGrant
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Writes under a System OAuth grant through the shipped F02 admission, and what may be told of them later (#1239 §A.4). */
class SystemWriteAuthorityIntegrationTest {
    @Test
    fun `an admitted write stores the grant that admitted it in the same transaction`() {
        SystemWriteRig.use { rig ->
            val grant = rig.verified(rig.world.memberBearer())
            val admitted = rig.admit(rig.command(grant, "w1")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            admitted.record.fenceEpochs.keys shouldBe
                grant
                    .fencesFor(admitted.record.authority)
                    .map(
                        rig.world.fixture.digests::fenceKey,
                    ).toSet()
            rig.provenance(admitted.record.decisionId, grant.reference.grantId) shouldBe 1

            rig.onAdmitted = WriteAdmissionHook { error("the last step of the admission fails") }
            shouldThrow<IllegalStateException> { rig.admit(rig.command(grant, "w2")) }
            withClue("a failed admission leaves neither the write nor its provenance") {
                rig.world.count("oauth_write_provenance") shouldBe 1
                rig.world.count("write_admissions", "client_id = '${rig.world.browser}'") shouldBe 1
            }
        }
    }

    @Test
    fun `a write is refused when its grant, context or target is not what it says`() {
        SystemWriteRig.use { rig ->
            val grant = rig.verified(rig.world.memberBearer())
            val command = rig.command(grant, "w1")
            val reference = requireNotNull(command.authority.oauthGrant)
            listOf(
                "oauth_grant_missing" to command.authority.copy(oauthGrant = null),
                "grant_missing" to command.authority.copy(oauthGrant = reference.copy(grantId = UUID.randomUUID())),
                "context_mismatch" to command.authority.copy(roleId = "workspace_admin"),
                "context_mismatch" to command.authority.copy(sessionRevision = 99),
                "target_mismatch" to command.authority.copy(datasourceId = "another"),
                "target_mismatch" to command.authority.copy(resourceWorkspaceId = rig.world.otherWorkspace.toString()),
            ).forEach { (reason, authority) ->
                withClue(reason) { rig.admit(command.copy(authority = authority)) shouldBe WriteAdmissionOutcome.Denied(reason = reason) }
            }
            rig.admit(command.copy(fenceTargets = command.fenceTargets.drop(1).toSet())) shouldBe
                WriteAdmissionOutcome.Conflict(code = "application.context_changed", reason = "fence_set_drift")
            rig.world.count("write_admissions", "client_id = '${rig.world.browser}'") shouldBe 0
        }
    }

    @Test
    fun `what ended between the check and the admission admits nothing`() {
        SystemWriteRig.use { rig ->
            val bearer = rig.world.memberBearer()
            val command = rig.command(rig.verified(bearer), "w1")
            rig.revoke(bearer) shouldBe RevokeOutcome.Done
            rig.admit(command) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            val second = rig.command(rig.verified(rig.world.memberBearer()), "w2")
            rig.world.signOut(rig.world.last)
            rig.admit(second).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            rig.world.count("write_admissions", "client_id = '${rig.world.browser}'") shouldBe 0
        }
    }

    @Test
    fun `a new token of the same sign-in reads the same result and never writes again`() {
        SystemWriteRig.use { rig ->
            val signIn = rig.world.signIn()
            val first = rig.verified(rig.world.memberBearer(signIn))
            val admitted = rig.admit(rig.command(first, "w1")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            rig.world.owner.update(
                "UPDATE public.oauth_grants SET issued_at = now() - INTERVAL '20 minutes', expires_at = now() - INTERVAL '10 minutes' " +
                    "WHERE id = ?",
                first.reference.grantId,
            )
            val fresh = rig.verified(rig.world.memberBearer(signIn))
            withClue("a natural expiry of the first token does not hide the result") {
                val again = rig.admit(rig.command(fresh, "w1")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                again.replayed shouldBe true
                again.record.decisionId shouldBe admitted.record.decisionId
            }
            rig.world.count("write_admissions", "client_id = '${rig.world.browser}'") shouldBe 1
            rig.provenance(admitted.record.decisionId, first.reference.grantId) shouldBe 1
        }
    }

    @Test
    fun `a write that committed is told again to a fresh token and after a restart, and is never run again`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val first =
                SystemWriteRig(world).use { rig ->
                    rig.writes().use { writes ->
                        val written = rig.write(writes, world.memberBearer(signIn), "w1")
                        written.replayed shouldBe false
                        listOf(writes.runs.get(), writes.leases) shouldBe listOf(1, 1)
                        rig.write(writes, world.memberBearer(signIn), "w1") shouldBe written.copy(replayed = true)
                        listOf(writes.runs.get(), writes.leases) shouldBe listOf(1, 1)
                        written
                    }
                }
            SystemWriteRig(world).use { rig ->
                rig.writes().use { writes ->
                    rig.write(writes, world.memberBearer(signIn), "w1") shouldBe first.copy(replayed = true)
                    listOf(writes.runs.get(), writes.leases) shouldBe listOf(0, 0)
                    withClue("another write runs here, so the count can move") {
                        rig.write(writes, world.memberBearer(signIn), "w2").replayed shouldBe false
                        writes.runs.get() shouldBe 1
                    }
                }
            }
            world.count("write_admissions", "client_id = '${world.browser}' AND state = 'committed'") shouldBe 2
        }
    }

    @Test
    fun `a new token never stands in for the revoked one a write came from`() {
        SystemWriteRig.use { rig ->
            val signIn = rig.world.signIn()
            val bearer = rig.world.memberBearer(signIn)
            val admitted = rig.admit(rig.command(rig.verified(bearer), "w1")).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val fresh = rig.verified(rig.world.memberBearer(signIn))
            rig.disclosure(rig.command(fresh, "w1"), admitted.record.decisionId).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
            withClue("the revocation is in force at once and answers when the write under it settled") {
                rig.revoke(bearer) shouldBe RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
            }
            rig.disclosure(rig.command(fresh, "w1"), admitted.record.decisionId) shouldBe
                LiveAuthorityVerdict.Denied("admission_fence_closed")
            rig.admit(rig.command(fresh, "w1")).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        }
    }

    @Test
    fun `a result is withheld from another sign-in, without provenance and after altered pins`() {
        SystemWriteRig.use { rig ->
            val signIn = rig.world.signIn()
            val grant = rig.verified(rig.world.memberBearer(signIn))
            val command = rig.command(grant, "w1")
            val decision =
                rig
                    .admit(command)
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            val other = rig.command(rig.verified(rig.world.memberBearer()), "w1")
            rig.disclosure(other, decision) shouldBe LiveAuthorityVerdict.Denied("original_context_mismatch")
            val digest =
                rig.world.owner.queryForObject("SELECT pins_digest FROM public.oauth_write_provenance", ByteArray::class.java)
            rig.world.owner.update("UPDATE public.oauth_write_provenance SET pins_digest = ?", ByteArray(32))
            rig.disclosure(command, decision) shouldBe LiveAuthorityVerdict.Denied("original_pins_changed")
            rig.world.owner.update("UPDATE public.oauth_write_provenance SET pins_digest = ?", digest)
            rig.disclosure(command, decision).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
            rig.disclosureUnderQuarantinedKey(grant, signIn, decision) shouldBe
                LiveAuthorityVerdict.Denied("issuer_key_withdrawn")
            rig.world.owner.update("DELETE FROM public.oauth_write_provenance")
            rig.disclosure(command, decision) shouldBe LiveAuthorityVerdict.Denied("oauth_provenance_missing")
        }
    }

    @Test
    fun `a System-scope service write is bound to the target the registry names`() {
        SystemWriteRig.use { rig ->
            val world = rig.world
            val actions = listOf(SystemOauthWorld.action(SystemWriteRig.ACTION))
            world.access.admissions.remove(world.admissionOf(world.service).id)
            val admission = world.admit(world.service, world.serviceUser, null, actions)
            val grant = rig.verified(world.serviceBearer())
            val command = rig.command(grant, "s1")
            command.authority.roleId shouldBe admission.id.toString()

            rig.target = SystemWriteTarget(world.otherWorkspace, SystemWriteRig.DATASOURCE)
            rig.admit(command) shouldBe WriteAdmissionOutcome.Denied(reason = "target_mismatch")
            rig.target = null
            rig.admit(command) shouldBe WriteAdmissionOutcome.Denied(reason = "target_mismatch")
            world.count("write_admissions", "client_id = '${world.service}'") shouldBe 0

            rig.target = SystemWriteTarget(world.workspace, SystemWriteRig.DATASOURCE)
            val decision =
                rig
                    .admit(command)
                    .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                    .record.decisionId
            val stored = requireNotNull(rig.store.findAdmission(decision)).authority
            Triple(stored.roleId, stored.resourceWorkspaceId, stored.datasourceId) shouldBe
                Triple(admission.id.toString(), world.workspace.toString(), SystemWriteRig.DATASOURCE)
            (stored.workspaceId == null && stored.tenantId == null) shouldBe true
            rig.disclosure(command, decision).shouldBeInstanceOf<LiveAuthorityVerdict.Current>()
            withClue("a target that moved since withholds the result") {
                rig.target = SystemWriteTarget(world.otherWorkspace, SystemWriteRig.DATASOURCE)
                rig.disclosure(command, decision) shouldBe LiveAuthorityVerdict.Denied("target_mismatch")
            }
            withClue("a writer registered for another workspace is never leased for it") {
                ScriptedWriter().use { writer ->
                    val deadline = Instant.now().plusSeconds(5)
                    writer.activated().settlement.acquireVerifiedLease(
                        AdmissionSamples.DATASOURCE_ID,
                        stored.resourceWorkspaceId,
                        deadline,
                    ) shouldBe
                        VerifiedLeaseOutcome.Refused("writer_workspace_mismatch")
                    writer.leases.get() shouldBe 0
                }
            }
        }
    }

    /** The original grant's key was set aside by a restore; the presented token is of the key that signs now. */
    private fun SystemWriteRig.disclosureUnderQuarantinedKey(
        original: VerifiedSystemGrant,
        signIn: PresentedSignIn,
        decisionId: UUID,
    ): LiveAuthorityVerdict {
        val first = original.reference.grantId
        val fresh = verified(world.memberBearer(signIn))
        val quarantined = UUID.randomUUID()
        world.owner.update(
            "INSERT INTO public.oauth_signing_keys (id, kid, jwt_type, state, public_jwk_json, authorization_epoch, created_at, " +
                "retired_at, retire_cause) SELECT ?, 'system-' || ?, jwt_type, 'QUARANTINED', " +
                "jsonb_set(public_jwk_json, '{kid}', to_jsonb('system-' || ?)), authorization_epoch, now(), now(), 'restored' " +
                "FROM public.oauth_signing_keys LIMIT 1",
            quarantined,
            quarantined.toString(),
            quarantined.toString(),
        )
        val signer = world.owner.queryForObject("SELECT signing_key_id FROM public.oauth_grants WHERE id = ?", UUID::class.java, first)
        world.owner.update("UPDATE public.oauth_grants SET signing_key_id = ? WHERE id = ?", quarantined, first)
        val presented = command(fresh, "w1").authority
        return authority.requireDisclosureAllowed(presented, decisionId).also {
            world.owner.update("UPDATE public.oauth_grants SET signing_key_id = ? WHERE id = ?", signer, first)
        }
    }

    private fun SystemWriteRig.revoke(bearer: String) = world.replicaB.backend.revoke(RevokeRequest(bearer, world.browser, null), "test")

    private fun SystemWriteRig.provenance(
        decisionId: UUID,
        grantId: UUID,
    ) = world.count("oauth_write_provenance", "decision_id = '$decisionId' AND grant_id = '$grantId'")

    private fun SystemWriteRig.disclosure(
        command: WriteAdmissionCommand,
        decisionId: UUID,
    ) = authority.requireDisclosureAllowed(command.authority, decisionId)
}
