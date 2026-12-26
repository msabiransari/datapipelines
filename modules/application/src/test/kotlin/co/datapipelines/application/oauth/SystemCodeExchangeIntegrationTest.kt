package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.OpaqueSecrets
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.ClientSideVerdict
import com.nimbusds.jwt.SignedJWT
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Duration
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The ordinary code exchange over the shipped schema and two replicas (#1239 §A.2). Everything is read back from the tables. */
class SystemCodeExchangeIntegrationTest {
    @Test
    fun `a code becomes one short token with exactly the closed claims and its whole lineage`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val issued = world.redeem(world.code(signIn)).shouldBeInstanceOf<TokenOutcome.Issued>()
            val jwt = SignedJWT.parse(issued.accessToken)
            jwt.header.type.type shouldBe "dp-system+jwt"
            jwt.jwtClaimsSet.claims.keys
                .toList() shouldContainExactlyInAnyOrder
                listOf("iss", "aud", "client_id", "principal_type", "sub", "scope", "iat", "exp", "jti", "workspace_id", "role")
            jwt.jwtClaimsSet.audience shouldBe listOf(SystemOauthWorld.RESOURCE)
            jwt.jwtClaimsSet.subject shouldBe world.member.toString()
            jwt.jwtClaimsSet.getStringClaim("workspace_id") shouldBe world.workspace.toString()
            jwt.jwtClaimsSet.getStringClaim("role") shouldBe "author"
            issued.expiresInSeconds shouldBe Duration.ofMinutes(15).seconds

            val grant = world.owner.queryForMap("SELECT * FROM public.oauth_grants")
            grant["id"].toString() shouldBe jwt.jwtClaimsSet.jwtid
            grant["ceremony_id"] shouldBe signIn.pin.ceremonyId
            grant["admission_id"] shouldBe world.admissionOf(world.browser).id
            grant.values.none { issued.accessToken in it.toString() } shouldBe true
            world.count("oauth_codes", "state = 'CONSUMED' AND minted_family_id = '${grant["family_id"]}'") shouldBe 1
            world.count("oauth_grant_authorities", "grant_id = '${grant["id"]}'") shouldBe 2
            world.audits(SystemMint.GRANT_ISSUED) shouldBe 1
        }
    }

    @Test
    fun `two exchanges of one sign-in share its action authorities and an ended action is never minted again`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            world.redeem(world.code(signIn)).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.redeem(world.code(signIn)).shouldBeInstanceOf<TokenOutcome.Issued>()
            val own = "ceremony_id = '${signIn.pin.ceremonyId}'"
            world.count("oauth_system_origin_authorities", own) shouldBe 2

            val waiting = world.code(signIn)
            world.endAuthorities("$own AND action = '${SystemOauthWorld.WRITE}'")
            world.redeem(waiting).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.count("oauth_system_origin_authorities", own) shouldBe 2
            world.count("oauth_grant_authorities") shouldBe ALL_ACTIONS_TWICE_THEN_ONE

            val last = world.code(signIn)
            world.endAuthorities("$own AND state = 'LIVE'")
            world.redeem(last) shouldBe refused(OauthError.INVALID_GRANT)
            world.count("oauth_grants") shouldBe 3
            world.count("oauth_codes", "state = 'ISSUED'") shouldBe 1
        }
    }

    @Test
    fun `a code answers only its own client, return, resource, verifier and origin and stays usable after a wrong one`() {
        SystemOauthWorld().use { world ->
            val code = world.code()
            val other = world.client("serving_browser", "browser", SystemOauthWorld.ORIGIN, listOf(SystemOauthWorld.REDIRECT))
            val wrong =
                listOf(
                    world.codeRequest(OpaqueSecrets.generate()) to OauthError.INVALID_GRANT,
                    world.codeRequest(code, clientId = other) to OauthError.INVALID_GRANT,
                    world.codeRequest(code, redirect = "https://app.example.test/other") to OauthError.INVALID_GRANT,
                    world.codeRequest(code, verifier = OpaqueSecrets.generate()) to OauthError.INVALID_GRANT,
                    world.codeRequest(code, resource = "https://dp.example.test/api/business/v1/") to OauthError.INVALID_TARGET,
                    world.codeRequest(code, clientId = UUID.randomUUID()) to OauthError.INVALID_CLIENT,
                    world.codeRequest(code, origin = "https://evil.example.test") to OauthError.INVALID_REQUEST,
                    world.codeRequest(code, origin = null) to OauthError.INVALID_REQUEST,
                )
            wrong.forEach { (request, error) -> world.replicaB.backend.token(request, CORRELATION) shouldBe refused(error) }
            world.count("oauth_grants") shouldBe 0
            world.redeem(code).shouldBeInstanceOf<TokenOutcome.Issued>()
        }
    }

    @Test
    fun `every fact the code was issued under is checked again when it is redeemed`() {
        val changes =
            mapOf<String, (SystemOauthWorld) -> Unit>(
                "sign-out" to { it.signOut(it.last) },
                "password" to { it.owner.update("UPDATE public.users SET must_change_password = TRUE WHERE id = ?", it.member) },
                "factor" to { it.owner.update("UPDATE public.member_authenticators SET epoch = 2 WHERE member_id = ?", it.member) },
                "client" to { it.owner.update("UPDATE public.oauth_system_clients SET incarnation = 2 WHERE id = ?", it.browser) },
                "owner" to { it.ownerEpoch = 2 },
                "entry" to { it.owner.update("UPDATE public.auth_providers SET system_enabled = false WHERE id = ?", it.provider) },
                "workspace" to { it.owner.update("UPDATE public.workspaces SET deactivated_at = now() WHERE id = ?", it.workspace) },
                "admission" to { world -> world.change(world.browser) { it.copy(revision = 2) } },
                "approval" to
                    { world -> world.change(world.browser) { a -> a.copy(actions = a.actions.map { it.copy(grantRevision = 2) }) } },
                "epoch" to { it.side.epoch = 2 },
            )
        changes.forEach { (name, change) ->
            SystemOauthWorld().use { world ->
                val code = world.code()
                change(world)
                (name to world.redeem(code)) shouldBe (name to refused(OauthError.INVALID_GRANT))
                world.count("oauth_grants") shouldBe 0
                world.count("oauth_families", "client_id = '${world.browser}'") shouldBe 0
                world.count("oauth_codes", "state = 'CONSUMED'") shouldBe 0
            }
        }
    }

    @Test
    fun `a token ends with the action deadline and at the deadline itself nothing is minted`() {
        SystemOauthWorld().use { world ->
            val deadline =
                world.replicaA.parts.attempts
                    .primaryNow()
                    .plusSeconds(DEADLINE_SECONDS)
            world.change(world.browser) { it.copy(actions = listOf(SystemOauthWorld.action(SystemOauthWorld.READ, deadline))) }
            val signIn = world.signIn()
            val kept = world.code(signIn)
            val issued = world.redeem(world.code(signIn)).shouldBeInstanceOf<TokenOutcome.Issued>()
            (issued.expiresInSeconds in 1..DEADLINE_SECONDS) shouldBe true
            world.owner.query("SELECT pg_sleep(${DEADLINE_SECONDS + 1})") { }
            world.redeem(kept) shouldBe refused(OauthError.INVALID_GRANT)
            world.count("oauth_grants") shouldBe 1
        }
    }

    @Test
    fun `an outage or a closed side leaves the code for the retry`() {
        SystemOauthWorld().use { world ->
            val code = world.code()
            val outages =
                listOf<(Boolean) -> Unit>(
                    { down -> world.access.unavailable = down },
                    { down -> world.side.verdict = if (down) ClientSideVerdict.Unavailable("unreadable") else ClientSideVerdict.Open },
                    { down -> world.ownerEpoch = if (down) null else 1 },
                )
            outages.forEach { outage ->
                outage(true)
                world.redeem(code) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
                outage(false)
            }
            world.count("oauth_grants") shouldBe 0
            world.redeem(code).shouldBeInstanceOf<TokenOutcome.Issued>()
        }
    }

    @Test
    fun `a replayed code closes the family it minted and no sibling`() {
        SystemOauthWorld().use { world ->
            val signIn = world.signIn()
            val code = world.code(signIn)
            world.redeem(code).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.redeem(world.code(signIn)).shouldBeInstanceOf<TokenOutcome.Issued>()
            val minted = world.owner.queryForObject(FAMILY_OF, UUID::class.java, OpaqueSecrets.codeDigest(code))

            world.replicaB.backend.token(world.codeRequest(code, verifier = OpaqueSecrets.generate()), CORRELATION) shouldBe
                refused(OauthError.INVALID_GRANT)
            world.count("oauth_families", "id = '$minted' AND state = 'OPEN'") shouldBe 1

            repeat(2) { world.redeem(code) shouldBe refused(OauthError.INVALID_GRANT) }
            world.count("oauth_families", "id = '$minted' AND state = 'CLOSED' AND close_cause = 'code_replayed'") shouldBe 1
            world.count("oauth_grants", "family_id = '$minted' AND state = 'REVOKED'") shouldBe 1
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1
            world.count("oauth_revocations", "origin_client_id = '${world.browser}' AND trigger_kind = 'code_replay'") shouldBe 1
            world.count("oauth_system_origin_authorities", "ceremony_id = '${signIn.pin.ceremonyId}' AND state = 'LIVE'") shouldBe 2
        }
    }

    @Test
    fun `two replicas redeeming one code mint once and the second presentation ends that mint`() {
        SystemOauthWorld().use { world ->
            val code = world.code()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            try {
                val results =
                    listOf(world.replicaA, world.replicaB)
                        .map { replica ->
                            pool.submit(
                                Callable {
                                    start.await(WAIT_SECONDS, TimeUnit.SECONDS)
                                    replica.backend.token(world.codeRequest(code), CORRELATION)
                                },
                            )
                        }.also { start.countDown() }
                        .map { it.get(WAIT_SECONDS, TimeUnit.SECONDS) }
                results.filterIsInstance<TokenOutcome.Issued>().size shouldBe 1
                results.filterIsInstance<TokenOutcome.Refused>() shouldBe listOf(refused(OauthError.INVALID_GRANT))
                world.count("oauth_grants") shouldBe 1
                world.count("oauth_grants", "state = 'REVOKED'") shouldBe 1
            } finally {
                pool.shutdownNow()
            }
        }
    }

    @Test
    fun `a replay whose closure cannot run stays retryable until it can`() {
        SystemOauthWorld().use { world ->
            val code = world.code()
            world.redeem(code).shouldBeInstanceOf<TokenOutcome.Issued>()
            world.side.verdict = ClientSideVerdict.Closed("held")
            world.redeem(code) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
            world.count("oauth_grants", "state = 'ACTIVE'") shouldBe 1
            world.side.verdict = ClientSideVerdict.Open
            world.redeem(code) shouldBe refused(OauthError.INVALID_GRANT)
            world.count("oauth_grants", "state = 'REVOKED'") shouldBe 1
        }
    }

    private fun SystemOauthWorld.redeem(code: String): TokenOutcome = replicaB.backend.token(codeRequest(code), CORRELATION)

    private fun SystemOauthWorld.endAuthorities(where: String) {
        owner.update(
            "UPDATE public.oauth_system_origin_authorities SET state = 'ENDED', end_cause = 'member_withdrawal', " +
                "revision = revision + 1, ended_at = now() WHERE $where",
        )
    }

    private fun refused(error: OauthError) = TokenOutcome.Refused(error)

    private companion object {
        const val CORRELATION = "corr-1239"
        const val WAIT_SECONDS = 20L
        const val DEADLINE_SECONDS = 3L
        const val ALL_ACTIONS_TWICE_THEN_ONE = 5
        const val FAMILY_OF = "SELECT minted_family_id FROM public.oauth_codes WHERE code_digest = ?"
    }
}
