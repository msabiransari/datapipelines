package co.datapipelines.application.configuration

import com.fasterxml.jackson.core.io.JsonStringEncoder
import com.fasterxml.jackson.databind.JsonNode
import java.security.MessageDigest

/**
 * One release [entry] as compact JSON that depends only on what its author wrote. Object keys are sorted by code point at every
 * depth, array order is kept, a number loses its spelling but not its value, and a field that was not written stays absent.
 * The first import, an upgrade, the comparison with the installed history and the release check all use this one form.
 */
fun canonicalReleaseEntry(entry: JsonNode): String = buildString { appendCanonical(entry) }

/** Identifies the whole release history of [catalog]: SHA-256 of its canonical entries as one array, by key and then version. */
fun releaseIdentity(catalog: SettingsCatalog): String =
    MessageDigest
        .getInstance("SHA-256")
        .digest(canonicalReleases(catalog).toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

internal fun canonicalReleases(catalog: SettingsCatalog): String =
    catalog.releases.sortedWith(RELEASE_ORDER).joinToString(",", "[", "]") { canonicalReleaseEntry(it.authored) }

internal val RELEASE_ORDER: Comparator<SettingRelease> = compareBy({ it.key }, { it.version })

private fun StringBuilder.appendCanonical(node: JsonNode) {
    when {
        node.isObject -> {
            val fields = node.properties().sortedWith { left, right -> compareCodePoints(left.key, right.key) }
            append('{')
            fields.forEachIndexed { index, (name, value) ->
                if (index > 0) append(',')
                appendText(name)
                append(':')
                appendCanonical(value)
            }
            append('}')
        }

        node.isArray -> {
            append('[')
            node.forEachIndexed { index, value ->
                if (index > 0) append(',')
                appendCanonical(value)
            }
            append(']')
        }

        node.isTextual -> {
            appendText(node.textValue())
        }

        node.isNumber -> {
            append(node.decimalValue().stripTrailingZeros().toPlainString())
        }

        else -> {
            append(node.asText())
        }
    }
}

private fun StringBuilder.appendText(text: String) {
    append('"').append(JsonStringEncoder.getInstance().quoteAsString(text)).append('"')
}

/** String order compares UTF-16 units, which puts a supplementary character before U+E000. */
private fun compareCodePoints(
    left: String,
    right: String,
): Int {
    val pairs = left.codePoints().toArray().zip(right.codePoints().toArray())
    val difference = pairs.firstOrNull { (a, b) -> a != b }
    return difference?.let { (a, b) -> a.compareTo(b) } ?: left.length.compareTo(right.length)
}
