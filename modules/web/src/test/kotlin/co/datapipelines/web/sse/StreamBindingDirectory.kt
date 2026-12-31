package co.datapipelines.web.sse

import co.datapipelines.auth.AuthIdentityBindingRow
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.LoginSide
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.SharedLoginDirectoryPort
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * #1338 r6 S1 (C2S-2): the directory an open stream's authority reads a provider session's binding from, with the
 * binding's state chosen per case and every read counted. Shared by the three stream authority tests.
 */
internal class StreamBindingDirectory(
    private val accountId: UUID,
) {
    val pin = LoginBindingPin(UUID.randomUUID(), PINNED_REVISION)
    val reads = AtomicInteger(0)
    val port: SharedLoginDirectoryPort = mockk()

    /** The binding the directory answers: [state] at [revision], held by [owner]; null when [failure] is set. */
    fun answer(
        state: DirectoryReservationState = DirectoryReservationState.ACTIVE,
        revision: Long = PINNED_REVISION,
        owner: UUID = accountId,
        failure: Boolean = false,
    ) {
        reads.set(0)
        every { port.findBindingForSide(any(), any()) } answers {
            reads.incrementAndGet()
            if (failure) throw DataAccessResourceFailureException("primary down")
            row(firstArg(), secondArg(), state, revision, owner)
        }
    }

    private fun row(
        id: UUID,
        side: LoginSide,
        state: DirectoryReservationState,
        revision: Long,
        owner: UUID,
    ) = AuthIdentityBindingRow(
        id = id,
        identityId = UUID.randomUUID(),
        side = side,
        localAccountId = owner,
        providerId = UUID.randomUUID(),
        providerRevision = 1L,
        namespaceKind = NamespaceKind.OIDC_ISSUER,
        namespaceValue = "https://idp.example",
        subject = "subject",
        state = state,
        everActive = true,
        generation = 1L,
        revision = revision,
        intentId = null,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        revokedAt = null,
    )

    /**
     * Every row of the answer table for one authority: [base] is a subscriber the authority otherwise allows, and
     * [verdict] judges one subscriber. A provider session is allowed only with its live binding; a password session, and a
     * principal with no login method, are allowed with zero directory reads.
     */
    fun assertEveryRow(
        base: AuthenticatedPrincipal,
        verdict: (AuthenticatedPrincipal) -> StreamVerdict,
    ) {
        val provider = base.copy(loginMethod = LoginMethod.OIDC, bindingPin = pin)
        answer()
        check(provider, verdict, StreamVerdict.ALLOWED, expectedReads = 1, label = "live binding")
        answer(state = DirectoryReservationState.REVOKED, revision = PINNED_REVISION + 1)
        check(provider, verdict, StreamVerdict.REVOKED, expectedReads = 1, label = "binding revoked by a reset")
        answer(revision = PINNED_REVISION + 1)
        check(provider, verdict, StreamVerdict.REVOKED, expectedReads = 1, label = "binding revision moved")
        answer(owner = UUID.randomUUID())
        check(provider, verdict, StreamVerdict.REVOKED, expectedReads = 1, label = "binding held by another account")
        answer(failure = true)
        check(provider, verdict, StreamVerdict.REVOKED, expectedReads = 1, label = "binding read fails")
        answer()
        check(provider.copy(bindingPin = null), verdict, StreamVerdict.REVOKED, expectedReads = 0, label = "provider session, no pin")
        answer(state = DirectoryReservationState.REVOKED)
        check(base.copy(loginMethod = LoginMethod.PWD), verdict, StreamVerdict.ALLOWED, expectedReads = 0, label = "password session")
        check(base.copy(loginMethod = null), verdict, StreamVerdict.ALLOWED, expectedReads = 0, label = "no login method")
    }

    private fun check(
        subscriber: AuthenticatedPrincipal,
        verdict: (AuthenticatedPrincipal) -> StreamVerdict,
        expected: StreamVerdict,
        expectedReads: Int,
        label: String,
    ) {
        reads.set(0)
        withClue(label) {
            verdict(subscriber) shouldBe expected
            reads.get() shouldBe expectedReads
        }
    }

    private companion object {
        const val PINNED_REVISION = 3L
    }
}
