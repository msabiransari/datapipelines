package co.datapipelines.components

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import java.net.URI
import java.net.URISyntaxException

/** Why a passive block was refused. [wire] is the bounded detail a diagnostic may name; it never quotes the input. */
enum class PassiveHtmlRefusal(
    val wire: String,
) {
    TOO_LARGE("too_large"),
    TOO_MANY_NODES("too_many_nodes"),
    TOO_DEEP("too_deep"),
    ELEMENT("element"),
    ATTRIBUTE("attribute"),
    LINK("link"),
    COMMENT("comment"),
}

/** The outcome of [PassiveHtml.validate]. */
sealed interface PassiveHtmlResult {
    data class Valid(
        val html: ValidatedPassiveHtml,
    ) : PassiveHtmlResult

    data class Invalid(
        val refusal: PassiveHtmlRefusal,
    ) : PassiveHtmlResult
}

/**
 * A passive block that passed [PassiveHtml.validate]: its own tree, never the parser's. [live] is the markup a live
 * document prints; [inert] is the saved-sample form, which keeps link text and drops every attribute.
 */
class ValidatedPassiveHtml internal constructor(
    private val nodes: List<PassiveNode>,
) {
    /** The serialized tree for a live document. */
    val live: String get() = serialize(inert = false)

    /** The serialized tree for the isolated sample document: no `href`, no `title`. */
    val inert: String get() = serialize(inert = true)

    private fun serialize(inert: Boolean): String = buildString { nodes.forEach { it.write(this, inert) } }
}

internal sealed interface PassiveNode {
    fun write(
        out: StringBuilder,
        inert: Boolean,
    )

    class Text(
        private val text: String,
    ) : PassiveNode {
        override fun write(
            out: StringBuilder,
            inert: Boolean,
        ) {
            text.forEach { out.append(escapeText(it)) }
        }
    }

    class Tag(
        private val name: String,
        private val attributes: List<Pair<String, String>>,
        private val children: List<PassiveNode>,
    ) : PassiveNode {
        override fun write(
            out: StringBuilder,
            inert: Boolean,
        ) {
            out.append('<').append(name)
            if (!inert) {
                attributes.forEach { (key, value) ->
                    out.append(' ').append(key).append("=\"")
                    value.forEach { out.append(escapeText(it)) }
                    out.append('"')
                }
            }
            out.append('>')
            if (name == "br") return
            children.forEach { it.write(out, inert) }
            out.append("</").append(name).append('>')
        }
    }
}

private fun escapeText(ch: Char): String =
    when (ch) {
        '&' -> "&amp;"
        '<' -> "&lt;"
        '>' -> "&gt;"
        '"' -> "&quot;"
        '\'' -> "&#39;"
        else -> ch.toString()
    }

/**
 * The bounded passive-HTML subset of behavior record §8 "HTML and assets": parsed with production jsoup in HTML5 body
 * context, refused on any node outside the allowlist, and re-serialized from the validated tree only. Template syntax
 * in it is text.
 */
object PassiveHtml {
    /** The largest block, in UTF-8 bytes of the authored text. */
    const val MAX_BYTES: Int = 16 * 1024

    /** The most nodes, elements and text together. */
    const val MAX_NODES: Int = 256

    /** The deepest element nesting. */
    const val MAX_DEPTH: Int = 12

    private const val MAX_URL_CHARS = 2048

    private val ELEMENTS = setOf("p", "br", "strong", "em", "ul", "ol", "li", "blockquote", "code", "pre", "span", "div", "a")
    private val LINK_ATTRIBUTES = setOf("href", "title")
    private val SITE_PATH = Regex("/|(?:/[a-z0-9]++(?:-[a-z0-9]++)*+)++")

    /** Validates [html] and returns its tree, or the first refusal. */
    fun validate(html: String): PassiveHtmlResult {
        if (html.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return PassiveHtmlResult.Invalid(PassiveHtmlRefusal.TOO_LARGE)
        val body = Jsoup.parseBodyFragment(html).body()
        val counter = intArrayOf(0)
        return try {
            PassiveHtmlResult.Valid(ValidatedPassiveHtml(body.childNodes().map { convert(it, 1, counter) }))
        } catch (refused: Refused) {
            PassiveHtmlResult.Invalid(refused.reason)
        }
    }

    private class Refused(
        val reason: PassiveHtmlRefusal,
    ) : RuntimeException(null, null, false, false)

    private fun refuse(reason: PassiveHtmlRefusal): Nothing = throw Refused(reason)

    private fun unsafeLinkChar(c: Char): Boolean = c.isISOControl() || c.isWhitespace() || c == '\\'

    private fun convert(
        node: Node,
        depth: Int,
        counter: IntArray,
    ): PassiveNode {
        counter[0] += 1
        if (counter[0] > MAX_NODES) refuse(PassiveHtmlRefusal.TOO_MANY_NODES)
        return when (node) {
            is TextNode -> PassiveNode.Text(node.wholeText)
            is Element -> element(node, depth, counter)
            is org.jsoup.nodes.Comment -> refuse(PassiveHtmlRefusal.COMMENT)
            else -> refuse(PassiveHtmlRefusal.ELEMENT)
        }
    }

    private fun element(
        node: Element,
        depth: Int,
        counter: IntArray,
    ): PassiveNode {
        if (depth > MAX_DEPTH) refuse(PassiveHtmlRefusal.TOO_DEEP)
        val name = node.normalName()
        if (name !in ELEMENTS || node.tag().namespace() != org.jsoup.parser.Parser.NamespaceHtml) {
            refuse(PassiveHtmlRefusal.ELEMENT)
        }
        val attributes = node.attributes().asList().map { it.key to it.value }
        for ((key, value) in attributes) {
            if (name != "a" || key !in LINK_ATTRIBUTES) refuse(PassiveHtmlRefusal.ATTRIBUTE)
            if (key == "href" && !safeLink(value)) refuse(PassiveHtmlRefusal.LINK)
            if (key == "title" && value.any { it.isISOControl() }) refuse(PassiveHtmlRefusal.ATTRIBUTE)
        }
        return PassiveNode.Tag(name, attributes, node.childNodes().map { convert(it, depth + 1, counter) })
    }

    /** A canonical same-site absolute path, or an absolute HTTPS URL without userinfo, controls or whitespace. */
    internal fun safeLink(href: String): Boolean {
        if (href.length > MAX_URL_CHARS || href.any(::unsafeLinkChar)) return false
        if (href.startsWith("/")) return SITE_PATH.matches(href)
        val uri =
            try {
                URI(href)
            } catch (_: URISyntaxException) {
                return false
            }
        val secure = uri.scheme == "https" && href.startsWith("https://")
        val plainHost = uri.rawAuthority != null && uri.rawUserInfo == null
        return secure && plainHost && !uri.host.isNullOrEmpty()
    }
}
