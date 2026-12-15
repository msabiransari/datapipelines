package co.datapipelines.application.transition

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.ProofPresenter
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionLifecycle
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionProofKind
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteFence
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Unit checks of the pins codec, the transition digests, the revalidator's reopen rules and the worker limits. */
class TransitionUnitsTest {
    private val adm = WriteAdmissionDigests(ByteArray(32) { 3 })
    private val digests = TransitionDigests(adm)
    private val sid = UUID.fromString("40000000-0000-4000-8000-000000000001")
    private val switchPins = TransitionPins("tenant-1", 1, targetId = "tenant-2", targetRevision = 1, grantPins = listOf("g2", "g1"))

    @Test
    fun `the pins codec writes and reads exactly each action's keys`() {
        val samples =
            mapOf(
                TransitionAction.CONTEXT_SWITCH to switchPins,
                TransitionAction.ACTING_START to switchPins.copy(delegationId = "d", expiresAt = Instant.parse("2026-12-15T12:00:00Z")),
                TransitionAction.ACTING_END to TransitionPins("s", 1),
                TransitionAction.LOGOUT to TransitionPins("s", 1),
                TransitionAction.GRANT_REMOVAL to TransitionPins("g", 1, grantPins = listOf("g")),
                TransitionAction.AUTHORITY_INVALIDATION to TransitionPins("p", 1, targetId = "p"),
                TransitionAction.ACCESS_REDUCTION to
                    TransitionPins("graph", 1, targetRevision = 2, operationPins = listOf("op"), approvalId = "a"),
            )
        samples.forEach { (action, pins) ->
            val json = TransitionPinsCodec.encode(action, "client", pins)
            val decoded = TransitionPinsCodec.decode(action, "client", json)
            decoded shouldBe pins.copy(grantPins = pins.grantPins.sorted())
        }
        invalidPinCodecCases(samples).forEach { shouldThrow<IllegalArgumentException> { it() } }
        TransitionPinsCodec.encode(TransitionAction.LOGOUT, "SENTINEL-CLIENT", TransitionPins("s", 1)) shouldNotContain "secret"
    }

    private fun invalidPinCodecCases(samples: Map<TransitionAction, TransitionPins>): List<() -> Any> =
        listOf(
            { TransitionPinsCodec.encode(TransitionAction.LOGOUT, "c", switchPins) },
            {
                TransitionPinsCodec.encode(
                    TransitionAction.CONTEXT_SWITCH,
                    "c",
                    TransitionPins("s", 1, targetId = "t", targetRevision = 1),
                )
            },
            { TransitionPinsCodec.encode(TransitionAction.CONTEXT_SWITCH, "c", TransitionPins("s", 1, grantPins = listOf("g"))) },
            {
                TransitionPinsCodec.encode(
                    TransitionAction.ACCESS_REDUCTION,
                    "c",
                    TransitionPins("s", 1, targetRevision = 2, approvalId = "a"),
                )
            },
            { TransitionPinsCodec.decode(TransitionAction.LOGOUT, "c", "[]") },
            {
                TransitionPinsCodec.decode(
                    TransitionAction.LOGOUT,
                    "c",
                    """{"v":1,"action":"session.logout","client_id":"c","source_id":"s"}""",
                )
            },
            {
                TransitionPinsCodec.decode(
                    TransitionAction.LOGOUT,
                    "c",
                    """{"v":2,"action":"session.logout","client_id":"c","source_id":"s","source_revision":1}""",
                )
            },
            {
                TransitionPinsCodec.decode(
                    TransitionAction.LOGOUT,
                    "other",
                    """{"v":1,"action":"session.logout","client_id":"c","source_id":"s","source_revision":1}""",
                )
            },
            {
                TransitionPinsCodec.decode(
                    TransitionAction.GRANT_REMOVAL,
                    "c",
                    """{"v":1,"action":"grant.remove","client_id":"c","source_id":"s","source_revision":1,"grant_pins":[1]}""",
                )
            },
            {
                val json = TransitionPinsCodec.encode(TransitionAction.ACTING_START, "c", samples.getValue(TransitionAction.ACTING_START))
                TransitionPinsCodec.decode(TransitionAction.ACTING_START, "c", json.replace("2026-12-15T12:00:00Z", "noon"))
            },
            {
                TransitionPinsCodec.decode(
                    TransitionAction.LOGOUT,
                    "c",
                    """{"v":1,"action":"session.logout","client_id":"c","source_id":1,"source_revision":1}""",
                )
            },
        )

    @Test
    fun `transition digests separate commands, bind every presenter field and never reuse admission domains`() {
        val context = context()
        val command = TransitionCommand(TransitionAction.CONTEXT_SWITCH, "retry-1", ClosureScope.Session(sid), 1, "tenant-2", switchPins)
        val id = digests.commandId(command, context)
        id shouldBe digests.commandId(command.copy(targetRef = "tenant-3"), context)
        id shouldNotBe digests.commandId(command.copy(retryId = "retry-2"), context)
        id shouldNotBe digests.commandId(command, context(sid = UUID.randomUUID()))
        val keys = listOf(adm.fenceKey(FenceTarget("ns", FenceDimension.SESSION, listOf(sid.toString()))))
        val digest = digests.commandDigest(id, command, context, keys)
        digest shouldBe digests.commandDigest(id, command.copy(pins = switchPins.copy(grantPins = listOf("g1", "g2"))), context, keys)
        digest shouldNotBe digests.commandDigest(id, command.copy(targetRef = "tenant-3"), context, keys)
        digest shouldNotBe digests.commandDigest(id, command.copy(expectedRevision = 2), context, keys)
        digest shouldNotBe digests.commandDigest(id, command, context, emptyList())

        val presenter = ProofPresenter("client-1", "user-1", "user-1", null, sid, Digest32.of(ByteArray(32) { 9 }))
        val proof = digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter, "secret")
        val variants =
            listOf(
                digests.proofDigest(TransitionProofKind.ADMIN, UUID(0, 1), "ns", presenter, "secret"),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 2), "ns", presenter, "secret"),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns2", presenter, "secret"),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter.copy(clientId = "c2"), "secret"),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter.copy(actorId = "a"), "secret"),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter.copy(sid = UUID.randomUUID()), "secret"),
                digests.proofDigest(
                    TransitionProofKind.BROWSER,
                    UUID(0, 1),
                    "ns",
                    presenter.copy(originalProofDigest = Digest32.of(ByteArray(32))),
                    "secret",
                ),
                digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter, "secret2"),
            )
        variants.forEach { it shouldNotBe proof }
        TransitionDigests.same(proof, digests.proofDigest(TransitionProofKind.BROWSER, UUID(0, 1), "ns", presenter, "secret")) shouldBe true
        TransitionDigests.same(proof, variants.first()) shouldBe false
        val secrets = (1..64).map { digests.newSecret() }.toSet()
        secrets.size shouldBe 64
        secrets.forEach { it.length shouldBe 43 }
        shouldThrow<IllegalArgumentException> { adm.namespacedDigest("write-command-id-v1", listOf("x")) }
        digests.advisoryKey(id) shouldBe
            java.nio.ByteBuffer
                .wrap(id.bytes())
                .int
    }

    @Test
    fun `the revalidator reopens only what an action may reopen and provisions only an acting session`() {
        val session = FenceTarget("ns", FenceDimension.SESSION, listOf(sid.toString()))
        val binding = FenceTarget("ns", FenceDimension.OPERATION_BINDING, listOf("role:r1"))
        val own = listOf(TransitionFence(adm.fenceKey(session), 2), TransitionFence(adm.fenceKey(binding), 2))

        fun decide(
            action: TransitionAction,
            applied: TargetApplyOutcome,
            evidence: EligibilityEvidence = EligibilityEvidence.Observed(Instant.EPOCH, true, "ok"),
            verdict: EligibilityVerdict = EligibilityVerdict.Eligible,
        ): Revalidation =
            TransitionRevalidator(FixedEligibility(verdict), { _, _ -> applied }, adm)
                .checkAndApply(FinalizingTransition(view(action), evidence, own, Instant.EPOCH), emptyMap())

        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(reopen = setOf(session)))
            .shouldBeInstanceOf<Revalidation.Apply>()
            .reopen shouldContainExactly listOf(own[0])
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(reopen = setOf(binding))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_REOPEN_REFUSED)
        decide(
            TransitionAction.ACCESS_REDUCTION,
            TargetApplyOutcome.Applied(reopen = setOf(binding)),
        ).shouldBeInstanceOf<Revalidation.Apply>()
        decide(TransitionAction.ACCESS_REDUCTION, TargetApplyOutcome.Applied(reopen = setOf(session))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_REOPEN_REFUSED)
        decide(TransitionAction.LOGOUT, TargetApplyOutcome.Applied(reopen = setOf(session))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_REOPEN_REFUSED)
        val foreign = FenceTarget("ns", FenceDimension.SESSION, listOf(UUID.randomUUID().toString()))
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(reopen = setOf(foreign))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_REOPEN_REFUSED)
        decide(TransitionAction.ACTING_START, TargetApplyOutcome.Applied(provision = setOf(foreign)))
            .shouldBeInstanceOf<Revalidation.Apply>()
            .provision shouldBe adm.fenceKey(foreign)
        decide(TransitionAction.ACTING_START, TargetApplyOutcome.Applied()) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_PROVISION_REFUSED)
        decide(TransitionAction.ACTING_START, TargetApplyOutcome.Applied(provision = setOf(session))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_PROVISION_REFUSED)
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(provision = setOf(foreign))) shouldBe
            Revalidation.Fail(TransitionRevalidator.REASON_PROVISION_REFUSED)
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Changed("c")) shouldBe Revalidation.Fail("c")
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Unavailable("u")) shouldBe Revalidation.Retry("u")
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(), verdict = EligibilityVerdict.Changed("x")) shouldBe
            Revalidation.Fail("x")
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(), verdict = EligibilityVerdict.Unavailable("y")) shouldBe
            Revalidation.Retry("y")
        decide(TransitionAction.CONTEXT_SWITCH, TargetApplyOutcome.Applied(), evidence = EligibilityEvidence.Unavailable("z")) shouldBe
            Revalidation.Retry("z")
        decide(
            TransitionAction.CONTEXT_SWITCH,
            TargetApplyOutcome.Applied(),
            evidence = EligibilityEvidence.Observed(Instant.EPOCH, false, "gone"),
        ) shouldBe
            Revalidation.Fail("gone")
    }

    @Test
    fun `an adapter that throws is uncertain, at the recheck and at the apply`() {
        val throwing =
            object : TransitionEligibility {
                override fun gather(
                    transition: TransitionView,
                    deadline: Instant,
                ): EligibilityEvidence = error("unused")

                override fun recheck(
                    transition: TransitionView,
                    evidence: EligibilityEvidence,
                    lockedEpochs: Map<Digest32, Long>,
                    now: Instant,
                ): EligibilityVerdict = error("domain hook failed")
            }
        val finalizing =
            FinalizingTransition(
                view(TransitionAction.LOGOUT),
                EligibilityEvidence.Observed(Instant.EPOCH, true, "ok"),
                emptyList(),
                Instant.EPOCH,
            )
        val uncertain = Revalidation.Retry(TransitionRevalidator.REASON_ADAPTER_FAILED)
        TransitionRevalidator(throwing, { _, _ -> TargetApplyOutcome.Applied() }, adm).checkAndApply(finalizing, emptyMap()) shouldBe
            uncertain
        TransitionRevalidator(FixedEligibility(EligibilityVerdict.Eligible), { _, _ -> error("graph store failed") }, adm)
            .checkAndApply(finalizing, emptyMap()) shouldBe uncertain
    }

    @Test
    fun `time rules refuse an expired pin first, an ended eligibility next and stale or future evidence as uncertain`() {
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val pins = switchPins.copy(expiresAt = now.plusSeconds(1))

        fun judge(
            evidence: EligibilityEvidence,
            at: Instant = now,
            pinned: TransitionPins = pins,
        ) = TransitionTimeRules.refusal(pinned, evidence, at)

        fun observed(
            at: Instant,
            until: Instant? = null,
        ) = EligibilityEvidence.Observed(at, true, "ok", until)
        judge(observed(now)) shouldBe null
        judge(observed(now), pinned = switchPins) shouldBe null
        // An instant is the first moment the limit no longer holds.
        judge(observed(now), at = now.plusSeconds(1)) shouldBe Revalidation.Fail(TransitionTimeRules.REASON_PIN_EXPIRED)
        judge(EligibilityEvidence.Unavailable("x"), at = now.plusSeconds(1)) shouldBe
            Revalidation.Fail(TransitionTimeRules.REASON_PIN_EXPIRED)
        judge(EligibilityEvidence.Unavailable("x")) shouldBe Revalidation.Retry("x")
        judge(observed(now, until = now)) shouldBe Revalidation.Fail(TransitionTimeRules.REASON_ELIGIBILITY_EXPIRED)
        judge(observed(now, until = now.plusNanos(1))) shouldBe null
        val stale = Revalidation.Retry(TransitionTimeRules.REASON_EVIDENCE_STALE)
        judge(observed(now.minus(TransitionFinalizer.EVIDENCE_BOUND))) shouldBe null
        judge(observed(now.minus(TransitionFinalizer.EVIDENCE_BOUND).minusNanos(1))) shouldBe stale
        judge(observed(now.plus(TransitionTimeRules.CLOCK_SKEW_BOUND))) shouldBe null
        judge(observed(now.plus(TransitionTimeRules.CLOCK_SKEW_BOUND).plusNanos(1))) shouldBe stale
    }

    @Test
    fun `only a reduction takes over a closed fence, and only when its holder and every later claim failed`() {
        val holder = UUID(0, 1)
        val fence = WriteFence(adm.fenceKey(WriteFenceTargets.operationBinding("ns", "g", "op", "r")), 4, true, holder)

        fun classify(
            vararg states: Pair<UUID, TransitionLifecycle>,
            action: TransitionAction = TransitionAction.ACCESS_REDUCTION,
        ) = ClosedFences.classify(action, listOf(fence), states.map { (id, state) -> FenceClaim(fence.fenceKey, id, state) })
        val failed = holder to TransitionLifecycle.FAILED
        val abandoned = ClosedFences(emptyList(), mapOf(fence.fenceKey to (4L to holder)), contested = false)
        val joined = ClosedFences(listOf(fence), emptyMap(), contested = false)
        classify(failed) shouldBe abandoned
        classify(failed, UUID(0, 2) to TransitionLifecycle.FAILED) shouldBe abandoned
        classify(failed, UUID(0, 2) to TransitionLifecycle.COMPLETED) shouldBe joined
        classify(failed, UUID(0, 2) to TransitionLifecycle.TERMINATED) shouldBe joined
        classify(holder to TransitionLifecycle.COMPLETED) shouldBe joined
        classify(failed, UUID(0, 2) to TransitionLifecycle.PENDING) shouldBe joined.copy(contested = true)
        // A fence closed outside the transition service has no recorded holder, so nothing proves it abandoned.
        classify() shouldBe joined
        classify(UUID(0, 2) to TransitionLifecycle.FAILED) shouldBe joined
        classify(failed, action = TransitionAction.AUTHORITY_INVALIDATION) shouldBe joined
    }

    @Test
    fun `the command digest binds the closed authority`() {
        val keys = emptyList<Digest32>()
        val id = Digest32.of(ByteArray(32) { 4 })
        val closures =
            listOf(
                ClosureScope.Authority("ns", AuthorityKind.GRANT, "x"),
                ClosureScope.Authority("ns", AuthorityKind.CLIENT, "x"),
                ClosureScope.Authority("other", AuthorityKind.CLIENT, "x"),
                ClosureScope.Authority("ns", AuthorityKind.CLIENT, "y"),
                ClosureScope.Authority.binding("ns", "a", "b|1:c", "d"),
                ClosureScope.Authority.binding("ns", "a", "b", "c|1:d"),
            )
        closures
            .map {
                val command =
                    TransitionCommand(TransitionAction.AUTHORITY_INVALIDATION, "r", it, 1, "t", TransitionPins("p", 1, targetId = "p"))
                digests.commandDigest(id, command, context(), keys)
            }.toSet()
            .size shouldBe closures.size

        // Reduction binding scope pins are bound deterministically into commandDigest (#1286 D2).
        val redBase = ReductionBinding("g-1", "op", "r", 1)
        val redTenant1 = redBase.copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-1")
        val redTenant2 = redBase.copy(scope = WriteScopeKind.TENANT, tenantId = "tenant-2")
        val redBusiness = redBase.copy(scope = WriteScopeKind.BUSINESS)
        listOf(redBase, redTenant1, redTenant2, redBusiness)
            .map { binding ->
                val cmd =
                    TransitionCommand(
                        TransitionAction.ACCESS_REDUCTION,
                        "r",
                        ClosureScope.Reduction(setOf(binding)),
                        1,
                        "t",
                        TransitionPins("p", 1, targetRevision = 2, operationPins = listOf("op"), approvalId = "a"),
                    )
                digests.commandDigest(id, cmd, context(), keys)
            }.toSet()
            .size shouldBe 4
    }

    @Test
    fun `the worker limits back off one to thirty seconds and keep dispatch time between the reserves`() {
        val limits = WriteRecoveryLimits()
        (0..7).map(limits::backoffSeconds) shouldContainExactly listOf(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L)
        limits.backoffSeconds(-1) shouldBe 1L
        limits.maxDecisions shouldBe 32
        limits.sourcesPerTick * limits.decisionsPerSource shouldBe 32
        limits.concurrency shouldBe 4
        limits.leaseSeconds shouldBe 30
        shouldThrow<IllegalArgumentException> { WriteRecoveryLimits(phaseReserve = java.time.Duration.ofSeconds(5)) }
        shouldThrow<IllegalArgumentException> { WriteRecoveryLimits(concurrency = 0) }
        shouldThrow<IllegalArgumentException> { WriteRecoveryLimits(maxRepairs = 0) }
        limits.proofTtl shouldBe java.time.Duration.ofMinutes(5)
        shouldThrow<IllegalArgumentException> { WriteRecoveryLimits(proofTtl = java.time.Duration.ZERO) }
        shouldThrow<IllegalArgumentException> {
            WriteRecoveryLimits(
                proofTtl =
                    java.time.Duration
                        .ofMinutes(5)
                        .plusMillis(1),
            )
        }
        WriteRecoveryStore.outcomeOf(
            co.datapipelines.authorization.WriteAdmissionRecord(
                UUID.randomUUID(),
                Digest32.of(ByteArray(32)),
                Digest32.of(ByteArray(32)),
                Instant.EPOCH,
                Instant.EPOCH.plusSeconds(1),
                co.datapipelines.authorization.WriteAdmissionState.CANCELLED,
                null,
                Instant.EPOCH,
                authority(),
                emptyMap(),
            ),
        ) shouldBe co.datapipelines.authorization.WriterSettlementOutcome.Cancelled
        shouldThrow<IllegalArgumentException> {
            WriteRecoveryStore.terminalOf(
                co.datapipelines.authorization.WriterSettlementOutcome
                    .WriterUnavailable("x"),
            )
        }
    }

    private class FixedEligibility(
        private val verdict: EligibilityVerdict,
    ) : TransitionEligibility {
        override fun gather(
            transition: TransitionView,
            deadline: Instant,
        ): EligibilityEvidence = EligibilityEvidence.Observed(Instant.EPOCH, true, "ok")

        override fun recheck(
            transition: TransitionView,
            evidence: EligibilityEvidence,
            lockedEpochs: Map<Digest32, Long>,
            now: Instant,
        ): EligibilityVerdict = verdict
    }

    private fun view(action: TransitionAction) =
        TransitionView(
            UUID(0, 9),
            action,
            "ns",
            WriteCallerKind.HUMAN,
            "user-1",
            "client-1",
            "user-1",
            null,
            sid,
            WriteScopeKind.TENANT,
            "t",
            null,
            "target",
            switchPins,
            1,
            2,
            Instant.EPOCH,
        )

    private fun context(sid: UUID = this.sid) =
        VerifiedTransitionContext(
            TransitionAudience.BUSINESS,
            WriteCallerKind.HUMAN,
            "user-1",
            "client-1",
            "user-1",
            null,
            sid,
            "ns",
            WriteScopeKind.TENANT,
            "tenant-1",
            null,
            "tenant-1",
            1,
            Digest32.of(ByteArray(32) { 1 }),
        )

    private fun authority() =
        co.datapipelines.authorization.WriteAuthorityContext(
            co.datapipelines.authorization.WriteCallerKind.SERVICE,
            "s",
            "c",
            "s",
            co.datapipelines.authorization.WriteSubjectKind.SERVICE,
            false,
            null,
            co.datapipelines.authorization.WriteChannel.JOB,
            "a",
            WriteScopeKind.SYSTEM,
            null,
            null,
            "w",
            "ds",
            "o",
            1,
            "r",
            1,
            "p",
            1,
            "role",
            "act",
            1,
            null,
            null,
            null,
        )
}
