package co.datapipelines.integration

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test

/**
 * Pure decision and trace formatting tests for [DirectoryBoundaryGuard] (#1398).
 */
class DirectoryBoundaryGuardTest {
    private val ready = DirectoryReadinessSnapshot.Present(phase = "READY", holdReason = null, outstandingConflicts = 0L)
    private val healthy = DirectoryBoundaryState.Observed(orphanIdentities = 0L, unmatchedPeople = 0L, readiness = ready)

    @Test
    fun `healthy state passes and updates remembered state`() {
        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = null,
                current = healthy,
                className = "co.datapipelines.integration.CleanTest",
                pid = 1001L,
                seq = 1,
            )

        decision.failureMessage.shouldBeNull()
        decision.nextRemembered shouldBe healthy
    }

    @Test
    fun `first unhealthy state fails and names class, pid, seq, facts, previous state, and remediation`() {
        val leaked = DirectoryBoundaryState.Observed(orphanIdentities = 4L, unmatchedPeople = 1L, readiness = ready)

        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = healthy,
                current = leaked,
                className = "co.datapipelines.integration.LeakingTest",
                pid = 4242L,
                seq = 3,
            )

        val message = decision.failureMessage.shouldNotBeNull()
        message shouldContain "co.datapipelines.integration.LeakingTest"
        message shouldContain "pid=4242"
        message shouldContain "seq=3"
        message shouldContain "orphanIdentities=4"
        message shouldContain "unmatchedPeople=1"
        message shouldContain "readiness=READY"
        message shouldContain "previous=[orphanIdentities=0 unmatchedPeople=0 readiness=READY"
        message shouldContain "Delete the directory row with the person, see DEVELOPMENT.md §9.1."
        decision.nextRemembered shouldBe leaked
    }

    @Test
    fun `same unhealthy state at the next boundary passes without failing again`() {
        val leaked = DirectoryBoundaryState.Observed(orphanIdentities = 4L, unmatchedPeople = 0L, readiness = ready)

        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = leaked,
                current = leaked,
                className = "co.datapipelines.integration.BystanderTest",
                pid = 4242L,
                seq = 4,
            )

        decision.failureMessage.shouldBeNull()
        decision.nextRemembered shouldBe leaked
    }

    @Test
    fun `changed unhealthy state fails again when a hold appears after orphan rows`() {
        val leaked = DirectoryBoundaryState.Observed(orphanIdentities = 4L, unmatchedPeople = 0L, readiness = ready)
        val held =
            DirectoryBoundaryState.Observed(
                orphanIdentities = 4L,
                unmatchedPeople = 0L,
                readiness =
                    DirectoryReadinessSnapshot.Present(
                        phase = "HELD",
                        holdReason = "system_inventory_count_mismatch",
                        outstandingConflicts = 4L,
                    ),
            )

        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = leaked,
                current = held,
                className = "co.datapipelines.integration.NextContextTest",
                pid = 4242L,
                seq = 5,
            )

        val message = decision.failureMessage.shouldNotBeNull()
        message shouldContain "co.datapipelines.integration.NextContextTest"
        message shouldContain "readiness=HELD:system_inventory_count_mismatch"
        message shouldContain "outstandingConflicts=4"
        message shouldContain "previous=[orphanIdentities=4 unmatchedPeople=0 readiness=READY"
        decision.nextRemembered shouldBe held
    }

    @Test
    fun `return to healthy passes and a later leak fails again`() {
        val leaked = DirectoryBoundaryState.Observed(orphanIdentities = 4L, unmatchedPeople = 0L, readiness = ready)

        val recovered =
            DirectoryBoundaryGuard.evaluate(
                previous = leaked,
                current = healthy,
                className = "co.datapipelines.integration.ResettingTest",
                pid = 4242L,
                seq = 6,
            )
        recovered.failureMessage.shouldBeNull()
        recovered.nextRemembered shouldBe healthy

        val leakedAgain =
            DirectoryBoundaryGuard.evaluate(
                previous = recovered.nextRemembered,
                current = leaked,
                className = "co.datapipelines.integration.SecondLeakerTest",
                pid = 4242L,
                seq = 7,
            )
        val message = leakedAgain.failureMessage.shouldNotBeNull()
        message shouldContain "co.datapipelines.integration.SecondLeakerTest"
        message shouldContain "orphanIdentities=4"
        leakedAgain.nextRemembered shouldBe leaked
    }

    @Test
    fun `not applicable passes and preserves the remembered unhealthy state`() {
        val leaked = DirectoryBoundaryState.Observed(orphanIdentities = 4L, unmatchedPeople = 0L, readiness = ready)

        val naDecision =
            DirectoryBoundaryGuard.evaluate(
                previous = leaked,
                current = DirectoryBoundaryState.NotApplicable,
                className = "co.datapipelines.integration.PureUnitTest",
                pid = 4242L,
                seq = 8,
            )
        naDecision.failureMessage.shouldBeNull()
        naDecision.nextRemembered shouldBe leaked

        val afterNa =
            DirectoryBoundaryGuard.evaluate(
                previous = naDecision.nextRemembered,
                current = leaked,
                className = "co.datapipelines.integration.StillBystanderTest",
                pid = 4242L,
                seq = 9,
            )
        afterNa.failureMessage.shouldBeNull()
        afterNa.nextRemembered shouldBe leaked
    }

    @Test
    fun `missing readiness row fails and formats readiness as MISSING`() {
        val missing =
            DirectoryBoundaryState.Observed(
                orphanIdentities = 0L,
                unmatchedPeople = 0L,
                readiness = DirectoryReadinessSnapshot.Missing,
            )

        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = null,
                current = missing,
                className = "co.datapipelines.integration.TruncateOnlyTest",
                pid = 4242L,
                seq = 2,
            )

        val message = decision.failureMessage.shouldNotBeNull()
        message shouldContain "readiness=MISSING"
        message shouldContain "previous=[none]"
        decision.nextRemembered shouldBe missing
    }

    @Test
    fun `ready phase with nonzero outstanding conflicts is treated as unhealthy`() {
        val conflicted =
            DirectoryBoundaryState.Observed(
                orphanIdentities = 0L,
                unmatchedPeople = 0L,
                readiness = DirectoryReadinessSnapshot.Present(phase = "READY", holdReason = null, outstandingConflicts = 2L),
            )

        val decision =
            DirectoryBoundaryGuard.evaluate(
                previous = healthy,
                current = conflicted,
                className = "co.datapipelines.integration.ConflictedTest",
                pid = 4242L,
                seq = 10,
            )

        val message = decision.failureMessage.shouldNotBeNull()
        message shouldContain "readiness=READY:conflicts=2"
        message shouldContain "outstandingConflicts=2"
        decision.nextRemembered shouldBe conflicted
    }

    @Test
    fun `formatTraceLine emits expected wire format for each readiness state`() {
        val held =
            DirectoryBoundaryState.Observed(
                orphanIdentities = 4L,
                unmatchedPeople = 0L,
                readiness =
                    DirectoryReadinessSnapshot.Present(
                        phase = "HELD",
                        holdReason = "system_inventory_count_mismatch",
                        outstandingConflicts = 4L,
                    ),
            )
        val missing =
            DirectoryBoundaryState.Observed(
                orphanIdentities = 0L,
                unmatchedPeople = 0L,
                readiness = DirectoryReadinessSnapshot.Missing,
            )

        DirectoryBoundaryGuard.formatTraceLine(10L, 1, "A", healthy) shouldBe
            "[DIRECTORY-BOUNDARY] pid=10 seq=1 class=A orphanIdentities=0 unmatchedPeople=0 readiness=READY"
        DirectoryBoundaryGuard.formatTraceLine(10L, 2, "B", held) shouldBe
            "[DIRECTORY-BOUNDARY] pid=10 seq=2 class=B orphanIdentities=4 unmatchedPeople=0 " +
            "readiness=HELD:system_inventory_count_mismatch"
        DirectoryBoundaryGuard.formatTraceLine(10L, 3, "C", missing) shouldBe
            "[DIRECTORY-BOUNDARY] pid=10 seq=3 class=C orphanIdentities=0 unmatchedPeople=0 readiness=MISSING"
        DirectoryBoundaryGuard.formatTraceLine(10L, 4, "D", DirectoryBoundaryState.NotApplicable) shouldBe
            "[DIRECTORY-BOUNDARY] pid=10 seq=4 class=D orphanIdentities=NA unmatchedPeople=NA readiness=NA"
    }
}
