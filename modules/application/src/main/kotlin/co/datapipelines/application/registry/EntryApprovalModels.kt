package co.datapipelines.application.registry

import java.util.UUID

/** `PUT` approve on one System provider (#1338): one exact pair, for one side, under the provider's current trust revision. */
data class EntryApproveCommand(
    val expectedProviderRevision: Long,
    val side: String,
    val kind: String,
    val origin: String?,
    val redirect: String,
    val idempotencyKey: String? = null,
    val correlationId: UUID = UUID.randomUUID(),
)

/** `PUT` withdraw on one System provider (#1338): one exact approval of that provider, at its expected revisions. */
data class EntryWithdrawCommand(
    val expectedProviderRevision: Long,
    val approvalId: UUID,
    val expectedApprovalRevision: Long,
    val reason: String,
    val idempotencyKey: String? = null,
    val correlationId: UUID = UUID.randomUUID(),
)

/**
 * One approval row as both the list and a settled command answer it (#1338). [state] is effective: an approval stored
 * `ACTIVE` reads `SUPERSEDED` once its provider's trust revision moved on, because no entry can use it any more.
 */
data class EntryApprovalView(
    val approvalId: UUID,
    val side: String,
    val kind: String,
    val origin: String?,
    val redirect: String,
    val providerRevision: Long,
    val approvalRevision: Long,
    val state: String,
)

/** One keyset page: at most 50 rows and the opaque cursor of the next page, if any. */
data class EntryPage<T>(
    val items: List<T>,
    val nextCursor: String?,
)

/** The effective states an approval or entry reads as (docs/enums.md). */
object EntryStates {
    const val ACTIVE = "ACTIVE"
    const val WITHDRAWN = "WITHDRAWN"
    const val SUPERSEDED = "SUPERSEDED"
    const val ENDED = "ENDED"
}

/**
 * `PUT` bind on one Business client (#1338): one exact System approval, provider binding and resource, with an optional
 * fixed tenant. [siblingEntryId] and [expectedSiblingRevision] are both null for a founding application and both set for
 * an authorized join or replacement.
 */
data class ClientEntryBindCommand(
    val expectedClientRevision: Long,
    val approvalId: UUID,
    val expectedApprovalRevision: Long,
    val providerBindingId: UUID,
    val audience: String,
    val fixedTenantId: UUID?,
    val siblingEntryId: UUID?,
    val expectedSiblingRevision: Long?,
    val idempotencyKey: String? = null,
)

/** `PUT` end on one Business client (#1338): one live entry of that client, at its expected revisions. */
data class ClientEntryEndCommand(
    val expectedClientRevision: Long,
    val entryId: UUID,
    val expectedEntryRevision: Long,
    val reason: String,
    val idempotencyKey: String? = null,
)

/** One Business entry row as the list and a settled command answer it (#1338); [state] is effective, as for approvals. */
data class ClientEntryView(
    val entryId: UUID,
    val entryRevision: Long,
    val state: String,
    val clientId: UUID,
    val clientRevision: Long,
    val approvalId: UUID,
    val approvalRevision: Long,
    val providerBindingId: UUID,
    val appKey: UUID,
    val audience: String,
    val fixedTenantId: UUID?,
)
