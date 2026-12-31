package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * The provider callback against the shared login directory (#1337 A13), through the real handler and real rows: a known
 * credential is found before any address is judged, and an unknown one needs a boolean `email_verified: true`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SharedLoginCallbackIntegrationTest {
    private val fixture = lazy { ProviderPinFixture("shared_login_callback_1337") }
    private val fx by fixture

    @AfterAll
    fun close() {
        if (fixture.isInitialized()) fx.close()
    }

    @Test
    fun `a returning credential signs its account in whatever address the provider now sends`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        val moved = "${UUID.randomUUID()}@moved.example"

        listOf(false, null, "true").forEach { verified ->
            withClue("email_verified=$verified") {
                val response = callback(provider, moved, member.providerSubject, verified)
                response.redirectedUrl shouldBe MfaService.CHALLENGE_PATH
                fx.challenge(fx.rawTx(response)).memberId shouldBe member.id
            }
        }

        fx.usersWithEmail(moved) shouldBe 0
        fx.usersWithEmail(member.email) shouldBe 1
    }

    @Test
    fun `an unknown credential claims an address only under a boolean verified claim`() {
        val provider = fx.provider()
        val email = "${UUID.randomUUID()}@first.example"
        val subject = UUID.randomUUID().toString()

        val refused = listOf(false, null, "true", 1)
        refused.forEach { verified ->
            withClue("email_verified=$verified") {
                callback(provider, email, subject, verified).redirectedUrl shouldBe ProviderPinFixture.REFUSED
                fx.usersWithEmail(email) shouldBe 0
            }
        }
        fx.oidcErrors(provider.registrationId, "email_not_verified") shouldBe refused.size

        callback(provider, email, subject, true).redirectedUrl shouldBe MfaService.ENROLL_PATH
        fx.usersWithEmail(email) shouldBe 1
    }

    @Test
    fun `a reset closes the old credential for good and leaves the address to a fresh one`() {
        val provider = fx.provider()
        val member = fx.member(provider)
        fx.userService.resetIdentity(member.id, UUID.randomUUID()) shouldBe true

        callback(provider, member.email, member.providerSubject, true).redirectedUrl shouldBe ProviderPinFixture.REFUSED
        fx.oidcErrors(provider.registrationId, "identity_binding_inactive") shouldBe 1

        val fresh = callback(provider, member.email, UUID.randomUUID().toString(), true)
        fx.challenge(fx.rawTx(fresh)).memberId shouldBe member.id
        fx.usersWithEmail(member.email) shouldBe 1
    }

    private fun callback(
        provider: AuthProviderRow,
        email: String,
        subject: String,
        emailVerified: Any?,
    ) = fx.callback(
        registrationId = provider.registrationId,
        email = email,
        pinId = provider.id.toString(),
        pinRevision = provider.revision.toString(),
        subject = subject,
        emailVerified = emailVerified,
    )
}
