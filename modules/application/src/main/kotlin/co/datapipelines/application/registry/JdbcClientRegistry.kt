package co.datapipelines.application.registry

import co.datapipelines.application.business.BusinessReductions
import co.datapipelines.auth.business.BusinessClientResolutionRow
import co.datapipelines.auth.business.BusinessProviderRegistryRepository
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessScopeKind
import co.datapipelines.authorization.ClientRegistry
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.FenceTarget
import co.datapipelines.authorization.RegistryRevisionVector
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedClientAdmission
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.ResolvedServiceKey
import co.datapipelines.authorization.ServiceKeySource
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteChannel
import co.datapipelines.authorization.WriteFenceTargets
import org.springframework.dao.DataAccessException
import java.util.UUID

/**
 * Primary-PostgreSQL implementation of [ClientRegistry] (#1293 §A.3 for #1239).
 *
 * Bypasses `AuthCache` and uses a strictly bounded query plan (at most 4 primary statements, independent of sibling
 * client/binding/admission counts, plus one joined entry lookup for an interactive client, #1338). Fails closed on
 * disabled, revoked, expired, unapproved, ownerless, or unavailable state. A shared provider alone never grants
 * client admission; sibling admissions for the same principal stay strictly isolated.
 */
class JdbcClientRegistry(
    private val repository: BusinessProviderRegistryRepository,
    private val entries: EntryRegistry? = null,
) : ClientRegistry {
    override fun resolve(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
    ): ClientResolution = resolveGuarded(clientId, audience, principalId, scope, entry = null)

    /**
     * An interactive admission through exactly [entry] (#1338): the admission budget of the four-argument form plus one
     * joined entry lookup. The entry must name this client, resource and side, and its provider binding, exact return and
     * tenant constraint must agree with the admission resolved here; otherwise nothing resolves.
     */
    override fun resolve(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
        entry: VerifiedEntryRequest,
    ): ClientResolution = resolveGuarded(clientId, audience, principalId, scope, entry)

    private fun resolveGuarded(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
        entry: VerifiedEntryRequest?,
    ): ClientResolution {
        val cleanAudience = audience.trim()
        if (cleanAudience.isEmpty()) {
            return ClientResolution.Denied(BusinessError.INVALID_INPUT, "audience_blank")
        }
        if (entry != null && !entryNames(entry, clientId, cleanAudience)) {
            return ClientResolution.Denied(BusinessError.DENIED, ENTRY_MISMATCH)
        }
        return try {
            resolveLive(clientId, cleanAudience, principalId, scope, entry)
        } catch (_: DataAccessException) {
            ClientResolution.Unavailable("primary_unavailable")
        }
    }

    private fun resolveLive(
        clientId: UUID,
        audience: String,
        principalId: UUID,
        scope: BusinessScope,
        entry: VerifiedEntryRequest?,
    ): ClientResolution {
        val snap =
            repository.resolveClientAdmissionSnapshot(
                clientId = clientId,
                audience = audience,
                principalId = principalId,
                scopeKind = scope.kind.wire,
                tenantId = scope.tenantId,
            )
        snapshotRefusal(snap, scope)?.let { return it }

        val client = requireNotNull(snap.client)
        val clientKind = BusinessClientKind.fromWire(client.kind)
        val approvedAudiences = repository.listActiveClientAudiences(client.id).mapTo(linkedSetOf()) { it.audience }
        if (audience !in approvedAudiences) {
            return ClientResolution.Denied(BusinessError.DENIED, "audience_not_approved")
        }
        val approvedRedirects = loadApprovedRedirects(client.id, clientKind)
        val serviceKeys = loadServiceKeys(client.id, clientKind, snap.evaluatedAt)
        val providerBindings = loadProviderBindings(client.id, clientKind, audience, snap.evaluatedAt)
        profileRefusal(clientKind, client.browserOrigin, approvedRedirects, providerBindings.keys, serviceKeys)?.let { return it }
        val admission = {
            buildResolvedAdmission(
                snap = snap,
                clientKind = clientKind,
                audience = audience,
                scope = scope,
                approvedAudiences = approvedAudiences,
                approvedRedirects = approvedRedirects,
                serviceKeys = serviceKeys,
                providerBindings = providerBindings,
            )
        }
        return when (val through = entryOf(clientKind, entry, scope, approvedRedirects, providerBindings)) {
            is EntryCheck.Refused -> {
                through.resolution
            }

            EntryCheck.Service -> {
                ClientResolution.Resolved(admission())
            }

            is EntryCheck.Through -> {
                val base = admission()
                ClientResolution.Resolved(base.copy(entry = through.entry, fenceTargets = base.fenceTargets + through.entry.fenceTargets))
            }
        }
    }

    /** Whether the verified selection names this Business client and resource at all. */
    private fun entryNames(
        entry: VerifiedEntryRequest,
        clientId: UUID,
        audience: String,
    ): Boolean = entry.side == RegistrySide.BUSINESS && entry.clientId == clientId && entry.audience.trim() == audience

    private sealed interface EntryCheck {
        data object Service : EntryCheck

        data class Through(
            val entry: ResolvedEntry,
        ) : EntryCheck

        data class Refused(
            val resolution: ClientResolution,
        ) : EntryCheck
    }

    /** A confidential client resolves without an entry; an interactive one only through exactly the verified entry. */
    private fun entryOf(
        clientKind: BusinessClientKind,
        entry: VerifiedEntryRequest?,
        scope: BusinessScope,
        approvedRedirects: Set<String>,
        providerBindings: Map<UUID, UUID>,
    ): EntryCheck =
        when {
            clientKind == BusinessClientKind.CONFIDENTIAL -> if (entry == null) EntryCheck.Service else refused(ENTRY_NOT_INTERACTIVE)
            entry == null -> refused(ClientRegistry.ENTRY_SELECTION_REQUIRED)
            else -> throughEntry(clientKind, entry, scope, approvedRedirects, providerBindings)
        }

    /** The one joined entry lookup, then the match of its tuple against this client's live profile. */
    private fun throughEntry(
        clientKind: BusinessClientKind,
        entry: VerifiedEntryRequest,
        scope: BusinessScope,
        approvedRedirects: Set<String>,
        providerBindings: Map<UUID, UUID>,
    ): EntryCheck {
        val registry = entries ?: return EntryCheck.Refused(ClientResolution.Unavailable(ClientRegistry.ENTRY_REGISTRY_UNAVAILABLE))
        return when (val outcome = registry.resolveEntry(entry)) {
            is EntryResolution.Denied -> EntryCheck.Refused(ClientResolution.Denied(outcome.error, outcome.reason))
            is EntryResolution.Unavailable -> EntryCheck.Refused(ClientResolution.Unavailable(outcome.reason))
            is EntryResolution.Resolved -> matched(clientKind, outcome.entry, scope, approvedRedirects, providerBindings)
        }
    }

    private fun matched(
        clientKind: BusinessClientKind,
        resolved: ResolvedEntry,
        scope: BusinessScope,
        approvedRedirects: Set<String>,
        providerBindings: Map<UUID, UUID>,
    ): EntryCheck {
        val fixed = resolved.fixedTenantId
        return when {
            resolved.kind.wire != clientKind.wire -> refused(ENTRY_MISMATCH)
            resolved.pins.providerBindingId !in providerBindings.keys -> refused(ENTRY_MISMATCH)
            resolved.redirect !in approvedRedirects -> refused(ENTRY_MISMATCH)
            fixed != null && (scope.kind != BusinessScopeKind.TENANT || scope.tenantId != fixed) -> refused(ENTRY_TENANT_MISMATCH)
            else -> EntryCheck.Through(resolved)
        }
    }

    private fun refused(reason: String): EntryCheck.Refused = EntryCheck.Refused(ClientResolution.Denied(BusinessError.DENIED, reason))

    private fun loadApprovedRedirects(
        clientId: UUID,
        clientKind: BusinessClientKind,
    ): Set<String> =
        if (clientKind == BusinessClientKind.CONFIDENTIAL) {
            emptySet()
        } else {
            repository.listActiveClientRedirects(clientId).mapTo(linkedSetOf()) { it.exactUri }
        }

    private fun loadServiceKeys(
        clientId: UUID,
        clientKind: BusinessClientKind,
        evaluatedAt: java.time.Instant,
    ): List<ResolvedServiceKey> =
        if (clientKind == BusinessClientKind.CONFIDENTIAL) {
            repository.listActiveServiceKeys(clientId, evaluatedAt).map { k ->
                ResolvedServiceKey(
                    id = k.id,
                    clientId = k.clientId,
                    kid = k.kid,
                    keySource = ServiceKeySource.fromWire(k.keySource),
                    publicKeyJwkJson = k.publicKeyJwkJson,
                    managedJwksUri = k.managedJwksUri,
                    ownerPrincipalId = k.ownerPrincipalId,
                    validFrom = k.validFrom,
                    validUntil = k.validUntil,
                    revision = k.revision,
                    managedJwksDigest = k.managedJwksDigest,
                )
            }
        } else {
            emptyList()
        }

    private fun loadProviderBindings(
        clientId: UUID,
        clientKind: BusinessClientKind,
        audience: String,
        evaluatedAt: java.time.Instant,
    ): Map<UUID, UUID> =
        if (clientKind == BusinessClientKind.CONFIDENTIAL) {
            emptyMap()
        } else {
            repository.findActiveProviderBindings(clientId, audience, evaluatedAt)
        }

    /** The write channels a client of [kind] may use. */
    private fun channelsOf(kind: BusinessClientKind): Set<WriteChannel> =
        when (kind) {
            BusinessClientKind.BROWSER -> setOf(WriteChannel.SCREEN)
            BusinessClientKind.NATIVE -> setOf(WriteChannel.SCREEN, WriteChannel.REST)
            BusinessClientKind.CONFIDENTIAL -> setOf(WriteChannel.REST, WriteChannel.JOB)
        }

    @Suppress("LongParameterList")
    private fun buildResolvedAdmission(
        snap: co.datapipelines.auth.business.BusinessClientResolutionRow,
        clientKind: BusinessClientKind,
        audience: String,
        scope: BusinessScope,
        approvedAudiences: Set<String>,
        approvedRedirects: Set<String>,
        serviceKeys: List<ResolvedServiceKey>,
        providerBindings: Map<UUID, UUID>,
    ): ResolvedClientAdmission {
        val client = requireNotNull(snap.client)
        val principal = requireNotNull(snap.principal)
        val admission = requireNotNull(snap.admission)
        val admissionScope = requireNotNull(snap.admissionScope)
        val ns = BusinessReductions.BUSINESS_NAMESPACE
        val fenceTargets =
            buildSet {
                add(WriteFenceTargets.client(ns, client.id.toString()))
                add(WriteFenceTargets.principal(ns, principal.id.toString()))
                add(WriteFenceTargets.clientAdmission(ns, client.id, principal.id, audience))
                add(WriteFenceTargets.clientAudience(ns, client.id, audience))
                add(WriteFenceTargets.admissionScope(ns, admission.id, scope))
                if (scope.kind == BusinessScopeKind.TENANT) {
                    add(WriteFenceTargets.membership(ns, principal.id, requireNotNull(scope.tenantId)))
                }
                serviceKeys.forEach { add(WriteFenceTargets.serviceKey(ns, client.id, it.kid)) }
            }
        return ResolvedClientAdmission(
            clientId = client.id,
            clientCode = client.code,
            clientKind = clientKind,
            displayName = client.displayName,
            pkceMethod = client.pkceMethod,
            tokenEndpointAuthMethod = client.tokenEndpointAuthMethod,
            browserOrigin = client.browserOrigin,
            audience = audience,
            approvedRedirects = approvedRedirects,
            approvedAudiences = approvedAudiences,
            principalId = principal.id,
            principalKind = BusinessPrincipalKind.fromWire(principal.kind),
            serviceOwnerPrincipalId = snap.serviceOwnerPrincipalId,
            serviceKeys = serviceKeys,
            providerBindingIds = providerBindings.keys,
            admissionId = admission.id,
            admissionScopeId = admissionScope.id,
            scope = scope,
            allowedChannels = channelsOf(clientKind),
            revisions =
                RegistryRevisionVector(
                    registryRevision = snap.registryRevision,
                    installationRevision = snap.installationRevision,
                    clientRevision = client.revision,
                    serviceMappingRevision = snap.serviceMappingRevision,
                    serviceKeyRevision = serviceKeys.maxOfOrNull { it.revision },
                    admissionRevision = admission.revision,
                    admissionScopeRevision = admissionScope.revision,
                ),
            fenceTargets = fenceTargets,
            evaluatedAt = snap.evaluatedAt,
            redirectFenceTargets = approvedRedirects.associateWith { redirectFenceOf(client.id, it) },
            providerBindingFenceTargets =
                providerBindings.mapValues { (_, provider) -> WriteFenceTargets.providerBinding(ns, provider, client.id, audience) },
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun snapshotRefusal(
        snap: BusinessClientResolutionRow,
        scope: BusinessScope,
    ): ClientResolution? {
        val client = snap.client
        val principal = snap.principal
        val admission = snap.admission
        val admissionScope = snap.admissionScope
        return when {
            snap.serviceState != "ENABLED" -> {
                ClientResolution.Unavailable("business_disabled")
            }

            client == null -> {
                ClientResolution.Denied(BusinessError.CONCEALED, "client_not_found")
            }

            client.state == "REVOKED" || client.revokedAt != null -> {
                ClientResolution.Denied(BusinessError.DENIED, "client_revoked")
            }

            !client.enabled || client.state != "ACTIVE" -> {
                ClientResolution.Denied(BusinessError.DENIED, "client_disabled")
            }

            !snap.audienceApproved -> {
                ClientResolution.Denied(BusinessError.DENIED, "audience_not_approved")
            }

            principal == null -> {
                ClientResolution.Denied(BusinessError.CONCEALED, "principal_not_found")
            }

            principal.status != "ACTIVE" -> {
                ClientResolution.Denied(BusinessError.DENIED, "principal_inactive")
            }

            client.kind == "confidential" && principal.kind != "service" -> {
                ClientResolution.Denied(BusinessError.DENIED, "confidential_client_requires_service_principal")
            }

            client.kind == "confidential" && snap.serviceMappingRevision == null -> {
                ClientResolution.Denied(BusinessError.DENIED, "service_mapping_missing")
            }

            client.kind == "confidential" && !snap.serviceOwnerActive -> {
                ClientResolution.Denied(BusinessError.DENIED, "service_owner_inactive")
            }

            client.kind != "confidential" && principal.kind != "human" -> {
                ClientResolution.Denied(BusinessError.DENIED, "public_client_requires_human_principal")
            }

            admission == null || admission.status != "ACTIVE" -> {
                ClientResolution.Denied(BusinessError.DENIED, "client_not_admitted")
            }

            admissionScope == null || admissionScope.state != "ACTIVE" -> {
                ClientResolution.Denied(BusinessError.DENIED, "admission_scope_not_active")
            }

            scope.kind == BusinessScopeKind.TENANT && !snap.tenantActive -> {
                ClientResolution.Denied(BusinessError.DENIED, "tenant_inactive")
            }

            scope.kind == BusinessScopeKind.TENANT && !snap.membershipCurrent -> {
                ClientResolution.Denied(BusinessError.DENIED, "membership_inactive")
            }

            else -> {
                null
            }
        }
    }

    private fun profileRefusal(
        kind: BusinessClientKind,
        browserOrigin: String?,
        approvedRedirects: Set<String>,
        providerBindingIds: Set<UUID>,
        serviceKeys: List<ResolvedServiceKey>,
    ): ClientResolution? =
        when (kind) {
            BusinessClientKind.BROWSER -> {
                when {
                    browserOrigin.isNullOrBlank() -> ClientResolution.Denied(BusinessError.DENIED, "browser_origin_required")
                    approvedRedirects.isEmpty() -> ClientResolution.Denied(BusinessError.DENIED, "client_redirect_required")
                    providerBindingIds.isEmpty() -> ClientResolution.Denied(BusinessError.DENIED, "provider_binding_required")
                    else -> null
                }
            }

            BusinessClientKind.NATIVE -> {
                when {
                    approvedRedirects.isEmpty() -> ClientResolution.Denied(BusinessError.DENIED, "client_redirect_required")
                    providerBindingIds.isEmpty() -> ClientResolution.Denied(BusinessError.DENIED, "provider_binding_required")
                    else -> null
                }
            }

            BusinessClientKind.CONFIDENTIAL -> {
                if (serviceKeys.isEmpty()) {
                    ClientResolution.Denied(BusinessError.DENIED, "active_service_key_required")
                } else {
                    null
                }
            }
        }

    internal companion object {
        const val ENTRY_MISMATCH = "entry_mismatch"
        const val ENTRY_NOT_INTERACTIVE = "entry_not_interactive"
        const val ENTRY_TENANT_MISMATCH = "entry_tenant_mismatch"

        /** The `clientRedirect` fence of one exact redirect URI (#1293 round 2, R2-D4). */
        fun redirectFenceOf(
            clientId: UUID,
            exactUri: String,
        ): FenceTarget =
            WriteFenceTargets.clientRedirect(BusinessReductions.BUSINESS_NAMESPACE, clientId, RegistryDigests.sha256Hex(exactUri))
    }
}
