package co.datapipelines.application.business

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.auth.business.BusinessGrantRepository
import co.datapipelines.auth.business.BusinessIdentityRepository
import co.datapipelines.auth.business.BusinessInstallationRepository
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.BusinessSetupService
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** Every attempt leaves one audit row, whatever became of it (#1292 A7). [BusinessScenario.send] checks it for every suite. */
internal class BusinessAuditIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    private fun auditOf(action: String): List<Pair<String, String>> =
        bed.migrator.query(
            "SELECT outcome, reason_code FROM business_auth.audit_events WHERE action = ? ORDER BY occurred_at",
            { rs, _ -> rs.getString(1) to rs.getString(2) },
            action,
        )

    private fun newPrincipal() = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)

    @Test
    fun `the refused removal of the last administrator is on record`() {
        val command = BusinessAdminCommand.RevokeAssignment(biz.assignmentOf(admin), BusinessScope.BUSINESS, 2L, "solo")

        biz.refused(command, admin) shouldBe conflict("last_admin_required")

        auditOf("assignment.revoke") shouldContainExactly listOf("DENIED" to "last_admin_required")
    }

    @Test
    fun `conflicts repeats and impaired answers are on record with their own outcome`() {
        val client = BusinessAdminCommand.RegisterClient(UUID.randomUUID(), "app", BusinessClientKind.BROWSER)
        val sender = Sender(admin, revision = biz.revision(), retryId = "register-app")
        biz.applied(client, sender)
        biz.refused(client.copy(clientId = UUID.randomUUID()), admin) shouldBe conflict("constraint_conflict")
        biz.refused(client.copy(code = "other"), sender) shouldBe conflict("idempotency_digest_mismatch")
        biz.applied(client, sender).replayed shouldBe true
        biz.refused(client.copy(clientId = UUID.randomUUID(), code = "late"), Sender(admin, revision = 1L)) shouldBe
            conflict("authorization_revision_mismatch")

        auditOf("client.register") shouldContainExactly
            listOf(
                "ALLOWED" to "client.register",
                "DENIED" to "constraint_conflict",
                "DENIED" to "idempotency_digest_mismatch",
                "REPEATED" to "replayed",
                "DENIED" to "authorization_revision_mismatch",
            )

        val evict = BusinessAdminCommand.EvictRoleCache(BusinessRoleNamespace.STANDARD, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, "stale")
        biz.refused(evict, admin) shouldBe impaired("cache_eviction_authority_unconfigured")
        biz.applied(BusinessAdminCommand.PrepareDisable("maintenance"), admin)
        biz.refused(evict, admin) shouldBe impaired("business_disabled")
        auditOf("role.evict_cache") shouldContainExactly
            listOf("IMPAIRED" to "cache_eviction_authority_unconfigured", "IMPAIRED" to "business_disabled")
    }

    @Test
    fun `an answer that cannot be recorded is impaired and changes nothing`() {
        val nobody = biz.human(admin)
        val revision = biz.revision()
        bed.migrator.execute("REVOKE INSERT ON business_auth.audit_events FROM dp_runtime")
        try {
            listOf(nobody, admin).forEach { caller ->
                val command = newPrincipal()
                val proof = BusinessAdminProof(callerPrincipalId = caller, retryId = "unrecorded-$caller")
                val answer = biz.administration.apply(command, revision, proof).shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
                answer.error shouldBe BusinessError.IMPAIRED
                answer.reason shouldBe "audit_unavailable"
                biz.count("business_auth.principals", "id = '${command.principalId}'") shouldBe 0L
            }
            shouldThrow<BusinessSetupException> { bed.operators.issueBootstrapProof(bootstrapRequest()) }.code shouldBe "audit_unavailable"
        } finally {
            bed.migrator.execute("GRANT INSERT ON business_auth.audit_events TO dp_runtime")
        }
        biz.revision() shouldBe revision
    }

    private fun bootstrapRequest() = BusinessSetupIssueRequest(UUID.randomUUID(), "op-late", null, "ticket-late", "again")

    @Test
    fun `every refused setup attempt is on record without its proof`() {
        val target = UUID.randomUUID()
        val marker = "marker-${UUID.randomUUID()}"
        biz.human(admin)
        val requests =
            listOf<() -> Unit>(
                { bed.operators.issueBootstrapProof(bootstrapRequest().copy(targetPrincipalId = target)) },
                { bed.operators.issueRecoveryProof(BusinessSetupIssueRequest(target, "op-late", "reviewer-9", "ticket-x", "lost")) },
                { bed.operators.confirmProof(BusinessSetupConfirmRequest(marker, target, operatorId = "op-late")) },
            )

        requests.map { shouldThrow<BusinessSetupException> { it() }.code } shouldContainExactly
            listOf("already_bootstrapped", "recovery_not_eligible", "proof_invalid")

        val rows =
            bed.migrator.queryForList(
                "SELECT * FROM business_auth.audit_events WHERE subject_principal_id = ? ORDER BY occurred_at",
                target,
            )
        rows.map { it["action"] to it["outcome"] } shouldContainExactly
            listOf(
                "business.bootstrap.issue" to "DENIED",
                "business.recovery.issue" to "DENIED",
                "business.setup.confirm" to "DENIED",
            )
        rows.map { it["operator_id"] }.distinct() shouldBe listOf("op-late")
        rows.map { it["reviewer_id"] } shouldContainExactly listOf(null, "reviewer-9", null)
        rows.toString() shouldNotContain marker
        rows.toString() shouldNotContain BusinessDigestSupport.sha256Hex(marker)
    }

    @Test
    fun `without the schema a setup refusal is answered and stored nowhere`() {
        val elsewhere = SharedPostgres.dataSource()
        val jdbc = JdbcTemplate(elsewhere)
        val installation = BusinessInstallationRepository(jdbc)
        val setup = BusinessSetupService(installation, BusinessIdentityRepository(jdbc), BusinessGrantRepository(jdbc))
        val operators = BusinessOperatorFacade(setup, installation, DataSourceTransactionManager(elsewhere))

        val blank = BusinessSetupConfirmRequest(" ", UUID.randomUUID())
        shouldThrow<BusinessSetupException> { operators.confirmProof(blank) }.code shouldBe "invalid_input"
        shouldThrow<DataAccessException> { operators.issueBootstrapProof(bootstrapRequest()) }
    }

    @Test
    fun `an administration command never runs inside a callers transaction`() {
        val inside = TransactionTemplate(bed.transactionManager)
        shouldThrow<IllegalStateException> {
            inside.execute {
                biz.administration.apply(newPrincipal(), 1L, BusinessAdminProof(callerPrincipalId = admin, retryId = "nested"))
            }
        }
        biz.refused(newPrincipal().copy(kind = BusinessPrincipalKind.SERVICE), admin) shouldBe invalid("service_owner_required")
    }
}
