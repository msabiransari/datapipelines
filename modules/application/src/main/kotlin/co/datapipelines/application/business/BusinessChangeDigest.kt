package co.datapipelines.application.business

import co.datapipelines.auth.business.BusinessDigestSupport
import co.datapipelines.authorization.BusinessAdminCommand
import java.lang.reflect.Modifier
import java.time.Instant
import java.util.UUID

/**
 * The digest of one administration command (#1292 §A.3): the request digest of its receipt, and the change digest an
 * approver approves.
 *
 * Every value is written with its type and length and every field by name, sets and maps in the order of their encoded
 * form, so two commands share a digest only when they are the same command, whatever text they carry and however a set
 * was built.
 */
object BusinessChangeDigest {
    fun of(command: BusinessAdminCommand): String {
        val out = StringBuilder()
        encode(command, out)
        return BusinessDigestSupport.sha256Hex(out.toString())
    }

    private fun encode(
        value: Any?,
        out: StringBuilder,
    ) {
        when (value) {
            null -> out.append("null;")
            is String -> scalar("text", value, out)
            is Enum<*> -> scalar("enum", value.name, out)
            is Boolean, is Int, is Long -> scalar("value", value.toString(), out)
            is UUID, is Instant -> scalar("value", value.toString(), out)
            is Set<*> -> elements("set", value.map(::encoded).sorted(), out)
            is Map<*, *> -> elements("map", value.map { encoded(it.key) + encoded(it.value) }.sorted(), out)
            else -> fields(value, out)
        }
    }

    private fun encoded(value: Any?): String = StringBuilder().also { encode(value, it) }.toString()

    private fun scalar(
        type: String,
        text: String,
        out: StringBuilder,
    ) {
        out
            .append(type)
            .append(':')
            .append(text.length)
            .append(':')
            .append(text)
            .append(';')
    }

    private fun elements(
        type: String,
        encoded: List<String>,
        out: StringBuilder,
    ) {
        out
            .append(type)
            .append(':')
            .append(encoded.size)
            .append('[')
        encoded.forEach(out::append)
        out.append("];")
    }

    /** A command or one of its value types; anything else would be a field nobody decided how to pin. */
    private fun fields(
        value: Any,
        out: StringBuilder,
    ) {
        val type = value.javaClass
        require(value is Pair<*, *> || type.name.startsWith(CONTRACT_PACKAGE)) { "No digest rule for ${type.name}" }
        val fields = type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) || it.isSynthetic }.sortedBy { it.name }
        out.append(type.simpleName).append('{')
        fields.forEach { field ->
            field.isAccessible = true
            out.append(field.name).append('=')
            encode(field.get(value), out)
        }
        out.append("};")
    }

    private const val CONTRACT_PACKAGE = "co.datapipelines.authorization."
}
