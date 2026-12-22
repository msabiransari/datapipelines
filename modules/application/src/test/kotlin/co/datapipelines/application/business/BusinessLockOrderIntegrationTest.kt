package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Every command takes its locks in one order, and notices when a row changed hands before it was locked (#1292 A9). */
internal class BusinessLockOrderIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    /** The place of a locking statement in the one lock order. */
    private enum class Rank(
        vararg val tables: String,
    ) {
        FENCE("write_transitions", "write_fences", "write_recovery_work", "write_admissions"),
        INSTALLATION("business_auth.installation"),
        PRINCIPAL("business_auth.principals"),
        ROLE("business_auth.role_codes"),
        GRANT(
            "business_auth.assignments",
            "business_auth.identity_links",
            "business_auth.identity_link_attempts",
            "business_auth.approvals",
            "business_auth.command_receipts",
            "business_auth.sessions",
        ),
        DIRECTORY(
            "auth_directory_readiness",
            "auth_identities",
            "auth_identity_bindings",
            "auth_providers",
            "auth_provider_namespaces",
        ),
    }

    /** The ranks locked by [command], one list for each of its transactions that locked anything. */
    private fun lockOrder(command: () -> Unit): List<List<Rank>> {
        val transactions = mutableListOf(mutableListOf<String>())
        bed.dataSource.record(command).map { it.sql.replace(Regex("\\s+"), " ") }.forEach { sql ->
            if (sql == RecordingDataSource.TRANSACTION_END) transactions += mutableListOf<String>() else transactions.last() += sql
        }
        return transactions.map(::ranksLockedBy).filter { it.isNotEmpty() }
    }

    /** The landed service reads the fences of its transition again under the locks it holds: the repeat takes none. */
    private fun ranksLockedBy(transaction: List<String>): List<Rank> {
        val locks = transaction.filter { it.contains(" FOR UPDATE") || it.contains(" FOR SHARE") }
        return locks
            .filterIndexed { index, sql -> !sql.contains("FROM write_fences") || locks.indexOf(sql) == index }
            .map { sql -> withClue(sql) { Rank.entries.single { rank -> rank.tables.any(sql.reads()) } } }
    }

    private fun String.reads(): (String) -> Boolean = { table -> contains(Regex("FROM (public\\.)?$table\\b")) }

    @Test
    fun `one command of each shape locks in the one order`() {
        val user = biz.human(admin)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val service = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.SERVICE, user)
        val link = BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), user, "https://idp.example", "sub-1")
        val verifiedLinkId = biz.stageVerifiedPendingLink(user, email = "lock-order@example.test", subject = "sub-lock-1")
        val privileged = biz.adminGrant(user, biz.always())
        val approvalId = { biz.approve(privileged, admin, biz.approver(admin)) }
        val steps =
            listOf<Pair<Set<Rank>, () -> BusinessAdminCommand>>(
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL) to
                    { BusinessAdminCommand.RegisterClient(UUID.randomUUID(), "app", BusinessClientKind.BROWSER) },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL) to { service },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL) to { link },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.GRANT, Rank.DIRECTORY) to
                    { BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 1L) },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.ROLE) to { biz.grant(user, roleId) },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.ROLE) to { biz.customVersionOfNewRole() },
            )
        steps.forEach { (expected, command) -> checkOrder(expected, command(), Sender(admin)) }
        checkOrder(Rank.entries.toSet() - Rank.FENCE - Rank.DIRECTORY, privileged, Sender(admin, approvalId = approvalId()))

        val assignment = biz.granted(admin, biz.grant(biz.human(admin), roleId), approved = false)
        val reduction = BusinessAdminCommand.RevokeAssignment(assignment, BusinessScope.BUSINESS, 2L, "left")
        checkOrder(setOf(Rank.FENCE, Rank.INSTALLATION, Rank.PRINCIPAL, Rank.GRANT), reduction, Sender(admin))
        checkOrder(setOf(Rank.INSTALLATION, Rank.PRINCIPAL), BusinessAdminCommand.RestoreQuarantine(reason = "drill"), Sender(admin))
    }

    private fun BusinessScenario.customVersionOfNewRole(): BusinessAdminCommand {
        val roleId = UUID.randomUUID()
        applied(BusinessAdminCommand.CreateCustomRole(roleId, "custom.locked"), admin)
        return customVersion(roleId, setOf(ordinaryPermission(admin)))
    }

    private fun checkOrder(
        expected: Set<Rank>,
        command: BusinessAdminCommand,
        sender: Sender,
    ) {
        val current = sender.copy(revision = biz.revision())
        val order = lockOrder { biz.applied(command, current) }
        withClue("$command locked $order") {
            order.first().toSet() shouldBe expected
            order.forEach { it shouldBe it.sorted() }
        }
    }

    @Test
    fun `a session locks both actors in principal id order before writing`() {
        val subject = biz.human(admin)
        val proofActor = biz.human(admin)
        val sessionActor = biz.human(admin)
        val client = biz.client(admin)
        biz.admitted(admin, client, subject)
        holds(BusinessControlledAuthorityKind.ACTING, proofActor, sessionActor)
        val session = biz.session(client, subject, null).copy(actorPrincipalId = sessionActor)

        val statements = bed.dataSource.record { biz.applied(session, Sender(admin, actor = proofActor)) }
        val installation = statements.indexOfFirst { it.sql.contains("FROM business_auth.installation") && it.sql.contains("FOR UPDATE") }
        val principals = statements.indexOfFirst { it.sql.contains("FROM business_auth.principals") && it.sql.contains("FOR UPDATE") }
        val insert = statements.indexOfFirst { it.sql.contains("INSERT INTO business_auth.sessions") }
        (installation in 0 until principals && principals < insert) shouldBe true

        val locks = statements[principals]
        locks.sql.contains("ORDER BY id") shouldBe true
        locks.parameters shouldBe listOf(admin, subject, proofActor, sessionActor).sortedBy(UUID::toString)
        listOf(statements[installation], locks, statements[insert]).map { it.connectionId }.distinct().size shouldBe 1
        locks.autoCommit shouldBe false
    }

    @Test
    fun `a link that changes hands before it is locked is a conflict`() {
        val before = biz.human(admin)
        val after = biz.human(admin)
        val linkId = biz.stageVerifiedPendingLink(before, email = "lock-drift@example.test", subject = "sub-drift-1")
        // A link and its shared binding name the same person (#1337), so the hand-over takes the binding [after] holds.
        val spare = biz.stageVerifiedPendingLink(after, email = "lock-drift-after@example.test", subject = "sub-drift-2")
        val activate = BusinessAdminCommand.ActivateIdentityLink(linkId, 1L)
        val sender = Sender(admin, revision = biz.revision())

        val outcome =
            bed.migratorConnection().use { holder ->
                holder.autoCommit = false
                lockPrincipal(holder, before)
                val running = CompletableFuture.supplyAsync { biz.send(activate, sender) }
                bed.awaitBlockedBy(bed.backendPid(holder))
                handOver(holder, linkId, spare)
                holder.commit()
                running.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }

        outcome.shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().reason shouldBe "lock_set_drift"
        biz.count("business_auth.identity_links", "status = 'PENDING'") shouldBe 1L
    }

    /** Gives [linkId] the person, the subject and the shared binding of [spare], which disappears. */
    private fun handOver(
        holder: Connection,
        linkId: UUID,
        spare: UUID,
    ) = holder
        .prepareStatement(
            "WITH taken AS (DELETE FROM business_auth.identity_links WHERE id = ? RETURNING principal_id, subject, auth_binding_id) " +
                "SELECT principal_id, subject, auth_binding_id FROM taken",
        ).use { take ->
            take.setObject(1, spare)
            take.executeQuery().use { row ->
                check(row.next()) { "The spare link is gone" }
                holder
                    .prepareStatement(
                        "UPDATE business_auth.identity_links SET principal_id = ?, subject = ?, auth_binding_id = ? WHERE id = ?",
                    ).use {
                        it.setObject(1, row.getObject(1))
                        it.setString(2, row.getString(2))
                        it.setObject(3, row.getObject(3))
                        it.setObject(4, linkId)
                        it.executeUpdate()
                    }
            }
        }

    private fun lockPrincipal(
        holder: Connection,
        principalId: UUID,
    ) = holder.prepareStatement("SELECT id FROM business_auth.principals WHERE id = ? FOR UPDATE").use {
        it.setObject(1, principalId)
        it.executeQuery().close()
    }

    private companion object {
        const val WAIT_SECONDS = 20L
    }
}
