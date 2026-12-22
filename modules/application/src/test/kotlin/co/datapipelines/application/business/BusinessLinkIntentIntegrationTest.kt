package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessEnrollmentReservation
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminReceipt
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1337 r3 D3 and D4: an administrator's raw target intent keeps its decision and its target through cancellation and
 * verified enrollment, and a repeated confirmation is checked live like the first one. Every case goes through the real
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
