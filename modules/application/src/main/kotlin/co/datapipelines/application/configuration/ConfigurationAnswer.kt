package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.JsonNodeFactory
import java.util.UUID

/** What the command service returns. A REST surface wraps [Given.payload] as `data`, and the host prints it as it is. */
sealed interface ConfigurationAnswer {
    class Given(
        val payload: JsonNode,
        /** The target the payload describes. [ConfigurationTag] gives its strong tag. */
        val head: ConfigurationHead,
    ) : ConfigurationAnswer

    class Refused(
        val refusal: ConfigurationRefusal,
    ) : ConfigurationAnswer
}

/**
 * One refusal with a closed code and reason. [key] is set only for a setting the catalog holds, and [head] only for a caller
 * that passed the authority check. Neither a value nor any other input text is ever part of it.
 */
class ConfigurationRefusal(
    val code: ConfigurationRefusalCode,
    val reason: ConfigurationReason,
    val correlationId: UUID,
    val key: String? = null,
    val head: ConfigurationHead? = null,
) {
    /** The `details` of an error envelope. */
    fun details(): JsonNode {
        val details = JsonNodeFactory.instance.objectNode().put("reason", reason.wire)
        val fields = details.putArray("fields")
        key?.let { fields.addObject().put("key", it).put("reason", reason.wire) }
        return details
    }
}

/** The outcomes a surface maps. [status] is null for [DENIED], which uses the existing answer of the surface's own login. */
enum class ConfigurationRefusalCode(
    override val wire: String,
    val status: Int?,
) : CatalogToken {
    DENIED("denied", status = null),
    PRECONDITION_REQUIRED("precondition_required", status = 428),
    INVALID("invalid", status = 400),
    REVISION_MISSING("revision_missing", status = 404),
    READ_ONLY("read_only", status = 403),
    STALE("stale", status = 412),
    COMMAND_CONFLICT("command_conflict", status = 409),
    INCOMPATIBLE("incompatible", status = 409),
    UNAVAILABLE("unavailable", status = 503),
}

/** The code of a refusal that the request or its candidate caused. A problem of the stored head is always unavailable. */
internal val ConfigurationReason.code: ConfigurationRefusalCode
    get() =
        when (this) {
            ConfigurationReason.DENIED -> ConfigurationRefusalCode.DENIED

            ConfigurationReason.PRECONDITION_REQUIRED -> ConfigurationRefusalCode.PRECONDITION_REQUIRED

            ConfigurationReason.REVISION_MISSING -> ConfigurationRefusalCode.REVISION_MISSING

            ConfigurationReason.READ_ONLY -> ConfigurationRefusalCode.READ_ONLY

            ConfigurationReason.STALE -> ConfigurationRefusalCode.STALE

            ConfigurationReason.COMMAND_CONFLICT -> ConfigurationRefusalCode.COMMAND_CONFLICT

            ConfigurationReason.INCOMPATIBLE, ConfigurationReason.READER_FLOOR_INCOMPATIBLE -> ConfigurationRefusalCode.INCOMPATIBLE

            in INPUT_REASONS -> ConfigurationRefusalCode.INVALID

            else -> ConfigurationRefusalCode.UNAVAILABLE
        }

/** The closed vocabulary of a failure row. */
internal val ConfigurationRefusal.auditReason: String
    get() =
        when (code) {
            ConfigurationRefusalCode.DENIED -> "denied"
            ConfigurationRefusalCode.STALE -> "stale"
            ConfigurationRefusalCode.COMMAND_CONFLICT -> "conflict"
            ConfigurationRefusalCode.INCOMPATIBLE -> "incompatible"
            ConfigurationRefusalCode.UNAVAILABLE -> if (reason == ConfigurationReason.AUDIT_FAILED) "audit_failed" else "unavailable"
            else -> "invalid"
        }

private val INPUT_REASONS =
    setOf(
        ConfigurationReason.MALFORMED_TAG,
        ConfigurationReason.MALFORMED_OPERATION_ID,
        ConfigurationReason.MALFORMED_PROPOSAL,
        ConfigurationReason.MALFORMED_CURSOR,
        ConfigurationReason.LIMIT_OUT_OF_RANGE,
        ConfigurationReason.EMPTY_BATCH,
        ConfigurationReason.DUPLICATE_KEY,
        ConfigurationReason.UNKNOWN_KEY,
        ConfigurationReason.NO_CHANGE,
        ConfigurationReason.KEY_ABSENT_AT_REVISION,
        ConfigurationReason.INVALID_VALUE,
        ConfigurationReason.MISSING_MANAGED_VALUE,
        ConfigurationReason.CROSS_FIELD,
        ConfigurationReason.ADAPTER_REJECTED,
        ConfigurationReason.BIND_FAILED,
    )
