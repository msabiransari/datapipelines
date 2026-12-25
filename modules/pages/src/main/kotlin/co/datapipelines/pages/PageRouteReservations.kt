package co.datapipelines.pages

/**
 * The production route reservations of behavior record S1 and their overlap matcher (#1347). The inventory is one
 * packaged resource of normalized entries: a literal path, `{}` for one template parameter or single wildcard
 * segment, and a final `**` for a subtree that includes its root. It holds the eleven segment roots and the two
 * exact site files, every platform UI handler template, the public path patterns and the HTTP route templates and
 * restricted namespaces of authorization, minus only the marketing contributions. The integration parity test
 * rebuilds the same set from the tracked handlers and fails on any difference.
 */
object PageRouteReservations {
    /** The packaged inventory, on the Pages classpath. */
    const val RESOURCE: String = "/co/datapipelines/pages/reservations/v1.txt"

    /** The segment roots reserved with their descendants (B line 48). */
    val SEGMENT_ROOTS: List<String> =
        listOf(
            "/pages-admin",
            "/login",
            "/auth",
            "/admin",
            "/dashboard",
            "/api",
            "/oauth2",
            "/mcp",
            "/partials",
            "/_pages",
            "/preview",
        )

    /** The exact site files. */
    val SITE_FILES: List<String> = listOf("/robots.txt", "/sitemap.xml")

    /** The normalized production entries, in file order. */
    val entries: List<String> by lazy { load() }

    /**
     * The normalized form of a path template or pattern: segments split on `/`, empty ones dropped, a segment with
     * a parameter or a wildcard becomes `{}`, and `**` or a capture-the-rest variable such as `{*name}` ends the entry
     * as a subtree. A query is not part of a path.
     */
    fun normalize(pattern: String): String {
        val segments = mutableListOf<String>()
        for (segment in pattern.substringBefore('?').split('/').filter { it.isNotEmpty() }) {
            if (segment == "**" || segment.startsWith("{*")) {
                segments += "**"
                break
            }
            segments += if ('*' in segment || '{' in segment) PARAMETER else segment
        }
        return "/" + segments.joinToString("/")
    }

    /** A namespace prefix as a subtree entry: the terminal slash stripped, root and descendants reserved. */
    fun namespace(prefix: String): String = normalize(prefix.trimEnd('/')).trimEnd('/') + "/**"

    /**
     * The first entry a page [route] could match, or null when none intersects. [route] is `/` or slug segments
     * with an optional final `{name}` placeholder, which matches any one slug segment.
     */
    fun reservedBy(route: String): String? {
        val segments = route.split('/').filter { it.isNotEmpty() }
        return entries.firstOrNull { overlaps(it, segments) }
    }

    /** True when an entry intersects [route]. */
    fun intersects(route: String): Boolean = reservedBy(route) != null

    /** Whether the normalized [entry] and the page route [segments] have a path in common. */
    fun overlaps(
        entry: String,
        segments: List<String>,
    ): Boolean {
        val parts = entry.split('/').filter { it.isNotEmpty() }
        for ((i, part) in parts.withIndex()) {
            if (part == SUBTREE) return segments.size >= i
            val segment = segments.getOrNull(i) ?: return false
            val placeholder = segment.startsWith("{")
            val matches = part == PARAMETER || (if (placeholder) SLUG_SEGMENT.matches(part) else part == segment)
            if (!matches) return false
        }
        return parts.size == segments.size
    }

    private fun load(): List<String> {
        val stream =
            PageRouteReservations::class.java.getResourceAsStream(RESOURCE)
                ?: error("The Pages reservation inventory $RESOURCE is not packaged")
        return stream.bufferedReader(Charsets.UTF_8).use { reader ->
            reader.readLines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        }
    }

    private const val PARAMETER = "{}"
    private const val SUBTREE = "**"
    private val SLUG_SEGMENT = Regex("[a-z0-9]+(-[a-z0-9]+)*")
}
