package co.datapipelines.integration

import co.datapipelines.application.admission.DomainWriteStep
import co.datapipelines.application.admission.LateCompletionAuditor
import co.datapipelines.application.admission.PostgresWriterFixtureSpec
import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriteAdmissionCommitObserver
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionFixtureFactory
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterDatabaseIdentity
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.application.admission.WriterSettlementPackage
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.CanonicalValue
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.FenceDimension
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.EnableTransactionManagement
import org.testcontainers.containers.PostgreSQLContainer
import java.io.File
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Instant
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.function.Supplier

/**
 * Isolated two-database PostgreSQL harness for [WriteAdmissionContractTest] (#1285 §Gates).
 *
 * Provisions two separate ephemeral PostgreSQL 16 containers:
 * - Metadata DB with distinct non-superuser `dp_migrator`, `dp_runtime` (V70 split), and `authored_sql_reader`.
 * - Writer DB with distinct non-superuser `writer_migrator`, NOLOGIN `dp_settlement_runtime`, `writer_runtime`,
 *   and `authored_sql_reader`, plus synthetic `app_settings` and `domain_audit` tables.
 */
internal class WriteAdmissionContractHarness : AutoCloseable {
    val metadataContainer: PostgreSQLContainer<*> =
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("dp_meta_1285")
            .withUsername("meta_super")
            .withPassword("meta_super_pw")

    val writerContainer: PostgreSQLContainer<*> =
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("dp_writer_1285")
            .withUsername("writer_super")
            .withPassword("writer_super_pw")

    val altWriterContainer: PostgreSQLContainer<*> =
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("dp_writer_alt_1285")
            .withUsername("writer_super")
            .withPassword("writer_super_pw")

    val digests = WriteAdmissionDigests(ByteArray(32) { (it + 19).toByte() })
    val workspaceId: UUID = UUID.fromString("00000000-0000-4000-8000-000000001285")
    val leaseCounter = AtomicInteger(0)

    init {
        metadataContainer.start()
        writerContainer.start()
        altWriterContainer.start()
        bootstrapMetadataDatabase(metadataContainer, repoRoot())
        bootstrapWriterDatabase(writerContainer, installSettlement = true)
        bootstrapWriterDatabase(altWriterContainer, installSettlement = true)
    }

    override fun close() {
        altWriterContainer.stop()
        writerContainer.stop()
        metadataContainer.stop()
    }

    fun metadataAdminConnection(): Connection =
        DriverManager.getConnection(metadataContainer.jdbcUrl, metadataContainer.username, metadataContainer.password)

    fun metadataRuntimeConnection(): Connection =
        DriverManager.getConnection(metadataContainer.jdbcUrl, META_RUNTIME_USER, META_RUNTIME_PASSWORD)

    fun writerAdminConnection(): Connection =
        DriverManager.getConnection(writerContainer.jdbcUrl, writerContainer.username, writerContainer.password)

    fun writerMigratorConnection(): Connection =
        DriverManager.getConnection(writerContainer.jdbcUrl, WRITER_MIGRATOR_USER, WRITER_MIGRATOR_PASSWORD)

    fun writerRuntimeConnection(): Connection =
        DriverManager.getConnection(writerContainer.jdbcUrl, WRITER_RUNTIME_USER, WRITER_RUNTIME_PASSWORD)

    fun resetAllState() {
        metadataAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("TRUNCATE TABLE write_admission_fences, write_admissions, write_fences, test_live_grants")
            }
        }
        writerAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("TRUNCATE TABLE domain_audit, app_settings")
                stmt.execute(
                    """
                    DO $$
                    BEGIN
                        IF EXISTS (SELECT 1 FROM pg_class c JOIN pg_namespace n ON n.oid = c.relnamespace
                                   WHERE n.nspname = 'dp_settlement' AND c.relname = 'receipts') THEN
                            TRUNCATE TABLE dp_settlement.receipts;
                        END IF;
                    END
                    $$;
                    """.trimIndent(),
                )
            }
        }
        leaseCounter.set(0)
    }

    fun seedLiveGrant(
        grantId: String,
        subjectId: String,
        actorId: String? = null,
        sessionId: UUID? = null,
        tenantId: String? = "tenant-1",
        channel: String = "rest",
        resourceId: String = "settings:general",
        grantRevision: Long = 1L,
        sessionRevision: Long? = if (sessionId != null) 1L else null,
        contextRevision: Long? = if (sessionId != null) 1L else null,
        active: Boolean = true,
        principalEnabled: Boolean = true,
        actorEnabled: Boolean = true,
        bindingAllowed: Boolean = true,
        fenceTargets: Set<FenceTarget>,
    ) {
        val serializedTargets =
            fenceTargets.joinToString("\n") { target ->
                "${target.authorityNamespace}|${target.dimension.wire}|${target.stableIds.joinToString(",")}"
            }
        metadataRuntimeConnection().use { conn ->
            conn
                .prepareStatement(
                    """
                    INSERT INTO test_live_grants (
                        grant_id, subject_id, actor_id, sid, tenant_id, channel, resource_id,
                        grant_revision, session_revision, context_revision,
                        active, principal_enabled, actor_enabled, binding_allowed, fence_targets_text
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (grant_id) DO UPDATE SET
                        subject_id = EXCLUDED.subject_id,
                        actor_id = EXCLUDED.actor_id,
                        sid = EXCLUDED.sid,
                        tenant_id = EXCLUDED.tenant_id,
                        channel = EXCLUDED.channel,
                        resource_id = EXCLUDED.resource_id,
                        grant_revision = EXCLUDED.grant_revision,
                        session_revision = EXCLUDED.session_revision,
                        context_revision = EXCLUDED.context_revision,
                        active = EXCLUDED.active,
                        principal_enabled = EXCLUDED.principal_enabled,
                        actor_enabled = EXCLUDED.actor_enabled,
                        binding_allowed = EXCLUDED.binding_allowed,
                        fence_targets_text = EXCLUDED.fence_targets_text
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, grantId)
                    ps.setString(2, subjectId)
                    ps.setString(3, actorId)
                    ps.setObject(4, sessionId)
                    ps.setString(5, tenantId)
                    ps.setString(6, channel)
                    ps.setString(7, resourceId)
                    ps.setLong(8, grantRevision)
                    if (sessionRevision != null) ps.setLong(9, sessionRevision) else ps.setNull(9, java.sql.Types.BIGINT)
                    if (contextRevision != null) ps.setLong(10, contextRevision) else ps.setNull(10, java.sql.Types.BIGINT)
                    ps.setBoolean(11, active)
                    ps.setBoolean(12, principalEnabled)
                    ps.setBoolean(13, actorEnabled)
                    ps.setBoolean(14, bindingAllowed)
                    ps.setString(15, serializedTargets)
                    ps.executeUpdate()
                }
        }
    }

    fun updateGrantState(
        grantId: String,
        active: Boolean? = null,
        principalEnabled: Boolean? = null,
        actorEnabled: Boolean? = null,
        bindingAllowed: Boolean? = null,
        grantRevision: Long? = null,
        sessionRevision: Long? = null,
        contextRevision: Long? = null,
    ) {
        metadataRuntimeConnection().use { conn ->
            conn
                .prepareStatement(
                    """
                    UPDATE test_live_grants
                       SET active = COALESCE(?, active),
                           principal_enabled = COALESCE(?, principal_enabled),
                           actor_enabled = COALESCE(?, actor_enabled),
                           binding_allowed = COALESCE(?, binding_allowed),
                           grant_revision = COALESCE(?, grant_revision),
                           session_revision = COALESCE(?, session_revision),
                           context_revision = COALESCE(?, context_revision)
                     WHERE grant_id = ?
                    """.trimIndent(),
                ).use { ps ->
                    setNullableBoolean(ps, 1, active)
                    setNullableBoolean(ps, 2, principalEnabled)
                    setNullableBoolean(ps, 3, actorEnabled)
                    setNullableBoolean(ps, 4, bindingAllowed)
                    setNullableLong(ps, 5, grantRevision)
                    setNullableLong(ps, 6, sessionRevision)
                    setNullableLong(ps, 7, contextRevision)
                    ps.setString(8, grantId)
                    ps.executeUpdate()
                }
        }
    }

    fun createApplicationContext(
        hook: WriteAdmissionHook = WriteAdmissionHook.NOOP,
        clock: Clock = Clock.systemUTC(),
        onCloseInvalidate: ((UUID, Map<Digest32, Long>, NamedParameterJdbcTemplate) -> Unit)? = null,
        authorityUnavailable: AtomicReference<Boolean> = AtomicReference(false),
    ): SpringHarness {
        val ds =
            DriverManagerDataSource(metadataContainer.jdbcUrl, META_RUNTIME_USER, META_RUNTIME_PASSWORD).apply {
                setDriverClassName(metadataContainer.driverClassName)
            }
        val jdbc = NamedParameterJdbcTemplate(ds)
        val txManager = DataSourceTransactionManager(ds)
        val repo = WriteAdmissionRepository(jdbc)
        val verifier = WriterSettlementVerifier()
        val runtimeFactory = WriteAdmissionRuntimeFactory(jdbc, digests, repo, verifier, clock)
        val authority = MetadataBackedLiveWriteAuthority(jdbc, authorityUnavailable, onCloseInvalidate)

        val ctx =
            AnnotationConfigApplicationContext().apply {
                register(ProxyTxConfig::class.java)
                registerBean("metadataTransactionManager", PlatformTransactionManager::class.java, Supplier { txManager })
                registerBean(WriteAdmissionRuntimeFactory::class.java, Supplier { runtimeFactory })
                registerBean(
                    WriteAdmissionStore::class.java,
                    Supplier { WriteAdmissionFixtureFactory.createStore(runtimeFactory, authority, hook) },
                )
                refresh()
            }
        return SpringHarness(ctx, ctx.getBean(WriteAdmissionStore::class.java), runtimeFactory, authority, jdbc)
    }

    fun createWriterFixture(
        spring: SpringHarness,
        targetContainer: PostgreSQLContainer<*> = writerContainer,
        user: String = WRITER_RUNTIME_USER,
        password: String = WRITER_RUNTIME_PASSWORD,
        datasourceId: String = DEFAULT_DATASOURCE_ID,
        registrationName: String = WRITER_REG_NAME,
        expectedIdentity: WriterDatabaseIdentity? = null,
        commitObserver: WriteAdmissionCommitObserver = WriteAdmissionCommitObserver.NOOP,
        lateAuditor: LateCompletionAuditor = LateCompletionAuditor.NOOP,
        loseCommitAck: Boolean = false,
        controls: WriterFixtureControls = WriterFixtureControls(),
        barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
        activateOnCreate: Boolean = true,
    ): SettledWriteTestFixture =
        WriteAdmissionFixtureFactory.createPostgresFixture(
            runtimeFactory = spring.runtimeFactory,
            store = spring.store,
            liveAuthority = spring.authority,
            spec =
                PostgresWriterFixtureSpec(
                    datasourceId = datasourceId,
                    workspaceId = workspaceId,
                    registrationName = registrationName,
                    jdbcUrl = targetContainer.jdbcUrl,
                    username = user,
                    password = password,
                    expectedIdentity = expectedIdentity,
                    commitObserver = commitObserver,
                    lateAuditor = lateAuditor,
                    loseCommitAck = loseCommitAck,
                    sharedLeaseCounter = leaseCounter,
                    activateOnCreate = activateOnCreate,
                    controls = controls,
                    barrier = barrier,
                ),
        )

    /** Reuse the independent PostgreSQL writer and settlement package with Business's real admission store. */
    fun businessWriter(loseCommitAck: Boolean = false): ContractBusinessWriter =
        ContractBusinessWriter { factory, store, authority ->
            WriteAdmissionFixtureFactory.createPostgresFixture(
                runtimeFactory = factory,
                store = store,
                liveAuthority = authority,
                spec =
                    PostgresWriterFixtureSpec(
                        datasourceId = BusinessContractScenario.WRITE_DATASOURCE_ID,
                        workspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID,
                        registrationName = WRITER_REG_NAME,
                        jdbcUrl = writerContainer.jdbcUrl,
                        username = WRITER_RUNTIME_USER,
                        password = WRITER_RUNTIME_PASSWORD,
                        loseCommitAck = loseCommitAck,
                        sharedLeaseCounter = leaseCounter,
                    ),
            )
        }

    /** Executes one synthetic settings change + domain audit inside the writer transaction span. */
    fun applySettingsChange(
        conn: Connection,
        admission: WriteAdmissionRecord,
        settingKey: String,
        settingValue: String,
        predicateAllowed: Boolean = true,
        beforeFinish: ((Int) -> Unit)? = null,
    ): DomainWriteStep {
        val backendPid = queryBackendPid(conn)
        val receiptRef = UUID.randomUUID()
        // Lock current settings row (or domain predicate guard) inside the same writer transaction
        conn.prepareStatement("SELECT setting_value FROM app_settings WHERE setting_key = ? FOR UPDATE").use { ps ->
            ps.setString(1, settingKey)
            ps.executeQuery().close()
        }
        if (!predicateAllowed) {
            insertDomainAudit(conn, admission, receiptRef, "refused")
            beforeFinish?.invoke(backendPid)
            return DomainWriteStep.Refused(receiptRef)
        }
        conn
            .prepareStatement(
                """
                INSERT INTO app_settings (setting_key, setting_value, last_decision_id, updated_by_subject, updated_by_actor)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (setting_key) DO UPDATE SET
                    setting_value = EXCLUDED.setting_value,
                    last_decision_id = EXCLUDED.last_decision_id,
                    updated_by_subject = EXCLUDED.updated_by_subject,
                    updated_by_actor = EXCLUDED.updated_by_actor
                """.trimIndent(),
            ).use { ps ->
                ps.setString(1, settingKey)
                ps.setString(2, settingValue)
                ps.setObject(3, admission.decisionId)
                ps.setString(4, admission.authority.subjectId)
                ps.setString(5, admission.authority.actorId)
                ps.executeUpdate()
            }
        insertDomainAudit(conn, admission, receiptRef, "applied")
        beforeFinish?.invoke(backendPid)
        return DomainWriteStep.Applied(receiptRef)
    }

    /** Independent autocommit observer proving exact waiting PID, wait_event_type='Lock', and exact blocker PID. */
    fun awaitLockWait(
        observerConnectionFactory: () -> Connection,
        blockerPid: Int,
        timeoutMs: Long = 5_000L,
    ): LockObservation {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val sql =
            """
            SELECT pid, wait_event_type, wait_event, pg_blocking_pids(pid) AS blockers
              FROM pg_catalog.pg_stat_activity
             WHERE datname = pg_catalog.current_database()
               AND pid <> pg_catalog.pg_backend_pid()
               AND wait_event_type = 'Lock'
               AND ? = ANY(pg_blocking_pids(pid))
            """.trimIndent()
        observerConnectionFactory().use { conn ->
            conn.autoCommit = true
            while (System.nanoTime() < deadlineNanos) {
                pollLockObservation(conn, sql, blockerPid)?.let { return it }
                Thread.onSpinWait()
            }
        }
        error("No waiting backend observed blocked by PID $blockerPid within ${timeoutMs}ms")
    }

    private fun pollLockObservation(
        conn: Connection,
        sql: String,
        blockerPid: Int,
    ): LockObservation? =
        conn.prepareStatement(sql).use { ps ->
            ps.setInt(1, blockerPid)
            ps.executeQuery().use { rs ->
                if (!rs.next()) return null
                val blockers = (rs.getArray("blockers").array as Array<*>).map { (it as Number).toInt() }
                LockObservation(
                    waitingPid = rs.getInt("pid"),
                    waitEventType = rs.getString("wait_event_type"),
                    waitEvent = rs.getString("wait_event"),
                    blockingPids = blockers,
                )
            }
        }

    fun queryBackendPid(conn: Connection): Int =
        conn.createStatement().use { stmt ->
            stmt.executeQuery("SELECT pg_catalog.pg_backend_pid()").use { rs ->
                check(rs.next())
                rs.getInt(1)
            }
        }

    fun countWriterTable(
        table: String,
        whereClause: String = "TRUE",
        container: PostgreSQLContainer<*> = writerContainer,
    ): Long =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE $whereClause").use { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
            }
        }

    fun countMetadataTable(
        table: String,
        whereClause: String = "TRUE",
    ): Long =
        metadataAdminConnection().use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE $whereClause").use { rs ->
                    check(rs.next())
                    rs.getLong(1)
                }
            }
        }

    fun readWriterReceipt(decisionId: UUID): Pair<String, UUID?>? =
        writerAdminConnection().use { conn -> queryReceiptRow(conn, decisionId) }

    private fun queryReceiptRow(
        conn: Connection,
        decisionId: UUID,
    ): Pair<String, UUID?>? =
        conn.prepareStatement("SELECT outcome, receipt_ref FROM dp_settlement.receipts WHERE decision_id = ?").use { ps ->
            ps.setObject(1, decisionId)
            ps.executeQuery().use { rs ->
                if (!rs.next()) null else rs.getString("outcome") to rs.getObject("receipt_ref", UUID::class.java)
            }
        }

    fun runPackagedSettlementScript(
        env: Map<String, String>,
        args: List<String> = emptyList(),
        jarOverride: File? = null,
    ): ScriptResult {
        val root = repoRoot()
        val script = File(root, "scripts/check-write-settlement.sh")
        check(script.isFile) { "Missing script ${script.absolutePath}" }
        val jar = jarOverride ?: File(root, "modules/app/build/libs/datapipelines-app.jar")
        val childTmp = File(System.getProperty("java.io.tmpdir"), "cr1285-settlement-check")
        check(!Files.isSymbolicLink(childTmp.toPath())) { "Child temp dir is a symlink" }
        check(childTmp.isDirectory || childTmp.mkdirs()) { "Cannot create child temp dir ${childTmp.absolutePath}" }

        val cmd = listOf("bash", script.absolutePath) + args
        val process =
            ProcessBuilder(cmd)
                .directory(root)
                .apply {
                    environment().remove("DP_WRITER_JDBC_URL")
                    environment().remove("DP_WRITER_USER")
                    environment().remove("DP_WRITER_PASSWORD")
                    environment()["DATAPIPELINES_APP_JAR"] = jar.absolutePath
                    environment()["DATAPIPELINES_REPORT_JAVA_OPTS"] = "-Djava.io.tmpdir=${childTmp.absolutePath}"
                    environment().putAll(env)
                }.start()

        var stdout = ""
        var stderr = ""
        val outThread = Thread { stdout = process.inputStream.bufferedReader().readText() }.apply { start() }
        val errThread = Thread { stderr = process.errorStream.bufferedReader().readText() }.apply { start() }
        check(process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            "check-write-settlement.sh timed out"
        }
        outThread.join()
        errThread.join()
        return ScriptResult(process.exitValue(), stdout, stderr)
    }

    fun reinstallCleanWriterSettlement(container: PostgreSQLContainer<*> = writerContainer) {
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("DROP SCHEMA IF EXISTS dp_settlement CASCADE")
            }
        }
        DriverManager.getConnection(container.jdbcUrl, WRITER_MIGRATOR_USER, WRITER_MIGRATOR_PASSWORD).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute(WriterSettlementPackage.installSql())
            }
        }
    }

    fun buildCommand(
        grantId: String = "grant-1",
        retryKey: String,
        callerKind: WriteCallerKind = WriteCallerKind.HUMAN,
        callerId: String = "user-1",
        subjectId: String = "user-1",
        subjectKind: WriteSubjectKind = WriteSubjectKind.HUMAN,
        acting: Boolean = false,
        actorId: String? = null,
        sessionId: UUID? = DEFAULT_SESSION_ID,
        channel: WriteChannel = WriteChannel.REST,
        scope: WriteScopeKind = WriteScopeKind.TENANT,
        tenantId: String? = "tenant-1",
        workspaceScopeId: String? = null,
        resourceId: String = "settings:general",
        datasourceId: String = DEFAULT_DATASOURCE_ID,
        payloadValue: String = "light",
        deadline: Instant = Instant.now().plusSeconds(30),
        fenceTargets: Set<FenceTarget> = defaultFences(subjectId, actorId, sessionId, grantId, resourceId),
    ): WriteAdmissionCommand =
        WriteAdmissionCommand(
            authority =
                WriteAuthorityContext(
                    callerKind = callerKind,
                    callerId = callerId,
                    clientId = "app-client-1",
                    subjectId = subjectId,
                    subjectKind = subjectKind,
                    acting = acting,
                    actorId = actorId,
                    channel = channel,
                    audience = "dp:business:1",
                    scope = scope,
                    tenantId = tenantId,
                    workspaceId = workspaceScopeId,
                    resourceWorkspaceId = workspaceId.toString(),
                    datasourceId = datasourceId,
                    operationId = "settings.update",
                    version = 1,
                    resourceId = resourceId,
                    resourceVersion = 1,
                    policyId = "policy-1",
                    policyVersion = 1,
                    roleId = grantId,
                    action = "settings.write",
                    grantRevision = 1L,
                    sid = sessionId,
                    sessionRevision = if (subjectKind == WriteSubjectKind.HUMAN) 1L else null,
                    contextRevision = if (subjectKind == WriteSubjectKind.HUMAN) 1L else null,
                ),
            retryKey = retryKey,
            method = "PUT",
            concreteTarget = "/settings/$resourceId",
            payload = CanonicalValue.Obj(mapOf("theme" to CanonicalValue.Text(payloadValue))),
            deadline = deadline,
            fenceTargets = fenceTargets,
        )

    fun defaultFences(
        subjectId: String = "user-1",
        actorId: String? = null,
        sessionId: UUID? = DEFAULT_SESSION_ID,
        grantId: String = "grant-1",
        resourceId: String = "settings:general",
    ): Set<FenceTarget> =
        buildSet {
            add(FenceTarget("business:1", FenceDimension.CLIENT, listOf("app-client-1")))
            add(FenceTarget("business:1", FenceDimension.PRINCIPAL, listOf(subjectId)))
            if (actorId != null) {
                add(FenceTarget("business:1", FenceDimension.ACTOR, listOf(actorId)))
            }
            if (sessionId != null) {
                add(FenceTarget("business:1", FenceDimension.SESSION, listOf(sessionId.toString())))
            }
            add(FenceTarget("business:1", FenceDimension.GRANT, listOf(grantId)))
            add(FenceTarget("business:1", FenceDimension.OPERATION_BINDING, listOf(grantId, "settings.update", resourceId)))
        }

    private fun insertDomainAudit(
        conn: Connection,
        admission: WriteAdmissionRecord,
        receiptRef: UUID,
        outcome: String,
    ) {
        conn
            .prepareStatement(
                "INSERT INTO domain_audit (audit_id, decision_id, receipt_ref, outcome, subject_id, actor_id) VALUES (?, ?, ?, ?, ?, ?)",
            ).use { ps ->
                ps.setObject(1, UUID.randomUUID())
                ps.setObject(2, admission.decisionId)
                ps.setObject(3, receiptRef)
                ps.setString(4, outcome)
                ps.setString(5, admission.authority.subjectId)
                ps.setString(6, admission.authority.actorId)
                ps.executeUpdate()
            }
    }

    private fun setNullableBoolean(
        ps: java.sql.PreparedStatement,
        idx: Int,
        value: Boolean?,
    ) {
        if (value != null) ps.setBoolean(idx, value) else ps.setNull(idx, java.sql.Types.BOOLEAN)
    }

    private fun setNullableLong(
        ps: java.sql.PreparedStatement,
        idx: Int,
        value: Long?,
    ) {
        if (value != null) ps.setLong(idx, value) else ps.setNull(idx, java.sql.Types.BIGINT)
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir) { "Repository root not found" }
    }

    data class LockObservation(
        val waitingPid: Int,
        val waitEventType: String,
        val waitEvent: String,
        val blockingPids: List<Int>,
    )

    data class ScriptResult(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    class SpringHarness(
        val context: AnnotationConfigApplicationContext,
        val store: WriteAdmissionStore,
        val runtimeFactory: WriteAdmissionRuntimeFactory,
        val authority: MetadataBackedLiveWriteAuthority,
        val jdbc: NamedParameterJdbcTemplate,
    ) : AutoCloseable {
        override fun close() {
            context.close()
        }
    }

    @EnableTransactionManagement
    open class ProxyTxConfig

    companion object {
        const val META_MIGRATOR_USER = "dp_migrator_1285"
        const val META_MIGRATOR_PASSWORD = "meta_migrator_pw_1285"
        const val META_RUNTIME_USER = "dp_runtime_1285"
        const val META_RUNTIME_PASSWORD = "meta_runtime_pw_1285"
        const val WRITER_MIGRATOR_USER = "writer_migrator_1285"
        const val WRITER_MIGRATOR_PASSWORD = "writer_migrator_pw_1285"
        const val WRITER_RUNTIME_USER = "writer_runtime_1285"
        const val WRITER_RUNTIME_PASSWORD = "writer_runtime_pw_1285"
        const val AUTHORED_SQL_USER = "authored_sql_reader_1285"
        const val AUTHORED_SQL_PASSWORD = "authored_sql_pw_1285"
        const val WRITER_REG_NAME = "writer_pg_1285"
        const val DEFAULT_DATASOURCE_ID = "ds-writer-1285-rev-1"
        val DEFAULT_SESSION_ID: UUID = UUID.fromString("40000000-0000-4000-8000-000000001285")
    }
}

private fun bootstrapMetadataDatabase(
    metadataContainer: PostgreSQLContainer<*>,
    root: File,
) {
    val metaMig = WriteAdmissionContractHarness.META_MIGRATOR_USER
    val metaMigPw = WriteAdmissionContractHarness.META_MIGRATOR_PASSWORD
    val metaRt = WriteAdmissionContractHarness.META_RUNTIME_USER
    val metaRtPw = WriteAdmissionContractHarness.META_RUNTIME_PASSWORD
    val authored = WriteAdmissionContractHarness.AUTHORED_SQL_USER
    val authoredPw = WriteAdmissionContractHarness.AUTHORED_SQL_PASSWORD
    DriverManager.getConnection(metadataContainer.jdbcUrl, metadataContainer.username, metadataContainer.password).use { conn ->
        conn.createStatement().use { stmt ->
            stmt.execute("CREATE ROLE $metaMig LOGIN PASSWORD '$metaMigPw' NOSUPERUSER NOCREATEDB NOCREATEROLE")
            stmt.execute("CREATE ROLE $metaRt LOGIN PASSWORD '$metaRtPw' NOSUPERUSER NOCREATEDB NOCREATEROLE")
            stmt.execute("CREATE ROLE $authored LOGIN PASSWORD '$authoredPw' NOSUPERUSER NOCREATEDB NOCREATEROLE")
            stmt.execute("ALTER DATABASE dp_meta_1285 OWNER TO $metaMig")
            stmt.execute("ALTER SCHEMA public OWNER TO $metaMig")
            stmt.execute("REVOKE ALL ON DATABASE dp_meta_1285 FROM PUBLIC")
            stmt.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
            stmt.execute("GRANT CONNECT ON DATABASE dp_meta_1285 TO $metaMig, $metaRt, $authored")
            stmt.execute("GRANT USAGE ON SCHEMA public TO $metaRt")
        }
    }
    val v72Sql =
        File(root, "modules/app/src/main/resources/db/migration/V72__write_admission.sql")
            .readText()
            .replace("\${runtimeRole}", metaRt)
    DriverManager.getConnection(metadataContainer.jdbcUrl, metaMig, metaMigPw).use { conn ->
        conn.createStatement().use { stmt ->
            stmt.execute("CREATE SCHEMA customer_auth")
            stmt.execute("REVOKE ALL ON SCHEMA customer_auth FROM PUBLIC")
            stmt.execute(v72Sql)
            stmt.execute(
                """
                CREATE TABLE public.test_live_grants (
                    grant_id TEXT PRIMARY KEY,
                    subject_id TEXT NOT NULL,
                    actor_id TEXT NULL,
                    sid UUID NULL,
                    tenant_id TEXT NULL,
                    channel TEXT NOT NULL,
                    resource_id TEXT NOT NULL,
                    grant_revision BIGINT NOT NULL,
                    session_revision BIGINT NULL,
                    context_revision BIGINT NULL,
                    active BOOLEAN NOT NULL DEFAULT TRUE,
                    principal_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    actor_enabled BOOLEAN NOT NULL DEFAULT TRUE,
                    binding_allowed BOOLEAN NOT NULL DEFAULT TRUE,
                    fence_targets_text TEXT NOT NULL
                )
                """.trimIndent(),
            )
            stmt.execute("REVOKE ALL ON TABLE public.test_live_grants FROM PUBLIC")
            stmt.execute("GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.test_live_grants TO $metaRt")
        }
    }
}

private fun bootstrapWriterDatabase(
    container: PostgreSQLContainer<*>,
    installSettlement: Boolean,
) {
    val dbName = container.databaseName
    val writerMig = WriteAdmissionContractHarness.WRITER_MIGRATOR_USER
    val writerMigPw = WriteAdmissionContractHarness.WRITER_MIGRATOR_PASSWORD
    val writerRt = WriteAdmissionContractHarness.WRITER_RUNTIME_USER
    val writerRtPw = WriteAdmissionContractHarness.WRITER_RUNTIME_PASSWORD
    val authored = WriteAdmissionContractHarness.AUTHORED_SQL_USER
    val authoredPw = WriteAdmissionContractHarness.AUTHORED_SQL_PASSWORD
    DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
        conn.createStatement().use { stmt ->
            stmt.execute("CREATE ROLE $writerMig LOGIN PASSWORD '$writerMigPw' NOSUPERUSER NOCREATEDB NOCREATEROLE")
            stmt.execute("CREATE ROLE dp_settlement_runtime NOLOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOINHERIT")
            stmt.execute("CREATE ROLE $writerRt LOGIN PASSWORD '$writerRtPw' NOSUPERUSER NOCREATEDB NOCREATEROLE INHERIT")
            stmt.execute("CREATE ROLE $authored LOGIN PASSWORD '$authoredPw' NOSUPERUSER NOCREATEDB NOCREATEROLE")
            stmt.execute("ALTER DATABASE $dbName OWNER TO $writerMig")
            stmt.execute("ALTER SCHEMA public OWNER TO $writerMig")
            stmt.execute("REVOKE ALL ON DATABASE $dbName FROM PUBLIC")
            stmt.execute("REVOKE CREATE ON SCHEMA public FROM PUBLIC")
            stmt.execute("GRANT CONNECT ON DATABASE $dbName TO $writerMig, $writerRt, $authored")
            stmt.execute("GRANT USAGE ON SCHEMA public TO $writerRt")
            stmt.execute("GRANT dp_settlement_runtime TO $writerRt")
        }
    }
    DriverManager.getConnection(container.jdbcUrl, writerMig, writerMigPw).use { conn ->
        conn.createStatement().use { stmt ->
            if (installSettlement) {
                stmt.execute(WriterSettlementPackage.installSql())
            }
            stmt.execute(
                """
                CREATE TABLE public.app_settings (
                    setting_key TEXT PRIMARY KEY,
                    setting_value TEXT NOT NULL,
                    last_decision_id UUID NOT NULL,
                    updated_by_subject TEXT NOT NULL,
                    updated_by_actor TEXT NULL
                );
                CREATE TABLE public.domain_audit (
                    audit_id UUID PRIMARY KEY,
                    decision_id UUID NOT NULL,
                    receipt_ref UUID NOT NULL,
                    outcome TEXT NOT NULL,
                    subject_id TEXT NOT NULL,
                    actor_id TEXT NULL
                );
                REVOKE ALL ON TABLE public.app_settings, public.domain_audit FROM PUBLIC;
                GRANT SELECT, INSERT, UPDATE ON TABLE public.app_settings TO $writerRt;
                GRANT SELECT, INSERT ON TABLE public.domain_audit TO $writerRt;
                """.trimIndent(),
            )
        }
    }
}

/** Real metadata-backed [LiveWriteAuthority] reading `test_live_grants` over the SAME bound JDBC connection. */
internal class MetadataBackedLiveWriteAuthority(
    private val jdbc: NamedParameterJdbcTemplate,
    private val unavailableFlag: AtomicReference<Boolean>,
    private val onCloseInvalidate: ((UUID, Map<Digest32, Long>, NamedParameterJdbcTemplate) -> Unit)?,
) : LiveWriteAuthority {
    override fun requireCurrent(
        command: WriteAdmissionCommand,
        lockedEpochs: Map<Digest32, Long>,
    ): LiveAuthorityVerdict = evaluate(command.authority)

    override fun requireDisclosureAllowed(
        authority: WriteAuthorityContext,
        decisionId: UUID,
    ): LiveAuthorityVerdict = evaluate(authority)

    override fun invalidateOnClose(
        transitionId: UUID,
        advancedEpochs: Map<Digest32, Long>,
    ) {
        onCloseInvalidate?.invoke(transitionId, advancedEpochs, jdbc)
    }

    private fun evaluate(auth: WriteAuthorityContext): LiveAuthorityVerdict {
        if (unavailableFlag.get()) return LiveAuthorityVerdict.Unavailable("authority_unavailable")
        val rows =
            jdbc.query(
                "SELECT * FROM test_live_grants WHERE grant_id = :grantId",
                mapOf("grantId" to auth.roleId),
            ) { rs, _ ->
                GrantRow(
                    subjectId = rs.getString("subject_id"),
                    actorId = rs.getString("actor_id"),
                    sid = rs.getObject("sid", UUID::class.java),
                    tenantId = rs.getString("tenant_id"),
                    channel = rs.getString("channel"),
                    resourceId = rs.getString("resource_id"),
                    grantRevision = rs.getLong("grant_revision"),
                    sessionRevision = rs.getObject("session_revision")?.let { (it as Number).toLong() },
                    contextRevision = rs.getObject("context_revision")?.let { (it as Number).toLong() },
                    active = rs.getBoolean("active"),
                    principalEnabled = rs.getBoolean("principal_enabled"),
                    actorEnabled = rs.getBoolean("actor_enabled"),
                    bindingAllowed = rs.getBoolean("binding_allowed"),
                    fenceTargets = parseTargets(rs.getString("fence_targets_text")),
                )
            }
        val row = rows.singleOrNull() ?: return LiveAuthorityVerdict.Denied("grant_missing")
        return evaluateRow(auth, row)
    }

    private fun evaluateRow(
        auth: WriteAuthorityContext,
        row: GrantRow,
    ): LiveAuthorityVerdict =
        checkIdentityAndFlags(auth, row)
            ?: checkContextAndRevisions(auth, row)
            ?: LiveAuthorityVerdict.Current(row.fenceTargets)

    private fun checkIdentityAndFlags(
        auth: WriteAuthorityContext,
        row: GrantRow,
    ): LiveAuthorityVerdict? =
        when {
            !row.active || !row.principalEnabled || !row.bindingAllowed -> LiveAuthorityVerdict.Denied("grant_inactive")
            auth.acting && !row.actorEnabled -> LiveAuthorityVerdict.Denied("actor_disabled")
            row.subjectId != auth.subjectId || row.actorId != auth.actorId -> LiveAuthorityVerdict.Denied("identity_mismatch")
            else -> null
        }

    private fun checkContextAndRevisions(
        auth: WriteAuthorityContext,
        row: GrantRow,
    ): LiveAuthorityVerdict? {
        val contextDiff =
            row.sid != auth.sid ||
                row.tenantId != auth.tenantId ||
                row.channel != auth.channel.wire ||
                row.resourceId != auth.resourceId
        val revisionDiff =
            row.grantRevision != auth.grantRevision ||
                row.sessionRevision != auth.sessionRevision ||
                row.contextRevision != auth.contextRevision
        return when {
            contextDiff -> LiveAuthorityVerdict.Stale("context_mismatch")
            revisionDiff -> LiveAuthorityVerdict.Stale("revision_mismatch")
            else -> null
        }
    }

    private fun parseTargets(text: String): Set<FenceTarget> =
        text
            .lines()
            .filter { it.isNotBlank() }
            .map { line ->
                val parts = line.split("|")
                val dim = FenceDimension.entries.first { it.wire == parts[1] }
                FenceTarget(parts[0], dim, parts[2].split(","))
            }.toSet()

    private data class GrantRow(
        val subjectId: String,
        val actorId: String?,
        val sid: UUID?,
        val tenantId: String?,
        val channel: String,
        val resourceId: String,
        val grantRevision: Long,
        val sessionRevision: Long?,
        val contextRevision: Long?,
        val active: Boolean,
        val principalEnabled: Boolean,
        val actorEnabled: Boolean,
        val bindingAllowed: Boolean,
        val fenceTargets: Set<FenceTarget>,
    )
}
