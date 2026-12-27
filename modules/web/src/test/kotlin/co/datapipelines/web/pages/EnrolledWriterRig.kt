package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.WorkspaceSettlement
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/** Records every witness read and whether a metadata transaction was open on the reading thread (original line 269). */
class WitnessProbe {
    var reads = 0
        private set
    var insideTransaction = 0
        private set

    /** Set to make the witness unreadable. */
    var failure: Exception? = null

    /** Runs before each read answers, with its ordinal since [reset]: the seam between a pin and its revalidation. */
    var onRead: (Int) -> Unit = {}

    fun reset() {
        reads = 0
        insideTransaction = 0
    }

    fun around(history: (ContinuityScope) -> WorkspacePrefix): (ContinuityScope) -> WorkspacePrefix =
        { scope ->
            reads++
            val open =
                TransactionSynchronizationManager.isActualTransactionActive() ||
                    TransactionSynchronizationManager.isSynchronizationActive()
            if (open) insideTransaction++
            onRead(reads)
            failure?.let { throw it }
            history(scope)
        }
}

/** The writer's transactions with a seam before each one starts, and one armed failure for the next one. */
class HookedTransactions(
    private val delegate: TransactionOperations,
) : TransactionOperations {
    var before: () -> Unit = {}
    var after: () -> Unit = {}
    private var armed: Exception? = null

    /** The next transaction the writer opens fails once with [failure], before it starts. */
    fun failNext(failure: Exception) {
        armed = failure
    }

    override fun <T> execute(action: TransactionCallback<T>): T {
        armed?.let {
            armed = null
            throw it
        }
        before()
        return try {
            delegate.execute(action)
        } finally {
            after()
        }
    }
}

/**
 * An enrolled installation over the shared PostgreSQL, a real directory journal and the production lock guard, with the probe
 * and the seam wired in. The application module's rig of the same name takes no lock; this one proves lock order.
 */
class EnrolledWriterRig(
    root: Path,
    private val jdbc: JdbcTemplate,
    private val plain: TransactionOperations,
    val guard: JdbcReleaseMutationGuard = JdbcReleaseMutationGuard(jdbc, 4),
) {
    val journal: Path = Files.createDirectory(root.resolve("rig-${UUID.randomUUID()}"))
    val probe = WitnessProbe()
    val transactions = HookedTransactions(plain)
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val history: DirectoryWitness
    val peer: WorkspaceAuthority

    init {
        Files.createFile(journal.resolve("writer.lock"))
        history = DirectoryWitness(journal, identity)
        history.provision(1L, "enrolled".toByteArray())
        peer = WorkspaceAuthority(history)
    }

    val continuity = WorkspaceContinuity(identity.installation, probe.around(peer::observe), ::captured)
    val rules =
        DesignCompatibility(
            PagesCapabilities.decode(
                requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
            ),
            continuity,
            peer,
        )
    val writer = DesignWriter(guard, transactions, jdbc, DesignFleetFence(jdbc, 4), rules)

    /** Another replica: same journal and database, its own unhooked transactions. */
    private val other = WorkspaceContinuity(identity.installation, peer::observe, ::captured)
    private val replica = WorkspaceSettlement(other, peer, plain, jdbc)

    fun scope(workspace: UUID) = ContinuityScope(identity.installation, workspace)

    fun state(workspace: UUID): WorkspacePrefix.State = peer.observe(scope(workspace)).state

    fun committed(workspace: UUID): Long =
        peer
            .ready(scope(workspace))
            .markers.metadata.committedSequence

    fun head() = history.read().head

    fun hold(workspace: UUID) = peer.close(peer.observe(scope(workspace)))

    /** A committed first use (or a later change) made by the other replica. */
    fun change(workspace: UUID): WorkspaceReceipt = replica.write(pending(workspace), {}) { null }

    /** A reservation the other replica has taken and not finished. */
    fun pending(workspace: UUID) = replica.reserve(other.pin(workspace), UUID.randomUUID()) {}

    /** The other replica resolves the reservation it left open. */
    fun recover(reservation: WorkspaceReservation): WorkspaceReceipt = replica.recover(reservation)

    fun outcomes(workspace: UUID): List<String?> =
        jdbc.queryForList(
            "SELECT status FROM site_operations WHERE workspace_id = ? ORDER BY reserved_sequence",
            String::class.java,
            workspace,
        )

    private fun captured(key: ContinuityScope) =
        checkNotNull(
            jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }),
        )
}
