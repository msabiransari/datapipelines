package co.datapipelines.auth

import co.datapipelines.auth.oauth.SignOutEvidence
import co.datapipelines.auth.oauth.SystemSignOut
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.springframework.dao.DataAccessResourceFailureException
import org.springframework.mock.web.MockFilterChain
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.transaction.CannotCreateTransactionException
import java.util.UUID

/** `POST /logout` ends the recorded sign-in before the cookie goes, and never reports a sign-out that did not commit (#1239). */
class SystemSignOutFilterTest {
    private val signOut = mockk<SystemSignOut>()
    private val filter = SystemSignOutFilter(signOut, ClientAddressResolver(emptyList()), AuthEntryPoint(AuthErrorWriter(ObjectMapper())))
    private val evidence = SignOutEvidence(UUID.randomUUID(), UUID.randomUUID())

    private fun logout(withEvidence: Boolean = true) =
        MockHttpServletRequest("POST", "/logout").apply {
            if (withEvidence) setAttribute(SystemSignOutFilter.EVIDENCE_ATTR, evidence)
            addHeader("Accept", "application/json")
        }

    @Test
    fun `an ended and a joined sign-out both continue to the logout chain and mark the audit row as written`() {
        val receipt = UUID.randomUUID()
        listOf(SystemSignOut.Outcome.Ended(receipt), SystemSignOut.Outcome.Joined(receipt)).forEach { outcome ->
            every { signOut.end(evidence, any(), any()) } returns outcome
            val request = logout()
            val chain = MockFilterChain()

            filter.doFilter(request, MockHttpServletResponse(), chain)

            chain.request.shouldNotBeNull()
            request.getAttribute(SystemSignOutFilter.RECORDED_ATTR) shouldBe true
        }
    }

    @Test
    fun `an unknown sign-in is an ordinary logout that the logout chain audits`() {
        every { signOut.end(evidence, any(), any()) } returns SystemSignOut.Outcome.Unknown
        val request = logout()
        val chain = MockFilterChain()

        filter.doFilter(request, MockHttpServletResponse(), chain)

        chain.request.shouldNotBeNull()
        request.getAttribute(SystemSignOutFilter.RECORDED_ATTR).shouldBeNull()
    }

    @Test
    fun `an unavailable primary answers 503, keeps the cookie and never reaches the logout chain`() {
        listOf(DataAccessResourceFailureException("primary down"), CannotCreateTransactionException("no connection")).forEach { failure ->
            every { signOut.end(evidence, any(), any()) } throws failure
            val response = MockHttpServletResponse()
            val chain = MockFilterChain()

            filter.doFilter(logout(), response, chain)

            response.status shouldBe 503
            response.cookies.toList() shouldBe emptyList()
            chain.request.shouldBeNull()
        }
    }

    @Test
    fun `only POST logout with evidence is touched`() {
        val others =
            listOf(
                logout(withEvidence = false),
                MockHttpServletRequest("GET", "/logout").apply { setAttribute(SystemSignOutFilter.EVIDENCE_ATTR, evidence) },
                MockHttpServletRequest("POST", "/dashboard").apply { setAttribute(SystemSignOutFilter.EVIDENCE_ATTR, evidence) },
            )
        others.forEach { request ->
            val chain = MockFilterChain()
            filter.doFilter(request, MockHttpServletResponse(), chain)
            chain.request.shouldNotBeNull()
        }
        verify(exactly = 0) { signOut.end(any(), any(), any()) }
    }
}
