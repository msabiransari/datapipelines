package co.datapipelines.integration

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessGrantResolution
import co.datapipelines.authorization.BusinessGrantResolveRequest
import co.datapipelines.authorization.BusinessScope
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** PostgreSQL workload for Business tenant grants and primary reads on independently prepared inputs. */
internal class TenantAssignmentBenchmark(
    private val harness: BusinessMetadataContractHarness,
    private val warmUps: Int,
    private val operations: Int,
    private val timedRuns: (Int, () -> Unit) -> List<Long>,
) {
    enum class Path { COLD, WARM, DENIED, IMPAIRED }

    private data class Input(
        val command: BusinessAdminCommand.GrantAssignment,
        val resolve: BusinessGrantResolveRequest,
    )

    private class Fixture(
        val caller: UUID,
        val inputs: List<Input>,
    )

    fun measure(
        path: Path,
        workers: Int,
    ) {
        harness.reset()
        val fixture =
            harness.openReplica().use { preparation ->
                prepare(preparation, path).also { seeded ->
                    if (path == Path.COLD) {
                        val biz = BusinessContractScenario(harness, preparation)
                        val revisionOrder = Any()
                        seeded.inputs.take(warmUps).forEach { execute(path, preparation, biz, seeded.caller, it, revisionOrder) }
                    }
                }
            }
        harness.openReplica(poolSize = workers + 2).use { replica ->
            val biz = BusinessContractScenario(harness, replica)
            val revisionOrder = Any()
            val sequence = AtomicInteger(if (path == Path.COLD) warmUps else 0)
            val runOne = {
                val input = fixture.inputs[sequence.getAndIncrement()]
                execute(path, replica, biz, fixture.caller, input, revisionOrder)
            }
            fault(path, revoke = true)
            try {
                if (path != Path.COLD) repeat(warmUps) { runOne() }
                val before = storage(biz)
                replica.statements.reset()
                val latencies = timedRuns(workers, runOne)
                val after = storage(biz)
                sequence.get() shouldBe operations + warmUps
                val grants = if (path == Path.COLD || path == Path.WARM) operations.toLong() else 0L
                after.grants - before.grants shouldBe grants
                after.receipts - before.receipts shouldBe grants
                after.revision - before.revision shouldBe grants
                report(path, workers, latencies, replica, before, after)
            } finally {
                fault(path, revoke = false)
            }
        }
    }

    private fun prepare(
        replica: BusinessContractReplica,
        path: Path,
    ): Fixture {
        val biz = BusinessContractScenario(harness, replica)
        val admin = biz.administrator()
        biz.applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        val client = biz.client(admin)
        val initialRole = biz.ordinaryRole(admin)
        val newRole = biz.ordinaryRole(admin)
        return Fixture(admin, List(operations + warmUps) { input(path, biz, admin, client, initialRole, newRole) })
    }

    private fun input(
        path: Path,
        biz: BusinessContractScenario,
        admin: UUID,
        client: UUID,
        initialRole: UUID,
        newRole: UUID,
    ): Input {
        val person = biz.human(admin)
        val tenant = biz.tenant(admin)
        biz.applied(biz.membership(tenant, person), admin)
        biz.admitted(admin, client, person)
        val scope = BusinessScope.tenant(tenant)
        val proposed = biz.grant(person, newRole, scope)
        val selected =
            if (path == Path.DENIED || path == Path.IMPAIRED) {
                val initial = biz.grant(person, initialRole, scope)
                biz.applied(initial, admin)
                initial.assignmentId
            } else {
                proposed.assignmentId
            }
        return Input(proposed, BusinessGrantResolveRequest(person, client, BusinessContractScenario.AUDIENCE, selected))
    }

    private fun execute(
        path: Path,
        replica: BusinessContractReplica,
        biz: BusinessContractScenario,
        caller: UUID,
        input: Input,
        revisionOrder: Any,
    ) {
        when (path) {
            Path.COLD, Path.WARM -> {
                // The real installation has one writer revision. Keep the read and grant ordered across workers.
                synchronized(revisionOrder) { biz.applied(input.command, caller) }
                replica.runtime.grants
                    .resolve(input.resolve)
                    .shouldBeInstanceOf<BusinessGrantResolution.Resolved>()
                    .assignment.id shouldBe input.command.assignmentId
            }

            Path.DENIED -> {
                val outcome =
                    synchronized(revisionOrder) { biz.send(input.command, ContractSender(caller)) }
                        .shouldBeInstanceOf<BusinessAdminOutcome.Rejected>()
                (outcome.error to outcome.reason) shouldBe (BusinessError.CONFLICT to "overlapping_active_assignment")
            }

            Path.IMPAIRED -> {
                replica.runtime.grants.resolve(input.resolve) shouldBe
                    BusinessGrantResolution.Rejected(BusinessError.IMPAIRED, "tenant_assignment_unavailable")
            }
        }
    }

    private fun fault(
        path: Path,
        revoke: Boolean,
    ) {
        if (path != Path.IMPAIRED) return
        val sql =
            if (revoke) {
                "REVOKE SELECT ON business_auth.assignments FROM ${MetadataLogins.RUNTIME}"
            } else {
                "GRANT SELECT ON business_auth.assignments TO ${MetadataLogins.RUNTIME}"
            }
        harness.migrator.execute(sql)
    }

    private data class Storage(
        val grants: Long,
        val receipts: Long,
        val audit: Long,
        val revision: Long,
        val bytes: Long,
    )

    private fun storage(biz: BusinessContractScenario): Storage =
        Storage(
            biz.number("SELECT count(*) FROM business_auth.assignments"),
            biz.number("SELECT count(*) FROM business_auth.command_receipts"),
            biz.number("SELECT count(*) FROM business_auth.audit_events"),
            biz.revision(),
            biz.number(
                "SELECT sum(pg_total_relation_size(oid)) FROM pg_class WHERE relnamespace = 'business_auth'::regnamespace " +
                    "AND relname IN ('assignments','command_receipts','audit_events','assignment_hold_members')",
            ),
        )

    private fun report(
        path: Path,
        workers: Int,
        sorted: List<Long>,
        replica: BusinessContractReplica,
        before: Storage,
        after: Storage,
    ) {
        val median = sorted[(sorted.size - 1) / 2] / NANOS_PER_MS
        val p95 = sorted[(sorted.size - 1) * 95 / 100] / NANOS_PER_MS
        println(
            "BENCHMARK_1339 path=${path.name.lowercase()} concurrency=$workers attempts=${sorted.size} " +
                "statements_read=${replica.statements.read.get()} statements_written=${replica.statements.written.get()} " +
                "grants=${after.grants - before.grants} receipts=${after.receipts - before.receipts} audit=${after.audit - before.audit} " +
                "bytes=${after.bytes - before.bytes} median_ms=${"%.2f".format(median)} p95_ms=${"%.2f".format(p95)}",
        )
    }

    private companion object {
        const val NANOS_PER_MS = 1_000_000.0
    }
}
