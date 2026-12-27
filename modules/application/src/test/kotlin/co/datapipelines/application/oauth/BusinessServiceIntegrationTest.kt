package co.datapipelines.application.oauth

import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.transition.StoredOauthClosures
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.RevokeOutcome
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.authorization.BusinessBearerMode
import co.datapipelines.authorization.BusinessGrantVerdict
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ClientSideVerdict
import co.datapipelines.authorization.TenantAccessVerdict
import com.nimbusds.jwt.SignedJWT
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/** `client_credentials`, use and revocation of a Business service over the shipped registry and two replicas (#1239 §A.2/§A.4). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessServiceIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a service proves its key, is its own subject and verifies on another replica`() {
        val world = BusinessOauthWorld(rig)
        val issued = world.token().shouldBeInstanceOf<TokenOutcome.Issued>()
        issued.scope shouldBe "business"
        val claims = SignedJWT.parse(issued.accessToken).jwtClaimsSet
        claims.subject shouldBe world.servicePrincipal.toString()
        claims.getStringClaim("principal_type") shouldBe "service"
        (claims.getClaim("sid") == null && claims.getClaim("actor") == null && claims.getClaim("tenant_id") == null) shouldBe true
        val grant = world.verify(issued.accessToken).shouldBeInstanceOf<BusinessGrantVerdict.Active>().grant
        grant.subjectKind shouldBe BusinessPrincipalKind.SERVICE
        grant.selection.assignmentId shouldBe world.assignment
        grant.selection.roleId shouldBe world.role
        grant.selection.scope shouldBe BusinessScope.BUSINESS
        world.count("oauth_grants", "client_kid = 'service-key-1' AND principal_type = 'service' AND session_id IS NULL") shouldBe 1
        world.count("audit_events", "action = 'business.oauth_grant.issued' AND outcome = 'ALLOWED'") shouldBe 1
        world.verify(issued.accessToken, audience = "https://api.example.test/other").shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.replicaA.verifier
            .verify(issued.accessToken, BusinessOauthWorld.AUDIENCE, BusinessBearerMode.DELEGATED)
            .shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
    }

    @Test
    fun `more than one live assignment is never chosen for the client, and the scope may name the one`() {
        val world = BusinessOauthWorld(rig)
        val tenant = world.serviceTenant()
        world.token() shouldBe refused(OauthError.UNAUTHORIZED_CLIENT)
        val issued = world.token(world.serviceRequest(scope = "tenant")).shouldBeInstanceOf<TokenOutcome.Issued>()
        SignedJWT.parse(issued.accessToken).jwtClaimsSet.getStringClaim("tenant_id") shouldBe tenant.toString()
        world.token(world.serviceRequest(scope = "business")).shouldBeInstanceOf<TokenOutcome.Issued>()

        world.tenantAccess = { _, asked -> if (asked == tenant) TenantAccessVerdict.Denied("removed") else TenantAccessVerdict.Allowed(1) }
        world.token(world.serviceRequest(scope = "tenant")) shouldBe refused(OauthError.UNAUTHORIZED_CLIENT)
        world.verify(issued.accessToken) shouldBe BusinessGrantVerdict.Denied("removed")
        world.token().shouldBeInstanceOf<TokenOutcome.Issued>()

        world.tenantAccess = { _, _ -> TenantAccessVerdict.Unavailable("unknown") }
        world.token() shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
        world.verify(issued.accessToken) shouldBe BusinessGrantVerdict.Impaired("unknown")
    }

    @Test
    fun `only the exact key, client, resource and form are accepted, and an assertion works once`() {
        val world = BusinessOauthWorld(rig)
        val invalid = refused(OauthError.INVALID_CLIENT)
        listOf(
            world.assertion(audience = SystemOauthWorld.ENDPOINTS.revoke),
            world.assertion(key = SystemOauthWorld.STRANGER_KEY),
            world.assertion(clientId = UUID.randomUUID()),
            "not-a-jwt",
        ).forEach { world.token(world.serviceRequest(assertion = it)) shouldBe invalid }
        world.token(world.serviceRequest(clientId = UUID.randomUUID())) shouldBe invalid
        world.token(world.serviceRequest(resource = "https://api.example.test/other")) shouldBe refused(OauthError.INVALID_TARGET)
        world.token(world.serviceRequest(resource = SystemOauthWorld.RESOURCE)) shouldBe refused(OauthError.INVALID_TARGET)
        world.token(world.serviceRequest(scope = "workspace")) shouldBe refused(OauthError.INVALID_SCOPE)
        world.token(world.serviceRequest(workspaceId = UUID.randomUUID())) shouldBe refused(OauthError.INVALID_REQUEST)
        world.count("oauth_grants") shouldBe 0

        val used = world.assertion()
        world.token(world.serviceRequest(assertion = used)).shouldBeInstanceOf<TokenOutcome.Issued>()
        world.token(world.serviceRequest(assertion = used), world.replicaA) shouldBe invalid
        val denied = world.assertion()
        world.token(world.serviceRequest(assertion = denied, scope = "tenant")) shouldBe refused(OauthError.UNAUTHORIZED_CLIENT)
        world.token(world.serviceRequest(assertion = denied)) shouldBe invalid
        world.count("oauth_grants") shouldBe 1
    }

    @Test
    fun `every fact a bearer was minted under is read again at use`() {
        val changes =
            mapOf<String, (BusinessOauthWorld) -> Unit>(
                "original_pins_changed" to { it.sql("UPDATE role_generations SET per_role_generation = 9 WHERE role_id = '${it.role}'") },
                "client_key_retired" to {
                    it.sql("UPDATE service_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE client_id = '${it.service}'")
                },
                "service_mapping_moved" to { it.sql("UPDATE service_mappings SET revision = 7 WHERE client_id = '${it.service}'") },
                "token_not_proven after a restore" to { it.sql("UPDATE installation SET restore_epoch = 2") },
                "authorization_epoch_advanced" to { it.side.epoch = 2 },
                "token_not_proven once its key is quarantined" to {
                    it.sql(
                        "UPDATE oauth_signing_keys SET state = 'QUARANTINED', retired_at = now(), retire_cause = 'restored', " +
                            "private_key_sealed = NULL, encryption_key_version = NULL",
                    )
                },
                "claims_mismatch" to { it.sql("UPDATE oauth_grants SET role_code = 'other.role'") },
                "grant_ended" to { it.sql("UPDATE oauth_grants SET state = 'REVOKED', revoked_at = now(), revision = 2") },
            )
        assertSoftly {
            changes.forEach { (reason, change) ->
                val world = BusinessOauthWorld(rig)
                val bearer = world.serviceBearer()
                withClue(reason) {
                    world.verify(bearer).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
                    change(world)
                    world.verify(bearer) shouldBe BusinessGrantVerdict.Denied(reason.substringBefore(' '))
                }
            }
        }
    }

    @Test
    fun `a client ends its own grant and nobody else's`() {
        val world = BusinessOauthWorld(rig)
        val bearer = world.serviceBearer()
        val sibling = world.serviceBearer()
        val stranger = world.confidentialClient(world.servicePrincipal(), SystemOauthWorld.STRANGER_KEY)
        world.revoke(bearer, stranger, SystemOauthWorld.STRANGER_KEY) shouldBe RevokeOutcome.Done
        world.verify(bearer).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        repeat(2) { world.revoke(bearer) shouldBe RevokeOutcome.Done }
        world.verify(bearer).shouldBeInstanceOf<BusinessGrantVerdict.Denied>()
        world.verify(sibling).shouldBeInstanceOf<BusinessGrantVerdict.Active>()
        world.count("oauth_revocations", "state = 'SETTLED'") shouldBe 1
        val family = rig.text("SELECT id::text FROM business_auth.oauth_families WHERE state = 'CLOSED'").shouldNotBeNull()
        StoredOauthClosures.businessFamily(rig.bed.migrator, "service", family)
        world.replicaA.backend.revoke(RevokeRequest(sibling, world.service, null), "test") shouldBe
            RevokeOutcome.Refused(OauthError.INVALID_CLIENT)
    }

    @Test
    fun `a closed, inactive or disabled side mints and discloses nothing and leaves the assertion usable`() {
        val world = BusinessOauthWorld(rig)
        val bearer = world.serviceBearer()
        val waiting = world.assertion()
        world.side.verdict = ClientSideVerdict.Closed("held")
        world.token(world.serviceRequest(assertion = waiting)) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
        world.verify(bearer) shouldBe BusinessGrantVerdict.Impaired("held")
        world.side.verdict = ClientSideVerdict.Open
        world.sql("UPDATE installation SET service_state = 'DISABLED'")
        world.token(world.serviceRequest(assertion = waiting)) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
        world.verify(bearer) shouldBe BusinessGrantVerdict.Impaired("business_disabled")
        world.sql("UPDATE installation SET service_state = 'ENABLED'")
        val inactive = world.Replica(active = false)
        world.token(world.serviceRequest(assertion = waiting), inactive) shouldBe refused(OauthError.TEMPORARILY_UNAVAILABLE)
        world.token(world.serviceRequest(assertion = waiting)).shouldBeInstanceOf<TokenOutcome.Issued>()
        world.count("oauth_grants") shouldBe 2
    }

    private fun BusinessOauthWorld.sql(statement: String) {
        bed.migrator.execute(statement.replaceFirst(Regex("^UPDATE "), "UPDATE business_auth."))
    }

    private fun BusinessOauthWorld.verify(
        bearer: String,
        audience: String = BusinessOauthWorld.AUDIENCE,
    ): BusinessGrantVerdict = replicaA.verifier.verify(bearer, audience, BusinessBearerMode.ORDINARY)

    private fun BusinessOauthWorld.revoke(
        bearer: String,
        client: UUID = service,
        key: com.nimbusds.jose.jwk.RSAKey = SystemOauthWorld.KEY,
    ): RevokeOutcome =
        replicaA.backend.revoke(
            RevokeRequest(bearer, client, assertion(client, SystemOauthWorld.ENDPOINTS.revoke, key)),
            UUID.randomUUID().toString(),
        )

    private fun refused(error: OauthError) = TokenOutcome.Refused(error)
}
