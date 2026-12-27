package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.support.TransactionOperations
import java.sql.Connection

/** Class-two serialization for ordinary, first and staged writes, with one cumulative lock budget. */
class DesignWriter(
    private val writer: MetadataWriterGuard,
    private val transaction: TransactionOperations,
    private val jdbc: JdbcOperations,
    private val fleet: DesignFleetFence,
) {
    fun <T : Any> locked(
        address: DesignAddress,
        block: (Connection) -> T,
    ): T =
        writer.withinOneDeadline(fleet.budget) {
            transaction.execute {
                val code = if (address.kind == DesignKind.PAGE) PagesErrorCodes.PAGE_RELEASE_BUSY else PagesErrorCodes.SHAPE_RELEASE_BUSY
                fleet.acquire(code, System.nanoTime())
                writer.workspaces(listOf(address.workspaceId), code)
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            if (!DesignInventory.active(db, address.workspaceId)) {
                                throw DatapipelinesException("workspace.not_found", "Workspace not found")
                            }
                            block(db)
                        },
                    ),
                )
            }
        }
}
