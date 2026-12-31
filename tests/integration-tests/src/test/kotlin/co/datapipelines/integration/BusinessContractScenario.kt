package co.datapipelines.integration

import co.datapipelines.application.business.BusinessChangeDigest
import co.datapipelines.application.business.BusinessContentDigest
import co.datapipelines.application.business.BusinessWriteAssignments
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionCommand
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriteSubjectKind
import io.kotest.assertions.withClue
import io.kotest.matchers.types.shouldBeInstanceOf
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

internal data class ContractRefusal(
    val error: BusinessError,
    val reason: String,
)

/** One attempt at a command: who sends it, at which revision and under which retry id. */
internal data class ContractSender(
    val caller: UUID,
    val revision: Long? = null,
    val retryId: String = "retry-${UUID.randomUUID()}",
    val approvalId: UUID? = null,
    val correlationId: UUID? = null,
    val clientId: UUID = BusinessContractScenario.OPERATOR_CLIENT,
)

/** A person with one grant, one client admission and one session that selects the grant. */
internal data class ContractHolder(
    val id: UUID,
    val roleId: UUID,
    val assignmentId: UUID,
    val clientId: UUID,
    val sid: UUID,
    val scope: BusinessScope,
)

/** Sets up and reads Business state through the ports of one replica; every change goes through `apply` (#1292). */
internal class BusinessContractScenario(
    private val harness: BusinessMetadataContractHarness,
    private val replica: BusinessContractReplica,
) {
    fun revision(): Long = number("SELECT authorization_revision FROM business_auth.installation")

    fun now(): Instant = replica.repositories.installation.currentDbTime()

    fun number(sql: String): Long = harness.migrator.queryForObject(sql, Long::class.java) ?: 0L

    fun text(
        sql: String,
        vararg args: Any,
    ): String? = harness.migrator.queryForObject(sql, String::class.java, *args)

    fun send(
        command: BusinessAdminCommand,
        sender: ContractSender,
        through: BusinessContractReplica = replica,
    ): BusinessAdminOutcome {
        val proof =
            BusinessAdminProof(
                callerPrincipalId = sender.caller,
                clientId = sender.clientId,
                retryId = sender.retryId,
                correlationId = sender.correlationId ?: UUID.randomUUID(),
                approvalId = sender.approvalId,
                verifiedProofDigest = Digest32.of(MessageDigest.getInstance("SHA-256").digest(sender.retryId.toByteArray())),
            )
        return through.runtime.administration.apply(command, sender.revision ?: revision(), proof)
    }

    fun applied(
        command: BusinessAdminCommand,
        sender: ContractSender,
    ): BusinessAdminReceipt = withClue(command) { send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt }

    fun applied(
        command: BusinessAdminCommand,
        caller: UUID,
    ): BusinessAdminReceipt = applied(command, ContractSender(caller))

    fun refused(
        command: BusinessAdminCommand,
        sender: ContractSender,
    ): ContractRefusal = withClue(command) { refusal(send(command, sender)) }

    fun refusal(outcome: BusinessAdminOutcome): ContractRefusal =
        outcome.shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().let { ContractRefusal(it.error, it.reason) }

    // ---- people and their grants ------------------------------------------------------------------------------------

    /** The first administrator, who also holds the controlled definition authority. */
    fun administrator(): UUID {
        val id = UUID.randomUUID()
        val issued = replica.operators.issueBootstrapProof(BusinessSetupIssueRequest(id, "op-1", null, "ticket-1", "initial"))
        replica.operators.confirmProof(BusinessSetupConfirmRequest(issued.proofToken, id, operatorId = "op-1"))
        replica.controlled.give(BusinessControlledAuthorityKind.DEFINITION, id)
        return id
    }

    /** Stages and confirms a verified Business identity-link enrollment through [BusinessContractReplica.enrollment] (#1337). */
    @Suppress("LongParameterList")
    fun stageVerifiedPendingLink(
        principalId: UUID,
        email: String = "biz-$principalId@example.test",
        subject: String = "sub-$principalId",
        providerId: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001"),
        issuer: String = "https://idp.example",
        providerRevision: Long = 1L,
        sourceRevision: Long = 1L,
        linkId: UUID = UUID.randomUUID(),
        on: BusinessContractReplica = replica,
    ): UUID {
        val attemptId = UUID.randomUUID()
        val receiptId = "receipt-$linkId"
        val reserved =
            on.enrollment.reservePending(
                co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt(
                    attemptId = attemptId,
                    linkId = linkId,
                    principalId = principalId,
                    providerId = providerId,
                    providerRevision = providerRevision,
                    issuer = issuer,
                    subject = subject,
                    verifiedEmail = email,
                    sourceRevision = sourceRevision,
                ),
            )
        on.domainReceiptVerifier.allowReceipt(attemptId, receiptId)
        on.enrollment.confirmPending(reserved.attemptId, reserved.generation, receiptId)
        return linkId
    }

    fun human(admin: UUID): UUID =
        UUID.randomUUID().also { applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.HUMAN), admin) }

    /** The approval a new approver records for [command], pinned to the revision after its own recording. */
    fun approvalFor(
        command: BusinessAdminCommand,
        initiator: UUID,
        admin: UUID,
    ): UUID {
        val approver = human(admin)
        replica.controlled.give(BusinessControlledAuthorityKind.APPROVAL, approver)
        val approvalId = UUID.randomUUID()
        val approval =
            BusinessAdminCommand.RecordApproval(
                approvalId = approvalId,
                initiatorPrincipalId = initiator,
                targetScope = command.scope,
                changeDigest = BusinessChangeDigest.of(command),
                expectedRevisionsJson = """{"authorization_revision":${revision() + 1}}""",
                expiresAt = now().plus(Duration.ofMinutes(10)),
            )
        applied(approval, approver)
        return approvalId
    }

    fun approved(
        command: BusinessAdminCommand,
        admin: UUID,
    ): BusinessAdminReceipt = applied(command, ContractSender(admin, approvalId = approvalFor(command, admin, admin)))

    fun always() = ValidityInterval(now(), null)

    fun grant(
        principalId: UUID,
        roleId: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
        namespace: BusinessRoleNamespace = BusinessRoleNamespace.STANDARD,
        validity: ValidityInterval = always(),
    ) = BusinessAdminCommand.GrantAssignment(
        assignmentId = UUID.randomUUID(),
        principalId = principalId,
        roleNamespace = namespace,
        roleId = roleId,
        customRoleVersion = if (namespace == BusinessRoleNamespace.CUSTOM) 1 else null,
        targetScope = scope,
        provenance = "contract",
        validity = validity,
    )

    /** A second administrator, granted with an approval; returns the person and the grant. */
    fun secondAdministrator(admin: UUID): Pair<UUID, UUID> {
        val id = human(admin)
        val grant = grant(id, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID)
        approved(grant, admin)
        return id to grant.assignmentId
    }

    fun assignmentOf(principalId: UUID): UUID =
        UUID.fromString(text("SELECT id FROM business_auth.assignments WHERE principal_id = ? AND status = 'ACTIVE'", principalId))

    fun client(admin: UUID): UUID =
        UUID.randomUUID().also {
            applied(BusinessAdminCommand.RegisterClient(it, "c-${it.toString().take(8)}", BusinessClientKind.BROWSER), admin)
        }

    fun admitted(
        admin: UUID,
        clientId: UUID,
        principalId: UUID,
    ) {
        val status = BusinessClientAdmissionStatus.ACTIVE
        applied(BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), clientId, principalId, AUDIENCE, status), admin)
    }

    fun tenant(admin: UUID): UUID =
        UUID.randomUUID().also { applied(BusinessAdminCommand.CreateTenant(it, "t-${it.toString().take(8)}", "Tenant"), admin) }

    fun membership(
        tenantId: UUID,
        principalId: UUID,
        status: BusinessMembershipStatus = BusinessMembershipStatus.ACTIVE,
    ) = BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantId, principalId, status, always())

    fun session(
        admin: UUID,
        clientId: UUID,
        principalId: UUID,
        assignmentId: UUID,
    ): UUID {
        val sid = UUID.randomUUID()
        val expires = now().plus(Duration.ofHours(1))
        applied(BusinessAdminCommand.CreateSession(sid, clientId, principalId, null, assignmentId, expires), admin)
        return sid
    }

    /** A new person with everything one write needs. */
    fun holder(
        admin: UUID,
        clientId: UUID,
        roleId: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
        namespace: BusinessRoleNamespace = BusinessRoleNamespace.STANDARD,
        sourceRevision: Long = 1L,
    ): ContractHolder {
        val id = human(admin)
        scope.tenantId?.let { applied(membership(it, id), admin) }
        val grant = grant(id, roleId, scope, namespace).copy(sourceRevision = sourceRevision)
        applied(grant, admin)
        admitted(admin, clientId, id)
        return ContractHolder(id, roleId, grant.assignmentId, clientId, session(admin, clientId, id, grant.assignmentId), scope)
    }

    fun sessionState(sid: UUID): String? = text("SELECT state FROM business_auth.sessions WHERE sid = ?", sid)

    fun assignmentState(id: UUID): String? = text("SELECT status FROM business_auth.assignments WHERE id = ?", id)

    fun receiptState(id: UUID): String? = text("SELECT state FROM business_auth.command_receipts WHERE id = ?", id)

    // ---- roles -----------------------------------------------------------------------------------------------------

    private fun content(
        kind: BusinessDefinitionKind,
        id: UUID,
        code: String,
    ): StageDefinitionRequest {
        val json = """{"code":"$code"}"""
        val status = BusinessDefinitionStatus.RELEASED
        return StageDefinitionRequest(kind, id, code, BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID, 1, status, json, digestOf(json))
    }

    private fun stagedAndSelected(
        admin: UUID,
        request: StageDefinitionRequest,
    ): UUID {
        replica.runtime.definitions
            .stage(request)
            .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<*>>()
        applied(BusinessAdminCommand.ActivateManifest(mapOf((request.kind to request.definitionId) to 1)), admin)
        return request.definitionId
    }

    /** A delegable permission that is not privileged. */
    fun permission(admin: UUID): UUID {
        val id = UUID.randomUUID()
        return stagedAndSelected(admin, content(BusinessDefinitionKind.PERMISSION, id, "items.${short(id)}").copy(delegable = true))
    }

    fun standardRole(
        admin: UUID,
        permissionId: UUID,
    ): UUID {
        val id = UUID.randomUUID()
        val pins = setOf(PermissionVersionPin(permissionId, 1))
        return stagedAndSelected(admin, content(BusinessDefinitionKind.STANDARD_ROLE, id, "role.${short(id)}").copy(permissionPins = pins))
    }

    fun ordinaryRole(admin: UUID): UUID = standardRole(admin, permission(admin))

    fun customRole(admin: UUID): UUID {
        val id = UUID.randomUUID()
        val pins = setOf(PermissionVersionPin(permission(admin), 1))
        val json = """{"v":1}"""
        val released = BusinessDefinitionStatus.RELEASED
        applied(BusinessAdminCommand.CreateCustomRole(id, "custom.${short(id)}"), admin)
        applied(BusinessAdminCommand.StageCustomRoleVersion(id, 1, released, json, digestOf(json), pins), admin)
        applied(BusinessAdminCommand.ActivateCustomRoleVersion(id, 1), admin)
        return id
    }

    private fun short(id: UUID) = id.toString().take(8)

    // ---- writes ----------------------------------------------------------------------------------------------------

    /** Admits one new write of [holder] on [on], creating the fences it needs first. */
    fun admit(
        holder: ContractHolder,
        on: BusinessContractReplica = replica,
    ): WriteAdmissionOutcome {
        val command = write(holder, on)
        on.admissionStore.provisionFences(command.fenceTargets.map(harness.digests::fenceKey))
        return on.admissionStore.admit(command)
    }

    /** One write of [holder] as the admission store would present it to the live authority of [on]. */
    fun write(
        holder: ContractHolder,
        on: BusinessContractReplica,
    ): WriteAdmissionCommand {
        val operationId = "op.${UUID.randomUUID()}"
        on.selectedAssignments[operationId] = BusinessWriteAssignments(holder.assignmentId, null)
        val authority = authority(holder, operationId)
        return WriteAdmissionCommand(
            authority = authority,
            retryKey = operationId,
            method = "POST",
            concreteTarget = "/api/business/v1/items",
            deadline = now().plusSeconds(WRITE_DEADLINE_SECONDS),
            fenceTargets = WriteFenceTargets.forBusinessAdmission("business", authority, grantId = holder.assignmentId.toString()),
        )
    }

    private fun authority(
        holder: ContractHolder,
        operationId: String,
    ) = WriteAuthorityContext(
        callerKind = WriteCallerKind.HUMAN,
        callerId = holder.id.toString(),
        clientId = holder.clientId.toString(),
        subjectId = holder.id.toString(),
        subjectKind = WriteSubjectKind.HUMAN,
        acting = false,
        actorId = null,
        channel = WriteChannel.REST,
        audience = AUDIENCE,
        scope = if (holder.scope.kind == BusinessScopeKind.TENANT) WriteScopeKind.TENANT else WriteScopeKind.BUSINESS,
        tenantId = holder.scope.tenantId?.toString(),
        workspaceId = null,
        resourceWorkspaceId = BusinessSeedPins.BUILT_IN_OWNER_WORKSPACE_ID.toString(),
        datasourceId = WRITE_DATASOURCE_ID,
        operationId = operationId,
        version = 1,
        resourceId = "item-1",
        resourceVersion = 1,
        policyId = "policy-1",
        policyVersion = 1,
        roleId = holder.roleId.toString(),
        action = "write",
        grantRevision = 1L,
        sid = holder.sid,
        sessionRevision = 1L,
        contextRevision = 1L,
    )

    /** The fence of one grant, as epoch and closed mark; null when nobody created it. */
    fun grantFence(assignmentId: UUID): Pair<Long, Boolean>? {
        val key = harness.digests.fenceKey(WriteFenceTargets.grant("business", assignmentId.toString()))
        return harness.migrator
            .query(
                "SELECT epoch, closed FROM public.write_fences WHERE fence_key = ?",
                { rs, _ -> rs.getLong(1) to rs.getBoolean(2) },
                key.bytes(),
            ).singleOrNull()
    }

    /** Makes waiting recovery work due and lets the worker of [on] settle it. */
    fun sweep(on: BusinessContractReplica = replica) {
        harness.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        on.recovery.runtime.tick()
    }

    companion object {
        const val WRITE_DATASOURCE_ID = "ds-1"
        const val AUDIENCE = "aud"
        private const val WRITE_DEADLINE_SECONDS = 30L
        val OPERATOR_CLIENT: UUID = UUID.fromString("00000000-0000-4000-8000-00000000c001")

        private fun digestOf(json: String): String = requireNotNull(BusinessContentDigest.of(json))
    }
}
