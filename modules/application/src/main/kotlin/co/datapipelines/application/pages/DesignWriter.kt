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
            val value = guarded(address, block)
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
                guarded(address, effect)
            } else {
                val proof = checkNotNull(continuity).pin(address.workspaceId)
                guarded(address, preview)
                val pending = coordinator.reserve(proof, UUID.randomUUID()) { db -> guard(address, db) }
                var result: T? = null
                val receipt =
                    try {
                        coordinator.write(pending, { db -> guard(address, db) }) { db ->
                            result = effect(db)
                            null
                        }
                    } catch (rejection: DatapipelinesException) {
                        coordinator.recover(pending)
                        throw rejection
                    }
                if (receipt.outcome != OperationOutcome.COMMITTED) {
                    throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Workspace reservation cancelled")
                }
                checkNotNull(result)
            }
        }

    private fun <T : Any> guarded(
        address: DesignAddress,
        command: (Connection) -> T,
    ): T =
        checkNotNull(
            transaction.execute {
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            guard(address, db)
                            command(db)
                        },
                    ),
                )
            },
        )

    private fun guard(
        address: DesignAddress,
        db: Connection,
    ) {
        val code = if (address.kind == DesignKind.PAGE) PagesErrorCodes.PAGE_RELEASE_BUSY else PagesErrorCodes.SHAPE_RELEASE_BUSY
        fleet.acquire(code, System.nanoTime())
        writer.workspaces(listOf(address.workspaceId), code)
        if (!DesignInventory.active(db, address.workspaceId)) {
            throw DatapipelinesException("workspace.not_found", "Workspace not found")
        }
    }
}
