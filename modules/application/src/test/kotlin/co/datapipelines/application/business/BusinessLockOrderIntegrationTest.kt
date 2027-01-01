package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.auth.business.VerifiedConfiguredSetupIntent
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessControlledAuthorityKind
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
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

        /** #1337 r3 D4: provider and namespace, readiness, email key, credential key, before any side-local row. */
        DIRECTORY(
            "auth_directory_readiness",
            "auth_identities",
            "auth_identity_bindings",
            "auth_providers",
            "auth_provider_namespaces",
        ),
        PRINCIPAL("business_auth.principals"),
        ROLE("business_auth.role_codes"),
        GRANT(
            "business_auth.assignments",
            "business_auth.identity_links",
            "business_auth.identity_link_attempts",
            "business_auth.identity_link_intents",
            "business_auth.approvals",
            "business_auth.command_receipts",
            "business_auth.sessions",
        ),

        /** #1239 §A.4: what a sign-in still holds in hand, after the session it belongs to. */
        CREDENTIAL("business_auth.opening_grants", "business_auth.session_bearers", "business_auth.page_proofs"),
    }

    /** The ranks locked by [command], one list for each of its transactions that locked anything. */
    private fun lockOrder(command: () -> Unit): List<List<Rank>> = lockedStatements(command).map(::ranksOf).filter { it.isNotEmpty() }

    /** Each transaction's locking statements, with their parameters, in the order they ran. */
    private fun lockedStatements(command: () -> Unit): List<List<Pair<String, List<Any?>>>> {
        val transactions = mutableListOf(mutableListOf<Pair<String, List<Any?>>>())
        bed.dataSource.record(command).forEach { statement ->
            val sql = statement.sql.replace(Regex("\\s+"), " ")
            if (sql == RecordingDataSource.TRANSACTION_END) {
                transactions += mutableListOf<Pair<String, List<Any?>>>()
            } else if (sql.contains(" FOR UPDATE") || sql.contains(" FOR SHARE")) {
                transactions.last() += sql to statement.parameters
            }
        }
        return transactions.map(::firstTakes)
    }

    /**
     * The landed service reads the fences of its transition again under the locks it holds, and the directory writer
     * re-reads the keys an administration command locked before its principals (#1337 r3 D4): a statement that repeats
     * one already run in the same transaction, with the same parameters, acquires nothing, so it is not a lock taken.
     */
    private fun firstTakes(transaction: List<Pair<String, List<Any?>>>): List<Pair<String, List<Any?>>> =
        transaction.filterIndexed { index, statement ->
            val (sql, _) = statement
            val repeat = transaction.indexOf(statement) != index
            !(repeat && (sql.contains("FROM write_fences") || Rank.DIRECTORY.tables.any(sql.reads())))
        }

    private fun ranksOf(transaction: List<Pair<String, List<Any?>>>): List<Rank> =
        transaction.map { (sql, _) -> withClue(sql) { Rank.entries.single { rank -> rank.tables.any(sql.reads()) } } }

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
                setOf(Rank.INSTALLATION, Rank.DIRECTORY, Rank.PRINCIPAL, Rank.GRANT) to
                    { BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 1L) },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.ROLE) to { biz.grant(user, roleId) },
                setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.ROLE) to { biz.customVersionOfNewRole() },
            )
        steps.forEach { (expected, command) -> checkOrder(expected, command(), Sender(admin)) }
        val privilegedRanks = setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.ROLE, Rank.GRANT)
        checkOrder(privilegedRanks, privileged, Sender(admin, approvalId = approvalId()))

        val assignment = biz.granted(admin, biz.grant(biz.human(admin), roleId), approved = false)
        val reduction = BusinessAdminCommand.RevokeAssignment(assignment, BusinessScope.BUSINESS, 2L, "left")
        checkOrder(setOf(Rank.FENCE, Rank.INSTALLATION, Rank.PRINCIPAL, Rank.GRANT), reduction, Sender(admin))
        val everySession = setOf(Rank.INSTALLATION, Rank.PRINCIPAL, Rank.GRANT, Rank.CREDENTIAL)
        checkOrder(everySession, BusinessAdminCommand.RestoreQuarantine(reason = "drill"), Sender(admin))
        val restore = BusinessAdminCommand.RestoreQuarantine(twoLinks().map { it.linkId }.toSet(), setOf(assignment), "drill")
        checkOrder(everySession + Rank.DIRECTORY, restore, Sender(admin))
    }

    @Test
    fun `every caller of the directory writer takes the directory keys before its side-local rows`() {
        val person = biz.human(admin)
        val intentId = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePendingIdentityLink(intentId, person, ISSUER, "sub-intent"), admin)
        val directoryFirst = setOf(Rank.INSTALLATION, Rank.DIRECTORY, Rank.PRINCIPAL, Rank.GRANT)

        val revokeIntent = BusinessAdminCommand.RevokeIdentityLink(intentId, 1L, "withdrawn")
        checkOrder(setOf(Rank.FENCE, Rank.INSTALLATION, Rank.PRINCIPAL, Rank.GRANT, Rank.CREDENTIAL), revokeIntent, Sender(admin))

        val attempt = enrollmentAttempt(person, "sub-order", "order@example.test")
        val reserved = recorded("reservePending", directoryFirst) { bed.enrollment.reservePending(attempt) }
        bed.domainReceiptVerifier.allowReceipt(attempt.attemptId, "receipt-order")
        recorded("confirmPending", directoryFirst) {
            bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt-order")
        }
        recorded("confirmPending repeated", directoryFirst) {
            bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt-order")
        }
        val removal = BusinessAdminCommand.RevokeIdentityLink(attempt.linkId, 1L, "removed")
        checkOrder(directoryFirst + Rank.FENCE + Rank.CREDENTIAL, removal, Sender(admin))

        val aborted = bed.enrollment.reservePending(enrollmentAttempt(person, "sub-abort", "abort@example.test"))
        recorded("abortPending", setOf(Rank.INSTALLATION, Rank.DIRECTORY, Rank.GRANT)) {
            bed.enrollment.abortPending(aborted.attemptId, aborted.generation)
        }

        val disable = BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "suspended")
        checkOrder(directoryFirst + Rank.FENCE + Rank.CREDENTIAL, disable, Sender(admin))

        val restored = twoLinks()
        restoreLockSequence(restored) shouldBe
            listOf("installation", "auth_directory_readiness") +
            restored.map { "auth_identities ${it.identityId}" }.sorted() +
            restored.map { "auth_identity_bindings ${it.bindingId}" }.sorted() +
            listOf("principals") +
            restored.map { "identity_links ${it.linkId}" }.sorted() +
            listOf("sessions", "opening_grants")
    }

    @Test
    fun `a restore waiting for a login email holds no credential a sign-in would take next`() {
        val (first, second) = twoLinks().sortedBy { it.linkId.toString() }
        val restore = BusinessAdminCommand.RestoreQuarantine(setOf(first.linkId, second.linkId), emptySet(), "restored")
        val sender = Sender(admin, revision = biz.revision())

        val outcome =
            bed.migratorConnection().use { signIn ->
                signIn.autoCommit = false
                lockRow(signIn, "public.auth_identities", second.identityId)
                val restoring = CompletableFuture.supplyAsync { biz.send(restore, sender) }
                bed.awaitBlockedBy(bed.backendPid(signIn))
                // Every writer takes emails before credentials, so this one is free; NOWAIT fails the test if it is not.
                lockRow(signIn, "public.auth_identity_bindings", first.bindingId, "NOWAIT")
                signIn.commit()
                restoring.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }

        outcome.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
    }

    @Test
    fun `a restore ends the named links with their credentials, parks waiting links and ends every session once`() {
        val restored = twoLinks()
        val waiting = biz.stageVerifiedPendingLink(biz.human(admin), email = "waiting@example.test", subject = "sub-waiting")
        val client = biz.client(admin)
        val user = biz.human(admin)
        biz.admitted(admin, client, user)
        val sid = biz.opened(admin, biz.session(client, user, null))
        val command = BusinessAdminCommand.RestoreQuarantine(restored.map { it.linkId }.toSet(), emptySet(), "restored")
        val epoch = restoreEpoch()

        val receipt = biz.applied(command, admin)

        restored.forEach { link ->
            biz.count("business_auth.identity_links", "id = '${link.linkId}' AND status = 'REVOKED'") shouldBe 1L
            directoryRow(link) shouldBe "REVOKED:${link.principalId}:${link.identityId}"
        }
        biz.count("business_auth.identity_links", "id = '$waiting' AND status = 'QUARANTINED'") shouldBe 1L
        biz.sessionState(sid) shouldBe "REVOKED"
        restoreEpoch() shouldBe epoch + 1
        biz.count("business_auth.command_receipts", "command_kind = '${command.commandKind}' AND state = 'APPLIED'") shouldBe 1L
        receipt.resultRef shouldBe "restore_quarantine:epoch=${epoch + 1}"
        // The credentials stay reserved: nobody else can take one.
        val other = enrollmentAttempt(biz.human(admin), restored.first().subject, "other@example.test")
        shouldThrow<BusinessSetupException> { bed.enrollment.reservePending(other) }.code shouldBe
            SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
    }

    @Test
    fun `both setup entries lock the installation, then the directory, then the people they create`() {
        val target = UUID.randomUUID()
        // The callback is #1298's; here it only creates the person, which takes no lock of its own.
        recorded("reserveConfiguredSetup", setOf(Rank.INSTALLATION, Rank.DIRECTORY)) {
            bed.operators.reserveConfiguredSetup(
                VerifiedConfiguredSetupIntent(UUID.randomUUID(), "op-order", "ev-order", "configured_setup"),
                target,
                "configured@example.test",
            ) {
                bed.repositories.identity.insertPrincipal(target, "human")
                target
            }
        }
        bed.reset()
        // Command setup carries no identity, so it takes no directory key at all.
        val setup = lockedStatements { biz.bootstrapAdmin() }.flatten().map { it.first }
        withClue("confirmProof locked $setup") {
            setup.isNotEmpty() shouldBe true
            setup.none { sql -> Rank.DIRECTORY.tables.any(sql.reads()) } shouldBe true
        }
    }

    @Test
    fun `a reservation holding its locks makes a status change of the same person wait, and no deadlock follows`() {
        val person = biz.human(admin)
        val attempt = enrollmentAttempt(person, "sub-race-1", "race-1@example.test")
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        var reservingPid = 0
        // #1254 joins reservePending inside its own open metadata transaction (r3 D4): this one stays open, holding its locks.
        val reserving =
            CompletableFuture.supplyAsync {
                TransactionTemplate(bed.transactionManager).execute {
                    bed.enrollment.reservePending(attempt)
                    reservingPid = JdbcTemplate(bed.dataSource).queryForObject("SELECT pg_backend_pid()", Int::class.java) ?: 0
                    held.countDown()
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                }
            }
        held.await(WAIT_SECONDS, TimeUnit.SECONDS) shouldBe true
        val disable = BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "race")
        val disabling = CompletableFuture.supplyAsync { biz.send(disable, Sender(admin, revision = biz.revision())) }

        bed.awaitBlockedBy(reservingPid)
        release.countDown()

        reserving.get(WAIT_SECONDS, TimeUnit.SECONDS)
        disabling.get(WAIT_SECONDS, TimeUnit.SECONDS).shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        biz.count("business_auth.principals", "id = '$person' AND status = 'DISABLED'") shouldBe 1L
        // A waiting reservation is not a usable method: the status change leaves it waiting, never active.
        biz.count("public.auth_identity_bindings", "local_account_id = '$person' AND state = 'PENDING'") shouldBe 1L
        biz.count("business_auth.identity_link_attempts", "principal_id = '$person' AND state = 'PENDING'") shouldBe 1L
    }

    @Test
    fun `a status change holding the directory keys makes a reservation of the same person wait, and no deadlock follows`() {
        val person = biz.human(admin)
        val attempt = enrollmentAttempt(person, "sub-race-2", "race-2@example.test")
        val disable = BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "race")
        val sender = Sender(admin, revision = biz.revision())

        val (disabled, reserved) =
            bed.migratorConnection().use { holder ->
                holder.autoCommit = false
                lockPrincipal(holder, person)
                // The status change takes the installation and the directory keys, then waits here for the person.
                val disabling = CompletableFuture.supplyAsync { biz.send(disable, sender) }
                bed.awaitBlockedBy(bed.backendPid(holder))
                val reserving = CompletableFuture.supplyAsync { runCatching { bed.enrollment.reservePending(attempt) } }
                bed.awaitLockWaiters(2)
                holder.commit()
                disabling.get(WAIT_SECONDS, TimeUnit.SECONDS) to reserving.get(WAIT_SECONDS, TimeUnit.SECONDS)
            }

        disabled.shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
        val refusal = reserved.exceptionOrNull().shouldBeInstanceOf<BusinessSetupException>()
        withClue(generateSequence<Throwable>(refusal) { it.cause }.joinToString { it.toString() }) {
            refusal.code shouldBe "principal_ineligible"
        }
        biz.count("business_auth.principals", "id = '$person' AND status = 'DISABLED'") shouldBe 1L
        biz.count("public.auth_identity_bindings", "local_account_id = '$person'") shouldBe 0L
        biz.count("public.auth_identities", "local_account_id = '$person'") shouldBe 0L
        biz.count("business_auth.identity_link_attempts", "principal_id = '$person'") shouldBe 0L
    }

    /** Runs [call] once while recording and checks the ranks of the transaction that locked a directory key or the most. */
    private fun <T> recorded(
        label: String,
        expected: Set<Rank>,
        call: () -> T,
    ): T {
        var result: T? = null
        val order = lockOrder { result = call() }
        withClue("$label locked $order") {
            order.flatten().toSet() shouldBe expected
            order.forEach { it shouldBe it.sorted() }
        }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    private fun enrollmentAttempt(
        person: UUID,
        subject: String,
        email: String,
    ) = VerifiedBusinessEnrollmentAttempt(
        attemptId = UUID.randomUUID(),
        linkId = UUID.randomUUID(),
        principalId = person,
        providerId = PROVIDER,
        providerRevision = 1L,
        issuer = ISSUER,
        subject = subject,
        verifiedEmail = email,
    )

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

    @Test
    fun `a restored link that changes hands or credentials before it is locked is a conflict`() {
        listOf(true, false).forEach { samePerson ->
            bed.reset()
            val caller = administrator()
            val before = biz.human(caller)
            val after = if (samePerson) before else biz.human(caller)
            val linkId = biz.stageVerifiedPendingLink(before, email = "restore-drift@example.test", subject = "sub-restore-1")
            val spareEmail = if (samePerson) "restore-drift@example.test" else "restore-drift-2@example.test"
            val spare = biz.stageVerifiedPendingLink(after, email = spareEmail, subject = "sub-restore-2")
            val restore = BusinessAdminCommand.RestoreQuarantine(setOf(linkId), emptySet(), "restored")
            val sender = Sender(caller, revision = biz.revision())
            val epoch = restoreEpoch()

            val outcome =
                bed.migratorConnection().use { holder ->
                    holder.autoCommit = false
                    lockPrincipal(holder, before)
                    val running = CompletableFuture.supplyAsync { biz.send(restore, sender) }
                    bed.awaitBlockedBy(bed.backendPid(holder))
                    handOver(holder, linkId, spare)
                    holder.commit()
                    running.get(WAIT_SECONDS, TimeUnit.SECONDS)
                }

            withClue("same person: $samePerson") {
                outcome.shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().reason shouldBe "lock_set_drift"
                biz.count("business_auth.identity_links", "id = '$linkId' AND status = 'PENDING'") shouldBe 1L
                biz.count("public.auth_identity_bindings", "state = 'REVOKED'") shouldBe 0L
                restoreEpoch() shouldBe epoch
            }
        }
    }

    /** One active link of one person, and the directory rows behind it. */
    private data class HeldLink(
        val linkId: UUID,
        val principalId: UUID,
        val identityId: UUID,
        val bindingId: UUID,
        val subject: String,
    )

    private fun twoLinks(): List<HeldLink> =
        List(2) {
            val person = biz.human(admin)
            val subject = "sub-restore-$person"
            val linkId = biz.stageVerifiedPendingLink(person, email = "restore-$person@example.test", subject = subject)
            biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
            val binding = bed.sharedDirectory.findBusinessBindingsByPrincipal(person).single()
            HeldLink(linkId, person, requireNotNull(binding.identityId), binding.id, subject)
        }

    /** Every lock the restore of [links] takes, in order: the table, and for a row taken by its id the id. */
    private fun restoreLockSequence(links: List<HeldLink>): List<String> {
        val command = BusinessAdminCommand.RestoreQuarantine(links.map { it.linkId }.toSet(), emptySet(), "restored")
        val sender = Sender(admin, revision = biz.revision())
        return lockedStatements { biz.applied(command, sender) }.first { it.isNotEmpty() }.map { (sql, parameters) ->
            val table = requireNotNull(Regex("FROM (?:public\\.|business_auth\\.)?(\\w+)").find(sql)) { sql }.groupValues[1]
            if (table in ROWS_BY_ID) "$table ${parameters.single()}" else table
        }
    }

    private fun directoryRow(link: HeldLink): String? =
        bed.migrator.queryForObject(
            "SELECT concat_ws(':', state, local_account_id, identity_id) FROM public.auth_identity_bindings WHERE id = ?",
            String::class.java,
            link.bindingId,
        )

    private fun restoreEpoch(): Long =
        bed.migrator.queryForObject("SELECT restore_epoch FROM business_auth.installation", Long::class.java) ?: 0L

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
    ) = lockRow(holder, "business_auth.principals", principalId)

    private fun lockRow(
        holder: Connection,
        table: String,
        id: UUID,
        wait: String = "",
    ) = holder.prepareStatement("SELECT id FROM $table WHERE id = ? FOR UPDATE $wait").use {
        it.setObject(1, id)
        it.executeQuery().close()
    }

    private companion object {
        const val WAIT_SECONDS = 20L
        val ROWS_BY_ID = setOf("auth_identities", "auth_identity_bindings", "identity_links")
        const val ISSUER = "https://idp.example"
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
    }
}
