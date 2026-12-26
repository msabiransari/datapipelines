package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessException
import org.springframework.dao.DataAccessResourceFailureException
import java.time.Instant
import java.util.UUID

/**
 * #1338 r6 S1: [LiveBindingPin], the one credential-pin rule every judgement of a System session asks, row by row of its
 * answer table. The filter, the registry's caller check, the three stream authorities and the bounce filter all call it.
 */
class LiveBindingPinTest {
    private val accountId = UUID.randomUUID()
    private val pin = LoginBindingPin(UUID.randomUUID(), REVISION)
    private val directory = mockk<SharedLoginDirectoryPort>()

    @Test
    fun `a session that is not a provider session is not checked and the directory is not read`() {
        listOf(LoginMethod.PWD, null).forEach { method ->
            withClue(method) {
                LiveBindingPin.judge(accountId, method, pin, directory) shouldBe BindingPinVerdict.NOT_CHECKED
                LiveBindingPin.judge(accountId, method, null, directory) shouldBe BindingPinVerdict.NOT_CHECKED
            }
        }
        verify(exactly = 0) { directory.findBindingForSide(any(), any()) }
    }

    @Test
    fun `a provider session without a pin is refused without a read`() {
        LiveBindingPin.judge(accountId, LoginMethod.OIDC, null, directory) shouldBe BindingPinVerdict.PIN_MISSING
        verify(exactly = 0) { directory.findBindingForSide(any(), any()) }
    }

    @Test
    fun `a provider session is live only with its ACTIVE binding at the pinned revision for the same account`() {
        answer(binding())
        LiveBindingPin.judge(accountId, LoginMethod.OIDC, pin, directory) shouldBe BindingPinVerdict.LIVE
        verify(exactly = 1) { directory.findBindingForSide(pin.id, LoginSide.SYSTEM) }

        listOf(
            "missing" to null,
            "revoked by a reset" to binding(state = DirectoryReservationState.REVOKED, revision = REVISION + 1),
            "quarantined" to binding(state = DirectoryReservationState.QUARANTINED),
            "another revision" to binding(revision = REVISION + 1),
            "another account" to binding(owner = UUID.randomUUID()),
            "another binding" to binding(id = UUID.randomUUID()),
        ).forEach { (label, row) ->
            withClue(label) {
                answer(row)
                LiveBindingPin.judge(accountId, LoginMethod.OIDC, pin, directory) shouldBe BindingPinVerdict.BINDING_INACTIVE
            }
        }
    }

    @Test
    fun `without a directory nothing is checked, and a failing read reaches the caller`() {
        LiveBindingPin.judge(accountId, LoginMethod.OIDC, pin, null) shouldBe BindingPinVerdict.NOT_CHECKED
        LiveBindingPin.judge(accountId, LoginMethod.OIDC, null, null) shouldBe BindingPinVerdict.NOT_CHECKED

        every { directory.findBindingForSide(any(), any()) } throws DataAccessResourceFailureException("primary down")
        val failed = runCatching { LiveBindingPin.judge(accountId, LoginMethod.OIDC, pin, directory) }.exceptionOrNull()
        (failed is DataAccessException) shouldBe true
    }

    @Test
    fun `the principal form judges the principal's login method and pin`() {
        answer(binding())
        val principal =
            AuthenticatedPrincipal(
                userId = accountId,
                email = "a@example.test",
                displayName = "A",
                authMethod = AuthMethod.OIDC,
                loginMethod = LoginMethod.OIDC,
                bindingPin = pin,
            )
        LiveBindingPin.judge(principal, directory) shouldBe BindingPinVerdict.LIVE
        LiveBindingPin.judge(principal.copy(bindingPin = null), directory) shouldBe BindingPinVerdict.PIN_MISSING
        LiveBindingPin.judge(principal.copy(loginMethod = LoginMethod.PWD), directory) shouldBe BindingPinVerdict.NOT_CHECKED
        BindingPinVerdict.entries.filter { it.admits } shouldBe listOf(BindingPinVerdict.NOT_CHECKED, BindingPinVerdict.LIVE)
    }

    @Test
    fun `the claims form reads a complete pin only`() {
        val id = UUID.randomUUID()
        LiveBindingPin.fromClaims(claims(id.toString(), REVISION)) shouldBe LoginBindingPin(id, REVISION)
        LiveBindingPin.fromClaims(claims(id.toString(), null)) shouldBe null
        LiveBindingPin.fromClaims(claims(null, REVISION)) shouldBe null
        LiveBindingPin.fromClaims(claims("not-a-uuid", REVISION)) shouldBe null
    }

    private fun claims(
        id: String?,
        revision: Long?,
    ) = SessionClaims(mapOf(JwtService.BINDING_ID_CLAIM to id, JwtService.BINDING_REV_CLAIM to revision))

    private fun answer(row: AuthIdentityBindingRow?) {
        every { directory.findBindingForSide(any(), any()) } returns row
    }

    private fun binding(
        id: UUID = pin.id,
        state: DirectoryReservationState = DirectoryReservationState.ACTIVE,
        revision: Long = REVISION,
        owner: UUID = accountId,
    ) = AuthIdentityBindingRow(
        id = id,
        identityId = UUID.randomUUID(),
        side = LoginSide.SYSTEM,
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

    private companion object {
        const val REVISION = 3L
    }
}
