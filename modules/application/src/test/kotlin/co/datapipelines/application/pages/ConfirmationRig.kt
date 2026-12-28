package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.ServingParticipants
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.WorkspaceJournal
import co.datapipelines.pages.WorkspaceReceipt
import co.datapipelines.pages.WorkspaceReservation
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCodec
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.ServingAdmission
import co.datapipelines.pages.witness.ServingReceipt
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.transaction.support.TransactionCallback
import org.springframework.transaction.support.TransactionOperations
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/** The points of one confirmation, counted per workspace from the moment the writer's reply was lost. */
internal enum class At {
    /** Before a witness observation: for a pending reservation 1 is L2, 2 is L3, 3 is L5 and 4 is a second look after a failure. */
    OBSERVE,

    /** Inside the verification of that observation, between its two reads of the head. */
    BETWEEN,

    /** Before a metadata transaction: 1 is L3 under the marker lock, 2 is L5 without it. */
    TRANSACTION,

    /** Before the settlement is appended (L6). */
    APPEND,

    /** After it landed and before the writer reads it back. */
    APPENDED,

    /** Before the repeatable metadata snapshot of L8 takes its view. */
    SNAPSHOT,

    /** Inside that snapshot: its markers are read and its receipts are not. */
    RECEIPTS,
}

/** What happens at the points of a confirmation. A planted act that was never reached fails the test ([unreached]). */
internal class ConfirmationSeams {
    private val planted = mutableMapOf<Triple<At, UUID, Int>, () -> Unit>()
    private val counts = mutableMapOf<Pair<At, UUID>, Int>()
    private var workspace: UUID? = null
    var confirming = false

    fun plant(
        point: At,
        workspace: UUID,
        ordinal: Int,
        act: () -> Unit,
    ) {
        check(planted.put(Triple(point, workspace, ordinal), act) == null)
    }

    fun reach(
        point: At,
        observed: UUID? = null,
    ) {
        if (!confirming) return
        val current = checkNotNull(observed ?: workspace).also { workspace = it }
        val ordinal = count(point, current) + 1
        counts[point to current] = ordinal
        planted.remove(Triple(point, current, ordinal))?.invoke()
    }

    fun count(
        point: At,
        workspace: UUID,
    ): Int = counts[point to workspace] ?: 0

    fun unreached(): Set<Triple<At, UUID, Int>> = planted.keys
}

/**
 * A writer that committed and lost its reply, over the shared PostgreSQL, a real journal, a real registry publication and the
 * production admission of every observation. Its peer and its sweep reach the same stores without any seam, so an act planted
 * at a point of the confirmation is what another process did just then.
 */
internal class ConfirmationRig(
    root: Path,
    transport: ConfirmationWitness.Transport = ConfirmationWitness.Transport.DIRECT,
) : AutoCloseable {
    val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    val witness = transport.open(identity)
    val seams = ConfirmationSeams()
    private val registry = Files.createDirectory(root.toRealPath().resolve("custody-${UUID.randomUUID()}")).resolve("registry.json")
    private val published: RegistryPin
    val fleet =
        PagesCapabilities.decode(requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() })

    /** What [lost] throws after the commit; the caller of an unproven write gets exactly this. */
    lateinit var rejection: Exception
        private set

    /** How often an effect ran, and every refusal of an append that the writer sent. */
    var effects = 0
        private set
    val refusals = mutableListOf<Exception>()

    /** Before each append and each transaction of the writer, whether or not a reply was lost. */
    var beforeAppend: (WitnessKind) -> Unit = {}
    var beforeTransaction: () -> Unit = {}

    /** Answers the next observation instead of the witness, and undoes a fault that only the current one may meet. */
    var standIn: WorkspacePrefix? = null
    private var undo: () -> Unit = {}

    init {
        SharedPostgres.ownerJdbc.execute("TRUNCATE site_operations, site_continuity, sites, site_content_stores CASCADE")
        val custodian = RegistryCustodian(registry)
        val virgin = custodian.first(record(1L, EnrollmentPhase.ENROLLING))
        published = custodian.update(virgin) { record(2L, EnrollmentPhase.ACTIVE) }
        Files.write(admission, receipt())
        witness.provision(1L, seed(virgin, published))
    }

    private val plainSource = SharedPostgres.dataSource()
    val jdbc = JdbcTemplate(plainSource)
    val plain = TransactionTemplate(DataSourceTransactionManager(plainSource))
    private val source = SeamedSource(SharedPostgres.dataSource(), seams)
    private val writerJdbc = JdbcTemplate(source)
    private val transactions = LossyTransactions(TransactionTemplate(DataSourceTransactionManager(source)))

    private val authority =
        WorkspaceAuthority(witness.replay) { expected, fence, kind, body ->
            beforeAppend(kind)
            if (kind == WitnessKind.SETTLE) seams.reach(At.APPEND)
            val written = refused { witness.append(expected, fence, kind, body) }
            if (kind == WitnessKind.SETTLE) seams.reach(At.APPENDED)
            written
        }
    private val rules = DesignCompatibility(fleet, WorkspaceContinuity(identity.installation, ::observed, ::captured), authority)
    val writer = DesignWriter(MetadataWriterGuard.NONE, transactions, writerJdbc, DesignFleetFence(writerJdbc, 4), rules)

    /** The same installation from another replica. */
    val continuity = WorkspaceContinuity(identity.installation, witness.peer::observe, ::captured)
    val peer = WorkspaceSettlement(continuity, witness.peer, plain, jdbc)

    fun workspace(): UUID =
        UUID.randomUUID().also {
            check(jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", it, "confirm-$it") == 1)
        }

    /** The writer's site command; its effect answers [revision]. */
    fun site(
        id: UUID,
        revision: Long = 11L,
    ): Long = writer.site(id, {}) { changed(id).let { revision } }

    /** One change shared by [ids], in one metadata transaction. */
    fun shared(ids: Set<UUID>): String = writer.definition("ds", ids, "datasource.write.busy") { changed(ids.first()).let { "shared" } }

    fun changed(id: UUID) {
        effects++
        check(writerJdbc.update("UPDATE workspaces SET display_name = 'After' WHERE id = ?", id) == 1)
    }

    /** Runs [command] and loses the reply of the transaction that comes [after] transactions behind the committed effect. */
    fun <T> lost(
        after: Int = 0,
        command: () -> T,
    ): Result<T> {
        rejection = DataAccessResourceFailureException("the commit reply was lost")
        transactions.lossAfter = after
        return runCatching(command).also { seams.confirming = false }
    }

    /** The next observation of the writer, and only that one, meets what [act] did. */
    fun once(
        undo: () -> Unit,
        act: () -> Unit,
    ) {
        this.undo = undo
        act()
    }

    /** The publication on the serving mount is a valid one and not the pinned one, for one observation. */
    fun replaceRegistry() = replaced(registry) { RegistryCodec.encode(record(3L, EnrollmentPhase.ACTIVE)) }

    /** The serving receipt beside it is not readable, for one observation. */
    fun breakAdmission() = replaced(admission) { it.copyOf(it.size - 1) }

    private fun replaced(
        file: Path,
        content: (ByteArray) -> ByteArray,
    ) {
        val original = Files.readAllBytes(file)
        once({ Files.write(file, original) }) { Files.write(file, content(original)) }
    }

    fun scope(id: UUID) = ContinuityScope(identity.installation, id)

    fun prefix(id: UUID): WorkspacePrefix = witness.peer.observe(scope(id))

    /** Another workspace is written, so the head moves and nothing of the writer's own workspace does. */
    fun sibling() {
        change(workspace(), null)
    }

    /** The peer's committed and settled change of [id]. */
    fun change(
        id: UUID,
        revision: Long?,
    ): WorkspaceReceipt = peer.write(reserve(id), {}) { revision }

    fun reserve(id: UUID): WorkspaceReservation = peer.reserve(continuity.pin(id), UUID.randomUUID()) {}

    /** The peer's metadata commit alone; its reservation stays pending. */
    fun commit(
        reservation: WorkspaceReservation,
        revision: Long?,
    ) {
        plain.execute { jdbc.execute(ConnectionCallback { db -> WorkspaceJournal(db).write(reservation, 1L) { revision } }) }
    }

    /** A recovery sweep of the peer that sees every pending workspace as old enough: how many it recovered. */
    fun sweep(through: WorkspaceAuthority = witness.peer): Int {
        var now = 0L
        val sweep = PagesRecoverySweep(DesignCompatibility(fleet, continuity, through), plain, jdbc, Duration.ZERO, clock = { now++ })
        return listOf(sweep.tick(), sweep.tick()).sumOf { it.recovered }
    }

    data class Stored(
        val operation: UUID,
        val sequence: Long,
        val status: String,
        val revision: Long?,
    )

    fun receipts(id: UUID): List<Stored> =
        jdbc.query(
            "SELECT operation_id, reserved_sequence, status, resulting_site_revision FROM site_operations " +
                "WHERE workspace_id = ? ORDER BY reserved_sequence",
            { row, _ ->
                val revision = row.getObject(4, Long::class.javaObjectType)
                Stored(row.getObject(1, UUID::class.java), row.getLong(2), row.getString(3), revision)
            },
            id,
        )

    fun name(id: UUID): String? = jdbc.queryForObject("SELECT display_name FROM workspaces WHERE id = ?", String::class.java, id)

    override fun close() = witness.close()

    private fun observed(scope: ContinuityScope): WorkspacePrefix {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "a witness read inside a metadata transaction" }
        seams.reach(At.OBSERVE, scope.workspaceId)
        standIn?.let {
            standIn = null
            return it
        }
        try {
            ServingReceipt.read(registry, identity.installation, witness.location)
            val serving = ServingAdmission(registry, published, identity, witness.location, 1L, 1L, witness.replay)
            val tip = serving.verify(fleet) { _, _ -> seams.reach(At.BETWEEN) }
            return serving.prefix(scope, tip)
        } finally {
            undo.also { undo = {} }()
        }
    }

    /** A process start of another peer over the same publication. */
    fun start() {
        EnrolledStartup(identity.installation, WitnessTarget(witness.location, null), registry).verify(fleet, jdbc) {}
    }

    fun captured(scope: ContinuityScope) =
        checkNotNull(
            jdbc.execute(ConnectionCallback { db -> ServingParticipants.captured(db, identity.installation, scope.workspaceId) }),
        )

    @Suppress("TooGenericExceptionCaught") // Each transport refuses a stale head with its own type.
    private fun <T> refused(append: () -> T): T =
        try {
            append()
        } catch (failure: Exception) {
            refusals += failure
            throw failure
        }

    private inner class LossyTransactions(
        private val delegate: TransactionOperations,
    ) : TransactionOperations {
        /** How many transactions pass between the one that committed the effect and the one whose reply is lost. */
        var lossAfter: Int? = null
        private var remaining: Int? = null

        override fun <T> execute(action: TransactionCallback<T>): T {
            beforeTransaction()
            seams.reach(At.TRANSACTION)
            val before = effects
            val answer = delegate.execute(action)
            if (effects > before) remaining = lossAfter
            remaining?.let { left -> if (left > 0) remaining = left - 1 else lose() }
            return answer
        }

        private fun lose(): Nothing {
            lossAfter = null
            remaining = null
            seams.confirming = true
            throw rejection
        }
    }

    private val admission get() = registry.resolveSibling("registry.json.admission")

    private fun record(
        generation: Long,
        phase: EnrollmentPhase,
    ) = EnrollmentRecord(generation, identity.installation, phase, false, witness.location, emptyMap(), emptyList())

    private fun receipt(): ByteArray =
        WitnessCoordinates.encode(
            witness.receipt +
                mapOf(
                    "format" to 1L,
                    "installation_id" to identity.installation.toString(),
                    "witness_id" to identity.witness.toString(),
                    "witness_target" to WitnessCoordinates.fields(witness.location),
                    "epoch" to 1L,
                    "admission" to 1L,
                    "generation" to published.generation,
                    "digest" to published.digest,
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
}

/** The writer's connections, with a seam where a read-only snapshot begins and one before it reads its first receipt. */
private class SeamedSource(
    source: DataSource,
    private val seams: ConfirmationSeams,
) : DelegatingDataSource(source) {
    override fun getConnection(): Connection = seamed(super.getConnection())

    private fun seamed(connection: Connection): Connection {
        var reading = false
        return Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Connection::class.java)) { _, method, arguments ->
            if (method.name == "setReadOnly" && arguments[0] == true) {
                reading = true
                seams.reach(At.SNAPSHOT)
            }
            if (method.name == "prepareStatement" && reading && "FROM public.site_operations WHERE" in arguments[0] as String) {
                reading = false
                seams.reach(At.RECEIPTS)
            }
            try {
                method.invoke(connection, *arguments.orEmpty())
            } catch (failure: InvocationTargetException) {
                throw failure.targetException
            }
        } as Connection
    }
}
