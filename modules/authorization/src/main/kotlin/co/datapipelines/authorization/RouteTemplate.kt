package co.datapipelines.authorization

import java.util.Locale

/** Compares registered routes without changing their published spelling. */
internal object RouteTemplate {
    private val variable = Regex("[A-Za-z_][A-Za-z0-9_]*(?::[^/]+)?")
    private val literal = Regex("[A-Za-z0-9._~-]+")

    fun key(
        method: String,
        template: String,
    ): String? {
        val verb = method.uppercase(Locale.ROOT)
        if (verb == "INTERNAL") return template.takeIf(String::isNotBlank)?.let { "$verb $it" }
        return canonicalPath(template)?.let { "$verb $it" }
    }

    private fun canonicalPath(path: String): String? {
        if (!path.startsWith('/') || "//" in path) return null
        if (path == "/") return path
        val parts = path.drop(1).removeSuffix("/").split('/')
        val normalized = parts.map { segment -> canonicalSegment(segment) ?: return null }
        return normalized.joinToString("/", prefix = "/")
    }

    private fun canonicalSegment(segment: String): String? =
        when {
            segment == "." || segment == ".." -> null
            literal.matches(segment) -> segment
            segment.startsWith('{') && segment.endsWith('}') && variable.matches(segment.drop(1).dropLast(1)) -> "{}"
            else -> null
        }

    fun overlaps(
        left: String,
        right: String,
    ): Boolean {
        val a = left.split('/')
        val b = right.split('/')
        return a.size == b.size && a.zip(b).all { (first, second) -> first == second || first == "{}" || second == "{}" }
    }
}
