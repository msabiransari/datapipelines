package co.datapipelines.pages

import java.math.BigDecimal

/** The scalar types a Pages field, parameter or result column can hold (behavior record §4 Field). */
enum class PagesType(
    val wire: String,
) {
    BOOLEAN("BOOLEAN"),
    INTEGER("INTEGER"),
    BIGINTEGER("BIGINTEGER"),
    DECIMAL("DECIMAL"),
    BIGDECIMAL("BIGDECIMAL"),
    STRING("STRING"),
    DATE("DATE"),
    TIME("TIME"),
    TIMESTAMP("TIMESTAMP"),
    ;

    /** True for a type whose values are ordered for a paging key (behavior record §4, tuple comparison). */
    val comparable: Boolean get() = this != BOOLEAN

    companion object {
        /** The type stored as [wire], or null for any other name (BINARY is not displayable, so not here). */
        fun fromWire(wire: String): PagesType? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * A value in its DP wire form, typed: what a saved sample row or a projected live row carries. BIGINTEGER,
 * BIGDECIMAL, STRING and the temporal types travel as [Text].
 */
sealed interface PagesValue {
    /** A BOOLEAN. */
    data class Bool(
        val value: Boolean,
    ) : PagesValue

    /** An INTEGER. */
    data class Integral(
        val value: Long,
    ) : PagesValue

    /** A DECIMAL without a scale. */
    data class Approximate(
        val value: Double,
    ) : PagesValue

    /** A DECIMAL with a scale. */
    data class Exact(
        val value: BigDecimal,
    ) : PagesValue

    /** A value of any type that travels as a string. */
    data class Text(
        val value: String,
    ) : PagesValue
}

/** A display other than the type's ordinary one (behavior record §4 Display). */
sealed interface PagesDisplay {
    /** One of the Locale presets: `identifier`, `date-medium`, `time-medium` or `datetime-medium`. */
    data class Preset(
        val wire: String,
    ) : PagesDisplay

    /** An amount in the deployment's domestic currency: needs `datapipelines.org.currency.code` to be shown. */
    data object LocalMoney : PagesDisplay

    /** An amount in the fixed ISO 4217 currency [code]. */
    data class FixedMoney(
        val code: String,
    ) : PagesDisplay

    /** An amount whose currency code the row holds in the projected STRING sibling [field]. */
    data class RowMoney(
        val field: String,
    ) : PagesDisplay
}

/** The one free-text control a STRING field may ask for. */
enum class PagesControl(
    val wire: String,
) {
    MULTILINE("multiline"),
}

/**
 * One field of a shape: identity, type and display (behavior record §4 Field). Bounds are typed values of [type];
 * [maxLength] counts code points.
 */
data class PagesField(
    val id: String,
    val label: String,
    val type: PagesType,
    val nullable: Boolean,
    val precision: Int? = null,
    val scale: Int? = null,
    val min: PagesValue? = null,
    val max: PagesValue? = null,
    val maxLength: Int? = null,
    val choices: List<String>? = null,
    val control: PagesControl? = null,
    val display: PagesDisplay? = null,
    val displayScale: Int? = null,
)
