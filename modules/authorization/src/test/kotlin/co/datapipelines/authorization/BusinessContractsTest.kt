package co.datapipelines.authorization

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class BusinessContractsTest {
    @Test
    fun `an administration proof cannot name its caller as actor`() {
        val caller = UUID.randomUUID()
        val proof = BusinessAdminProof(caller, actorPrincipalId = UUID.randomUUID(), retryId = "r1")
        val message = "actorPrincipalId must differ from callerPrincipalId"
        shouldThrow<IllegalArgumentException> {
            BusinessAdminProof(caller, actorPrincipalId = caller, retryId = "r1")
        }.message shouldBe message
        shouldThrow<IllegalArgumentException> {
            proof.copy(actorPrincipalId = caller)
        }.message shouldBe message
    }

    @Test
    fun `seed pins expose exact built-in IDs and six administration permissions without acting or blanket power`() {
        BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS shouldContainExactly
            linkedMapOf(
                BusinessSeedPins.PROVIDERS_CONFIGURE_ID to "providers.configure",
                BusinessSeedPins.CLIENTS_MANAGE_ID to "clients.manage",
                BusinessSeedPins.SERVICES_MANAGE_ID to "services.manage",
                BusinessSeedPins.PRINCIPALS_MANAGE_ID to "principals.manage",
                BusinessSeedPins.TENANTS_MANAGE_ID to "tenants.manage",
                BusinessSeedPins.ASSIGNMENTS_MANAGE_ID to "assignments.manage",
            )
        BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.contains(BusinessSeedPins.PRINCIPAL_IMPERSONATE_CODE) shouldBe false
        BusinessSeedPins.RESERVED_SUPPORT_PERMISSIONS shouldBe setOf("principal.impersonate")
        BusinessSeedPins.BUSINESS_ADMIN_ROLE_CODE shouldBe "business.admin"
        BusinessSeedPins.BUSINESS_ADMIN_ROLE_VERSION shouldBe 1
        BusinessSeedPins.INITIAL_GENERATION shouldBe 1L
        BusinessSeedPins.DEFAULT_TENANT_CODE shouldBe "default"
    }

    @Test
    fun `business error codes map strictly to F01 application errors and HTTP statuses`() {
        BusinessError.INVALID_INPUT.code shouldBe "application.invalid_input"
        BusinessError.INVALID_INPUT.httpStatus shouldBe 400
        BusinessError.UNAUTHENTICATED.code shouldBe "application.invalid_token"
        BusinessError.UNAUTHENTICATED.httpStatus shouldBe 401
        BusinessError.DENIED.code shouldBe "application.not_allowed"
        BusinessError.DENIED.httpStatus shouldBe 403
        BusinessError.CONCEALED.code shouldBe "application.not_found"
        BusinessError.CONCEALED.httpStatus shouldBe 404
        BusinessError.CONFLICT.code shouldBe "application.conflict"
        BusinessError.CONFLICT.httpStatus shouldBe 409
        BusinessError.CONTEXT_CHANGED.code shouldBe "application.context_changed"
        BusinessError.CONTEXT_CHANGED.httpStatus shouldBe 409
        BusinessError.IMPAIRED.code shouldBe "application.unavailable"
        BusinessError.IMPAIRED.httpStatus shouldBe 503
    }

    @Test
    fun `identity and client enum wire codecs round-trip and reject unknown values`() {
        verifyEnumCodec(BusinessPrincipalKind.entries, { it.wire }, BusinessPrincipalKind::fromWire)
        verifyEnumCodec(BusinessPrincipalStatus.entries, { it.wire }, BusinessPrincipalStatus::fromWire)
        verifyEnumCodec(BusinessIdentityLinkStatus.entries, { it.wire }, BusinessIdentityLinkStatus::fromWire)
        verifyEnumCodec(BusinessMembershipStatus.entries, { it.wire }, BusinessMembershipStatus::fromWire)
        verifyEnumCodec(BusinessClientKind.entries, { it.wire }, BusinessClientKind::fromWire)
        verifyEnumCodec(BusinessClientAdmissionStatus.entries, { it.wire }, BusinessClientAdmissionStatus::fromWire)
        verifyEnumCodec(BusinessTenantStatus.entries, { it.wire }, BusinessTenantStatus::fromWire)
    }

    @Test
    fun `scope, role, definition, assignment and session enum wire codecs round-trip and reject unknown values`() {
        verifyEnumCodec(BusinessScopeKind.entries, { it.wire }, BusinessScopeKind::fromWire)
        verifyEnumCodec(BusinessRoleNamespace.entries, { it.wire }, BusinessRoleNamespace::fromWire)
        verifyEnumCodec(BusinessDefinitionKind.entries, { it.wire }, BusinessDefinitionKind::fromWire)
        verifyEnumCodec(BusinessDefinitionStatus.entries, { it.wire }, BusinessDefinitionStatus::fromWire)
        verifyEnumCodec(BusinessAssignmentStatus.entries, { it.wire }, BusinessAssignmentStatus::fromWire)
        verifyEnumCodec(BusinessCustomRoleStatus.entries, { it.wire }, BusinessCustomRoleStatus::fromWire)
        verifyEnumCodec(BusinessSessionState.entries, { it.wire }, BusinessSessionState::fromWire)
    }

    @Test
    fun `scope and interval invariants enforce tenant requirement, adjacent non-overlap, and bounds`() {
        val tenantA = UUID.randomUUID()
        val tenantB = UUID.randomUUID()
        val scopeA = BusinessScope.tenant(tenantA)
        val scopeB = BusinessScope.tenant(tenantB)

        BusinessScope.BUSINESS.covers(BusinessScope.BUSINESS) shouldBe true
        BusinessScope.BUSINESS.covers(scopeA) shouldBe true
        scopeA.covers(scopeA) shouldBe true
        scopeA.covers(scopeB) shouldBe false
        scopeA.covers(BusinessScope.BUSINESS) shouldBe false

        shouldThrow<IllegalArgumentException> { BusinessScope(BusinessScopeKind.TENANT, null) }
        shouldThrow<IllegalArgumentException> { BusinessScope(BusinessScopeKind.BUSINESS, tenantA) }

        val t0 = Instant.parse("2026-01-01T00:00:00Z")
        val t1 = Instant.parse("2026-02-01T00:00:00Z")
        val t2 = Instant.parse("2026-03-01T00:00:00Z")

        shouldThrow<IllegalArgumentException> { ValidityInterval(t1, t1) }
        shouldThrow<IllegalArgumentException> { ValidityInterval(t2, t1) }

        val first = ValidityInterval(t0, t1)
        val adjacent = ValidityInterval(t1, t2)
        val unbounded = ValidityInterval(t1, null)

        first.isActiveAt(t0) shouldBe true
        first.isActiveAt(t1) shouldBe false
        unbounded.isActiveAt(t2) shouldBe true
        first.overlaps(adjacent) shouldBe false
        adjacent.overlaps(first) shouldBe false
        first.overlaps(unbounded) shouldBe false
        adjacent.overlaps(unbounded) shouldBe true
        first.overlaps(ValidityInterval(t0.plusSeconds(1), t2)) shouldBe true

        first.withinBound(null) shouldBe true
        first.withinBound(t1) shouldBe true
        first.withinBound(t0.plusSeconds(10)) shouldBe false
        unbounded.withinBound(t2) shouldBe false
        unbounded.withinBound(null) shouldBe true

        val pair = RoleGenerationPair(BusinessRoleNamespace.STANDARD, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, 2L, 3L)
        pair.perRoleGeneration shouldBe 2L
        shouldThrow<IllegalArgumentException> { RoleGenerationPair(BusinessRoleNamespace.STANDARD, UUID.randomUUID(), 0L, 1L) }
        shouldThrow<IllegalArgumentException> { RoleGenerationPair(BusinessRoleNamespace.STANDARD, UUID.randomUUID(), 1L, 0L) }

        val pin = PermissionVersionPin(BusinessSeedPins.CLIENTS_MANAGE_ID, 1)
        pin.permissionVersion shouldBe 1
        shouldThrow<IllegalArgumentException> { PermissionVersionPin(UUID.randomUUID(), 0) }
    }

    @Test
    fun `directory and grant store fixtures resolve and reject cleanly`() {
        val p1 = UUID.randomUUID()
        val p2 = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val serviceId = UUID.randomUUID()
        val linkId = UUID.randomUUID()

        val principal = BusinessPrincipalRecord(p1, BusinessPrincipalKind.HUMAN, BusinessPrincipalStatus.ACTIVE, null, 1L)
        val link = BusinessIdentityLinkRecord(linkId, p1, "https://idp.example", "sub-1", BusinessIdentityLinkStatus.ACTIVE, 1L, 1L)
        val mapping = BusinessServiceMappingRecord(clientId, serviceId, 1L)
        val directory = InMemoryBusinessDirectory(listOf(principal), listOf(link), listOf(mapping))

        directory.lookup("https://idp.example", "sub-1").shouldBeInstanceOf<BusinessDirectoryLookupResult.Found>().principal shouldBe
            principal
        directory.lookup("https://idp.example", "missing") shouldBe BusinessDirectoryLookupResult.NotFound
        directory.findPrincipal(p1) shouldBe principal
        directory.findPrincipal(UUID.randomUUID()).shouldBeNull()
        directory.findServiceByClient(clientId) shouldBe mapping
        directory.findServiceByClient(UUID.randomUUID()).shouldBeNull()

        val resolveReq =
            BusinessGrantResolveRequest(p1, clientId, "https://api.example/business", UUID.randomUUID(), p2, UUID.randomUUID())
        shouldThrow<IllegalArgumentException> { BusinessGrantResolveRequest(p1, clientId, "", UUID.randomUUID()) }
        shouldThrow<IllegalArgumentException> { BusinessGrantResolveRequest(p1, clientId, "aud", UUID.randomUUID(), p1) }
        val grantStore = InMemoryBusinessGrantStore(emptyMap())
        grantStore.resolve(resolveReq) shouldBe BusinessGrantResolution.Rejected(BusinessError.DENIED, "assignment_inactive")
    }

    @Test
    fun `definitions fixture validates staging, idempotency, and owner mismatch`() {
        val permId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        val digest = "a".repeat(64)
        val defs = InMemoryBusinessDefinitions(authorizationRevision = 2L, restoreEpoch = 3L)

        assertInvalidStageRequests(permId, wsId, digest)

        val permReq =
            StageDefinitionRequest(
                BusinessDefinitionKind.PERMISSION,
                permId,
                "items.read",
                wsId,
                1,
                BusinessDefinitionStatus.RELEASED,
                """{"code":"items.read"}""",
                digest,
                delegable = true,
            )
        defs.stage(permReq).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
        defs.stage(permReq).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
        defs.stage(permReq.copy(contentDigest = "b".repeat(64))) shouldBe
            BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "version_digest_conflict")
        defs.stage(permReq.copy(ownerWorkspaceId = UUID.randomUUID())) shouldBe
            BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "owner_workspace_mismatch")
        defs.stage(permReq.copy(version = 2, code = "items.renamed")) shouldBe
            BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "definition_code_immutable")

        val draft = permReq.copy(version = 2, status = BusinessDefinitionStatus.DRAFT)
        defs
            .stage(draft)
            .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
            .value.status shouldBe
            BusinessDefinitionStatus.DRAFT
        defs
            .stage(draft.copy(status = BusinessDefinitionStatus.RELEASED))
            .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
            .value.status shouldBe BusinessDefinitionStatus.RELEASED
    }

    @Test
    fun `the administration proof carries no authority a caller could assert about itself`() {
        val fields =
            BusinessAdminProof::class.java.declaredFields
                .map { it.name }
                .toSet()
        fields.contains("callerPrincipalId") shouldBe true
        fields.intersect(setOf("capabilities", "callerScope", "delegablePermissions", "callerValidUntil")) shouldBe emptySet()
    }

    @Test
    fun `controlled authority fails closed with one unconfigured reason per kind`() {
        val reasons =
            BusinessControlledAuthorityKind.entries.map { kind ->
                BusinessControlledAuthority.FAIL_CLOSED
                    .check(kind, UUID.randomUUID(), BusinessScope.BUSINESS)
                    .shouldBeInstanceOf<BusinessControlledAuthorityAnswer.Unavailable>()
                    .reason
            }
        reasons shouldContainExactly
            listOf(
                "definition_authority_unconfigured",
                "approval_authority_unconfigured",
                "acting_authority_unconfigured",
                "cache_eviction_authority_unconfigured",
            )
    }

    @Test
    fun `definitions fixture exposes snapshots and reverse permission references`() {
        val permId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val policyId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        val digest = "a".repeat(64)
        val defs = InMemoryBusinessDefinitions(authorizationRevision = 2L, restoreEpoch = 3L)
        defs
            .stage(
                StageDefinitionRequest(
                    BusinessDefinitionKind.PERMISSION,
                    permId,
                    "items.read",
                    wsId,
                    1,
                    BusinessDefinitionStatus.RELEASED,
                    """{"code":"items.read"}""",
                    digest,
                    delegable = true,
                ),
            ).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
        defs
            .stage(
                StageDefinitionRequest(
                    BusinessDefinitionKind.STANDARD_ROLE,
                    roleId,
                    "items.viewer",
                    wsId,
                    1,
                    BusinessDefinitionStatus.RELEASED,
                    """{"code":"items.viewer"}""",
                    digest,
                    permissionPins = setOf(PermissionVersionPin(permId, 1)),
                ),
            ).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
        defs
            .stage(
                StageDefinitionRequest(
                    BusinessDefinitionKind.POLICY,
                    policyId,
                    "items.read.policy",
                    wsId,
                    1,
                    BusinessDefinitionStatus.RELEASED,
                    """{"code":"items.read.policy"}""",
                    digest,
                    permissionPins = setOf(PermissionVersionPin(permId, 1)),
                ),
            ).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()

        val snap = defs.snapshot(2L).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<BusinessDefinitionSnapshot>>().value
        snap.versions.size shouldBe 3
        snap.reverseReferencesByPermission[permId]?.standardRoles shouldBe setOf(roleId to 1)
        snap.reverseReferencesByPermission[permId]?.policies shouldBe setOf(policyId to 1)
        defs.snapshot(99L) shouldBe BusinessDefinitionOutcome.Rejected(BusinessError.CONFLICT, "authorization_revision_mismatch")
        val refs =
            defs.reverseReferences(permId, 1).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<PermissionReverseReferences>>().value
        refs.standardRoles shouldContainExactly setOf(roleId to 1)
    }

    @Test
    fun `occupancy port fails closed and administration commands carry distinct kinds and valid scopes`() {
        val p1 = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val serviceId = UUID.randomUUID()
        val linkId = UUID.randomUUID()
        val tenantId = UUID.randomUUID()
        val permId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val wsId = UUID.randomUUID()
        val digest = "a".repeat(64)
        val interval = BusinessFixtureFactory.unboundedInterval()

        BusinessDomainOccupancy.FAIL_CLOSED.checkNonDefaultTenants(setOf(tenantId)) shouldBe
            DomainOccupancyEvidence.Unavailable("domain_occupancy_unconfigured")
        shouldThrow<IllegalArgumentException> { DomainOccupancyEvidence.Occupied(emptySet()) }
        DomainOccupancyEvidence.Occupied(setOf(tenantId)).tenantIds shouldBe setOf(tenantId)

        shouldThrow<IllegalArgumentException> {
            BusinessAdminProof(p1, retryId = "")
        }

        val commands = allSampleCommands(p1, clientId, serviceId, linkId, tenantId, permId, roleId, wsId, digest, interval)
        commands.map { it.commandKind }.distinct().size shouldBe commands.size
        commands.forEach { cmd ->
            val expectedKind = if (cmd.scope.tenantId != null) BusinessScopeKind.TENANT else BusinessScopeKind.BUSINESS
            cmd.scope.kind shouldBe expectedKind
        }

        val receipt = BusinessFixtureFactory.sampleReceipt("tenant.create", 2L)
        receipt.resultingRevision shouldBe 2L
        BusinessAdminOutcome.Applied(receipt).receipt shouldBe receipt
        BusinessAdminOutcome.Pending(receipt, UUID.randomUUID(), "/status").receipt shouldBe receipt
        BusinessAdminOutcome.Rejected(BusinessError.CONFLICT, "revision_mismatch", receipt.correlationId).error shouldBe
            BusinessError.CONFLICT
        DomainOccupancyEvidence.Empty shouldBe DomainOccupancyEvidence.Empty
    }

    @Test
    fun `generation and pin value invariants are enforced`() {
        val permId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        shouldThrow<IllegalArgumentException> { RoleGenerationPair(BusinessRoleNamespace.STANDARD, roleId, 0L, 1L) }
        shouldThrow<IllegalArgumentException> { RoleGenerationPair(BusinessRoleNamespace.STANDARD, roleId, 1L, 0L) }
        shouldThrow<IllegalArgumentException> { PermissionVersionPin(permId, 0) }
        val defs = InMemoryBusinessDefinitions()
        defs.snapshot().shouldBeInstanceOf<BusinessDefinitionOutcome.Success<BusinessDefinitionSnapshot>>()
        defs.reverseReferences(permId).shouldBeInstanceOf<BusinessDefinitionOutcome.Success<PermissionReverseReferences>>()
    }

    @Test
    fun `directory orphan link returns NotFound and grant store returns seeded resolution`() {
        val p1 = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val tenantId = UUID.randomUUID()
        val roleId = UUID.randomUUID()
        val assignmentId = UUID.randomUUID()
        val now = Instant.parse("2026-06-01T00:00:00Z")
        val orphanLink =
            BusinessIdentityLinkRecord(UUID.randomUUID(), p1, "https://idp.example", "orphan", BusinessIdentityLinkStatus.ACTIVE, 1L, 1L)
        InMemoryBusinessDirectory(emptyList(), listOf(orphanLink)).lookup("https://idp.example", "orphan") shouldBe
            BusinessDirectoryLookupResult.NotFound
        val req = BusinessGrantResolveRequest(p1, clientId, "https://api.example/business", assignmentId)
        val principal = BusinessPrincipalRecord(p1, BusinessPrincipalKind.HUMAN, BusinessPrincipalStatus.ACTIVE, null, 1L)
        val admission =
            BusinessClientAdmissionRecord(
                UUID.randomUUID(),
                clientId,
                p1,
                "https://api.example/business",
                BusinessClientAdmissionStatus.ACTIVE,
                1L,
            )
        val assignment =
            BusinessAssignmentRecord(
                assignmentId,
                p1,
                BusinessRoleNamespace.STANDARD,
                roleId,
                null,
                BusinessScope.tenant(tenantId),
                BusinessAssignmentStatus.ACTIVE,
                "admin",
                1L,
                1L,
                BusinessFixtureFactory.unboundedInterval(now),
            )
        val resolved =
            BusinessGrantResolution.Resolved(
                principal,
                null,
                null,
                admission,
                assignment,
                BusinessRoleNamespace.STANDARD,
                roleId,
                1,
                1L,
                RoleGenerationPair(BusinessRoleNamespace.STANDARD, roleId, 1L, 1L),
                1L,
                1L,
                now,
            )
        val tenantResolved = TenantAssignmentResult.Resolved(assignment, 1, 1L, now)
        val grants = InMemoryBusinessGrantStore(mapOf(req to resolved), mapOf((p1 to tenantId) to tenantResolved))
        grants.resolve(req) shouldBe resolved
        grants.current(p1, tenantId) shouldBe tenantResolved
        grants.current(p1, UUID.randomUUID()) shouldBe TenantAssignmentResult.Rejected(BusinessError.DENIED, "assignment_inactive")
    }

    private fun <E> verifyEnumCodec(
        entries: List<E>,
        toWire: (E) -> String,
        fromWire: (String) -> E,
    ) {
        entries.forEach { fromWire(toWire(it)) shouldBe it }
        shouldThrow<IllegalArgumentException> { fromWire("__unknown_wire__") }
    }

    private fun assertInvalidStageRequests(
        permId: UUID,
        wsId: UUID,
        digest: String,
    ) {
        val kind = BusinessDefinitionKind.PERMISSION
        val rel = BusinessDefinitionStatus.RELEASED
        shouldThrow<IllegalArgumentException> { StageDefinitionRequest(kind, permId, "", wsId, 1, rel, "{}", digest) }
        shouldThrow<IllegalArgumentException> { StageDefinitionRequest(kind, permId, "p.read", wsId, 0, rel, "{}", digest) }
        shouldThrow<IllegalArgumentException> { StageDefinitionRequest(kind, permId, "p.read", wsId, 1, rel, "", digest) }
        shouldThrow<IllegalArgumentException> { StageDefinitionRequest(kind, permId, "p.read", wsId, 1, rel, "{}", "bad") }
        shouldThrow<IllegalArgumentException> {
            StageDefinitionRequest(
                kind,
                permId,
                "p.read",
                wsId,
                1,
                rel,
                "{}",
                digest,
                permissionPins = setOf(PermissionVersionPin(UUID.randomUUID(), 1)),
            )
        }
    }

    @Suppress("LongParameterList")
    private fun allSampleCommands(
        p1: UUID,
        clientId: UUID,
        serviceId: UUID,
        linkId: UUID,
        tenantId: UUID,
        permId: UUID,
        roleId: UUID,
        wsId: UUID,
        digest: String,
        interval: ValidityInterval,
    ): List<BusinessAdminCommand> =
        listOf(
            BusinessAdminCommand.CreateTenant(tenantId, "t1", "Tenant 1"),
            BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED),
            BusinessAdminCommand.SetMultiTenantMode(true),
            BusinessAdminCommand.CreatePrincipal(p1, BusinessPrincipalKind.HUMAN),
            BusinessAdminCommand.SetPrincipalStatus(p1, BusinessPrincipalStatus.DISABLED, "test"),
            BusinessAdminCommand.CreatePendingIdentityLink(linkId, p1, "iss", "sub"),
            BusinessAdminCommand.ActivateIdentityLink(linkId, 2L),
            BusinessAdminCommand.RevokeIdentityLink(linkId, 3L, "revoked"),
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantId, p1, BusinessMembershipStatus.ACTIVE, interval),
            BusinessAdminCommand.RegisterClient(clientId, "c1", BusinessClientKind.BROWSER),
            BusinessAdminCommand.SetClientEnabled(clientId, false, "off"),
            BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), clientId, p1, "aud", BusinessClientAdmissionStatus.ACTIVE),
            BusinessAdminCommand.BindServiceClient(clientId, serviceId),
            BusinessAdminCommand.UpsertDatasourceBinding(UUID.randomUUID(), wsId, "primary", "pg_1"),
            BusinessAdminCommand.CreateCustomRole(roleId, "custom.one"),
            BusinessAdminCommand.StageCustomRoleVersion(
                roleId,
                1,
                BusinessDefinitionStatus.RELEASED,
                "{}",
                digest,
                setOf(PermissionVersionPin(permId, 1)),
            ),
            BusinessAdminCommand.ActivateCustomRoleVersion(roleId, 1),
            BusinessAdminCommand.SetCustomRoleStatus(roleId, BusinessCustomRoleStatus.DISABLED, "off"),
            BusinessAdminCommand.GrantAssignment(
                UUID.randomUUID(),
                p1,
                BusinessRoleNamespace.STANDARD,
                roleId,
                null,
                BusinessScope.tenant(tenantId),
                "admin",
                interval,
            ),
            BusinessAdminCommand.RevokeAssignment(UUID.randomUUID(), BusinessScope.BUSINESS, 2L, "revoked"),
            BusinessAdminCommand.DisableAssignment(UUID.randomUUID(), BusinessScope.BUSINESS, 2L, "disabled"),
            BusinessAdminCommand.ActivateManifest(mapOf((BusinessDefinitionKind.PERMISSION to permId) to 1)),
            BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.STANDARD, roleId, "evict"),
            BusinessAdminCommand.RetireDefinition(BusinessDefinitionKind.PERMISSION, permId, "retired"),
            BusinessAdminCommand.RecordApproval(UUID.randomUUID(), p1, BusinessScope.BUSINESS, digest, "{}", Instant.now().plusSeconds(60)),
            BusinessAdminCommand.CreateSession(UUID.randomUUID(), clientId, p1, null, null, Instant.now().plusSeconds(60)),
            BusinessAdminCommand.RestoreQuarantine(reason = "restore"),
            BusinessAdminCommand.PrepareDisable("maintenance"),
        )
}
