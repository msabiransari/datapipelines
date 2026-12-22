package co.datapipelines.application.configuration

/** A refusal before it has a correlation ID. [stored] marks a fault of the stored targets, which no request can answer for. */
internal data class CommandProblem(
    val reason: ConfigurationReason,
    val key: String? = null,
    val stored: Boolean = false,
) {
    constructor(refused: ConfigurationOutcome.Refused, stored: Boolean = false) : this(refused.reason, refused.key, stored)

    fun answer(
        request: ConfigurationRequest,
        head: ConfigurationHead?,
    ): ConfigurationAnswer.Refused {
        val code = if (stored) ConfigurationRefusalCode.UNAVAILABLE else reason.code
        return ConfigurationAnswer.Refused(ConfigurationRefusal(code, reason, request.correlationId, key, head))
    }
}

/** The authority of this process and what it reports about storage. */
internal class CommandGate(
    private val access: ConfigurationAccess?,
    private val catalog: SettingsCatalog,
    private val storageFailure: (RuntimeException) -> Unit,
) {
    fun admits(
        request: ConfigurationRequest,
        operation: ConfigurationOperation,
    ): Boolean = access?.admits(request.caller, operation) == true

    /** What a thrown [failure] means to a caller. The exception itself may quote stored text, so it goes to the host only. */
    fun problem(
        failure: RuntimeException,
        otherwise: ConfigurationReason,
    ): CommandProblem {
        storageFailure(failure)
        return when (failure) {
            is ConfigurationAuditException -> {
                CommandProblem(ConfigurationReason.AUDIT_FAILED)
            }

            is ConfigurationHistoryException -> {
                CommandProblem(ConfigurationReason.VERSION_GAP, failure.key.takeIf { catalog.find(it) != null })
            }

            else -> {
                CommandProblem(otherwise)
            }
        }
    }

    fun report(failure: RuntimeException) = storageFailure(failure)
}
