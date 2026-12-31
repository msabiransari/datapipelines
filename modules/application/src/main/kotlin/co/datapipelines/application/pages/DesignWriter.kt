package co.datapipelines.application.pages

import co.datapipelines.pages.ContinuityHold
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignInventory
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceReadPin
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.typesystem.guard.PrerequisiteKey
import co.datapipelines.typesystem.guard.WriterBusy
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
        continuity?.let {
            val compat = checkNotNull(compatibility)
            WorkspaceSettlement(
                it,
                checkNotNull(compat.authority),
                transaction,
                jdbc,
                compat.contentStores?.asPeerSettlement(),
            )
        }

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
    ): T = mutateWithRemoteCheck(address, preview, remoteUnderReservation = { _ -> }, effect = effect)

    /**
     * Same as [mutate], plus an optional [remoteUnderReservation] hook executed after the workspace reservation
     * freezes membership and while ZERO metadata connections or transactions are held (I 255, P5 A3 shape discard/purge).
     * When [siteRevision] returns a non-null revision, the single workspace receipt records that coupled site revision.
     */
    fun <T : Any> mutateWithRemoteCheck(
        address: DesignAddress,
        preview: (Connection) -> Unit,
        remoteUnderReservation: (WorkspaceReservation) -> Unit,
        siteRevision: (T) -> Long? = { null },
        effect: (Connection) -> T,
    ): T =
        writer.withinOneDeadline(fleet.budget) {
            val coordinator = settlement
            if (coordinator == null) {
                guarded(address.workspaceId, address.kind, effect)
            } else {
                settled(
                    coordinator,
                    address.workspaceId,
                    designLock(address.workspaceId, address.kind),
                    preview,
                    effect,
                    remoteUnderReservation = remoteUnderReservation,
                    revision = siteRevision,
                ).value
            }
        }

    /** Refuses a held, pending or unverifiable workspace before any lookup; nothing is reserved. Stock admits. */
    fun admit(workspaceId: UUID) {
        continuity?.pin(workspaceId)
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
            }) { null }.value
        }
    }

    /**
     * A site record exists only on an enrolled installation: before enrollment the command is refused with
     * 409 page.enrollment_required and nothing is written. The effect returns the resulting site revision; the reply is the
     * one the workspace receipt carries.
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
            checkNotNull(settled(coordinator, workspaceId, designLock(workspaceId, DesignKind.PAGE), preview, effect) { it }.siteRevision)
        }
    }

    /**
     * A workspace lifecycle change (deactivate, reactivate, delete) on an enrolled installation (A2 platform roots). A
     * confirmed hold refuses with 409 page.recovery_hold and pending or unverifiable continuity with 503
     * page.unavailable before any change. A nonmember, proved again under the workspace lock ([platform]), changes with
     * zero reservations; a member is reserved before the lifecycle transaction, which joins the journal transaction, and
     * settles after it. Only the fleet and workspace locks are taken, with the caller's [busyCode]: reactivation addresses
     * an inactive workspace.
     */
    fun <T : Any> lifecycle(
        workspaceId: UUID,
        busyCode: String,
        work: () -> T,
    ): T = platform(workspaceId, busyCode, { lock(workspaceId, busyCode) }, work)

    /**
     * The creation of a workspace whose row does not exist yet (the demo seed). A confirmed hold or unverifiable
     * continuity of a retained identity refuses before [work]. No row lock is taken, because there is no row: a first use
     * takes that same row's lock and its liveness check, so it cannot join before the row is committed. [work] keeps its
     * own transactions and its own handling of a lost creation race.
     */
    fun <T : Any> creation(
        workspaceId: UUID,
        work: () -> T,
    ): T {
        continuity?.pin(workspaceId)
        return work()
    }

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
        platform(workspaceId, busyCode, {
            fleet.acquire(busyCode, System.nanoTime())
            writer.prerequisites(listOf(PrerequisiteKey.datasource(datasourceName)), busyCode)
            writer.workspaces(listOf(workspaceId), busyCode)
        }, work)

    /** Whether this writer settles Pages continuity (an enrolled installation); stock writes run unchanged. */
    val enrolled: Boolean get() = settlement != null

    /**
     * A definition write of [datasourceName] over every workspace of [workspaceIds] (its owner and grantees) as one
     * operation ([platformAll]); the guard follows [grant]'s platform order over the whole sorted set.
     */
    fun <T : Any> definition(
        datasourceName: String,
        workspaceIds: Set<UUID>,
        busyCode: String,
        work: () -> T,
    ): T =
        platformAll(workspaceIds, {
            fleet.acquire(busyCode, System.nanoTime())
            writer.prerequisites(listOf(PrerequisiteKey.datasource(datasourceName)), busyCode)
            writer.workspaces(workspaceIds.sorted(), busyCode)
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

    /**
     * One platform change visible in several workspaces (A2 platform roots: a datasource definition write over its owner
     * and every grantee). Every workspace is pinned first, so a confirmed hold (409 page.recovery_hold) or pending or
     * unverifiable continuity (503 page.unavailable) of any of them refuses before any reservation. Members are reserved
     * in sorted order outside any metadata transaction (a failed reservation resolves the ones already acquired); the
     * change runs once inside ONE metadata transaction after [guard] that also writes every member's receipt, and each
     * member settles after release. Under the same locks the nonmembers are rechecked for a metadata participant: one
     * that joined since planning rolls the change back with [PlanChanged] and its caller replans. A verified empty member
     * set takes the platform path with zero reservations. Stock runs [work] unchanged.
     */
    fun <T : Any> platformAll(
        workspaceIds: Collection<UUID>,
        guard: (Connection) -> Unit,
        work: () -> T,
    ): T {
        val coordinator = settlement ?: return work()
        val history = checkNotNull(continuity)
        return writer.withinOneDeadline(fleet.budget) {
            val proofs = workspaceIds.toSortedSet().associateWith { history.pin(it) }
            val members = proofs.filterValues { it.ready != null }
            val nonmembers = proofs.keys - members.keys
            val locked: (Connection) -> Unit = { db ->
                guard(db)
                if (nonmembers.any { ServingParticipants.captured(db, history.installation, it).isNotEmpty() }) throw PlanChanged()
            }
            if (members.isEmpty()) within(locked) { work() } else many(coordinator, members.values.toList(), locked, work)
        }
    }

    private fun <T : Any> many(
        coordinator: WorkspaceSettlement,
        proofs: List<WorkspaceReadPin>,
        guard: (Connection) -> Unit,
        work: () -> T,
    ): T {
        within(guard) {}
        val reserved = reserveAll(coordinator, proofs)
        val attempt = Attempt<T> { null }
        return resolved(coordinator, reserved, attempt) { coordinator.writeAll(reserved, guard) { attempt.result = work() } }.value
    }

    /** What the effect returned, once it ran to its end, and the site revision it stands for. */
    private class Attempt<T : Any>(
        private val revision: (T) -> Long?,
    ) {
        var result: T? = null
        val ran: Boolean get() = result != null
        val siteRevision: Long? get() = result?.let(revision)
    }

    /** An acknowledged change: the effect's value and the site revision of its receipt. */
    private class Settled<T : Any>(
        val value: T,
        val siteRevision: Long?,
    )

    /**
     * Runs [write] over reservations already taken; no failure leaves this function before every one of them has been
     * visited. A rolled-back change is cancelled at once and its own failure is rethrown. A change that committed before
     * the failure is answered as the success it is (its caller then audits it), but only when EVERY reservation is proven
     * committed in both stores ([WorkspaceSettlement.proveOrRecover]); with one unproven member the original failure is
     * rethrown and what is still pending is left to the sweep. The catch is not narrowed to unchecked types: the witness
     * backends read files and JDBC directly, so an IOException or SQLException reaches this point unwrapped.
     */
    @Suppress("TooGenericExceptionCaught")
    private fun <T : Any> resolved(
        coordinator: WorkspaceSettlement,
        reserved: List<WorkspaceReservation>,
        attempt: Attempt<T>,
        write: () -> List<WorkspaceReceipt>,
    ): Settled<T> {
        val receipts =
            try {
                write()
            } catch (rejection: Exception) {
                val proven = resolve(coordinator, reserved, rejection, attempt).filterIsInstance<Confirmation.CommittedProven>()
                val value = attempt.result
                if (value == null || reserved.isEmpty() || proven.size != reserved.size) throw rejection
                return Settled(value, proven.first().siteRevision)
            }
        reserved.zip(receipts).forEach { (reservation, receipt) -> requireOwn(reservation, receipt, attempt.siteRevision) }
        return Settled(checkNotNull(attempt.result), receipts.first().resultingSiteRevision)
    }

    /** A write that returned normally still has to carry this reservation's committed receipt. */
    private fun requireOwn(
        reservation: WorkspaceReservation,
        receipt: WorkspaceReceipt,
        expectedRevision: Long?,
    ) {
        if (receipt.outcome == OperationOutcome.CANCELLED) {
            throw DatapipelinesException(PagesErrorCodes.PAGE_CONFLICT, "Workspace reservation cancelled")
        }
        val own = receipt.outcome == OperationOutcome.COMMITTED && receipt.metadata == reservation.target.metadata
        if (!own || receipt.resultingSiteRevision != expectedRevision) throw ContinuityHold()
    }

    /** Reserve every member; a refused reservation resolves the ones already taken before it propagates. */
    @Suppress("TooGenericExceptionCaught") // Any refusal or failure must release the reservations already taken.
    private fun reserveAll(
        coordinator: WorkspaceSettlement,
        proofs: List<WorkspaceReadPin>,
    ): List<WorkspaceReservation> {
        val reserved = mutableListOf<WorkspaceReservation>()
        try {
            proofs.forEach { reserved += coordinator.reserve(it, UUID.randomUUID()) {} }
        } catch (refusal: Exception) {
            resolve(coordinator, reserved, refusal, Attempt<Any> { null })
            throw refusal
        }
        return reserved
    }

    /**
     * Visits every reservation of a refused or failed change, in order and without an early exit: what is still pending is
     * recovered, and each is proven committed or not. One that proves nothing keeps its cause on the original failure.
     */
    @Suppress("TooGenericExceptionCaught") // An unreadable confirmation is kept on the failure and left to the sweep.
    private fun resolve(
        coordinator: WorkspaceSettlement,
        reserved: List<WorkspaceReservation>,
        rejection: Exception,
        attempt: Attempt<*>,
    ): List<Confirmation> =
        reserved.map { reservation ->
            try {
                coordinator.proveOrRecover(reservation, attempt.ran, attempt.siteRevision)
            } catch (secondary: Exception) {
                if (secondary !== rejection) rejection.addSuppressed(secondary)
                Confirmation.NotProven
            }
        }

    /**
     * One platform change of one workspace. The zero-reservation path is taken only after the workspace is proved, under
     * its own lock and before [work], to have no participant; one that joined since the pin rolls the attempt back with
     * nothing done, and the change replans as a member inside the same deadline. After [ATTEMPTS] plans that did not hold
     * it refuses with [busyCode], nothing written.
     */
    private fun <T : Any> platform(
        workspaceId: UUID,
        busyCode: String,
        guard: (Connection) -> Unit,
        work: () -> T,
    ): T {
        val coordinator = settlement ?: return work()
        val history = checkNotNull(continuity)
        val nonmember: (Connection) -> Unit = { db ->
            guard(db)
            if (ServingParticipants.captured(db, history.installation, workspaceId).isNotEmpty()) throw PlanChanged()
        }
        return writer.withinOneDeadline(fleet.budget) {
            var result: T? = null
            var attempts = 0
            while (result == null) {
                if (attempts++ == ATTEMPTS) throw WriterBusy.refusal(busyCode, fleet.seconds)
                result =
                    try {
                        if (history.pin(workspaceId).ready == null) {
                            within(nonmember) { work() }
                        } else {
                            settled(coordinator, workspaceId, guard, {}, { work() }) { null }.value
                        }
                    } catch (_: PlanChanged) {
                        null
                    }
            }
            result
        }
    }

    @Suppress("LongParameterList")
    private fun <T : Any> settled(
        coordinator: WorkspaceSettlement,
        workspaceId: UUID,
        guard: (Connection) -> Unit,
        preview: (Connection) -> Unit,
        effect: (Connection) -> T,
        remoteUnderReservation: (WorkspaceReservation) -> Unit = {},
        revision: (T) -> Long?,
    ): Settled<T> {
        val proof = checkNotNull(continuity).pin(workspaceId)
        within(guard, preview)
        val pending = coordinator.reserve(proof, UUID.randomUUID(), guard)
        val attempt = Attempt(revision)
        return resolved(coordinator, listOf(pending), attempt) {
            remoteUnderReservation(pending)
            listOf(
                coordinator.write(pending, guard) { db ->
                    attempt.result = effect(db)
                    attempt.siteRevision
                },
            )
        }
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

    private companion object {
        const val ATTEMPTS = 3
    }
}

/**
 * A platform change's planned workspace set no longer holds under its locks (a nonmember joined Pages, or the affected
 * set changed): the transaction rolled back and every reservation was resolved; the caller replans within its deadline.
 */
class PlanChanged : RuntimeException("the affected workspace set changed under the lock; replan")
