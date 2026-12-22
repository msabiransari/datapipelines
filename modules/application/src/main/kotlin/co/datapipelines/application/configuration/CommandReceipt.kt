package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.node.JsonNodeFactory
import com.fasterxml.jackson.databind.node.ObjectNode

/** What one accepted command returned. A result in another generation is a rotation, which has a receipt of its own form. */
internal class CommandReceipt(
    private val command: CommandIdentity,
    private val result: ConfigurationHead,
    private val changedKeys: List<String>,
    private val savedAt: String,
) {
    /** The stored form, which is what a caller got the first time without `replayed`. */
    fun stored(): ObjectNode =
        if (result.generation == command.requestGeneration) {
            val receipt = JsonNodeFactory.instance.objectNode().put("operation_id", command.operationId.toString())
            receipt.put("generation", result.generation.toString()).put("revision", result.revision)
            receipt.putArray("changed_keys").also { keys -> changedKeys.forEach(keys::add) }
            receipt.put("saved_at", savedAt)
        } else {
            JsonNodeFactory.instance
                .objectNode()
                .put("operation_id", command.operationId.toString())
                .put("old_generation", command.requestGeneration.toString())
                .put("new_generation", result.generation.toString())
                .put("head_revision", result.revision)
        }

    fun payload(replayed: Boolean): ObjectNode = stored().put("replayed", replayed)

    companion object {
        /** Rebuilt from the identities the receipt row is keyed by and the two facts only its document holds. */
        fun of(
            command: CommandIdentity,
            stored: StoredCommand,
        ): CommandReceipt =
            CommandReceipt(
                command,
                stored.result,
                stored.receipt.path("changed_keys").map { it.textValue() },
                stored.receipt.path("saved_at").asText(),
            )
    }
}
