package co.datapipelines.locale

import co.datapipelines.typesystem.LogicalType

/**
 * One field of a consumer's shape: its type, and how it is displayed.
 *
 * [precision] and [scale] are the type's, under the schema's own rule that absence means something: a
 * [LogicalType.DECIMAL] without a scale is approximate, a [LogicalType.BIGDECIMAL] without one is unsized.
 *
 * [nullable] is the shape's own decision. A source column may not say (`ColumnSchema.nullable` is then absent),
 * so nothing here turns a column into a field.
 *
 * [display] null is the type's ordinary display. [displayScale] is the number of fraction digits shown, for a
 * decimal or an amount; null is the type's scale, the value's own, or the currency's.
 */
data class DisplayField(
    val type: LogicalType,
    val nullable: Boolean,
    val precision: Int? = null,
    val scale: Int? = null,
    val display: DisplayRule? = null,
    val displayScale: Int? = null,
) {
    /** The fraction digits of the type itself. Only a decimal has any; the schema may carry a scale for others. */
    internal val declaredScale: Int?
        get() = scale.takeIf { type == LogicalType.DECIMAL || type == LogicalType.BIGDECIMAL }
}

/** A display other than the type's ordinary one: a [DisplayPreset], or that of an amount of money. */
sealed interface DisplayRule

/**
 * The named displays. [wire] is the name a design stores: it is never renamed, and its display never becomes a
 * different one. The three temporal presets are the ordinary display of their types, spelled out.
 */
enum class DisplayPreset(
    val wire: String,
) : DisplayRule {
    /** A whole number that names something: its canonical text, never grouped. */
    IDENTIFIER("identifier"),

    DATE_MEDIUM("date-medium"),
    TIME_MEDIUM("time-medium"),
    DATETIME_MEDIUM("datetime-medium"),
    ;

    companion object {
        /** The preset stored as [wire]; any other name raises [InvalidPresentationField]. */
        fun fromWire(wire: String): DisplayPreset =
            entries.firstOrNull { it.wire == wire }
                ?: throw InvalidPresentationField("The presets are ${entries.map { it.wire }}")
    }
}

/** The currency of an amount of money, counted in major units. */
sealed interface MoneyDescriptor : DisplayRule {
    /** The deployment's own currency. */
    data object Local : MoneyDescriptor

    /** The currency [code], an ISO 4217 code in upper case. */
    data class Fixed(
        val code: String,
    ) : MoneyDescriptor

    /** The currency whose code the row holds in the STRING field named [field]. */
    data class Row(
        val field: String,
    ) : MoneyDescriptor
}
