package co.datapipelines.application.registry

import co.datapipelines.auth.AuthEntryApprovalRow
import co.datapipelines.auth.AuthEntryRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.SystemEntryMatchRow
import co.datapipelines.auth.business.BusinessEntryMatchRow
import co.datapipelines.auth.business.BusinessEntryRepository
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryPins
import co.datapipelines.authorization.EntryRegistry
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.RegistrySide
import co.datapipelines.authorization.ResolvedEntry
import co.datapipelines.authorization.SystemEntryClientReader
import co.datapipelines.authorization.VerifiedEntryRequest
import co.datapipelines.authorization.WriteFenceTargets
import org.springframework.dao.DataAccessException

/**
 * Primary-PostgreSQL implementation of [EntryRegistry] on both sides (#1338, implementation §2.4).
 *
 * The public reader is always installed. [business] is present only in Business mode; without it a Business request is
 * denied and no optional-schema statement runs. [systemClients] is #1239's reader; without it a System request is
 * unavailable and no client table is queried.
 *
 * Each resolve and recheck makes one joined lookup on primary, independent of how many sibling entries exist. An entry
 * resolves only while its approval is active under the provider's current trust revision and every field it names is
 * still registered; its physical row reading ACTIVE is not enough.
 */
class JdbcEntryRegistry(
    private val system: AuthEntryRepository,
    private val business: BusinessEntryRepository?,
    private val systemClients: SystemEntryClientReader? = null,
) : EntryRegistry {
    override fun resolveEntry(request: VerifiedEntryRequest): EntryResolution {
        val origin =
            when (request.kind) {
                EntryKind.BROWSER -> EntryInputRules.canonicalOrigin(request.trustedOrigin) ?: return denied(ORIGIN_INVALID)
                EntryKind.NATIVE -> null
            }
        if (!EntryInputRules.isExactReturn(request.kind, request.redirect)) return denied(REDIRECT_INVALID)
        return guarded {
            when (request.side) {
                RegistrySide.SYSTEM -> resolveSystem(request, origin)
                RegistrySide.BUSINESS -> resolveBusiness(request, origin)
            }
        }
    }

    override fun recheck(pins: EntryPins): EntryResolution =
        guarded {
            when (pins.side) {
                RegistrySide.SYSTEM -> recheckSystem(pins)
                RegistrySide.BUSINESS -> recheckBusiness(pins)
            }
        }

    // ------------------------------------------------------------------ Business

    private fun resolveBusiness(
        request: VerifiedEntryRequest,
        origin: String?,
    ): EntryResolution {
        val repo = business ?: return denied(BUSINESS_READER_MISSING)
        val rows =
            repo.matchEntries(
                clientId = request.clientId,
                providerId = request.providerId,
                audience = request.audience.trim(),
                kind = request.kind.wire,
                origin = origin,
                redirect = request.redirect,
                fixedTenantId = request.tenant.tenantId,
            )
        return choose(rows, ::businessRefusal, ::businessResolved)
    }

    private fun recheckBusiness(pins: EntryPins): EntryResolution {
        val repo = business ?: return denied(BUSINESS_READER_MISSING)
        val row = repo.findMatch(pins.entryId) ?: return denied(ENTRY_NOT_APPROVED)
        val resolved = businessRefusal(row)?.let { return it } ?: businessResolved(row)
        return pinDrift(pins, resolved.entry.pins)?.let(::denied) ?: resolved
    }

    @Suppress("CyclomaticComplexMethod")
    private fun businessRefusal(row: BusinessEntryMatchRow): EntryResolution? {
        val e = row.entry
        val reason =
            when {
                row.serviceState != ENABLED -> return EntryResolution.Unavailable(BUSINESS_DISABLED)

                !row.installationCurrent -> INSTALLATION_MISMATCH

                !e.isActive -> ENTRY_ENDED

                row.approvalState != AuthEntryApprovalRow.STATE_ACTIVE ||
                    row.approvalCurrentRevision != e.approvalRevision -> APPROVAL_WITHDRAWN

                !row.providerActive -> PROVIDER_INACTIVE

                row.providerCurrentTrustRevision != e.providerRevision -> TRUST_SUPERSEDED

                row.providerProtocol != AuthProviderRow.PROTOCOL_OIDC || row.providerMetadataExpired -> PROVIDER_INELIGIBLE

                !row.clientActive -> CLIENT_DISABLED

                e.clientKind == EntryKind.BROWSER.wire && EntryInputRules.canonicalOrigin(
                    row.clientBrowserOrigin,
                ) != row.origin -> ORIGIN_CHANGED

                !row.redirectActive -> REDIRECT_INACTIVE

                !row.audienceActive -> AUDIENCE_INACTIVE

                !row.bindingActive -> BINDING_INACTIVE

                row.tenantActive == false -> TENANT_INACTIVE

                else -> null
            }
        return reason?.let(::denied)
    }

    /**
     * The client and binding revisions are the ones the entry was bound under, never the current ones: a later rename,
     * default audience, extra redirect or label moves those and ends nothing. [businessRefusal] reads the live rows.
     */
    private fun businessResolved(row: BusinessEntryMatchRow): EntryResolution.Resolved {
        val e = row.entry
        val pins =
            EntryPins(
                side = RegistrySide.BUSINESS,
                entryId = e.entryId,
                entryRevision = e.entryRevision,
                approvalId = e.approvalId,
                approvalRevision = row.approvalCurrentRevision,
                providerId = e.providerId,
                providerRevision = row.providerCurrentTrustRevision,
                clientId = e.clientId,
                clientRevision = e.clientRevision,
                providerBindingId = e.providerBindingId,
                providerBindingRevision = e.providerBindingRevision,
            )
        return EntryResolution.Resolved(
            ResolvedEntry(
                pins = pins,
                kind = EntryKind.fromWire(e.clientKind),
                origin = row.origin,
                redirect = row.redirect,
                audience = e.audience,
                appKey = e.appKey,
                installationId = e.installationId,
                fixedTenantId = e.fixedTenantId,
                fenceTargets = fencesOf(BUSINESS_NAMESPACE, pins),
                evaluatedAt = row.evaluatedAt,
            ),
        )
    }

    // ------------------------------------------------------------------ System

    private fun resolveSystem(
        request: VerifiedEntryRequest,
        origin: String?,
    ): EntryResolution {
        val reader = systemClients ?: return EntryResolution.Unavailable(SYSTEM_READER_MISSING)
        if (request.tenant.tenantId != null) return denied(TENANT_NOT_ALLOWED)
        val rows =
            system.matchSystemEntries(
                clientId = request.clientId,
                providerId = request.providerId,
                audience = request.audience.trim(),
                kind = request.kind.wire,
                origin = origin,
                redirect = request.redirect,
            )
        return choose(rows, { systemRefusal(it, reader) }, ::systemResolved)
    }

    private fun recheckSystem(pins: EntryPins): EntryResolution {
        val reader = systemClients ?: return EntryResolution.Unavailable(SYSTEM_READER_MISSING)
        val row = system.findSystemEntry(pins.entryId) ?: return denied(ENTRY_NOT_APPROVED)
        val resolved = systemRefusal(row, reader)?.let { return it } ?: systemResolved(row)
        return pinDrift(pins, resolved.entry.pins)?.let(::denied) ?: resolved
    }

    private fun systemRefusal(
        row: SystemEntryMatchRow,
        reader: SystemEntryClientReader,
    ): EntryResolution? {
        val reason =
            when {
                row.entryStatus != ACTIVE -> ENTRY_ENDED

                row.approvalState != AuthEntryApprovalRow.STATE_ACTIVE ||
                    row.approvalCurrentRevision != row.approvalRevision -> APPROVAL_WITHDRAWN

                !row.providerActive || !row.providerSystemEnabled -> PROVIDER_INACTIVE

                row.providerCurrentTrustRevision != row.providerRevision -> TRUST_SUPERSEDED

                row.providerMetadataExpired -> PROVIDER_INELIGIBLE

                else -> registrationRefusal(row, reader)
            }
        return reason?.let(::denied)
    }

    /** Positive primary evidence of the exact registration incarnation the entry pins (#1239's reader). */
    private fun registrationRefusal(
        row: SystemEntryMatchRow,
        reader: SystemEntryClientReader,
    ): String? {
        val registration = reader.registration(row.clientId)
        return when {
            registration == null || !registration.active -> CLIENT_DISABLED
            registration.incarnation != row.clientRevision -> REGISTRATION_REPLACED
            registration.kind.wire != row.kind -> ENTRY_NOT_APPROVED
            registration.origin != row.origin -> ORIGIN_CHANGED
            row.redirect !in registration.redirects -> REDIRECT_INACTIVE
            row.audience !in registration.audiences -> AUDIENCE_INACTIVE
            else -> null
        }
    }

    private fun systemResolved(row: SystemEntryMatchRow): EntryResolution.Resolved {
        val pins =
            EntryPins(
                side = RegistrySide.SYSTEM,
                entryId = row.entryId,
                entryRevision = row.entryRevision,
                approvalId = row.approvalId,
                approvalRevision = row.approvalCurrentRevision,
                providerId = row.providerId,
                providerRevision = row.providerCurrentTrustRevision,
                clientId = row.clientId,
                clientRevision = row.clientRevision,
            )
        return EntryResolution.Resolved(
            ResolvedEntry(
                pins = pins,
                kind = EntryKind.fromWire(row.kind),
                origin = row.origin,
                redirect = row.redirect,
                audience = row.audience,
                appKey = null,
                installationId = null,
                fixedTenantId = null,
                fenceTargets = fencesOf(SYSTEM_NAMESPACE, pins),
                evaluatedAt = row.evaluatedAt,
            ),
        )
    }

    // ------------------------------------------------------------------ shared

    /** Exactly one row resolves; none answers the first row's refusal, two answer ambiguity. */
    private fun <R> choose(
        rows: List<R>,
        refusal: (R) -> EntryResolution?,
        resolved: (R) -> EntryResolution.Resolved,
    ): EntryResolution {
        val verdicts = rows.map { it to refusal(it) }
        val live = verdicts.filter { it.second == null }.map { it.first }
        return when {
            live.size > 1 -> denied(ENTRY_AMBIGUOUS)
            live.size == 1 -> resolved(live.single())
            else -> verdicts.firstOrNull()?.second ?: denied(ENTRY_NOT_APPROVED)
        }
    }

    /** Null when every pin of the earlier resolution still holds; otherwise the drift. */
    private fun pinDrift(
        expected: EntryPins,
        current: EntryPins,
    ): String? =
        when {
            expected.entryRevision != current.entryRevision -> ENTRY_CHANGED
            expected.approvalId != current.approvalId || expected.approvalRevision != current.approvalRevision -> APPROVAL_WITHDRAWN
            expected.providerId != current.providerId || expected.providerRevision != current.providerRevision -> TRUST_SUPERSEDED
            expected != current -> ENTRY_CHANGED
            else -> null
        }

    private fun fencesOf(
        namespace: String,
        pins: EntryPins,
    ) = setOf(
        WriteFenceTargets.upstreamAuthority(WriteFenceTargets.SHARED_NAMESPACE, pins.providerId.toString()),
        WriteFenceTargets.entryApproval(pins.approvalId.toString()),
        WriteFenceTargets.entryBinding(namespace, pins.entryId.toString()),
    )

    private inline fun guarded(block: () -> EntryResolution): EntryResolution =
        try {
            block()
        } catch (_: DataAccessException) {
            EntryResolution.Unavailable(PRIMARY_UNAVAILABLE)
        }

    private fun denied(reason: String): EntryResolution.Denied = EntryResolution.Denied(BusinessError.DENIED, reason)

    companion object {
        const val SYSTEM_NAMESPACE = "system"
        const val BUSINESS_NAMESPACE = "business"
        private const val ACTIVE = "ACTIVE"
        private const val ENABLED = "ENABLED"
        const val PRIMARY_UNAVAILABLE = "primary_unavailable"
        const val BUSINESS_DISABLED = "business_disabled"
        const val BUSINESS_READER_MISSING = "business_entry_reader_unavailable"
        const val SYSTEM_READER_MISSING = "system_client_reader_unavailable"
        const val ENTRY_NOT_APPROVED = "entry_not_approved"
        const val ENTRY_AMBIGUOUS = "entry_ambiguous"
        const val ENTRY_ENDED = "entry_ended"
        const val ENTRY_CHANGED = "entry_changed"
        const val APPROVAL_WITHDRAWN = "entry_approval_withdrawn"
        const val TRUST_SUPERSEDED = "entry_trust_superseded"
        const val PROVIDER_INACTIVE = "provider_inactive"
        const val PROVIDER_INELIGIBLE = "provider_ineligible"
        const val CLIENT_DISABLED = "client_disabled"
        const val REGISTRATION_REPLACED = "registration_replaced"
        const val ORIGIN_INVALID = "entry_origin_invalid"
        const val ORIGIN_CHANGED = "entry_origin_changed"
        const val REDIRECT_INVALID = "entry_redirect_invalid"
        const val REDIRECT_INACTIVE = "entry_redirect_inactive"
        const val AUDIENCE_INACTIVE = "audience_not_approved"
        const val BINDING_INACTIVE = "provider_binding_inactive"
        const val TENANT_INACTIVE = "tenant_inactive"
        const val TENANT_NOT_ALLOWED = "entry_tenant_not_allowed"
        const val INSTALLATION_MISMATCH = "entry_installation_mismatch"
    }
}
