package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import org.postgresql.ds.PGSimpleDataSource
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import kotlin.system.exitProcess

/**
 * Dedicated continuous WAL receiver entrypoint (`pages-wal-custodian`, A3 & Section H `d6`).
 * Validates `DP_PAGES_STORE_UPLOAD_CYCLE_SECONDS`, acquires a fresh per-start grant over the read-only mounted
 * permit helper Unix socket before connecting, ensures durable replication slots per deduplicated `system_identifier`,
 * supervises `pg_receivewal` tagged with the start UUID, and uploads completed WAL segments within each cycle budget.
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
            val cycleBudget = TimeoutEnv.parseUploadCycle(env)
            val profilePath = Path.of(env.getValue("DP_PAGES_STORE_PROFILE"))
            require(profilePath.isAbsolute && profilePath.toRealPath() == profilePath)
            val profile = StoreProfile.decode(Files.readAllBytes(profilePath))
            val mounts = MountedCredentials(Path.of(env["DP_PAGES_SECRETS_ROOT"] ?: "/run/secrets/dp-pages"))
            val spoolDir = Path.of(env["DP_PAGES_WAL_SPOOL_DIR"] ?: "/var/lib/dp-pages/wal-spool")
            Files.createDirectories(spoolDir)

            val socketPath = Path.of(env.getValue("DP_PAGES_PERMIT_SOCKET"))
            val startUuid = UUID.randomUUID()
            val sources = discoverPhysicalSources(profile, mounts)
            require(sources.isNotEmpty())

            // Acquire fresh per-start receiver grant on permit helper socket BEFORE any replication connection.
            val grants =
                sources.associate { src ->
                    val reply =
                        PermitSocketServer.requestGrant(
                            socketPath,
                            mapOf("system_identifier" to src.systemIdentifier, "start_uuid" to startUuid.toString()),
                            cycleBudget,
                        )
                    if (reply["status"] != "ok") throw StoreRefusal(StoreFailure.UNAVAILABLE)
                    val grant = PermitGrant.fromMap(requireNotNull(reply["grant"] as? Map<*, *>))
                    if (grant.operationId != startUuid ||
                        grant.systemIdentifier != src.systemIdentifier ||
                        grant.kind != PermitKind.RECEIVER
                    ) {
                        throw StoreRefusal(StoreFailure.UNAVAILABLE)
                    }
                    src.systemIdentifier to grant
                }

            val oneShot = env["DP_PAGES_WAL_ONESHOT"] == "true"
            BackupCommand.openArchiveStore(profile, mounts).use { archive ->
                sources.forEach { src ->
                    val suffix =
                        profile.installation
                            .toString()
                            .replace("-", "")
                            .take(SLOT_SUFFIX_LENGTH)
                    ensureReplicationSlot(src, "dp_pages_$suffix")
                }
                if (oneShot) {
                    uploadCompletedWal(spoolDir, archive, cycleBudget)
                } else {
                    runSupervisionLoop(sources, spoolDir, archive, startUuid, cycleBudget)
                }
            }
            out(WitnessCoordinates.encode(mapOf("start_uuid" to startUuid.toString(), "sources" to grants.keys.sorted())).decodeToString())
            0
        } catch (refusal: StoreRefusal) {
            err(refusal.envelope())
            1
        } catch (_: Exception) {
            err("""{"code":"page.unavailable"}""")
            1
        }

    internal data class PhysicalSource(
        val systemIdentifier: String,
        val endpoint: WitnessLocation.Postgres,
        val login: DatabaseLogin,
    )

    private fun discoverPhysicalSources(
        profile: StoreProfile,
        mounts: MountedCredentials,
    ): List<PhysicalSource> {
        val bySysId = linkedMapOf<String, PhysicalSource>()
        val metaReplRef = profile.metadata.replication ?: throw StoreRefusal(StoreFailure.UNAVAILABLE)
        val metaLogin = mounts.login(CredentialPurpose.REPLICATION, metaReplRef, ::DatabaseLogin)
        val metaSysId = readSystemIdentifier(profile.metadata.database, metaLogin)
        bySysId[metaSysId] = PhysicalSource(metaSysId, profile.metadata.database, metaLogin)

        profile.targets.values.forEach { target ->
            val replRef = target.replication ?: return@forEach
            val login = mounts.login(CredentialPurpose.REPLICATION, replRef, ::DatabaseLogin)
            val sysId = readSystemIdentifier(target.database, login)
            bySysId.putIfAbsent(sysId, PhysicalSource(sysId, target.database, login))
        }
        return bySysId.values.toList()
    }

    private fun readSystemIdentifier(
        endpoint: WitnessLocation.Postgres,
        login: DatabaseLogin,
    ): String = openDataSource(endpoint, login).connection.use(::querySystemIdentifier)

    private fun querySystemIdentifier(db: java.sql.Connection): String =
        db.prepareStatement("SELECT system_identifier::text FROM pg_catalog.pg_control_system()").use { st ->
            st.executeQuery().use { rs ->
                if (!rs.next()) throw StoreRefusal(StoreFailure.UNAVAILABLE)
                rs.getString(1)
            }
        }

    private fun ensureReplicationSlot(
        source: PhysicalSource,
        slotName: String,
    ) {
        openDataSource(source.endpoint, source.login).connection.use { db ->
            val exists =
                db.prepareStatement("SELECT 1 FROM pg_catalog.pg_replication_slots WHERE slot_name = ?").use { st ->
                    st.setString(1, slotName)
                    st.executeQuery().use { it.next() }
                }
            if (!exists) {
                db.prepareStatement("SELECT pg_catalog.pg_create_physical_replication_slot(?, true)").use { st ->
                    st.setString(1, slotName)
                    st.executeQuery().close()
                }
            }
        }
    }

    private fun openDataSource(
        endpoint: WitnessLocation.Postgres,
        login: DatabaseLogin,
    ): PGSimpleDataSource =
        PGSimpleDataSource().apply {
            serverNames = arrayOf(endpoint.host)
            portNumbers = intArrayOf(endpoint.port)
            databaseName = endpoint.database
            user = login.username
            password = login.password
            connectTimeout = DB_TIMEOUT_SECONDS
            socketTimeout = DB_TIMEOUT_SECONDS
        }

    private fun runSupervisionLoop(
        sources: List<PhysicalSource>,
        spoolDir: Path,
        archive: ArchiveStore,
        startUuid: UUID,
        cycleBudget: Duration,
    ) {
        val processes =
            sources.map { src ->
                val dir = spoolDir.resolve(src.systemIdentifier)
                Files.createDirectories(dir)
                val connInfo =
                    "host=${src.endpoint.host} port=${src.endpoint.port} dbname=${src.endpoint.database} " +
                        "user=${src.login.username} application_name=dp-pages-wal-$startUuid"
                val pb =
                    ProcessBuilder(
                        "pg_receivewal",
                        "-D",
                        dir.toString(),
                        "-d",
                        connInfo,
                        "--no-password",
                    )
                pb.environment()["PGPASSWORD"] = src.login.password
                pb.redirectErrorStream(true)
                pb.start()
            }
        try {
            while (!Thread.currentThread().isInterrupted) {
                if (processes.any { !it.isAlive }) throw StoreRefusal(StoreFailure.UNAVAILABLE)
                uploadCompletedWal(spoolDir, archive, cycleBudget)
                Thread.sleep(SUPERVISION_POLL_MS)
            }
        } finally {
            processes.forEach { runCatching { it.destroyForcibly() } }
        }
    }

    private const val SLOT_SUFFIX_LENGTH = 12
    private const val DB_TIMEOUT_SECONDS = 5
    private const val SUPERVISION_POLL_MS = 1_000L

    private fun uploadCompletedWal(
        spoolDir: Path,
        archive: ArchiveStore,
        cycleBudget: Duration,
    ) {
        val deadline = OperationDeadline(cycleBudget)
        Files.walk(spoolDir).use { stream ->
            stream
                .filter { Files.isRegularFile(it, NOFOLLOW_LINKS) && !it.fileName.toString().endsWith(".partial") }
                .forEach { file ->
                    val rel = spoolDir.relativize(file).toString().replace('\\', '/')
                    val bytes = Files.readAllBytes(file)
                    archive.putImmutableObject("wal/$rel", ByteArrayInputStream(bytes), bytes.size.toLong(), deadline)
                }
        }
    }
}
