package co.datapipelines.typesystem

import java.util.Locale

/** Canonical language-region tags for which Datapipelines ships presentation support. */
object SupportedPresentationLocales {
    const val DEFAULT_TAG = "en-US"

    /** In pack registration order. */
    val tags: List<String> = java.util.List.of(DEFAULT_TAG, "ar-AE")

    private val LANGUAGE_REGION = Regex("[a-zA-Z]{2}-[a-zA-Z]{2}")

    /** Returns the supported canonical tag, or null for any other input. */
    fun canonicalOrNull(raw: String): String? {
        if (!LANGUAGE_REGION.matches(raw)) return null
        val canonical =
            Locale
                .Builder()
                .setLanguageTag(raw)
                .build()
                .toLanguageTag()
        return canonical.takeIf { it in tags }
    }
}
