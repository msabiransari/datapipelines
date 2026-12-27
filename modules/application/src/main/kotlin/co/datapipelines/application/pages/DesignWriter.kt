package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection
import java.util.UUID

/** Class-two serialization for ordinary, first and staged writes, with one cumulative lock budget. */
class DesignWriter(
    private val writer: MetadataWriterGuard,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val fleet: DesignFleetFence,
    compatibility: DesignCompatibility? = null,
) {
    private val continuity = compatibility?.continuity
    private val settlement =
        continuity?.let { WorkspaceSettlement(it, checkNotNull(compatibility?.authority), transaction, jdbc) }

    fun <T : Any> locked(
        address: DesignAddress,
        block: (Connection) -> T,
    ): T =
        writer.withinOneDeadline(fleet.budget) {
            val token = continuity?.pin(address.workspaceId)
            val value = guarded(address.workspaceId, address.kind, block)
            if (token != null) continuity.revalidate(token)
            value
        }

    /** A stock edit retains its single guarded transaction. Enrolled admission must finish before durable first use. */
    fun <T : Any> mutate(
        address: DesignAddress,
        preview: (Connection) -> Unit,
        effect: (Connection) -> T,
    ): T =
        writer.withinOneDeadline(fleet.budget) {
            val coordinator = settlement
            if (coordinator == null) {
                guarded(address.workspaceId, address.kind, effect)
            } else {
                settled(coordinator, address.workspaceId, address.kind, preview, effect) { null }
            }
        }

    /**
     * A site record exists only on an enrolled installation: before enrollment the command is refused with
     * 409 page.enrollment_required and nothing is written. The effect returns the resulting site revision, which the
     * workspace receipt carries.
     */
    fun site(
        workspaceId: UUID,
        preview: (Connection) -> Unit,
        effect: (Connection) -> Long,
    ): Long {
        val coordinator =
            settlement
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED, "Sites require operator enrollment")
        return writer.withinOneDeadline(fleet.budget) {
            settled(coordinator, workspaceId, DesignKind.PAGE, preview, effect) { it }
        }
    }

    private fun <T : Any> settled(
        coordinator: WorkspaceSettlement,
        workspaceId: UUID,
        kind: DesignKind,
        preview: (Connection) -> Unit,
        effect: (Connection) -> T,
        revision: (T) -> Long?,
    ): T {
        val proof = checkNotNull(continuity).pin(workspaceId)
        guarded(workspaceId, kind, preview)
        val pending = coordinator.reserve(proof, UUID.randomUUID()) { db -> guard(workspaceId, kind, db) }
        var result: T? = null
        val receipt =
            try {
                coordinator.write(pending, { db -> guard(workspaceId, kind, db) }) { db ->
                    val value = effect(db)
                    result = value
                    revision(value)
                }
            } catch (rejection: DatapipelinesException) {
                coordinator.recover(pending)
                throw rejection
            }
        if (receipt.outcome != OperationOutcome.COMMITTED) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Workspace reservation cancelled")
        }
        return checkNotNull(result)
    }

    private fun <T : Any> guarded(
        workspaceId: UUID,
        kind: DesignKind,
        command: (Connection) -> T,
    ): T =
        checkNotNull(
            transaction.execute {
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            guard(workspaceId, kind, db)
                            command(db)
                        },
                    ),
                )
            },
        )

    private fun guard(
        workspaceId: UUID,
        kind: DesignKind,
        db: Connection,
    ) {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_RELEASE_BUSY else PagesErrorCodes.SHAPE_RELEASE_BUSY
        fleet.acquire(code, System.nanoTime())
        writer.workspaces(listOf(workspaceId), code)
        if (!DesignInventory.active(db, workspaceId)) {
            throw DatapipelinesException("workspace.not_found", "Workspace not found")
        }
    }
}
