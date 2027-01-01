package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.ReconcileAuthority
import co.datapipelines.application.pages.SiteReconciliation
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PolicyDecision
import co.datapipelines.pages.PolicyPort
import co.datapipelines.pages.ProtectedSelectionPort
import co.datapipelines.pages.SelectionDecision
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryCustodyExtension
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.web.config.PagesProperties
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext
import org.springframework.context.ConfigurableApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Primary
import org.springframework.jdbc.core.JdbcOperations
import org.springframework.transaction.PlatformTransactionManager
import org.testcontainers.containers.BindMode
import org.testcontainers.containers.GenericContainer
import org.testcontainers.postgresql.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * One mint-capable enrolled application with two complete workspaces, each on its own content store (`1354-r2.3`).
 *
 * `SharedApp` has no enrolment, so its record routes stop before the record reader, and it has no preview origin, so its
 * preview routes stop before the page lookup. Here every Pages operator route reaches its own object lookup, for the
 * local workspace and for the foreign one. Roles come from the production role table; only the two public-activation
 * ports (closed in a stock boot), the reconcile authority with its custody port, and the secret resolver are supplied by
 * the test.
 */
internal object PagesIsolationRig {
    private val activeLogins = AtomicReference<Map<String, StoreLogin>>(emptyMap())
    private val activeCustody = AtomicReference<DirectoryCustodyExtension?>(null)

    @TestConfiguration(proxyBeanMethods = false)
    class IsolationConfig {
        @Bean
        @Primary
        fun isolationContentStoreCredentials(): ContentStoreCredentials =
            PagesHostDispatchBudgetSeeding.inMemoryCredentials { activeLogins.get() }

        @Bean
        @Primary
        fun isolationPolicyPort(): PolicyPort = PolicyPort { PolicyDecision.Approved }

        @Bean
        @Primary
        fun isolationSelectionPort(): ProtectedSelectionPort = ProtectedSelectionPort { SelectionDecision.Allowed }

        /** Closed in a stock boot; allowed here so that a reconcile request reaches the evidence and the hold. */
        @Bean
        @Primary
        fun isolationReconcileAuthority(): ReconcileAuthority = ReconcileAuthority { ReconcileAuthority.Decision.ADMINISTRATOR }

        @Bean
        @Primary
        fun isolationSiteReconciliation(
            compatibility: DesignCompatibility,
            transactions: PlatformTransactionManager,
            jdbc: JdbcOperations,
            authority: ReconcileAuthority,
            properties: PagesProperties,
        ): SiteReconciliation =
            PagesTwoPeerEnrolledRig.reconciliation(
                checkNotNull(activeCustody.get()),
                compatibility,
                transactions,
                jdbc,
                authority,
                properties.deadlineMs,
            )
    }

    /** The coordinates of one workspace: its rows, its content-store schema and the login references of its binding. */
    internal data class Coordinates(
        val label: String,
        val workspace: UUID,
        val site: UUID,
        val binding: UUID,
        val schema: String,
        val database: String,
        val host: String,
        val port: Int,
        val readerRef: String,
        val writerRef: String,
    ) {
        val workspaceName = "$label-iso1354"
        val siteName = "$label-site"
        val customerHost = "$label.iso1354.test"
        val roles = listOf("reader", "writer", "migrator").map { "dp_${it}_$schema" }
    }

    internal class Booted(
        val port: Int,
        val jdbc: JdbcOperations,
        val dbUrl: String,
        val postgres: PostgreSQLContainer,
        val redis: GenericContainer<*>,
        val local: Coordinates,
        val foreign: Coordinates,
        val fleet: PagesMintFleet,
        /** The application that seeded the rig; a test that starts its own peers closes it. */
        val seeder: ConfigurableApplicationContext,
    )

    @Suppress("LongMethod")
    fun withTwoWorkspaces(
        postgres: PostgreSQLContainer,
        block: (Booted) -> Unit,
    ) {
        val tag =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(TAG_LENGTH)
        val tempDir = Files.createDirectories(Path.of(System.getProperty("java.io.tmpdir")).resolve("is$tag")).toRealPath()
        val dbName = "dp_is_$tag"
        val dbUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/$dbName"
        val local = coordinates("lcl", tag, dbName, postgres)
        val foreign = coordinates(FOREIGN_TOKEN, tag, dbName, postgres)
        val installation = UUID.randomUUID()
        val outerResolver = co.datapipelines.auth.PermissionResolution.resolver
        var redis: GenericContainer<*>? = null
        var app: ServletWebServerApplicationContext? = null
        var witnessWriter: AutoCloseable? = null
        try {
            admin(postgres) { it.execute("""CREATE DATABASE "$dbName"""") }
            listOf(local, foreign).forEach { provisionSchema(postgres, dbUrl, it) }
            activeLogins.set(
                listOf(local, foreign)
                    .flatMap {
                        listOf(
                            it.readerRef to StoreLogin(it.roles[0], STORE_PASSWORD.toCharArray()),
                            it.writerRef to StoreLogin(it.roles[1], STORE_PASSWORD.toCharArray()),
                        )
                    }.toMap(),
            )
            val files = RigFiles(tempDir)
            PagesPermissionSeamSupport.writeRedisFiles(files.handoffPassword, files.recoveryPassword, files.acl)
            redis = startRedis(files.acl)
            PagesPermissionSeamSupport.runPreviewRecovery(tempDir, installation, redis, files.recoveryPassword, files.recovery)
            val fleetBytes = Pages::class.java.getResourceAsStream(PagesCapabilities.RESOURCE)!!.use { it.readBytes() }
            Files.write(files.fleet, fleetBytes)
            val systemId = PagesHostDispatchBudgetSeeding.querySystemIdentifier(postgres)
            val (witnessTarget, writer) =
                PagesHostDispatchBudgetSeeding.provisionEnrolledWitness(
                    installation,
                    files.witness,
                    files.enrollment,
                    tuple(installation, local, systemId),
                    listOf(tuple(installation, foreign, systemId)),
                )
            witnessWriter = writer
            PagesPermissionSeamSupport.writeIngressFile(files.ingress, installation, local.workspace, local.site, local.customerHost)
            val fleet =
                PagesMintFleet(installation, files, redis) { settings ->
                    PagesPermissionSeamSupport.bootSeamApp(
                        postgres,
                        dbUrl,
                        redis,
                        installation,
                        witnessTarget,
                        files.enrollment,
                        files.fleet,
                        PagesHostDispatchBudgetSeeding.sha256Hex(fleetBytes),
                        files.ingress,
                        files.handoffPassword,
                        files.recovery,
                        listOf(IsolationConfig::class.java),
                        settings,
                    )
                }
            activeCustody.set(fleet.custody)
            app = fleet.boot(emptyMap())
            val jdbc = app.getBean(JdbcOperations::class.java)
            listOf(local, foreign).forEach { seedSite(app, jdbc, postgres, fleetBytes, it) }
            block(Booted(requireNotNull(app.webServer).port, jdbc, dbUrl, postgres, redis, local, foreign, fleet, app))
        } finally {
            runCatching { app?.close() }
            co.datapipelines.auth.PermissionResolverInstallation(outerResolver)
            runCatching { witnessWriter?.close() }
            runCatching { redis?.stop() }
            runCatching {
                admin(postgres) { st ->
                    runCatching { st.execute("""DROP DATABASE IF EXISTS "$dbName" WITH (FORCE)""") }
                    (local.roles + foreign.roles).forEach { r -> runCatching { st.execute("""DROP ROLE IF EXISTS "$r"""") } }
                }
            }
            runCatching { tempDir.toFile().deleteRecursively() }
        }
    }

    private fun coordinates(
        label: String,
        tag: String,
        dbName: String,
        postgres: PostgreSQLContainer,
    ) = Coordinates(
        label = label,
        workspace = UUID.randomUUID(),
        site = UUID.randomUUID(),
        binding = UUID.randomUUID(),
        schema = "cs_${label}_$tag",
        database = dbName,
        host = postgres.host,
        port = postgres.firstMappedPort,
        readerRef = "$label-r",
        writerRef = "$label-w",
    )

    private fun tuple(
        installation: UUID,
        at: Coordinates,
        systemId: String,
    ) = BindingTuple(
        installation,
        at.workspace,
        at.binding,
        PhysicalTarget(WitnessLocation.Postgres(at.host, at.port, at.database, at.schema), systemId),
    )

    private fun provisionSchema(
        postgres: PostgreSQLContainer,
        dbUrl: String,
        at: Coordinates,
    ) {
        val distDir = Path.of(requireNotNull(System.getProperty("dp.pagesStore.distDir")))
        PagesHostDispatchBudgetSeeding.provisionContentStoreSchema(
            postgres,
            at.database,
            dbUrl,
            Files.readString(distDir.resolve("share/content-store/v1/install.sql"), Charsets.UTF_8),
            at.schema,
            migRole = at.roles[2],
            rdrRole = at.roles[0],
            wtrRole = at.roles[1],
            workspaceId = at.workspace,
            bindingId = at.binding,
            password = STORE_PASSWORD,
        )
    }

    private fun seedSite(
        app: ServletWebServerApplicationContext,
        jdbc: JdbcOperations,
        postgres: PostgreSQLContainer,
        fleetBytes: ByteArray,
        at: Coordinates,
    ) {
        PagesHostDispatchBudgetSeeding.seedWorkspaceSiteAndStore(
            jdbc,
            app.getBean(DesignWriter::class.java),
            requireNotNull(app.getBean(DesignCompatibility::class.java).contentStores),
            PagesCapabilities.verifyBuild(fleetBytes),
            at.workspace,
            at.site,
            at.binding,
            postgres,
            at.database,
            at.schema,
            at.customerHost,
            at.readerRef to at.writerRef,
        )
        jdbc.update("UPDATE workspaces SET name = ? WHERE id = ?", at.workspaceName, at.workspace)
        jdbc.update("UPDATE sites SET name = ? WHERE id = ?", at.siteName, at.site)
    }

    private fun startRedis(acl: Path): GenericContainer<*> =
        GenericContainer(DockerImageName.parse("redis:7-alpine"))
            .withExposedPorts(REDIS_PORT)
            .withFileSystemBind(acl.toAbsolutePath().toString(), "/etc/redis/pages-users.acl", BindMode.READ_ONLY)
            .withCommand("redis-server", "--aclfile", "/etc/redis/pages-users.acl")
            .also { it.start() }

    private fun admin(
        postgres: PostgreSQLContainer,
        block: (java.sql.Statement) -> Unit,
    ) = DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
        conn.createStatement().use(block)
    }

    /** Every foreign name carries this token and nothing else in the product does, so one search finds any leak. */
    const val FOREIGN_TOKEN = "zqglbx"

    /** The content-store password of every peer; no other text in the product equals it. */
    const val STORE_PASSWORD = "iso-store-secret-1354"
    private const val TAG_LENGTH = 6
    private const val REDIS_PORT = 6379
}
