package co.datapipelines.pages.internal

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.components.ValidatedPassiveHtml
import co.datapipelines.pages.DesignPin
import co.datapipelines.pages.PageSummary
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PipelineParameter
import co.datapipelines.pages.ShapeSummary
import co.datapipelines.styles.Theme

/** A compiled shape body. */
internal data class ShapeModel(
    val name: String,
    val fields: List<PagesField>,
    val publicIds: List<String>,
    val editorIds: List<String>,
) {
    val summary: ShapeSummary get() = ShapeSummary(fields, publicIds, editorIds)

    /** The public fields in projection order. */
    val publicFields: List<PagesField> get() = publicIds.mapNotNull { id -> fields.firstOrNull { it.id == id } }
}

/** A compiled route: literal segments and an optional final placeholder naming a path parameter. */
internal data class RouteModel(
    val literals: List<String>,
    val placeholder: String?,
) {
    val pattern: String
        get() = "/" + (literals + listOfNotNull(placeholder?.let { "{$it}" })).joinToString("/")

    /** The path of this route with [slug] in its placeholder; a slug outside the route-slug grammar is refused. */
    fun path(slug: String?): String {
        require(slug == null || SLUG.matches(slug)) { "A route placeholder takes one route slug" }
        return "/" + (literals + listOfNotNull(slug.takeIf { placeholder != null })).joinToString("/")
    }
}

internal enum class ParameterSource {
    PATH,
    QUERY,
}

/** A declared page parameter; [field] carries its type, bounds, choices and label. */
internal data class ParameterModel(
    val id: String,
    val from: ParameterSource,
    val field: PagesField,
    val default: PagesValue?,
)

/** The closed props of each catalog component. */
internal sealed interface PropsModel {
    data class Heading(
        val text: String,
    ) : PropsModel

    data class Text(
        val text: String,
    ) : PropsModel

    data class Passive(
        val html: ValidatedPassiveHtml,
    ) : PropsModel

    data class Navigation(
        val links: List<Pair<String, String>>,
    ) : PropsModel

    data class Items(
        val textField: String,
        val detail: RouteModel?,
        val slugField: String?,
    ) : PropsModel

    data class Table(
        val caption: String,
        val columns: List<Pair<String, String>>,
    ) : PropsModel
}

/** One placed component. */
internal data class InstanceModel(
    val id: String,
    val slot: String,
    val index: Int,
    val component: ComponentTemplate,
    val props: PropsModel,
    val binding: String?,
) {
    val path: String get() = "/slots/$slot/$index"
}

/** The paging of a many binding. Pipelines also name their two server inputs and order columns. */
internal data class PagingModel(
    val size: Int,
    val offsetInput: String? = null,
    val limitInput: String? = null,
    val order: List<String> = emptyList(),
)

/** A record or pipeline binding. */
internal sealed interface BindingModel {
    val id: String
    val shape: ShapeModel
    val shapePin: DesignPin
    val many: Boolean
    val required: Boolean
    val paging: PagingModel?

    data class Records(
        override val id: String,
        override val shape: ShapeModel,
        override val shapePin: DesignPin,
        override val many: Boolean,
        override val required: Boolean,
        override val paging: PagingModel?,
        val type: String,
        val slugParameter: String?,
        val enumerate: Boolean,
    ) : BindingModel

    data class Pipeline(
        override val id: String,
        override val shape: ShapeModel,
        override val shapePin: DesignPin,
        override val many: Boolean,
        override val required: Boolean,
        override val paging: PagingModel?,
        val pipelinePin: DesignPin,
        val fields: Map<String, String>,
        val inputs: Map<String, String>,
        val pipelineParameters: List<PipelineParameter> = emptyList(),
    ) : BindingModel
}

/** The saved samples: one typed input per parameter and one ordered array per binding. */
internal data class DemoModel(
    val inputs: Map<String, PagesValue?>,
    val rows: Map<String, List<Map<String, PagesValue?>>>,
)

/** A compiled page body. */
internal data class PageModel(
    val name: String,
    val site: String,
    val route: RouteModel,
    val title: String,
    val description: String,
    val index: Boolean,
    val logoAlt: String?,
    val layout: LayoutTemplate,
    val theme: Theme,
    val slots: Map<String, List<InstanceModel>>,
    val parameters: Map<String, ParameterModel>,
    val bindings: Map<String, BindingModel>,
    val accessPolicy: String,
    val demo: DemoModel?,
) {
    /** Every instance in reading order: the layout's slot order, then array order. */
    val instances: List<InstanceModel> get() = layout.slots.flatMap { slots[it].orEmpty() }

    val summary: PageSummary
        get() =
            PageSummary(
                site = site,
                route = route.pattern,
                title = title,
                layout = layout.wire,
                accessPolicy = accessPolicy,
                instanceIds = instances.map { it.id },
                bindingIds = bindings.keys.toList(),
                parameterIds = parameters.keys.toList(),
                hasDemo = demo != null,
            )
}
