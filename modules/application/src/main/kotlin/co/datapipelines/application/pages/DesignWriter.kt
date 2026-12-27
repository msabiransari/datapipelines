package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.typesystem.guard.PrerequisiteKey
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

    /** The workspace whose enrolled receive step is running on this thread under one reservation, if any. */
    private val stepping = ThreadLocal<UUID?>()

    fun <T : Any> locked(
        address: DesignAddress,
        block: (Connection) -> T,
    ): T =
        if (stepping.get() == address.workspaceId) {
            // Inside an enrolled receive step: the step's reservation owns admission and its journal transaction is open.
            guarded(address.workspaceId, address.kind, block)
        } else {
            pinned(address, block)
        }

    private fun <T : Any> pinned(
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
                settled(coordinator, address.workspaceId, designLock(address.workspaceId, address.kind), preview, effect) { null }
            }
        }

    /**
     * One page or shape promotion receive step on an enrolled installation (A2, I 215/223). The reservation is taken
     * outside any metadata transaction; the whole step, which opens its transaction on the same manager, then runs
     * inside the workspace journal's transaction, and the operation settles after commit. A refused step recovers its
     * reservation. On a stock installation the step runs unchanged.
     */
    fun <T : Any> step(
        workspaceId: UUID,
        kind: DesignKind,
        work: () -> T,
    ): T {
        val coordinator = settlement ?: return work()
        check(stepping.get() == null) { "Receive steps do not nest" }
        return writer.withinOneDeadline(fleet.budget) {
            settled(coordinator, workspaceId, designLock(workspaceId, kind), {}, {
                stepping.set(workspaceId)
                try {
                    work()
                } finally {
                    stepping.remove()
                }
            }) { null }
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
            settled(coordinator, workspaceId, designLock(workspaceId, DesignKind.PAGE), preview, effect) { it }
        }
    }

    /**
     * A workspace lifecycle change (deactivate, reactivate, delete) on an enrolled installation (A2 platform roots). A
     * confirmed hold refuses with 409 page.recovery_hold and pending or unverifiable continuity with 503
     * page.unavailable before any change. A verified nonmember takes the existing path with zero reservations; a
     * member is reserved before the lifecycle transaction, which joins the journal transaction, and settles after it.
     * Only the fleet and workspace locks are taken: reactivation addresses an inactive workspace.
     */
    fun <T : Any> lifecycle(
        workspaceId: UUID,
        work: () -> T,
    ): T = platform(workspaceId, { lock(workspaceId, PagesErrorCodes.PAGE_RELEASE_BUSY) }, work)

    /**
     * An explicit grant or revoke of [datasourceName] to [workspaceId] (A2 platform roots), with [lifecycle]'s refusals
     * and nonmember path. The guard follows the platform order: the fleet fence, the datasource's prerequisite key, then
     * the workspace row, all with the datasource writers' busy code, so the grant writer's own key and workspace
     * acquisition inside the effect re-enters locks this transaction already holds.
     */
    fun <T : Any> grant(
        datasourceName: String,
        workspaceId: UUID,
        busyCode: String,
        work: () -> T,
    ): T =
        platform(workspaceId, {
            fleet.acquire(busyCode, System.nanoTime())
            writer.prerequisites(listOf(PrerequisiteKey.datasource(datasourceName)), busyCode)
            writer.workspaces(listOf(workspaceId), busyCode)
        }, work)

    /**
     * The workspaces among [discover] that a bulk platform write must leave to [grant] one at a time on an enrolled
     * installation: members, and workspaces whose continuity cannot be read (their own [grant] then refuses under B 439).
     * Stock answers none without calling [discover].
     */
    fun members(discover: () -> Collection<UUID>): Set<UUID> {
        if (settlement == null) return emptySet()
        val history = checkNotNull(continuity)
        return discover()
            .filterTo(sortedSetOf()) { workspaceId ->
                try {
                    history.pin(workspaceId).ready != null
                } catch (_: DatapipelinesException) {
                    true
                }
            }
    }

    /**
     * Inside the caller's metadata transaction, under its workspace locks: the workspaces of [workspaceIds] with no metadata
     * participant (no continuity marker, site or content store). Stock answers all of them without a read.
     */
    fun unjoined(workspaceIds: Collection<UUID>): Collection<UUID> {
        if (settlement == null) return workspaceIds
        val installation = checkNotNull(continuity).installation
        return workspaceIds.filter { workspaceId ->
            checkNotNull(
                jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, installation, workspaceId).isEmpty() }),
            )
        }
    }

    private fun <T : Any> platform(
        workspaceId: UUID,
        guard: (Connection) -> Unit,
        work: () -> T,
    ): T {
        val coordinator = settlement ?: return work()
        if (checkNotNull(continuity).pin(workspaceId).ready == null) return work()
        return writer.withinOneDeadline(fleet.budget) {
            settled(coordinator, workspaceId, guard, {}, { work() }) { null }
        }
    }

    private fun <T : Any> settled(
        coordinator: WorkspaceSettlement,
        workspaceId: UUID,
        guard: (Connection) -> Unit,
        preview: (Connection) -> Unit,
        effect: (Connection) -> T,
        revision: (T) -> Long?,
    ): T {
        val proof = checkNotNull(continuity).pin(workspaceId)
        within(guard, preview)
        val pending = coordinator.reserve(proof, UUID.randomUUID(), guard)
        var result: T? = null
        val receipt =
            try {
                coordinator.write(pending, guard) { db ->
                    val value = effect(db)
                    result = value
                    revision(value)
                }
            } catch (rejection: DatapipelinesException) {
                // A failure after the journal commit is not a failed change: recovery reads this operation's own receipt,
                // and a committed one is answered as the success it is (its caller then audits it), never as the error.
                val recovered = coordinator.recover(pending)
                if (recovered.outcome != OperationOutcome.COMMITTED) throw rejection
                recovered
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
    ): T = within(designLock(workspaceId, kind), command)

    private fun <T : Any> within(
        guard: (Connection) -> Unit,
        command: (Connection) -> T,
    ): T =
        checkNotNull(
            transaction.execute {
                checkNotNull(
                    jdbc.execute(
                        ConnectionCallback { db ->
                            guard(db)
                            command(db)
                        },
                    ),
                )
            },
        )

    private fun designLock(
        workspaceId: UUID,
        kind: DesignKind,
    ): (Connection) -> Unit = { db -> guard(workspaceId, kind, db) }

    private fun lock(
        workspaceId: UUID,
        code: String,
    ) {
        fleet.acquire(code, System.nanoTime())
        writer.workspaces(listOf(workspaceId), code)
    }

    private fun guard(
        workspaceId: UUID,
        kind: DesignKind,
        db: Connection,
    ) {
        lock(workspaceId, if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_RELEASE_BUSY else PagesErrorCodes.SHAPE_RELEASE_BUSY)
        if (!DesignInventory.active(db, workspaceId)) {
            throw DatapipelinesException("workspace.not_found", "Workspace not found")
        }
    }
}
