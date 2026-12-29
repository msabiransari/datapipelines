package co.datapipelines.application.pages

import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.PostgresCustodyExtension
import co.datapipelines.pages.witness.PostgresWitness
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessCustodyWriter
import co.datapipelines.pages.witness.WitnessEntry
import co.datapipelines.pages.witness.WitnessHead
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessKind
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessReconciliationPort
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import java.nio.file.Files
import java.nio.file.Path

internal enum class CustodyBackend { DIRECTORY, POSTGRES }

/** One empty witness of either kind, opened separately as custodian and as serving runtime. */
internal sealed interface WitnessInstallation : AutoCloseable {
    val location: WitnessLocation

    /** What a serving peer is configured with, and the directory its witness credential is mounted in. */
    val target: WitnessTarget
    val mount: Path

    val custody: WorkspaceAuthority
    val runtime: WorkspaceAuthority
    val writer: WitnessCustodyWriter
    val port: WitnessReconciliationPort
    val reconstruction: WitnessReconstruction

    /** What the admission receipt of this kind carries beyond the shared fields. */
    val receipt: Map<String, Any?>

    fun provision(seed: ByteArray): WitnessHead

    /** Adds custody-v1 to a provisioned history. */
    fun installCustody()

    /** The operator retires the installation under the next fence. */
    fun retire(): WitnessHead

    fun replay(visit: (WitnessEntry) -> Unit): WitnessHead

    fun head(): WitnessHead = replay { }

    /** Stored recovery reports, current or not. */
    fun reports(): Int

    /** Raw committed RELEASE frames, counted from the journal itself and not from a folded workspace state. */
    fun releases(): Int {
        var count = 0
        replay { if (it.kind == WitnessKind.RELEASE) count++ }
        return count
    }

    companion object {
        fun of(
            backend: CustodyBackend,
            work: Path,
            identity: WitnessIdentity,
        ): WitnessInstallation =
            when (backend) {
                CustodyBackend.DIRECTORY -> DirectoryInstallation(Files.createTempDirectory(work, "journal-").toRealPath(), identity)
                CustodyBackend.POSTGRES -> PostgresInstallation(Files.createTempDirectory(work, "witness-").toRealPath(), identity)
            }
    }
}

internal class DirectoryInstallation(
    private val root: Path,
    identity: WitnessIdentity,
) : WitnessInstallation {
    init {
        Files.createFile(root.resolve("writer.lock"))
    }

    override val location = WitnessLocation.Directory(root)
    override val target = WitnessTarget(location, null)
    override val mount: Path = root
    private val base = DirectoryWitness(root, identity)
    private val extension = DirectoryCustodyExtension(root, identity)
    override val custody = WorkspaceAuthority(base)
    override val runtime = custody
    override val writer: WitnessCustodyWriter = extension
    override val port: WitnessReconciliationPort = extension
    override val reconstruction = WitnessReconstruction(base)
    override val receipt = emptyMap<String, Any?>()

    override fun provision(seed: ByteArray): WitnessHead = base.provision(1L, seed)

    override fun installCustody() {
        extension.writeCutoverOnce(head())
    }

    override fun retire(): WitnessHead = head().let { base.advance(it, it.fence + 1, WitnessKind.RETIRE, "retired".toByteArray()) }

    override fun replay(visit: (WitnessEntry) -> Unit): WitnessHead = base.replay(visit)

    override fun reports(): Int = Files.list(root.resolve("custody-v1/reports")).use { it.count().toInt() }

    override fun close() = Unit
}

internal class PostgresInstallation(
    override val mount: Path,
    identity: WitnessIdentity,
) : WitnessInstallation {
    val database = CustodyPostgres(identity, CustodyPostgres.suffix()).also { it.bootstrap() }
    override val location = database.location
    override val target = WitnessTarget(location, CREDENTIAL)
    private val base = PostgresWitness(database.source(database.operator), database.pin(database.operator))
    override val custody = WorkspaceAuthority(base)
    override val runtime = WorkspaceAuthority(PostgresWitness(database.source(database.runtime), database.pin(database.runtime)))
    override val writer: WitnessCustodyWriter =
        PostgresCustodyExtension(database.source(database.operator), database.pin(database.operator))
    override val port: WitnessReconciliationPort =
        PostgresCustodyExtension(database.source(database.runtime), database.pin(database.runtime))
    override val reconstruction = WitnessReconstruction(base)
    override val receipt =
        mapOf(
            "system_identifier" to CustodyPostgres.systemIdentifier,
            "participant_primaries" to listOf(CustodyPostgres.OTHER_SYSTEM),
            "role" to database.runtime,
        )

    init {
        val login = mapOf("username" to database.runtime, "password" to CustodyPostgres.PASSWORD)
        Files.write(mount.resolve(CREDENTIAL), WitnessCoordinates.encode(login))
        Files.copy(CustodyPostgres.certificate, mount.resolve("root.crt"))
    }

    override fun provision(seed: ByteArray): WitnessHead = base.provision(1L, seed)

    override fun installCustody() = database.installCustody()

    override fun retire(): WitnessHead = head().let { base.advance(it, it.fence + 1, WitnessKind.RETIRE, "retired".toByteArray()) }

    override fun replay(visit: (WitnessEntry) -> Unit): WitnessHead = base.replay(visit)

    override fun reports(): Int = database.count("recovery_reports").toInt()

    override fun close() = database.close()

    private companion object {
        const val CREDENTIAL = "runtime"
    }
}
