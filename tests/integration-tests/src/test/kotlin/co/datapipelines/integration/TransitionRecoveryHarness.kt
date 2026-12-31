package co.datapipelines.integration

import co.datapipelines.application.admission.SettledWriteTestFixture
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriterFixtureControls
import co.datapipelines.application.admission.WriterHandoffBarrier
import co.datapipelines.application.transition.RestoreHoldListener
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.application.transition.WriteRecoveryLimits
import co.datapipelines.application.transition.WriteRecoverySpec
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.EligibilityEvidence
import co.datapipelines.authorization.EligibilityVerdict
import co.datapipelines.authorization.IssuanceGrant
import co.datapipelines.authorization.ReductionBinding
import co.datapipelines.authorization.ReductionScopeResolution
import co.datapipelines.authorization.ResolvedTargetScope
import co.datapipelines.authorization.TargetApplyOutcome
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.TransitionTargetApplier
import co.datapipelines.authorization.TransitionTargetResolver
import co.datapipelines.authorization.TransitionView
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionRecord
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference

/**
 * #1286's live harness: #1285's two-database harness (separate metadata and writer PostgreSQL 16 instances, separate
 * runtime and migrator logins) with V73 applied by the metadata migrator, one recovery "instance" per
 * [TransitionInstance] (its own Spring proxy, admission store, verified writer and worker), and controlled
 * eligibility, target and issuance adapters (#1300, #1294/#1298 and #1239 own the real ones).
 */
internal class TransitionRecoveryHarness : AutoCloseable {
    val base = WriteAdmissionContractHarness()
    val eligibility = LiveEligibility(::databaseNow)
    val issuance = LiveIssuance()

    init {
        val v73 =
            File(repoRoot(), "modules/app/src/main/resources/db/migration/V73__write_recovery.sql")
                .readText()
                .replace("\${runtimeRole}", WriteAdmissionContractHarness.META_RUNTIME_USER)
        migrator().use { conn ->
            conn.createStatement().use {
                it.execute(v73)
                it.execute(
                    """
                    CREATE TABLE IF NOT EXISTS public.test_target_scopes (
                        target_key  TEXT NOT NULL,
                        scope_kind  TEXT NOT NULL,
                        namespace   TEXT NOT NULL,
                        scope_value TEXT NOT NULL DEFAULT '',
                        PRIMARY KEY (target_key, scope_kind, namespace, scope_value)
                    )
                    """.trimIndent(),
                )
                it.execute(
                    "GRANT SELECT, INSERT, UPDATE, DELETE ON TABLE public.test_target_scopes TO " +
                        WriteAdmissionContractHarness.META_RUNTIME_USER,
                )
            }
        }
    }

    override fun close() {
        base.close()
    }

    fun migrator(): Connection =
        DriverManager.getConnection(
            base.metadataContainer.jdbcUrl,
            WriteAdmissionContractHarness.META_MIGRATOR_USER,
            WriteAdmissionContractHarness.META_MIGRATOR_PASSWORD,
        )

    /** One statement over every table both #1285 and #1286 write: the foreign keys require them together. */
    fun reset() {
        base.metadataAdminConnection().use { conn ->
            conn.createStatement().use {
                it.execute(
                    "TRUNCATE TABLE test_target_scopes, write_hold_permits, write_restore_holds, write_recovery_work, " +
                        "write_transition_decisions, write_transition_fences, write_transitions, " +
                        "write_admission_fences, write_admissions, write_fences, test_live_grants",
                )
            }
        }
        listOf(base.writerContainer, base.altWriterContainer).forEach { container ->
            DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use { conn ->
                conn.createStatement().use {
                    it.execute("TRUNCATE TABLE domain_audit, app_settings")
                    it.execute("TRUNCATE TABLE dp_settlement.receipts")
                }
            }
        }
        base.leaseCounter.set(0)
        eligibility.eligible = true
        issuance.grants.clear()
    }

    /** Ends every other backend on both databases: what a restart of both stores does to the instances' connections. */
    fun dropAllConnections() {
        listOf(base.metadataAdminConnection(), base.writerAdminConnection()).forEach { admin ->
            admin.use { conn ->
                conn.createStatement().use {
                    it
                        .executeQuery(
                            "SELECT count(pg_catalog.pg_terminate_backend(pid)) FROM pg_catalog.pg_stat_activity " +
                                "WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid()",
                        ).close()
                }
            }
        }
    }

    fun seedDefaultGrant(sid: UUID = WriteAdmissionContractHarness.DEFAULT_SESSION_ID) {
        base.seedLiveGrant(grantId = "grant-1", subjectId = "user-1", sessionId = sid, fenceTargets = base.defaultFences(sessionId = sid))
        seedBindingScope(
            NAMESPACE,
            ReductionBinding("grant-1", "settings.update", "settings:general", 1),
            ResolvedTargetScope.Tenant(NAMESPACE, "tenant-1"),
        )
    }

    fun seedAuthorityScope(
        closure: ClosureScope.Authority,
        vararg scopes: ResolvedTargetScope,
    ) {
        val key = LiveTargetScopeResolver.authorityKey(closure)
        base.metadataAdminConnection().use { conn ->
            conn.prepareStatement("DELETE FROM public.test_target_scopes WHERE target_key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeUpdate()
            }
            scopes.forEach { scope -> insertTargetScope(conn, key, scope) }
        }
    }

    fun seedBindingScope(
        namespace: String,
        binding: ReductionBinding,
        scope: ResolvedTargetScope,
    ) {
        val key = LiveTargetScopeResolver.bindingKey(namespace, binding)
        base.metadataAdminConnection().use { conn ->
            conn.prepareStatement("DELETE FROM public.test_target_scopes WHERE target_key = ?").use { ps ->
                ps.setString(1, key)
                ps.executeUpdate()
            }
            insertTargetScope(conn, key, scope)
        }
    }

    private fun insertTargetScope(
        conn: Connection,
        key: String,
        scope: ResolvedTargetScope,
    ) {
        val (kind, ns, value) = LiveTargetScopeResolver.encode(scope)
        conn
            .prepareStatement(
                "INSERT INTO public.test_target_scopes (target_key, scope_kind, namespace, scope_value) VALUES (?, ?, ?, ?) " +
                    "ON CONFLICT DO NOTHING",
            ).use { ps ->
                ps.setString(1, key)
                ps.setString(2, kind)
                ps.setString(3, ns)
                ps.setString(4, value)
                ps.executeUpdate()
            }
    }

    /** Creates an unrelated second writer fixture on `altWriterContainer` governed by [instance]'s durable hold gate. */
    fun createAltWriter(
        instance: TransitionInstance,
        datasourceId: String = ALT_DATASOURCE_ID,
    ): SettledWriteTestFixture =
        base
            .createWriterFixture(
                spring = instance.spring,
                targetContainer = base.altWriterContainer,
                datasourceId = datasourceId,
                registrationName = "writer_alt_pg",
            ).also { alt -> instance.assembly.holds.govern(alt.settlement) }

    fun countAltWriterTable(
        table: String,
        where: String = "TRUE",
    ): Long =
        DriverManager
            .getConnection(base.altWriterContainer.jdbcUrl, base.altWriterContainer.username, base.altWriterContainer.password)
            .use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT COUNT(*) FROM $table WHERE $where").use { rs ->
                        rs.next()
                        rs.getLong(1)
                    }
                }
            }

    /** A fresh application instance over the same stores: proxy, admission store, writer and recovery worker. */
    fun instance(
        writerControls: WriterFixtureControls = WriterFixtureControls(),
        loseCommitAck: Boolean = false,
        limits: WriteRecoveryLimits = WriteRecoveryLimits(),
        holdListener: ((SettledWriteTestFixture) -> RestoreHoldListener)? = null,
        admissionHook: WriteAdmissionHook? = null,
        onCloseInvalidate: (
            (
                UUID,
                Map<Digest32, Long>,
                NamedParameterJdbcTemplate,
            ) -> Unit
        )? = null,
        isolatedWorkerPool: Boolean = true,
        onTargetScopeResolve: (Boolean) -> Unit = {},
        barrier: WriterHandoffBarrier = WriterHandoffBarrier.NOOP,
    ): TransitionInstance {
        val hookRef = AtomicReference<WriteAdmissionHook>()
        val spring =
            base.createApplicationContext(
                hook = { record ->
                    (admissionHook ?: WriteAdmissionHook.NOOP).onAdmitted(record).also { hookRef.get().onAdmitted(record) }
                },
                onCloseInvalidate = onCloseInvalidate,
            )
        hookRef.set(WriteRecoveryAssembly.enqueueHook(spring.runtimeFactory))
        val writer = base.createWriterFixture(spring, loseCommitAck = loseCommitAck, controls = writerControls, barrier = barrier)
        val pool = if (isolatedWorkerPool) workerPool() else null
        val assembly =
            WriteRecoveryAssembly.create(
                WriteRecoverySpec(
                    runtimeFactory = spring.runtimeFactory,
                    admissionStore = spring.store,
                    metadataTransactionManager =
                        spring.context.getBean(
                            "metadataTransactionManager",
                            PlatformTransactionManager::class.java,
                        ),
                    settlement = writer.settlement,
                    eligibility = eligibility,
                    targetResolver = LiveTargetScopeResolver(spring.jdbc, onTargetScopeResolve),
                    applier = LiveApplier,
                    issuance = issuance,
                    holdListener = holdListener?.invoke(writer),
                    limits = limits,
                    workerDataSource = pool,
                ),
            )
        return TransitionInstance(spring, writer, assembly, pool)
    }

    /**
     * The worker's own metadata pool: the V70 runtime login, isolated from request pools, at most four connections and a
     * two-second checkout bound.
     */
    fun workerPool(): HikariDataSource =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = base.metadataContainer.jdbcUrl
                username = WriteAdmissionContractHarness.META_RUNTIME_USER
                password = WriteAdmissionContractHarness.META_RUNTIME_PASSWORD
                maximumPoolSize = WORKER_POOL_SIZE
                connectionTimeout = WORKER_CHECKOUT_MS
                poolName = "dp-write-recovery-test"
            },
        )

    fun browser(
        sid: UUID = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
        revision: Long = 1,
    ) = VerifiedTransitionContext(
        TransitionAudience.BUSINESS,
        WriteCallerKind.HUMAN,
        "user-1",
        "app-client-1",
        "user-1",
        null,
        sid,
        NAMESPACE,
        WriteScopeKind.TENANT,
        "tenant-1",
        null,
        "tenant-1",
        revision,
        ORIGINAL_PROOF,
    )

    fun switch(
        retryId: String,
        sid: UUID = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
        expected: Long = 1,
    ) = TransitionCommand(
        TransitionAction.CONTEXT_SWITCH,
        retryId,
        ClosureScope.Session(sid),
        expected,
        "tenant-2",
        TransitionPins("tenant-1", expected, targetId = "tenant-2", targetRevision = 1, grantPins = listOf("grant-1")),
    )

    fun logout(
        retryId: String,
        sid: UUID = WriteAdmissionContractHarness.DEFAULT_SESSION_ID,
    ) = TransitionCommand(TransitionAction.LOGOUT, retryId, ClosureScope.Session(sid), 1, "session:$sid", TransitionPins("tenant-1", 1))

    fun admin() =
        browser().copy(
            subjectId = "admin-1",
            callerId = "admin-1",
            sid = ADMIN_SESSION_ID,
            scope = WriteScopeKind.BUSINESS,
            tenantId = null,
            activeTargetRef = "graph:7",
        )

    fun reduction(
        retryId: String,
        vararg bindings: ReductionBinding,
    ) = TransitionCommand(
        TransitionAction.ACCESS_REDUCTION,
        retryId,
        ClosureScope.Reduction(bindings.toSet()),
        1,
        "graph:8",
        TransitionPins(
            "graph:7",
            1,
            targetRevision = 8,
            grantPins = listOf("grant-1"),
            operationPins = listOf("settings.update"),
            approvalId = "ap-1",
        ),
    )

    /** The metadata primary's clock: evidence is judged on it, so evidence is stamped with it. */
    fun databaseNow(): Instant =
        base.metadataAdminConnection().use { conn ->
            conn.createStatement().executeQuery("SELECT clock_timestamp()").use { rs ->
                rs.next()
                rs.getObject(1, OffsetDateTime::class.java).toInstant()
            }
        }

    fun metadataCount(
        table: String,
        where: String = "TRUE",
    ): Long = base.countMetadataTable(table, where)

    fun expediteAll() {
        base.metadataAdminConnection().use { conn ->
            conn.createStatement().use {
                it.executeUpdate(
                    "UPDATE write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'",
                )
            }
        }
    }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir) { "Repository root not found" }
    }

    /** Controlled domain eligibility (#1300 owns the live hook): eligible unless the test says otherwise. */
    class LiveEligibility(
        clock: () -> Instant,
    ) : TransitionEligibility {
        private val clock: () -> Instant = clock

        @Volatile var eligible = true

        override fun gather(
            transition: TransitionView,
            deadline: Instant,
        ): EligibilityEvidence = EligibilityEvidence.Observed(clock(), eligible, if (eligible) "eligible" else "relationship_expired")

        override fun recheck(
            transition: TransitionView,
            evidence: EligibilityEvidence,
            lockedEpochs: Map<Digest32, Long>,
            now: Instant,
        ): EligibilityVerdict = if (eligible) EligibilityVerdict.Eligible else EligibilityVerdict.Changed("eligibility_changed")
    }

    /** Controlled target applier: a switch keeps its session; nothing else reopens. */
    object LiveApplier : TransitionTargetApplier {
        override fun apply(
            transition: TransitionView,
            lockedEpochs: Map<Digest32, Long>,
        ): TargetApplyOutcome =
            TargetApplyOutcome.Applied(
                reopen =
                    if (transition.action == TransitionAction.CONTEXT_SWITCH) {
                        setOf(WriteFenceTargets.session(transition.namespace, requireNotNull(transition.sid)))
                    } else {
                        emptySet()
                    },
            )
    }

    class LiveIssuance : CredentialIssuance {
        val grants = CopyOnWriteArrayList<IssuanceGrant>()

        override fun authorize(transition: TransitionView): IssuanceGrant =
            IssuanceGrant(transition.transitionId, transition.pendingRevision, UUID.randomUUID()).also { grants += it }
    }

    companion object {
        /** The namespace of [WriteAdmissionContractHarness.defaultFences]. */
        const val NAMESPACE = "business:1"
        const val ALT_DATASOURCE_ID = "ds-writer-alt-1286"
        val ADMIN_SESSION_ID: UUID = UUID.fromString("40000000-0000-4000-8000-000000009999")
        const val WORKER_POOL_SIZE = 4
        const val WORKER_CHECKOUT_MS = 2_000L
        val ORIGINAL_PROOF: Digest32 = Digest32.of(ByteArray(32) { 0x33 })
    }
}

/** Metadata-table-driven [TransitionTargetResolver] over `public.test_target_scopes` on the active connection. */
internal class LiveTargetScopeResolver(
    private val jdbc: NamedParameterJdbcTemplate,
    private val onResolve: (Boolean) -> Unit,
) : TransitionTargetResolver {
    override fun resolveAuthority(
        authority: ClosureScope.Authority,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): AuthorityScopeResolution {
        onResolve(underFenceLocks)
        val scopes = queryScopes(authorityKey(authority), underFenceLocks)
        return if (scopes.isEmpty()) {
            AuthorityScopeResolution.Unverified("target_not_found")
        } else {
            AuthorityScopeResolution.Resolved(scopes)
        }
    }

    override fun resolveReduction(
        reduction: ClosureScope.Reduction,
        context: VerifiedTransitionContext,
        underFenceLocks: Boolean,
    ): ReductionScopeResolution {
        onResolve(underFenceLocks)
        val resolved = LinkedHashMap<ReductionBinding, ResolvedTargetScope>()
        for (binding in reduction.bindings) {
            val scopes = queryScopes(bindingKey(context.namespace, binding), underFenceLocks)
            if (scopes.size != 1) return ReductionScopeResolution.Unverified("binding_scope_unverified")
            resolved[binding] = scopes.single()
        }
        return ReductionScopeResolution.Resolved(resolved)
    }

    private fun queryScopes(
        targetKey: String,
        underFenceLocks: Boolean,
    ): Set<ResolvedTargetScope> {
        val lock = if (underFenceLocks) " FOR SHARE" else ""
        return jdbc
            .query(
                "SELECT scope_kind, namespace, scope_value FROM public.test_target_scopes WHERE target_key = :key$lock",
                mapOf("key" to targetKey),
            ) { rs, _ -> decode(rs.getString("scope_kind"), rs.getString("namespace"), rs.getString("scope_value")) }
            .toSet()
    }

    companion object {
        fun authorityKey(closure: ClosureScope.Authority): String =
            "authority:${closure.namespace}|${closure.kind.wire}|${closure.closed().id}"

        fun bindingKey(
            namespace: String,
            binding: ReductionBinding,
        ): String = "binding:$namespace|${binding.grantId}|${binding.operationId}|${binding.resourceId}"

        fun encode(scope: ResolvedTargetScope): Triple<String, String, String> =
            when (scope) {
                ResolvedTargetScope.SystemInstance -> Triple("system_instance", "system", "")
                is ResolvedTargetScope.SharedUpstream -> Triple("shared_upstream", "shared", scope.providerId)
                is ResolvedTargetScope.SharedEntryApproval -> Triple("shared_entry_approval", "shared", scope.approvalId)
                is ResolvedTargetScope.Workspace -> Triple("workspace", "system", scope.workspaceId)
                is ResolvedTargetScope.BusinessWide -> Triple("business_wide", scope.namespace, "")
                is ResolvedTargetScope.Tenant -> Triple("tenant", scope.namespace, scope.tenantId)
            }

        private fun decode(
            kind: String,
            namespace: String,
            value: String,
        ): ResolvedTargetScope =
            when (kind) {
                "system_instance" -> ResolvedTargetScope.SystemInstance
                "shared_upstream" -> ResolvedTargetScope.SharedUpstream(value)
                "shared_entry_approval" -> ResolvedTargetScope.SharedEntryApproval(value)
                "workspace" -> ResolvedTargetScope.Workspace(value)
                "business_wide" -> ResolvedTargetScope.BusinessWide(namespace)
                "tenant" -> ResolvedTargetScope.Tenant(namespace, value)
                else -> error("Unsupported scope kind: $kind")
            }
    }
}

/** One application instance; closing it is a process that stopped. */
internal class TransitionInstance(
    spring: WriteAdmissionContractHarness.SpringHarness,
    writer: SettledWriteTestFixture,
    assembly: WriteRecoveryAssembly,
    pool: HikariDataSource?,
) : AutoCloseable {
    val spring: WriteAdmissionContractHarness.SpringHarness = spring
    val writer: SettledWriteTestFixture = writer
    val assembly: WriteRecoveryAssembly = assembly
    private val pool: HikariDataSource? = pool
    val transitions get() = assembly.transitions
    val runtime get() = assembly.runtime

    override fun close() {
        assembly.close()
        pool?.close()
        writer.close()
        spring.close()
    }

    fun record(decisionId: UUID): WriteAdmissionRecord? = spring.store.findAdmission(decisionId)
}
