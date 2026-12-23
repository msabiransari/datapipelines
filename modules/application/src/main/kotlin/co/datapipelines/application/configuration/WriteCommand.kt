package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode
import java.util.UUID

/** One save, repair or rotation as it arrived. A malformed one is refused only after the caller's authority was checked. */
internal sealed interface WriteCommand {
    class Malformed(
        val reason: ConfigurationReason,
    ) : WriteCommand

    class Ready(
        val base: ConfigurationHead,
        val operationId: UUID,
        val edits: List<ConfigurationEdit> = emptyList(),
        private val reason: String? = null,
        private val backupReference: String? = null,
    ) : WriteCommand {
        val identity = CommandIdentity(base.generation, operationId)

        /**
         * The accepted request without its operation ID and its actor, which the receipt row holds itself. It depends on nothing
         * but the request, so a retry is compared with it whatever the head has become.
         */
        fun document(kind: CommandKind): ObjectNode {
            val document = JsonNodeFactory.instance.objectNode().put("action", kind.wire)
            document.replace("base", ConfigurationPayloads.identified(base))
            reason?.let { document.put("reason", it) }
            backupReference?.let { document.put("backup_ref", it) }
            if (kind != CommandKind.ROTATE) document.replace("changes", ConfigurationProposal.normalized(edits))
            return document
        }
    }

    companion object {
        fun save(
            ifMatch: List<String>,
            operationId: String?,
            proposal: ByteArray,
        ): WriteCommand {
            val base =
                when (val tag = ConfigurationTag.parse(ifMatch)) {
                    is TagReading.Refused -> return Malformed(tag.reason)
                    is TagReading.Exact -> tag.base
                }
            val id = operationId?.let(ConfigurationTag::uuid) ?: return Malformed(ConfigurationReason.MALFORMED_OPERATION_ID)
            val edits = ConfigurationProposal.read(proposal) ?: return Malformed(ConfigurationReason.MALFORMED_PROPOSAL)
            return Ready(base, id, edits)
        }

        fun repair(
            command: HostCommand,
            proposal: ByteArray,
        ): WriteCommand {
            val edits = ConfigurationProposal.read(proposal) ?: return Malformed(ConfigurationReason.MALFORMED_PROPOSAL)
            return Ready(command.base, command.operationId, edits, command.reason)
        }

        /**
         * Whether two command documents ask for the same. PostgreSQL may respell a number, so numbers compare by magnitude
         * and never across their kind: `7.0` and `7e0` are not `7`. Two readings of one integer may differ in node width.
         */
        fun isSame(
            stored: JsonNode,
            asked: JsonNode,
        ): Boolean =
            stored.equals(
                { one, other ->
                    val same =
                        if (one.isNumber && other.isNumber) {
                            one.isIntegralNumber == other.isIntegralNumber && one.decimalValue().compareTo(other.decimalValue()) == 0
                        } else {
                            one == other
                        }
                    if (same) 0 else 1
                },
                asked,
            )
    }
}
