package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessAdministration
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessDefinitionKind
import co.datapipelines.authorization.BusinessDefinitionOutcome
import co.datapipelines.authorization.BusinessDefinitionStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.PermissionVersionPin
import co.datapipelines.authorization.StageDefinitionRequest
import co.datapipelines.authorization.StagedDefinitionVersion
import co.datapipelines.authorization.ValidityInterval
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.security.MessageDigest
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** Why a command was refused. */
internal data class Refusal(
    val error: BusinessError,
    val reason: String,
)

/** Who sends a command and how. */
internal data class Sender(
    val caller: UUID,
    val revision: Long? = null,
    val retryId: String = "retry-${UUID.randomUUID()}",
    val approvalId: UUID? = null,
    val actor: UUID? = null,
    val clientId: UUID? = BusinessScenario.OPERATOR_CLIENT,
)

/**
 * Speaks to the Business ports the way an operator would and checks, on every single attempt, that it left exactly one
 * audit row with the outcome and the reason the caller was told (#1292 A7 d).
 */
internal class BusinessScenario(
    val bed: BusinessTestBed,
) {
    val administration: BusinessAdministration get() = bed.runtime.administration

    fun revision(): Long =
        bed.migrator.queryForObject("SELECT authorization_revision FROM business_auth.installation", Long::class.java) ?: 0L

    /** The primary's clock, cut to what a TIMESTAMPTZ holds. */
    fun now(): Instant = bed.repositories.installation.currentDbTime()

    fun send(
        command: BusinessAdminCommand,
        sender: Sender,
        through: BusinessAdministration = administration,
    ): BusinessAdminOutcome {
        val correlationId = UUID.randomUUID()
        val proof =
            BusinessAdminProof(
                callerPrincipalId = sender.caller,
                clientId = sender.clientId,
                actorPrincipalId = sender.actor,
                retryId = sender.retryId,
                correlationId = correlationId,
                approvalId = sender.approvalId,
                verifiedProofDigest = sender.clientId?.let { digestOf(sender.retryId) },
            )
        val outcome = through.apply(command, sender.revision ?: revision(), proof)
        auditedOnce(command, correlationId, outcome)
        return outcome
    }

    fun applied(
        command: BusinessAdminCommand,
        caller: UUID,
        approvalId: UUID? = null,
    ): BusinessAdminReceipt = applied(command, Sender(caller, approvalId = approvalId))

    fun applied(
        command: BusinessAdminCommand,
        sender: Sender,
    ): BusinessAdminReceipt = withClue(command) { send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt }

    fun refused(
        command: BusinessAdminCommand,
        caller: UUID,
    ): Refusal = refused(command, Sender(caller))

    fun refused(
        command: BusinessAdminCommand,
        sender: Sender,
        through: BusinessAdministration = administration,
    ): Refusal =
        withClue(command) {
            send(command, sender, through).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().let { Refusal(it.error, it.reason) }
        }

    private fun auditedOnce(
        command: BusinessAdminCommand,
        correlationId: UUID,
        outcome: BusinessAdminOutcome,
    ) {
        val rows =
            bed.migrator.query(
                "SELECT action, outcome, reason_code FROM business_auth.audit_events WHERE correlation_id = ? AND action = ?",
                { rs, _ -> Triple(rs.getString(1), rs.getString(2), rs.getString(3)) },
                correlationId,
                command.commandKind,
            )
        withClue("audit rows of $command answered $outcome") {
            rows.size shouldBe 1
            val (action, audited, reason) = rows.single()
            action shouldBe command.commandKind
            (audited to reason) shouldBe expectedAudit(command, outcome, audited)
        }
    }

    private fun expectedAudit(
        command: BusinessAdminCommand,
        outcome: BusinessAdminOutcome,
        audited: String,
    ): Pair<String, String> {
        val replay = "REPEATED" to "replayed"
        return when (outcome) {
            is BusinessAdminOutcome.Applied -> if (outcome.receipt.replayed) replay else "ALLOWED" to command.commandKind
            is BusinessAdminOutcome.Pending -> if (outcome.receipt.replayed) replay else "PENDING" to command.commandKind
            is BusinessAdminOutcome.Rejected -> if (audited == "REPEATED") replay else refusalAudit(outcome)
        }
    }

    private fun refusalAudit(outcome: BusinessAdminOutcome.Rejected): Pair<String, String> =
        (if (outcome.error == BusinessError.IMPAIRED) "IMPAIRED" else "DENIED") to outcome.reason

    // ---- people -----------------------------------------------------------------------------------------------------

    fun bootstrapAdmin(principalId: UUID = UUID.randomUUID()): UUID {
        val issued = bed.operators.issueBootstrapProof(BusinessSetupIssueRequest(principalId, "op-1", null, "ticket-1", "initial"))
        bed.operators.confirmProof(BusinessSetupConfirmRequest(issued.proofToken, principalId, operatorId = "op-1"))
        return principalId
    }

    /**
     * Stages and verifies a real Business identity-link enrollment attempt via [BusinessTestBed.enrollment] (#1337)
     * so subsequent [BusinessAdminCommand.ActivateIdentityLink] activates a verified binding rather than a raw intent.
     */
    fun stageVerifiedPendingLink(
        principalId: UUID,
        email: String = "biz-$principalId@example.test",
        subject: String = "sub-$principalId",
        providerId: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001"),
        sourceRevision: Long = 1L,
        linkId: UUID = UUID.randomUUID(),
        issuer: String = "https://idp.example",
    ): UUID {
        val attemptId = UUID.randomUUID()
        val receiptId = "receipt-$linkId"
        val reserved =
            bed.enrollment.reservePending(
                co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt(
                    attemptId = attemptId,
                    linkId = linkId,
                    principalId = principalId,
                    providerId = providerId,
                    providerRevision = 1L,
                    issuer = issuer,
                    subject = subject,
                    verifiedEmail = email,
                    sourceRevision = sourceRevision,
                ),
            )
        bed.domainReceiptVerifier.allowReceipt(attemptId, receiptId)
        bed.enrollment.confirmPending(reserved.attemptId, reserved.generation, receiptId)
        return linkId
    }

    fun human(admin: UUID): UUID =
        UUID.randomUUID().also { applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.HUMAN), admin) }

    /** A person who holds the approval authority, beside whoever held it before. */
    fun approver(admin: UUID): UUID = human(admin).also { bed.controlled.give(BusinessControlledAuthorityKind.APPROVAL, it) }

    /** The approval [approver] records for exactly [command], sent by [initiator] next. */
    fun approve(
        command: BusinessAdminCommand,
        initiator: UUID,
        approver: UUID,
    ): UUID {
        val approvalId = UUID.randomUUID()
        applied(approval(approvalId, command, initiator, revision() + 1), approver)
        return approvalId
    }

    fun approval(
        approvalId: UUID,
        command: BusinessAdminCommand,
        initiator: UUID,
        pinnedRevision: Long,
    ) = BusinessAdminCommand.RecordApproval(
        approvalId = approvalId,
        initiatorPrincipalId = initiator,
        targetScope = command.scope,
        changeDigest = BusinessChangeDigest.of(command),
        expectedRevisionsJson = """{"authorization_revision":$pinnedRevision}""",
        expiresAt = now().plus(Duration.ofMinutes(10)),
    )

    /** Applies a change that needs an approval, with one recorded for it by somebody new. */
    fun appliedWithApproval(
        command: BusinessAdminCommand,
        initiator: UUID,
        admin: UUID = initiator,
    ): BusinessAdminReceipt = applied(command, initiator, approve(command, initiator, approver(admin)))

    fun secondAdmin(admin: UUID): UUID = human(admin).also { appliedWithApproval(adminGrant(it, always()), admin) }

    /** From this moment on; an earlier start would exceed the interval of the administrator who grants it. */
    fun always(): ValidityInterval = ValidityInterval(now(), null)

    fun adminGrant(
        principalId: UUID,
        validity: ValidityInterval,
        assignmentId: UUID = UUID.randomUUID(),
    ) = grant(principalId, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, assignmentId = assignmentId, validity = validity)

    fun grant(
        principalId: UUID,
        roleId: UUID,
        scope: BusinessScope = BusinessScope.BUSINESS,
        assignmentId: UUID = UUID.randomUUID(),
        validity: ValidityInterval = always(),
    ) = BusinessAdminCommand.GrantAssignment(
        assignmentId = assignmentId,
        principalId = principalId,
        roleNamespace = BusinessRoleNamespace.STANDARD,
        roleId = roleId,
        targetScope = scope,
        provenance = "test",
        validity = validity,
    )

    /** Grants a role, with an approval when its permissions need one, and returns the assignment. */
    fun granted(
        admin: UUID,
        command: BusinessAdminCommand.GrantAssignment,
        approved: Boolean,
    ): UUID {
        if (approved) appliedWithApproval(command, admin) else applied(command, admin)
        return command.assignmentId
    }

    fun assignmentOf(principalId: UUID): UUID =
        requireNotNull(
            bed.migrator.queryForObject(
                "SELECT id FROM business_auth.assignments WHERE principal_id = ? AND status = 'ACTIVE'",
                UUID::class.java,
                principalId,
            ),
        )

    // ---- tenants and clients ---------------------------------------------------------------------------------------

    fun multiTenant(admin: UUID) {
        applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
    }

    fun tenant(admin: UUID): UUID =
        UUID.randomUUID().also { applied(BusinessAdminCommand.CreateTenant(it, "t-${it.toString().take(8)}", "Tenant"), admin) }

    fun member(
        admin: UUID,
        tenantId: UUID,
        principalId: UUID,
    ) {
        val membership =
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenantId, principalId, BusinessMembershipStatus.ACTIVE, always())
        applied(membership, admin)
    }

    fun client(admin: UUID): UUID =
        UUID.randomUUID().also {
            applied(BusinessAdminCommand.RegisterClient(it, "c-${it.toString().take(8)}", BusinessClientKind.BROWSER), admin)
        }

    fun admitted(
        admin: UUID,
        clientId: UUID,
        principalId: UUID,
    ) {
        val active = BusinessClientAdmissionStatus.ACTIVE
        applied(BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), clientId, principalId, AUDIENCE, active), admin)
    }

    fun session(
        clientId: UUID,
        subject: UUID,
        assignmentId: UUID?,
    ) = BusinessAdminCommand.CreateSession(
        sid = UUID.randomUUID(),
        clientId = clientId,
        subjectPrincipalId = subject,
        selectedAssignmentId = assignmentId,
        expiresAt = now().plus(Duration.ofHours(1)),
    )

    fun opened(
        admin: UUID,
        command: BusinessAdminCommand.CreateSession,
    ): UUID {
        applied(command, admin)
        return command.sid
    }

    fun sessionState(sid: UUID): String? =
        bed.migrator.queryForObject("SELECT state FROM business_auth.sessions WHERE sid = ?", String::class.java, sid)

    // ---- definitions -----------------------------------------------------------------------------------------------

    /** Gives the definition authority to [principal] and nobody loses it. */
    fun definer(principal: UUID) {
        bed.controlled.give(BusinessControlledAuthorityKind.DEFINITION, principal)
    }

    fun staged(request: StageDefinitionRequest): StagedDefinitionVersion =
        bed.runtime.definitions
            .stage(request)
            .shouldBeInstanceOf<BusinessDefinitionOutcome.Success<StagedDefinitionVersion>>()
            .value

    fun stageRefused(request: StageDefinitionRequest): Refusal =
        bed.runtime.definitions
            .stage(request)
            .shouldBeInstanceOf<BusinessDefinitionOutcome.Rejected>()
            .let { Refusal(it.error, it.reason) }

    fun selected(
        admin: UUID,
        kind: BusinessDefinitionKind,
        definitionId: UUID,
        version: Int = 1,
    ) {
        applied(BusinessAdminCommand.ActivateManifest(mapOf((kind to definitionId) to version)), admin)
    }

    /** A permission that may be delegated and is not privileged, released and selected. */
    fun ordinaryPermission(admin: UUID): UUID {
        val id = UUID.randomUUID()
        staged(permission(id))
        selected(admin, BusinessDefinitionKind.PERMISSION, id)
        return id
    }

    /** A standard role that pins exactly [permissions], released and selected. */
    fun standardRole(
        admin: UUID,
        vararg permissions: UUID,
    ): UUID {
        val id = UUID.randomUUID()
        staged(role(id, permissions.toSet()))
        selected(admin, BusinessDefinitionKind.STANDARD_ROLE, id)
        return id
    }

    /** An active custom role whose active version pins [permissions]. */
    fun customRole(
        admin: UUID,
        vararg permissions: UUID,
    ): UUID {
        val id = UUID.randomUUID()
        applied(BusinessAdminCommand.CreateCustomRole(id, "custom.${id.toString().take(8)}"), admin)
        applied(customVersion(id, permissions.toSet()), admin)
        applied(BusinessAdminCommand.ActivateCustomRoleVersion(id, 1), admin)
        return id
    }

    fun customVersion(
        roleId: UUID,
        permissions: Set<UUID>,
        version: Int = 1,
    ) = BusinessAdminCommand.StageCustomRoleVersion(
        customRoleId = roleId,
        version = version,
        status = BusinessDefinitionStatus.RELEASED,
        contentJson = """{"v":$version}""",
        contentDigest = contentDigest("""{"v":$version}"""),
        permissionPins = permissions.map { PermissionVersionPin(it, 1) }.toSet(),
    )

    fun permission(
        id: UUID,
        code: String = "items.${id.toString().take(8)}",
        version: Int = 1,
        status: BusinessDefinitionStatus = BusinessDefinitionStatus.RELEASED,
    ) = definition(BusinessDefinitionKind.PERMISSION, id, code, version, status).copy(delegable = true)

    fun role(
        id: UUID,
        permissions: Set<UUID>,
        code: String = "role.${id.toString().take(8)}",
        version: Int = 1,
    ) = definition(BusinessDefinitionKind.STANDARD_ROLE, id, code, version, BusinessDefinitionStatus.RELEASED)
        .copy(permissionPins = permissions.map { PermissionVersionPin(it, 1) }.toSet())

    fun definition(
        kind: BusinessDefinitionKind,
        id: UUID,
        code: String,
        version: Int,
        status: BusinessDefinitionStatus,
    ): StageDefinitionRequest {
        val content = """{"code":"$code","version":$version}"""
        return StageDefinitionRequest(kind, id, code, OWNER_WORKSPACE, version, status, content, contentDigest(content))
    }

    fun contentDigest(json: String): String = requireNotNull(BusinessContentDigest.of(json))

    // ---- resolution ------------------------------------------------------------------------------------------------

    fun resolve(request: BusinessGrantResolveRequest): BusinessGrantResolution = bed.runtime.grants.resolve(request)

    fun count(
        table: String,
        where: String = "TRUE",
    ): Long = bed.migrator.queryForObject("SELECT count(*) FROM $table WHERE $where", Long::class.java) ?: 0L

    companion object {
        const val AUDIENCE = "aud"
        val OPERATOR_CLIENT: UUID = UUID.fromString("00000000-0000-4000-8000-00000000c001")
        val OWNER_WORKSPACE: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")

        fun digestOf(text: String): Digest32 = Digest32.of(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    }
}
