package co.datapipelines.auth

import co.datapipelines.auth.ProviderPinFixture.Companion.REFUSED
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import jakarta.servlet.http.Cookie
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import java.sql.Connection
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * #1293 round 5, rows P1 to P4: the System provider pin a sign-in starts with is what the callback, the MFA challenge row,
 * the issued session and the filter all carry, and the callback compares it while it holds the provider row `FOR SHARE`.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProviderPinSignInIntegrationTest {
    private val fx = ProviderPinFixture("provider_pin_signin_1293")

    @AfterAll
    fun close() = fx.close()

    @Test
    fun `P1 - the pin travels from the callback to the challenge row, the session and the filter's principal`() {
        val p = fx.provider()
        fx.advance(p)
        val member = fx.member(p)

        val callback = fx.callbackFor(p, member, revision = 2L)

        val challenge = fx.challenge(fx.rawTx(callback))
        val row = fx.owner.queryForMap("SELECT provider_id, provider_revision FROM public.member_mfa_challenges WHERE id = ?", challenge.id)
        row["provider_id"] shouldBe p.id
        row["provider_revision"] shouldBe 2L
        val session =
            fx
                .completeChallenge(fx.rawTx(callback), member.id)
                .shouldBeInstanceOf<MfaService.VerifyResult.Verified>()
                .session.jwt
        val claims = fx.claims(session)
        claims[JwtService.PROVIDER_ID_CLAIM] shouldBe p.id.toString()
        (claims[JwtService.PROVIDER_REV_CLAIM] as Number).toLong() shouldBe 2L
        val presented = fx.present(session)
        presented.error.shouldBeNull()
        presented.principal.shouldNotBeNull().providerPin shouldBe ProviderPin(p.id, 2L)
    }

    @Test
    fun `P2 - a callback with no pin, the id only, an unparsable id or an unparsable revision is refused and writes nothing`() {
        val cases =
            listOf<Pair<String, (AuthProviderRow) -> Pair<String?, String?>>>(
                "no pin" to { _ -> null to null },
                "id only" to { p -> p.id.toString() to null },
                "id not a UUID" to { p -> "not-a-uuid" to p.revision.toString() },
                "revision not a number" to { p -> p.id.toString() to "one" },
            )
        cases.forEach { (name, pinOf) ->
            withClue(name) {
                val p = fx.provider()
                val email = "${UUID.randomUUID()}@p2.example"
                val (id, rev) = pinOf(p)

                val response = fx.callback(p.registrationId, email, id, rev)

                response.redirectedUrl shouldBe REFUSED
                fx.oidcErrors(p.registrationId, "provider_unavailable") shouldBe 1
                fx.usersWithEmail(email) shouldBe 0
                fx.challengesOf(email) shouldBe 0
            }
        }
    }

    @Test
    fun `P2 - the cookie repository returns no authorization request for a stored request without a complete pin`() {
        val p = fx.provider()
        val repository = CookieOAuth2AuthorizationRequestRepository(fx.jwt, ObjectMapper(), providerRepository = fx.providers)
        val incomplete = listOf(emptyMap(), mapOf(ID to p.id.toString()), mapOf(REV to p.revision.toString()))
        incomplete.forEach { pin ->
            withClue("stored pin $pin") { removed(repository, pin).shouldBeNull() }
        }
        // Control: the complete pin at the live revision is returned.
        removed(repository, mapOf(ID to p.id.toString(), REV to p.revision.toString())).shouldNotBeNull()
    }

    /** #1337 r14 N2: refused here, the callback never reaches the token request, so neither code nor client secret leaves DP. */
    @Test
    fun `a stored request is refused once its provider's namespace is no longer verified`() {
        val repository = CookieOAuth2AuthorizationRequestRepository(fx.jwt, ObjectMapper(), providerRepository = fx.providers)
        val changes =
            listOf(
                "UPDATE public.auth_provider_namespaces SET state = 'QUARANTINED' WHERE provider_id = ?",
                "UPDATE public.auth_provider_namespaces SET state = 'DISPUTED' WHERE provider_id = ?",
                "DELETE FROM public.auth_provider_namespaces WHERE provider_id = ?",
            )
        changes.forEach { change ->
            val p = fx.provider()
            val pin = mapOf(ID to p.id.toString(), REV to p.revision.toString())
            withClue(change) {
                removed(repository, pin).shouldNotBeNull()
                fx.owner.update(change, p.id) shouldBe 1
                removed(repository, pin).shouldBeNull()
            }
        }
    }

    @Test
    fun `P3 - a callback pinned at r while the provider is at r plus 1 is refused and writes nothing`() {
        val p = fx.provider()
        fx.advance(p)
        val email = "${UUID.randomUUID()}@p3.example"

        val response = fx.callback(p.registrationId, email, p.id.toString(), "1")

        response.redirectedUrl shouldBe REFUSED
        fx.oidcErrors(p.registrationId, "provider_unavailable") shouldBe 1
        fx.usersWithEmail(email) shouldBe 0
        fx.challengesOf(email) shouldBe 0
    }

    @Test
    fun `P4 - a provider change holding the row makes the callback wait, and the callback refuses the committed change`() {
        val p = fx.provider()
        val email = "${UUID.randomUUID()}@p4.example"
        val holder = fx.connection().apply { autoCommit = false }
        holder.use {
            holder.prepareStatement("SELECT id FROM public.auth_providers WHERE id = ? FOR UPDATE").use { st ->
                st.setObject(1, p.id)
                st.executeQuery().close()
            }
            val callback = CompletableFuture.supplyAsync { fx.callback(p.registrationId, email, p.id.toString(), "1") }
            println(awaitLockWait())
            holder.prepareStatement("UPDATE public.auth_providers SET revision = revision + 1 WHERE id = ?").use { st ->
                st.setObject(1, p.id)
                st.executeUpdate() shouldBe 1
            }
            holder.commit()
            val response = callback.get(WAIT_SECONDS, TimeUnit.SECONDS)

            fx.usersWithEmail(email) shouldBe 0
            response.redirectedUrl shouldBe REFUSED
            fx.challengesOf(email) shouldBe 0
        }
    }

    /** Polls, on its own connection, until a backend of this database waits on a lock taken by a `FOR SHARE` read (bounded). */
    private fun awaitLockWait(): String {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        fx.connection().use { observer ->
            while (System.nanoTime() < deadline) {
                lockWaiter(observer)?.let { return it }
                Thread.sleep(POLL_MILLIS)
            }
        }
        error("the callback never waited on the provider row within $WAIT_SECONDS s")
    }

    /** One read of `pg_stat_activity` on the observer's own connection; null when no `FOR SHARE` read waits on a lock. */
    private fun lockWaiter(observer: Connection): String? =
        observer.prepareStatement(LOCK_WAITERS).use { st ->
            st.executeQuery().use { rs ->
                if (rs.next()) "waiting pid=${rs.getInt(1)} wait_event_type=${rs.getString(2)} blocking pids=${rs.getString(3)}" else null
            }
        }

    private fun removed(
        repository: CookieOAuth2AuthorizationRequestRepository,
        pin: Map<String, String>,
    ): OAuth2AuthorizationRequest? {
        val saved = MockHttpServletResponse()
        val stored =
            OAuth2AuthorizationRequest
                .authorizationCode()
                .authorizationUri("https://idp.example/auth")
                .clientId("dp-client")
                .redirectUri("https://dp.example/login/oauth2/code/pin")
                .state("state-${UUID.randomUUID()}")
                .attributes(mapOf<String, Any>("registration_id" to "pin") + pin)
                .build()
        repository.saveAuthorizationRequest(stored, MockHttpServletRequest(), saved)
        val request = MockHttpServletRequest("GET", "/login/oauth2/code/pin")
        request.setCookies(Cookie(COOKIE, checkNotNull(saved.getCookie(COOKIE)).value))
        return repository.removeAuthorizationRequest(request, MockHttpServletResponse())
    }

    private companion object {
        const val ID = CookieOAuth2AuthorizationRequestRepository.ATTR_PROVIDER_ID
        const val REV = CookieOAuth2AuthorizationRequestRepository.ATTR_PROVIDER_REVISION
        const val COOKIE = "dp_oauth2_authz"
        const val WAIT_SECONDS = 20L
        const val POLL_MILLIS = 50L
        const val LOCK_WAITERS =
            "SELECT pid, wait_event_type, pg_blocking_pids(pid)::text FROM pg_stat_activity " +
                "WHERE datname = current_database() AND wait_event_type = 'Lock' AND query ILIKE '%FOR SHARE%'"
    }
}
