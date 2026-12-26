package co.datapipelines.auth.business

import java.time.Instant
import java.util.UUID

/** One row of `business_auth.applications` (#1338, Business V4): a stable grouping that grants nothing. */
data class BusinessApplicationRow(
    val installationId: UUID,
    val appKey: UUID,
    val foundingClientId: UUID,
    val createdAt: Instant,
)

/** One row of `business_auth.client_entries` (#1338, Business V4). Ended rows keep their id, pins and history. */
data class BusinessClientEntryRow(
    val entryId: UUID,
    val installationId: UUID,
    val appKey: UUID,
    val clientId: UUID,
    val clientKind: String,
    val clientRevision: Long,
    val providerBindingId: UUID,
    val providerBindingRevision: Long,
    val approvalId: UUID,
    val approvalRevision: Long,
    val providerId: UUID,
    val providerRevision: Long,
    val audience: String,
    val fixedTenantId: UUID?,
    val status: String,
    val entryRevision: Long,
    val createdAt: Instant,
    val endedAt: Instant?,
) {
    val isActive: Boolean get() = status == STATUS_ACTIVE

    companion object {
        const val STATUS_ACTIVE = "ACTIVE"
        const val STATUS_ENDED = "ENDED"
    }
}

/** The values of a new Business entry binding. */
data class BusinessClientEntryDraft(
    val entryId: UUID,
    val installationId: UUID,
    val appKey: UUID,
    val clientId: UUID,
    val clientKind: String,
    val clientRevision: Long,
    val providerBindingId: UUID,
    val providerBindingRevision: Long,
    val approvalId: UUID,
    val approvalRevision: Long,
    val providerId: UUID,
    val providerRevision: Long,
    val audience: String,
    val fixedTenantId: UUID?,
)

/**
 * One Business entry as the joined lookup reads it (#1338): the entry with its approval, provider, client, provider
 * binding, exact redirect and resource rows, fixed tenant and installation, in one statement. Nothing here decides.
 */
data class BusinessEntryMatchRow(
    val entry: BusinessClientEntryRow,
    val approvalState: String,
    val approvalCurrentRevision: Long,
    val origin: String?,
    val redirect: String,
    val providerActive: Boolean,
    val providerProtocol: String,
    val providerCurrentTrustRevision: Long,
    val providerMetadataExpired: Boolean,
    val clientActive: Boolean,
    val clientBrowserOrigin: String?,
    val bindingActive: Boolean,
    val redirectActive: Boolean,
    val audienceActive: Boolean,
    val tenantActive: Boolean?,
    val serviceState: String,
    val installationCurrent: Boolean,
    val evaluatedAt: Instant,
)

/** What identifies the record of one entry end (#1338): its command, stored result, closed authority and own write fence. */
class BusinessEntryEndKey(
    val commandKind: String,
    val resultRef: String,
    val resultRevision: Long,
    val authorityNamespace: String,
    val authorityKind: String,
    val authorityId: String,
    val fenceKey: ByteArray,
)

/**
 * The recorded parts of one entry end (#1338). [receiptCount] counts every receipt that stores the end's result,
 * [matchesEnd] says the receipt and transition are that end's own, and [entryFenceClosed] that the transition holds the
 * entry's own fence closed at the epoch it recorded. No single part proves the closure.
 */
data class BusinessEntryClosureRow(
    val receiptState: String,
    val receiptCount: Long,
    val matchesEnd: Boolean,
    val transitionId: UUID,
    val transitionState: String,
    val entryFenceClosed: Boolean,
    val closedFenceEpochs: Map<String, Long>,
    val affectedDecisionIds: List<UUID>,
)
