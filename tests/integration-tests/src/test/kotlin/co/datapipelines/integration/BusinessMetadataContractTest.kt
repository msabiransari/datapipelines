package co.datapipelines.integration

import co.datapipelines.application.admission.TerminalRecordOutcome
import co.datapipelines.authorization.AuthorityKind
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessCustomRoleStatus
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessTenantStatus
import co.datapipelines.authorization.ClosureScope
import co.datapipelines.authorization.Digest32
import co.datapipelines.authorization.TransitionAction
import co.datapipelines.authorization.TransitionAudience
import co.datapipelines.authorization.TransitionCommand
import co.datapipelines.authorization.TransitionError
import co.datapipelines.authorization.TransitionOutcome
import co.datapipelines.authorization.TransitionPins
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.VerifiedTransitionContext
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteScopeKind
import co.datapipelines.authorization.WriterSettlementOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.dao.DataIntegrityViolationException
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Duration
import java.util.UUID

/**
 * Ending an authority closes every access that rests on it (#1292 A4). Two replicas of one deployment share a PostgreSQL
 * database; each reduction goes through `BusinessAdministration.apply` on the first and is looked at from the second.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_reductions_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    @BeforeEach
    fun emptyDatabase() {
        harness.reset()
    }

    /** Two replicas, an administrator, a client and an ordinary role. */
    private inner class Deployment(
        val first: BusinessContractReplica,
        val second: BusinessContractReplica,
    ) {
        val biz = BusinessContractScenario(harness, first)
        val admin = biz.administrator()
        val clientId = biz.client(admin)
        val roleId = biz.ordinaryRole(admin)

        fun holder(scope: BusinessScope = BusinessScope.BUSINESS) = biz.holder(admin, clientId, roleId, scope)

        fun resolveOnSecond(holder: ContractHolder): BusinessGrantResolution =
            second.runtime.grants.resolve(
                BusinessGrantResolveRequest(holder.id, holder.clientId, BusinessContractScenario.AUDIENCE, holder.assignmentId),
            )
    }

    private fun onDeployment(block: Deployment.() -> Unit) = harness.onTwoReplicas { first, second -> Deployment(first, second).block() }

    private fun revoke(
        assignmentId: UUID,
        sourceRevision: Long = 2L,
        scope: BusinessScope = BusinessScope.BUSINESS,
    ) = BusinessAdminCommand.RevokeAssignment(assignmentId, scope, sourceRevision, "left")

    private fun conflict(reason: String) = ContractRefusal(BusinessError.CONFLICT, reason)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a peer discharges a failed close without its original requester`(held: Boolean) {
        AssignmentRecoveryContractScenario(harness).dischargeWithoutOriginalRequester(held)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `authorized replay and peer discharge serialize in either order`(replayFirst: Boolean) {
        AssignmentRecoveryContractScenario(harness).raceOriginalReplay(replayFirst)
    }

    @Test
    fun `a failed protective continuation leaves the incumbent slot available to a distinct attempt`() {
        AssignmentRecoveryContractScenario(harness).replaceFailedContinuation()
    }

    @Test
    fun `a one completion budget serves F02 and a ready pair while another pair stays held`() {
        AssignmentRecoveryContractScenario(harness).completeBothQueues()
    }

    @ParameterizedTest
    @EnumSource(CompletionFailure::class)
    fun `a held pair whose completion always fails does not keep a younger pair from its release`(failure: CompletionFailure) {
        HeldCompletionFailureScenario(harness).failingPairDoesNotKeepTheHead(failure)
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a locked older held episode does not keep a younger pair from its release`(concurrentReplicas: Boolean) {
        HeldCompletionFailureScenario(harness).lockedHeadDoesNotBlockYoungerPair(concurrentReplicas)
    }

    @Test
    fun `an older due episode of another installation does not block a ready pair`() {
        HeldCompletionFailureScenario(harness).otherInstallationRowDoesNotBlockCurrentPair()
    }

    @Test
    fun `a warm peer refuses the reduced role and its replacement until the old tenant grant fence settles`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = holder(scope)
            val replacement = biz.grant(old.id, biz.ordinaryRole(admin), scope)
            resolveOnSecond(old).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
            biz.admit(old).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val before = biz.revision()
            val command = BusinessAdminCommand.DisableAssignment(old.assignmentId, scope, 2L, "replacement")
            val sender = ContractSender(admin, revision = before)

            val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            resolveOnSecond(old) shouldBe BusinessGrantResolution.Rejected(BusinessError.DENIED, "assignment_inactive")
            biz.sessionState(old.sid) shouldBe "REVOKED"
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
            biz.refusal(biz.send(replacement, ContractSender(admin), second)) shouldBe conflict("settlement_pending")
            biz.revision() shouldBe before + 1
            biz.number("SELECT count(*) FROM business_auth.assignments WHERE id = '${replacement.assignmentId}'") shouldBe 0L

            biz.sweep(second)
            val replayed = biz.send(command, sender, second).shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
            replayed.receiptId shouldBe pending.receipt.receiptId
            replayed.replayed shouldBe true
            biz.revision() shouldBe before + 1
            biz.applied(replacement, admin)
            biz.assignmentState(replacement.assignmentId) shouldBe "ACTIVE"
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
            resolveOnSecond(old.copy(assignmentId = replacement.assignmentId)).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        }
    }

    @Test
    fun `the other replica releases a legacy pair only after its pending grant fence settles`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = holder(scope)
            val surviving = plantLegacyOverlap(old)
            resolveOnSecond(old) shouldBe BusinessGrantResolution.Rejected(BusinessError.DENIED, "tenant_assignment_conflict")
            val revision = biz.revision()
            val disable = BusinessAdminCommand.DisableAssignment(old.assignmentId, scope, 2, "reconcile")
            val sender = ContractSender(admin, revision = revision)

            val pending = biz.send(disable, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            biz.revision() shouldBe revision + 1
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
            val survivor = old.copy(assignmentId = surviving.assignmentId)
            resolveOnSecond(survivor) shouldBe BusinessGrantResolution.Rejected(BusinessError.DENIED, "tenant_assignment_conflict")
            val refusal =
                shouldThrow<DataIntegrityViolationException> {
                    harness.migrator.update("UPDATE business_auth.assignments SET status = 'ACTIVE' WHERE id = ?", old.assignmentId)
                }
            (refusal.mostSpecificCause as SQLException).sqlState shouldBe "23503"
            biz
                .send(disable, sender, second)
                .shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
                .receipt.receiptId shouldBe pending.receipt.receiptId

            biz.sweep(second)

            val result = biz.send(disable, sender, second).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            result.receipt.receiptId shouldBe pending.receipt.receiptId
            result.receipt.replayed shouldBe true
            biz.revision() shouldBe revision + 2
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 0L
            resolveOnSecond(survivor).shouldBeInstanceOf<BusinessGrantResolution.Resolved>().assignment.id shouldBe surviving.assignmentId
            resolveOnSecond(old) shouldBe BusinessGrantResolution.Rejected(BusinessError.DENIED, "assignment_inactive")
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
        }
    }

    @Test
    fun `a later reduction of the same held assignment preserves both receipts and leaves failed closure evidence held`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = holder(scope)
            val surviving = plantLegacyOverlap(old)
            val disable = BusinessAdminCommand.DisableAssignment(old.assignmentId, scope, 2, "reconcile")
            val sender = ContractSender(admin, revision = biz.revision())
            val pending = biz.send(disable, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
            val revoked =
                biz
                    .send(revoke(old.assignmentId, 3, scope), ContractSender(admin), second)
                    .shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            val firstReceipt = pending.receipt.receiptId
            val secondReceipt = revoked.receipt.receiptId
            (firstReceipt == secondReceipt) shouldBe false
            biz.text("SELECT result_ref FROM business_auth.command_receipts WHERE id = ?", firstReceipt) shouldBe
                "assignment:${old.assignmentId}:DISABLED:2"
            biz.text("SELECT result_ref FROM business_auth.command_receipts WHERE id = ?", secondReceipt) shouldBe
                "assignment:${old.assignmentId}:REVOKED:3"

            biz.sweep(second)
            biz.sweep(second)

            biz.refusal(biz.send(disable, sender, second)) shouldBe ContractRefusal(BusinessError.CONTEXT_CHANGED, "transition_failed")
            biz.receiptState(firstReceipt) shouldBe "REJECTED"
            biz.receiptState(secondReceipt) shouldBe "APPLIED"
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 3L
            resolveOnSecond(old.copy(assignmentId = surviving.assignmentId)) shouldBe
                BusinessGrantResolution.Rejected(BusinessError.DENIED, "tenant_assignment_conflict")
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
        }
    }

    @Test
    fun `an interrupted finalization rolls back the hold release and the committed close is replayed on a fresh peer`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val old = holder(scope)
            val surviving = plantLegacyOverlap(old)
            val revision = biz.revision()
            val command = BusinessAdminCommand.DisableAssignment(old.assignmentId, scope, 2, "reconcile")
            val sender = ContractSender(admin, revision = revision)
            // Discard the command response. The settling worker and retry must use the stored receipt.
            biz.send(command, sender)
            val receipt =
                requireNotNull(
                    biz.text("SELECT hold_reduction_request_id FROM business_auth.assignments WHERE id = ?", old.assignmentId),
                )
            val holdRows = biz.number("SELECT count(*) FROM business_auth.assignment_hold_members")
            holdRows shouldBe 3L

            harness.crashWhileWaiting(
                holdSql = "SELECT id FROM business_auth.assignments WHERE id = '${surviving.assignmentId}' FOR UPDATE",
                command = { biz.sweep(second) },
            )

            biz.receiptState(UUID.fromString(receipt)) shouldBe "PENDING"
            biz.revision() shouldBe revision + 1
            biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe holdRows
            biz.grantFence(old.assignmentId) shouldBe (2L to true)
            harness.openReplica().use { fresh ->
                biz.sweep(fresh)
                val outcome = biz.send(command, sender, fresh).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
                outcome.receipt.receiptId.toString() shouldBe receipt
                outcome.receipt.replayed shouldBe true
                biz.revision() shouldBe revision + 2
                biz.number("SELECT count(*) FROM business_auth.assignment_hold_members") shouldBe 0L
                biz
                    .text("SELECT hold_release_audit_id FROM business_auth.command_receipts WHERE id = ?", UUID.fromString(receipt))
                    .shouldNotBeNull()
            }
        }
    }

    private fun Deployment.plantLegacyOverlap(old: ContractHolder): BusinessAdminCommand.GrantAssignment {
        val boundary = biz.now().plus(Duration.ofHours(1))
        harness.migrator.update(
            "UPDATE business_auth.assignments SET valid_until = ? WHERE id = ?",
            Timestamp.from(boundary),
            old.assignmentId,
        )
        val next = biz.grant(old.id, biz.ordinaryRole(admin), old.scope, validity = ValidityInterval(boundary, null))
        biz.applied(next, admin)
        resolveOnSecond(old).shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
        biz.admit(old).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        harness.stageLegacyOverlap(old.assignmentId, next.assignmentId)
        return next
    }

    @Test
    fun `a revoked grant is closed at once and its receipt is applied when the admitted write settles`() {
        onDeployment {
            val person = holder()
            val other = holder()
            val secondGrant = biz.grant(person.id, biz.ordinaryRole(admin)).also { biz.applied(it, admin) }
            val otherDevice = biz.session(admin, clientId, person.id, secondGrant.assignmentId)
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val sender = ContractSender(admin, revision = biz.revision(), retryId = "revoke-grant")

            val pending = biz.send(revoke(person.assignmentId), sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

            val receiptId = pending.receipt.receiptId
            biz.receiptState(receiptId) shouldBe "PENDING"
            biz.text("SELECT transition_id FROM business_auth.command_receipts WHERE id = ?", receiptId) shouldBe
                pending.transitionId.toString()
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"
            biz.sessionState(person.sid) shouldBe "REVOKED"
            biz.admit(person, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
            resolveOnSecond(person).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "assignment_inactive"

            // Nobody else is touched: neither another person nor this person's other device.
            biz.admit(other, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            biz.sessionState(other.sid) shouldBe "ACTIVE"
            biz.sessionState(otherDevice) shouldBe "ACTIVE"

            biz.sweep(on = second)

            biz.receiptState(receiptId) shouldBe "APPLIED"
            val replayed = biz.applied(revoke(person.assignmentId), sender)
            replayed.receiptId shouldBe receiptId
            replayed.replayed shouldBe true
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"
        }
    }

    @Test
    fun `a revocation with nothing unsettled is applied at once and can not be undone by an old message`() {
        onDeployment {
            val person = holder()
            val write = biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>().record
            first.admissionStore
                .recordTerminalOutcome(write.decisionId, write.commandDigest, WriterSettlementOutcome.Cancelled)
                .shouldBeInstanceOf<TerminalRecordOutcome.Settled>()
            biz.grantFence(person.assignmentId) shouldBe (1L to false)

            biz.applied(revoke(person.assignmentId, sourceRevision = 5L), admin)

            biz.grantFence(person.assignmentId) shouldBe (2L to true)
            val again = biz.grant(person.id, roleId).copy(sourceRevision = 1L)
            biz.refused(again, ContractSender(admin)) shouldBe conflict("stale_source_revision")
            biz.refused(again.copy(assignmentId = person.assignmentId), ContractSender(admin)).error shouldBe BusinessError.CONFLICT
            biz.assignmentState(person.assignmentId) shouldBe "REVOKED"
        }
    }

    @Test
    fun `a reduction that fails after the fence advanced changes neither the fence nor the grant`() {
        onDeployment {
            val person = holder()
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val before = biz.revision()
            val planted = "ALTER TABLE business_auth.assignments ADD CONSTRAINT planted CHECK (status <> 'REVOKED') NOT VALID"
            harness.migrator.execute(planted)
            try {
                biz.refused(revoke(person.assignmentId), ContractSender(admin)) shouldBe
                    ContractRefusal(BusinessError.IMPAIRED, "metadata_unavailable")
            } finally {
                harness.migrator.execute("ALTER TABLE business_auth.assignments DROP CONSTRAINT planted")
            }
            biz.grantFence(person.assignmentId) shouldBe (1L to false)
            biz.assignmentState(person.assignmentId) shouldBe "ACTIVE"
            biz.sessionState(person.sid) shouldBe "ACTIVE"
            biz.revision() shouldBe before
            biz.admit(person, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        }
    }

    @Test
    fun `revoking an identity link ends every session of its person`() {
        onDeployment {
            val person = holder()
            val other = holder()
            val linkId = biz.stageVerifiedPendingLink(person.id, email = "person-1@example.test", subject = "person-1")
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
            val secondSession = biz.session(admin, clientId, person.id, person.assignmentId)

            biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkId, 2L, "left"), admin)

            listOf(person.sid, secondSession).map(biz::sessionState) shouldBe listOf("REVOKED", "REVOKED")
            biz.sessionState(other.sid) shouldBe "ACTIVE"
        }
    }

    @Test
    fun `each other reduction ends exactly the sessions that rest on it`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val tenantId = biz.tenant(admin)
            val otherClient = biz.client(admin)
            val ended = BusinessClientAdmissionStatus.REVOKED
            val cases =
                listOf<(ContractHolder) -> BusinessAdminCommand>(
                    { BusinessAdminCommand.SetPrincipalStatus(it.id, BusinessPrincipalStatus.DISABLED, "left") },
                    { biz.membership(tenantId, it.id, BusinessMembershipStatus.DISABLED) },
                    { BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), clientId, it.id, "aud", ended) },
                    { BusinessAdminCommand.SetClientEnabled(clientId, enabled = false, reason = "retired") },
                )
            cases.forEachIndexed { index, reduction ->
                val person = holder(BusinessScope.tenant(tenantId))
                val bystander = biz.holder(admin, otherClient, roleId)
                val elsewhere = biz.grant(person.id, biz.ordinaryRole(admin)).also { biz.applied(it, admin) }
                biz.admitted(admin, otherClient, person.id)
                val otherSession = biz.session(admin, otherClient, person.id, elsewhere.assignmentId)
                val command = reduction(person)

                withClue(command) {
                    biz.applied(command, admin)
                    biz.sessionState(person.sid) shouldBe "REVOKED"
                    biz.sessionState(bystander.sid) shouldBe "ACTIVE"
                    // Only a disabled person loses the session that rests on another client and another grant.
                    biz.sessionState(otherSession) shouldBe if (index == 0) "REVOKED" else "ACTIVE"
                    biz.admit(person, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
                }
            }
        }
    }

    private fun roleGeneration(
        biz: BusinessContractScenario,
        roleId: UUID,
    ) = biz.number("SELECT per_role_generation FROM business_auth.role_generations WHERE role_id = '$roleId'")

    @Test
    fun `a disabled tenant and a disabled custom role end their sessions and refuse from that commit`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val tenantId = biz.tenant(admin)
            val customRole = biz.customRole(admin)
            val unrelatedRole = biz.customRole(admin)
            val inTenant = holder(BusinessScope.tenant(tenantId))
            val withRole = biz.holder(admin, clientId, customRole, namespace = BusinessRoleNamespace.CUSTOM)
            val bystander = holder()
            val generations = listOf(customRole, unrelatedRole).map { roleGeneration(biz, it) }
            biz.admit(inTenant).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()

            biz.applied(BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED), admin)
            biz.sessionState(inTenant.sid) shouldBe "REVOKED"
            biz.sessionState(withRole.sid) shouldBe "ACTIVE"
            resolveOnSecond(inTenant).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "tenant_disabled"
            biz.admit(inTenant, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()

            biz.applied(BusinessAdminCommand.SetCustomRoleStatus(customRole, BusinessCustomRoleStatus.DISABLED, "unsafe"), admin)
            biz.sessionState(withRole.sid) shouldBe "REVOKED"
            resolveOnSecond(withRole).shouldBeInstanceOf<BusinessGrantResolution.Rejected>().reason shouldBe "role_inactive"
            listOf(customRole, unrelatedRole).map { roleGeneration(biz, it) } shouldBe listOf(generations[0] + 1, generations[1])
            biz.sessionState(bystander.sid) shouldBe "ACTIVE"
        }
    }

    @Test
    fun `an admission that waits behind a disablement is refused when it commits`() {
        onDeployment {
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val tenantId = biz.tenant(admin)
            val customRole = biz.customRole(admin)
            val cases =
                listOf(
                    holder(BusinessScope.tenant(tenantId)) to
                        BusinessAdminCommand.SetTenantStatus(tenantId, BusinessTenantStatus.DISABLED),
                    biz.holder(admin, clientId, customRole, namespace = BusinessRoleNamespace.CUSTOM) to
                        BusinessAdminCommand.SetCustomRoleStatus(customRole, BusinessCustomRoleStatus.DISABLED, "unsafe"),
                )
            cases.forEach { (person, command) ->
                biz.admit(person, on = second).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                val (disabled, admission) =
                    harness.race(
                        holdSql = "SELECT id FROM business_auth.principals WHERE id = '$admin' FOR UPDATE",
                        first = { biz.send(command, ContractSender(admin)) },
                        second = { biz.admit(person, on = second) },
                    )
                withClue(command) {
                    disabled.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
                    admission.shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
                }
            }
        }
    }

    @Test
    fun `a transition for an unknown grant or a stale revision closes nothing`() {
        onDeployment {
            val person = holder()
            biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
            val unknown = UUID.randomUUID()
            val fences = biz.number("SELECT count(*) FROM public.write_fences")

            biz.refused(revoke(unknown), ContractSender(admin)) shouldBe
                ContractRefusal(BusinessError.CONCEALED, "assignment_not_found")
            listOf(unknown to biz.revision(), person.assignmentId to biz.revision() - 1).forEach { (id, pinned) ->
                val refused =
                    first.recovery.transitions
                        .begin(grantRemoval(id, pinned), contextOf(admin, pinned))
                        .shouldBeInstanceOf<TransitionOutcome.Rejected>()
                refused.error shouldBe TransitionError.NOT_ALLOWED
                refused.reason shouldBe "target_out_of_scope"
            }

            biz.grantFence(unknown) shouldBe null
            biz.grantFence(person.assignmentId) shouldBe (1L to false)
            biz.number("SELECT count(*) FROM public.write_fences") shouldBe fences
            biz.assignmentState(person.assignmentId) shouldBe "ACTIVE"
        }
    }

    private fun grantRemoval(
        id: UUID,
        pinnedRevision: Long,
    ) = TransitionCommand(
        action = TransitionAction.GRANT_REMOVAL,
        retryId = "direct-$id",
        closure = ClosureScope.Authority("business", AuthorityKind.GRANT, id.toString()),
        expectedRevision = pinnedRevision,
        targetRef = "business:assignment.revoke:$id",
        pins = TransitionPins(sourceId = id.toString(), sourceRevision = 2L, grantPins = listOf(id.toString())),
    )

    private fun contextOf(
        admin: UUID,
        revision: Long,
    ) = VerifiedTransitionContext(
        audience = TransitionAudience.BUSINESS,
        callerKind = WriteCallerKind.HUMAN,
        callerId = admin.toString(),
        clientId = BusinessContractScenario.OPERATOR_CLIENT.toString(),
        subjectId = admin.toString(),
        actorId = null,
        sid = null,
        namespace = "business",
        scope = WriteScopeKind.BUSINESS,
        tenantId = null,
        workspaceId = null,
        activeTargetRef = "business:administration",
        activeRevision = revision,
        verifiedProofDigest = Digest32.of(ByteArray(Digest32.BYTE_LENGTH) { 7 }),
    )

    @Test
    fun `without a transition service a reduction is impaired and changes no row`() {
        onDeployment {
            val person = holder()
            val before = biz.revision()
            val proof =
                BusinessAdminProof(
                    callerPrincipalId = admin,
                    clientId = BusinessContractScenario.OPERATOR_CLIENT,
                    retryId = "production",
                    verifiedProofDigest = Digest32.of(ByteArray(Digest32.BYTE_LENGTH) { 9 }),
                )

            biz.refusal(first.production.administration.apply(revoke(person.assignmentId), before, proof)) shouldBe
                ContractRefusal(BusinessError.IMPAIRED, "transition_runtime_unavailable")

            biz.assignmentState(person.assignmentId) shouldBe "ACTIVE"
            biz.sessionState(person.sid) shouldBe "ACTIVE"
            biz.revision() shouldBe before
        }
    }
}
