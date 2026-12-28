package co.datapipelines.web.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.WorkspaceSettlement
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.io.IOException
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

/** The writer's transactions with seams around each one and its commit, and one armed failure for the next one. */
class HookedTransactions(
    private val delegate: TransactionOperations,
) : TransactionOperations {
    var before: () -> Unit = {}
    var after: () -> Unit = {}

    /** Inside the open transaction after its last statement: what it throws rolls the work back. */
    var beforeCommit: () -> Unit = {}

    /** After a commit that landed: what it throws is a lost commit reply. */
    var afterCommit: () -> Unit = {}
    private var armed: Exception? = null

    /** The next transaction the writer opens fails once with [failure], before it starts. */
    fun failNext(failure: Exception) {
        armed = failure
    }

    fun clear() {
        before = {}
        after = {}
        beforeCommit = {}
        afterCommit = {}
        armed = null
    }

    override fun <T> execute(action: TransactionCallback<T>): T {
        armed?.let {
            armed = null
            throw it
        }
        before()
        val answer =
            try {
                delegate.execute { status -> action.doInTransaction(status).also { beforeCommit() } }
            } finally {
                after()
            }
        afterCommit()
        return answer
    }
}

/**
 * The witness a writer reaches: the real journal, with a seam on each side of an append and an [outage] of every read and
 * append. A membership may only be witnessed once its metadata record is committed, which [recorded] reads on a connection
 * of its own, because no metadata transaction is open at an append.
 */
class SeamedWitness(
    private val history: DirectoryWitness,
    private val recorded: (UUID) -> Int,
) {
    var beforeAppend: (WitnessKind) -> Unit = {}
    var afterAppend: (WitnessKind) -> Unit = {}

    /** While set, every read and append fails with an exception of its own. */
    var outage: (() -> Exception)? = null

    /** The next read fails once. */
    var lostRead: Exception? = null
    val authority = WorkspaceAuthority(::replay, ::append)

    fun clear() {
        beforeAppend = {}
        afterAppend = {}
        outage = null
        lostRead = null
    }

    private fun replay(visit: (WitnessEntry) -> Unit): WitnessHead {
        outage?.let { throw it() }
        lostRead?.let {
            lostRead = null
            throw it
        }
        return history.replay(visit)
    }

    private fun append(
        expected: WitnessHead,
        fence: Long,
        kind: WitnessKind,
        body: ByteArray,
    ): WitnessHead {
        ordered(kind, body)
        beforeAppend(kind)
        outage?.let { throw it() }
        return history.advance(expected, fence, kind, body).also { afterAppend(kind) }
    }

    /** No append runs inside a metadata transaction, and a membership only follows its committed record. */
    private fun ordered(
        kind: WitnessKind,
        body: ByteArray,
    ) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) throw AssertionError("an append inside a metadata transaction")
        if (kind == WitnessKind.MEMBERSHIP) {
            val workspace = UUID.fromString(WitnessCoordinates.document(body)["workspace_id"] as String)
            if (recorded(workspace) != 1) throw AssertionError("a membership is witnessed before its record is committed")
        }
    }
}

/**
 * An enrolled installation over the shared PostgreSQL, a real directory journal with its registry publication and admission
 * receipt, and the production lock guard, with the probe and the seams wired in. The application module's rig of the same
 * name takes no lock; this one proves lock order.
 */
class EnrolledWriterRig(
    root: Path,
    private val jdbc: JdbcTemplate,
    private val plain: TransactionOperations,
    val guard: JdbcReleaseMutationGuard = JdbcReleaseMutationGuard(jdbc, 4),
) {
    val journal: Path =
        Files.createDirectory(root.toRealPath().resolve("rig-${UUID.randomUUID()}")).also { Files.createFile(it.resolve("writer.lock")) }
    val probe = WitnessProbe()
    val transactions = HookedTransactions(plain)
    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val location = WitnessLocation.Directory(journal)
    private val registry = Files.createDirectory(root.toRealPath().resolve("custody-${UUID.randomUUID()}")).resolve("registry.json")
    private val history = DirectoryWitness(journal, identity)

    /** The installation read without any seam: what is durable. */
    val peer = WorkspaceAuthority(history)
    val witness = SeamedWitness(history) { rows("site_continuity", it) }

    init {
        val custodian = RegistryCustodian(registry)
        val virgin = custodian.first(record(1L, EnrollmentPhase.ENROLLING))
        val published = custodian.update(virgin) { record(2L, EnrollmentPhase.ACTIVE) }
        Files.write(registry.resolveSibling("registry.json.admission"), admission(published))
        history.provision(1L, seed(virgin, published))
    }

    private val fleet =
        PagesCapabilities.decode(
            requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() },
        )
    val continuity = WorkspaceContinuity(identity.installation, probe.around(witness.authority::observe), ::captured)
    val rules = DesignCompatibility(fleet, continuity, witness.authority)
    val writer = DesignWriter(guard, transactions, jdbc, DesignFleetFence(jdbc, 4), rules)

    /** Another replica: same journal and database, its own unhooked transactions. */
    private val other = WorkspaceContinuity(identity.installation, peer::observe, ::captured)
    private val replica = WorkspaceSettlement(other, peer, plain, jdbc)

    /** A process start of another peer over the same publication. Every other installation's rows must be gone. */
    fun startPeer() {
        EnrolledStartup(identity.installation, WitnessTarget(location, null), registry).verify(fleet, jdbc) {}
    }

    fun clearSeams() {
        transactions.clear()
        witness.clear()
        probe.failure = null
        probe.onRead = {}
    }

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

    /** A first use of [workspace] whose witness failed just before [step]; answers the operation it recorded. */
    fun interrupted(
        workspace: UUID,
        step: WitnessKind,
    ): UUID {
        witness.beforeAppend = { if (it == step) throw IOException("no witness") }
        val stopped = runCatching { writer.mutate(DesignAddress(workspace, DesignKind.SHAPE, UUID.randomUUID()), {}) { "unreachable" } }
        witness.beforeAppend = {}
        check(stopped.isFailure)
        return checkNotNull(recorded(workspace)) { "the first use was not recorded" }
    }

    /** The operation of the recorded first use of [workspace]; null when there is no row or the marker is confirmed. */
    fun recorded(workspace: UUID): UUID? =
        jdbc
            .queryForList("SELECT first_use_operation_id FROM site_continuity WHERE workspace_id = ?", UUID::class.java, workspace)
            .singleOrNull()

    /** What the sweep of any peer does with an aged first use of [workspace]. */
    fun resume(workspace: UUID): WorkspaceReceipt = replica.resume(peer.observe(scope(workspace)), checkNotNull(recorded(workspace)))

    /** Another process's writer: the same journal and database, its own lock guard and no seam but [transactions]. */
    fun second(transactions: TransactionOperations): DesignWriter =
        DesignWriter(
            JdbcReleaseMutationGuard(jdbc, 4),
            transactions,
            jdbc,
            DesignFleetFence(jdbc, 4),
            DesignCompatibility(fleet, other, peer),
        )

    /** The other replica resolves the reservation it left open. */
    fun recover(reservation: WorkspaceReservation): WorkspaceReceipt = replica.recover(reservation)

    fun outcomes(workspace: UUID): List<String?> =
        jdbc.queryForList(
            "SELECT status FROM site_operations WHERE workspace_id = ? ORDER BY reserved_sequence",
            String::class.java,
            workspace,
        )

    /** The settled operations of [workspace] with their witnessed outcomes, oldest first. */
    fun witnessed(workspace: UUID): List<Pair<UUID, String>> {
        val settled = mutableListOf<Pair<UUID, String>>()
        history.replay { entry ->
            if (entry.kind == WitnessKind.SETTLE) {
                val event = WitnessCoordinates.document(entry.payload)
                if (event["workspace_id"] == workspace.toString()) {
                    settled.add(0, UUID.fromString(event["operation_id"] as String) to event["outcome"] as String)
                }
            }
        }
        return settled
    }

    /** How many entries of [kind] the journal holds about [workspace]. */
    fun entries(
        workspace: UUID,
        kind: WitnessKind,
    ): Int {
        var found = 0
        history.replay { entry ->
            if (entry.kind == kind && WitnessCoordinates.document(entry.payload)["workspace_id"] == workspace.toString()) found++
        }
        return found
    }

    fun rows(
        table: String,
        workspace: UUID,
    ): Int = checkNotNull(jdbc.queryForObject("SELECT count(*) FROM $table WHERE workspace_id = ?", Int::class.java, workspace))

    private fun record(
        generation: Long,
        phase: EnrollmentPhase,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, location, emptyMap(), emptyList())

    private fun admission(pin: RegistryPin): ByteArray =
        WitnessCoordinates.encode(
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "witness_id" to identity.witness.toString(),
                "witness_target" to WitnessCoordinates.fields(location),
                "epoch" to 1L,
                "admission" to 1L,
                "generation" to pin.generation,
                "digest" to pin.digest,
            ),
        )

    /** The closed first-enrollment evidence the operator command journals before activation. */
    private fun seed(
        before: RegistryPin,
        after: RegistryPin,
    ): ByteArray {
        val shared =
            mapOf(
                "format" to 1L,
                "installation_id" to identity.installation.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val requirements =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val generations =
            mapOf(
                "witness_id" to identity.witness.toString(),
                "predecessor_sequence" to null,
                "predecessor_fence" to null,
                "epoch" to 1L,
                "admission_generation" to 1L,
                "before_generation" to before.generation,
                "before_digest" to before.digest,
                "after_generation" to after.generation,
                "after_digest" to after.digest,
            )
        return WitnessCoordinates.encode(shared + generations + mapOf("seed" to shared + requirements))
    }

    private fun captured(key: ContinuityScope) =
        checkNotNull(
            jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, key.workspaceId) }),
        )
}
