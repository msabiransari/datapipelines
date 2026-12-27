package co.datapipelines.application.business

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.ShippedMigrations
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.application.admission.WriteAdmissionDigests
import co.datapipelines.application.admission.WriteAdmissionHook
import co.datapipelines.application.admission.WriteAdmissionRepository
import co.datapipelines.application.admission.WriteAdmissionRuntimeFactory
import co.datapipelines.application.admission.WriteAdmissionStore
import co.datapipelines.application.admission.WriterSettlementVerifier
import co.datapipelines.application.authority.AssembledAuthority
import co.datapipelines.application.authority.AuthorityFenceGate
import co.datapipelines.application.authority.AuthorityTransitionAdapters
import co.datapipelines.application.authority.AuthorityTransitionRuntime
import co.datapipelines.application.authority.AuthorityTransitionSpec
import co.datapipelines.application.authority.BusinessRegistryRepositories
import co.datapipelines.application.directory.SharedLoginDirectoryCoordinator
import co.datapipelines.application.transition.WriteRecoveryAssembly
import co.datapipelines.application.transition.WriteRecoverySpec
import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.SharedLoginDirectoryRepository
import co.datapipelines.auth.business.AttemptVerificationResult
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessDomainReceiptVerifier
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityAttemptVerifier
import co.datapipelines.auth.business.BusinessIdentityLinkAttemptRow
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.auth.business.DomainReceiptVerificationResult
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessControlledAuthority
import co.datapipelines.authorization.BusinessControlledAuthorityAnswer
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.CredentialIssuance
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionEligibility
import co.datapipelines.authorization.TransitionService
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriterLookupOutcome
import co.datapipelines.authorization.WriterSettlement
import co.datapipelines.authorization.WriterSettlementOutcome
import com.fasterxml.jackson.databind.ObjectMapper
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import org.springframework.aop.framework.ProxyFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.TransactionManager
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource
import org.springframework.transaction.interceptor.TransactionInterceptor
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.sql.DriverManager
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The controlled authority a test sets by hand. A kind nobody was given answers unavailable, as in production; once a
 * kind is configured it is held by exactly the principals it was given to.
 */
internal class TestControlledAuthority : BusinessControlledAuthority {
    private val holders = ConcurrentHashMap<BusinessControlledAuthorityKind, Set<UUID>>()

    fun configure(
        kind: BusinessControlledAuthorityKind,
        vararg principals: UUID,
    ) {
        holders[kind] = principals.toSet()
    }

    fun give(
        kind: BusinessControlledAuthorityKind,
        principal: UUID,
    ) {
        holders.merge(kind, setOf(principal)) { held, more -> held + more }
    }

    fun clear() = holders.clear()

    override fun check(
        kind: BusinessControlledAuthorityKind,
        principalId: UUID,
        scope: BusinessScope,
    ): BusinessControlledAuthorityAnswer {
        val held = holders[kind] ?: return BusinessControlledAuthority.FAIL_CLOSED.check(kind, principalId, scope)
        return if (principalId in held) BusinessControlledAuthorityAnswer.Held else BusinessControlledAuthorityAnswer.NotHeld
    }
}

/** A writer database with nothing in it: a decision it never saw is cancelled for good when the worker settles it. */
private object EmptyWriter : WriterSettlement {
    override fun settle(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterSettlementOutcome = WriterSettlementOutcome.Cancelled

    override fun lookup(
        decisionId: UUID,
        commandDigest: Digest32,
        datasourceId: String,
        deadline: Instant,
    ): WriterLookupOutcome = WriterLookupOutcome.NotFound
}

/** One assembly whose store admits writes under OAuth grants, once their authority is bound to [adapters]. */
internal class OauthWriteAssembly(
    val adapters: AuthorityTransitionAdapters,
    val factory: WriteAdmissionRuntimeFactory,
    val store: WriteAdmissionStore,
    val recovery: WriteRecoveryAssembly,
)

/**
 * The Business metadata runtime over a real PostgreSQL 16 scratch database with the two shipped logins (#1292): real
 * repositories, the real admission store and the real transition service behind Spring transaction proxies. Only what
 * later lanes own is set by the test: domain occupancy, controlled authority, the selected assignment, the writer.
 */
internal class BusinessTestBed private constructor(
    private val scratch: SharedPostgres.ScratchRef,
) {
    /** Owns the schema: for planting states no port can produce, and for reading rows. */
    val migrator = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))

    /** Autocommit, and the administrator's: it sees the wait state of every login. */
    val observer = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, scratch.username, scratch.password))
    val dataSource = RecordingDataSource(runtimePool())
    val transactionManager = DataSourceTransactionManager(dataSource)
    private val jdbc = JdbcTemplate(dataSource)
    private val customRoles = BusinessCustomRoleRepository(jdbc)
    val repositories =
        BusinessRepositories(
            installation = BusinessInstallationRepository(jdbc),
            identity = BusinessIdentityRepository(jdbc),
            customRoles = customRoles,
            definitions = BusinessDefinitionRepository(jdbc, customRoles),
            grants = BusinessGrantRepository(jdbc),
        )
    val controlled = TestControlledAuthority()

    @Volatile var occupancy: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED

    /** The assignment each write relies on, by its operation id. */
    val selectedAssignments = ConcurrentHashMap<String, BusinessWriteAssignments>()

    val authProviders = AuthProviderRepository(jdbc, ObjectMapper())
    val sharedDirectoryRepository = SharedLoginDirectoryRepository(jdbc, ObjectMapper())
    val sharedDirectory = SharedLoginDirectoryCoordinator(sharedDirectoryRepository, transactionManager)

    /** Test-only isolated attempt verifier; never packaged in main sources (#1337). */
    val attemptVerifier = TestBusinessIdentityAttemptVerifier()

    /** Test-only isolated domain receipt verifier; never packaged in main sources (#1337). */
    val domainReceiptVerifier = TestBusinessDomainReceiptVerifier()

    val enrollment: BusinessIdentityEnrollmentService get() = runtime.enrollment

    val digests = WriteAdmissionDigests(ByteArray(Digest32.BYTE_LENGTH) { (it + 1).toByte() })
    lateinit var admissionStore: WriteAdmissionStore
        private set
    lateinit var recovery: WriteRecoveryAssembly
        private set
    private val named = NamedParameterJdbcTemplate(dataSource)

    /** The one transition façade, in the form a verified runtime supplies (#1293 R2-D3). */
    val authority: AuthorityTransitionRuntime =
        AuthorityTransitionRuntime.active(
            AuthorityTransitionSpec(
                systemRepository = authProviders,
                business = BusinessRegistryRepositories(repositories.installation, repositories.identity),
                metadataJdbc = named,
                digests = digests,
                assemble = ::transitionsOver,
            ),
        )
    val runtime: BusinessMetadataRuntime = BusinessMetadataRuntime.create(spec(authority.fences, authority::businessTransitions))

    /** The façade in the form production declares today: no transition service, fences read and never opened. */
    val inactiveAuthority: AuthorityTransitionRuntime = AuthorityTransitionRuntime.inactive(WriteAdmissionRepository(named), digests)

    /** The same rows behind the form production has today. */
    val withoutTransitions: BusinessMetadataRuntime = BusinessMetadataRuntime.create(spec(inactiveAuthority.fences, null))

    val operators =
        BusinessOperatorFacade(
            BusinessSetupService(
                repositories.installation,
                repositories.identity,
                repositories.grants,
                sharedLoginDirectory = sharedDirectory,
            ),
            repositories.installation,
            transactionManager,
        )

    /** Admits a write after creating the fences it needs, as the owner of each authority would have done. */
    fun admit(command: WriteAdmissionCommand): WriteAdmissionOutcome {
        admissionStore.provisionFences(command.fenceTargets.map(digests::fenceKey))
        return admissionStore.admit(command)
    }

    private fun spec(
        fences: AuthorityFenceGate,
        transitions: ((BusinessTransitionAdapters) -> TransitionService)?,
        scopeObserver: BusinessAssignmentScopeObserver? = null,
        evidenceProvider: BusinessAssignmentEvidenceProvider? = null,
    ) = BusinessMetadataSpec(
        repositories = repositories,
        metadataTransactionManager = transactionManager,
        fences = fences,
        domainOccupancy = { occupancy.checkNonDefaultTenants(it) },
        controlledAuthority = controlled,
        assignments = { selectedAssignments[it.operationId] },
        transitions = transitions,
        sharedLoginDirectory = sharedDirectory,
        providerRepository = authProviders,
        attemptVerifier = attemptVerifier,
        receiptVerifier = domainReceiptVerifier,
        assignmentScopeObserver = scopeObserver,
        assignmentEvidenceProvider = evidenceProvider,
    )

    private fun transitionsOver(adapters: AuthorityTransitionAdapters): AssembledAuthority {
        val (assembled, store) = recoveryOver(adapters, adapters.eligibility)
        admissionStore = store
        recovery = assembled
        return AssembledAuthority(assembled.transitions, store)
    }

    /** Another active assembly over the same primary, with separately pinned Business recovery observations. */
    fun withAssignmentRecovery(
        scopeObserver: BusinessAssignmentScopeObserver,
        evidenceProvider: BusinessAssignmentEvidenceProvider,
        block: (BusinessMetadataRuntime, WriteRecoveryAssembly) -> Unit,
    ) {
        lateinit var assembly: WriteRecoveryAssembly
        val separate =
            AuthorityTransitionRuntime.active(
                AuthorityTransitionSpec(
                    authProviders,
                    BusinessRegistryRepositories(repositories.installation, repositories.identity),
                    named,
                    digests,
                ) { adapters ->
                    val (built, store) = recoveryOver(adapters, adapters.eligibility)
                    assembly = built
                    AssembledAuthority(built.transitions, store)
                },
            )
        val runtime = BusinessMetadataRuntime.create(spec(separate.fences, separate::businessTransitions, scopeObserver, evidenceProvider))
        assembly.use { block(runtime, it) }
    }

    /** A separate System-only assembly for exercising the transition service's terminal answers. */
    fun withSystemAuthority(
        eligibility: (TransitionEligibility) -> TransitionEligibility,
        decorate: (TransitionService) -> TransitionService = { it },
        block: (AuthorityTransitionRuntime) -> Unit,
    ) {
        lateinit var assembly: WriteRecoveryAssembly
        val runtime =
            AuthorityTransitionRuntime.active(
                AuthorityTransitionSpec(AuthProviderRepository(jdbc, ObjectMapper()), null, named, digests) { adapters ->
                    val (built, store) = recoveryOver(adapters, eligibility(adapters.eligibility))
                    assembly = built
                    AssembledAuthority(decorate(built.transitions), store)
                },
            )
        assembly.use { block(runtime) }
    }

    /**
     * Another active assembly over the same primary, with real registry and Business routes, whose store also runs the hook
     * [provenance] makes for its factory (#1239 §A.4). The block binds the authority of OAuth writes.
     */
    fun withOauthWrites(
        provenance: (WriteAdmissionRuntimeFactory) -> WriteAdmissionHook,
        issuance: CredentialIssuance = NO_ISSUANCE,
        block: (OauthWriteAssembly) -> Unit,
    ) {
        lateinit var built: OauthWriteAssembly
        val factory = factory()
        val separate =
            AuthorityTransitionRuntime.active(
                AuthorityTransitionSpec(
                    authProviders,
                    BusinessRegistryRepositories(repositories.installation, repositories.identity),
                    named,
                    digests,
                ) { adapters ->
                    val (assembly, store) = recoveryOver(adapters, adapters.eligibility, provenance(factory), issuance)
                    built = OauthWriteAssembly(adapters, factory, store, assembly)
                    AssembledAuthority(assembly.transitions, store)
                },
            )
        BusinessMetadataRuntime.create(spec(separate.fences, separate::businessTransitions))
        built.recovery.use { block(built) }
    }

    private fun factory() = WriteAdmissionRuntimeFactory(named, digests, WriteAdmissionRepository(named), WriterSettlementVerifier())

    private fun recoveryOver(
        adapters: AuthorityTransitionAdapters,
        eligibility: TransitionEligibility,
        extraHook: WriteAdmissionHook = WriteAdmissionHook.NOOP,
        issuance: CredentialIssuance = NO_ISSUANCE,
    ): Pair<WriteRecoveryAssembly, WriteAdmissionStore> {
        val factory = factory()
        val hook = WriteRecoveryAssembly.enqueueHook(factory).then(extraHook)
        val store = proxied(WriteAdmissionStore(factory.repository, digests, adapters.liveAuthority, Clock.systemUTC(), hook))
        val assembly =
            WriteRecoveryAssembly.create(
                WriteRecoverySpec(
                    runtimeFactory = factory,
                    admissionStore = store,
                    metadataTransactionManager = transactionManager,
                    settlement = EmptyWriter,
                    eligibility = eligibility,
                    targetResolver = adapters.targetResolver,
                    applier = adapters.applier,
                    issuance = issuance,
                    businessHoldRecovery = adapters::businessHoldRecovery,
                ),
            )
        return assembly to store
    }

    /** Spring's own class proxy with its transaction interceptor, as `@EnableTransactionManagement` would make it. */
    private fun proxied(store: WriteAdmissionStore): WriteAdmissionStore {
        val manager: TransactionManager = transactionManager
        val factory = ProxyFactory(store)
        factory.isProxyTargetClass = true
        factory.addAdvice(TransactionInterceptor(manager, AnnotationTransactionAttributeSource()))
        return factory.proxy as WriteAdmissionStore
    }

    private fun runtimePool() =
        HikariDataSource(
            HikariConfig().apply {
                jdbcUrl = scratch.jdbcUrl
                username = MetadataLogins.RUNTIME
                password = scratch.password
                maximumPoolSize = POOL_SIZE
                minimumIdle = 0
                poolName = "business-test-bed"
            },
        )

    /** A connection of its own, for holding a lock that a command then waits for. */
    fun migratorConnection(): Connection = DriverManager.getConnection(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password)

    /** Reconstructs the migration's inventory in tests of the enabled runtime. */
    fun markLegacyAssignments(vararg assignmentIds: UUID) {
        val ownerTransactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(migrator.dataSource)))
        ownerTransactions.executeWithoutResult {
            migrator.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold DEFERRED")
            assignmentIds.forEach { id ->
                migrator.update(
                    """
                    INSERT INTO business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase)
                    SELECT id, principal_id, tenant_id, phase
                      FROM business_auth.assignments CROSS JOIN (VALUES ('active'), ('ended')) phases (phase)
                     WHERE id = ?
                    """,
                    id,
                )
                migrator.update("UPDATE business_auth.assignments SET hold_assignment_id = id WHERE id = ?", id)
            }
        }
    }

    fun backendPid(connection: Connection): Int =
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT pg_backend_pid()").use { rows -> if (rows.next()) rows.getInt(1) else 0 }
        }

    /** Returns once another backend waits for a lock that [blockerPid] holds, as an independent observer sees it. */
    fun awaitBlockedBy(blockerPid: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(BLOCK_WAIT_SECONDS).toNanos()
        while (blockedBy(blockerPid) == 0) {
            check(System.nanoTime() < deadline) { "No backend waits for $blockerPid" }
            Thread.sleep(OBSERVER_PAUSE_MS)
        }
    }

    /** Returns once at least [count] backends of this database wait for a lock, as an independent observer sees it. */
    fun awaitLockWaiters(count: Int) {
        val deadline = System.nanoTime() + Duration.ofSeconds(BLOCK_WAIT_SECONDS).toNanos()
        while (lockWaiters() < count) {
            check(System.nanoTime() < deadline) { "Fewer than $count backends wait for a lock" }
            Thread.sleep(OBSERVER_PAUSE_MS)
        }
    }

    private fun lockWaiters(): Int =
        observer.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND datname = current_database()",
            Int::class.java,
        ) ?: 0

    private fun blockedBy(blockerPid: Int): Int =
        observer.queryForObject(
            "SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock' AND ? = ANY (pg_blocking_pids(pid))",
            Int::class.java,
            blockerPid,
        ) ?: 0

    /** Back to the state right after the migration. */
    fun reset() {
        controlled.clear()
        occupancy = BusinessDomainOccupancy.FAIL_CLOSED
        selectedAssignments.clear()
        attemptVerifier.reset()
        domainReceiptVerifier.reset()
        migrator.execute(RESET_SQL)
    }

    companion object {
        /** The connections the replicas of one test share. */
        const val POOL_SIZE = 6
        private const val BLOCK_WAIT_SECONDS = 15L
        private const val OBSERVER_PAUSE_MS = 20L
        private const val ADMIN_ROLE = "'00000000-0000-4000-8000-00000000b100'"
        private const val SEEDED_IDS = "(SELECT permission_id FROM business_auth.role_permissions WHERE role_id = $ADMIN_ROLE)"

        private val NO_ISSUANCE = CredentialIssuance { error("No Business reduction issues a credential") }

        /** One database for every Business suite of this module's test JVM; each test starts with [reset]. */
        val shared: BusinessTestBed by lazy { open(SharedPostgres.scratchDatabase("business_app")) }

        private fun open(scratch: SharedPostgres.ScratchRef): BusinessTestBed {
            MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
            val owner = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
            val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(owner.dataSource)))
            owner.execute("CREATE SCHEMA IF NOT EXISTS business_auth")
            ShippedMigrations.paths().forEach { owner.execute(MetadataLogins.migration(TestRepoFiles.read(it))) }
            listOf(
                "db/business-auth/V1__business_metadata.sql",
                "db/business-auth/V2__business_provider_registry.sql",
                "db/business-auth/V3__business_shared_login_directory.sql",
                "db/business-auth/V4__business_client_entries.sql",
                "db/business-auth/V5__tenant_role_cardinality.sql",
                "db/business-auth/R__tenant_role_cardinality_downgrade_barrier.sql",
                "db/business-auth/V6__assignment_restore_obligations.sql",
                "db/business-auth/R__assignment_restore_downgrade_barrier.sql",
                "db/business-auth/V7__oauth_grants.sql",
            ).forEach { path ->
                transactions.executeWithoutResult {
                    owner.execute(MetadataLogins.migration(TestRepoFiles.read("modules/app/src/main/resources/$path")))
                }
            }
            owner.execute(TestRepoFiles.read("modules/app/src/main/resources/db/reconciliation/V78__shared_login_directory_reconcile.sql"))
            return BusinessTestBed(scratch)
        }

        private val RESET_SQL =
            """
            TRUNCATE public.write_hold_permits, public.write_restore_holds, public.write_recovery_work,
                     public.write_transition_decisions, public.write_transition_fences, public.write_transitions,
                     public.write_admission_fences, public.write_admissions, public.write_fences,
                     public.auth_directory_audit, public.auth_directory_inventory,
                     public.auth_identity_bindings, public.auth_identities, public.auth_provider_namespaces,
                     public.auth_registry_audit, public.auth_registry_commands, public.auth_provider_versions,
                     public.auth_system_entries, public.oauth_system_clients, public.auth_entry_approvals,
                     public.auth_providers, public.users,
                     business_auth.client_entries, business_auth.applications,
                     business_auth.provider_bindings, business_auth.client_redirects, business_auth.client_audiences,
                     business_auth.admission_scopes, business_auth.service_keys,
                     business_auth.audit_events, business_auth.command_receipts, business_auth.setup_proofs,
                     business_auth.approvals, business_auth.sessions, business_auth.assignments, business_auth.assignment_hold_members,
                     business_auth.service_mappings, business_auth.client_admissions, business_auth.clients,
                     business_auth.memberships, business_auth.identity_link_attempts, business_auth.identity_link_intents,
                     business_auth.identity_links, business_auth.principals,
                     business_auth.datasource_bindings, business_auth.custom_role_permissions,
                     business_auth.custom_role_versions, business_auth.custom_roles CASCADE;
            INSERT INTO public.auth_providers (
                id, registration_id, protocol, state, system_enabled, display_name,
                issuer_uri, discovery_uri, jwks_uri, authorization_uri, token_uri, user_info_uri,
                user_name_attribute, scopes_json, picture_hosts_json, approved_redirects_json, approved_origins_json,
                callback_uri, client_id, credential_ref, owner_id
            ) VALUES (
                '00000000-0000-4000-8000-00000000a001', 'idp-example', 'oidc', 'ACTIVE', TRUE, 'IdP Example',
                'https://idp.example', 'https://idp.example/.well-known/openid-configuration',
                'https://idp.example/jwks', 'https://idp.example/auth', 'https://idp.example/token', 'https://idp.example/userinfo',
                'sub', '["openid","email","profile"]'::jsonb, '[]'::jsonb,
                '["https://dp.example/login/oauth2/code/idp-example"]'::jsonb, '["https://idp.example"]'::jsonb,
                'https://dp.example/login/oauth2/code/idp-example', 'dp-client', 'sealed:seed:v1', 'system-seed'
            );
            INSERT INTO public.auth_provider_namespaces (
                provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state
            ) VALUES (
                '00000000-0000-4000-8000-00000000a001', 1, 'oidc_issuer', 'https://idp.example',
                'oidc:sub:v1', 'oidc:oidc:sub:v1:rev:1', 'VERIFIED'
            );
            -- #1293 round 5 (R5-D8): resolve reads the version row the provider names; a provider without one is Unavailable.
            INSERT INTO public.auth_provider_versions (provider_id, revision, metadata_digest, metadata_json)
            VALUES ('00000000-0000-4000-8000-00000000a001', 1, repeat('a', 64), '{}'::jsonb);
            UPDATE public.auth_registry_state
               SET initialized = TRUE, initialized_at = NOW(), config_drift_detected = FALSE,
                   config_drift_summary = NULL, registry_revision = 1
             WHERE singleton_key = 1;
            UPDATE public.auth_directory_readiness
               SET phase = 'READY', checkpoint = 'finalized_ready',
                   expected_system_count = 0, observed_system_count = 0,
                   expected_business_count = 0, observed_business_count = 0,
                   outstanding_conflicts = 0, quarantined_count = 0,
                   business_schema_detected = TRUE, hold_reason = NULL,
                   revision = revision + 1, updated_at = NOW()
             WHERE singleton_key = 1;
            DELETE FROM business_auth.active_manifest WHERE kind = 'policy';
            DELETE FROM business_auth.policy_permissions;
            DELETE FROM business_auth.policy_versions;
            DELETE FROM business_auth.policies;
            DELETE FROM business_auth.tenants WHERE NOT is_default;
            DELETE FROM business_auth.active_manifest
             WHERE definition_id <> $ADMIN_ROLE AND definition_id NOT IN $SEEDED_IDS;
            DELETE FROM business_auth.role_generations WHERE role_id <> $ADMIN_ROLE;
            INSERT INTO business_auth.role_generations
                (role_namespace, role_id, per_role_generation, eviction_generation, standard_role_id, custom_role_id)
            VALUES ('standard', $ADMIN_ROLE, 1, 1, $ADMIN_ROLE, NULL)
            ON CONFLICT (role_namespace, role_id) DO UPDATE SET per_role_generation = 1, eviction_generation = 1;
            DELETE FROM business_auth.role_permissions WHERE role_id <> $ADMIN_ROLE;
            DELETE FROM business_auth.standard_role_versions WHERE role_id <> $ADMIN_ROLE;
            DELETE FROM business_auth.standard_roles WHERE id <> $ADMIN_ROLE;
            DELETE FROM business_auth.permission_versions WHERE permission_id NOT IN $SEEDED_IDS;
            DELETE FROM business_auth.permissions WHERE id NOT IN $SEEDED_IDS;
            DELETE FROM business_auth.role_codes WHERE code <> '${BusinessSeedConstants.ADMIN_ROLE_CODE}';
            UPDATE business_auth.installation
               SET restore_epoch = 1, authorization_revision = 1, multi_tenant_enabled = FALSE,
                   setup_completed = FALSE, setup_completed_at = NULL, service_state = 'ENABLED';
            """.trimIndent()
    }
}

/** Test-only isolated attempt verifier; lives strictly in test sources (#1337). */
internal class TestBusinessIdentityAttemptVerifier : BusinessIdentityAttemptVerifier {
    @Volatile
    var available: Boolean = true

    private val refusedAttempts = ConcurrentHashMap<UUID, String>()

    fun refuseAttempt(
        attemptId: UUID,
        reasonCode: String,
    ) {
        refusedAttempts[attemptId] = reasonCode
    }

    fun reset() {
        available = true
        refusedAttempts.clear()
    }

    override fun verifyAttempt(attempt: VerifiedBusinessEnrollmentAttempt): AttemptVerificationResult {
        if (!available) return AttemptVerificationResult.Refused("verifier_unavailable")
        refusedAttempts[attempt.attemptId]?.let { return AttemptVerificationResult.Refused(it) }
        return AttemptVerificationResult.Verified
    }
}

/** Test-only isolated domain receipt verifier; lives strictly in test sources (#1337). */
internal class TestBusinessDomainReceiptVerifier : BusinessDomainReceiptVerifier {
    @Volatile
    var available: Boolean = true

    private val allowedReceipts = ConcurrentHashMap<UUID, String>()

    fun allowReceipt(
        attemptId: UUID,
        receiptId: String,
    ) {
        allowedReceipts[attemptId] = receiptId
    }

    fun revokeReceipt(attemptId: UUID) {
        allowedReceipts.remove(attemptId)
    }

    fun reset() {
        available = true
        allowedReceipts.clear()
    }

    override fun verifyCommittedReceipt(
        attempt: BusinessIdentityLinkAttemptRow,
        domainReceiptId: String,
    ): DomainReceiptVerificationResult {
        if (!available) return DomainReceiptVerificationResult.Refused("verifier_unavailable")
        val expected = allowedReceipts[attempt.attemptId]
        return if (expected != null && expected == domainReceiptId) {
            DomainReceiptVerificationResult.Confirmed
        } else {
            DomainReceiptVerificationResult.Refused("domain_receipt_unconfirmed")
        }
    }
}
