package co.datapipelines.auth.oauth

import java.util.UUID

/**
 * The public selectors of a delegation pickup (#1239 §A.2), syntactically valid and nothing more. They pick one confirmation
 * of the member who is signed in; none of them is a credential.
 */
data class DelegationSelectors(
    val workspaceId: UUID,
    val backendId: UUID,
    val kid: String,
    val resourceId: UUID,
    val operationId: String,
    val version: Int,
    val channel: String,
    val action: String,
)
