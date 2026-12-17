package co.datapipelines.integration

import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.business.BusinessAdminExecutor
import co.datapipelines.application.business.BusinessDefinitionService
import co.datapipelines.application.business.BusinessLiveWriteAuthority
import co.datapipelines.application.business.BusinessOperatorFacade
import co.datapipelines.application.business.JdbcBusinessDefinitions
import co.datapipelines.application.business.JdbcBusinessDirectory
import co.datapipelines.application.business.JdbcBusinessGrantStore
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.sql.DataSource

/**
 * Plain-JUnit, real-transaction-proxy harness for [BusinessMetadataContractTest] (#1292).
 *
 * Uses separate `dp_migrator` and `dp_runtime` logins on PostgreSQL 16, explicit Spring
 * `@EnableTransactionManagement` contexts with `metadataTransactionManager` (zero `@SpringBootTest`),
 * independent replica pools, autocommit `pg_stat_activity`/`pg_locks` observers, and packaged `bootJar`
 * `dp-admin` subprocess runner with child temp directory isolation.
 */
internal class BusinessMetadataContractHarness {
    val db: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_contract_1292") }
    val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
    val digests = WriteAdmissionDigests(ByteArray(DIGEST_KEY_BYTES) { (it + 31).toByte() })

    fun provisionAndMigrate(enableBusiness: Boolean = true) {
        DpAdminCli.migrateWithSplitLogins(db)
        if (enableBusiness) {
            migrateBusiness(db)
        }
    }

    fun migrateBusiness(targetDb: SharedE2e.SharedPostgresRef) {
        val flywayClass = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayClass.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, targetDb.jdbcUrl, MetadataLogins.MIGRATOR, targetDb.password)
        cfg.javaClass
            .getMethod("locations", Array<String>::class.java)
            .invoke(cfg, arrayOf("classpath:db/business-auth"))
        cfg.javaClass
            .getMethod("schemas", Array<String>::class.java)
            .invoke(cfg, arrayOf("business_auth"))
        cfg.javaClass
            .getMethod("defaultSchema", String::class.java)
            .invoke(cfg, "business_auth")
        cfg.javaClass
            .getMethod("createSchemas", Boolean::class.javaPrimitiveType)
            .invoke(cfg, true)
        cfg.javaClass
            .getMethod("table", String::class.java)
            .invoke(cfg, "flyway_schema_history")
        cfg.javaClass
            .getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to MetadataLogins.RUNTIME))
        cfg.javaClass
            .getMethod("cleanDisabled", Boolean::class.javaPrimitiveType)
            .invoke(cfg, true)
        val flyway = cfg.javaClass.getMethod("load").invoke(cfg)
        flyway.javaClass.getMethod("migrate").invoke(flyway)
    }

    fun resetMutableData() {
        val migrator = JdbcTemplate(DriverManagerDataSource(db.jdbcUrl, MetadataLogins.MIGRATOR, db.password))
        migrator.execute(
            """
            TRUNCATE public.write_transition_decisions, public.write_transition_fences, public.write_transitions,
                     public.write_admission_fences, public.write_admissions, public.write_fences,
                     business_auth.audit_events, business_auth.command_receipts, business_auth.setup_proofs,
                     business_auth.approvals, business_auth.sessions, business_auth.assignments,
                     business_auth.service_mappings, business_auth.client_admissions, business_auth.clients,
                     business_auth.memberships, business_auth.identity_links, business_auth.principals,
                     business_auth.datasource_bindings, business_auth.custom_role_permissions,
                     business_auth.custom_role_versions, business_auth.custom_roles CASCADE
            """,
        )
        migrator.execute("DELETE FROM business_auth.tenants WHERE NOT is_default")
        migrator.execute(
            "DELETE FROM business_auth.active_manifest WHERE definition_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}' " +
                "AND kind <> 'permission'",
        )
        migrator.execute(
            "DELETE FROM business_auth.role_generations WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "INSERT INTO business_auth.role_generations " +
                "(role_namespace, role_id, per_role_generation, eviction_generation, standard_role_id, custom_role_id) " +
                "VALUES ('standard', '${BusinessSeedConstants.ADMIN_ROLE_ID}', 1, 1, '${BusinessSeedConstants.ADMIN_ROLE_ID}', NULL) " +
                "ON CONFLICT (role_namespace, role_id) DO UPDATE SET per_role_generation = 1, eviction_generation = 1;",
        )
        migrator.execute(
            "DELETE FROM business_auth.policy_permissions; DELETE FROM business_auth.policy_versions; " +
                "DELETE FROM business_auth.policies;",
        )
        migrator.execute(
            "DELETE FROM business_auth.role_permissions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_role_versions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_roles WHERE id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}';",
        )
        migrator.execute("DELETE FROM business_auth.role_codes WHERE code <> '${BusinessSeedConstants.ADMIN_ROLE_CODE}'")
        migrator.execute(
            """
            UPDATE business_auth.installation
               SET restore_epoch = 1, authorization_revision = 1, multi_tenant_enabled = FALSE,
                   setup_completed = FALSE, setup_completed_at = NULL, service_state = 'ENABLED'
             WHERE singleton_key = 1
            """,
        )
    }

    fun openReplica(
        poolSize: Int = 4,
        occupancy: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED,
        assignmentResolver: (WriteAuthorityContext) -> Pair<UUID, UUID?>? = { null },
    ): BusinessReplica {
        val ds =
            HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = db.jdbcUrl
                    username = MetadataLogins.RUNTIME
                    password = db.password
                    maximumPoolSize = poolSize
                    connectionTimeout = 5_000L
                },
            )
        val occupancyRef = AtomicReference(occupancy)
        val ctx = AnnotationConfigApplicationContext()
        ctx.beanFactory.registerSingleton("dataSource", ds)
        ctx.beanFactory.registerSingleton("writeAdmissionDigests", digests)
        ctx.beanFactory.registerSingleton(
            "businessDomainOccupancy",
            BusinessDomainOccupancy { ids -> occupancyRef.get().checkNonDefaultTenants(ids) },
        )
        ctx.beanFactory.registerSingleton("assignmentResolver", assignmentResolver)
        ctx.register(ReplicaTxConfig::class.java)
        ctx.refresh()
        return BusinessReplica(ctx, ds, occupancyRef)
    }

    /** Independent autocommit lock/activity observer (never shares a pool with replicas). */
    fun countActiveBusinessLocks(): Int =
        DriverManager.getConnection(db.jdbcUrl, db.username, db.password).use { conn ->
            conn.autoCommit = true
            conn.createStatement().use { st ->
                st
                    .executeQuery(
                        """
                        SELECT count(*)
                          FROM pg_locks l
                          JOIN pg_class c ON c.oid = l.relation
                          JOIN pg_namespace n ON n.oid = c.relnamespace
                         WHERE n.nspname = 'business_auth' AND l.granted
                        """,
                    ).use { rs ->
                        rs.next()
                        rs.getInt(1)
                    }
            }
        }

    fun runPackagedDpAdmin(
        targetDb: SharedE2e.SharedPostgresRef,
        businessEnabled: Boolean,
        stdinText: String? = null,
        vararg args: String,
    ): DpAdminCli.Result {
        val javaBin = File(System.getProperty("java.home"), "bin/java").absolutePath
        val scriptArgs = wrapperArguments(jarFile().absolutePath)
        val childTmp = Files.createTempDirectory("dp-admin-biz-tmp")
        val stdout = Files.createTempFile(childTmp, "dp-admin-biz", ".out").toFile()
        val stderr = Files.createTempFile(childTmp, "dp-admin-biz", ".err").toFile()
        val builder =
            ProcessBuilder(
                listOf(javaBin, "-Djava.io.tmpdir=${childTmp.toAbsolutePath()}") + scriptArgs + args.toList(),
            ).redirectOutput(stdout).redirectError(stderr)
        builder.environment().putAll(
            mapOf(
                "SPRING_DATASOURCE_URL" to targetDb.jdbcUrl,
                "SPRING_DATASOURCE_USERNAME" to MetadataLogins.RUNTIME,
                "SPRING_DATASOURCE_PASSWORD" to targetDb.password,
                "DATAPIPELINES_DB_ENCRYPTION_KEY" to E2eSession.newSecret(),
                "DATAPIPELINES_BUSINESS_ENABLED" to businessEnabled.toString(),
            ),
        )
        val child = builder.start()
        try {
            child.outputStream.use { os ->
                if (stdinText != null) {
                    os.write(stdinText.toByteArray(StandardCharsets.UTF_8))
                    os.flush()
                }
            }
            check(child.waitFor(CHILD_TIMEOUT_SECONDS, TimeUnit.SECONDS)) { "dp-admin child timed out" }
            return DpAdminCli.Result(
                child.exitValue(),
                stdout.readText(StandardCharsets.UTF_8),
                stderr.readText(StandardCharsets.UTF_8),
            )
        } finally {
            child.destroyForcibly()
            childTmp.toFile().deleteRecursively()
        }
    }

    private fun jarFile(): File {
        val libsDir = File(root, "modules/app/build/libs")
        val jars =
            libsDir
                .listFiles { _, name -> name.endsWith(".jar") && !name.endsWith("-plain.jar") }
                ?.sortedByDescending { it.lastModified() }
                .orEmpty()
        check(jars.isNotEmpty()) { "Packaged bootJar not found under ${libsDir.absolutePath}; run :modules:app:bootJar first." }
        return jars.first()
    }

    private fun wrapperArguments(jarPath: String): List<String> {
        val script = File(root, "scripts/dp-admin").readLines()
        val start = script.indexOfFirst { it.trimStart().startsWith("exec java") }
        check(start >= 0) { "scripts/dp-admin has no 'exec java' line" }
        val lines = mutableListOf<String>()
        var i = start
        while (true) {
            val line = script[i].trimEnd()
            lines += line.removeSuffix("\\").trim()
            if (!line.endsWith("\\")) break
            i++
        }
        val tokens =
            lines
                .joinToString(" ")
                .split(Regex("\\s+"))
                .filter { it.isNotEmpty() }
                .drop(1)
        return tokens.drop(1).dropLast(1).map { if (it == "/app/datapipelines.jar") jarPath else it }
    }

    class BusinessReplica(
        private val ctx: AnnotationConfigApplicationContext,
        private val ds: HikariDataSource,
        val occupancy: AtomicReference<BusinessDomainOccupancy>,
    ) : AutoCloseable {
        val installationRepo: BusinessInstallationRepository get() = ctx.getBean(BusinessInstallationRepository::class.java)
        val identityRepo: BusinessIdentityRepository get() = ctx.getBean(BusinessIdentityRepository::class.java)
        val customRoleRepo: BusinessCustomRoleRepository get() = ctx.getBean(BusinessCustomRoleRepository::class.java)
        val grantRepo: BusinessGrantRepository get() = ctx.getBean(BusinessGrantRepository::class.java)
        val setupService: BusinessSetupService get() = ctx.getBean(BusinessSetupService::class.java)
        val operatorFacade: BusinessOperatorFacade get() = ctx.getBean(BusinessOperatorFacade::class.java)
        val directory: JdbcBusinessDirectory get() = ctx.getBean(JdbcBusinessDirectory::class.java)
        val grantStore: JdbcBusinessGrantStore get() = ctx.getBean(JdbcBusinessGrantStore::class.java)
        val definitions: JdbcBusinessDefinitions get() = ctx.getBean(JdbcBusinessDefinitions::class.java)
        val definitionService: BusinessDefinitionService get() = ctx.getBean(BusinessDefinitionService::class.java)
        val admin: BusinessAdminExecutor get() = ctx.getBean(BusinessAdminExecutor::class.java)
        val admissionStore: WriteAdmissionStore get() = ctx.getBean(WriteAdmissionStore::class.java)

        override fun close() {
            ctx.close()
            ds.close()
        }
    }

    @Configuration
    @EnableTransactionManagement(proxyTargetClass = true)
    internal open class ReplicaTxConfig {
        @Bean(name = ["metadataTransactionManager"])
        open fun metadataTransactionManager(dataSource: DataSource): PlatformTransactionManager = DataSourceTransactionManager(dataSource)

        @Bean
        open fun jdbcTemplate(dataSource: DataSource): JdbcTemplate = JdbcTemplate(dataSource)

        @Bean
        open fun namedJdbc(dataSource: DataSource): NamedParameterJdbcTemplate = NamedParameterJdbcTemplate(dataSource)

        @Bean
        open fun installationRepo(jdbc: JdbcTemplate): BusinessInstallationRepository = BusinessInstallationRepository(jdbc)

        @Bean
        open fun identityRepo(jdbc: JdbcTemplate): BusinessIdentityRepository = BusinessIdentityRepository(jdbc)

        @Bean
        open fun customRoleRepo(jdbc: JdbcTemplate): BusinessCustomRoleRepository = BusinessCustomRoleRepository(jdbc)

        @Bean
        open fun definitionRepo(
            jdbc: JdbcTemplate,
            customRoleRepo: BusinessCustomRoleRepository,
        ): BusinessDefinitionRepository = BusinessDefinitionRepository(jdbc, customRoleRepo)

        @Bean
        open fun grantRepo(
            jdbc: JdbcTemplate,
            installationRepo: BusinessInstallationRepository,
            identityRepo: BusinessIdentityRepository,
            customRoleRepo: BusinessCustomRoleRepository,
        ): BusinessGrantRepository = BusinessGrantRepository(jdbc, installationRepo, identityRepo, customRoleRepo)

        @Bean
        open fun setupService(
            installationRepo: BusinessInstallationRepository,
            identityRepo: BusinessIdentityRepository,
            grantRepo: BusinessGrantRepository,
        ): BusinessSetupService = BusinessSetupService(installationRepo, identityRepo, grantRepo)

        @Bean
        open fun operatorFacade(
            setupService: BusinessSetupService,
            installationRepo: BusinessInstallationRepository,
        ): BusinessOperatorFacade = BusinessOperatorFacade(setupService, installationRepo)

        @Bean
        open fun directory(identityRepo: BusinessIdentityRepository): JdbcBusinessDirectory = JdbcBusinessDirectory(identityRepo)

        @Bean
        open fun grantStore(
            grantRepo: BusinessGrantRepository,
            identityRepo: BusinessIdentityRepository,
        ): JdbcBusinessGrantStore = JdbcBusinessGrantStore(grantRepo, identityRepo)

        @Bean
        open fun definitions(
            installationRepo: BusinessInstallationRepository,
            definitionRepo: BusinessDefinitionRepository,
            customRoleRepo: BusinessCustomRoleRepository,
        ): JdbcBusinessDefinitions = JdbcBusinessDefinitions(installationRepo, definitionRepo, customRoleRepo)

        @Bean
        open fun definitionService(definitions: JdbcBusinessDefinitions): BusinessDefinitionService = BusinessDefinitionService(definitions)

        @Bean
        open fun adminExecutor(
            installationRepo: BusinessInstallationRepository,
            identityRepo: BusinessIdentityRepository,
            definitionRepo: BusinessDefinitionRepository,
            customRoleRepo: BusinessCustomRoleRepository,
            grantRepo: BusinessGrantRepository,
            occupancy: BusinessDomainOccupancy,
        ): BusinessAdminExecutor =
            BusinessAdminExecutor(installationRepo, identityRepo, definitionRepo, customRoleRepo, grantRepo, occupancy)

        @Suppress("UNCHECKED_CAST")
        @Bean
        open fun writeAdmissionStore(
            namedJdbc: NamedParameterJdbcTemplate,
            digests: WriteAdmissionDigests,
            grantStore: JdbcBusinessGrantStore,
            identityRepo: BusinessIdentityRepository,
            installationRepo: BusinessInstallationRepository,
            assignmentResolver: Function1<*, *>,
        ): WriteAdmissionStore =
            WriteAdmissionStore(
                repository = WriteAdmissionRepository(namedJdbc),
                digests = digests,
                liveAuthority =
                    BusinessLiveWriteAuthority(
                        grantStore = grantStore,
                        identityRepo = identityRepo,
                        installationRepo = installationRepo,
                        assignmentResolver = assignmentResolver as (WriteAuthorityContext) -> Pair<UUID, UUID?>?,
                    ),
            )
    }

    private companion object {
        const val DIGEST_KEY_BYTES = 32
        const val CHILD_TIMEOUT_SECONDS = 60L
    }
}

internal fun adminGrantCmd(
    assignmentId: UUID,
    principalId: UUID,
    validity: ValidityInterval,
    provenance: String,
): BusinessAdminCommand.GrantAssignment =
    BusinessAdminCommand.GrantAssignment(
        assignmentId = assignmentId,
        principalId = principalId,
        roleNamespace = BusinessRoleNamespace.STANDARD,
        roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
        targetScope = BusinessScope.BUSINESS,
        provenance = provenance,
        validity = validity,
    )

internal fun businessWriteAuthority(
    principalId: UUID,
    clientId: UUID,
    sid: UUID,
): WriteAuthorityContext =
    WriteAuthorityContext(
        callerKind = WriteCallerKind.HUMAN,
        callerId = principalId.toString(),
        clientId = clientId.toString(),
        subjectId = principalId.toString(),
        subjectKind = WriteSubjectKind.HUMAN,
        acting = false,
        actorId = null,
        channel = WriteChannel.REST,
        audience = "aud",
        scope = WriteScopeKind.BUSINESS,
        tenantId = null,
        workspaceId = null,
        resourceWorkspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID.toString(),
        datasourceId = "ds-1",
        operationId = "op.write",
        version = 1,
        resourceId = "res-1",
        resourceVersion = 1,
        policyId = "pol-1",
        policyVersion = 1,
        roleId = BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID.toString(),
        action = "write",
        grantRevision = 1L,
        sid = sid,
        sessionRevision = 1L,
        contextRevision = 1L,
    )

internal fun writeCommand(
    authority: WriteAuthorityContext,
    key: String,
    now: Instant,
): WriteAdmissionCommand =
    WriteAdmissionCommand(
        authority = authority,
        retryKey = key,
        method = "POST",
        concreteTarget = "/api/business/v1/write",
        inputs = CanonicalValue.Obj(mapOf("k" to CanonicalValue.Text(key))),
        deadline = now.plusSeconds(30),
        fenceTargets = WriteFenceTargets.forAdmission("business", authority),
    )

internal fun <T> raceTwo(
    first: () -> T,
    second: () -> T,
): List<T> {
    val ready = CountDownLatch(2)
    val go = CountDownLatch(1)
    val pool = Executors.newFixedThreadPool(2)
    return try {
        val f1 =
            pool.submit(
                Callable {
                    ready.countDown()
                    go.await(10, TimeUnit.SECONDS)
                    first()
                },
            )
        val f2 =
            pool.submit(
                Callable {
                    ready.countDown()
                    go.await(10, TimeUnit.SECONDS)
                    second()
                },
            )
        check(ready.await(10, TimeUnit.SECONDS)) { "Workers failed to reach barrier" }
        go.countDown()
        listOf(f1.get(30, TimeUnit.SECONDS), f2.get(30, TimeUnit.SECONDS))
    } finally {
        pool.shutdownNow()
    }
}

internal fun queryList(
    conn: Connection,
    sql: String,
): List<String> =
    conn.createStatement().use { st ->
        st.executeQuery(sql).use { rs ->
            generateSequence { if (rs.next()) rs.getString(1) else null }.toList()
        }
    }
