package co.datapipelines.pages.store

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** The installed WAL custodian as its own process, with the permit helper that a deployment runs beside it. */
internal class CustodianProcess(
    private val rig: PagesStoreRig,
    private val tools: ContainerTools,
    private val jvmOptions: String = "",
) : AutoCloseable {
    val spool: Path = Files.createDirectories(rig.fx.root.resolve("wal-spool"))
    val slot: String = WalSlot.name(rig.fx.installation)
    private val sockets = Files.createTempDirectory(Path.of("/tmp"), "dpw-", PRIVATE)
    val socket = sockets.resolve("permit.sock")
    private val output = rig.fx.root.resolve("custodian.log")
    private val permits = PermitSocketServer(socket, System.getProperty("user.name"), handleGrant = ::grant)
    private var process: Process? = null
    private var starts = 0

    @Volatile
    var afterObserverCommit: (Map<String, Any?>) -> Unit = {}

    init {
        thread(isDaemon = true, name = "custodian-permits") {
            var serving = true
            while (serving) serving = runCatching { permits.serveOne() }.isSuccess
        }
    }

    val alive: Boolean get() = process?.isAlive == true
    val log: String get() = Files.readString(output)

    fun start() {
        starts++
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classes = MatrixMetadataDb.repoRoot.toPath().resolve("modules/pages-store/build/install/dp-pages-store/lib")
        val options = jvmOptions.split(' ').filter { it.isNotBlank() } + ChildCoverage.options
        val command =
            listOf(java, "-Djava.io.tmpdir=${rig.fx.jvmTmp}", "-Duser.timezone=UTC") + options +
                listOf("-cp", "$classes/*", "co.datapipelines.pages.store.WalCustodianMain")
        val builder = ProcessBuilder(command).redirectErrorStream(true).redirectOutput(output.toFile())
        builder.environment().clear()
        builder.environment() +=
            mapOf(
                "PATH" to tools.path,
                "HOME" to rig.fx.operatorHome.toString(),
                "DP_PAGES_STORE_PROFILE" to rig.fx.profilePath.toString(),
                "DP_PAGES_SECRETS_ROOT" to rig.fx.secretsDir.toString(),
                "DP_PAGES_WAL_SPOOL_DIR" to spool.toString(),
                "DP_PAGES_PERMIT_SOCKET" to socket.toString(),
                TimeoutEnv.UPLOAD_CYCLE_ENV to "30",
            )
        process = builder.start()
    }

    /** A slot that a receiver is attached to, or null when this primary has none. */
    fun slot(db: Connection): Slot? =
        db.prepareStatement("SELECT active, restart_lsn::text FROM pg_replication_slots WHERE slot_name = ?").use { query ->
            query.setString(1, slot)
            query.executeQuery().use { if (it.next()) Slot(it.getBoolean(1), Lsn.parse(it.getString(2))) else null }
        }

    fun awaitActive() = connections().forEach { connect -> await("an active slot") { connect().use { slot(it)?.active == true } } }

    fun await(
        what: String,
        condition: () -> Boolean,
    ) {
        val until = System.nanoTime() + LIMIT.let(TimeUnit.SECONDS::toNanos)
        while (!condition()) {
            check(System.nanoTime() < until) { "No $what within $LIMIT s: $log" }
            Thread.sleep(POLL_MS)
        }
    }

    // A bounded lost-reply window lets an uncoordinated JVM finish all its native shutdown hooks.
    fun awaitExitDuringReply() = process?.waitFor(REPLY_HOLD_SECONDS, TimeUnit.SECONDS)

    fun stop() {
        process?.destroy()
        check(process?.waitFor(LIMIT, TimeUnit.SECONDS) != false) { "The custodian outlived its stop signal" }
    }

    override fun close() {
        runCatching { stop() }
        process?.destroyForcibly()
        permits.close()
        connections().forEach { connect ->
            runCatching {
                connect().use { db ->
                    await("released slot") { slot(db)?.active != true }
                    db.createStatement().use {
                        it.execute("SELECT pg_drop_replication_slot(slot_name) FROM pg_replication_slots WHERE slot_name = '$slot'")
                    }
                }
            }
        }
        sockets.toFile().deleteRecursively()
    }

    private fun connections(): List<() -> Connection> =
        if (rig.shared) listOf(rig::admin) else listOf(rig::admin, MatrixMetadataDb::adminConnection)

    private fun grant(request: Map<String, Any?>): Map<String, Any?> {
        if ("action" in request) {
            val broker = Path.of(rig.fx.environment.getValue("DP_PAGES_PERMIT_SOCKET"))
            val reply = PermitSocketServer.requestGrant(broker, request, java.time.Duration.ofSeconds(GRANT_WAIT_SECONDS))
            if (request["action"] == "acquire-command" && (request["incarnation_id"] as String).startsWith(CommandBroker.OBSERVER)) {
                afterObserverCommit(request)
            }
            return reply
        }
        val grant =
            rig.permits.acquireReceiver(
                systemIdentifier = rig.permits.sourceOf(request["target"] as String),
                startUuid = UUID.fromString(request["start_uuid"] as String),
                hostOrPod = "recovery-rig",
                containerId = "custodian-$starts",
                containerStartedAt = null,
                predecessorTerminated = { true },
                verifySenderDrained = { drained(it, DrainProbe.RECEIVER_TAG) },
                verifyObserverDrained = { drained(it, "dp-pages-cli-") },
            )
        return mapOf("status" to "ok", "grant" to grant.toMap())
    }

    private fun drained(
        grant: PermitGrant,
        prefix: String,
    ): Boolean =
        connections().any { connect ->
            connect().use { db ->
                db.single("SELECT system_identifier::text FROM pg_control_system()") == grant.systemIdentifier &&
                    db.single("SELECT count(*) FROM pg_stat_activity WHERE application_name = '$prefix${grant.operationId}'") == "0"
            }
        }

    class Slot(
        val active: Boolean,
        val restart: Long,
    )

    private companion object {
        const val REPLY_HOLD_SECONDS = 3L
        const val GRANT_WAIT_SECONDS = 10L
        const val LIMIT = 40L
        const val POLL_MS = 200L
        val PRIVATE = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
    }
}
