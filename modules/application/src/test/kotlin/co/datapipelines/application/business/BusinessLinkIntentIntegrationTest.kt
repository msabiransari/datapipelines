package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessEnrollmentReservation
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import co.datapipelines.authorization.WriteAdmissionOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1337 r3 D3 and D4: an administrator's raw target intent keeps its decision and its target through cancellation and
 * verified enrollment, and a repeated confirmation is checked live like the first one. #1337 r4 E8: a cancellation left
 * waiting resumes with that target, and one link ID has one owner in both creation orders. Every case goes through the real
 * `BusinessAdministration` command and the real directory writer, with the isolated test verifiers.
 */
internal class BusinessLinkIntentIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    @Test
    fun `(a) a live intent and a matching verified attempt reserve, convert, confirm and activate`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-a")

        val reserved = reserve(person, linkId, "sub-a", "a@example.test")

        intentState(linkId) shouldBe "CONVERTED:2"
        confirm(reserved)
        val receipt = biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
        receipt.resultRef shouldBe "identity_link:$linkId:ACTIVE"
        storedReceipt(receipt) shouldBe "APPLIED:identity_link:$linkId:ACTIVE"
        linkState(linkId) shouldBe "ACTIVE"
        bindingOf(linkId) shouldBe "ACTIVE:sub-a"
    }

    @Test
    fun `(b) a revoked intent keeps its row, reason and receipt, and a later attempt reserves nothing`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-b")

        val receipt = biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "target_withdrawn"), admin)

        // A reduction's receipt pins the state and revision of the row it wrote, here the intent's.
        receipt.resultRef shouldBe "identity_link:$linkId:REVOKED:2"
        storedReceipt(receipt) shouldBe "APPLIED:identity_link:$linkId:REVOKED:2"
        intentRow(linkId) shouldBe "REVOKED:2:target_withdrawn:revoked"
        biz.refused(BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "again"), admin) shouldBe
            conflict(BusinessAdminIdentityOps.ALREADY_APPLIED)
        biz.refused(BusinessAdminCommand.RevokeIdentityLink(UUID.randomUUID(), 1L, "unknown"), admin) shouldBe
            concealed("identity_link_not_found")

        refusal { reserve(person, linkId, "sub-b", "b@example.test") } shouldBe SharedLoginDirectoryReasons.LINK_INTENT_WITHDRAWN
        nothingReservedFor(person, linkId)
        intentRow(linkId) shouldBe "REVOKED:2:target_withdrawn:revoked"
    }

    @Test
    fun `a stale source revision cannot revoke an intent`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-stale", sourceRevision = 3L)

        biz.refused(BusinessAdminCommand.RevokeIdentityLink(linkId, 2L, "late"), admin) shouldBe
            conflict(BusinessAdminIdentityOps.STALE_SOURCE)
        intentState(linkId) shouldBe "PENDING:1"
    }

    @Test
    fun `(c) an attempt naming another principal or another subject takes nothing and leaves the intent waiting`() {
        val person = biz.human(admin)
        val stranger = biz.human(admin)
        val linkId = intent(person, "sub-c")

        refusal { reserve(stranger, linkId, "sub-c", "stranger@example.test") } shouldBe SharedLoginDirectoryReasons.LINK_INTENT_MISMATCH
        refusal { reserve(person, linkId, "sub-other", "c@example.test") } shouldBe SharedLoginDirectoryReasons.LINK_INTENT_MISMATCH

        nothingReservedFor(person, linkId)
        nothingReservedFor(stranger, linkId)
        intentState(linkId) shouldBe "PENDING:1"
        // The control: the matching attempt still reserves.
        reserve(person, linkId, "sub-c", "c@example.test").linkId shouldBe linkId
    }

    @Test
    fun `(d) a confirmation after the link was revoked is refused and nothing becomes active`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-d")
        val reserved = reserve(person, linkId, "sub-d", "d@example.test")

        biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "withdrawn_mid_enrollment"), admin)
        bed.domainReceiptVerifier.allowReceipt(reserved.attemptId, RECEIPT)

        confirmRefusal(reserved) shouldBe SharedLoginDirectoryReasons.BINDING_INACTIVE
        attemptState(reserved) shouldBe "PENDING:-"
        linkState(linkId) shouldBe "REVOKED"
        intentRow(linkId) shouldBe "REVOKED:3:withdrawn_mid_enrollment:revoked"
        biz.count("business_auth.identity_links", "status = 'ACTIVE'") shouldBe 0L
    }

    @Test
    fun `(e) an aborted attempt returns the intent and a fresh attempt takes it`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-e")
        val first = reserve(person, linkId, "sub-e", "e@example.test")

        bed.enrollment.abortPending(first.attemptId, first.generation)

        intentState(linkId) shouldBe "PENDING:3"
        nothingReservedFor(person, linkId)
        val second = reserve(person, linkId, "sub-e", "e@example.test")
        second.attemptId shouldNotBe first.attemptId
        intentState(linkId) shouldBe "CONVERTED:4"
        confirm(second)
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
        linkState(linkId) shouldBe "ACTIVE"
    }

    @Test
    fun `an attempt for a link with no intent works as before`() {
        val person = biz.human(admin)
        val linkId = UUID.randomUUID()
        confirm(reserve(person, linkId, "sub-free", "free@example.test"))
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
        linkState(linkId) shouldBe "ACTIVE"
    }

    @Test
    fun `(f) the exact confirmation asked twice answers the same row`() {
        val person = biz.human(admin)
        val reserved = reserve(person, UUID.randomUUID(), "sub-f", "f@example.test")
        bed.domainReceiptVerifier.allowReceipt(reserved.attemptId, RECEIPT)

        val first = bed.enrollment.confirmPending(reserved.attemptId, reserved.generation, RECEIPT)
        val stored = attemptRow(reserved)
        val again = bed.enrollment.confirmPending(reserved.attemptId, reserved.generation, RECEIPT)

        again shouldBe first
        attemptRow(reserved) shouldBe stored
        confirmRefusal(reserved, receipt = "another-receipt") shouldBe SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED
        attemptRow(reserved) shouldBe stored
    }

    @Test
    fun `(g) the same confirmation after the principal is disabled is refused and changes nothing`() {
        val person = biz.human(admin)
        val linkId = UUID.randomUUID()
        val reserved = reserve(person, linkId, "sub-g1", "g1@example.test")
        confirm(reserved)
        val stored = attemptRow(reserved)

        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "suspended"), admin)

        confirmRefusal(reserved) shouldBe "principal_ineligible"
        attemptRow(reserved) shouldBe stored
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin) shouldBe conflict("principal_ineligible_for_link")
        linkState(linkId) shouldBe "PENDING"
    }

    @Test
    fun `(g) the same confirmation after the provider revision moved is refused and changes nothing`() {
        val person = biz.human(admin)
        val linkId = UUID.randomUUID()
        val reserved = reserve(person, linkId, "sub-g2", "g2@example.test")
        confirm(reserved)
        val stored = attemptRow(reserved)

        bed.migrator.update("UPDATE public.auth_providers SET revision = revision + 1 WHERE id = ?", PROVIDER)
        try {
            confirmRefusal(reserved) shouldBe "provider_pin_mismatch"
            attemptRow(reserved) shouldBe stored
            biz.refused(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin) shouldBe conflict("provider_pin_mismatch")
            linkState(linkId) shouldBe "PENDING"
        } finally {
            bed.migrator.update("UPDATE public.auth_providers SET revision = revision - 1 WHERE id = ?", PROVIDER)
        }
    }

    // ---- r4 E8: a waiting cancellation, one owner per link ID, the source revision ------------------------------------

    @Test
    fun `r4 (a) a cancellation left waiting resumes with its own target, fence and receipt`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-waiting")
        openWrite(person)
        val command = BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "target_withdrawn")
        val sender = Sender(admin, revision = biz.revision(), retryId = "revoke-intent")

        val pending = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        val intentAfterFirst = intentRow(linkId)
        val fenceAfterFirst = closedFences()
        val transition = transitions()
        intentAfterFirst shouldBe "REVOKED:2:target_withdrawn:revoked"
        fenceAfterFirst.shouldNotBeEmpty()
        transition.size shouldBe 1
        receiptState(pending.receipt.receiptId) shouldBe "PENDING"

        val again = biz.send(command, sender).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

        again.receipt.receiptId shouldBe pending.receipt.receiptId
        intentRow(linkId) shouldBe intentAfterFirst
        closedFences() shouldBe fenceAfterFirst
        transitions() shouldBe transition
        receiptState(pending.receipt.receiptId) shouldBe "PENDING"

        sweep()
        val done = biz.applied(command, sender)

        done.receiptId shouldBe pending.receipt.receiptId
        done.replayed shouldBe true
        storedReceipt(done) shouldBe "APPLIED:identity_link:$linkId:REVOKED:2"
        intentRow(linkId) shouldBe intentAfterFirst
        transitions() shouldBe transition
        revokeDecisions() shouldBe listOf("PENDING")
        nothingReservedFor(person, linkId)
    }

    @Test
    fun `r4 (b) a waiting cancellation whose transition fails settles rejected and reopens nothing`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-superseded")
        openWrite(person)
        val command = BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "target_withdrawn")
        val first = Sender(admin, revision = biz.revision(), retryId = "revoke-intent")
        val pending = biz.send(command, first).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()
        // The person's fence is closed already: this later claim takes it over, so the first transition can not finish.
        val disable = BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "left")
        val second = Sender(admin, revision = biz.revision(), retryId = "disable-person")
        val person2 = biz.send(disable, second).shouldBeInstanceOf<BusinessAdminOutcome.Pending>()

        sweep()
        sweep()
        val answer = biz.refused(command, first)

        answer.reason shouldBe "transition_failed"
        biz.refused(command, first) shouldBe answer
        receiptState(pending.receipt.receiptId) shouldBe "REJECTED"
        receiptState(person2.receipt.receiptId) shouldBe "APPLIED"
        // The landed #1292 rule: the reduction was written with the fence it closed and a failed transition reopens nothing.
        intentRow(linkId) shouldBe "REVOKED:2:target_withdrawn:revoked"
        revokeDecisions() shouldBe listOf("PENDING")
        nothingReservedFor(person, linkId)
    }

    @Test
    fun `r4 (c) a link ID held by an enrollment takes no intent, whoever the intent names`() {
        val person = biz.human(admin)
        val stranger = biz.human(admin)
        val linkId = UUID.randomUUID()
        val reserved = reserve(person, linkId, "sub-held", "held@example.test")
        val enabled = lastReceipt()
        val held = holdings(linkId)

        val refusedIntents =
            listOf(
                BusinessAdminCommand.CreatePendingIdentityLink(linkId, stranger, ISSUER, "sub-stranger", 1L),
                BusinessAdminCommand.CreatePendingIdentityLink(linkId, person, ISSUER, "sub-held", 1L),
            )

        fun allRefused() =
            refusedIntents.forEach { command ->
                biz.refused(command, admin) shouldBe conflict(BusinessAdminIdentityOps.LINK_ID_HELD)
                intentRow(linkId).shouldBeNull()
            }

        allRefused()
        holdings(linkId) shouldBe held
        lastReceipt() shouldBe enabled

        // The bound link keeps the ID after the attempt is confirmed, activated and revoked.
        confirm(reserved)
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(linkId, 1L), admin)
        allRefused()
        biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkId, 1L, "left"), admin)
        val revoked = holdings(linkId)
        allRefused()
        holdings(linkId) shouldBe revoked
        bindingOf(linkId) shouldBe "REVOKED:sub-held"
    }

    @Test
    fun `r4 (c) an aborted attempt gives the link ID back`() {
        val person = biz.human(admin)
        val linkId = UUID.randomUUID()
        val reserved = reserve(person, linkId, "sub-back", "back@example.test")
        bed.enrollment.abortPending(reserved.attemptId, reserved.generation)

        biz.applied(BusinessAdminCommand.CreatePendingIdentityLink(linkId, person, ISSUER, "sub-back", 1L), admin)

        intentState(linkId) shouldBe "PENDING:1"
    }

    @Test
    fun `r4 (d) an attempt older than the intent is refused as stale and reserves nothing`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-old", sourceRevision = 5L)

        refusal { reserve(person, linkId, "sub-old", "old@example.test", sourceRevision = 3L) } shouldBe
            BusinessAdminIdentityOps.STALE_SOURCE

        intentState(linkId) shouldBe "PENDING:1"
        nothingReservedFor(person, linkId)
        reserve(person, linkId, "sub-old", "old@example.test", sourceRevision = 6L).linkId shouldBe linkId
        intentState(linkId) shouldBe "CONVERTED:2"
    }

    @Test
    fun `r4 (e) a converted link is still revoked only at the intent's revision or later`() {
        val person = biz.human(admin)
        val linkId = intent(person, "sub-order", sourceRevision = 5L)
        reserve(person, linkId, "sub-order", "order@example.test", sourceRevision = 5L)
        val held = holdings(linkId)
        val converted = intentRow(linkId)

        biz.refused(BusinessAdminCommand.RevokeIdentityLink(linkId, 4L, "late"), admin) shouldBe
            conflict(BusinessAdminIdentityOps.STALE_SOURCE)

        holdings(linkId) shouldBe held
        intentRow(linkId) shouldBe converted
        val receipt = biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkId, 6L, "left"), admin)
        storedReceipt(receipt)?.substringBefore(':') shouldBe "APPLIED"
        linkState(linkId) shouldBe "REVOKED"
        bindingOf(linkId) shouldBe "REVOKED:sub-order"
        intentRow(linkId) shouldBe "REVOKED:3:left:revoked"
    }

    // ---- support ----------------------------------------------------------------------------------------------------

    private fun intent(
        person: UUID,
        subject: String,
        sourceRevision: Long = 1L,
    ): UUID {
        val linkId = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.CreatePendingIdentityLink(linkId, person, ISSUER, subject, sourceRevision), admin)
        return linkId
    }

    private fun reserve(
        person: UUID,
        linkId: UUID,
        subject: String,
        email: String,
        sourceRevision: Long = 1L,
    ): BusinessEnrollmentReservation =
        bed.enrollment.reservePending(
            VerifiedBusinessEnrollmentAttempt(
                attemptId = UUID.randomUUID(),
                linkId = linkId,
                principalId = person,
                providerId = PROVIDER,
                providerRevision = 1L,
                issuer = ISSUER,
                subject = subject,
                verifiedEmail = email,
                sourceRevision = sourceRevision,
            ),
        )

    private fun confirm(reserved: BusinessEnrollmentReservation) {
        bed.domainReceiptVerifier.allowReceipt(reserved.attemptId, RECEIPT)
        bed.enrollment.confirmPending(reserved.attemptId, reserved.generation, RECEIPT)
    }

    private fun confirmRefusal(
        reserved: BusinessEnrollmentReservation,
        receipt: String = RECEIPT,
    ): String = refusal { bed.enrollment.confirmPending(reserved.attemptId, reserved.generation, receipt) }

    private fun refusal(call: () -> Unit): String = shouldThrow<BusinessSetupException>(call).code

    private fun nothingReservedFor(
        person: UUID,
        linkId: UUID,
    ) = withClue("reservations of $person") {
        biz.count("public.auth_identity_bindings", "side = 'business' AND local_account_id = '$person' AND state = 'PENDING'") shouldBe 0L
        biz.count("public.auth_identities", "side = 'business' AND local_account_id = '$person' AND state = 'PENDING'") shouldBe 0L
        biz.count("business_auth.identity_links", "id = '$linkId'") shouldBe 0L
        biz.count("business_auth.identity_link_attempts", "link_id = '$linkId' AND state <> 'ABORTED'") shouldBe 0L
    }

    private fun intentState(linkId: UUID): String? =
        text("SELECT status || ':' || revision FROM business_auth.identity_link_intents WHERE id = ?", linkId)

    private fun intentRow(linkId: UUID): String? =
        text(
            "SELECT concat_ws(':', status, revision, revoked_reason, CASE WHEN revoked_at IS NULL THEN 'open' ELSE 'revoked' END) " +
                "FROM business_auth.identity_link_intents WHERE id = ?",
            linkId,
        )

    private fun linkState(linkId: UUID): String? = text("SELECT status FROM business_auth.identity_links WHERE id = ?", linkId)

    private fun bindingOf(linkId: UUID): String? =
        text(
            "SELECT b.state || ':' || b.subject FROM business_auth.identity_links l " +
                "JOIN public.auth_identity_bindings b ON b.id = l.auth_binding_id WHERE l.id = ?",
            linkId,
        )

    private fun attemptState(reserved: BusinessEnrollmentReservation): String? =
        text(
            "SELECT state || ':' || COALESCE(domain_receipt_id, '-') FROM business_auth.identity_link_attempts WHERE attempt_id = ?",
            reserved.attemptId,
        )

    private fun attemptRow(reserved: BusinessEnrollmentReservation): String? =
        text("SELECT row_to_json(a)::text FROM business_auth.identity_link_attempts a WHERE attempt_id = ?", reserved.attemptId)

    /** An admitted write of [person] that nobody settled, so ending any authority of theirs has to wait. */
    private fun openWrite(person: UUID) {
        val clientId = biz.client(admin)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val assignmentId = biz.granted(admin, biz.grant(person, roleId), approved = false)
        biz.admitted(admin, clientId, person)
        val signIn = biz.stageVerifiedPendingLink(person, email = "writer-$person@example.test", subject = "writer-$person")
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(signIn, 1L), admin)
        val sid = biz.opened(admin, biz.session(clientId, person, assignmentId))
        bed
            .admit(SampleWrite(person, clientId, assignmentId, roleId, sid).command(bed, biz.now()))
            .shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    /** Lets the recovery worker settle the waiting write and finish every transition that can finish. */
    private fun sweep() {
        bed.migrator.update("UPDATE public.write_recovery_work SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
        bed.recovery.runtime.tick()
    }

    private fun rows(
        sql: String,
        vararg args: Any,
    ): List<String> =
        bed.migrator.queryForList(sql, String::class.java, *args).map {
            checkNotNull(it) { "the query selects only non-null values" }
        }

    private fun closedFences() = rows("SELECT row_to_json(f)::text FROM public.write_fences f WHERE closed ORDER BY fence_key")

    /** Which transitions exist and what each one closes; their state moves on when the worker finishes them. */
    private fun transitions() =
        rows("SELECT concat_ws(':', transition_id, action, target_ref, target_pins_json) FROM public.write_transitions ORDER BY 1")

    private fun revokeDecisions() =
        rows(
            "SELECT outcome FROM business_auth.audit_events WHERE action = ? AND outcome NOT IN ('REPEATED', 'DENIED')",
            BusinessAdminCommand.RevokeIdentityLink(UUID.randomUUID(), 1L, "kind").commandKind,
        )

    /** Every row that holds [linkId] on either side of the directory, whole. */
    private fun holdings(linkId: UUID): List<String> =
        rows("SELECT row_to_json(l)::text FROM business_auth.identity_links l WHERE id = ?", linkId) +
            rows("SELECT row_to_json(a)::text FROM business_auth.identity_link_attempts a WHERE link_id = ? ORDER BY attempt_id", linkId) +
            rows(
                "SELECT row_to_json(b)::text FROM public.auth_identity_bindings b " +
                    "JOIN business_auth.identity_links l ON l.auth_binding_id = b.id WHERE l.id = ?",
                linkId,
            ) +
            rows(
                "SELECT row_to_json(i)::text FROM public.auth_identities i " +
                    "JOIN business_auth.identity_links l ON l.principal_id = i.local_account_id WHERE l.id = ? AND i.side = 'business'",
                linkId,
            )

    /** The newest receipt that recorded an effect; a refused command may leave its own rejected one. */
    private fun lastReceipt(): String? =
        rows(
            "SELECT row_to_json(r)::text FROM business_auth.command_receipts r WHERE state <> 'REJECTED' " +
                "ORDER BY result_revision DESC, id LIMIT 1",
        ).singleOrNull()

    private fun receiptState(receiptId: UUID): String? = text("SELECT state FROM business_auth.command_receipts WHERE id = ?", receiptId)

    private fun storedReceipt(receipt: BusinessAdminReceipt): String? =
        text("SELECT state || ':' || result_ref FROM business_auth.command_receipts WHERE id = ?", receipt.receiptId)

    private fun text(
        sql: String,
        vararg args: Any,
    ): String? = bed.migrator.queryForList(sql, String::class.java, *args).singleOrNull()

    private companion object {
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val ISSUER = "https://idp.example"
        const val RECEIPT = "receipt-r3"
    }
}
