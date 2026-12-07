package co.datapipelines.visualization

import co.datapipelines.pipeline.PipelineErrorCodes
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

/**
 * The module's codes and the catalog's copies are ONE set per family (the `ParameterErrorCodes` /
 * `PipelineErrorCodes.Parameters` precedent): `web`'s `ApiErrorCatalog` reads the copy, the module raises its
 * own, and a code added or dropped on one side only is red here — name for name, not only value for value.
 */
class VisualizationErrorCodesTest {
    @Test
    fun `VisualizationErrorCodes and PipelineErrorCodes-Visualization are the same named set`() {
        CatalogSections.namedConstantsOf(PipelineErrorCodes.Visualization::class.java) shouldBe
            CatalogSections.namedConstantsOf(VisualizationErrorCodes::class.java)
        VisualizationErrorCodes.ALL.size shouldBe EXPECTED_VISUALIZATION_CODES
    }

    @Test
    fun `every code is in its family and follows the segmentation scheme - only the named two-segment codes have two`() {
        listOf(
            Triple("visualization.", VisualizationErrorCodes.ALL, setOf(VisualizationErrorCodes.NOT_FOUND)),
            // #1156 — besides the entity's not_found, the embedded client's own action-gate code (client-side, fixed)
            Triple("dashboard.", DashboardErrorCodes.ALL, setOf(DashboardErrorCodes.NOT_FOUND, DashboardErrorCodes.DISPOSED)),
        ).forEach { (prefix, codes, twoSegment) ->
            withClue(prefix) {
                codes.filterNot { it.startsWith(prefix) }.shouldBeEmpty()
                codes.filterNot { CatalogSections.SEGMENTATION.matches(it) }.shouldBeEmpty()
                codes.filter { it.count { c -> c == '.' } == 1 }.toSet() shouldBe twoSegment
            }
        }
    }

    private companion object {
        /**
         * §13.22's rows — the spec's 21, L1a's nine lifecycle rows (v1.44), #517's seven release-plan codes and #786's 503,
         * less the full-closure refusal (#523, promotion-tree-walk O8).
         */
        const val EXPECTED_VISUALIZATION_CODES = 37
    }
}
