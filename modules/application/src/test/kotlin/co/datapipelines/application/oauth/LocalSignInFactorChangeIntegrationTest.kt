package co.datapipelines.application.oauth

import co.datapipelines.application.transition.OauthFences
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaService
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.VerifiedSystemGrant
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * #1239 round 3, A4 on PostgreSQL: a factor replacement ends a sign-in without a code as it ends one with MFA, at the
 * member's revocation epoch; a member who never had an authenticator keeps the record through enrolment and loses it at the
 * first replacement; a reset ends only what was signed in before it; and a write that the shipped write authority admitted
 * under the old grant, by the fences that grant itself derives, holds its receipt open until the write settles. Every ending
 * is read at the local application immediately before and after, then after the closure worker settles.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class LocalSignInFactorChangeIntegrationTest {
    private val apps = LocalSignInApps()
    private val world = apps.world
    private val checks = LocalSignInChecks(apps)

    @AfterAll
    fun close() = apps.close()

    @Test
    fun `a replacement by a session either application admits ends the epoch-n member's sign-in without a code`() {
        val sibling = checks.Sibling()
        apps.both.forEach { at ->
            withClue("replacement at ${at.mode}") {
                val member = apps.member().also(apps::password)
                val seed = apps.enrol(member, epoch = ACTIVE_EPOCH)
                val held = checks.holdings(member)
                apps.record(held.record)["revocation_epoch"] shouldBe ACTIVE_EPOCH
                val performer = if (at === apps.local) held.cookie else apps.mfaCookie(member, ACTIVE_EPOCH)
                checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()

                val fresh = replace(at, principal(at, performer), seed)

                checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
                checks.settle()
                held.ended(retired = ACTIVE_EPOCH, cause = REPLACED)
                admittedByBoth(fresh, member, ACTIVE_EPOCH + 1)
                sibling.admittedByBoth()
            }
        }
    }

    @Test
    fun `a member with no authenticator keeps the record through enrolment and loses it at the first replacement`() {
        val sibling = checks.Sibling()
        val member = apps.member().also(apps::password)
        val held = checks.holdings(member)
        apps.record(held.record)["revocation_epoch"] shouldBe 0

        apps.local.mfa.startReplacement(principal(apps.local, held.cookie), "000000", LocalSignInApps.PASSWORD, null) shouldBe
            MfaService.ReplaceStartResult.NoActiveFactor
        stillLive(held)

        val seed = apps.enrol(member)
        stillLive(held)

        val fresh = replace(apps.local, principal(apps.local, held.cookie), seed)
        checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
        checks.settle()
        held.ended(retired = 1, cause = REPLACED)
        admittedByBoth(fresh, member, 2)
        sibling.admittedByBoth()
    }

    @Test
    fun `a sign-in and grant made after a reset and before its delayed settlement stay usable after it`() {
        val member = apps.member()
        val held = checks.holdings(member)
        apps.local.mfa
            .recoverMember(member, null, ADMIN)
            .shouldNotBeNull()
        checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()

        val later =
            apps.local
                .presented(
                    apps.local
                        .signInWithoutCode(member)
                        .shouldNotBeNull()
                        .jwt,
                ).shouldNotBeNull()
        later.pin.revocationEpoch shouldBe 1
        val grant = checks.grant(apps.local, later)
        checks.settle()

        held.ended(retired = 0)
        checks.verify(apps.local, grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        apps.record(later.pin.ceremonyId)["state"] shouldBe "LIVE"
    }

    @Test
    fun `a write admitted under the old grant keeps the reset's receipt pending until the write settles`() {
        val member = apps.member()
        val held = checks.holdings(member)
        val sibling = checks.Sibling()
        SystemWriteRig(world, apps.local.mode).use { rig ->
            val grant = rig.verified(held.grant, rig.reading())
            val write = rig.command(grant, "held", rig.reading())
            val family = familyOf(grant)
            family shouldBe held.family
            withClue("the fences the grant itself derives") {
                write.fenceTargets shouldContain OauthFences.codeChild("system", family).fenceTargets("system").single()
            }
            val decision = rig.admitted(write)
            val beside = rig.verified(sibling.grant, rig.reading())
            val control = rig.admitted(rig.command(beside, "beside", rig.reading()))

            apps.local.mfa
                .recoverMember(member, null, ADMIN)
                .shouldNotBeNull()
            withClue("once the reset has closed the record") {
                rig.admit(rig.command(grant, "after-reset", rig.reading())) shouldBe
                    WriteAdmissionOutcome.Denied(reason = "sign_in_not_live")
            }
            checks.settle()
            withClue("once the worker has closed the family's fence") {
                rig.admit(rig.command(grant, "after-worker", rig.reading())) shouldBe WriteAdmissionOutcome.Denied(reason = "fence_closed")
            }
            checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Refused>()
            checks.receipts(member) shouldBe listOf("factor_reset 0 PENDING")
            checks.due(member)
            checks.settle()
            checks.receipts(member) shouldBe listOf("factor_reset 0 PENDING")
            waitingFor(family) shouldBe listOf(decision)
            val later = rig.admitted(rig.command(beside, "beside-later", rig.reading()))

            committed(decision)
            checks.due(member)
            checks.settle()
            held.ended(retired = 0)
            sibling.admittedByBoth()
            committed(control, later)
        }
    }

    /** What the members of these applications are admitted to do, as the operation a resource route would write under. */
    private fun SystemWriteRig.reading() = operation().copy(action = SystemOauthWorld.READ)

    private fun SystemWriteRig.admitted(command: WriteAdmissionCommand): UUID =
        admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record.decisionId

    /** The family of [grant], by the grant's own row. */
    private fun familyOf(grant: VerifiedSystemGrant): UUID =
        requireNotNull(
            world.owner.queryForObject("SELECT family_id FROM public.oauth_grants WHERE id = ?", UUID::class.java, grant.reference.grantId),
        )

    /** The writes the closure of [family] waits for. */
    private fun waitingFor(family: UUID): List<UUID?> =
        world.owner.queryForList(
            "SELECT d.decision_id FROM public.write_transition_decisions d JOIN public.write_transitions t USING (transition_id) " +
                "WHERE t.target_ref = ?",
            UUID::class.java,
            "oauth:code_child:$family",
        )

    /** The writer committed [decisions], and one turn of the recovery reads that back and settles them. */
    private fun committed(vararg decisions: UUID) {
        decisions.forEach { world.fixture.writer.commit(it) }
        world.fixture.expediteAll()
        world.fixture.runtime.tick()
        withClue("the writes settled") {
            decisions.map { world.count("write_admissions", "decision_id = '$it' AND state = 'committed'") } shouldBe decisions.map { 1 }
        }
    }

    /** Replaces [seed] at [at] for [principal] with current codes: the fresh MFA session the replacement issues. */
    private fun replace(
        at: LocalSignInApps.App,
        principal: AuthenticatedPrincipal,
        seed: String,
    ): String {
        val started =
            at.mfa
                .startReplacement(principal, apps.currentCode(seed), LocalSignInApps.PASSWORD, null)
                .shouldBeInstanceOf<MfaService.ReplaceStartResult.DisplayOnce>()
        val next = apps.currentCode(started.display.manualSecret)
        return at.mfa
            .verifyReplacement(principal, started.rawTxToken, next, null)
            .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
            .session.jwt
    }

    private fun principal(
        at: LocalSignInApps.App,
        cookie: String,
    ): AuthenticatedPrincipal = at.judge(cookie).principal.shouldNotBeNull()

    /** The record and grant of [held] still work at the local application, and the record is still live. */
    private fun stillLive(held: LocalSignInChecks.Holdings) {
        apps.local.presented(held.cookie).shouldNotBeNull()
        checks.verify(apps.local, held.grant).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        apps.record(held.record)["state"] shouldBe "LIVE"
        checks.receipts(held.member) shouldBe emptyList()
    }

    /** The session a replacement issued has MFA at [epoch] and is admitted by both applications. */
    private fun admittedByBoth(
        cookie: String,
        member: UUID,
        epoch: Int,
    ) = apps.both.forEach { app ->
        withClue("fresh session at ${app.mode}") {
            val pin = app.presented(cookie).shouldNotBeNull().pin
            pin.memberId shouldBe member
            pin.factorEpoch shouldBe epoch
            pin.revocationEpoch shouldBe null
        }
    }

    private companion object {
        const val ACTIVE_EPOCH = 3
        const val ADMIN = MfaService.ISSUED_VIA_ADMIN_RECOVERY
        const val REPLACED = "factor_replaced"
    }
}
