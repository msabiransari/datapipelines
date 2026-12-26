package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.ClientBudget
import co.datapipelines.auth.oauth.OauthBackend
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/** Which side of the one issuer answers a request, and that the other side is never asked to decide it. */
class SidedOauthBackendTest {
    private val system = mockk<OauthBackend>()
    private val business = mockk<OauthBackend>()
    private val sided = SidedOauthBackend(system, business, RESOURCE)
    private val client = UUID.randomUUID()

    @Test
    fun `only the exact System resource is System's`() {
        val fromSystem = TokenOutcome.Refused(OauthError.INVALID_GRANT)
        val fromBusiness = TokenOutcome.Refused(OauthError.INVALID_TARGET)
        every { system.token(any(), any()) } returns fromSystem
        every { business.token(any(), any()) } returns fromBusiness
        sided.token(request(RESOURCE), "c") shouldBe fromSystem
        verify(exactly = 0) { business.token(any(), any()) }
        listOf(RESOURCE.dropLast(1), RESOURCE + "x", "https://api.example.test/school").forEach {
            sided.token(request(it), "c") shouldBe fromBusiness
        }
        verify(exactly = 1) { system.token(any(), any()) }
    }

    @Test
    fun `a revocation goes to the side that knows the client and waits when System cannot say`() {
        val request = RevokeRequest("token", client, null)
        every { system.revoke(any(), any()) } returns RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
        every { business.revoke(any(), any()) } returns RevokeOutcome.Done

        every { system.clientBudget(any(), any(), any()) } returns ClientBudget.Unavailable
        sided.revoke(request, "c") shouldBe RevokeOutcome.Refused(OauthError.TEMPORARILY_UNAVAILABLE)
        verify(exactly = 0) { business.revoke(any(), any()) }

        every { system.clientBudget(any(), any(), any()) } returns ClientBudget.Unknown
        sided.revoke(request, "c") shouldBe RevokeOutcome.Done
        verify(exactly = 0) { system.revoke(any(), any()) }

        every { system.clientBudget(any(), any(), any()) } returns ClientBudget.Registered(client, null)
        sided.revoke(request, "c") shouldBe RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
    }

    @Test
    fun `a held sign-in resumes only on System`() {
        val nothing = mockk<AuthorizeOutcome>()
        every { system.resume(any(), any()) } returns nothing
        sided.resume("locator", null) shouldBe nothing
        verify(exactly = 0) { business.resume(any(), any()) }
    }

    private fun request(resource: String) = TokenRequest.ClientCredentials(client, "assertion", resource, null, null)

    private companion object {
        const val RESOURCE = "https://dp.example.test/api/system/v1/"
    }
}
