package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.ExpectedDesign
import java.util.UUID

/** A page release addresses only its own version series. */
class ShapeReleaseService(
    private val commands: DesignCommands,
) {
    @OptIn(DesignReleaseEntry::class)
    fun release(
        workspaceId: UUID,
        shapeId: UUID,
        expected: ExpectedDesign,
        actor: UUID,
        beforeWrite: () -> Unit = DesignCommands.NOOP_BEFORE_WRITE,
    ): DesignHead = commands.release(DesignAddress(workspaceId, DesignKind.SHAPE, shapeId), expected, actor, beforeWrite = beforeWrite)
}
