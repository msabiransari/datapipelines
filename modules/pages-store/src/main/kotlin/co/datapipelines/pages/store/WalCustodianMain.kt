package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * Dedicated continuous WAL receiver entrypoint (`pages-wal-custodian`, A3 & Section H `d6`).
 * Validates `DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS`, acquires a fresh per-start grant over the read-only mounted
 * permit helper Unix socket before its first connection, holds one durable replication slot per physical source,
 * supervises the slot-bound `pg_receivewal` tagged with the start UUID, and moves completed WAL from the spool to the
 * archive within each cycle budget. Any loss of the child, the slot or the spool ends this start, so that its successor
 * takes the same grant path.
 */
object WalCustodianMain {
    @JvmStatic
    fun main(args: Array<String>) {
        val status = execute(System.getenv(), System.out::println, System.err::println)
        if (status != 0) exitProcess(status)
    }

    internal fun execute(
        env: Map<String, String>,
        out: (String) -> Unit,
        err: (String) -> Unit,
    ): Int =
        try {
            val budget = TimeoutEnv.parseUploadCycle(env)
            val profilePath = Path.of(env.getValue("DP_PAGES_STORE_PROFILE"))
            require(profilePath.isAbsolute && profilePath.toRealPath() == profilePath)
            val profile = StoreProfile.decode(Files.readAllBytes(profilePath))
            val mounts = MountedCredentials(Path.of(env["DP_PAGES_SECRETS_ROOT"] ?: "/run/secrets/dp-pages"))
            val spool = Path.of(env["DP_PAGES_WAL_SPOOL_DIR"] ?: "/var/lib/dp-pages/wal-spool")
            Files.createDirectories(spool)
            val start = UUID.randomUUID()
            val socket = Path.of(env.getValue("DP_PAGES_PERMIT_SOCKET"))
            val sources = admit(endpoints(profile, mounts), socket, start, budget)
            ArchiveAccess.open(profile, mounts).use { archive ->
                val receivers = sources.map { WalReceiver(it, WalSlot.name(profile.installation), start, spool, socket) }
                receivers.forEach { it.prepare(archive, OperationDeadline(budget)) }
                if (env["DP_PAGES_WAL_ONESHOT"] != "true") supervise(receivers, archive, budget)
            }
            val granted = sources.map { it.systemIdentifier }.sorted()
            out(WitnessCoordinates.encode(mapOf("start_uuid" to start.toString(), "sources" to granted)).decodeToString())
            0
        } catch (refusal: StoreRefusal) {
            err(refusal.envelope())
            1
        } catch (_: Exception) {
            err("""{"code":"page.unavailable"}""")
            1
        }

    private fun endpoints(
        profile: StoreProfile,
        mounts: MountedCredentials,
    ): List<Pair<WitnessLocation.Postgres, DatabaseLogin>> {
        val metadata = profile.metadata.replication ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val content = profile.targets.values.mapNotNull { target -> target.replication?.let { target.database to it } }
        return (listOf(profile.metadata.database to metadata) + content).map { (database, reference) ->
            database to mounts.login(CredentialPurpose.REPLICATION, reference, ::DatabaseLogin)
        }
    }

    /** Every network name is granted before the first connection. Names of one physical source share its one receiver. */
    private fun admit(
        endpoints: List<Pair<WitnessLocation.Postgres, DatabaseLogin>>,
        socket: Path,
        start: UUID,
        budget: Duration,
    ): List<PhysicalSource> {
        val deadline = OperationDeadline(budget)
        val granted = linkedMapOf<String, PhysicalSource>()
        endpoints.forEach { (endpoint, login) ->
            val request = mapOf("target" to SourceAlias.of(endpoint.host, endpoint.port), "start_uuid" to start.toString())
            val reply = PermitSocketServer.requestGrant(socket, request, deadline.remaining())
            if (reply["status"] != "ok") throw StoreRefusal(StoreFailure.UNAVAILABLE)
            val grant = PermitGrant.fromMap(requireNotNull(reply["grant"] as? Map<*, *>))
            val mine = grant.operationId == start && grant.kind == PermitKind.RECEIVER
            if (!mine) throw StoreRefusal(StoreFailure.UNAVAILABLE)
            granted.putIfAbsent(grant.systemIdentifier, PhysicalSource(grant.systemIdentifier, endpoint, login))
        }
        return granted.values.toList()
    }

    private fun supervise(
        receivers: List<WalReceiver>,
        archive: ArchiveStore,
        budget: Duration,
    ) {
        val stop = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val hook =
            Thread {
                stop.countDown()
                stopped.await(SHUTDOWN_GRACE_MS, TimeUnit.MILLISECONDS)
            }
        val runtime = Runtime.getRuntime()
        runtime.addShutdownHook(hook)
        try {
            receivers.forEach { it.start() }
            poll(receivers, archive, budget, stop)
        } catch (failure: StoreRefusal) {
            if (stop.count != 0L) throw failure
        } finally {
            receivers.forEach { runCatching { it.close() } }
            stopped.countDown()
            runCatching { runtime.removeShutdownHook(hook) }
        }
    }

    private fun poll(
        receivers: List<WalReceiver>,
        archive: ArchiveStore,
        budget: Duration,
        stop: CountDownLatch,
    ) {
        while (stop.count != 0L) {
            for (receiver in receivers) {
                if (stop.count == 0L) return
                receiver.cycle(archive, OperationDeadline(budget))
            }
            stop.await(POLL_MS, TimeUnit.MILLISECONDS)
        }
    }

    private const val SHUTDOWN_GRACE_MS = 25_000L
    private const val POLL_MS = 1_000L
}
