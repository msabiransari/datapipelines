package co.datapipelines.auth.business

import co.datapipelines.auth.MetadataLogins
import co.datapipelines.auth.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Real PostgreSQL verification of `modules/auth/business` JDBC repositories and [BusinessSetupService] (#1292),
 * running under the least-privilege [MetadataLogins.RUNTIME] login against the shipped Business migrations.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Suppress("LargeClass") // one repository family over one migrated scratch database
class BusinessSetupAndRepositoriesIntegrationTest {
    private lateinit var migratorJdbc: JdbcTemplate
    private lateinit var runtimeJdbc: JdbcTemplate
    private lateinit var installationRepo: BusinessInstallationRepository
    private lateinit var identityRepo: BusinessIdentityRepository
    private lateinit var customRoleRepo: BusinessCustomRoleRepository
    private lateinit var definitionRepo: BusinessDefinitionRepository
    private lateinit var grantRepo: BusinessGrantRepository
    private lateinit var setupService: BusinessSetupService

    @BeforeAll
    fun initSchema() {
        val schema = BusinessAuthSchema.create("business_auth_repos")
        migratorJdbc = schema.migrator
        runtimeJdbc = schema.runtime
        val config = BusinessMetadataConfiguration()
        installationRepo = config.businessInstallationRepository(runtimeJdbc)
        identityRepo = config.businessIdentityRepository(runtimeJdbc)
        customRoleRepo = config.businessCustomRoleRepository(runtimeJdbc)
        definitionRepo = config.businessDefinitionRepository(runtimeJdbc, customRoleRepo)
        grantRepo = config.businessGrantRepository(runtimeJdbc)
        setupService =
            BusinessSetupService(
                installationRepo,
                identityRepo,
                grantRepo,
                SharedPostgres.testDirectoryPort(requireNotNull(runtimeJdbc.dataSource)),
            )
    }

    @BeforeEach
    fun resetMutableTables() {
        migratorJdbc.execute(
            """
            TRUNCATE business_auth.audit_events, business_auth.command_receipts, business_auth.setup_proofs,
                     business_auth.approvals, business_auth.sessions, business_auth.assignments, business_auth.assignment_hold_members,
                     business_auth.service_mappings, business_auth.client_admissions, business_auth.clients,
                     business_auth.memberships, business_auth.identity_link_attempts, business_auth.identity_link_intents,
                     business_auth.identity_links, business_auth.principals,
                     business_auth.datasource_bindings, business_auth.custom_role_permissions,
                     business_auth.custom_role_versions, business_auth.custom_roles,
                     public.auth_identity_bindings, public.auth_identities, public.write_transitions, public.write_fences CASCADE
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
            "DELETE FROM business_auth.policy_permissions; DELETE FROM business_auth.policy_versions; " +
                "DELETE FROM business_auth.policies;",
        )
        migratorJdbc.execute(
            "DELETE FROM business_auth.role_permissions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_role_versions WHERE role_id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}'; " +
                "DELETE FROM business_auth.standard_roles WHERE id <> '${BusinessSeedConstants.ADMIN_ROLE_ID}';",
        )
        migratorJdbc.execute(
            "DELETE FROM business_auth.role_codes WHERE code <> '${BusinessSeedConstants.ADMIN_ROLE_CODE}'",
        )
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
    fun `bootstrap and recovery protocols persist digest only, enforce single use and distinct reviewer, and redact tokens`() {
        val target1 = UUID.randomUUID()
        val issued1 =
            setupService.issueBootstrapProof(
                BusinessSetupIssueRequest(target1, "op-1", null, "ticket-1", "initial_bootstrap"),
            )
        issued1.toString() shouldNotContain issued1.proofToken
        issued1.toString() shouldContain "<redacted>"
        val storedDigest =
            runtimeJdbc.queryForObject(
                "SELECT proof_digest FROM business_auth.setup_proofs WHERE id = ?",
                String::class.java,
                issued1.proofId,
            )
        storedDigest shouldBe BusinessDigestSupport.sha256Hex(issued1.proofToken)
        storedDigest shouldNotContain issued1.proofToken

        // Re-issuing supersedes the earlier pending bootstrap proof.
        val issued2 =
            setupService.issueBootstrapProof(
                BusinessSetupIssueRequest(target1, "op-1", null, "ticket-2", "retry_bootstrap"),
            )
        // #1337 A.2: legacy raw issuer/subject confirmation is refused BEFORE consuming the proof.
        val legacyAttempt =
            BusinessSetupConfirmRequest(issued2.proofToken, target1, "https://idp.example", "admin-1", "op-1")
        legacyAttempt.toString() shouldNotContain issued2.proofToken
        shouldThrow<BusinessSetupException> { setupService.confirmProof(legacyAttempt) }.code shouldBe
            "legacy_identity_fields_forbidden"

        // Superseded proof still fails even without legacy fields.
        val confirmSuperseded = BusinessSetupConfirmRequest(issued1.proofToken, target1, operatorId = "op-1")
        confirmSuperseded.toString() shouldNotContain issued1.proofToken
        shouldThrow<BusinessSetupException> { setupService.confirmProof(confirmSuperseded) }.code shouldBe "proof_expired_or_used"

        // Identity-free confirmation succeeds and leaves the proof consumed.
        val confirmed =
            setupService.confirmProof(
                BusinessSetupConfirmRequest(issued2.proofToken, target1, operatorId = "op-1"),
            )
        confirmed.purpose shouldBe BusinessSetupService.PURPOSE_BOOTSTRAP
        confirmed.identityLinkId shouldBe null
        confirmed.resultingRevision shouldBe 2L
        grantRepo.listUsableAdministrators().shouldHaveSize(1)

        // Single-use refusal and already_bootstrapped refusal.
        shouldThrow<BusinessSetupException> {
            setupService.confirmProof(
                BusinessSetupConfirmRequest(issued2.proofToken, target1, operatorId = "op-1"),
            )
        }.code shouldBe "proof_expired_or_used"
        shouldThrow<BusinessSetupException> {
            setupService.issueBootstrapProof(
                BusinessSetupIssueRequest(UUID.randomUUID(), "op-1", null, "ticket-3", "second_bootstrap"),
            )
        }.code shouldBe "already_bootstrapped"
        verifyRecoveryFlowAfterTotalAdminLoss()
    }

    private fun verifyRecoveryFlowAfterTotalAdminLoss() {
        // Recovery requires a distinct reviewer, completed setup, and zero usable admins.
        shouldThrow<BusinessSetupException> {
            setupService.issueRecoveryProof(
                BusinessSetupIssueRequest(UUID.randomUUID(), "op-1", "op-1", "ticket-4", "self_review", expectedRevision = 2L),
            )
        }.code shouldBe "invalid_reviewer"
        shouldThrow<BusinessSetupException> {
            setupService.issueRecoveryProof(
                BusinessSetupIssueRequest(UUID.randomUUID(), "op-1", "rev-2", "ticket-4b", "still_has_admin", expectedRevision = 2L),
            )
        }.code shouldBe "recovery_not_eligible"

        // Simulate total admin loss via break-glass condition; verify revision check + identity-free confirmation.
        migratorJdbc.execute("UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = NOW()")
        val target2 = UUID.randomUUID()
        shouldThrow<BusinessSetupException> {
            setupService.issueRecoveryProof(
                BusinessSetupIssueRequest(target2, "op-1", "rev-2", "ticket-5a", "bad_rev", expectedRevision = 99L),
            )
        }.code shouldBe "revision_mismatch"
        val recovery =
            setupService.issueRecoveryProof(
                BusinessSetupIssueRequest(target2, "op-1", "rev-2", "ticket-5", "break_glass", expectedRevision = 2L),
            )
        val recResult =
            setupService.confirmProof(
                BusinessSetupConfirmRequest(recovery.proofToken, target2, expectedRevision = 2L),
            )
        recResult.purpose shouldBe BusinessSetupService.PURPOSE_RECOVERY
        recResult.identityLinkId shouldBe null
        recResult.resultingRevision shouldBe 3L
        grantRepo.listUsableAdministrators().shouldHaveSize(1)
    }

    @Test
    fun `identity, client, service mapping, and datasource binding repositories round-trip`() {
        val tenantId = UUID.randomUUID()
        installationRepo.insertTenant(tenantId, "acme", "Acme Corp").status shouldBe "ACTIVE"
        installationRepo.findTenant(tenantId)?.code shouldBe "acme"
        installationRepo.listNonDefaultTenants().map { it.id } shouldContain tenantId
        installationRepo.updateTenantStatus(tenantId, "DISABLED")?.status shouldBe "DISABLED"

        val humanId = UUID.randomUUID()
        val serviceId = UUID.randomUUID()
        identityRepo.insertPrincipal(humanId, "human").status shouldBe "ACTIVE"
        identityRepo.insertPrincipal(serviceId, "service", ownerPrincipalId = humanId).ownerPrincipalId shouldBe humanId
        identityRepo.lockPrincipalsForUpdate(listOf(serviceId, humanId)).map { it.id } shouldBe
            listOf(serviceId, humanId).sortedBy { it.toString() }
        identityRepo.findOwnedServicePrincipals(humanId).map { it.id } shouldBe listOf(serviceId)

        val linkId = UUID.randomUUID()
        val bindingA = seedBusinessBinding(humanId, "biz-a@example.test", "sub-a")
        identityRepo.insertIdentityLink(linkId, humanId, "https://idp.example", "sub-a", status = "PENDING", authBindingId = bindingA)
        identityRepo.findIdentityLinkForUpdate(linkId)?.status shouldBe "PENDING"
        identityRepo.quarantinePendingLinks() shouldBe 1
        identityRepo.activateIdentityLink(linkId, 2L)?.status shouldBe "ACTIVE"
        identityRepo.findIdentityLinkByIssuerSubject("https://idp.example", "sub-a")?.status shouldBe "ACTIVE"
        identityRepo.revokeIdentityLink(linkId, 3L, "left")?.status shouldBe "REVOKED"

        val now = installationRepo.currentDbTime()
        identityRepo.upsertMembership(UUID.randomUUID(), tenantId, humanId, "ACTIVE", now, null).status shouldBe "ACTIVE"
        identityRepo.countActiveMembershipsInNonDefaultTenants() shouldBe 1L

        val clientId = UUID.randomUUID()
        identityRepo.insertClient(clientId, "svc-client", "confidential").enabled.shouldBeTrue()
        identityRepo.bindServiceClient(clientId, serviceId) shouldBe 1
        identityRepo.findServiceMappingByClient(clientId)?.servicePrincipalId shouldBe serviceId
        identityRepo.upsertClientAdmission(UUID.randomUUID(), clientId, humanId, "https://api.example", "ACTIVE").status shouldBe "ACTIVE"
        identityRepo.upsertDatasourceBinding(UUID.randomUUID(), UUID.randomUUID(), "primary", "pg_main").status shouldBe "ACTIVE"
    }

    @Test
    fun `sessions and command receipts round-trip and track unsettled work`() {
        val humanId = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val now = installationRepo.currentDbTime()
        identityRepo.insertPrincipal(humanId, "human")
        identityRepo.insertClient(clientId, "web-1", "browser")

        val sid = UUID.randomUUID()
        identityRepo.insertSession(sid, clientId, humanId, null, null, 1L, now.plusSeconds(600)).state shouldBe "ACTIVE"
        identityRepo.endSessionsOfPrincipal(UUID.randomUUID()) shouldBe 0
        identityRepo.endSessionsOfClient(clientId) shouldBe 1
        identityRepo.endSessionsOfPrincipal(humanId) shouldBe 0
        identityRepo.findSession(sid)?.state shouldBe "REVOKED"

        val key = BusinessDigestSupport.sha256Hex("cmd-1")
        val tid = UUID.randomUUID()
        val receipt =
            installationRepo.insertCommandReceipt(
                UUID.randomUUID(),
                key,
                humanId,
                clientId,
                null,
                "business",
                null,
                "tenant.create",
                BusinessDigestSupport.sha256Hex("req"),
                "PENDING",
                tid,
                "pending",
                1L,
                UUID.randomUUID(),
            )
        installationRepo.countUnsettledBusinessWork() shouldBe 1L
        installationRepo.findCommandReceiptByTransitionForUpdate(tid)?.id shouldBe receipt.id
        installationRepo.settleCommandReceipt(receipt.id, "APPLIED", "done", 2L) shouldBe 1
        installationRepo.findCommandReceiptForUpdate(key)?.state shouldBe "APPLIED"
        installationRepo.countUnsettledBusinessWork() shouldBe 0L
    }

    @Test
    fun `definitions, custom roles, generations, approvals, and live grant lookup work cleanly`() {
        val wsId = UUID.randomUUID()
        val permId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val policyId = UUID.randomUUID()
        val customRoleId = UUID.randomUUID()
        val digest = BusinessDigestSupport.sha256Hex("""{"v":1}""")

        definitionRepo.insertPermissionVersion(permId, "records.read", wsId, 1, "RELEASED", """{"v":1}""", digest, true, false)
        definitionRepo.findDefinitionHead("permission", permId)?.ownerWorkspaceId shouldBe wsId
        definitionRepo.insertStandardRoleVersion(
            roleId,
            "records.reader",
            wsId,
            1,
            "RELEASED",
            """{"v":1}""",
            digest,
            setOf(permId to 1),
        )
        definitionRepo.insertPolicyVersion(policyId, "records.policy", wsId, 1, "RELEASED", """{"v":1}""", digest, setOf(permId to 1))
        definitionRepo.upsertActiveManifestEntry("permission", permId, 1, 2L)
        definitionRepo.upsertActiveManifestEntry("standard_role", roleId, 1, 2L)
        definitionRepo.upsertActiveManifestEntry("policy", policyId, 1, 2L)

        customRoleRepo.createCustomRole(customRoleId, "custom.reader").status shouldBe "ACTIVE"
        customRoleRepo.insertCustomRoleVersion(customRoleId, 1, "RELEASED", """{"v":1}""", digest, setOf(permId to 1))
        customRoleRepo.activateCustomRoleVersion(customRoleId, 1)?.activeVersion shouldBe 1
        customRoleRepo.roleCodeOwner("custom.reader") shouldBe ("custom" to customRoleId)
        customRoleRepo.lockRolesForUpdate(listOf("standard" to roleId, "custom" to customRoleId)) shouldBe
            listOf("custom.reader", "records.reader")
        definitionRepo.findRolesActivelyPinning(permId) shouldBe setOf("standard" to roleId, "custom" to customRoleId)

        val refs = definitionRepo.findReverseReferences(permId, 1)
        refs.standardRoles shouldBe setOf(roleId to 1)
        refs.policies shouldBe setOf(policyId to 1)
        refs.customRoles shouldBe setOf(customRoleId to 1)
        customRoleRepo.bumpPerRoleGeneration("standard", roleId).perRoleGeneration shouldBe 2L
        customRoleRepo.bumpEvictionGeneration("standard", roleId).evictionGeneration shouldBe 2L
        definitionRepo.loadPermissionPinDetails(setOf(permId to 1)).single().code shouldBe "records.read"
        definitionRepo.listAllDefinitionVersions().any { it.definitionId == policyId }.shouldBeTrue()
        definitionRepo.listActiveManifest().any { it.definitionId == roleId }.shouldBeTrue()
        definitionRepo.retireDefinition("policy", policyId, "obsolete") shouldBe 1
        definitionRepo.findDefinitionVersion("policy", policyId, 1)?.retired?.shouldBeTrue()
        customRoleRepo.updateCustomRoleStatus(customRoleId, "DISABLED")?.status shouldBe "DISABLED"
    }

    @Test
    fun `grant snapshot and single-use approval round-trip cleanly`() {
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val assignmentId = UUID.randomUUID()
        val digest = BusinessDigestSupport.sha256Hex("""{"v":1}""")
        val now = installationRepo.currentDbTime()
        identityRepo.insertPrincipal(p1, "human")
        identityRepo.insertPrincipal(p2, "human")
        identityRepo.insertClient(clientId, "web-app", "browser")
        identityRepo.upsertClientAdmission(UUID.randomUUID(), clientId, p1, "https://api.example", "ACTIVE")
        grantRepo.insertAssignment(
            assignmentId,
            p1,
            "standard",
            BusinessSeedConstants.ADMIN_ROLE_ID,
            null,
            "business",
            null,
            "admin",
            now,
            null,
        )
        val snap = grantRepo.lookupGrantSnapshot(p1, clientId, "https://api.example", assignmentId).shouldNotBeNull()
        snap.usableRoleVersion shouldBe 1
        snap.perRoleGeneration shouldBe 1L
        snap.assignment?.id shouldBe assignmentId
        snap.assignmentCurrent.shouldBeTrue()
        // Another principal's assignment is read exactly like one that does not exist.
        grantRepo
            .lookupGrantSnapshot(p2, clientId, "https://api.example", assignmentId)
            .shouldNotBeNull()
            .assignment
            .shouldBeNull()

        val approvalId = UUID.randomUUID()
        installationRepo.insertApproval(approvalId, p1, p2, "business", null, digest, "{}", Instant.now().plusSeconds(300))
        installationRepo.findApprovalForUpdate(approvalId)?.status shouldBe "APPROVED"
        installationRepo.consumeApproval(approvalId) shouldBe 1
        installationRepo.consumeApproval(approvalId) shouldBe 0
        BusinessProperties().enabled.shouldBeFalse()
        identityRepo.findPrincipal(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `identity lookups and session ends answer from the stored rows`() {
        val tenantId = UUID.randomUUID()
        installationRepo.insertTenant(tenantId, "north", "North")
        val human = UUID.randomUUID()
        val service = UUID.randomUUID()
        identityRepo.insertPrincipal(human, "human")
        identityRepo.insertPrincipal(service, "service", ownerPrincipalId = human)
        identityRepo.findOwnerIds(listOf(service, human)) shouldBe setOf(human)
        identityRepo.findOwnerIds(emptyList()) shouldBe emptySet()

        val now = installationRepo.currentDbTime()
        identityRepo.upsertMembership(UUID.randomUUID(), tenantId, human, "ACTIVE", now, null)
        identityRepo.findMembership(tenantId, human)?.status shouldBe "ACTIVE"
        identityRepo.findMembership(tenantId, service).shouldBeNull()

        val clientId = UUID.randomUUID()
        identityRepo.insertClient(clientId, "portal", "browser", enabled = true)
        identityRepo.findClient(clientId)?.enabled?.shouldBeTrue()
        identityRepo.upsertClientAdmission(UUID.randomUUID(), clientId, human, "https://api.example", "ACTIVE")
        identityRepo.findClientAdmission(clientId, human, "https://api.example")?.status shouldBe "ACTIVE"
        identityRepo.hasActiveClientAdmission(clientId, human).shouldBeTrue()
        identityRepo.hasActiveClientAdmission(clientId, service).shouldBeFalse()

        val linkId = UUID.randomUUID()
        val bindingB = seedBusinessBinding(human, "biz-b@example.test", "sub-b")
        identityRepo.insertIdentityLink(linkId, human, "https://idp.example", "sub-b", sourceRevision = 4L, authBindingId = bindingB)
        identityRepo.findIdentityLink(linkId)?.sourceRevision shouldBe 4L

        val tenantGrant = assign(human, scope = "tenant", tenantId = tenantId)
        val wideGrant = assign(human)
        val sessions = (1..5).map { UUID.randomUUID() }
        val selected = listOf(tenantGrant, wideGrant, wideGrant, null, null)
        sessions.zip(selected).forEach { (sid, grant) ->
            identityRepo.insertSession(sid, clientId, human, null, grant, 1L, now.plusSeconds(600))
        }
        identityRepo.endSessionsOfPrincipalInTenant(human, tenantId) shouldBe 1
        identityRepo.endSessionsOfAssignment(wideGrant) shouldBe 2
        identityRepo.endSessionsInTenant(tenantId) shouldBe 0
        identityRepo.endSessionsOfRole("standard", BusinessSeedConstants.ADMIN_ROLE_ID) shouldBe 0
        identityRepo.endSessionsOfPrincipalOnClient(human, clientId) shouldBe 2
        identityRepo.insertSession(UUID.randomUUID(), clientId, human, null, null, 1L, now.plusSeconds(600))
        identityRepo.revokeAllActiveSessions() shouldBe 1

        val active = identityRepo.findReductionPin(BusinessReductionTarget.PRINCIPAL, human).shouldNotBeNull()
        active.state shouldBe "ACTIVE"
        identityRepo.updatePrincipalStatus(human, "DISABLED")?.status shouldBe "DISABLED"
        identityRepo.matchesReductionPin(active).shouldBeFalse()
        identityRepo.updateClientEnabled(clientId, false)?.enabled?.shouldBeFalse()
        val disabled = identityRepo.findReductionPin(BusinessReductionTarget.CLIENT, clientId).shouldNotBeNull()
        disabled.state shouldBe "DISABLED"
        identityRepo.matchesReductionPin(disabled).shouldBeTrue()
        identityRepo.matchesReductionPin(disabled.copy(id = UUID.randomUUID())).shouldBeFalse()
    }

    @Test
    fun `grant lookups read validity scope and the conferring permission at database time`() {
        val tenantId = UUID.randomUUID()
        installationRepo.insertTenant(tenantId, "south", "South")
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        val wide = assign(holder)
        val inTenant = assign(holder, scope = "tenant", tenantId = tenantId)

        grantRepo.findConferringAssignments(holder, "assignments.manage").map { it.id } shouldBe listOf(wide)
        grantRepo.findConferringAssignments(holder, "no.such.permission") shouldHaveSize 0
        grantRepo.listBuiltInAssignments().map { it.id } shouldContain wide
        grantRepo.listUsableAdministrators().map { it.id } shouldBe listOf(wide)
        grantRepo.countActiveAssignmentsInNonDefaultTenants() shouldBe 1L
        grantRepo.listActiveAssignmentsByRole("standard", BusinessSeedConstants.ADMIN_ROLE_ID) shouldHaveSize 2
        grantRepo
            .listActiveAssignmentsForPrincipalRoleScope(holder, "standard", BusinessSeedConstants.ADMIN_ROLE_ID, "tenant", tenantId)
            .map { it.id } shouldBe listOf(inTenant)

        val usable = grantRepo.findAssignmentUsability(inTenant).shouldNotBeNull()
        usable.started.shouldBeTrue()
        usable.ended.shouldBeFalse()
        usable.tenantActive.shouldBeTrue()
        usable.membershipCurrent.shouldBeFalse()
        usable.roleUsable.shouldBeTrue()
        grantRepo.findAssignmentUsability(UUID.randomUUID()).shouldBeNull()

        grantRepo.updateAssignmentStatus(inTenant, "REVOKED", 5L, "moved")?.status shouldBe "REVOKED"
        grantRepo.findAssignment(inTenant)?.sourceRevision shouldBe 5L
        grantRepo.findAssignmentForUpdate(inTenant)?.revokedAt.shouldNotBeNull()
        grantRepo
            .findHighestEndedSourceRevision(holder, "standard", BusinessSeedConstants.ADMIN_ROLE_ID, "tenant", tenantId)
            .shouldBe(5L)
        grantRepo
            .findHighestEndedSourceRevision(holder, "standard", BusinessSeedConstants.ADMIN_ROLE_ID, "business", null)
            .shouldBeNull()
        val pin = identityRepo.findReductionPin(BusinessReductionTarget.ASSIGNMENT, inTenant).shouldNotBeNull()
        pin.state shouldBe "REVOKED"
        pin.revision shouldBe 2L
        identityRepo.matchesReductionPin(pin).shouldBeTrue()
        identityRepo.matchesReductionPin(pin.copy(state = "DISABLED")).shouldBeFalse()
        identityRepo.matchesReductionPin(pin.copy(revision = pin.revision + 1)).shouldBeFalse()
        identityRepo.matchesReductionPin(pin.copy(id = UUID.randomUUID())).shouldBeFalse()
    }

    @Test
    fun `principal kind is mandatory and bound to the principal on both writes and kind changes`() {
        val principal = UUID.randomUUID()
        val owner = UUID.randomUUID()
        identityRepo.insertPrincipal(owner, "human")
        identityRepo.insertPrincipal(principal, "human")
        val assignment = assign(principal)
        val sql = """
            INSERT INTO business_auth.assignments
                (id, principal_id, role_namespace, role_id, standard_role_id, scope, provenance, valid_from)
            VALUES (gen_random_uuid(), ?, 'standard', ?, ?, 'business', 'test', clock_timestamp())
            """
        val role = BusinessSeedConstants.ADMIN_ROLE_ID
        assignmentSqlState("23502") { runtimeJdbc.update(sql, principal, role, role) }
        assignmentSqlState("23503") {
            runtimeJdbc.update("UPDATE business_auth.assignments SET principal_kind = 'service' WHERE id = ?", assignment)
        }
        assignmentSqlState("23503") {
            runtimeJdbc.update(
                "UPDATE business_auth.principals SET kind = 'service', owner_principal_id = ? WHERE id = ?",
                owner,
                principal,
            )
        }
        runtimeJdbc.queryForObject(
            "SELECT principal_kind FROM business_auth.assignments WHERE id = ?",
            String::class.java,
            assignment,
        ) shouldBe "human"
    }

    @Test
    fun `adjacent intervals are accepted and raw extensions and resumes into occupied intervals are refused`() {
        val tenant = UUID.randomUUID()
        installationRepo.insertTenant(tenant, "cardinality-test", "Cardinality test")
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        val first = assign(holder, "tenant", tenant, Duration.ofDays(-1))
        val boundary = installationRepo.currentDbTime().plus(Duration.ofDays(1))
        migratorJdbc.update("UPDATE business_auth.assignments SET valid_until = ? WHERE id = ?", Timestamp.from(boundary), first)
        val second =
            grantRepo
                .insertAssignment(
                    UUID.randomUUID(),
                    holder,
                    "standard",
                    BusinessSeedConstants.ADMIN_ROLE_ID,
                    null,
                    "tenant",
                    tenant,
                    "test",
                    boundary,
                    null,
                ).id
        grantRepo.lookupTenantAssignment(holder, tenant)?.assignment.shouldBeNull()
        grantRepo.tenantAssignments.grantRefusal(holder, tenant, boundary, null) shouldBe "overlapping_active_assignment"
        grantRepo.tenantAssignments.grantRefusal(holder, UUID.randomUUID(), boundary, null).shouldBeNull()
        assignmentSqlState("23P01") {
            runtimeJdbc.update("UPDATE business_auth.assignments SET valid_until = NULL WHERE id = ?", first)
        }

        grantRepo.updateAssignmentStatus(second, "DISABLED", 2, "changed")?.status shouldBe "DISABLED"
        runtimeJdbc.update("UPDATE business_auth.assignments SET valid_until = NULL WHERE id = ?", first) shouldBe 1
        assignmentSqlState("23P01") {
            runtimeJdbc.update("UPDATE business_auth.assignments SET status = 'ACTIVE' WHERE id = ?", second)
        }
        grantRepo.findAssignment(second)?.status shouldBe "DISABLED"
        grantRepo.findAssignment(first)?.validUntil.shouldBeNull()
    }

    @Test
    fun `an ended hold member without matched closure remains unsettled and cannot be resumed`() {
        val tenant = UUID.randomUUID()
        installationRepo.insertTenant(tenant, "held", "Held")
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        val assignment = assign(holder, "tenant", tenant)
        markHeld(assignment)
        grantRepo.findAssignmentUsability(assignment)?.tenantAssignmentConflict shouldBe true
        grantRepo.findAssignmentUsability(assignment)?.roleUsable shouldBe false
        grantRepo.updateAssignmentStatus(assignment, "DISABLED", 2, "changed")?.status shouldBe "DISABLED"
        grantRepo.tenantAssignments.recordHeldReduction(assignment, UUID.randomUUID(), UUID.randomUUID())

        grantRepo.tenantAssignments.releaseIfSettled(holder, tenant, UUID.randomUUID()).shouldBeNull()
        runtimeJdbc.queryForList(
            "SELECT phase FROM business_auth.assignment_hold_members WHERE assignment_id = ?",
            String::class.java,
            assignment,
        ) shouldBe listOf("ended")
        assignmentSqlState("23503") {
            runtimeJdbc.update("UPDATE business_auth.assignments SET status = 'ACTIVE' WHERE id = ?", assignment)
        }
    }

    @Test
    fun `settled closure releases the inventory and links the release to the original receipt`() {
        val tenant = UUID.randomUUID()
        installationRepo.insertTenant(tenant, "settled", "Settled")
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        val now = installationRepo.currentDbTime()
        identityRepo.upsertMembership(UUID.randomUUID(), tenant, holder, "ACTIVE", now.minusSeconds(60), null)
        val ended = assign(holder, "tenant", tenant, Duration.ofDays(-1))
        migratorJdbc.update("UPDATE business_auth.assignments SET valid_until = ? WHERE id = ?", Timestamp.from(now), ended)
        val survivor = assign(holder, "tenant", tenant)
        markHeld(ended, survivor)
        val disabled = grantRepo.updateAssignmentStatus(ended, "DISABLED", 2, "changed").shouldNotBeNull()
        val transition = UUID.randomUUID()
        val receipt = seedSettledGrantTransition(disabled, tenant, transition)
        val holds = grantRepo.tenantAssignments
        verifyReductionPin(ended, transition, receipt, disabled.sourceRevision)
        holds.recordHeldReduction(ended, receipt.id, transition)
        grantRepo.lookupTenantAssignment(holder, tenant)?.conflict shouldBe true
        holds.releaseIfSettled(holder, tenant, transition).shouldBeNull()

        val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(runtimeJdbc.dataSource)))
        transactions.executeWithoutResult {
            installationRepo.settleCommandReceipt(receipt.id, "APPLIED", receipt.resultRef, 2L) shouldBe 1
            holds.settledAssignment(ended).shouldBeTrue()
            holds.releaseIfSettled(holder, tenant, transition) shouldBe listOf(survivor)
            val audit =
                installationRepo.appendAuditEvent(
                    correlationId = receipt.correlationId,
                    action = "business.assignment_hold.released",
                    scope = "tenant",
                    tenantId = tenant,
                    outcome = "ALLOWED",
                    reasonCode = "assignment_intervals_reconciled",
                    evidenceRef = receipt.id.toString(),
                )
            holds.recordRelease(receipt.id, audit)
            runtimeJdbc.queryForObject(
                "SELECT hold_release_audit_id FROM business_auth.command_receipts WHERE id = ?",
                UUID::class.java,
                receipt.id,
            ) shouldBe audit
        }

        val current = grantRepo.lookupTenantAssignment(holder, tenant).shouldNotBeNull()
        current.conflict shouldBe false
        current.assignment?.id shouldBe survivor
        grantRepo.findAssignment(ended)?.status shouldBe "DISABLED"
        runtimeJdbc.queryForList("SELECT phase FROM business_auth.assignment_hold_members", String::class.java).shouldBeEmpty()
    }

    private fun verifyReductionPin(
        ended: UUID,
        transition: UUID,
        receipt: BusinessCommandReceiptRow,
        sourceRevision: Long,
    ) {
        val stored = grantRepo.assignmentCloses.closesOf(ended).single()
        stored.transitionId shouldBe transition
        stored.receiptId shouldBe receipt.id
        grantRepo.assignmentCloses.fence(checkNotNull(stored.key))?.owner shouldBe transition
        grantRepo.assignmentCloses.fence(checkNotNull(stored.key))?.epoch shouldBe 2L
        grantRepo.assignmentCloses.decisionsOf(transition).shouldBeEmpty()
        grantRepo.assignmentCloses.preserveReductionPin(
            receipt.id,
            transition,
            ended,
            checkNotNull(receipt.resultRef),
            sourceRevision,
        )
        grantRepo.assignmentCloses.preservePendingPin(receipt)
        grantRepo.assignmentCloses
            .closesOf(ended)
            .single()
            .originalPin shouldBe receipt.resultRef
    }

    @Test
    fun `restore work retains its generation across retries and stays completed after release`() {
        val tenant = UUID.randomUUID()
        installationRepo.insertTenant(tenant, "restore-work", "Restore work")
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        val ended = assign(holder, "tenant", tenant)
        markHeld(ended)
        val pair = BusinessAssignmentHeldPair(holder, tenant)
        val work = grantRepo.holdRecovery
        val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(runtimeJdbc.dataSource)))
        transactions.executeWithoutResult {
            val installation = installationRepo.lockInstallationForUpdate()
            work.requirePrimaryTransaction()
            identityRepo.lockPrincipalsForUpdate(listOf(holder))
            val row = checkNotNull(grantRepo.findAssignmentForUpdate(ended))
            val born = fixtureReceipt(installation, holder, "assignment.grant", "assignment:$ended", tenant)
            grantRepo.assignmentRestore.recordBirth(installationRepo.advanceRevision(), ended, born.id)
            val beforeRestore = installationRepo.lockInstallationForUpdate()
            val receipt = recordRestoreReceipt(beforeRestore, holder)
            val updated = installationRepo.advanceRevision(rotateRestoreEpoch = true)
            grantRepo.updateAssignmentStatus(ended, "REVOKED", row.sourceRevision + 1, "restored")
            val restore = grantRepo.assignmentRestore
            restore.recordBoundary(updated, receipt.id)
            restore.recordObservation(updated.installationId, receipt.id, row)
            val latest = checkNotNull(restore.latest(updated.installationId))
            latest.receiptId shouldBe receipt.id
            restore.bornAfter(updated.installationId, ended, latest).shouldBeFalse()
            restore
                .observationMatches(
                    updated.installationId,
                    receipt.id,
                    row.copy(
                        sourceRevision = row.sourceRevision + 1,
                        grantRevision = row.grantRevision + 1,
                    ),
                ).shouldBeTrue()
            restore.observationMatches(updated.installationId, receipt.id, row).shouldBeFalse()
            grantRepo.overlappingEndedTenantAssignments(holder, tenant, row.validFrom, null).map { it.id } shouldBe listOf(ended)
            grantRepo.heldTenantAssignments(pair).map { it.id } shouldBe listOf(ended)
            grantRepo.tenantAssignments.conflictsWithActiveOrHeld(holder, tenant, row.validFrom, null).shouldBeTrue()

            val episode = checkNotNull(work.stage(updated, pair, receipt.id))
            verifyHoldWorkLifecycle(updated, pair, receipt.id, ended, episode)
        }
    }

    private fun verifyHoldWorkLifecycle(
        updated: BusinessInstallationRow,
        pair: BusinessAssignmentHeldPair,
        receiptId: UUID,
        ended: UUID,
        episode: UUID,
    ) {
        val work = grantRepo.holdRecovery
        work.hasPending(updated.installationId, pair).shouldBeTrue()
        work.due(updated.installationId, 1).single().episodeId shouldBe episode
        work.due(UUID.randomUUID(), 1).shouldBeEmpty()
        work.lock(episode)?.attempts shouldBe 0
        work.defer(episode, attempts = 1, delaySeconds = 30)
        work.due(updated.installationId, 1).shouldBeEmpty()

        val activation = BusinessAssignmentHoldActivation(1, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), "history-end")
        work.stage(updated, pair, receiptId, activation) shouldBe episode
        work.lock(episode)?.activation shouldBe activation
        work.recordLink(episode, receiptId)
        work.recordLink(episode, receiptId)
        verifyRestoreEvidenceStorage(checkNotNull(grantRepo.findAssignment(ended)), updated, receiptId, activation)
        grantRepo.tenantAssignments.releaseVerified(pair) shouldBe emptyList()
        work.finish(episode, recordReleaseAudit(pair.principalId, pair.tenantId))
        work.stage(updated, pair, receiptId, activation).shouldBeNull()
        work.hasPending(updated.installationId, pair).shouldBeFalse()
        work.due(updated.installationId, 1).shouldBeEmpty()
    }

    private fun verifyRestoreEvidenceStorage(
        row: BusinessAssignmentRow,
        installation: BusinessInstallationRow,
        boundary: UUID,
        activation: BusinessAssignmentHoldActivation,
    ) {
        val tenant = checkNotNull(row.tenantId)
        val prior = seedSettledGrantTransition(row, tenant, UUID.randomUUID())
        val later = seedSettledGrantTransition(row, tenant, UUID.randomUUID())
        val closes = grantRepo.assignmentCloses
        closes.recordContinuation(
            later,
            installation.installationId,
            BusinessAssignmentContinuationRow(
                row.id,
                boundary,
                activation.allocationId,
                activation.epochId,
                row.sourceRevision,
                row.grantRevision,
                activation.historyEnd,
            ),
        )
        val priorId = checkNotNull(prior.transitionId)
        val laterId = checkNotNull(later.transitionId)
        val key = checkNotNull(closes.closesOf(row.id).single { it.transitionId == priorId }.key)
        val evidence =
            BusinessAssignmentDischargeRow(
                releaseReceiptId = activation.receiptId,
                assignmentId = row.id,
                failedTransitionId = priorId,
                completedTransitionId = laterId,
                failedReceiptId = prior.id,
                completedReceiptId = later.id,
                fenceKey = key,
                failedEpoch = 2,
                completedEpoch = 3,
                allocationId = activation.allocationId,
                recoveryEpochId = activation.epochId,
                restoreEpoch = installation.restoreEpoch,
                boundaryReceiptId = boundary,
                releaseRevision = activation.revision,
                historyEnd = activation.historyEnd,
                originalPin = checkNotNull(prior.resultRef),
                originalSourceRevision = row.sourceRevision,
                terminalWrites = "[]",
            )
        closes.recordDischarge(evidence).shouldBeTrue()
        closes.recordDischarge(evidence).shouldBeTrue()
        closes.recordDischarge(evidence.copy(historyEnd = "different-history")).shouldBeFalse()
    }

    private fun recordRestoreReceipt(
        installation: BusinessInstallationRow,
        caller: UUID,
    ): BusinessCommandReceiptRow =
        fixtureReceipt(installation, caller, "installation.restore_quarantine", "restore_quarantine:epoch=${installation.restoreEpoch + 1}")

    private fun fixtureReceipt(
        installation: BusinessInstallationRow,
        caller: UUID,
        kind: String,
        result: String,
        tenant: UUID? = null,
    ): BusinessCommandReceiptRow {
        val id = UUID.randomUUID()
        val digest = BusinessDigestSupport.sha256Hex(id.toString())
        return installationRepo.insertCommandReceipt(
            id = id,
            commandIdentityKey = digest,
            callerPrincipalId = caller,
            clientId = null,
            actorPrincipalId = null,
            scope = if (tenant == null) "business" else "tenant",
            tenantId = tenant,
            commandKind = kind,
            requestDigest = digest,
            state = "APPLIED",
            transitionId = null,
            resultRef = result,
            resultRevision = installation.authorizationRevision + 1,
            correlationId = UUID.randomUUID(),
        )
    }

    private fun recordReleaseAudit(
        holder: UUID,
        tenant: UUID,
    ): UUID =
        installationRepo.appendAuditEvent(
            correlationId = UUID.randomUUID(),
            action = "business.assignment_hold.released",
            scope = "tenant",
            tenantId = tenant,
            subjectPrincipalId = holder,
            outcome = "ALLOWED",
            reasonCode = "assignment_intervals_reconciled",
        )

    private fun markHeld(
        first: UUID,
        second: UUID = first,
    ) {
        val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(migratorJdbc.dataSource)))
        transactions.executeWithoutResult {
            migratorJdbc.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold DEFERRED")
            migratorJdbc.update(
                """
                INSERT INTO business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase)
                SELECT a.id, a.principal_id, a.tenant_id, phase
                  FROM business_auth.assignments a CROSS JOIN (VALUES ('active'), ('ended')) phases(phase)
                 WHERE a.id IN (?, ?)
                """,
                first,
                second,
            )
            migratorJdbc.update("UPDATE business_auth.assignments SET hold_assignment_id = id WHERE id IN (?, ?)", first, second)
            migratorJdbc.execute("SET CONSTRAINTS business_auth.ex_business_assignments_tenant_hold IMMEDIATE")
        }
    }

    private fun seedSettledGrantTransition(
        ended: BusinessAssignmentRow,
        tenant: UUID,
        transition: UUID,
    ): BusinessCommandReceiptRow {
        val identity = BusinessDigestSupport.sha256Hex(transition.toString())
        migratorJdbc.update(
            """
            WITH input AS (SELECT ?::uuid AS id, decode(?, 'hex') AS digest, ?::text AS holder,
                                  ?::text AS tenant, ?::text AS assignment, ?::text AS target),
            inserted AS (
                INSERT INTO public.write_transitions (
                    transition_id, command_id, command_digest, caller_kind, caller_id, client_id, subject_id,
                    action, namespace, scope, tenant_id, target_ref, target_pins_json,
                    original_proof_digest, proof_kind, proof_digest, proof_expires_at,
                    expected_revision, pending_revision, active_revision, state, created_at, completed_at,
                    authority_namespace, authority_kind, authority_id
                )
                SELECT id, digest, digest, 'human', holder, 'fixture', holder,
                       'grant.remove', 'business', 'tenant', tenant, target, '{"v":1,"action":"grant.remove"}'::jsonb,
                       digest, 'admin', digest, now() + interval '1 minute',
                       1, 2, 2, 'completed', now(), now(), 'business', 'grant', assignment
                  FROM input RETURNING transition_id, command_id
            ), closed AS (
                INSERT INTO public.write_fences (fence_key, epoch, closed, transition_id)
                SELECT command_id, 2, true, transition_id FROM inserted RETURNING fence_key, epoch, transition_id
            )
            INSERT INTO public.write_transition_fences (transition_id, fence_key, advanced_epoch)
            SELECT transition_id, fence_key, epoch FROM closed
            """,
            transition,
            identity,
            ended.principalId.toString(),
            tenant.toString(),
            ended.id.toString(),
            "business:assignment.disable:$identity",
        )
        return installationRepo.insertCommandReceipt(
            id = UUID.randomUUID(),
            commandIdentityKey = identity,
            callerPrincipalId = ended.principalId,
            clientId = null,
            actorPrincipalId = null,
            scope = "tenant",
            tenantId = tenant,
            commandKind = "assignment.disable",
            requestDigest = identity,
            state = "PENDING",
            transitionId = transition,
            resultRef = BusinessReductionPin(BusinessReductionTarget.ASSIGNMENT, ended.id, ended.status, ended.grantRevision).resultRef,
            resultRevision = 2L,
            correlationId = UUID.randomUUID(),
        )
    }

    private fun assignmentSqlState(
        expected: String,
        attempt: () -> Unit,
    ) {
        val failure = shouldThrow<DataIntegrityViolationException> { attempt() }
        (failure.mostSpecificCause as SQLException).sqlState shouldBe expected
    }

    @Test
    fun `a reduction reference needs one known target a UUID a state and a positive revision`() {
        val id = UUID.randomUUID()
        val pin = BusinessReductionPin(BusinessReductionTarget.ASSIGNMENT, id, "REVOKED", 2L)
        BusinessReductionPin.parse(pin.resultRef) shouldBe pin
        val malformed =
            listOf(
                null,
                "assignment:$id:REVOKED",
                "unknown:$id:REVOKED:2",
                "assignment:1-2-3-4-5:REVOKED:2",
                "assignment:$id: :2",
                "assignment:$id:REVOKED:0",
                "assignment:$id:REVOKED:two",
                "assignment:$id:REVOKED:2:3",
            )
        malformed.forEach { BusinessReductionPin.parse(it).shouldBeNull() }
    }

    @Test
    fun `privilege includes future grants and excludes expired disabled and ordinary grants`() {
        val active = UUID.randomUUID()
        val future = UUID.randomUUID()
        val expired = UUID.randomUUID()
        val disabled = UUID.randomUUID()
        val ordinary = UUID.randomUUID()
        listOf(active, future, expired, disabled, ordinary).forEach { identityRepo.insertPrincipal(it, "human") }
        assign(active)
        assign(future, startsIn = Duration.ofDays(1))
        val expiredGrant = assign(expired, startsIn = Duration.ofDays(-2))
        migratorJdbc.update(
            "UPDATE business_auth.assignments SET valid_until = clock_timestamp() - INTERVAL '1 day' WHERE id = ?",
            expiredGrant,
        ) shouldBe 1
        grantRepo.updateAssignmentStatus(assign(disabled), "DISABLED", 2L, "test")
        assignOrdinaryRole(ordinary)

        listOf(active, future).forEach { grantRepo.isPrivilegedPrincipal(it).shouldBeTrue() }
        listOf(expired, disabled, ordinary, UUID.randomUUID()).forEach { grantRepo.isPrivilegedPrincipal(it).shouldBeFalse() }
    }

    private fun assignOrdinaryRole(principal: UUID) {
        val owner = UUID.randomUUID()
        val permission = UUID.randomUUID()
        val role = UUID.randomUUID()
        val content = """{"v":1}"""
        val digest = BusinessDigestSupport.sha256Hex(content)
        definitionRepo.insertPermissionVersion(permission, "ordinary.read", owner, 1, "RELEASED", content, digest, true, false)
        definitionRepo.insertStandardRoleVersion(role, "ordinary.reader", owner, 1, "RELEASED", content, digest, setOf(permission to 1))
        definitionRepo.upsertActiveManifestEntry("permission", permission, 1, 2L)
        definitionRepo.upsertActiveManifestEntry("standard_role", role, 1, 2L)
        grantRepo.insertAssignment(
            UUID.randomUUID(),
            principal,
            "standard",
            role,
            null,
            "business",
            null,
            "test",
            installationRepo.currentDbTime(),
            null,
        )
    }

    @Test
    fun `installation approvals audit and drafts answer what they stored`() {
        installationRepo.findInstallation()?.authorizationRevision shouldBe 1L
        installationRepo.lockInstallationForShare()?.serviceState shouldBe "ENABLED"
        installationRepo.findTransitionId("business:none").shouldBeNull()
        installationRepo.transitionHasPendingWrites(UUID.randomUUID()).shouldBeFalse()
        installationRepo.findCommandReceipt("unknown").shouldBeNull()

        val initiator = UUID.randomUUID()
        val approver = UUID.randomUUID()
        identityRepo.insertPrincipal(initiator, "human")
        identityRepo.insertPrincipal(approver, "human")
        val approvalId = UUID.randomUUID()
        val digest = BusinessDigestSupport.sha256Hex("change")
        val expires = installationRepo.currentDbTime().plusSeconds(300)
        installationRepo.insertApproval(approvalId, initiator, approver, "business", null, digest, REVISIONS, expires)
        installationRepo.findApproval(approvalId)?.expectedRevisionsJson.shouldNotBeNull() shouldContain "authorization_revision"
        installationRepo.findApproval(UUID.randomUUID()).shouldBeNull()

        val correlation = UUID.randomUUID()
        installationRepo.appendAuditEvent(
            correlationId = correlation,
            action = "tenant.create",
            scope = "business",
            outcome = "DENIED",
            reasonCode = "caller_not_authorized",
            callerId = initiator.toString(),
            beforeRevision = 1L,
        )
        runtimeJdbc.queryForObject(
            "SELECT reason_code FROM business_auth.audit_events WHERE correlation_id = ?",
            String::class.java,
            correlation,
        ) shouldBe "caller_not_authorized"

        val target = UUID.randomUUID()
        installationRepo.findLatestSetupOperator(target).shouldBeNull()
        setupService.issueBootstrapProof(BusinessSetupIssueRequest(target, "op-9", null, "ticket-9", "initial_bootstrap"))
        installationRepo.findLatestSetupOperator(target) shouldBe "op-9"

        val permId = UUID.randomUUID()
        val content = """{"v":2}"""
        val contentDigest = BusinessDigestSupport.sha256Hex(content)
        definitionRepo.insertPermissionVersion(permId, "reports.read", UUID.randomUUID(), 1, "DRAFT", content, contentDigest, true, false)
        definitionRepo.findCodeOwners("reports.read").map { it.ownerId } shouldBe listOf(permId)
        definitionRepo.releaseDraft("permission", permId, 1) shouldBe 1
        definitionRepo.releaseDraft("permission", permId, 1) shouldBe 0
        definitionRepo.findDefinitionVersion("permission", permId, 1)?.status shouldBe "RELEASED"
        definitionRepo.findSelectedVersion("permission", permId).shouldBeNull()
        definitionRepo.upsertActiveManifestEntry("permission", permId, 1, 2L)
        definitionRepo.findSelectedVersion("permission", permId) shouldBe 1

        val customRoleId = UUID.randomUUID()
        customRoleRepo.createCustomRole(customRoleId, "custom.reports")
        customRoleRepo.findCustomRole(customRoleId)?.status shouldBe "ACTIVE"
        customRoleRepo.insertCustomRoleVersion(customRoleId, 1, "DRAFT", content, contentDigest, setOf(permId to 1))
        customRoleRepo.releaseCustomRoleVersion(customRoleId, 1) shouldBe 1
        customRoleRepo.findCustomRoleVersion(customRoleId, 1)?.status shouldBe "RELEASED"
    }

    @Test
    fun `setup refuses a target that is not an active human or already administers`() {
        val disabled = UUID.randomUUID()
        identityRepo.insertPrincipal(disabled, "human")
        identityRepo.updatePrincipalStatus(disabled, "DISABLED")
        val service = UUID.randomUUID()
        val owner = UUID.randomUUID()
        identityRepo.insertPrincipal(owner, "human")
        identityRepo.insertPrincipal(service, "service", ownerPrincipalId = owner)
        val holder = UUID.randomUUID()
        identityRepo.insertPrincipal(holder, "human")
        // Not usable before tomorrow, so bootstrap is still open and only the target's own interval refuses it.
        assign(holder, startsIn = Duration.ofDays(1))

        val refusals = listOf(disabled to "principal_ineligible", service to "principal_ineligible", holder to "principal_conflict")
        refusals.forEach { (target, code) ->
            val request = BusinessSetupIssueRequest(target, "op-x", null, "ticket-$target", "initial_bootstrap")
            shouldThrow<BusinessSetupException> { setupService.issueBootstrapProof(request) }.code shouldBe code
        }
        val confirm = BusinessSetupConfirmRequest(proofToken = "secret-marker", targetPrincipalId = holder)
        confirm.toString() shouldNotContain "secret-marker"
    }

    private fun assign(
        principalId: UUID,
        scope: String = "business",
        tenantId: UUID? = null,
        startsIn: Duration = Duration.ZERO,
    ): UUID =
        grantRepo
            .insertAssignment(
                UUID.randomUUID(),
                principalId,
                "standard",
                BusinessSeedConstants.ADMIN_ROLE_ID,
                null,
                scope,
                tenantId,
                "test",
                installationRepo.currentDbTime().plus(startsIn),
                null,
            ).id

    private fun seedBusinessBinding(
        principalId: UUID,
        email: String,
        subject: String,
    ): UUID {
        val identityId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        migratorJdbc.update(
            """
            INSERT INTO public.auth_identities (
                id, normalized_email, side, local_account_id, state, ever_active, generation, revision
            ) VALUES (?, ?, 'business', ?, 'ACTIVE', TRUE, nextval('public.auth_directory_generation_seq'), 1)
            """.trimIndent(),
            identityId,
            email,
            principalId,
        )
        migratorJdbc.update(
            """
            INSERT INTO public.auth_identity_bindings (
                id, identity_id, side, local_account_id, provider_id, provider_revision,
                namespace_kind, namespace_value, subject, state, ever_active, generation, revision
            ) VALUES (
                ?, ?, 'business', ?, '00000000-0000-4000-8000-00000000a001', 1,
                'oidc_issuer', 'https://idp.example', ?, 'PENDING', FALSE,
                nextval('public.auth_directory_generation_seq'), 1
            )
            """.trimIndent(),
            bindingId,
            identityId,
            principalId,
            subject,
        )
        return bindingId
    }

    private companion object {
        const val REVISIONS = """{"authorization_revision":1}"""
    }
}
