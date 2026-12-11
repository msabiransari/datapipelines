package co.datapipelines.visualization

import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/** [DashboardErrorCodes] and `PipelineErrorCodes.Dashboard` are ONE named set (the `VisualizationErrorCodesTest` twin). */
class DashboardErrorCodesTest {
    @Test
    fun `DashboardErrorCodes and PipelineErrorCodes-Dashboard are the same named set`() {
        CatalogSections.namedConstantsOf(PipelineErrorCodes.Dashboard::class.java) shouldBe
            CatalogSections.namedConstantsOf(DashboardErrorCodes::class.java)
        DashboardErrorCodes.ALL.size shouldBe EXPECTED_DASHBOARD_CODES
    }

    private companion object {
        /**
         * §13.23's rows — the spec's 24, the ten L1a added (pipeline-contract v1.44), L2's
         * `too_many_invocations` (v1.45), L5's `binding.path_invalid` (v1.49) and the seven release-plan codes #517
         * added. #523 retired their full-closure refusal. #786 added `metadata_unavailable` (503),
         * #1156 added the client-side `disposed` and #1124 added `end_user.refused` and `end_user.missing`.
         */
        const val EXPECTED_DASHBOARD_CODES = 53
    }
}
