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
         * added (`plan_conflict`, `plan_required`, `plan_invalid`, `dependency_cycle`, `dependency_limit`, `busy` and
         * the full-closure refusal), and #786's `metadata_unavailable` (503, record §25.4 erratum (6)); less that
         * full-closure refusal again (#523, promotion-tree-walk O8).
         */
        const val EXPECTED_DASHBOARD_CODES = 43
    }
}
