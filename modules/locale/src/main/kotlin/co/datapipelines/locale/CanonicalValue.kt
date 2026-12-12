package co.datapipelines.locale

import java.math.BigDecimal

/** A value in the form the wire carries it (type-system.md §3.5): what `JsonEncoder.encode` returns, typed. */
sealed interface CanonicalValue {
    /** A BOOLEAN. */
    data class Bool(
        val value: Boolean,
    ) : CanonicalValue

    /** An INTEGER. */
    data class Integral(
        val value: Long,
    ) : CanonicalValue

    /** A DECIMAL without a scale. */
    data class Approximate(
        val value: Double,
    ) : CanonicalValue

    /** A DECIMAL with a scale. */
    data class Exact(
        val value: BigDecimal,
    ) : CanonicalValue

    /** A value of any type that travels as a string. */
    data class Text(
        val value: String,
    ) : CanonicalValue

    companion object {
        /** [encoded] is a result of `JsonEncoder.encode`. Anything else raises [PresentationCallError]. */
        fun ofWire(encoded: Any?): CanonicalValue? =
            when (encoded) {
                null -> null
                is Boolean -> Bool(encoded)
                is Int -> Integral(encoded.toLong())
                is Long -> Integral(encoded)
                is Double -> Approximate(encoded)
                is BigDecimal -> Exact(encoded)
                is String -> Text(encoded)
                else -> throw PresentationCallError("A ${encoded.javaClass.name} is not a wire value")
            }
    }
}
