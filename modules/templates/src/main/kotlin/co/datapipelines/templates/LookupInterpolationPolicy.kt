package co.datapipelines.templates

import freemarker.core.TemplateElement

/** Lookup SQL can use pinned libraries and binds. Its template tree cannot write interpolated values. */
@Suppress("DEPRECATION") // FreeMarker 2.3.x exposes the syntax tree through this deprecated API.
object LookupInterpolationPolicy {
    fun hasInterpolation(body: String): Boolean =
        (TemplateBodyParser.parse(body) as? BodyParse.Parsed)?.let { hasInterpolation(it.template.rootTreeNode) } ?: false

    private fun hasInterpolation(element: TemplateElement): Boolean =
        FreemarkerAst.typeOf(element) == FreemarkerAst.DOLLAR_VARIABLE ||
            FreemarkerAst.childrenOf(element).any(::hasInterpolation)
}
