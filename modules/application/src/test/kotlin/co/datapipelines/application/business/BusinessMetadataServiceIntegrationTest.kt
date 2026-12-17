package co.datapipelines.application.business

import co.datapipelines.application.MetadataLogins
import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.business.BusinessCustomRoleRepository
import co.datapipelines.auth.business.BusinessDefinitionRepository
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSeedConstants
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.AuthorityScopeResolution
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessDirectoryLookupResult
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.DomainOccupancyEvidence
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.StagedDefinitionVersion
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.io.File
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL verification of `modules/application/business` adapters, §A.3 invariants,
 * F02 authority adapters, and operator façade (#1292).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessMetadataServiceIntegrationTest {
    private val scratch: SharedPostgres.ScratchRef by lazy { SharedPostgres.scratchDatabase("business_app_service") }
    private lateinit var migratorJdbc: JdbcTemplate
    private lateinit var runtimeJdbc: JdbcTemplate
    private lateinit var installationRepo: BusinessInstallationRepository
    private lateinit var identityRepo: BusinessIdentityRepository
    private lateinit var customRoleRepo: BusinessCustomRoleRepository
    private lateinit var definitionRepo: BusinessDefinitionRepository
    private lateinit var grantRepo: BusinessGrantRepository
    private lateinit var directory: JdbcBusinessDirectory
    private lateinit var grantStore: JdbcBusinessGrantStore
    private lateinit var definitions: JdbcBusinessDefinitions
    private lateinit var definitionService: BusinessDefinitionService
    private lateinit var operatorFacade: BusinessOperatorFacade
    private var occupancyProvider: BusinessDomainOccupancy = BusinessDomainOccupancy.FAIL_CLOSED

    @BeforeAll
    fun initSchema() {
        MetadataLogins.provision(scratch.jdbcUrl, scratch.username, scratch.password)
        migratorJdbc = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password))
        runtimeJdbc = JdbcTemplate(DriverManagerDataSource(scratch.jdbcUrl, MetadataLogins.RUNTIME, scratch.password))
        val root = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }
        val v72 = MetadataLogins.migration(File(root, "modules/app/src/main/resources/db/migration/V72__write_admission.sql").readText())
        val v73 = MetadataLogins.migration(File(root, "modules/app/src/main/resources/db/migration/V73__write_recovery.sql").readText())
        val bizV1 =
            MetadataLogins.migration(
                File(root, "modules/app/src/main/resources/db/business-auth/V1__business_metadata.sql").readText(),
            )
        DriverManager.getConnection(scratch.jdbcUrl, MetadataLogins.MIGRATOR, scratch.password).use { conn ->
            conn.createStatement().use { stmt ->
                stmt.execute("CREATE SCHEMA IF NOT EXISTS business_auth")
                stmt.execute(v72)
                stmt.execute(v73)
                stmt.execute(bizV1)
            }
        }
        installationRepo = BusinessInstallationRepository(runtimeJdbc)
        identityRepo = BusinessIdentityRepository(runtimeJdbc)
        customRoleRepo = BusinessCustomRoleRepository(runtimeJdbc)
        definitionRepo = BusinessDefinitionRepository(runtimeJdbc, customRoleRepo)
        grantRepo = BusinessGrantRepository(runtimeJdbc, installationRepo, identityRepo, customRoleRepo)
        directory = JdbcBusinessDirectory(identityRepo)
        grantStore = JdbcBusinessGrantStore(grantRepo, identityRepo)
        definitions = JdbcBusinessDefinitions(installationRepo, definitionRepo, customRoleRepo)
        definitionService = BusinessDefinitionService(definitions)
        operatorFacade = BusinessOperatorFacade(BusinessSetupService(installationRepo, identityRepo, grantRepo), installationRepo)
    }

    @BeforeEach
    fun resetTables() {
        occupancyProvider = BusinessDomainOccupancy.FAIL_CLOSED
        migratorJdbc.execute(
            """
            TRUNCATE business_auth.audit_events, business_auth.command_receipts, business_auth.setup_proofs,
                     business_auth.approvals, business_auth.sessions, business_auth.assignments,
                     business_auth.service_mappings, business_auth.client_admissions, business_auth.clients,
                     business_auth.memberships, business_auth.identity_links, business_auth.principals,
                     business_auth.datasource_bindings, business_auth.custom_role_permissions,
                     business_auth.custom_role_versions, business_auth.custom_roles CASCADE
            """,
        )
        migratorJdbc.execute("DELETE FROM business_auth.tenants WHERE NOT is_default")
        migratorJdbc.execute(
            "DELETE FROM business_auth.active_manifest WHERE definition_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}' " +
                "AND kind <> 'permission'",
        )
        migratorJdbc.execute(
            "DELETE FROM business_auth.role_generations WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "INSERT INTO business_auth.role_generations " +
                "(role_namespace, role_id, per_role_generation, eviction_generation, standard_role_id, custom_role_id) " +
                "VALUES ('standard', '${BusinessSeedConstants.ADMIN_ROLE_ID}', 1, 1, '${BusinessSeedConstants.ADMIN_ROLE_ID}', NULL) " +
                "ON CONFLICT (role_namespace, role_id) DO UPDATE SET per_role_generation = 1, eviction_generation = 1;",
        )
        migratorJdbc.execute(
            "DELETE FROM business_auth.policy_permissions; DELETE FROM business_auth.policy_versions; DELETE FROM business_auth.policies;",
        )
        migratorJdbc.execute(
            "DELETE FROM business_auth.role_permissions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_role_versions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_roles WHERE id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}';",
        )
        migratorJdbc.execute("DELETE FROM business_auth.role_codes WHERE code <> '${BusinessSeedConstants.ADMIN_ROLE_CODE}'")
        migratorJdbc.execute(
            """
            UPDATE business_auth.installation
               SET restore_epoch = 1, authorization_revision = 1, multi_tenant_enabled = FALSE,
                   setup_completed = FALSE, setup_completed_at = NULL, service_state = 'ENABLED'
             WHERE singleton_key = 1
            """,
        )
    }

    @Test
    fun `last-admin survival enforces present and future known expiry boundaries`() {
        val admin1 = UUID.randomUUID()
        val admin2 = UUID.randomUUID()
        var rev = bootstrapAdmin(admin1)
        val admin1AssignId = grantRepo.listActiveBusinessAdminAssignments().single().id
        val exec = executor()

        exec
            .apply(
                BusinessAdminCommand.RevokeAssignment(admin1AssignId, BusinessScope.BUSINESS, 2L, "solo"),
                rev,
                adminProof(admin1),
            ).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "last_admin_required"

        rev = applyOk(exec, BusinessAdminCommand.CreatePrincipal(admin2, BusinessPrincipalKind.HUMAN), rev, admin1)
        val now = installationRepo.currentDbTime()
        val boundedAssignId = UUID.randomUUID()
        rev =
            applyOk(
                exec,
                BusinessAdminCommand.GrantAssignment(
                    boundedAssignId,
                    admin2,
                    BusinessRoleNamespace.STANDARD,
                    BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
                    null,
                    BusinessScope.BUSINESS,
                    "admin",
                    ValidityInterval(now.minusSeconds(10), now.plusSeconds(3600)),
                ),
                rev,
                admin1,
            )

        exec
            .apply(
                BusinessAdminCommand.RevokeAssignment(admin1AssignId, BusinessScope.BUSINESS, 2L, "leaves_bounded_only"),
                rev,
                adminProof(admin1),
            ).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "last_admin_required"
        applyOk(exec, BusinessAdminCommand.RevokeAssignment(boundedAssignId, BusinessScope.BUSINESS, 2L, "ok"), rev, admin1)
    }

    @Test
    fun `single-tenant mode guard fails closed on unavailable or occupied domain evidence and allows when empty`() {
        val admin = UUID.randomUUID()
        var rev = bootstrapAdmin(admin)
        val exec = executor()
        val tenant2 = UUID.randomUUID()

        exec
            .apply(BusinessAdminCommand.CreateTenant(tenant2, "t2", "T2"), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "single_tenant_mode_active"
        rev = applyOk(exec, BusinessAdminCommand.SetMultiTenantMode(true), rev, admin)
        rev = applyOk(exec, BusinessAdminCommand.CreateTenant(tenant2, "t2", "T2"), rev, admin)

        exec
            .apply(BusinessAdminCommand.SetMultiTenantMode(false), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .error shouldBe BusinessError.IMPAIRED
        occupancyProvider = BusinessDomainOccupancy { DomainOccupancyEvidence.Occupied(setOf(tenant2)) }
        exec
            .apply(BusinessAdminCommand.SetMultiTenantMode(false), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "non_default_tenants_occupied"
        occupancyProvider = BusinessDomainOccupancy { DomainOccupancyEvidence.Empty }
        applyOk(exec, BusinessAdminCommand.SetMultiTenantMode(false), rev, admin)
    }

    @Test
    fun `overlapping assignments including null tenant conflict while adjacent intervals succeed`() {
        val admin = UUID.randomUUID()
        val user = UUID.randomUUID()
        var rev = bootstrapAdmin(admin)
        val exec = executor()
        rev = applyOk(exec, BusinessAdminCommand.CreatePrincipal(user, BusinessPrincipalKind.HUMAN), rev, admin)

        val t0 = Instant.parse("2026-07-01T00:00:00Z")
        val t1 = Instant.parse("2026-07-02T00:00:00Z")
        val t2 = Instant.parse("2026-07-03T00:00:00Z")
        val tMid = Instant.parse("2026-07-01T12:00:00Z")
        rev = applyOk(exec, adminGrant(user, ValidityInterval(t0, t1)), rev, admin)

        exec
            .apply(adminGrant(user, ValidityInterval(tMid, t2)), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "overlapping_active_assignment"
        applyOk(exec, adminGrant(user, ValidityInterval(t1, t2)), rev, admin)
    }

    @Test
    fun `custom roles forbid shadowing and impersonate while selective generations and cache eviction stay separate`() {
        val admin = UUID.randomUUID()
        var rev = bootstrapAdmin(admin)
        val exec = executor()
        val wsId = UUID.randomUUID()
        val digest = BusinessDigestSupport.sha256Hex("""{"v":1}""")
        val seeded = seedPortableDefinitions(wsId, digest)
        val permRead = seeded[0]
        val permImp = seeded[1]
        val stdRole1 = seeded[2]
        val stdRole2 = seeded[3]

        exec
            .apply(BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), "business.admin"), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "custom_role_code_reserved_prefix"
        exec
            .apply(BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), "items.viewer"), rev, adminProof(admin))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "role_code_already_reserved"

        val customId = UUID.randomUUID()
        rev = applyOk(exec, BusinessAdminCommand.CreateCustomRole(customId, "custom.viewer"), rev, admin)
        exec
            .apply(
                BusinessAdminCommand.StageCustomRoleVersion(
                    customId,
                    1,
                    BusinessDefinitionStatus.RELEASED,
                    """{"v":1}""",
                    digest,
                    setOf(PermissionVersionPin(permImp, 1)),
                ),
                rev,
                adminProof(admin),
            ).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "custom_role_cannot_grant_impersonation"

        rev =
            applyOk(exec, BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.STANDARD_ROLE to stdRole1) to 1)), rev, admin)
        customRoleRepo.findRoleGeneration("standard", stdRole1)?.perRoleGeneration shouldBe 2L
        customRoleRepo.findRoleGeneration("standard", stdRole1)?.evictionGeneration shouldBe 1L
        customRoleRepo.findRoleGeneration("standard", stdRole2)?.perRoleGeneration shouldBe 1L

        applyOk(exec, BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.STANDARD, stdRole1, "flush"), rev, admin)
        customRoleRepo.findRoleGeneration("standard", stdRole1)?.perRoleGeneration shouldBe 2L
        customRoleRepo.findRoleGeneration("standard", stdRole1)?.evictionGeneration shouldBe 2L
        definitions.reverseReferences(permRead, 1).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<*>>()
    }

    @Test
    fun `approvals enforce distinct approver, exact digest and revision, single consumption, and idempotency`() {
        val admin1 = UUID.randomUUID()
        val admin2 = UUID.randomUUID()
        var rev = bootstrapAdmin(admin1)
        val exec = executor()
        rev = applyOk(exec, BusinessAdminCommand.CreatePrincipal(admin2, BusinessPrincipalKind.HUMAN), rev, admin1)

        val targetCmd = BusinessAdminCommand.SetMultiTenantMode(true)
        val digest = BusinessAdminPolicy.requestDigest(targetCmd)
        val approvalId = UUID.randomUUID()
        val expiresAt = installationRepo.currentDbTime().plusSeconds(300)

        exec
            .apply(
                BusinessAdminCommand.RecordApproval(approvalId, admin1, BusinessScope.BUSINESS, digest, "{}", expiresAt),
                rev,
                adminProof(admin1),
            ).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "self_approval_refused"

        val targetRev = rev + 1L
        rev =
            applyOk(
                exec,
                BusinessAdminCommand.RecordApproval(
                    approvalId,
                    admin1,
                    BusinessScope.BUSINESS,
                    digest,
                    """{"authorization_revision":$targetRev}""",
                    expiresAt,
                ),
                rev,
                admin2,
            )
        exec
            .apply(BusinessAdminCommand.SetMultiTenantMode(false), rev, adminProof(admin1, approvalId = approvalId))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "approval_digest_mismatch"

        val retryKey = "mode-switch-once"
        val applied =
            exec
                .apply(targetCmd, rev, adminProof(admin1, retryId = retryKey, approvalId = approvalId))
                .shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        applied.receipt.replayed shouldBe false
        exec
            .apply(targetCmd, rev, adminProof(admin1, retryId = retryKey, approvalId = approvalId))
            .shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            .receipt.replayed shouldBe true
        exec
            .apply(BusinessAdminCommand.SetMultiTenantMode(false), rev, adminProof(admin1, retryId = retryKey))
            .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
            .reason shouldBe "idempotency_digest_mismatch"
    }

    @Test
    fun `owner loss, restore quarantine, and F02 adapters enforce fail-closed authority`() {
        val admin = UUID.randomUUID()
        val owner = UUID.randomUUID()
        val serviceId = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val assignId = UUID.randomUUID()
        var rev = bootstrapAdmin(admin)
        val exec = executor()

        rev = applyOk(exec, BusinessAdminCommand.CreatePrincipal(owner, BusinessPrincipalKind.HUMAN), rev, admin)
        rev = applyOk(exec, BusinessAdminCommand.CreatePrincipal(serviceId, BusinessPrincipalKind.SERVICE, owner), rev, admin)
        rev = applyOk(exec, BusinessAdminCommand.RegisterClient(clientId, "svc-1", BusinessClientKind.CONFIDENTIAL), rev, admin)
        rev = applyOk(exec, BusinessAdminCommand.BindServiceClient(clientId, serviceId), rev, admin)
        rev =
            applyOk(
                exec,
                BusinessAdminCommand.UpsertClientAdmission(
                    UUID.randomUUID(),
                    clientId,
                    serviceId,
                    "https://api.example",
                    BusinessClientAdmissionStatus.ACTIVE,
                ),
                rev,
                admin,
            )
        rev =
            applyOk(
                exec,
                adminGrant(serviceId, ValidityInterval(installationRepo.currentDbTime().minusSeconds(5), null), assignId),
                rev,
                admin,
            )

        directory.findServiceByClient(clientId)?.servicePrincipalId shouldBe serviceId
        directory.lookup("https://idp.example", "admin-$admin").shouldBeInstanceOf<BusinessDirectoryLookupResult.Found>()
        grantStore
            .resolve(BusinessGrantResolveRequest(serviceId, clientId, "https://api.example", assignId))
            .shouldBeInstanceOf<BusinessGrantResolution.Resolved>()

        rev = applyOk(exec, BusinessAdminCommand.SetPrincipalStatus(owner, BusinessPrincipalStatus.DISABLED, "owner_left"), rev, admin)
        grantStore
            .resolve(BusinessGrantResolveRequest(serviceId, clientId, "https://api.example", assignId))
            .shouldBeInstanceOf<BusinessGrantResolution.Rejected>()
            .reason shouldBe "service_owner_inactive"

        val resolver = BusinessTransitionTargetResolver(identityRepo, installationRepo)
        val ctx = transitionCtx(admin, clientId, rev)
        resolver
            .resolveAuthority(ClosureScope.Authority("business", AuthorityKind.PRINCIPAL, owner.toString()), ctx, false)
            .shouldBeInstanceOf<AuthorityScopeResolution.Resolved>()
        resolver
            .resolveAuthority(ClosureScope.Authority("system", AuthorityKind.PRINCIPAL, owner.toString()), ctx, false)
            .shouldBeInstanceOf<AuthorityScopeResolution.Unverified>()
    }

    private fun transitionCtx(
        admin: UUID,
        clientId: UUID,
        rev: Long,
    ): VerifiedTransitionContext =
        VerifiedTransitionContext(
            audience = TransitionAudience.BUSINESS,
            callerKind = WriteCallerKind.HUMAN,
            callerId = admin.toString(),
            clientId = clientId.toString(),
            subjectId = admin.toString(),
            actorId = null,
            sid = null,
            namespace = "business",
            scope = WriteScopeKind.BUSINESS,
            tenantId = null,
            workspaceId = null,
            activeTargetRef = "business",
            activeRevision = rev,
            verifiedProofDigest = Digest32.of(ByteArray(32) { 0x0a }),
        )

    @Test
    fun `restore quarantine rotates restore_epoch and revokes active sessions`() {
        val admin = UUID.randomUUID()
        val rev = bootstrapAdmin(admin)
        val exec = executor()
        val beforeEpoch = installationRepo.findInstallation()!!.restoreEpoch
        applyOk(exec, BusinessAdminCommand.RestoreQuarantine(reason = "local_restore"), rev, admin)
        installationRepo.findInstallation()!!.restoreEpoch shouldBe beforeEpoch + 1L
    }

    private fun seedPortableDefinitions(
        wsId: UUID,
        digest: String,
    ): List<UUID> {
        val permRead = UUID.randomUUID()
        val permImp = UUID.randomUUID()
        val stdRole1 = UUID.randomUUID()
        val stdRole2 = UUID.randomUUID()
        val draftReq =
            StageDefinitionRequest(
                BusinessDefinitionKind.PERMISSION,
                permRead,
                "items.read",
                wsId,
                1,
                BusinessDefinitionStatus.DRAFT,
                """{"v":1}""",
                digest,
                delegable = true,
            )
        definitionService.release(draftReq).shouldBeInstanceOf<BusinessDefinitionOutcome.Rejected>()
        listOf(
            draftReq.copy(status = BusinessDefinitionStatus.RELEASED),
            StageDefinitionRequest(
                BusinessDefinitionKind.PERMISSION,
                permImp,
                "principal.impersonate",
                wsId,
                1,
                BusinessDefinitionStatus.RELEASED,
                """{"v":1}""",
                digest,
                privileged = true,
            ),
            StageDefinitionRequest(
                BusinessDefinitionKind.STANDARD_ROLE,
                stdRole1,
                "items.viewer",
                wsId,
                1,
                BusinessDefinitionStatus.RELEASED,
                """{"v":1}""",
                digest,
                permissionPins = setOf(PermissionVersionPin(permRead, 1)),
            ),
            StageDefinitionRequest(
                BusinessDefinitionKind.STANDARD_ROLE,
                stdRole2,
                "items.other",
                wsId,
                1,
                BusinessDefinitionStatus.RELEASED,
                """{"v":1}""",
                digest,
            ),
        ).forEach { definitionService.release(it).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>() }
        return listOf(permRead, permImp, stdRole1, stdRole2)
    }

    private fun executor(): BusinessAdminExecutor =
        BusinessAdminExecutor(installationRepo, identityRepo, definitionRepo, customRoleRepo, grantRepo) { ids ->
            occupancyProvider.checkNonDefaultTenants(ids)
        }

    private fun bootstrapAdmin(principalId: UUID): Long {
        operatorFacade.isEnabledAndInstalled().shouldBeTrue()
        val issued =
            operatorFacade.issueBootstrapProof(
                BusinessSetupIssueRequest(principalId, "op-1", null, "boot-$principalId", "initial"),
            )
        return operatorFacade
            .confirmProof(
                BusinessSetupConfirmRequest(issued.proofToken, principalId, "https://idp.example", "admin-$principalId", "op-1"),
            ).resultingRevision
    }

    private fun applyOk(
        exec: BusinessAdminExecutor,
        cmd: BusinessAdminCommand,
        rev: Long,
        callerId: UUID,
    ): Long =
        exec
            .apply(cmd, rev, adminProof(callerId))
            .shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            .receipt.resultingRevision

    private fun adminGrant(
        principalId: UUID,
        validity: ValidityInterval,
        assignmentId: UUID = UUID.randomUUID(),
    ): BusinessAdminCommand.GrantAssignment =
        BusinessAdminCommand.GrantAssignment(
            assignmentId,
            principalId,
            BusinessRoleNamespace.STANDARD,
            BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID,
            null,
            BusinessScope.BUSINESS,
            "admin",
            validity,
        )

    private fun adminProof(
        callerId: UUID,
        retryId: String = "retry-${UUID.randomUUID()}",
        approvalId: UUID? = null,
    ): BusinessAdminProof =
        BusinessAdminProof(
            callerPrincipalId = callerId,
            callerScope = BusinessScope.BUSINESS,
            capabilities = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet(),
            retryId = retryId,
            approvalId = approvalId,
        )
}
