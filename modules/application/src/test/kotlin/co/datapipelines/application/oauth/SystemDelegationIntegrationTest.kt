package co.datapipelines.application.oauth

import co.datapipelines.auth.oauth.AuthorizeOutcome
import co.datapipelines.auth.oauth.DelegationSelectors
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.SystemGrantVerdict
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.SystemUseTarget
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteCallerKind
import co.datapipelines.authorization.WriteChannel
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import io.kotest.assertions.withClue
import io.kotest.matchers.comparables.shouldBeLessThanOrEqualTo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * A member hands one confirmed operation to one backend (#1239 §A.2; client-administration R4 steps 3 and 4): pickup, its
 * redemption and the backend's exchange, across two replicas. What ends a delegation is proven separately.
 */
class SystemDelegationIntegrationTest {
    @Test
    fun `a confirmed operation reaches its backend and covers nothing else`() {
        SystemDelegationWorld().use { world ->
            val subject = world.subject()
            subject.generation shouldBe 1
            world.claims(subject.subjectToken).audience shouldBe listOf(SystemOauthWorld.ENDPOINTS.token)
            val issued = world.exchange(subject.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>()
            issued.exchanged shouldBe true
            issued.clientId shouldBe world.backend
            val claims = world.claims(issued.accessToken)
            claims.audience shouldBe listOf(SystemOauthWorld.RESOURCE)
            claims.subject shouldBe world.base.member.toString()
            claims.expirationTime.toInstant() shouldBeLessThanOrEqualTo subject.expiresAt

            val grant = world.verify(issued.accessToken).shouldBeInstanceOf<SystemGrantVerdict.Active>().grant
            grant.lineage.client.clientId shouldBe world.backend
            grant.lineage.subject
                .shouldBeInstanceOf<SystemSubject.Member>()
                .userId shouldBe world.base.member
            requireNotNull(grant.delegation).consent shouldBe world.consent

            OTHER_TARGETS.forEach { (name, change) ->
                withClue(name) {
                    world.verify(issued.accessToken, world.target(change)).shouldBeInstanceOf<SystemGrantVerdict.Denied>()
                }
            }
            world.verify(issued.accessToken, action = SystemOauthWorld.READ).shouldBeInstanceOf<SystemGrantVerdict.Denied>()
        }
    }

    @Test
    fun `a write by the backend is the backend's own, for the member`() {
        SystemDelegationWorld().use { world ->
            SystemWriteRig(world.base).use { rig ->
                val operation = rig.operation().copy(resourceId = world.resourceId.toString(), resourceVersion = 3)
                val grant = rig.verified(world.delegated(), operation)
                val context = requireNotNull(grant.contextFor(operation))
                context.callerKind shouldBe WriteCallerKind.DELEGATED
                context.callerId shouldBe world.backend.toString()
                context.subjectId shouldBe world.base.member.toString()
                val command = rig.command(grant, "w1", operation)
                rig.admit(command).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
                withClue("a withdrawal between the check and the next admission admits nothing") {
                    world.base.consents.live
                        .clear()
                    rig.admit(rig.command(grant, "w2", operation)) shouldBe
                        WriteAdmissionOutcome.Denied(reason = "confirmation_withdrawn")
                }
            }
        }
    }

    @Test
    fun `selectors that name no confirmation of this sign-in pick up nothing and write nothing`() {
        SystemDelegationWorld().use { world ->
            OTHER_SELECTORS.forEach { (name, change) ->
                withClue(name) { world.authorize(world.pickupRequest(change)).error() shouldBe OauthError.ACCESS_DENIED }
            }
            withClue("a channel this server does not know") {
                world.authorize(world.pickupRequest { it.copy(channel = "FAX") }) shouldBe
                    AuthorizeOutcome.Local(OauthError.INVALID_REQUEST)
            }
            withClue("no sign-in, and another sign-in of the same member") {
                world.authorize(by = null).error() shouldBe OauthError.ACCESS_DENIED
                world.authorize(by = world.base.signIn()).error() shouldBe OauthError.ACCESS_DENIED
            }
            world.base.count("oauth_codes", "purpose = 'system_delegation_pickup' AND client_id = '${world.base.browser}'") shouldBe 0
            world.base.count("oauth_attempts", "purpose = 'system_delegation_pickup' AND client_id = '${world.base.browser}'") shouldBe 0
        }
    }

    @Test
    fun `an ordinary code and a pickup code never stand in for each other, and trying spends neither`() {
        SystemDelegationWorld().use { world ->
            val pickup = world.pickupCode()
            val ordinary = world.base.code(world.signIn)
            world.token(world.base.codeRequest(pickup)) shouldBe SystemDelegationWorld.REFUSED
            world.token(world.redemption(ordinary)) shouldBe SystemDelegationWorld.REFUSED
            world.token(world.redemption(pickup)).shouldBeInstanceOf<TokenOutcome.Subject>()
            world.token(world.base.codeRequest(ordinary)).shouldBeInstanceOf<TokenOutcome.Issued>()
        }
    }

    @Test
    fun `a pickup code is redeemed once by its own application and a spent one ends nothing`() {
        SystemDelegationWorld().use { world ->
            val code = world.pickupCode()
            world.token(world.redemption(code, verifier = "x".repeat(43))) shouldBe SystemDelegationWorld.REFUSED
            val other = world.base.client("serving_browser", "browser", SystemOauthWorld.ORIGIN, listOf(SystemOauthWorld.REDIRECT))
            world.token(world.redemption(code, clientId = other)) shouldBe SystemDelegationWorld.REFUSED
            val subject = world.token(world.redemption(code)).shouldBeInstanceOf<TokenOutcome.Subject>()
            world.token(world.redemption(code)) shouldBe SystemDelegationWorld.REFUSED
            withClue("the repeated code took nothing from the confirmation") {
                world.exchange(subject.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>()
                world.base.count("oauth_families", "id = '${world.consent.familyId}' AND state = 'OPEN' AND generation = 1") shouldBe 1
            }
        }
    }

    /**
     * #1239 round 3, A3: a member signed in without a code delegates end to end where an authenticator is not required. Before
     * each local success the requiring application gets the same still-valid input (a fresh backend assertion for each
     * exchange), mints nothing and leaves the family's generation and current subject as they were.
     */
    @Test
    fun `a member signed in without a code delegates end to end where MFA is not required, and the requiring app mints nothing`() {
        SystemDelegationWorld(withoutCode = true).use { world ->
            val base = world.base
            val record = world.signIn.pin.ceremonyId
            base.count("oauth_system_ceremonies", "id = '$record' AND factor_epoch IS NULL AND revocation_epoch = 1") shouldBe 1

            fun family() =
                base.owner.queryForMap(
                    "SELECT generation, subject_token_id, state, expires_at FROM public.oauth_families WHERE id = ?",
                    world.consent.familyId,
                )
            val opened = family()

            reasonsDuring {
                world.authorizeAtRequiring().shouldBeInstanceOf<AuthorizeOutcome.Return>().error shouldBe OauthError.ACCESS_DENIED
            } shouldBe listOf("pickup_without_sign_in")
            base.count("oauth_codes", "ceremony_id = '$record' AND purpose = '$PICKUP_PURPOSE'") shouldBe 0
            val code = world.pickupCode()
            base.count("oauth_codes", "ceremony_id = '$record' AND purpose = '$PICKUP_PURPOSE' AND revocation_epoch = 1") shouldBe 1

            reasonsDuring {
                world.requiring.backend.token(world.redemption(code), "corr-1239") shouldBe SystemDelegationWorld.REFUSED
            } shouldBe listOf("sign_in_not_live")
            base.count("oauth_codes", "ceremony_id = '$record' AND purpose = '$PICKUP_PURPOSE' AND state = 'ISSUED'") shouldBe 1
            family() shouldBe opened
            val subject = world.token(world.redemption(code)).shouldBeInstanceOf<TokenOutcome.Subject>()
            val picked = family()

            reasonsDuring {
                world.requiring.backend.token(exchangeOf(world, subject.subjectToken), "corr-1239") shouldBe SystemDelegationWorld.REFUSED
            } shouldBe listOf("sign_in_not_live")
            family() shouldBe picked
            base.count("oauth_grants", "ceremony_id = '$record' AND grant_type = 'token_exchange'") shouldBe 0
            val delegated = world.exchange(subject.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            base.count("oauth_grants", "ceremony_id = '$record' AND grant_type = 'token_exchange' AND revocation_epoch = 1") shouldBe 1
            listOf("oauth_codes", "oauth_families", "oauth_grants").forEach { table ->
                withClue(table) {
                    base.count(table, "ceremony_id = '$record' AND (factor_epoch IS NOT NULL OR revocation_epoch <> 1)") shouldBe
                        0
                }
            }

            SystemGrantVerification(
                world.requiring.parts,
            ).verify(delegated, SystemOauthWorld.RESOURCE, world.target(), SystemDelegationWorld.ACTION) shouldBe
                SystemGrantVerdict.Refused("sign_in_not_live")
            world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            world.claims(delegated).subject shouldBe base.member.toString()

            val second = world.subject()
            second.generation shouldBe 2
            world.verify(delegated) shouldBe SystemGrantVerdict.Refused("generation_replaced")
            family()["expires_at"] shouldBe opened["expires_at"]
        }
    }

    private fun exchangeOf(
        world: SystemDelegationWorld,
        subjectToken: String,
    ) = TokenRequest.Exchange(null, world.assertion(), subjectToken, SystemOauthWorld.RESOURCE, null, null)

    @Test
    fun `a new pickup replaces the old generation everywhere and extends nothing`() {
        SystemDelegationWorld().use { world ->
            val first = world.subject()
            val old = world.exchange(first.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            val second = world.subject()
            second.generation shouldBe 2
            second.subjectToken shouldNotBe first.subjectToken
            world.exchange(first.subjectToken) shouldBe SystemDelegationWorld.REFUSED
            world.verify(old) shouldBe SystemGrantVerdict.Refused("generation_replaced")
            val fresh = world.exchange(second.subjectToken).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            world.verify(fresh).shouldBeInstanceOf<SystemGrantVerdict.Active>()
            world.base.count("oauth_families", "id = '${world.consent.familyId}' AND expires_at = '${world.consent.expiresAt}'") shouldBe 1
        }
    }

    @Test
    fun `only a subject token is exchanged and it opens no resource itself`() {
        SystemDelegationWorld().use { world ->
            world.exchange(world.memberBearer) shouldBe SystemDelegationWorld.REFUSED
            world.exchange("not-a-token") shouldBe SystemDelegationWorld.REFUSED
            val subject = world.subject().subjectToken
            world.verify(subject) shouldBe SystemGrantVerdict.Refused("token_for_another_resource")
            SystemGrantVerification(world.base.replicaA.parts).verify(
                subject,
                SystemOauthWorld.ENDPOINTS.token,
                world.target(),
                SystemDelegationWorld.ACTION,
            ) shouldBe SystemGrantVerdict.Refused("subject_token_opens_no_resource")
            val delegated = world.exchange(subject).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            withClue(
                "what an exchange returned is not exchanged again",
            ) { world.exchange(delegated) shouldBe SystemDelegationWorld.REFUSED }
        }
    }

    @Test
    fun `another backend, another key and an ordinary service get nothing from a subject token`() {
        SystemDelegationWorld().use { world ->
            val subject = world.subject().subjectToken
            val invalid = TokenOutcome.Refused(OauthError.INVALID_CLIENT)
            val otherKey = RSAKeyGenerator(2048).keyID(SystemDelegationWorld.KID).generate()
            val other = world.backend(otherKey)
            world.exchange(subject, world.assertion(other, otherKey)) shouldBe SystemDelegationWorld.REFUSED
            world.exchange(subject, world.assertion(key = otherKey)) shouldBe invalid
            world.exchange(subject, world.base.assertion()) shouldBe invalid
            world.exchange(subject, clientId = other) shouldBe invalid
            withClue("a delegation backend is not a service") {
                world.token(TokenRequest.ClientCredentials(null, world.assertion(), SystemOauthWorld.RESOURCE, null, null)) shouldBe invalid
            }
            withClue("an assertion works once, whatever it was refused for") {
                val once = world.assertion()
                world.exchange("not-a-token", once) shouldBe SystemDelegationWorld.REFUSED
                world.exchange(subject, once) shouldBe invalid
            }
            world.exchange(subject, workspaceId = world.base.otherWorkspace) shouldBe SystemDelegationWorld.REFUSED
            world.exchange(subject, scope = "system") shouldBe TokenOutcome.Refused(OauthError.INVALID_SCOPE)
            world.exchange(subject, clientId = world.backend, workspaceId = world.base.workspace).shouldBeInstanceOf<TokenOutcome.Issued>()
        }
    }

    @Test
    fun `no application ends a member's confirmation by revoking its token`() {
        SystemDelegationWorld().use { world ->
            val subject = world.subject().subjectToken
            val delegated = world.exchange(subject).shouldBeInstanceOf<TokenOutcome.Issued>().accessToken
            val refused = RevokeOutcome.Refused(OauthError.UNSUPPORTED_TOKEN_TYPE)
            world.base.replicaA.backend
                .revoke(RevokeRequest(subject, world.base.browser, null), "corr") shouldBe refused
            val asBackend = world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke)
            world.base.replicaA.backend
                .revoke(RevokeRequest(delegated, null, asBackend), "corr") shouldBe refused
            withClue("to anyone else it is an unknown token") {
                world.base.replicaA.backend
                    .revoke(RevokeRequest(delegated, world.base.browser, null), "corr") shouldBe RevokeOutcome.Done
            }
            world.verify(delegated).shouldBeInstanceOf<SystemGrantVerdict.Active>()
        }
    }

    private fun AuthorizeOutcome.error(): OauthError? = (this as? AuthorizeOutcome.Return)?.error

    private companion object {
        const val PICKUP_PURPOSE = "system_delegation_pickup"

        /** One changed part of the confirmed operation at a time. */
        val OTHER_TARGETS: List<Pair<String, (SystemUseTarget) -> SystemUseTarget>> =
            listOf(
                "resource" to { it.copy(resourceId = UUID.randomUUID().toString()) },
                "resource version" to { it.copy(resourceVersion = 4) },
                "no resource version" to { it.copy(resourceVersion = null) },
                "channel" to { it.copy(channel = WriteChannel.MCP) },
                "operation" to { it.copy(operationId = "dashboard.other") },
                "no operation" to { it.copy(operationId = null) },
                "workspace" to { it.copy(workspaceId = UUID.randomUUID()) },
            )
        val OTHER_SELECTORS: List<Pair<String, (DelegationSelectors) -> DelegationSelectors>> =
            listOf(
                "workspace" to { it.copy(workspaceId = UUID.randomUUID()) },
                "backend" to { it.copy(backendId = UUID.randomUUID()) },
                "key" to { it.copy(kid = "another-key") },
                "resource" to { it.copy(resourceId = UUID.randomUUID()) },
                "operation" to { it.copy(operationId = "dashboard.other") },
                "version" to { it.copy(version = 4) },
                "channel" to { it.copy(channel = WriteChannel.MCP.wire) },
                "action" to { it.copy(action = SystemOauthWorld.READ) },
            )
    }
}
