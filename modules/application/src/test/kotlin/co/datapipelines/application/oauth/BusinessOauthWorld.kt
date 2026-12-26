package co.datapipelines.application.oauth

import co.datapipelines.application.business.BusinessScenario
import co.datapipelines.application.registry.AdmissionCreateCmd
import co.datapipelines.application.registry.ClientCreateCmd
import co.datapipelines.application.registry.ClientProfileView
import co.datapipelines.application.registry.RegistryCommandOutcome
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.application.registry.ServiceCreateCmd
import co.datapipelines.application.registry.ServiceKeyPinCmd
import co.datapipelines.application.registry.TenantBindingCreateCmd
import co.datapipelines.application.transition.BusinessOauthActivationSpec
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.TokenOutcome
import co.datapipelines.auth.oauth.TokenRequest
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.TenantAccessState
import co.datapipelines.authorization.TenantAccessVerdict
import com.nimbusds.jose.jwk.RSAKey
import io.kotest.matchers.types.shouldBeInstanceOf
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/**
 * One Business installation on real PostgreSQL behind the shipped registry and administration, with one confidential client,
 * its service principal at Business scope and two replicas of the issuer. Only Recovery's clearance and the removed
 * tenants of #1254 are scripted.
 */
internal class BusinessOauthWorld(
    val rig: RegistryRig,
    active: Boolean = true,
) {
    val bed = rig.bed
    val biz: BusinessScenario = rig.biz
    val side = ScriptedSide()

    @Volatile var tenantAccess: (UUID, UUID) -> TenantAccessVerdict = { _, _ -> TenantAccessVerdict.Allowed(1) }
    val admin: UUID
    val operator: BusinessBrowserPrincipal
    val role: UUID
    val service: UUID
    val servicePrincipal: UUID
    val admission: UUID
    val assignment: UUID
    val replicaA: Replica
    val replicaB: Replica

    init {
        rig.reset()
        clear()
        admin = biz.bootstrapAdmin()
        operator = rig.callers.live(admin)
        biz.definer(admin)
        role = biz.standardRole(admin, biz.ordinaryPermission(admin))
        servicePrincipal = servicePrincipal()
        service = confidentialClient(servicePrincipal)
        admission = admit(service, servicePrincipal)
        bind(admission, null)
        assignment = assign(servicePrincipal, BusinessScope.BUSINESS)
        replicaA = Replica(active)
        replicaB = Replica(active)
    }

    inner class Replica(
        active: Boolean,
    ) {
        private val jdbc = NamedParameterJdbcTemplate(bed.dataSource)
        private val issuer = IssuerKeyReplica(jdbc, bed.transactionManager, OauthSide.BUSINESS)
        val spec =
            BusinessOauthSpec(
                endpoints = SystemOauthWorld.ENDPOINTS,
                jdbc = jdbc,
                transactionManager = bed.transactionManager,
                signingKeys = issuer.keys,
                metadata = bed.runtime,
                activation = if (active) activation() else null,
            )
        val backend = BusinessOauthRuntime(BusinessOauthFacade.parts(spec))
        val verifier = BusinessOauthFacade.grantVerifier(spec)
    }

    private fun activation() =
        bed.recovery.businessOauthActivation(
            BusinessOauthActivationSpec(
                sideAccess = side,
                clearance = side,
                tenantAccess = TenantAccessState { principal, tenant -> tenantAccess(principal, tenant) },
            ),
        )

    fun servicePrincipal(): UUID =
        UUID.randomUUID().also {
            biz.applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.SERVICE, ownerPrincipalId = admin), admin)
        }

    /** A confidential client that proves itself with [key] and acts as [principal]. */
    fun confidentialClient(
        principal: UUID,
        key: RSAKey = SystemOauthWorld.KEY,
    ): UUID {
        val client =
            rig.business
                .createClient(
                    operator,
                    ClientCreateCmd(
                        "svc-${UUID.randomUUID().toString().take(SLUG)}",
                        "Service",
                        "confidential",
                        audiences = listOf(AUDIENCE),
                    ),
                ).shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client.id
        val pin =
            ServiceKeyPinCmd(
                kid = key.keyID,
                keySource = "public_jwk",
                ownerPrincipalId = admin,
                validFrom = biz.now().minusSeconds(MINUTE),
                validUntil = biz.now().plusSeconds(HOUR),
                publicKeyJwkJson = key.toPublicJWK().toJSONString(),
            )
        rig.business
            .createService(operator, ServiceCreateCmd(client, principal, initialKey = pin))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        return client
    }

    fun admit(
        client: UUID,
        principal: UUID,
    ): UUID =
        rig.business
            .createAdmission(operator, AdmissionCreateCmd(client, principal, AUDIENCE))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
            .value.id

    /** Opens [admission] for one tenant, or for the Business scope when [tenant] is null. */
    fun bind(
        admission: UUID,
        tenant: UUID?,
    ) {
        rig.business
            .createTenantBinding(operator, TenantBindingCreateCmd(admission, if (tenant == null) "business" else "tenant", tenant))
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
    }

    fun assign(
        principal: UUID,
        scope: BusinessScope,
    ): UUID = biz.granted(admin, biz.grant(principal, role, scope), approved = false)

    /** A tenant the service belongs to, with its admission scope and its own assignment. */
    fun serviceTenant(): UUID {
        if (!multiTenant) biz.multiTenant(admin)
        multiTenant = true
        val tenant = biz.tenant(admin)
        biz.member(admin, tenant, servicePrincipal)
        bind(admission, tenant)
        assign(servicePrincipal, BusinessScope.tenant(tenant))
        return tenant
    }

    private var multiTenant = false

    fun assertion(
        clientId: UUID = service,
        audience: String = SystemOauthWorld.ENDPOINTS.token,
        key: RSAKey = SystemOauthWorld.KEY,
    ): String = ClientAssertionFixture.signed(clientId, audience, key)

    fun serviceRequest(
        assertion: String = assertion(),
        resource: String = AUDIENCE,
        scope: String? = null,
        workspaceId: UUID? = null,
        clientId: UUID? = null,
    ) = TokenRequest.ClientCredentials(clientId, assertion, resource, scope, workspaceId)

    fun token(
        request: TokenRequest = serviceRequest(),
        replica: Replica = replicaB,
    ): TokenOutcome = replica.backend.token(request, UUID.randomUUID().toString())

    fun serviceBearer(): String = token().shouldBeInstanceOf<TokenOutcome.Issued>().accessToken

    fun count(
        table: String,
        where: String = "TRUE",
    ): Long = rig.count("business_auth.$table", where)

    private fun clear() {
        listOf(
            "oauth_write_provenance",
            "oauth_grants",
            "oauth_families",
            "oauth_revocations",
            "oauth_assertion_ids",
            "oauth_issuer_key_commands",
            "oauth_signing_keys",
        ).forEach { bed.migrator.execute("TRUNCATE business_auth.$it CASCADE") }
    }

    companion object {
        const val AUDIENCE = "https://api.example.test/school"
        private const val SLUG = 8
        private const val MINUTE = 60L
        private const val HOUR = 3600L
    }
}
