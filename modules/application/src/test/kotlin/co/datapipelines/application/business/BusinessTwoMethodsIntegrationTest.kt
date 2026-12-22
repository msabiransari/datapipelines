package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1337 r3 D5: one Business principal with two verified methods, through the real command and the real directory writer.
 * Revoking one method closes that method's link and binding at the directory and leaves the other method, the addresses
 * and both reservations as they were (School A6 hand-off). Session and fence closure on revocation stay the landed #1292
 * rule until #1254 narrows them to the link.
 */
internal class BusinessTwoMethodsIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    @Test
    fun `revoking one of two methods closes that lineage only and the account-wide rules hold`() {
        val person = biz.human(admin)
        val linkA = biz.stageVerifiedPendingLink(person, email = "method-a@school.test", subject = "sub-method-a")
        val linkB = biz.stageVerifiedPendingLink(person, email = "method-b@personal.test", subject = "sub-method-b")
        listOf(linkA, linkB).forEach { biz.applied(BusinessAdminCommand.ActivateIdentityLink(it, 1L), admin) }
        val client = biz.client(admin)
        biz.admitted(admin, client, person)
        val sessionBefore = biz.opened(admin, biz.session(client, person, null))
        val bindingA = bindingOf(linkA)
        val bindingB = bindingOf(linkB)
        val addressesBefore = addresses(person)

        biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkA, 2L, "method_removed"), admin)

        // Method A: its link and its binding close under the same IDs, and its credential stays reserved.
        linkRow(linkA) shouldBe "REVOKED:$bindingA"
        bindingRow(bindingA) shouldBe "REVOKED:sub-method-a"
        anotherOwnerClaims("sub-method-a", "stranger-a@example.test") shouldBe SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        // Method B: untouched, still the principal's active method.
        linkRow(linkB) shouldBe "ACTIVE:$bindingB"
        bindingRow(bindingB) shouldBe "ACTIVE:sub-method-b"
        addresses(person) shouldBe addressesBefore
        biz.count("public.auth_identity_bindings", "local_account_id = '$person'") shouldBe 2L
        // The landed #1292 rule (prompts/1292-business-metadata-r2.md:119): a session carries no link reference, so
        // RevokeIdentityLink ends every active session of the principal. #1254 owns narrowing it to the link.
        biz.sessionState(sessionBefore) shouldBe "REVOKED"
        val sessionWithB = biz.opened(admin, biz.session(client, person, null))
        biz.sessionState(sessionWithB) shouldBe "ACTIVE"

        // Disabling the account closes every method; enabling it revives no session.
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "suspended"), admin)
        bindingRow(bindingB) shouldBe "DISABLED:sub-method-b"
        bindingRow(bindingA) shouldBe "REVOKED:sub-method-a"
        biz.sessionState(sessionWithB) shouldBe "REVOKED"
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.ACTIVE, "back"), admin)
        bindingRow(bindingB) shouldBe "ACTIVE:sub-method-b"
        bindingRow(bindingA) shouldBe "REVOKED:sub-method-a"
        listOf(sessionBefore, sessionWithB).forEach { biz.sessionState(it) shouldBe "REVOKED" }
        biz.sessionState(biz.opened(admin, biz.session(client, person, null))) shouldBe "ACTIVE"
        biz.count("public.auth_identity_bindings", "local_account_id = '$person'") shouldBe 2L
    }

    /** Another Business human tries to enroll the credential [subject] with a fresh address. */
    private fun anotherOwnerClaims(
        subject: String,
        email: String,
    ): String {
        val stranger = biz.human(admin)
        val attempt =
            VerifiedBusinessEnrollmentAttempt(
                attemptId = UUID.randomUUID(),
                linkId = UUID.randomUUID(),
                principalId = stranger,
                providerId = PROVIDER,
                providerRevision = 1L,
                issuer = ISSUER,
                subject = subject,
                verifiedEmail = email,
            )
        val refused = shouldThrow<BusinessSetupException> { bed.enrollment.reservePending(attempt) }
        biz.count("public.auth_identities", "local_account_id = '$stranger'") shouldBe 0L
        // The System side is refused the same credential.
        val claim =
            bed.sharedDirectory.execute(
                co.datapipelines.auth.DirectoryReservationCommand<Unit>(
                    intentKind = co.datapipelines.auth.ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                    actorSide = "system",
                    actorId = "test",
                    side = co.datapipelines.auth.LoginSide.SYSTEM,
                    localAccountId = UUID.randomUUID(),
                    rawEmail = "system-$email",
                    credential =
                        co.datapipelines.auth.VerifiedCredentialInput(
                            PROVIDER,
                            1L,
                            co.datapipelines.auth.NamespaceKind.OIDC_ISSUER,
                            ISSUER,
                            subject,
                        ),
                ) {},
            )
        (claim as DirectoryReservationOutcome.Conflict).reasonCode shouldBe refused.code
        return refused.code
    }

    private fun bindingOf(linkId: UUID): UUID =
        UUID.fromString(text("SELECT auth_binding_id::text FROM business_auth.identity_links WHERE id = ?", linkId))

    private fun linkRow(linkId: UUID): String? =
        text("SELECT status || ':' || auth_binding_id FROM business_auth.identity_links WHERE id = ?", linkId)

    private fun bindingRow(bindingId: UUID): String? =
        text("SELECT state || ':' || subject FROM public.auth_identity_bindings WHERE id = ?", bindingId)

    private fun addresses(person: UUID): List<String> =
        bed.migrator.queryForList(
            "SELECT normalized_email || ':' || state || ':' || revision FROM public.auth_identities WHERE local_account_id = ? ORDER BY 1",
            String::class.java,
            person,
        )

    private fun text(
        sql: String,
        vararg args: Any,
    ): String? = bed.migrator.queryForList(sql, String::class.java, *args).singleOrNull()

    private companion object {
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val ISSUER = "https://idp.example"
    }
}
