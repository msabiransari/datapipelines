package co.datapipelines.locale

/** The base text direction of a supported language. [value] is the value of the HTML `dir` attribute. */
enum class TextDirection(
    val value: String,
) {
    LTR("ltr"),
    RTL("rtl"),
}
