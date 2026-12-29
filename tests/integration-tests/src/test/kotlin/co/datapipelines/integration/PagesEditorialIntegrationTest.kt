package co.datapipelines.integration

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/**
 * Full P5 (#1351) editorial record integration gate suite over real PostgreSQL metadata and P4 content-store
 * databases, two serving peers, and the installed `dp-pages-store` operator executable (B 511–555, I §9).
 */
class PagesEditorialIntegrationTest {
    @Test
    fun `B511 B514 calibrated counters, zero calls on sample, lowered row limit and bound store outage refusal`(
        @TempDir tempDir: Path,
    ) = PagesEditorialCoreScenarios.runB511B514(tempDir)

    @Test
    fun `B516 B517 authoring off FAQ preview vs published, two types on FaqEntry@1, missing mapping, stale pin and decimal limits`(
        @TempDir tempDir: Path,
    ) = PagesEditorialCoreScenarios.runB516B517(tempDir)

    @Test
    fun `B519 B531 detach blockers, empty sibling detach and paused session write contender repin`(
        @TempDir tempDir: Path,
    ) = PagesEditorialRaceScenarios.runDetachBlockersAndContenderRepin(tempDir)

    @Test
    fun `B519 pending-wait barrier settles within original read deadlines holding zero connections`(
        @TempDir tempDir: Path,
    ) = PagesEditorialRaceScenarios.runPendingWaitBarrier(tempDir, settleBeforeDeadline = true)

    @Test
    fun `B519 pending-wait barrier expires to 503 then succeeds after settle`(
        @TempDir tempDir: Path,
    ) = PagesEditorialRaceScenarios.runPendingWaitBarrier(tempDir, settleBeforeDeadline = false)

    @Test
    fun `B519 pre-lock create pause sweep cancellation with peer B restart before metadata commit and writer-holds-lock recovery`(
        @TempDir tempDir: Path,
    ) = PagesEditorialRaceScenarios.runPreLockSweepRestartAndWriterHoldsLock(tempDir)

    @Test
    fun `B519 two-peer installed dp-pages-store hold and post-commit interrupts`(
        @TempDir tempDir: Path,
    ) = PagesEditorialRaceScenarios.runTwoPeerInstalledHoldAndPostCommitInterrupts(tempDir)

    @Test
    fun `B544 authoring-disabled receiver restart with working and published data plus P2 draft page and shape refusals`(
        @TempDir tempDir: Path,
    ) = PagesEditorialCoreScenarios.runB544(tempDir)

    @Test
    fun `B534 B555 save vs publish race, create replay, malformed and competing slugs and 63-char literal shadowing`(
        @TempDir tempDir: Path,
    ) = PagesEditorialCoreScenarios.runSlugsReplayAndLiteralShadowing(tempDir)

    @Test
    fun `B534 incompatible exposed reader fixture and direct restricted reader SQL checks`(
        @TempDir tempDir: Path,
    ) = PagesEditorialPolicyScenarios.runIncompatibleReaderAndRestrictedSql(tempDir)

    @Test
    fun `B534 site-wide record and revision quotas at 9999 and 99999 ceilings with retained history`(
        @TempDir tempDir: Path,
    ) = PagesEditorialPolicyScenarios.runQuotasAtCeilings(tempDir)

    @Test
    fun `B519 B534 post-reservation losers cancellation alignment and two-order mapping and record races`(
        @TempDir tempDir: Path,
    ) = PagesEditorialMappingRaces.runPostReservationLosersAndTwoOrderMappingRaces(tempDir)

    @Test
    fun `B555 compatible label-only switch replay, first-publish untouched v1, revoked actor and channel_actor_revision isolation`(
        @TempDir tempDir: Path,
    ) = PagesEditorialPolicyScenarios.runLabelOnlySwitchAndChannelIsolation(tempDir)

    @Test
    fun `B534 full Roles matrix, grant revocation during pinned public read and two-peer editorial writer adapter removal`(
        @TempDir tempDir: Path,
    ) = PagesEditorialPolicyScenarios.runRolesGrantRevocationAndTwoPeerAdapterRemoval(tempDir)

    @Test
    fun `B534 SelectionService bound shape discard in withdrawn and archived histories plus never-enrolled stock control`(
        @TempDir tempDir: Path,
    ) = PagesEditorialPolicyScenarios.runSelectionServiceRetainedPinsAndStockControls(tempDir)

    @Test
    fun `B534 writer pool saturation 429 busy recovery and workspace deactivation opaque 404`(
        @TempDir tempDir: Path,
    ) = PagesEditorialMappingRaces.runWriterPoolBusyAndWorkspaceDeactivation(tempDir)
}
