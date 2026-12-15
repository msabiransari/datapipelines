package co.datapipelines.authorization

/** The versioned operation's identity and explicit policy binding. */
data class OperationRegistration(
    val id: String,
    val policyId: String?,
)

/** Checks that every operation has a policy before registration. */
fun operationsWithoutPolicy(operations: List<OperationRegistration>): List<String> =
    operations.filter { it.policyId.isNullOrBlank() }.map(OperationRegistration::id)
