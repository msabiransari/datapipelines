package co.datapipelines.executor

import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.ColumnSchema
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.typesystem.LogicalType
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.cfg.JsonNodeFeature
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle
import java.util.Base64

internal object StoredRowIntegrity {
    private val reader =
        ExecutorJson.mapper
            .reader()
            .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES)
    private val integer = Regex("-?[0-9]+")
    private val decimal = Regex("-?[0-9]+(\\.[0-9]+)?")
    private val nonFiniteDoubles = setOf("NaN", "Infinity", "-Infinity")
    private val time = DateTimeFormatter.ofPattern("HH:mm:ss.SSSSSS").withResolverStyle(ResolverStyle.STRICT)
    private val timestamp = DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSSSSS'Z'").withResolverStyle(ResolverStyle.STRICT)

    fun decode(
        encoded: String,
        schema: List<ColumnSchema>,
    ): List<Any?> {
        val row: JsonNode =
            try {
                reader.readTree(encoded)
            } catch (_: JacksonException) {
                throw unreadable()
            }
        if (!row.isArray || row.size() != schema.size || schema.indices.any { !valid(row[it], schema[it]) }) throw unreadable()
        return row.map { ExecutorJson.mapper.treeToValue(it, Any::class.java) }
    }

    fun unreadable() =
        DatapipelinesException(
            code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
            message = "A stored result row could not be read; treat the result as unavailable.",
            details = mapOf("reason" to "content_unreadable"),
        )

    fun incomplete() = IncompleteResultException()

    @Suppress("CyclomaticComplexMethod") // one check per wire type
    private fun valid(
        cell: JsonNode,
        col: ColumnSchema,
    ): Boolean {
        if (cell.isNull) return true
        return when (col.type) {
            LogicalType.NULL -> false
            LogicalType.BOOLEAN -> cell.isBoolean
            LogicalType.INTEGER -> cell.isIntegralNumber && cell.canConvertToLong()
            LogicalType.DECIMAL -> cell.isNumber || (col.isApproximateNumeric && cell.textValue() in nonFiniteDoubles)
            LogicalType.BIGINTEGER -> cell.textValue()?.matches(integer) == true
            LogicalType.BIGDECIMAL -> cell.textValue()?.matches(decimal) == true
            LogicalType.STRING -> cell.isTextual
            LogicalType.BINARY -> cell.textValue()?.let(::base64) == true
            LogicalType.DATE -> cell.textValue()?.let { parses { LocalDate.parse(it, DateTimeFormatter.ISO_LOCAL_DATE) } } == true
            LogicalType.TIME -> cell.textValue()?.let { parses { LocalTime.parse(it, time) } } == true
            LogicalType.TIMESTAMP -> cell.textValue()?.let { parses { LocalDateTime.parse(it, timestamp) } } == true
        }
    }

    private fun base64(value: String): Boolean =
        try {
            Base64.getEncoder().encodeToString(Base64.getDecoder().decode(value)) == value
        } catch (_: IllegalArgumentException) {
            false
        }

    private inline fun parses(parser: () -> Any): Boolean =
        try {
            parser()
            true
        } catch (_: DateTimeParseException) {
            false
        }
}

/**
 * Rows of a stored result are missing. To a reader it is the same refusal as any damage; to a caller who found the
 * result already there it is a miss (#1289), because content that is not whole was never there for it.
 */
internal class IncompleteResultException :
    DatapipelinesException(
        code = PipelineErrorCodes.Result.STORAGE_UNAVAILABLE,
        message = "A stored result is not complete; treat the result as unavailable.",
        details = mapOf("reason" to "content_unreadable"),
    )
