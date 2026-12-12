package co.datapipelines.auth

/**
 * Sanitizes identity-sensitive display labels against bidirectional override spoofing
 * (#1237, dp-auth-spec §8): strips Unicode Bidi override/embedding controls U+202A–U+202E
 * (LRE, RLE, PDF, LRO, RLO) and isolate controls U+2066–U+2069 (LRI, RLI, FSI, PDI).
 * Templates additionally wrap the sanitized label in `<bdi>`.
 */
object BidiSanitizer {
    fun sanitize(input: String): String =
        buildString(input.length) {
            for (ch in input) {
                if (ch !in '\u202A'..'\u202E' && ch !in '\u2066'..'\u2069') {
                    append(ch)
                }
            }
        }
}
