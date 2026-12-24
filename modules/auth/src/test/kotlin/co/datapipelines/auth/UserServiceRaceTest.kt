package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.DuplicateKeyException
import java.time.Instant
import java.util.UUID

/**
 * The find-then-insert races of the first-login and bootstrap paths (ARCH-AUDIT M5/M6):
 * both callers read the winner after losing an insert. The sign-in insert reports the email
 * conflict without aborting its transaction. Bootstrap provisioning handles the duplicate-key
 * exception on its standalone insert.
 */
class UserServiceRaceTest {
    private val users = mockk<UserRepository>()
    private val audit = mockk<AuditLogger>(relaxed = true)
    private val service =
        UserService(users, AuthCache(AuthProperties()), AuthProperties(bootstrapAdminEmail = ADMIN_EMAIL), audit)

    @Test
    fun `findOrCreateByEmail - the first-login race links the winner's row instead of 500ing`() {
        // The race is ONE login racing itself: the winner's row carries the SAME
        // (provider, provider_subject) the loser links with (#187 — otherwise the loser's
        // link would now be a mismatch refusal, not a race outcome).
        val winner = user(email = EMAIL, providerSubject = "sub-1")
        every { users.findByEmail(EMAIL) } returnsMany listOf(null, winner)
        every { users.insertFirstLogin(any(), any(), any(), any(), any(), any()) } returns null
        every { users.updateIdentity(any(), any(), any(), any(), any()) } just runs
        every { users.findById(winner.id) } returns winner

        val result = service.findOrCreateByEmail(EMAIL, "Ada", null, "google", "sub-1")

        result.user shouldBe winner
        // The loser of the race did not create the row — the winning insert records the pending notice.
        result.created shouldBe false
        verify(exactly = 1) { users.insertFirstLogin(EMAIL, "Ada", null, "google", "sub-1", false) }
        verify(exactly = 1) { users.updateIdentity(winner.id, "Ada", null, "google", "sub-1") }
    }

    @Test
    fun `provisionBootstrapActor - the first-boot race returns the winner's row instead of crashing startup`() {
        val winner = user(email = ADMIN_EMAIL, provider = UserService.BOOTSTRAP_PROVIDER)
        // #1337 r11 D3: attribution reads once on its fast path and once on the no-directory path before the insert, so the
        // winner first appears on the re-read after the lost insert.
        every { users.findByEmail(ADMIN_EMAIL) } returnsMany listOf(null, null, winner)
        every { users.insert(any(), any(), any(), any(), any(), any(), any(), any()) } throws DuplicateKeyException("users_email_key")

        val result = service.provisionBootstrapActor()

        result shouldBe winner
        verify(exactly = 1) { users.insert(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a credential seed with no directory wired is Created only when its own insert wins`() {
        val created = user(email = ADMIN_EMAIL, provider = UserService.BOOTSTRAP_PROVIDER)
        every { users.findByEmail(ADMIN_EMAIL) } returns null
        every { users.insert(any(), any(), any(), any(), any(), any(), any(), any()) } returns created

        val result = service.provisionBootstrapActor(UserService.BootstrapPurpose.CREDENTIAL_SEED)

        result shouldBe UserService.BootstrapProvision.Created(created)
    }

    @Test
    fun `a credential seed with no directory wired never adopts an account that already holds the address`() {
        every { users.findByEmail(ADMIN_EMAIL) } returns user(email = ADMIN_EMAIL)

        val refused =
            shouldThrow<DirectoryReservationConflictException> {
                service.provisionBootstrapActor(UserService.BootstrapPurpose.CREDENTIAL_SEED)
            }

        refused.reasonCode shouldBe "login_email_unavailable"
        verify(exactly = 0) { users.insert(any(), any(), any(), any(), any(), any(), any(), any()) }
    }

    @Test
    fun `a credential seed with no directory wired that loses the insert race gets the generic conflict, not the winner`() {
        val duplicate = DuplicateKeyException("users_email_key")
        every { users.findByEmail(ADMIN_EMAIL) } returnsMany listOf(null, user(email = ADMIN_EMAIL))
        every { users.insert(any(), any(), any(), any(), any(), any(), any(), any()) } throws duplicate

        val refused =
            shouldThrow<DirectoryReservationConflictException> {
                service.provisionBootstrapActor(UserService.BootstrapPurpose.CREDENTIAL_SEED)
            }

        refused.reasonCode shouldBe "login_email_unavailable"
        refused.cause shouldBe duplicate
        verify(exactly = 1) { users.findByEmail(ADMIN_EMAIL) }
    }

    private fun user(
        email: String,
        provider: String = "google",
        providerSubject: String = email,
    ) = User(
        id = UUID.randomUUID(),
        email = email,
        displayName = email.substringBefore('@'),
        provider = provider,
        providerSubject = providerSubject,
        isActive = true,
        isAdmin = false,
        createdAt = Instant.now(),
        updatedAt = Instant.now(),
    )

    private companion object {
        const val ADMIN_EMAIL = "admin@example.com"
        const val EMAIL = "ada@example.com"
    }
}
