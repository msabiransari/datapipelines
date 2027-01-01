package co.datapipelines.integration

import co.datapipelines.auth.PublicPaths
import co.datapipelines.authorization.ReservedRouteSnapshot
import org.springframework.beans.factory.annotation.AnnotatedBeanDefinition
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.context.annotation.Conditional
import org.springframework.core.annotation.AnnotatedElementUtils
import org.springframework.core.type.filter.AnnotationTypeFilter
import org.springframework.stereotype.Controller
import org.springframework.util.ReflectionUtils
import java.lang.reflect.AnnotatedElement
import java.lang.reflect.Modifier

/**
 * The DP Pages route reservations rebuilt independently of the packaged inventory (#1347, behavior record S1). Each
 * contribution is kept with its source so a parity failure names where a missing entry came from. The oracle has
 * its own normalizer and its own seed of roots and files; it never reads the production matcher.
 */
object PagesReservationInventory {
    /** The eleven segment roots of B line 48, seeded here and not read from production. */
    val ROOTS: List<String> =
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

    /** The exact site files of B line 48. */
    val FILES: List<String> = listOf("/robots.txt", "/sitemap.xml")

    /** The four restricted namespace roots at the product pin (B line 48), each without a terminal slash. */
    val NAMESPACES: List<String> = listOf("/application/session", "/application/api", "/internal/business", "/oauth2/business")

    /** The five marketing controllers of B S1, whose templates are the only contributions subtracted. */
    val MARKETING_CONTROLLERS: List<String> =
        listOf(
            "co.datapipelines.web.ui.SiteController",
            "co.datapipelines.web.ui.site.SitePagesController",
            "co.datapipelines.web.ui.site.SiteV2Batch2Controller",
            "co.datapipelines.web.ui.site.SiteHubController",
            "co.datapipelines.web.ui.site.SiteCapabilitiesController",
        )

    /** The marketing wildcard patterns of PublicPaths that cover the controllers' parameterized pages. */
    val MARKETING_WILDCARDS: List<String> = listOf("/mcp-server/*", "/compare/*", "/tableau/*", "/for/*")

    private const val REQUEST_MAPPING = "org.springframework.web.bind.annotation.RequestMapping"
    private const val BASE_PACKAGE = "co.datapipelines"

    /** One handler template: the declaring controller, whether its registration is conditional, and the raw template. */
    data class Template(
        val controller: String,
        val conditional: Boolean,
        val template: String,
    )

    /** Every class-level times method-level mapping of every controller on the classpath, inherited methods included. */
    val templates: List<Template> by lazy { scanTemplates() }

    /** The marketing contributions: the five controllers' templates and the four marketing wildcards. */
    val marketing: Set<String> by lazy {
        (templates.filter { it.controller in MARKETING_CONTROLLERS }.map { it.template } + MARKETING_WILDCARDS)
            .map(::normalize)
            .toSet()
    }

    /** The normalized contributions, by source, before the marketing subtraction. */
    val contributions: Map<String, Set<String>> by lazy {
        mapOf(
            "roots" to ROOTS.map { "$it/**" }.toSet(),
            "files" to FILES.toSet(),
            "handlers" to templates.filter { it.controller !in MARKETING_CONTROLLERS }.map { normalize(it.template) }.toSet(),
            "public-paths" to
                PublicPaths.ENTRIES
                    .map { normalize(it.pattern) }
                    .filter { it !in marketing }
                    .toSet(),
            "authorization-http" to ReservedRouteSnapshot.httpPaths.map(::normalize).toSet(),
            "authorization-namespaces" to ReservedRouteSnapshot.restrictedNamespaces.map { normalize(it) + "/**" }.toSet(),
        )
    }

    /** The expected inventory: the union of every contribution. A marketing path survives when another source holds it. */
    val expected: Set<String> by lazy { contributions.values.flatten().toSortedSet() }

    /**
     * The oracle's normalizer: empty segments dropped, a segment holding a parameter or wildcard becomes `{}`, and
     * `**` or a capture-the-rest variable ends the entry as a subtree.
     */
    fun normalize(pattern: String): String {
        val segments = pattern.substringBefore('?').split('/').filter { it.isNotEmpty() }
        val subtree = segments.indexOfFirst { it == "**" || it.startsWith("{*") }
        val fixed = if (subtree < 0) segments else segments.take(subtree)
        val out = fixed.map { if (it.contains('*') || it.contains('{')) "{}" else it }
        return (if (subtree < 0) out else out + "**").joinToString("/", prefix = "/")
    }

    private fun scanTemplates(): List<Template> {
        val scanner =
            object : ClassPathScanningCandidateComponentProvider(false) {
                override fun isCandidateComponent(beanDefinition: AnnotatedBeanDefinition): Boolean = beanDefinition.metadata.isIndependent
            }
        scanner.addIncludeFilter(AnnotationTypeFilter(Controller::class.java))
        val loader = PagesReservationInventory::class.java.classLoader
        return scanner
            .findCandidateComponents(BASE_PACKAGE)
            .mapNotNull { it.beanClassName }
            .sorted()
            .flatMap { name -> templatesOf(Class.forName(name, false, loader)) }
    }

    private fun templatesOf(type: Class<*>): List<Template> {
        // An abstract controller is registered only by a conditional configuration (the Business auth pair).
        val conditional = AnnotatedElementUtils.hasAnnotation(type, Conditional::class.java) || Modifier.isAbstract(type.modifiers)
        val prefixes = paths(type) ?: listOf("")
        return ReflectionUtils
            .getUniqueDeclaredMethods(type)
            .filterNot { it.isSynthetic || it.isBridge }
            .flatMap { method ->
                val own = paths(method) ?: return@flatMap emptyList()
                prefixes.flatMap { prefix -> own.ifEmpty { listOf("") }.map { "$prefix/$it" } }
            }.map { Template(type.name, conditional, it) }
    }

    private fun paths(element: AnnotatedElement): List<String>? {
        val attributes = AnnotatedElementUtils.findMergedAnnotationAttributes(element, REQUEST_MAPPING, false, false) ?: return null
        return attributes.getStringArray("path").toList()
    }
}
