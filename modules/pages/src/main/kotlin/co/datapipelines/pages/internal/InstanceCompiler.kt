package co.datapipelines.pages.internal

import co.datapipelines.components.ComponentTemplate
import co.datapipelines.components.LayoutTemplate
import co.datapipelines.components.PassiveHtml
import co.datapipelines.components.PassiveHtmlResult
import co.datapipelines.pages.FieldCheck
import co.datapipelines.pages.FieldRequirement
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesDisplay
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.RequirementKind

/** Compiles the `slots` object: layout slot rules, catalog instances and their closed props (behavior record §4). */
internal class InstanceCompiler(
    private val state: CompileState,
) {
    private val issues = state.issues

    fun compile(
        slots: ObjectReader,
        layout: LayoutTemplate,
        bindings: Map<String, BindingModel>,
    ): Map<String, List<InstanceModel>>? {
        slots.closed(layout.slots.toSet())
        val arrays = layout.slots.associateWith { slots.array(it) }
        if (arrays["main"]?.isEmpty() == true) slots.issue("main", "The main slot holds at least one component")
        state.limit(LimitSetting.MAX_COMPONENTS, arrays.values.sumOf { it?.size ?: 0 }.toLong(), slots.path)
        val seen = mutableSetOf<String>()
        val compiled =
            layout.slots.associateWith { slot ->
                arrays[slot].orEmpty().mapIndexedNotNull { i, raw ->
                    slots.child(raw, slots.at(slot) + "/$i")?.let { instance(it, slot, i, bindings, seen) }
                }
            }
        val complete = layout.slots.all { compiled[it]?.size == arrays[it]?.size && arrays[it] != null }
        return if (complete) compiled else null
    }

    private fun instance(
        raw: ObjectReader,
        slot: String,
        index: Int,
        bindings: Map<String, BindingModel>,
        seen: MutableSet<String>,
    ): InstanceModel? {
        val id = raw.string("id")
        val reader = raw.withInstance(id)
        reader.closed(setOf("id", "component", "props"), setOf("binding"))
        if (id != null) checkId(reader, id, seen)
        val component = component(reader)
        val bindingId = reader.string("binding")
        val binding = bindingId?.let { bindings[it] }
        if (bindingId != null && binding == null) reader.issue("binding", "Names no declared binding")
        if (component != null) checkBinding(reader, component, bindingId)
        val props = reader.obj("props")
        if (id == null || component == null || props == null) return null
        val compiled = props(component, props, binding) ?: return null
        return InstanceModel(id, slot, index, component, compiled, bindingId)
    }

    private fun checkId(
        reader: ObjectReader,
        id: String,
        seen: MutableSet<String>,
    ) {
        if (!IDENTIFIER.matches(id)) reader.issue("id", "An instance ID must match ${IDENTIFIER.pattern}")
        if (!seen.add(id)) reader.issue("id", "Instance IDs are unique on the page")
    }

    private fun component(reader: ObjectReader): ComponentTemplate? =
        reader.string("component")?.let { wire ->
            ComponentTemplate.fromWire(wire) ?: null.also {
                reader.issue("component", "Supported components: ${ComponentTemplate.entries.map { it.wire }}")
            }
        }

    private fun checkBinding(
        reader: ObjectReader,
        component: ComponentTemplate,
        bindingId: String?,
    ) {
        if (component.bound && bindingId == null) reader.issue("binding", "A ${component.wire} needs a binding")
        if (!component.bound && bindingId != null) reader.issue("binding", "A static component has no binding")
    }

    private fun props(
        component: ComponentTemplate,
        props: ObjectReader,
        binding: BindingModel?,
    ): PropsModel? =
        when (component) {
            ComponentTemplate.HEADING -> closedText(props)?.let { PropsModel.Heading(it) }
            ComponentTemplate.TEXT -> closedText(props)?.let { PropsModel.Text(it) }
            ComponentTemplate.PASSIVE_HTML -> passive(props)
            ComponentTemplate.NAVIGATION -> navigation(props)
            ComponentTemplate.LIST -> binding?.let { ListProps(state).compile(props, it) }
            ComponentTemplate.TABLE -> binding?.let { table(props, it) }
        }

    private fun closedText(props: ObjectReader): String? {
        props.closed(setOf("text"))
        return props.text("text", MAX_TEXT)
    }

    private fun passive(props: ObjectReader): PropsModel? {
        props.closed(setOf("html"))
        val html = props.string("html") ?: return null
        return when (val result = PassiveHtml.validate(html)) {
            is PassiveHtmlResult.Valid -> {
                PropsModel.Passive(result.html)
            }

            is PassiveHtmlResult.Invalid -> {
                issues.coded(props.at("html"), PagesErrorCodes.PAGE_UNSAFE_HTML, "Refused passive HTML: ${result.refusal.wire}")
                null
            }
        }
    }

    private fun navigation(props: ObjectReader): PropsModel? {
        props.closed(setOf("links"))
        val links = props.array("links") ?: return null
        if (links.isEmpty() || links.size > MAX_LINKS) props.issue("links", "Must hold 1 to $MAX_LINKS links")
        val compiled =
            links.mapIndexedNotNull { i, raw ->
                props.child(raw, props.at("links") + "/$i")?.let { link ->
                    link.closed(setOf("label", "path"))
                    val label = link.text("label", MAX_LABEL)
                    val path = link.string("path")
                    if (path != null && !sitePath(path)) link.issue("path", "Must be a literal site-relative path")
                    if (label != null && path != null) label to path else null
                }
            }
        return if (compiled.size == links.size) PropsModel.Navigation(compiled) else null
    }

    private fun table(
        props: ObjectReader,
        binding: BindingModel,
    ): PropsModel? {
        props.closed(setOf("caption", "columns"))
        val caption = props.text("caption", MAX_LABEL)
        val columns = props.array("columns") ?: return null
        if (columns.isEmpty() || columns.size > MAX_COLUMNS) props.issue("columns", "Must hold 1 to $MAX_COLUMNS columns")
        val compiled =
            columns.mapIndexedNotNull { i, raw ->
                val path = props.at("columns") + "/$i"
                props.child(raw, path)?.let { column ->
                    column.closed(setOf("field", "label"))
                    val field = column.string("field")
                    val label = column.text("label", MAX_LABEL)
                    if (field != null) displayed(binding, field, "$path/field")
                    if (field != null && label != null) field to label else null
                }
            }
        if (compiled.map { it.first }.toSet().size != compiled.size) props.issue("columns", "Must not repeat a field")
        return if (caption != null && compiled.size == columns.size) PropsModel.Table(caption, compiled) else null
    }

    /** Validates a displayed field of [binding] against its complete public shape and records its requirement. */
    fun displayed(
        binding: BindingModel,
        fieldId: String,
        path: String,
    ) {
        val shape = binding.shape.publicFields
        val field = shape.firstOrNull { it.id == fieldId }
        if (field == null) {
            issues.invalid(path, "'$fieldId' is not a public field of the binding")
            return
        }
        when (val check = state.presentation.validateField(field, shape)) {
            is FieldCheck.InvalidDescriptor -> {
                issues.invalid(path, check.message)
            }

            FieldCheck.LimitExceeded -> {
                issues.invalid(path, "No number fits the display scale of '$fieldId'")
            }

            FieldCheck.Valid, FieldCheck.LocalCurrencyMissing -> {
                if (field.display == PagesDisplay.LocalMoney) {
                    state.requirements += FieldRequirement(path, RequirementKind.DOMESTIC_CURRENCY, CURRENCY_SETTING)
                }
            }
        }
    }

    companion object {
        const val MAX_TEXT: Int = 4_000
        const val MAX_LABEL: Int = 200
        const val MAX_LINKS: Int = 16
        const val MAX_COLUMNS: Int = 16
        const val CURRENCY_SETTING: String = "datapipelines.org.currency.code"

        /** `/` or slug segments: a literal site-relative path. */
        fun sitePath(path: String): Boolean = path == "/" || (path.startsWith("/") && path.substring(1).split('/').all { SLUG.matches(it) })
    }
}

/** Compiles `list@1` props: a projected STRING text field and an optional detail pattern with its slug. */
internal class ListProps(
    private val state: CompileState,
) {
    fun compile(
        props: ObjectReader,
        binding: BindingModel,
    ): PropsModel? {
        props.closed(setOf("text_field"), setOf("detail_path", "slug_field"))
        val textField = props.string("text_field") ?: return null
        val shape = binding.shape.publicFields
        if (shape.firstOrNull { it.id == textField }?.type != PagesType.STRING) {
            props.issue("text_field", "Must be a projected STRING field")
        }
        InstanceCompiler(state).displayed(binding, textField, props.at("text_field"))
        val detailText = props.string("detail_path")
        val slugField = props.string("slug_field")
        if ((detailText == null) != (slugField == null)) props.issue("detail_path", "Give detail_path and slug_field together")
        val detail = detailText?.let { PageCompiler.parseRoute(it) }
        if (detailText != null && detail?.placeholder == null) props.issue("detail_path", "Must be a detail route pattern")
        slugField?.let { checkSlugField(props, binding, it) }
        return PropsModel.Items(textField, detail, slugField)
    }

    private fun checkSlugField(
        props: ObjectReader,
        binding: BindingModel,
        slugField: String,
    ) {
        when (binding) {
            is BindingModel.Records -> {
                if (slugField != RECORD_SLUG) props.issue("slug_field", "A record list links by $RECORD_SLUG")
            }

            is BindingModel.Pipeline -> {
                if (slugField == RECORD_SLUG) {
                    state.issues.reservedSelector(props.at("slug_field"), "$RECORD_SLUG is for records only")
                } else if (binding.shape.publicFields
                        .firstOrNull { it.id == slugField }
                        ?.type != PagesType.STRING
                ) {
                    props.issue("slug_field", "Must be a projected STRING field")
                }
            }
        }
    }

    companion object {
        /** The server-owned published slug of a record. */
        const val RECORD_SLUG: String = "\$slug"
    }
}
