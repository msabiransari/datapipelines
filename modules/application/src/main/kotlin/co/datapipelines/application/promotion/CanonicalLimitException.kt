package co.datapipelines.application.promotion

/**
 * One bound of [PromotionCanonicalJson] that a document passed (#1291 R3-D4). Typed, so that each peer answers with its own
 * coded refusal: the receiver a malformed step, the sender a refused press. [maximum] is the bound's configured value, or
 * `null` where the bound is a rule and not a number. The message never quotes the document.
 */
class CanonicalLimitException(
    val bound: Bound,
    val maximum: Int?,
    message: String,
) : IllegalArgumentException(message) {
    /** The bounds, each with the word a refusal's `limit` detail carries. */
    enum class Bound(
        val wire: String,
    ) {
        BYTES("max_request_bytes"),
        DEPTH("max_depth"),
        DIGITS("max_numeric_digits"),
        SURROGATE("unpaired_surrogate"),
        NODE("unsupported_node"),
    }
}
