package co.datapipelines.pages.store

import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

enum class RecoveryArchive { DIRECTORY, OBJECT }

/**
 * One enrolled installation whose operator can really capture and recover: the installed commands, a running WAL
 * custodian, native PostgreSQL clients, an archive, and clusters restored from that archive in place of the lost ones.
 */
internal class RecoveryRig(
    backend: MatrixWitnessBackend,
    kind: RecoveryArchive,
    root: Path,
    shared: Boolean = false,
) : AutoCloseable {
    val rig = PagesStoreRig(backend, root, if (shared) MatrixMetadataDb.container else MatrixContentDb.container)
    val workspace = WitnessedWorkspace(rig)
    val archive: ArchiveStore
    val custodian: CustodianProcess
    private val tools = ContainerTools(rig.fx.root)
    private val bucket = "recovery-${rig.fx.installation}"
    private val jvmOptions: String
    private val restored = mutableListOf<RestoredCluster>()

    init {
        rig.fx.environment += mapOf("PATH" to tools.path, "DP_MATRIX_ENGINE_SOCKET" to ContainerTools.ENGINE)
        if (kind == RecoveryArchive.DIRECTORY) {
            archive = DirectoryArchiveStore(rig.archive)
            jvmOptions = ""
        } else {
            ObjectArchive.bucket(bucket)
            archive = ObjectArchive.archive(bucket, PREFIX)
            jvmOptions = ObjectArchive.trustOptions(rig.fx.root)
            val login = mapOf("access_key" to ObjectArchive.ACCESS_KEY, "secret_key" to ObjectArchive.SECRET_KEY)
            rig.fx.writeSecret(CredentialPurpose.ARCHIVE, "store", login)
            rig.selectSettlement(
                null,
                mapOf(
                    "archive_target" to
                        mapOf(
                            "kind" to "object",
                            "endpoint" to ObjectArchive.endpoint.toString(),
                            "bucket" to bucket,
                            "prefix" to PREFIX,
                            "credential_ref" to "store",
                        ),
                ),
            )
        }
        custodian = CustodianProcess(rig, tools, jvmOptions)
    }

    private val profile by lazy { StoreProfile.decode(Files.readAllBytes(rig.fx.profilePath)) }

    /** The custodian holds its slots before the first base, so no WAL after a base can be lost. */
    fun enroll() {
        rig.enroll()
        custodian.start()
        custodian.awaitActive()
    }

    /** The receiver of the metadata primary, as one more start of the custodian would build it. */
    fun receiver(
        socket: Path = Path.of(rig.fx.environment.getValue("DP_PAGES_PERMIT_SOCKET")),
        barrier: () -> Unit = {},
    ): WalReceiver {
        val metadata = profile.metadata
        val reference = checkNotNull(metadata.replication)
        val login = MountedCredentials(rig.fx.secretsDir).login(CredentialPurpose.REPLICATION, reference, ::DatabaseLogin)
        return WalReceiver(
            PhysicalSource(rig.metadataSource, metadata.database, login),
            custodian.slot,
            UUID.randomUUID(),
            custodian.spool,
            socket,
            barrier,
        )
    }

    fun bind() {
        val migrated = rig.migrateVirgin()
        check(migrated.exitCode == 0) { migrated.stderr }
        rig.repin()
        workspace.attach()
    }

    fun manifest(name: String): Path =
        rig.fx.root
            .resolve("manifests")
            .resolve("$name.jws")

    fun payload(name: String): BackupManifestPayload = ManifestTrust(profile).open(manifest(name), rig.workspace).payload

    fun raceCapture(
        name: String,
        previous: String?,
        edit: () -> Unit,
    ) {
        val mounts = MountedCredentials(rig.fx.secretsDir)
        val authority = EnrollmentAuthority.verified(mounts.operator(profile.operator), profile)
        val backend = DeploymentWitness.connect(profile, authority.pins, mounts)
        val verifier = tools.path.substringBefore(':') + "/pg_verifybackup"
        val command = BackupCommand(profile, mounts, backend, rig.fx.environment, edit, verifier)
        val args = listOf("backup", "--workspace", rig.workspace.toString(), "--manifest", manifest(name).toString())
        val chain = previous?.let { listOf("--previous", manifest(it).toString()) }.orEmpty()
        val record = rig.record
        val refusal =
            org.junit.jupiter.api.assertThrows<StoreRefusal> {
                SuccessorDispatch(mounts) { action, logins ->
                    command.execute(action as StoreAction.Backup, record, logins)
                }.dispatch((args + chain).toTypedArray(), profile, record.bindings.keys.toSet())
            }
        check(refusal.envelope() == """{"code":"page.recovery_hold"}""") { refusal.envelope() }
        check(Files.notExists(manifest(name)))
        val deadline = OperationDeadline(java.time.Duration.ofSeconds(10))
        val digest = previous?.let { ManifestTrust(profile).open(manifest(it), rig.workspace).jwsSha256 }
        check(archive.published(rig.workspace, manifest(name).toString(), digest, deadline) == null)
    }

    fun backup(
        name: String,
        previous: String? = null,
    ): CliResult {
        val chain = previous?.let { listOf("--previous", manifest(it).toString()) }.orEmpty()
        return run(listOf("backup", "--workspace", "${rig.workspace}", "--manifest", manifest(name).toString()) + chain)
    }

    fun hold(): CliResult = run(listOf("hold", "--workspace", "${rig.workspace}"))

    fun evidence(
        name: String,
        bindings: List<UUID> = emptyList(),
    ): CliResult =
        run(
            listOf("recovery-evidence", "--workspace", "${rig.workspace}", "--manifest", manifest(name).toString()) +
                bindings.flatMap { listOf("--binding", "$it") },
        )

    /** Both primaries are lost. Clusters restored from the named manifests answer at their addresses instead. */
    fun restore(vararg names: String) {
        custodian.stop()
        val chain = names.map(::payload)
        val sources =
            chain
                .flatMap { it.participants }
                .map { it.systemIdentifier }
                .toSet()
        val primaries = listOf(rig.metadataSource to rig.metadataEndpoint, rig.contentSource to rig.contentEndpoint)
        primaries.distinctBy { it.first }.forEach { (source, endpoint) ->
            if (source in sources) {
                val cluster = RestoredCluster(chain, archive, source, rig.fx.root).also { restored += it }
                endpoint.switchTo(cluster.host, cluster.port)
            }
        }
    }

    /** Takes one object out of the archive as only its administrator could, with every version of it. */
    fun forget(key: String) {
        if (archive is DirectoryArchiveStore) return Files.delete(rig.archive.resolve("objects").resolve(key))
        ObjectArchive.client().use { s3 ->
            val held = s3.listObjectVersions { it.bucket(bucket).prefix("$PREFIX/objects/$key") }.versions()
            check(held.isNotEmpty()) { "Nothing archived at $key" }
            held.forEach { version -> s3.deleteObject { it.bucket(bucket).key(version.key()).versionId(version.versionId()) } }
        }
    }

    fun metadata(): Connection = connect(rig.metadataEndpoint, MatrixMetadataDb.container.databaseName, "dp", "dp")

    fun content(): Connection =
        if (rig.shared) {
            metadata()
        } else {
            connect(
                rig.contentEndpoint,
                MatrixContentDb.DATABASE,
                MatrixContentDb.ADMIN,
                MatrixContentDb.PASSWORD,
            )
        }

    /** Every row of both participants that belongs to this workspace, as text, read without any production code. */
    fun rows(bound: Boolean = true): Map<String, List<String>> {
        val metadata = metadata().use { db -> METADATA.associateWith { dump(db, "public.$it WHERE workspace_id = '${rig.workspace}'") } }
        if (!bound) return metadata
        return metadata + content().use { db -> CONTENT.associateWith { dump(db, "\"${rig.schema}\".$it") } }
    }

    fun reports(): Int =
        if (rig.fx.backend == MatrixWitnessBackend.DIRECTORY) {
            val reports =
                rig.fx.historyDir
                    .resolve("custody-v1")
                    .resolve("reports")
            if (Files.isDirectory(reports)) Files.list(reports).use { it.count().toInt() } else 0
        } else {
            MatrixWitnessDb.admin().use { it.single("SELECT count(*) FROM \"${rig.fx.pgSchema}_custody_v1\".recovery_reports").toInt() }
        }

    private fun run(argv: List<String>) = rig.fx.runCli(argv, javaOptsExtra = jvmOptions, limitSeconds = LIMIT_SECONDS)

    private fun connect(
        endpoint: SwitchableEndpoint,
        database: String,
        login: String,
        password: String,
    ) = DriverManager.getConnection("jdbc:postgresql://${SwitchableEndpoint.HOST}:${endpoint.port}/$database", login, password)

    private fun dump(
        db: Connection,
        source: String,
    ): List<String> =
        db.createStatement().use { query ->
            query.execute("SET TimeZone TO 'UTC'")
            query.executeQuery("SELECT to_jsonb(t)::text COLLATE \"C\" FROM (SELECT * FROM $source) t ORDER BY 1").use { rows ->
                buildList { while (rows.next()) add(rows.getString(1)) }
            }
        }

    override fun close() {
        custodian.close()
        restored.forEach { it.close() }
        tools.close()
        rig.close()
    }

    companion object {
        private const val PREFIX = "pages"
        private const val LIMIT_SECONDS = 90L
        private val METADATA =
            listOf("site_continuity", "site_operations", "sites", "site_routes", "page_versions", "shape_versions", "site_content_stores")
        private val CONTENT =
            listOf("content_store_state", "content_records", "content_record_revisions", "published_content_records", "content_operations")
    }
}
