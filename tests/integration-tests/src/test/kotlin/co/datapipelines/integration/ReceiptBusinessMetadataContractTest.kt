package co.datapipelines.integration

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Receipt disclosure while Business authority changes on the other replica. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ReceiptBusinessMetadataContractTest {
    private val database by lazy { SharedE2e.scratchDatabase("business_receipts_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    private class Retry(
        deployment: ReductionContractDeployment,
        pending: Boolean,
    ) {
        val person = deployment.holder()
        val manager = deployment.manager()
        val command = deployment.revoke(person.assignmentId)
        val original = ContractSender(manager.first, revision = deployment.biz.revision())
        val progress: BusinessAdminOutcome =
            with(deployment) {
                if (pending) biz.admit(person).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                biz.send(command, original)
            }
        val receipt =
            if (pending) {
                progress.shouldBeInstanceOf<BusinessAdminOutcome.Pending>().receipt
            } else {
                progress.shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
            }
        val retrySender = original.copy(correlationId = UUID.randomUUID())
        val revokeManager = deployment.revoke(manager.second)
        val revoker = ContractSender(deployment.admin, revision = deployment.biz.revision())
    }

    private fun ReductionContractDeployment.receiptRow(id: UUID): String? =
        biz.text("SELECT to_jsonb(r)::text FROM business_auth.command_receipts r WHERE id = ?", id)

    private fun ReductionContractDeployment.refuseRetry(
        result: BusinessAdminOutcome,
        sender: ContractSender,
    ) {
        biz.refusal(result) shouldBe ContractRefusal(BusinessError.DENIED, "caller_not_authorized")
        assertAudit(requireNotNull(sender.correlationId), "DENIED", "caller_not_authorized")
    }

    private fun assertDisclosed(
        result: BusinessAdminOutcome,
        id: UUID,
    ) {
        val receipt = result.shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
        receipt.receiptId shouldBe id
        receipt.replayed shouldBe true
    }

    @Test
    fun `a terminal reduction receipt is disclosed under the installation lock`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = false)
            val trace =
                second.statements.record {
                    assertDisclosed(biz.send(replay.command, replay.retrySender, second), replay.receipt.receiptId)
                }
            assertLockedReceiptRead(trace)
            assertAudit(requireNotNull(replay.retrySender.correlationId), "REPEATED", "replayed")
        }
    }

    @Test
    fun `a terminal retry waiting behind revocation is refused without touching its receipt`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = false)
            val before = receiptRow(replay.receipt.receiptId)
            val (revoked, _) =
                harness.race(
                    lockPrincipal(admin),
                    { biz.send(replay.revokeManager, replay.revoker) },
                    { refuseRetry(biz.send(replay.command, replay.retrySender, second), replay.retrySender) },
                )
            revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            receiptRow(replay.receipt.receiptId) shouldBe before
        }
    }

    @Test
    fun `a terminal retry holding the installation lock precedes revocation`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = false)
            val (retried, revoked) =
                harness.race(
                    lockPrincipal(replay.manager.first),
                    { biz.send(replay.command, replay.retrySender, second) },
                    { biz.send(replay.revokeManager, replay.revoker) },
                )
            assertDisclosed(retried, replay.receipt.receiptId)
            revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            val next = replay.retrySender.copy(correlationId = UUID.randomUUID())
            refuseRetry(biz.send(replay.command, next, second), next)
        }
    }

    @Test
    fun `pending replay releases its first transaction before begin then locks again before disclosure`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = true)
            val trace =
                second.statements.record {
                    val answer = biz.send(replay.command, replay.retrySender, second).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
                    answer.transitionId shouldBe replay.receipt.transitionId
                    answer.receipt.receiptId shouldBe replay.receipt.receiptId
                    answer.receipt.replayed shouldBe true
                }
            assertAudit(requireNotNull(replay.retrySender.correlationId), "REPEATED", "replayed")
            val transactions = trace.filter { it.inTransaction }.splitTransactions()
            transactions.size shouldBe 4
            assertLockedReceiptRead(transactions[0])
            val firstLock = transactions[1].first { !it.sql.startsWith("SELECT pg_catalog.set_config(") }
            firstLock.sql.contains("pg_catalog.pg_advisory_xact_lock") shouldBe true
            transactions[1].none { it.sql.contains("business_auth.") } shouldBe true
            assertLockedReceiptRead(transactions[2])
        }
    }

    @Test
    fun `a pending retry rechecks authority after the transition replay returns`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = true)
            val entered = CompletableFuture<Unit>()
            val resume = CompletableFuture<Unit>()
            second.afterBegin = {
                entered.complete(Unit)
                resume.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }
            val retry =
                CompletableFuture.supplyAsync {
                    refuseRetry(biz.send(replay.command, replay.retrySender, second), replay.retrySender)
                }
            try {
                entered.get(WAIT_SECONDS, TimeUnit.SECONDS)
                val (revoked, _) =
                    harness.race(
                        lockPrincipal(admin),
                        { biz.send(replay.revokeManager, replay.revoker) },
                        {
                            resume.complete(Unit)
                            retry.get(WAIT_SECONDS, TimeUnit.SECONDS)
                        },
                    )
                revoked.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            } finally {
                resume.complete(Unit)
            }

            val id = replay.receipt.receiptId
            biz.receiptState(id) shouldBe "PENDING"
            biz.text("SELECT transition_id FROM business_auth.command_receipts WHERE id = ?", id) shouldBe
                replay.receipt.transitionId.toString()
            biz.sweep(second)
            biz.receiptState(id) shouldBe "APPLIED"
        }
    }

    @Test
    fun `an in flight duplicate checks its receipt after begin returns`() {
        harness.inReductionDeployment {
            val (caller, _) = manager()
            val command = revoke(holder().assignmentId)
            val sender = ContractSender(caller, revision = biz.revision())
            val (original, observed) =
                harness.race(
                    lockPrincipal(caller),
                    { biz.send(command, sender) },
                    {
                        lateinit var retry: BusinessAdminOutcome
                        val trace = second.statements.record { retry = biz.send(command, sender, second) }
                        retry to trace
                    },
                )
            val receipt = original.shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt
            receipt.replayed shouldBe false
            val (retry, trace) = observed
            val duplicate =
                when (retry) {
                    is BusinessAdminOutcome.Applied -> retry.receipt
                    is BusinessAdminOutcome.Pending -> retry.receipt
                    is BusinessAdminOutcome.Rejected -> error("The duplicate was refused: ${retry.reason}")
                }
            duplicate.receiptId shouldBe receipt.receiptId
            duplicate.replayed shouldBe true
            val returned = trace.indexOfFirst { it.sql == StatementCountingDataSource.BEGIN_RETURNED }
            (returned > 0) shouldBe true
            assertLockedReceiptRead(trace.drop(returned + 1))
        }
    }

    @Test
    fun `an in flight duplicate of a self revocation cannot disclose its receipt`() {
        harness.inReductionDeployment {
            val (caller, assignment) = manager()
            val command = revoke(assignment)
            val sender = ContractSender(caller, revision = biz.revision())
            val retry = sender.copy(correlationId = UUID.randomUUID())
            val (original, _) =
                harness.race(
                    lockPrincipal(caller),
                    { biz.send(command, sender) },
                    { refuseRetry(biz.send(command, retry, second), retry) },
                )
            original.shouldBeInstanceOf<BusinessAdminOutcome.Applied>().receipt.replayed shouldBe false
        }
    }

    @Test
    fun `a retry digest conflict is disclosed only to a caller who still holds authority`() {
        harness.inReductionDeployment {
            val replay = Retry(this, pending = false)
            val changed = replay.command.copy(reason = "different input")
            val before = receiptRow(replay.receipt.receiptId)
            val trace =
                second.statements.record {
                    biz.refusal(biz.send(changed, replay.retrySender, second)) shouldBe
                        ContractRefusal(BusinessError.CONFLICT, "idempotency_digest_mismatch")
                }
            assertLockedReceiptRead(trace)
            receiptRow(replay.receipt.receiptId) shouldBe before

            biz.applied(replay.revokeManager, replay.revoker)
            val next = replay.retrySender.copy(correlationId = UUID.randomUUID())
            refuseRetry(biz.send(changed, next, second), next)
            receiptRow(replay.receipt.receiptId) shouldBe before
        }
    }

    private fun assertLockedReceiptRead(trace: List<ContractStatement>) {
        val lock = trace.indexOfFirst { it.inTransaction && "FROM business_auth.installation" in it.sql && "FOR UPDATE" in it.sql }
        val receipt = trace.indexOfFirst { it.inTransaction && "FROM business_auth.command_receipts" in it.sql }
        (lock in 0 until receipt) shouldBe true
        trace[lock].connectionId shouldBe trace[receipt].connectionId
        trace.subList(lock, receipt).none { it.sql == StatementCountingDataSource.TRANSACTION_END } shouldBe true
    }

    private fun List<ContractStatement>.splitTransactions(): List<List<ContractStatement>> {
        val result = mutableListOf<List<ContractStatement>>()
        var start = 0
        forEachIndexed { i, statement ->
            if (statement.sql == StatementCountingDataSource.TRANSACTION_END) {
                result += subList(start, i)
                start = i + 1
            }
        }
        return result
    }

    private companion object {
        const val WAIT_SECONDS = 20L
    }
}
