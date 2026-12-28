package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.ParticipantMarkers
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import java.nio.file.Path
import java.time.Duration
import java.util.UUID

/** How far a first use got before its writer stopped. */
enum class Stopped {
    /** S2: the metadata record alone. */
    RECORDED,

    /** S4: the record and its witnessed membership. */
    JOINED,

    /** S7 with a free slot: sequence 1 is reserved under the recorded operation. */
    RESERVED,
}

/**
 * One process of an enrolled installation, a writer or a sweep, whose every witness append, witness observation and metadata
 * transaction has a seam; [base] is the installation itself and its other replica, which have none.
 */
internal class FirstUseRig(
    root: Path,
) : AutoCloseable {
    val base = ConfirmationRig(root)
    private val installation = base.identity.installation

    /** Every append this process attempted, whether or not it landed. */
    val attempts = mutableListOf<Pair<UUID, WitnessKind>>()

    /** How often an effect of [change] ran, committed or not. */
    var effects = 0
        private set
    var beforeAppend: (UUID, WitnessKind) -> Unit = { _, _ -> }
    var afterAppend: (UUID, WitnessKind) -> Unit = { _, _ -> }
    var beforeObserve: (UUID) -> Unit = {}
    val transactions = Seamed(base.plain)

    private val authority = WorkspaceAuthority(base.witness.replay, ::append)
    val continuity =
        WorkspaceContinuity(
            installation,
            { scope -> beforeObserve(scope.workspaceId).let { base.witness.peer.observe(scope) } },
            base::captured,
        )
    val settlement = WorkspaceSettlement(continuity, authority, transactions, base.jdbc)
    private val rules = DesignCompatibility(base.fleet, continuity, authority)
    private val writer = DesignWriter(MetadataWriterGuard.NONE, transactions, base.jdbc, DesignFleetFence(base.jdbc, BUDGET), rules)
    var now = 0L

    private fun append(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
    ): WitnessHead {
        val workspace = UUID.fromString(WitnessCoordinates.document(body)["workspace_id"] as String)
        attempts += workspace to kind
        beforeAppend(workspace, kind)
        return base.witness.append(expected, fence, kind, body).also { afterAppend(workspace, kind) }
    }

    fun attempted(
        id: UUID,
        kind: WitnessKind,
    ): Int = attempts.count { it == id to kind }

    /** The writer's change of [id]; [then] runs inside its transaction after the effect. */
    fun change(
        id: UUID,
        then: () -> Unit = {},
    ): String =
        writer.mutate(DesignAddress(id, DesignKind.SHAPE, UUID.randomUUID()), {}) {
            effects++
            check(base.jdbc.update("UPDATE workspaces SET display_name = 'After' WHERE id = ?", id) == 1)
            then()
            "done"
        }

    fun sweep(batch: Int = BATCH) = PagesRecoverySweep(rules, transactions, base.jdbc, Duration.ofSeconds(AGE), batch, clock = { now })

    /** The next tick of [sweep], [seconds] later. */
    fun tick(
        sweep: PagesRecoverySweep,
        seconds: Long = AGE,
    ): PagesRecoveryReport {
        now += Duration.ofSeconds(seconds).toNanos()
        return sweep.tick()
    }

    /** A first use of [id] whose writer stopped at [at]; answers its recorded operation. */
    fun stopped(
        id: UUID,
        at: Stopped,
    ): UUID {
        val operation = UUID.randomUUID()
        base.plain.execute {
            base.jdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).initializeFirstUse(scope(id), 1L, operation) })
        }
        if (at != Stopped.RECORDED) join(id)
        if (at == Stopped.RESERVED) reserve(id, operation)
        return operation
    }

    /** The membership of [id], witnessed by the other replica. */
    fun join(id: UUID): WorkspacePrefix = base.witness.peer.join(base.prefix(id))

    private fun reserve(
        id: UUID,
        operation: UUID,
    ): WorkspaceReservation {
        val member = base.prefix(id)
        val zero = checkNotNull(member.markers).metadata
        val target = ParticipantMarkers(zero.copy(committedSequence = 1L, epoch = 1L), null)
        return base.witness.peer.reserve(member, operation, target)
    }

    /** A joined member whose confirmed marker is still zero, as the previous schema left one. */
    fun confirmedZero(id: UUID) {
        join(id)
        base.plain.execute { base.jdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).initialize(scope(id)) }) }
    }

    /** The head moves and nothing of any workspace with metadata does. */
    fun move() {
        join(UUID.randomUUID())
    }

    fun hold(id: UUID): WorkspacePrefix = base.witness.peer.close(base.prefix(id))

    /** What decides whether anything was appended: the head of the journal and everything witnessed about [id]. */
    fun witnessed(prefix: WorkspacePrefix): List<Any?> = listOf(prefix.deployment, prefix.stamp())

    fun scope(id: UUID) = ContinuityScope(installation, id)

    /** The operation recorded for the first use of [id]; null on a confirmed marker. */
    fun recorded(id: UUID): UUID? =
        base.jdbc.queryForObject("SELECT first_use_operation_id FROM site_continuity WHERE workspace_id = ?", UUID::class.java, id)

    /** Committed sequence and epoch of the stored marker. */
    fun marker(id: UUID): Pair<Long, Long> =
        checkNotNull(
            base.jdbc.queryForObject(
                "SELECT committed_sequence, metadata_epoch FROM site_continuity WHERE workspace_id = ?",
                { row, _ -> row.getLong(1) to row.getLong(2) },
                id,
            ),
        )

    /** Sites that [dirty] planted, removed by the owner on [close] (the application may not delete one) for the next suite. */
    private val planted = mutableListOf<UUID>()

    /** Another process moves the record of [id] to [fence] on its own connection; the recorded operation stays. */
    fun refence(
        id: UUID,
        fence: Long,
    ) {
        check(base.jdbc.update("UPDATE site_continuity SET first_use_fence = ? WHERE workspace_id = ?", fence, id) == 1)
    }

    /** Another process gives [id] a site on its own connection: the record keeps its operation and fence and is no longer clean. */
    fun dirty(id: UUID) {
        val site = UUID.randomUUID().also { planted += it }
        val inserted =
            base.jdbc.update(
                "INSERT INTO public.sites (id, workspace_id, name, revision, policies_json, branding_json) " +
                    "VALUES (?, ?, 'planted', 1, '{}'::jsonb, '{}'::jsonb)",
                site,
                id,
            )
        check(inserted == 1)
    }

    /**
     * Where [id] stands in both stores: everything witnessed about it, every stored column of its metadata row, and that row
     * as the journal reads it, whose cleanliness no column stores.
     */
    fun position(id: UUID): List<Any?> =
        listOf(
            base.prefix(id).stamp(),
            base.jdbc.queryForMap("SELECT * FROM site_continuity WHERE workspace_id = ?", id),
            base.jdbc.execute(ConnectionCallback { db -> listOfNotNull(WorkspaceJournal(db).observe(scope(id))) }),
        )

    /** Status and operation of every receipt of [id], oldest first. */
    fun receipts(id: UUID): List<Pair<String, UUID>> = base.receipts(id).map { it.status to it.operation }

    fun clearSeams() {
        beforeAppend = { _, _ -> }
        afterAppend = { _, _ -> }
        beforeObserve = {}
        transactions.before = {}
        transactions.beforeCommit = {}
    }

    override fun close() {
        try {
            planted.forEach { SharedPostgres.ownerJdbc.update("DELETE FROM public.sites WHERE id = ?", it) }
        } finally {
            base.close()
        }
    }

    /** This process's transactions, with a seam before each one and one inside it after its last statement. */
    class Seamed(
        private val delegate: TransactionOperations,
    ) : TransactionOperations {
        var before: () -> Unit = {}
        var beforeCommit: () -> Unit = {}

        override fun <T> execute(action: TransactionCallback<T>): T {
            before()
            return delegate.execute { status -> action.doInTransaction(status).also { beforeCommit() } }
        }
    }

    companion object {
        const val AGE = 25L
        private const val BATCH = 100
        private const val BUDGET = 4
    }
}
