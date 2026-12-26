package co.datapipelines.components

/**
 * The packaged component templates (DP Pages behavior record §4 component catalog). Each [wire] ID maps to exactly
 * one archive resource under [PagesTemplates.ROOT]; nothing else selects a template. A catalog ID is never a path:
 * [fromWire] answers only the IDs below, before any resource is looked up.
 */
enum class ComponentTemplate(
    val wire: String,
    internal val resource: String,
    /** True when the component reads a data binding; [HEADING], [TEXT], [PASSIVE_HTML] and [NAVIGATION] are static. */
    val bound: Boolean,
) {
    HEADING("heading@1", "component/heading-1.ftlh", bound = false),
    TEXT("text@1", "component/text-1.ftlh", bound = false),
    PASSIVE_HTML("passive-html@1", "component/passive-html-1.ftlh", bound = false),
    NAVIGATION("navigation@1", "component/navigation-1.ftlh", bound = false),
    LIST("list@1", "component/list-1.ftlh", bound = true),
    TABLE("table@1", "component/table-1.ftlh", bound = true),
    ;

    /** The archive path of this template, from the components root. */
    val archivePath: String get() = PagesTemplates.ROOT + resource

    companion object {
        /** The template of catalog ID [wire], or null; never consults a resource. */
        fun fromWire(wire: String): ComponentTemplate? = entries.firstOrNull { it.wire == wire }
    }
}

/** The packaged page layouts. [slots] is each layout's slot order, which is also its reading order. */
enum class LayoutTemplate(
    val wire: String,
    internal val resource: String,
    val slots: List<String>,
) {
    SINGLE_COLUMN("single-column@1", "layout/single-column-1.ftlh", listOf("main")),
    MAIN_PLUS_ASIDE("main-plus-aside@1", "layout/main-plus-aside-1.ftlh", listOf("main", "aside")),
    ;

    /** The archive path of this template, from the components root. */
    val archivePath: String get() = PagesTemplates.ROOT + resource

    companion object {
        /** The layout of [wire], or null; never consults a resource. */
        fun fromWire(wire: String): LayoutTemplate? = entries.firstOrNull { it.wire == wire }
    }
}

/** The fixed templates beside the catalog: the shared filter form and the standalone status document. */
internal enum class PartTemplate(
    val resource: String,
) {
    FILTERS("part/filters-1.ftlh"),
    STATUS("status/status-1.ftlh"),
}

/** Where the packaged templates live, and the complete inventory of them. */
object PagesTemplates {
    /** The one classpath root a template is loaded from (B §10). */
    const val ROOT: String = "/co/datapipelines/components/pages/v1/"

    /** Every packaged template's archive path: both layouts, every catalog entry and the two fixed parts. */
    val inventory: List<String> =
        LayoutTemplate.entries.map { it.archivePath } +
            ComponentTemplate.entries.map { it.archivePath } +
            PartTemplate.entries.map { ROOT + it.resource }
}
