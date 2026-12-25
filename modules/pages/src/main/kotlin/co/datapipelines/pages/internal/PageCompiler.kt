package co.datapipelines.pages.internal

import co.datapipelines.components.LayoutTemplate
import co.datapipelines.pages.PageRouteReservations
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pipeline.ContextKeys
import co.datapipelines.pipeline.OrgContext
import co.datapipelines.styles.Theme
import co.datapipelines.styles.ThemeAccent
import co.datapipelines.styles.ThemePreset

/** The selectors no author input may override (behavior record line 93). */
internal object ReservedSelectors {
    private val FIXED =
        setOf(
            "workspace_id",
            "site_id",
            "actor_id",
            "user_id",
            "end_user_id",
            "subject",
            "tenant_id",
            "role",
            "access_policy",
        )

    /** Every exact reserved name: the organization and platform context keys and the trusted selectors. */
    val NAMES: Set<String> = OrgContext.KEYS.toSet() + ContextKeys.PLATFORM + FIXED

    /** True for an exact reserved name or any trusted organization context key. */
    fun reserved(name: String): Boolean = name in NAMES || name.startsWith(OrgContext.PREFIX)
}

/** Compiles the closed Page body (behavior record §4); bindings and samples are delegated. */
internal class PageCompiler(
    private val state: CompileState,
) {
    private val issues = state.issues
    private val bindings = BindingCompiler(state)
    private val instances = InstanceCompiler(state)
    private val demo = DemoChecker(state)

    fun compile(root: ObjectReader): PageModel? {
        root.closed(REQUIRED, setOf("logo", "demo"))
        val name = root.matching("name", ShapeCompiler.SHAPE_NAME, "a page name")
        val site = root.matching("site", SITE, "a lowercase ASCII slug of 1 to 63 characters")
        val policy = root.matching("access_policy", SITE, "a lowercase ASCII slug of 1 to 63 characters")
        val title = root.text("title", MAX_TITLE)
        val metadata = root.obj("metadata")
        metadata?.closed(setOf("description", "index"))
        val description = metadata?.text("description", MAX_DESCRIPTION)
        val index = metadata?.boolean("index")
        val parameters = root.obj("parameters")?.let { ParameterCompiler(state).compile(it) }
        val route = root.string("route")?.let { route(root, it, parameters.orEmpty()) }
        val compiledBindings = root.obj("bindings")?.let { bindings.compile(it, parameters.orEmpty(), route) }
        val layout = layout(root)
        val slotReader = root.obj("slots")
        val slots = if (slotReader != null && layout != null) instances.compile(slotReader, layout, compiledBindings.orEmpty()) else null
        val theme = theme(root)
        val logoAlt = logo(root)
        val parts = listOf(name, site, policy, title, description, index, parameters, route, compiledBindings, layout, slots, theme)
        if (parts.any { it == null } || !issues.empty) return null
        val model =
            PageModel(
                name = requireNotNull(name),
                site = requireNotNull(site),
                route = requireNotNull(route),
                title = requireNotNull(title),
                description = requireNotNull(description),
                index = requireNotNull(index),
                logoAlt = logoAlt,
                layout = requireNotNull(layout),
                theme = requireNotNull(theme),
                slots = requireNotNull(slots),
                parameters = requireNotNull(parameters),
                bindings = requireNotNull(compiledBindings),
                accessPolicy = requireNotNull(policy),
                demo = null,
            )
        checkUse(root, model)
        val samples = root.obj("demo")?.let { demo.compile(it, model) }
        return if (issues.empty) model.copy(demo = samples) else null
    }

    private fun route(
        root: ObjectReader,
        route: String,
        parameters: Map<String, ParameterModel>,
    ): RouteModel? {
        val parsed = parseRoute(route)
        if (parsed == null) {
            root.issue("route", "Must be / or lowercase slug segments with an optional final {parameter}")
            return null
        }
        val pathParameters = parameters.values.filter { it.from == ParameterSource.PATH }.map { it.id }
        if (pathParameters != listOfNotNull(parsed.placeholder)) {
            root.issue("route", "The final placeholder must name the one declared path parameter")
        }
        val reservation = PageRouteReservations.reservedBy(parsed.pattern)
        if (reservation != null) root.reservedRoute("route", "Intersects the reserved platform path $reservation")
        return parsed
    }

    private fun layout(root: ObjectReader): LayoutTemplate? =
        root.string("layout")?.let { wire ->
            LayoutTemplate.fromWire(wire) ?: run {
                root.issue("layout", "Must be one of ${LayoutTemplate.entries.map { it.wire }}")
                null
            }
        }

    private fun theme(root: ObjectReader): Theme? {
        val theme = root.obj("theme") ?: return null
        theme.closed(setOf("preset"), setOf("accent"))
        val preset = theme.string("preset")?.let(ThemePreset::fromWire)
        if (theme.has("preset") && preset == null) theme.issue("preset", "Must be light or dark")
        val accent = if (theme.has("accent")) theme.string("accent")?.let(ThemeAccent::fromWire) else ThemeAccent.DEFAULT
        if (accent == null) theme.issue("accent", "Must be ocean or neutral")
        return if (preset != null && accent != null) Theme(preset, accent) else null
    }

    private fun logo(root: ObjectReader): String? {
        val logo = root.obj("logo") ?: return null
        logo.closed(setOf("site_asset", "alt"))
        val asset = logo.string("site_asset")
        if (asset != null && asset != BRAND_LOGO) {
            issues.coded(logo.at("site_asset"), PagesErrorCodes.PAGE_INVALID_ASSET, "The only site asset is $BRAND_LOGO")
        }
        return logo.text("alt", MAX_TITLE)
    }

    /** Every binding is referenced, and every query parameter feeds a pipeline input. */
    private fun checkUse(
        root: ObjectReader,
        page: PageModel,
    ) {
        val referenced = page.instances.mapNotNull { it.binding }.toSet()
        page.bindings.keys
            .filter { it !in referenced }
            .forEach { root.issue("bindings", "The binding '$it' is not referenced") }
        val fed =
            page.bindings.values
                .filterIsInstance<BindingModel.Pipeline>()
                .flatMap { it.inputs.values }
                .toSet()
        page.parameters.values.filter { it.from == ParameterSource.QUERY && it.id !in fed }.forEach {
            issues.invalid("/parameters/${it.id}", "A query parameter must feed a pipeline input")
        }
    }

    companion object {
        const val MAX_TITLE: Int = 200
        const val MAX_DESCRIPTION: Int = 500
        const val BRAND_LOGO: String = "brand-logo"
        val SITE = Regex("(?=.{1,63}$)[a-z0-9]+(-[a-z0-9]+)*")
        private val PLACEHOLDER = Regex("\\{([a-z][a-z0-9_]{0,63})\\}")
        private val REQUIRED =
            setOf("name", "site", "route", "title", "metadata", "layout", "theme", "slots", "parameters", "bindings", "access_policy")

        /** Parses `/` or slug segments with an optional final placeholder; null for anything else. */
        fun parseRoute(route: String): RouteModel? {
            if (route == "/") return RouteModel(emptyList(), null)
            if (!route.startsWith("/") || route.endsWith("/")) return null
            val segments = route.substring(1).split('/')
            val placeholder = PLACEHOLDER.matchEntire(segments.last())?.groupValues?.get(1)
            val literals = if (placeholder == null) segments else segments.dropLast(1)
            return if (literals.all { SLUG.matches(it) }) RouteModel(literals, placeholder) else null
        }
    }
}
