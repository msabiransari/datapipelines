package co.datapipelines.datasources

/**
 * #1135 r4 F3 — the two H2 driver-trace levels a registered URL sets (`TRACE_LEVEL_FILE`, `TRACE_LEVEL_SYSTEM_OUT`),
 * with H2's defaults when the URL omits them: 1 (errors) for the file, 0 (off) for standard output. Keys compare
 * case-insensitively, as H2 uppercases URL setting keys; a value that is not a whole number reads as [UNREADABLE], which
 * is not 0 — so it counts as tracing. The last occurrence of a key wins, as in H2's own reading of the URL.
 */
internal data class H2TraceLevels(
    val file: Int,
    val systemOut: Int,
) {
    companion object {
        const val FILE_DEFAULT = 1
        const val SYSTEM_OUT_DEFAULT = 0
        const val UNREADABLE = -1

        fun of(url: String): H2TraceLevels {
            val settings =
                url
                    .substringAfter(';', "")
                    .split(';')
                    .filter { '=' in it }
                    .associate { it.substringBefore('=').trim().uppercase() to it.substringAfter('=').trim() }
            return H2TraceLevels(
                file = settings["TRACE_LEVEL_FILE"]?.let { it.toIntOrNull() ?: UNREADABLE } ?: FILE_DEFAULT,
                systemOut = settings["TRACE_LEVEL_SYSTEM_OUT"]?.let { it.toIntOrNull() ?: UNREADABLE } ?: SYSTEM_OUT_DEFAULT,
            )
        }
    }
}
