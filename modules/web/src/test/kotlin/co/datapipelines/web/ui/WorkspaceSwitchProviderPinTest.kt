package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtProperties
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.LoginBindingPin
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ProviderPin
import co.datapipelines.auth.User
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceService
import com.fasterxml.jackson.core.type.TypeReference
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken
import org.springframework.security.core.context.SecurityContextHolder
import java.time.Instant
import java.util.Base64
import java.util.UUID

/**
 * #1293 round 5, row P6 (R5-D4), the workspace switch: the re-issued session carries the provider pin of the session it
 * replaces, read from the principal and never looked up again; a local password session's switch carries none.
 */
class WorkspaceSwitchProviderPinTest {
    private val workspaceService = mockk<WorkspaceService>()
    private val userService = mockk<UserService>()
    private val jwtService = JwtService(JwtProperties(Base64.getEncoder().encodeToString(ByteArray(32) { 7 })), AuthProperties())
    private val controller = WorkspacesUiController(workspaceService, userService, jwtService, AuthProperties(), mockk())
    private val userId = UUID.randomUUID()

    @AfterEach
    fun clearContext() = SecurityContextHolder.clearContext()

    @Test
    fun `P6 - a switch of a provider session carries the same provider_id and provider_rev`() {
        val pin = ProviderPin(UUID.randomUUID(), 7L)

        val claims = claimsOf(switchAs(LoginMethod.OIDC, pin))

        claims[JwtService.PROVIDER_ID_CLAIM] shouldBe pin.id.toString()
        (claims[JwtService.PROVIDER_REV_CLAIM] as Number).toLong() shouldBe 7L
        claims[JwtService.AMR_CLAIM] shouldBe LoginMethod.OIDC.amr
    }

    @Test
    fun `#1337 - a switch of a provider session carries the same binding pin`() {
        val bound = LoginBindingPin(UUID.randomUUID(), 3L)

        val claims = claimsOf(switchAs(LoginMethod.OIDC, ProviderPin(UUID.randomUUID(), 7L), bound))

        claims[JwtService.BINDING_ID_CLAIM] shouldBe bound.id.toString()
        (claims[JwtService.BINDING_REV_CLAIM] as Number).toLong() shouldBe 3L
    }

    @Test
    fun `P6 - a switch of a local password session carries neither claim`() {
        val claims = claimsOf(switchAs(LoginMethod.PWD, pin = null))

        claims.containsKey(JwtService.PROVIDER_ID_CLAIM) shouldBe false
        claims.containsKey(JwtService.PROVIDER_REV_CLAIM) shouldBe false
        claims.containsKey(JwtService.BINDING_ID_CLAIM) shouldBe false
        claims.containsKey(JwtService.BINDING_REV_CLAIM) shouldBe false
        claims[JwtService.AMR_CLAIM] shouldBe LoginMethod.PWD.amr
    }

    /**
     * The token's claims, read as JSON from its payload: `modules/web`'s test classpath has no JJWT types, and what this
     * row asserts is the claims the switch wrote, not the signature (which `JwtAuthenticationFilter` checks).
     */
    private fun claimsOf(token: String): Map<String, Any?> {
        val parts = token.split('.')
        parts.size shouldBe JWS_PARTS
        return ObjectMapper().readValue(Base64.getUrlDecoder().decode(parts[1]), object : TypeReference<Map<String, Any?>>() {})
    }

    private fun switchAs(
        method: LoginMethod,
        pin: ProviderPin?,
        bindingPin: LoginBindingPin? = null,
    ): String {
        val now = Instant.now().epochSecond
        val principal =
            AuthenticatedPrincipal(
                userId,
                "alice@acme.test",
                "Alice",
                AuthMethod.OIDC,
                loginMethod = method,
                workspace = WorkspaceContext(UUID.randomUUID(), "acme"),
                mfaAtEpochSeconds = now,
                mfaEpoch = 1,
                primaryAtEpochSeconds = now,
                providerPin = pin,
                bindingPin = bindingPin,
            )
        SecurityContextHolder.getContext().authentication = UsernamePasswordAuthenticationToken(principal, null, emptyList())
        val user =
            User(userId, "alice@acme.test", "Alice", null, "idp", "sub-a", true, false, Instant.EPOCH, Instant.EPOCH, null)
        every { workspaceService.resolveSwitch(principal, "globex") } returns WorkspaceContext(UUID.randomUUID(), "globex")
        every { userService.snapshot(userId) } returns user
        val response = MockHttpServletResponse()
        controller.switch(response, "globex") shouldBe "redirect:/dashboard"
        return response.getCookie("dp_session").shouldNotBeNull().value
    }

    private companion object {
        const val JWS_PARTS = 3
    }
}
