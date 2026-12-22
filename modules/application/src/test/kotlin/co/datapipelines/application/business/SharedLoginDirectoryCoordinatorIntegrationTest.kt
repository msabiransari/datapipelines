package co.datapipelines.application.business

import co.datapipelines.auth.DirectoryReservationCommand
import co.datapipelines.auth.DirectoryReservationOutcome
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.ReservationIntentKind
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.SharedLoginDirectoryReasons
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.dao.DuplicateKeyException
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** The one writer of the shared login directory, command by command, over real PostgreSQL and the runtime login (#1337). */
internal class SharedLoginDirectoryCoordinatorIntegrationTest : BusinessPortSuite() {
    private val directory get() = bed.sharedDirectory

    @Test
    fun `a federated claim owns both keys and the same sign-in finds them again`() {
        val account = UUID.randomUUID()
        val claimed = claim(account, " Ada@Example.Test ", "sub-ada").owned()
        claimed.createdIdentity shouldBe true
        claimed.createdBinding shouldBe true
        claimed.value shouldBe "ada@example.test"

        directory.findSystemIdentityByAccount(account)?.id shouldBe claimed.receipt.identityId
        directory.findSystemIdentityByEmail("ADA@example.test")?.id shouldBe claimed.receipt.identityId
        directory.findSystemIdentityByEmail("not an address").shouldBeNull()
        directory.findSystemBindingByCredential(NamespaceKind.OIDC_ISSUER, ISSUER, "sub-ada")?.id shouldBe claimed.receipt.bindingId
        directory.findActiveSystemBinding(account)?.id shouldBe claimed.receipt.bindingId
        directory.findBindingForSide(requireNotNull(claimed.receipt.bindingId), LoginSide.BUSINESS).shouldBeNull()

        val returning = returning("sub-ada").owned()
        returning.createdIdentity shouldBe false
        returning.receipt.localAccountId shouldBe account
        returning.receipt.bindingRevision shouldBe claimed.receipt.bindingRevision
        returning("sub-unknown") refusedWith SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
    }

    @Test
    fun `an account holds one credential and a credential has one account`() {
        val ada = UUID.randomUUID()
        claim(ada, "ada@example.test", "sub-ada").owned()

        claim(ada, "ada@example.test", "sub-second") refusedWith SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        claim(UUID.randomUUID(), "bob@example.test", "sub-ada") refusedWith SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        claim(UUID.randomUUID(), "ada@example.test", "sub-bob") refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE

        // Neither loser left the key it did win behind.
        directory.findSystemIdentityByEmail("bob@example.test").shouldBeNull()
        claim(ada, "ada@example.test", "sub-ada").owned().createdBinding shouldBe false
    }

    @Test
    fun `a local account is joined only by the exact same intent`() {
        val account = UUID.randomUUID()
        val intent = UUID.randomUUID()
        val create = command(ReservationIntentKind.SYSTEM_LOCAL_CREATE, account).copy(rawEmail = "local@example.test", intentId = intent)
        directory.execute(create).owned().createdIdentity shouldBe true
        directory.execute(create).owned().createdIdentity shouldBe false
        directory.execute(create.copy(intentId = UUID.randomUUID())) refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE

        val bootstrapClaim =
            claimCommand(
                UUID.randomUUID(),
                "local@example.test",
                "sub-local",
            ).copy(allowExistingSystemBootstrapClaim = true)
        directory
            .execute(bootstrapClaim)
            .owned()
            .receipt.localAccountId shouldBe account
    }

    @Test
    fun `a disabled account signs in nowhere until it is enabled and a reset ends its credential for good`() {
        val account = UUID.randomUUID()
        claim(account, "ada@example.test", "sub-ada").owned()

        switch(account, active = false).owned().receipt.bindingState shouldBe DirectoryReservationState.DISABLED
        returning("sub-ada") refusedWith SharedLoginDirectoryReasons.BINDING_INACTIVE
        claim(account, "ada@example.test", "sub-ada") refusedWith SharedLoginDirectoryReasons.IDENTITY_INACTIVE
        switch(account, active = true).owned().receipt.bindingState shouldBe DirectoryReservationState.ACTIVE
        returning("sub-ada").owned()

        reset(account).owned().receipt.bindingState shouldBe DirectoryReservationState.REVOKED
        reset(account)
            .owned()
            .receipt.bindingId
            .shouldBeNull()
        returning("sub-ada") refusedWith SharedLoginDirectoryReasons.BINDING_REVOKED
        claim(account, "ada@example.test", "sub-ada") refusedWith SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
        claim(account, "ada@example.test", "sub-fresh").owned().createdIdentity shouldBe false
        reset(UUID.randomUUID()) refusedWith SharedLoginDirectoryReasons.IDENTITY_OWNER_MISMATCH
        directory.execute(command(ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE, account)) refusedWith
            SharedLoginDirectoryReasons.INTENT_MISMATCH
    }

    @Test
    fun `a returning sign-in is refused on a quarantined binding and on an account whose address is closed`() {
        val account = UUID.randomUUID()
        val claimed = claim(account, "ada@example.test", "sub-ada").owned()
        plant("UPDATE public.auth_identity_bindings SET state = 'QUARANTINED' WHERE id = ?", claimed.receipt.bindingId)
        returning("sub-ada") refusedWith SharedLoginDirectoryReasons.BINDING_QUARANTINED
        plant("UPDATE public.auth_identity_bindings SET state = 'ACTIVE' WHERE id = ?", claimed.receipt.bindingId)
        plant("UPDATE public.auth_identities SET state = 'DISABLED' WHERE id = ?", claimed.receipt.identityId)
        returning("sub-ada") refusedWith SharedLoginDirectoryReasons.IDENTITY_INACTIVE
    }

    @Test
    fun `a returning sign-in follows its provider to the current revision`() {
        val account = UUID.randomUUID()
        val claimed = claim(account, "ada@example.test", "sub-ada").owned()
        plant("UPDATE public.auth_providers SET revision = 2 WHERE id = ?", PROVIDER)
        returning("sub-ada") refusedWith SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
        plant(
            """
            INSERT INTO public.auth_provider_namespaces
                (provider_id, provider_revision, namespace_kind, namespace_value, subject_rule_id, evidence_revision, state)
            VALUES (?, 2, 'oidc_issuer', '$ISSUER', 'oidc:sub:v1', 'oidc:oidc:sub:v1:rev:2', 'VERIFIED')
            """,
            PROVIDER,
        )
        val moved = returning("sub-ada", providerRevision = 2L).owned()
        moved.receipt.bindingRevision shouldBe requireNotNull(claimed.receipt.bindingRevision) + 1
        directory.findActiveSystemBinding(account)?.providerRevision shouldBe 2L
    }

    @Test
    fun `input that proves nothing is refused before any key is taken`() {
        val account = UUID.randomUUID()
        val valid = claimCommand(account, "ada@example.test", "sub-ada")
        directory.execute(valid.copy(rawEmail = "system@system.invalid")) refusedWith SharedLoginDirectoryReasons.INVALID_OR_RESERVED_EMAIL
        directory.execute(valid.copy(credential = null)) refusedWith SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT
        claim(account, "ada@example.test", " ") refusedWith SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT
        claim(account, "ada@example.test", "s".repeat(513)) refusedWith SharedLoginDirectoryReasons.INVALID_CREDENTIAL_INPUT
        directory.execute(valid.copy(side = LoginSide.BUSINESS)) refusedWith SharedLoginDirectoryReasons.INTENT_MISMATCH
        val otherSpace = requireNotNull(valid.credential).copy(namespaceValue = "https://other.example")
        directory.execute(valid.copy(credential = otherSpace)) refusedWith SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
        directory.findSystemIdentityByAccount(account).shouldBeNull()
    }

    @Test
    fun `a hold stops new claims and never a returning sign-in, a disable or a reset`() {
        val account = UUID.randomUUID()
        claim(account, "ada@example.test", "sub-ada").owned()
        plant("UPDATE public.auth_directory_readiness SET phase = 'HELD', hold_reason = 'inventory_conflicts_outstanding'")
        requireNotNull(directory.readReadiness()).isReady shouldBe false

        claim(UUID.randomUUID(), "bob@example.test", "sub-bob") refusedWith SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
        returning("sub-ada").owned()
        switch(account, active = false).owned()
        switch(account, active = true) refusedWith SharedLoginDirectoryReasons.DIRECTORY_READINESS_HELD
        reset(account).owned()
    }

    @Test
    fun `a failing database leaves nothing behind and is answered as unavailable, a duplicate key as an unavailable login`() {
        val account = UUID.randomUUID()
        val lost = claimCommand(account, "ada@example.test", "sub-ada", write = { throw DataAccessResourceFailureException("gone") })
        directory.execute(lost) refusedWith SharedLoginDirectoryReasons.DIRECTORY_UNAVAILABLE
        val duplicate =
            claimCommand(account, "ada@example.test", "sub-ada", write = {
                throw DuplicateKeyException("key")
            })
        directory.execute(duplicate) refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE
        directory.findSystemIdentityByAccount(account).shouldBeNull()
        directory.findSystemBindingByCredential(NamespaceKind.OIDC_ISSUER, ISSUER, "sub-ada").shouldBeNull()
    }

    @Test
    fun `a refusal is audited once whether the surrounding transaction commits or rolls back`() {
        claim(UUID.randomUUID(), "ada@example.test", "sub-ada").owned()
        val outer = TransactionTemplate(bed.transactionManager)
        val committed = claimCommand(UUID.randomUUID(), "ada@example.test", "sub-b")
        outer.executeWithoutResult { directory.execute(committed) refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE }
        val rolledBack = claimCommand(UUID.randomUUID(), "ada@example.test", "sub-c")
        outer.executeWithoutResult {
            directory.execute(rolledBack) refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE
            it.setRollbackOnly()
        }
        listOf(committed, rolledBack).forEach { auditOf(it.correlationId) shouldContainExactly listOf("CONFLICT") }
    }

    @Test
    fun `the exact configured setup keeps its address and enrollment cannot put another one in its place`() {
        val target = administrator()
        val setup = command(ReservationIntentKind.BUSINESS_CONFIGURED_SETUP, target).copy(rawEmail = "owner@example.test")
        directory.execute(setup).shouldBeInstanceOf<DirectoryReservationOutcome.Pending<String?>>().value shouldBe "owner@example.test"
        directory.execute(setup).shouldBeInstanceOf<DirectoryReservationOutcome.Pending<String?>>()
        directory.execute(setup.copy(intentId = UUID.randomUUID())) refusedWith SharedLoginDirectoryReasons.LOGIN_EMAIL_UNAVAILABLE

        val other = reserve(target, "other@example.test", "sub-owner")
        directory.execute(other) refusedWith SharedLoginDirectoryReasons.PENDING_EMAIL_MISMATCH
        val exact = reserve(target, "owner@example.test", "sub-owner")
        directory.execute(exact.copy(expectedGeneration = 0L)) refusedWith SharedLoginDirectoryReasons.GENERATION_MISMATCH
        directory.execute(exact).shouldBeInstanceOf<DirectoryReservationOutcome.Pending<String?>>()
        directory.findBusinessIdentitiesByPrincipal(target).map { it.normalizedEmail } shouldContainExactly listOf("owner@example.test")
        directory.findBusinessBindingsByPrincipal(target).map { it.subject } shouldContainExactly listOf("sub-owner")
    }

    @Test
    fun `an aborted attempt frees both keys once and can never complete`() {
        val target = administrator()
        val attempt = enrollment(target, "owner@example.test", "sub-owner")
        val reserved = bed.enrollment.reservePending(attempt)
        bed.enrollment.reservePending(attempt).bindingId shouldBe reserved.bindingId
        refusedCode { bed.enrollment.abortPending(attempt.attemptId, reserved.generation + 1) } shouldBe
            SharedLoginDirectoryReasons.GENERATION_MISMATCH

        val released = bed.enrollment.abortPending(attempt.attemptId, reserved.generation)
        (released > reserved.generation) shouldBe true
        directory.findBusinessIdentitiesByPrincipal(target).shouldBeEmpty()
        directory.findBusinessBindingsByPrincipal(target).shouldBeEmpty()
        refusedCode { bed.enrollment.abortPending(attempt.attemptId, reserved.generation) } shouldBe
            SharedLoginDirectoryReasons.RELEASE_FORBIDDEN_EVER_ACTIVE
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt") } shouldBe "attempt_not_pending"
        refusedCode { bed.enrollment.reservePending(attempt) } shouldBe SharedLoginDirectoryReasons.INTENT_MISMATCH
        claim(UUID.randomUUID(), "owner@example.test", "sub-owner").owned().createdBinding shouldBe true
    }

    @Test
    fun `an enrollment is refused on every pin that no longer holds`() {
        val target = administrator()
        val attempt = enrollment(target, "owner@example.test", "sub-owner")
        refusedCode { bed.enrollment.reservePending(attempt.copy(issuer = "https://other.example")) } shouldBe
            SharedLoginDirectoryReasons.PROVIDER_NAMESPACE_UNVERIFIED
        refusedCode { bed.enrollment.reservePending(attempt.copy(principalId = UUID.randomUUID())) } shouldBe "principal_ineligible"
        bed.attemptVerifier.refuseAttempt(attempt.attemptId, "proof_expired")
        refusedCode { bed.enrollment.reservePending(attempt) } shouldBe "proof_expired"
        bed.attemptVerifier.reset()

        val reserved = bed.enrollment.reservePending(attempt)
        val unknown = UUID.randomUUID()
        refusedCode { bed.enrollment.confirmPending(unknown, 1L, "receipt") } shouldBe "attempt_not_found"
        refusedCode { bed.enrollment.abortPending(unknown, 1L) } shouldBe "attempt_not_found"
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, " ") } shouldBe
            SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation + 1, "receipt") } shouldBe
            SharedLoginDirectoryReasons.GENERATION_MISMATCH
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt") } shouldBe
            SharedLoginDirectoryReasons.DOMAIN_RECEIPT_UNCONFIRMED
        plant("UPDATE public.auth_identity_bindings SET state = 'QUARANTINED' WHERE id = ?", reserved.bindingId)
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt") } shouldBe
            SharedLoginDirectoryReasons.BINDING_INACTIVE
        plant("UPDATE public.auth_providers SET state = 'DISABLED' WHERE id = ?", PROVIDER)
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt") } shouldBe "provider_pin_mismatch"
        plant("UPDATE business_auth.installation SET service_state = 'DISABLED'")
        refusedCode { bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt") } shouldBe "service_disabled"
        plant("UPDATE business_auth.installation SET service_state = 'ENABLED'")
    }

    // ---- r4 E9: the enrollment calls inside a caller's open transaction ----------------------------------------------

    @Test
    fun `a caller's transaction commits its own write together with the reservation and its confirmation`() {
        val enrolling = Enrolling()

        TransactionTemplate(bed.transactionManager).executeWithoutResult { enrolling.reserveAndConfirm() }

        enrolling.callerWrites() shouldBe 1L
        enrolling.rows() shouldBe "intent CONVERTED:2, link PENDING, attempt CONFIRMED, binding PENDING, email PENDING"
    }

    @Test
    fun `a caller's rollback takes the reservation, its confirmation and the caller's write with it`() {
        val enrolling = Enrolling()

        TransactionTemplate(bed.transactionManager).executeWithoutResult {
            enrolling.reserveAndConfirm()
            it.setRollbackOnly()
        }

        enrolling.callerWrites() shouldBe 0L
        enrolling.rows() shouldBe "intent PENDING:1, link -, attempt -, binding -, email -"
        // Both keys are free again for the same attempt.
        bed.enrollment.reservePending(enrolling.attempt).linkId shouldBe enrolling.attempt.linkId
    }

    @Test
    fun `a call refused inside a caller's transaction leaves nothing and the caller still commits`() {
        val enrolling = Enrolling()
        claim(UUID.randomUUID(), "taken@example.test", "sub-taken").owned()
        val reservations = reservations()

        TransactionTemplate(bed.transactionManager).executeWithoutResult {
            enrolling.callerWrite()
            // Refused by the directory, on the credential, once the email row was written.
            refusedCode { bed.enrollment.reservePending(enrolling.attempt.copy(subject = "sub-taken")) } shouldBe
                SharedLoginDirectoryReasons.CREDENTIAL_UNAVAILABLE
            // Refused by the Business half, once both directory rows were written.
            refusedCode { bed.enrollment.reservePending(enrolling.attempt.copy(subject = "sub-unnamed")) } shouldBe
                SharedLoginDirectoryReasons.LINK_INTENT_MISMATCH
        }

        enrolling.callerWrites() shouldBe 1L
        enrolling.rows() shouldBe "intent PENDING:1, link -, attempt -, binding -, email -"
        reservations() shouldBe reservations
    }

    private fun reservations() = biz.count("public.auth_identities") to biz.count("public.auth_identity_bindings")

    /** One person with a waiting target intent, the attempt that matches it, and an unrelated write of the caller. */
    private inner class Enrolling {
        private val admin = administrator()
        private val person = biz.human(admin)
        private val unrelated = UUID.randomUUID()
        val attempt = enrollment(person, "joined@example.test", "sub-joined")

        init {
            biz.applied(BusinessAdminCommand.CreatePendingIdentityLink(attempt.linkId, person, ISSUER, attempt.subject, 1L), admin)
            bed.domainReceiptVerifier.allowReceipt(attempt.attemptId, "receipt-joined")
        }

        fun callerWrite() = bed.repositories.identity.insertPrincipal(unrelated, "human")

        fun callerWrites() = biz.count("business_auth.principals", "id = '$unrelated'")

        fun reserveAndConfirm() {
            callerWrite()
            val reserved = bed.enrollment.reservePending(attempt)
            bed.enrollment.confirmPending(attempt.attemptId, reserved.generation, "receipt-joined")
        }

        /** What a second connection sees of the attempt; `-` for a row that is not there. */
        fun rows(): String {
            val link = "id = '${attempt.linkId}'"
            val account = "side = 'business' AND local_account_id = '$person'"
            return listOf(
                "intent" to state("status || ':' || revision", "business_auth.identity_link_intents", link),
                "link" to state("status", "business_auth.identity_links", link),
                "attempt" to state("state", "business_auth.identity_link_attempts", "attempt_id = '${attempt.attemptId}'"),
                "binding" to state("state", "public.auth_identity_bindings", account),
                "email" to state("state", "public.auth_identities", account),
            ).joinToString { (row, state) -> "$row $state" }
        }

        private fun state(
            column: String,
            table: String,
            condition: String,
        ): String = bed.migrator.queryForList("SELECT $column FROM $table WHERE $condition", String::class.java).singleOrNull() ?: "-"
    }

    // ---- commands ---------------------------------------------------------------------------------------------------

    private fun command(
        kind: ReservationIntentKind,
        account: UUID,
        write: (String?) -> String? = { it },
    ): DirectoryReservationCommand<String?> {
        val side = if (kind.name.startsWith("SYSTEM_")) LoginSide.SYSTEM else LoginSide.BUSINESS
        return DirectoryReservationCommand(
            intentKind = kind,
            actorSide = side.wire,
            actorId = "test",
            side = side,
            localAccountId = account,
            sideLocalWrite = { write(it.canonicalEmail) },
        )
    }

    private fun claimCommand(
        account: UUID,
        email: String,
        subject: String,
        write: (String?) -> String? = { it },
    ) = command(ReservationIntentKind.SYSTEM_FEDERATED_CLAIM, account, write).copy(rawEmail = email, credential = credential(subject))

    private fun reserve(
        account: UUID,
        email: String,
        subject: String,
    ) = command(ReservationIntentKind.BUSINESS_ENROLLMENT_RESERVE, account).copy(rawEmail = email, credential = credential(subject))

    private fun credential(
        subject: String,
        providerRevision: Long = 1L,
    ) = VerifiedCredentialInput(PROVIDER, providerRevision, NamespaceKind.OIDC_ISSUER, ISSUER, subject)

    private fun claim(
        account: UUID,
        email: String,
        subject: String,
    ) = directory.execute(claimCommand(account, email, subject))

    private fun returning(
        subject: String,
        providerRevision: Long = 1L,
    ) = directory.execute(
        command(ReservationIntentKind.SYSTEM_FEDERATED_RETURNING, UUID.randomUUID())
            .copy(credential = credential(subject, providerRevision)),
    )

    private fun switch(
        account: UUID,
        active: Boolean,
    ) = directory.execute(command(ReservationIntentKind.SYSTEM_ACCOUNT_STATE_CHANGE, account).copy(desiredActive = active))

    private fun reset(account: UUID) = directory.execute(command(ReservationIntentKind.SYSTEM_IDENTITY_RESET, account))

    private fun enrollment(
        principal: UUID,
        email: String,
        subject: String,
    ) = VerifiedBusinessEnrollmentAttempt(
        attemptId = UUID.randomUUID(),
        linkId = UUID.randomUUID(),
        principalId = principal,
        providerId = PROVIDER,
        providerRevision = 1L,
        issuer = ISSUER,
        subject = subject,
        verifiedEmail = email,
    )

    // ---- answers ----------------------------------------------------------------------------------------------------

    private fun DirectoryReservationOutcome<String?>.owned() = shouldBeInstanceOf<DirectoryReservationOutcome.Owned<String?>>()

    private infix fun DirectoryReservationOutcome<String?>.refusedWith(reason: String) {
        when (this) {
            is DirectoryReservationOutcome.Conflict -> reasonCode shouldBe reason
            is DirectoryReservationOutcome.Denied -> reasonCode shouldBe reason
            is DirectoryReservationOutcome.Impaired -> reasonCode shouldBe reason
            is DirectoryReservationOutcome.Owned, is DirectoryReservationOutcome.Pending -> error("Expected $reason and got $this")
        }
    }

    private fun refusedCode(block: () -> Unit): String = shouldThrow<BusinessSetupException> { block() }.code

    private fun auditOf(correlationId: UUID): List<String?> =
        bed.migrator.queryForList(
            "SELECT outcome FROM public.auth_directory_audit WHERE correlation_id = ?",
            String::class.java,
            correlationId,
        )

    private fun plant(
        sql: String,
        vararg arguments: Any?,
    ) {
        bed.migrator.update(sql, *arguments) shouldBe 1
    }

    private companion object {
        const val ISSUER = "https://idp.example"
        val PROVIDER: UUID = UUID.fromString("00000000-0000-4000-8000-00000000a001")
    }
}
