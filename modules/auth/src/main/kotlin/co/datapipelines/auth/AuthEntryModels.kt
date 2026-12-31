package co.datapipelines.auth

import java.time.Instant
import java.util.UUID

/** One row of `public.auth_entry_approvals` (#1338, V79). Terminal rows are kept with their id and revision. */
data class AuthEntryApprovalRow(
    val approvalId: UUID,
    val side: String,
    val providerId: UUID,
    val providerRevision: Long,
    val kind: String,
    val origin: String?,
    val redirect: String,
    val state: String,
    val approvalRevision: Long,
    val actorUserId: UUID,
    val createdAt: Instant,
    val endedAt: Instant?,
) {
    val isActive: Boolean get() = state == STATE_ACTIVE

    companion object {
        const val STATE_ACTIVE = "ACTIVE"
        const val STATE_WITHDRAWN = "WITHDRAWN"
        const val SIDE_SYSTEM = "system"
        const val SIDE_BUSINESS = "business"
    }
}

/** The values of a new approval, written once and never changed except by withdrawal. */
data class AuthEntryApprovalDraft(
    val approvalId: UUID,
    val side: String,
    val providerId: UUID,
    val providerRevision: Long,
    val kind: String,
    val origin: String?,
    val redirect: String,
    val actorUserId: UUID,
)

/**
 * One System entry as the joined lookup reads it (#1338): the entry, its approval and its provider, in one statement.
 * The resolver classifies the row; nothing here decides.
 */
data class SystemEntryMatchRow(
    val entryId: UUID,
    val entryStatus: String,
    val entryRevision: Long,
    val clientId: UUID,
    val clientRevision: Long,
    val audience: String,
    val approvalId: UUID,
    val approvalRevision: Long,
    val approvalState: String,
    val approvalCurrentRevision: Long,
    val kind: String,
    val origin: String?,
    val redirect: String,
    val providerId: UUID,
    val providerRevision: Long,
    val providerCurrentTrustRevision: Long,
    val providerActive: Boolean,
    val providerSystemEnabled: Boolean,
    val providerMetadataExpired: Boolean,
    val evaluatedAt: Instant,
)
