package co.datapipelines.authorization

/** Exact version of a registered operation, resource, or policy. */
data class VersionPin(
    val id: String,
    val version: Int,
)

/** Original wire template, including any aliases declared by its registration. */
data class OperationRoute(
    val method: String,
    val template: String,
    val aliases: List<String> = emptyList(),
)

/** Resource audience and its workspace binding, independent of the caller's authority scope. */
data class ResourceContract(
    val pin: VersionPin,
    val audience: String,
    val workspaceId: String?,
)

/** Authority scope and independent caller and channel requirements of a single action. */
data class PolicyContract(
    val kind: String,
    val pin: VersionPin,
    val action: String,
    val scope: String,
    val workspaceId: String?,
    val callerKinds: Set<String>,
    val channels: Set<String>,
)

/** Built-in purpose, pre-role classification, and any versioned private dependency. */
data class OperationPurpose(
    val name: String,
    val preRole: String,
    val internalEdge: String,
    val parent: VersionPin?,
)

/** The authorization part of an offline operation descriptor. */
data class OperationContract(
    val pin: VersionPin,
    val route: OperationRoute,
    val resource: ResourceContract,
    val policy: PolicyContract,
    val purpose: OperationPurpose,
    val access: String,
)

/** A safe diagnostic references a structural field plus a closed code. */
data class ContractViolation(
    val pointer: String,
    val code: String,
)

/** Version numbers shared by the offline catalog and the writer fixtures. */
object ContractVersion {
    const val CATALOG = 1
    const val WRITER = 1
}
