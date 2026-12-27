package co.datapipelines.application.promotion

import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.pages.DesignKind
import java.util.UUID

/**
 * The writer fence for page and shape promotion receive (A2). A page or shape step runs under one enrolled workspace
 * reservation through [DesignWriter.step]; every other family's step runs unchanged.
 */
class DesignReceiveFence(
    private val writer: DesignWriter,
) {
    fun <T : Any> around(
        workspaceId: UUID,
        family: FamilyKey,
        work: () -> T,
    ): T =
        when (family) {
            BuiltInPromotableFamilies.PAGE.key -> writer.step(workspaceId, DesignKind.PAGE, work)
            BuiltInPromotableFamilies.SHAPE.key -> writer.step(workspaceId, DesignKind.SHAPE, work)
            else -> work()
        }
}
