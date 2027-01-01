package co.datapipelines.integration

import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignEdit
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignPinLookup
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorShapeMappingService
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.EnrolledStartup
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.PagesContentStorePools
import co.datapipelines.application.pages.PagesRecoverySweep
import co.datapipelines.application.pages.PagesWorkspaceLifecycleFence
import co.datapipelines.application.pages.PagesWriterAdapter
import co.datapipelines.application.pages.PagesWriterInventory
import co.datapipelines.application.pages.SelectionCommand
import co.datapipelines.application.pages.SelectionService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.pages.SiteCommands
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.application.pages.SiteHead
import co.datapipelines.auth.AuthCache
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.ContinuityScope
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.PostgresDesignRepository
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RefusingPolicyPort
import co.datapipelines.pages.RefusingProtectedSelectionPort
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pages.witness.WorkspaceAuthority
import co.datapipelines.pages.witness.WorkspacePrefix
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.pipeline.RequestLimits
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import co.datapipelines.web.config.DesignDraftInventory
import io.mockk.mockk
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DelegatingDataSource
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import org.testcontainers.postgresql.PostgreSQLContainer
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource

/** Shared migrated PostgreSQL instance for P5 editorial integration proofs (never drops DB per read). */
internal object EditorialMetaDb {
    const val RUNTIME = "dp_runtime"
    const val MIGRATOR = "dp_migrator"
    const val PASSWORD = "dp"

    val repoRoot: Path by lazy {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        checkNotNull(dir) { "Repository root not found" }.toPath()
    }

    val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("dp_pages_editorial_int")
            .withUsername("dp")
            .withPassword(PASSWORD)
            .also(::migrate)
    }

    val systemIdentifier: String by lazy {
        DriverManager.getConnection(container.jdbcUrl, "dp", PASSWORD).use { db ->
            db.createStatement().use { st ->
                st.executeQuery("SELECT system_identifier::text FROM pg_catalog.pg_control_system()").use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }
    }

    val runtimeDataSource: CountingDataSource by lazy {
        CountingDataSource(DriverManagerDataSource(container.jdbcUrl, RUNTIME, PASSWORD))
    }

    val adminJdbc: JdbcTemplate by lazy {
        JdbcTemplate(DriverManagerDataSource(container.jdbcUrl, "dp", PASSWORD))
    }

    val runtimeJdbc: JdbcTemplate by lazy { JdbcTemplate(runtimeDataSource) }
    val runtimeNamed: NamedParameterJdbcTemplate by lazy { NamedParameterJdbcTemplate(runtimeJdbc) }
    val runtimeTx: TransactionTemplate by lazy { TransactionTemplate(DataSourceTransactionManager(runtimeDataSource)) }

    private fun migrate(pg: PostgreSQLContainer) {
        pg.start()
        DriverManager.getConnection(pg.jdbcUrl, "dp", PASSWORD).use { db ->
            db.createStatement().use { st ->
                st.execute("CREATE ROLE $MIGRATOR LOGIN PASSWORD '$PASSWORD'")
                st.execute("CREATE ROLE $RUNTIME LOGIN PASSWORD '$PASSWORD'")
                st.execute("""GRANT ALL PRIVILEGES ON DATABASE "${pg.databaseName}" TO $MIGRATOR""")
                st.execute("GRANT ALL ON SCHEMA public TO $MIGRATOR")
                st.execute("""GRANT CONNECT ON DATABASE "${pg.databaseName}" TO $RUNTIME""")
                st.execute("GRANT USAGE ON SCHEMA public TO $RUNTIME")
                st.execute(
                    "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public " +
                        "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO $RUNTIME",
                )
                st.execute(
                    "ALTER DEFAULT PRIVILEGES FOR ROLE $MIGRATOR IN SCHEMA public " +
                        "GRANT USAGE, SELECT ON SEQUENCES TO $RUNTIME",
                )
            }
        }
        val migrationDir = repoRoot.resolve("modules/app/src/main/resources/db/migration").toFile()
        val pattern = Regex("""^V(\d+)__.*\.sql$""")
        val scripts =
            migrationDir
                .listFiles { f -> f.isFile && f.name.endsWith(".sql") }
                .orEmpty()
                .map { f -> pattern.matchEntire(f.name)!!.groupValues[1].toInt() to f }
                .sortedBy { it.first }
        DriverManager.getConnection(pg.jdbcUrl, MIGRATOR, PASSWORD).use { db ->
            scripts.forEach { (_, file) ->
                db.createStatement().use { st -> st.execute(file.readText().replace("\${runtimeRole}", RUNTIME)) }
            }
        }
    }
}

/** Tracks checked-out metadata JDBC connections so witness/content hooks assert zero active metadata connections. */
internal class CountingDataSource(
    target: DataSource,
) : DelegatingDataSource(target) {
    private val checkedOut = AtomicInteger(0)

    fun activeConnections(): Int = checkedOut.get()

    fun assertNoMetadataConnectionOrTx() {
        check(!TransactionSynchronizationManager.isActualTransactionActive()) { "Active metadata transaction during remote call" }
        check(checkedOut.get() == 0) { "Checked-out metadata connections (${checkedOut.get()}) during remote call" }
    }

    override fun getConnection(): Connection = wrap(super.getConnection())

    override fun getConnection(
        username: String,
        password: String,
    ): Connection = wrap(super.getConnection(username, password))

    private fun wrap(conn: Connection): Connection {
        checkedOut.incrementAndGet()
        var closed = false
        return Proxy.newProxyInstance(
            javaClass.classLoader,
            arrayOf(Connection::class.java),
        ) { _, method, args ->
            if (method.name == "close") {
                if (!closed) {
                    closed = true
                    checkedOut.decrementAndGet()
                }
                conn.close()
                null
            } else {
                try {
                    if (args == null) method.invoke(conn) else method.invoke(conn, *args)
                } catch (e: java.lang.reflect.InvocationTargetException) {
                    throw e.targetException
                }
            }
        } as Connection
    }
}

internal data class ProvisionedContentStore(
    val tuple: BindingTuple,
    val reader: StoreLogin,
    val writer: StoreLogin,
) {
    val schema: String get() = tuple.target.server.schema
    val bindingId: UUID get() = tuple.bindingId

    fun openReaderConnection(): Connection =
        reader.useSecret { u, p -> DriverManager.getConnection(EditorialMetaDb.container.jdbcUrl, u, p) }

    fun openWriterConnection(): Connection =
        writer.useSecret { u, p -> DriverManager.getConnection(EditorialMetaDb.container.jdbcUrl, u, p) }
}

internal data class CliRunResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
)

/** Isolated two-peer enrolled DP Pages cluster sharing [EditorialMetaDb] with its own witness, store & cleanup. */
@Suppress("LargeClass")
internal class EditorialCluster(
    private val root: Path,
    val authoring: Boolean = true,
    val currencyCode: String? = null,
    val writerPoolLimit: Int = 12,
) : AutoCloseable {
    val buildBytes: ByteArray =
        requireNotNull(Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)).use { it.readBytes() }
    val fleet: PagesCapabilities = PagesCapabilities.decode(buildBytes)
    val presentation = PagesPresentations.productionDefault(currencyCode)
    val installation: UUID = UUID.randomUUID()
    val witnessId: UUID = UUID.randomUUID()
    val identity = WitnessIdentity(installation, witnessId)
    val workspaceId: UUID = UUID.randomUUID()
    val scope = ContinuityScope(installation, workspaceId)
    val workspaceName: String = "ws-${workspaceId.toString().take(8)}"

    val witnessDir: Path =
        Files.createDirectories(root.resolve("witness")).toRealPath().also {
            Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------"))
        }
    val operatorRegistry: Path = Files.createDirectories(root.resolve("custody")).resolve("registry.json")
    val secretsDir: Path = Files.createDirectories(root.resolve("secrets")).toRealPath()
    val runtimeSecretsDir: Path = Files.createDirectories(root.resolve("runtime-secrets")).toRealPath()
    val peerARegistry: Path = Files.createDirectories(root.resolve("peer-a")).resolve("registry.json")
    val peerBRegistry: Path = Files.createDirectories(root.resolve("peer-b")).resolve("registry.json")
    val profilePath: Path = root.resolve("operator-profile.json")
    val lockFile: Path =
        Files
            .createDirectories(root.resolve("lock"))
            .toRealPath()
            .also { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString("rwx------")) }
            .resolve("enrollment.lock")

    val witness: DirectoryWitness
    val authority: WorkspaceAuthority
    val custodian: RegistryCustodian
    var published: RegistryPin
    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private val provisionedStores = mutableListOf<ProvisionedContentStore>()
    private val openPools = mutableListOf<PagesContentStorePools>()

    init {
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Editorial Test')",
            workspaceId,
            workspaceName,
        )
        Files.createFile(witnessDir.resolve("writer.lock"))
        witness = DirectoryWitness(witnessDir, identity)
        custodian = RegistryCustodian(operatorRegistry)
        val location = WitnessLocation.Directory(witnessDir)
        val virgin = custodian.first(EnrollmentRecord(1, installation, EnrollmentPhase.ENROLLING, false, location, emptyMap(), emptyList()))
        published =
            custodian.update(virgin) { cur ->
                EnrollmentRecord(2, cur.installation, EnrollmentPhase.ACTIVE, false, location, emptyMap(), emptyList())
            }
        witness.provision(1L, enrollmentSeed(virgin, published))
        authority = WorkspaceAuthority(witness)
        mountPeers(published)
        writeOperatorCliFixture(published)
    }

    private fun enrollmentSeed(
        before: RegistryPin,
        after: RegistryPin,
    ): ByteArray {
        val shared =
            mapOf(
                "format" to 1L,
                "installation_id" to installation.toString(),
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
        return WitnessCoordinates.encode(
            shared +
                mapOf(
                    "witness_id" to witnessId.toString(),
                    "predecessor_sequence" to null,
                    "predecessor_fence" to null,
                    "epoch" to 1L,
                    "admission_generation" to 1L,
                    "before_generation" to before.generation,
                    "before_digest" to before.digest,
                    "after_generation" to after.generation,
                    "after_digest" to after.digest,
                    "seed" to shared + requirements,
                ),
        )
    }

    fun provisionAndRegisterStore(tag: String = "s"): ProvisionedContentStore {
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val bindingId = UUID.randomUUID()
        createdSchemas += schema
        createdRoles += listOf(reader, writer, migrator)

        val admin = EditorialMetaDb.adminJdbc
        val dbName = EditorialMetaDb.container.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD 'p'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")

        val installSqlPath = EditorialMetaDb.repoRoot.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val rawSql = Files.readString(installSqlPath)
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray()))
        val sql =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(EditorialMetaDb.container.jdbcUrl, migrator, "p").use { c ->
            c.createStatement().use { it.execute(sql) }
        }
        val server =
            WitnessLocation.Postgres(EditorialMetaDb.container.host, EditorialMetaDb.container.firstMappedPort, dbName, schema)
        val store =
            ProvisionedContentStore(
                BindingTuple(installation, workspaceId, bindingId, PhysicalTarget(server, EditorialMetaDb.systemIdentifier)),
                StoreLogin(reader, "p".toCharArray()),
                StoreLogin(writer, "p".toCharArray()),
            )
        provisionedStores += store
        published =
            custodian.update(published) { cur ->
                EnrollmentRecord(
                    cur.generation + 1,
                    cur.installation,
                    cur.phase,
                    cur.mixedRouting,
                    cur.witness,
                    cur.bindings + (store.tuple to co.datapipelines.pages.witness.SettlementPackage.ORDINARY),
                    cur.history,
                )
            }
        mountPeers(published)
        writeOperatorCliFixture(published)
        writeRuntimeSecret("r_${bindingId.toString().take(8)}", store.reader)
        writeRuntimeSecret("w_${bindingId.toString().take(8)}", store.writer)
        return store
    }

    /** Provisions a real content-store schema owned by a distinct second workspace for cross-workspace SQL isolation proofs. */
    fun provisionForeignWorkspaceStore(tag: String = "ws2"): ProvisionedContentStore {
        val foreignWs = UUID.randomUUID()
        val suffix = "${tag}_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val bindingId = UUID.randomUUID()
        createdSchemas += schema
        createdRoles += listOf(reader, writer, migrator)
        val admin = EditorialMetaDb.adminJdbc
        val dbName = EditorialMetaDb.container.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD 'p'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")
        val installSqlPath = EditorialMetaDb.repoRoot.resolve("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val rawSql = Files.readString(installSqlPath)
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray()))
        val sql =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", foreignWs.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(EditorialMetaDb.container.jdbcUrl, migrator, "p").use { c ->
            c.createStatement().use { it.execute(sql) }
        }
        val server = WitnessLocation.Postgres(EditorialMetaDb.container.host, EditorialMetaDb.container.firstMappedPort, dbName, schema)
        return ProvisionedContentStore(
            BindingTuple(installation, foreignWs, bindingId, PhysicalTarget(server, EditorialMetaDb.systemIdentifier)),
            StoreLogin(reader, "p".toCharArray()),
            StoreLogin(writer, "p".toCharArray()),
        )
    }

    @Suppress("LongParameterList")
    fun startPeer(
        name: String,
        authoringEnabled: Boolean = authoring,
        installEditorialWriter: Boolean = true,
        editorialProtocolVersion: Int = RecordService.WRITER_PROTOCOL_VERSION,
        verifyWriterInventoryOnStartup: Boolean = true,
        policyPort: PolicyPort = RefusingPolicyPort(),
        poolLimit: Int = writerPoolLimit,
        defaultDeadlineMs: Long = 1500L,
        recordService: RecordService = RecordService(),
        maxRequestBytes: Long = RequestLimits.DEFAULT_MAX_REQUEST_BYTES,
        authClock: () -> Long = System::nanoTime,
    ): PeerNode {
        val regFile = if (name == "a") peerARegistry else peerBRegistry
        val pools = PagesContentStorePools(connectionLimit = poolLimit, defaultDeadlineMs = defaultDeadlineMs)
        openPools += pools
        val creds = LocalStoreCredentials(runtimeSecretsDir)
        val startup = EnrolledStartup(installation, WitnessTarget(WitnessLocation.Directory(witnessDir), null), regFile)
        var storesRef: SiteContentStoreService? = null
        val lazyProbe =
            co.datapipelines.pages.ContentMarkerProbe { s, bindingId ->
                val svc = storesRef
                if (svc != null) svc.asLazyMarkerProbe().readMarker(s, bindingId) else pools.asMarkerProbe().readMarker(s, bindingId)
            }
        val continuity = startup.continuity(fleet, EditorialMetaDb.runtimeJdbc, lazyProbe)
        val contentStores =
            SiteContentStoreService(
                continuity,
                authority,
                EditorialMetaDb.runtimeTx,
                EditorialMetaDb.runtimeJdbc,
                creds,
                pools,
                startup::verifiedRegistry,
            )
        storesRef = contentStores
        val compat = DesignCompatibility(fleet, continuity, authority, contentStores = contentStores)
        startup.verifyWithStores(
            fleet,
            EditorialMetaDb.runtimeJdbc,
            lazyProbe,
            { contentStores.verifyStartupBindings(fleet) },
        ) {}
        return assemblePeerNode(
            name,
            startup,
            pools,
            continuity,
            compat,
            contentStores,
            authoringEnabled,
            installEditorialWriter,
            editorialProtocolVersion,
            verifyWriterInventoryOnStartup,
            policyPort,
            defaultDeadlineMs,
            recordService,
            maxRequestBytes,
            authClock,
        )
    }

    @Suppress("LongParameterList", "LongMethod")
    private fun assemblePeerNode(
        name: String,
        startup: EnrolledStartup,
        pools: PagesContentStorePools,
        continuity: WorkspaceContinuity,
        compat: DesignCompatibility,
        contentStores: SiteContentStoreService,
        authoringEnabled: Boolean,
        installEditorialWriter: Boolean,
        editorialProtocolVersion: Int,
        verifyWriterInventoryOnStartup: Boolean,
        policyPort: PolicyPort,
        defaultDeadlineMs: Long,
        recordService: RecordService,
        maxRequestBytes: Long,
        authClock: () -> Long,
    ): PeerNode {
        val designWriter =
            DesignWriter(
                MetadataWriterGuard.NONE,
                EditorialMetaDb.runtimeTx,
                EditorialMetaDb.runtimeJdbc,
                DesignFleetFence(EditorialMetaDb.runtimeJdbc, 4),
                compat,
            )
        val comp = DesignCompilation(Pages.compiler(), mockk<PipelineRepository>(), ClosedDesignReader(), DesignLimits(), presentation)
        val designCommands =
            DesignCommands(designWriter, comp, compat, authoringEnabled, RefusingProtectedSelectionPort(), contentStores)
        val selection = SelectionService(designCommands, PageReleaseService(designCommands), ShapeReleaseService(designCommands))
        val authCache = AuthCache(AuthProperties(), authClock)
        val auth =
            EditorialSessionAuthority(
                UserRepository(EditorialMetaDb.runtimeNamed),
                WorkspaceRepository(EditorialMetaDb.runtimeNamed),
                MfaRepository(EditorialMetaDb.runtimeNamed),
                authCache,
            )
        val mapping =
            EditorShapeMappingService(
                continuity,
                authority,
                EditorialMetaDb.runtimeTx,
                EditorialMetaDb.runtimeJdbc,
                contentStores,
                presentation,
                auth,
                defaultDeadlineMs,
            )
        val editorialOrNull =
            if (installEditorialWriter) {
                EditorialRecordService(
                    continuity,
                    authority,
                    EditorialMetaDb.runtimeTx,
                    EditorialMetaDb.runtimeJdbc,
                    contentStores,
                    auth,
                    presentation,
                    recordService,
                    maxRequestBytes = maxRequestBytes,
                    defaultDeadlineMs = defaultDeadlineMs,
                    protocolVersion = editorialProtocolVersion,
                )
            } else {
                null
            }
        val liveAdapters: List<PagesWriterAdapter> =
            listOfNotNull(
                PagesWorkspaceLifecycleFence(designWriter),
                PagesWriterInventory.datasourceGrantAdapter(designWriter),
                DesignPinLookup(EditorialMetaDb.runtimeJdbc, authoringEnabled) { ReadLens.NOTHING },
                selection,
                contentStores,
                mapping,
                editorialOrNull,
            )
        val writerInventory = PagesWriterInventory.fromAdapters(liveAdapters, fleet)
        if (verifyWriterInventoryOnStartup) writerInventory.verifyAllRequired(fleet)
        val siteCommands = SiteCommands(designWriter, writerInventory, policyPort)
        return PeerNode(
            name,
            startup,
            pools,
            continuity,
            compat,
            contentStores,
            designWriter,
            designCommands,
            selection,
            siteCommands,
            mapping,
            editorialOrNull,
            recordService,
            authCache,
        )
    }

    fun attachSite(
        peer: PeerNode,
        store: ProvisionedContentStore,
        site: SiteHead,
    ): Long {
        val tag = store.bindingId.toString().take(8)
        return peer.contentStores.attach(
            ContentStoreAttachRequest(
                workspaceId,
                site.id,
                site.revision,
                store.bindingId,
                store.tuple.target.server.host,
                store.tuple.target.server.port,
                store.tuple.target.server.database,
                store.schema,
                "r_$tag",
                "w_$tag",
            ),
            fleet,
        )
    }

    val mappingAdmin by lazy { seedUser(WorkspaceRole.WORKSPACE_ADMIN) }

    fun seedUser(
        role: WorkspaceRole?,
        superAdmin: Boolean = false,
    ): AuthenticatedPrincipal {
        val id = UUID.randomUUID()
        val email = "ed-${id.toString().take(8)}@example.invalid"
        SharedE2e.insertHumanUser(
            jdbc = EditorialMetaDb.runtimeJdbc,
            id = id,
            email = email,
            displayName = "User",
            provider = "oidc",
            providerSubject = id.toString(),
            isActive = true,
            isAdmin = superAdmin,
        )
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO member_authenticators(member_id, status, epoch, secret_sealed, encryption_key_version, last_accepted_step) " +
                "VALUES (?, 'ACTIVE', 1, 'sealed', 1, 0)",
            id,
        )
        if (role != null) {
            EditorialMetaDb.runtimeJdbc.update(
                "INSERT INTO workspace_members(workspace_id, user_id, role) VALUES (?, ?, ?)",
                workspaceId,
                id,
                role.wire,
            )
        }
        return AuthenticatedPrincipal(
            userId = id,
            email = email,
            displayName = "User",
            authMethod = AuthMethod.OIDC,
            workspaceName = workspaceName,
            workspace = WorkspaceContext(workspaceId, workspaceName, role ?: WorkspaceRole.VIEWER, superAdmin),
            superAdmin = superAdmin,
            mfaEpoch = 1,
            ceremonyId = E2eSession.openSignIn(EditorialMetaDb.adminJdbc, id),
        )
    }

    fun releaseShape(
        peer: PeerNode,
        actorId: UUID,
        name: String,
        body: ByteArray,
        existingId: UUID? = null,
    ): RecordShapePin {
        val shapeId = existingId ?: UUID.randomUUID()
        val addr = DesignAddress(workspaceId, DesignKind.SHAPE, shapeId)
        peer.designCommands.save(DesignEdit(addr, actorId, null), body)
        val version =
            peer.designWriter.locked(addr) { db ->
                val repo = PostgresDesignRepository(db, peer.compat, true)
                val latest =
                    EditorialMetaDb.runtimeJdbc.queryForObject(
                        "SELECT MAX(version) FROM shape_versions WHERE workspace_id = ? AND object_id = ?",
                        Int::class.java,
                        workspaceId,
                        shapeId,
                    )!!
                val found = requireNotNull(repo.find(addr, latest))
                ExpectedDesign(found.version, found.digest, found.head.revision)
            }
        peer.selection.commit(SelectionCommand(addr, DesignTransition.RELEASE, version, actorId))
        return RecordShapePin(shapeId, version.version, name, version.digest)
    }

    fun insertPublicGrant(
        siteId: UUID,
        bindingId: UUID,
        recordType: String,
        pin: RecordShapePin,
        fields: List<String>,
        enabled: Boolean = true,
    ): UUID {
        val grantId = UUID.randomUUID()
        val fieldsJson = fields.joinToString(",") { "\"$it\"" }
        EditorialMetaDb.runtimeJdbc.update(
            "INSERT INTO site_exposure_grants(workspace_id, site_id, grant_id, sources_json, binding_id, " +
                "shape_id, shape_version, fields_json, predicate_json, audience, enabled, revision) " +
                "VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?::jsonb, '\"published_records\"'::jsonb, 'public', ?, 1)",
            workspaceId,
            siteId,
            grantId,
            """{"type":"$recordType"}""",
            bindingId,
            pin.shapeId,
            pin.shapeVersion,
            "[$fieldsJson]",
            enabled,
        )
        return grantId
    }

    /** Executes the real installed `dp-pages-store hold --workspace <uuid>` binary with `DP_PAGES_STORE_PROFILE`. */
    fun runInstalledHold(targetWorkspace: UUID = workspaceId): CliRunResult {
        val distDir = Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")) { "dp.pagesStore.distDir not set" })
        val custodySh = EditorialMetaDb.repoRoot.resolve("deploy/pages/custody.sh")
        val jvmTmp = Files.createDirectories(root.resolve("cli-jvm-tmp"))
        val opHome = Files.createDirectories(root.resolve("cli-home"))
        val inner =
            """'set -euo pipefail; source "$1"; shift; exec "${'$'}PAGES_STORE_HOME/bin/dp-pages-store" "$@"'"""
        val cmd =
            listOf(
                "bash",
                "-c",
                """exec bwrap --die-with-parent --bind / / --dev /dev --proc /proc --tmpfs /run """ +
                    """--dir /run/secrets --ro-bind "$1" /run/secrets/dp-pages bash -c $inner _ "$2" hold --workspace "$3"""",
                "_",
                secretsDir.toString(),
                custodySh.toString(),
                targetWorkspace.toString(),
            )
        val pb = ProcessBuilder(cmd)
        val env = pb.environment()
        env.keys.retainAll(setOf("PATH", "JAVA_HOME"))
        env["HOME"] = opHome.toString()
        env["PAGES_STORE_HOME"] = distDir.toString()
        env["DP_PAGES_STORE_PROFILE"] = profilePath.toString()
        env["DP_PAGES_CUSTODY_LOCK_FILE"] = lockFile.toString()
        env["JAVA_OPTS"] = "-Djava.io.tmpdir=$jvmTmp -Duser.home=$opHome"
        val proc = pb.start()
        proc.outputStream.close()
        check(proc.waitFor(30, TimeUnit.SECONDS)) { "dp-pages-store hold timed out" }
        return CliRunResult(
            proc.exitValue(),
            proc.inputStream.readAllBytes().decodeToString(),
            proc.errorStream.readAllBytes().decodeToString(),
        )
    }

    /** Verifies P2's real `DesignDraftInventory` authoring-disabled boot predicate for B 544. */
    fun runAuthoringDisabledStartupCheck() {
        val drafts = DesignDraftInventory(EditorialMetaDb.runtimeJdbc).read()
        val nonEmpty = drafts.filterValues { it.isNotEmpty() }
        if (nonEmpty.isNotEmpty()) {
            val summary = nonEmpty.entries.joinToString("; ") { (k, v) -> "$k: ${v.joinToString(", ")}" }
            error("Authoring is disabled but server holds drafts: $summary")
        }
    }

    fun prefix(): WorkspacePrefix = authority.observe(scope)

    private fun mountPeers(pin: RegistryPin) {
        val bytes = Files.readAllBytes(operatorRegistry)
        val receipt =
            WitnessCoordinates.encode(
                mapOf(
                    "format" to 1L,
                    "installation_id" to installation.toString(),
                    "witness_id" to witnessId.toString(),
                    "witness_target" to WitnessCoordinates.fields(WitnessLocation.Directory(witnessDir)),
                    "epoch" to 1L,
                    "admission" to 1L,
                    "generation" to pin.generation,
                    "digest" to pin.digest,
                ),
            )
        listOf(peerARegistry, peerBRegistry).forEach { target ->
            Files.write(target, bytes)
            Files.write(target.resolveSibling("registry.json.admission"), receipt)
        }
    }

    private fun writeOperatorCliFixture(pin: RegistryPin) {
        val metaDir = Files.createDirectories(secretsDir.resolve("metadata"))
        val opDir = Files.createDirectories(secretsDir.resolve("operator"))
        val metaFile = metaDir.resolve("meta_op")
        val metaCreds = mapOf("username" to EditorialMetaDb.RUNTIME, "password" to EditorialMetaDb.PASSWORD)
        Files.write(metaFile, WitnessCoordinates.encode(metaCreds))
        Files.setPosixFilePermissions(metaFile, PosixFilePermissions.fromString("rw-------"))
        val targets = writeTargetReaderSecrets()
        val opFile = opDir.resolve("ed_op")
        val witnessPin =
            mapOf(
                "installation_id" to installation.toString(),
                "witness_id" to witnessId.toString(),
                "witness_target" to WitnessCoordinates.fields(WitnessLocation.Directory(witnessDir)),
            )
        val opDoc =
            mapOf(
                "format" to 1L,
                "history" to "enrolled",
                "generation" to pin.generation,
                "digest" to pin.digest,
                "epoch" to 1L,
                "admission" to 1L,
                "fenced" to true,
                "enrollment_file" to operatorRegistry.toString(),
                "peers" to listOf(peerARegistry.toString(), peerBRegistry.toString()),
                "witness_pin" to witnessPin,
            )
        Files.write(opFile, WitnessCoordinates.encode(opDoc))
        Files.setPosixFilePermissions(opFile, PosixFilePermissions.fromString("rw-------"))
        val profile =
            mapOf(
                "installation_id" to installation.toString(),
                "enrollment_file" to operatorRegistry.toString(),
                "operator_secret_ref" to "ed_op",
                "witness_target" to WitnessCoordinates.fields(WitnessLocation.Directory(witnessDir)),
                "metadata_target" to
                    mapOf(
                        "host" to EditorialMetaDb.container.host,
                        "port" to EditorialMetaDb.container.firstMappedPort.toLong(),
                        "database" to EditorialMetaDb.container.databaseName,
                        "schema" to "public",
                        "credential_ref" to "meta_op",
                    ),
                "targets" to targets,
            )
        Files.write(profilePath, WitnessCoordinates.encode(profile))
        Files.setPosixFilePermissions(profilePath, PosixFilePermissions.fromString("rw-------"))
    }

    private fun writeTargetReaderSecrets(): Map<String, Map<String, Any>> {
        val readerDir = Files.createDirectories(secretsDir.resolve("reader"))
        return provisionedStores.associate { s ->
            val ref = "r_${s.bindingId.toString().take(8)}"
            val readerFile = readerDir.resolve(ref)
            s.reader.useSecret { u, p ->
                Files.write(readerFile, WitnessCoordinates.encode(mapOf("username" to u, "password" to p)))
            }
            Files.setPosixFilePermissions(readerFile, PosixFilePermissions.fromString("rw-------"))
            val srv = s.tuple.target.server
            s.schema to
                mapOf(
                    "host" to srv.host,
                    "port" to srv.port.toLong(),
                    "database" to srv.database,
                    "schema" to srv.schema,
                    "reader_role" to s.reader.username,
                    "writer_role" to s.writer.username,
                    "reader_secret_ref" to ref,
                )
        }
    }

    private fun writeRuntimeSecret(
        name: String,
        login: StoreLogin,
    ) {
        login.useSecret { u, p ->
            Files.write(runtimeSecretsDir.resolve(name), WitnessCoordinates.encode(mapOf("username" to u, "password" to p)))
        }
    }

    private class LocalStoreCredentials(
        private val dir: Path,
    ) : ContentStoreCredentials {
        override fun resolve(
            role: StoreRole,
            reference: String,
        ): StoreLogin {
            val doc = WitnessCoordinates.document(Files.readAllBytes(dir.resolve(reference)))
            return StoreLogin(doc["username"] as String, (doc["password"] as String).toCharArray())
        }

        override fun encrypt(
            workspaceId: UUID,
            bindingId: UUID,
            credentialGeneration: Long,
            role: StoreRole,
            login: StoreLogin,
        ): ByteArray = login.useSecret { u, p -> WitnessCoordinates.encode(mapOf("username" to u, "password" to p)) }

        override fun decrypt(
            workspaceId: UUID,
            bindingId: UUID,
            credentialGeneration: Long,
            role: StoreRole,
            envelope: ByteArray,
        ): StoreLogin {
            val doc = WitnessCoordinates.document(envelope)
            return StoreLogin(doc["username"] as String, (doc["password"] as String).toCharArray())
        }
    }

    override fun close() {
        openPools.forEach { runCatching { it.close() } }
        openPools.clear()
        val admin = EditorialMetaDb.adminJdbc
        createdSchemas.asReversed().forEach { runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$it" CASCADE""") } }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
        runCatching {
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.site_exposure_grants WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.site_editor_shapes WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.site_operations WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.site_continuity WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.sites WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.site_content_stores WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.page_versions WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.pages WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.shape_versions WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.shapes WHERE workspace_id = ?", workspaceId)
            EditorialMetaDb.adminJdbc.update("DELETE FROM public.write_admissions WHERE resource_workspace_id = ?", workspaceId.toString())
        }
    }
}

internal data class PeerNode(
    val name: String,
    val startup: EnrolledStartup,
    val pools: PagesContentStorePools,
    val continuity: WorkspaceContinuity,
    val compat: DesignCompatibility,
    val contentStores: SiteContentStoreService,
    val designWriter: DesignWriter,
    val designCommands: DesignCommands,
    val selection: SelectionService,
    val siteCommands: SiteCommands,
    val mapping: EditorShapeMappingService,
    val editorialOrNull: EditorialRecordService?,
    val recordService: RecordService,
    val authCache: AuthCache,
) {
    val editorial: EditorialRecordService get() = checkNotNull(editorialOrNull) { "EditorialRecordService not installed on peer $name" }

    fun sweep(
        minimumAge: Duration = Duration.ofSeconds(10),
        clock: () -> Long = System::nanoTime,
        recoveryDeadlineMs: Long = 1_500L,
    ): PagesRecoverySweep =
        PagesRecoverySweep(
            compat,
            EditorialMetaDb.runtimeTx,
            EditorialMetaDb.runtimeJdbc,
            minimumAge,
            clock = clock,
            boundRecovery = { res, deadline -> contentStores.recoverBoundAt(res, deadline) },
            recoveryDeadlineMs = recoveryDeadlineMs,
        )
}
