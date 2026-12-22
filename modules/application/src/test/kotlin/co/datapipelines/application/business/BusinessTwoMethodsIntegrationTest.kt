package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * #1337 r3 D5: one Business principal with two verified methods, through the real command and the real directory writer.
 * Revoking one method closes that method's link and binding at the directory and leaves the other method, the addresses
 * and both reservations as they were (School A6 hand-off). Session and fence closure on revocation stay the landed #1292
 * rule until #1254 narrows them to the link. #1337 r4 E10: which method survives is read through the
 * [SharedLoginDirectoryPort] readers a later sign-in will use; no main source decides a Business binding's eligibility yet.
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
        addressesBefore.keys shouldBe setOf("method-a@school.test", "method-b@personal.test")
        methods(person) shouldBe mapOf(bindingA to DirectoryReservationState.ACTIVE, bindingB to DirectoryReservationState.ACTIVE)

        biz.applied(BusinessAdminCommand.RevokeIdentityLink(linkA, 2L, "method_removed"), admin)

        // Method A: its link and its binding close under the same IDs, and its credential stays reserved.
        linkRow(linkA) shouldBe "REVOKED:$bindingA"
        methods(person) shouldBe mapOf(bindingA to DirectoryReservationState.REVOKED, bindingB to DirectoryReservationState.ACTIVE)
        method(bindingA, person) shouldBe "REVOKED:sub-method-a"
        // Method B: untouched, still the principal's active method.
        linkRow(linkB) shouldBe "ACTIVE:$bindingB"
        method(bindingB, person) shouldBe "ACTIVE:sub-method-b"
        addresses(person) shouldBe addressesBefore
        bothCredentialsStayReserved(round = "revoked")
        // The landed #1292 rule (prompts/1292-business-metadata-r2.md:119): a session carries no link reference, so
        // RevokeIdentityLink ends every active session of the principal. #1254 owns narrowing it to the link.
        biz.sessionState(sessionBefore) shouldBe "REVOKED"
        val sessionWithB = biz.opened(admin, biz.session(client, person, null))
        biz.sessionState(sessionWithB) shouldBe "ACTIVE"

        // Disabling the account closes every method; enabling it revives no session.
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.DISABLED, "suspended"), admin)
        methods(person) shouldBe mapOf(bindingA to DirectoryReservationState.REVOKED, bindingB to DirectoryReservationState.DISABLED)
        addresses(person).values.none { it.first == DirectoryReservationState.ACTIVE } shouldBe true
        bothCredentialsStayReserved(round = "disabled")
        biz.sessionState(sessionWithB) shouldBe "REVOKED"
        biz.applied(BusinessAdminCommand.SetPrincipalStatus(person, BusinessPrincipalStatus.ACTIVE, "back"), admin)
        methods(person) shouldBe mapOf(bindingA to DirectoryReservationState.REVOKED, bindingB to DirectoryReservationState.ACTIVE)
        method(bindingA, person) shouldBe "REVOKED:sub-method-a"
        method(bindingB, person) shouldBe "ACTIVE:sub-method-b"
        addresses(person).mapValues { it.value.first } shouldBe addressesBefore.mapValues { it.value.first }
        listOf(sessionBefore, sessionWithB).forEach { biz.sessionState(it) shouldBe "REVOKED" }
        biz.count("business_auth.sessions", "subject_principal_id = '$person' AND state = 'ACTIVE'") shouldBe 0L
        biz.sessionState(biz.opened(admin, biz.session(client, person, null))) shouldBe "ACTIVE"
        bothCredentialsStayReserved(round = "enabled")
    }

    private fun bothCredentialsStayReserved(round: String) =
        listOf("sub-method-a", "sub-method-b").forEach { subject ->
            withClue("$subject after the person was $round") {
                anotherOwnerClaims(subject, "stranger-$round-$subject@example.test") shouldBe
                    SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
            }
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
                DirectoryReservationCommand<Unit>(
                    intentKind = ReservationIntentKind.SYSTEM_FEDERATED_CLAIM,
                    actorSide = "system",
                    actorId = "test",
                    side = LoginSide.SYSTEM,
                    localAccountId = UUID.randomUUID(),
                    rawEmail = "system-$email",
                    credential =
                        VerifiedCredentialInput(
                            PROVIDER,
                            1L,
                            NamespaceKind.OIDC_ISSUER,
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

    /** Every login method the port returns for [person], by its binding. */
    private fun methods(person: UUID): Map<UUID, DirectoryReservationState> =
        bed.sharedDirectory.findBusinessBindingsByPrincipal(person).associate { it.id to it.state }

    /** One method as the port returns it to the Business side; it must still be [owner]'s and unknown to the System side. */
    private fun method(
        bindingId: UUID,
        owner: UUID,
    ): String {
        bed.sharedDirectory.findBindingForSide(bindingId, LoginSide.SYSTEM).shouldBeNull()
        val binding = requireNotNull(bed.sharedDirectory.findBindingForSide(bindingId, LoginSide.BUSINESS))
        binding.localAccountId shouldBe owner
        return "${binding.state.wire}:${binding.subject}"
    }

    private fun addresses(person: UUID): Map<String, Pair<DirectoryReservationState, Long>> =
        bed.sharedDirectory.findBusinessIdentitiesByPrincipal(person).associate { it.normalizedEmail to (it.state to it.revision) }

    private fun text(
        sql: String,
        vararg args: Any,
    ): String? = bed.migrator.queryForList(sql, String::class.java, *args).singleOrNull()

    private companion object {
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
        const val ISSUER = "https://idp.example"
    }
}
