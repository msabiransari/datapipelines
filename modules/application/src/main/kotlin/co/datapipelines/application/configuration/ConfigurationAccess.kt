package co.datapipelines.application.configuration

import java.util.UUID

/** Who asks. [actor] is what revisions, receipts and audit rows store, and what history shows. */
sealed interface ConfigurationCaller {
    val actor: String

    /** A person behind an interactive session, by the canonical text of the principal ID. */
    class Session(
        val principalId: UUID,
    ) : ConfigurationCaller {
        override val actor: String = principalId.toString()
    }

    /**
     * The operator of a host command. The prefix keeps the name apart from every principal ID and from every reserved `system:`
     * actor, whatever the operator types.
     */
    class Host(
        operator: String,
    ) : ConfigurationCaller {
        init {
            require(HostText.accepts(operator, HostText.MAX_OPERATOR)) { "invalid_operator" }
        }

        override val actor: String = "host:$operator"
    }
}

/** What a caller asks for. A [host] operation is never open to a session, and the others are never open to the host. */
enum class ConfigurationOperation(
    val host: Boolean,
) {
    CATALOG(false),
    VALUES(false),
    PREVIEW(false),
    SAVE(false),
    HISTORY(false),
    HISTORY_DETAIL(false),
    EXPORT(true),
    RESET(true),
    ROTATE(true),
}

/**
 * The authority of one process. It is sealed, so a process has the interactive one, the host one or none, and none denies every
 * call. It is asked under the state lock and again before an effect or a stored receipt is given out.
 */
sealed interface ConfigurationAccess {
    fun admits(
        caller: ConfigurationCaller,
        operation: ConfigurationOperation,
    ): Boolean
}

/** For the server. [isLiveAdministrator] reads now whether the principal is a super admin with a current second factor. */
class InteractiveConfigurationAccess(
    private val isLiveAdministrator: (UUID) -> Boolean,
) : ConfigurationAccess {
    override fun admits(
        caller: ConfigurationCaller,
        operation: ConfigurationOperation,
    ): Boolean = caller is ConfigurationCaller.Session && !operation.host && isLiveAdministrator(caller.principalId)
}

/** For the `dp-admin` process, whose caller already holds the host and the deployment's database login. */
data object HostConfigurationAccess : ConfigurationAccess {
    override fun admits(
        caller: ConfigurationCaller,
        operation: ConfigurationOperation,
    ): Boolean = caller is ConfigurationCaller.Host && operation.host
}

/** The limits of what an operator types, in Unicode code points. The text is inert: it is stored and compared, never interpreted. */
object HostText {
    const val MAX_OPERATOR = 128
    const val MAX_REASON = 512
    const val MAX_BACKUP_REFERENCE = 256

    fun accepts(
        text: String,
        limit: Int,
    ): Boolean = text.isNotBlank() && text.codePointCount(0, text.length) <= limit && isPrintable(text)

    /** False for a control character, a line or paragraph separator, and half of a surrogate pair, which no store can keep. */
    internal fun isPrintable(text: String): Boolean = text.codePoints().noneMatch { Character.getType(it).toByte() in UNPRINTABLE }

    private val UNPRINTABLE =
        setOf(Character.CONTROL, Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SURROGATE)
}

/** One call: who makes it, and the ID that ties a refusal to its failure row and to the log. */
class ConfigurationRequest(
    val caller: ConfigurationCaller,
    val correlationId: UUID,
)

/** What both host mutations state: the exact base, the identity a retry repeats and why the operator does it. */
class HostCommand(
    val base: ConfigurationHead,
    val operationId: UUID,
    val reason: String,
) {
    init {
        require(HostText.accepts(reason, HostText.MAX_REASON)) { "invalid_reason" }
    }
}
