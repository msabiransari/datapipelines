package co.datapipelines.pages.internal

import co.datapipelines.pages.FieldCheck
import co.datapipelines.pages.PagesControl
import co.datapipelines.pages.PagesDisplay
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue

/** Reads the typed members a field and a parameter share: type, bounds and choices. */
internal object FieldParts {
    private const val MAX_CHOICES = 64
    private const val MAX_LABEL = 200
    private val CURRENCY = Regex("[A-Z]{3}")

    fun type(reader: ObjectReader): PagesType? =
        reader.string("type")?.let { wire ->
            PagesType.fromWire(wire) ?: run {
                reader.issue("type", "Must be one of ${PagesType.entries.map { it.wire }}")
                null
            }
        }

    fun label(reader: ObjectReader): String? = reader.text("label", MAX_LABEL)

    /** Reads `min` and `max` for a numeric [field] (bounds are typed, ordered and finite). */
    fun bounds(
        reader: ObjectReader,
        field: PagesField,
    ): PagesField {
        val min = bound(reader, field, "min")
        val max = bound(reader, field, "max")
        val low = min?.let(WireValues::number)
        val high = max?.let(WireValues::number)
        if (low != null && high != null && low > high) reader.issue("max", "Must not be below min")
        return field.copy(min = min, max = max)
    }

    fun choices(
        reader: ObjectReader,
        type: PagesType,
        nullable: Boolean,
    ): List<String>? {
        val raw = reader.array("choices") ?: return null
        val strings = raw.filterIsInstance<String>()
        when {
            type != PagesType.STRING -> {
                reader.issue("choices", "Only a STRING has choices")
            }

            strings.size != raw.size || strings.isEmpty() || strings.size > MAX_CHOICES -> {
                reader.issue("choices", "Must be 1 to $MAX_CHOICES strings")
            }

            nullable && "" in strings -> {
                reader.issue("choices", "The empty choice is reserved for null")
            }

            strings.toSet().size != strings.size -> {
                reader.issue("choices", "Must not repeat a choice")
            }
        }
        return strings
    }

    fun display(reader: ObjectReader): PagesDisplay? {
        val raw = reader.members["display"]
        return when {
            !reader.has("display") -> null
            raw is String -> PagesDisplay.Preset(raw)
            else -> reader.obj("display")?.let { money(reader, it) }
        }
    }

    private fun money(
        reader: ObjectReader,
        money: ObjectReader,
    ): PagesDisplay? {
        if (money.members.size != 1) {
            reader.issue("display", "Must be a preset or exactly one of money, fixed and row")
            return null
        }
        return when {
            money.members["money"] == "local" -> {
                PagesDisplay.LocalMoney
            }

            money.has("fixed") -> {
                money.matching("fixed", CURRENCY, "an ISO 4217 code")?.let { PagesDisplay.FixedMoney(it) }
            }

            money.has("row") -> {
                money.matching("row", IDENTIFIER, "a field ID")?.let { PagesDisplay.RowMoney(it) }
            }

            else -> {
                reader.issue("display", "Must be a preset or exactly one of money, fixed and row")
                null
            }
        }
    }

    private fun bound(
        reader: ObjectReader,
        field: PagesField,
        key: String,
    ): PagesValue? {
        if (!reader.has(key)) return null
        if (!field.type.numeric) {
            reader.issue(key, "Only a numeric field has bounds")
            return null
        }
        val raw = reader.members[key] ?: return null.also { reader.issue(key, "Must be a number") }
        return WireValues.scalar(field.copy(nullable = false), raw).also {
            if (it == null) reader.issue(key, "Must be a ${field.type.wire} in its wire form")
        }
    }
}

/** Compiles the closed Shape body (behavior record §4). */
internal class ShapeCompiler(
    private val issues: Issues,
    private val presentation: PresentationCore?,
) {
    fun compile(root: ObjectReader): ShapeModel? {
        root.closed(setOf("name", "fields", "projections"))
        val name = root.matching("name", SHAPE_NAME, "a shape name")
        val fields = fields(root)
        val ids = fields.orEmpty().map { it.id }
        val projections = root.obj("projections")?.let { projections(it, ids) }
        // A refused size is absent from the descriptor. Never ask the formatter to diagnose that partial shape.
        if (issues.empty && presentation != null) {
            fields?.forEachIndexed { i, field -> checkDisplay(presentation, field, fields, "/fields/$i") }
        }
        if (name == null || fields == null || projections == null) return null
        return ShapeModel(name, fields, projections.first, projections.second)
    }

    private fun fields(root: ObjectReader): List<PagesField>? {
        val fields = root.array("fields")?.mapIndexedNotNull { i, raw -> root.child(raw, root.at("fields") + "/$i")?.let(::field) }
        if (fields != null && (fields.isEmpty() || fields.size > MAX_FIELDS)) root.issue("fields", "Must hold 1 to $MAX_FIELDS fields")
        val ids = fields.orEmpty().map { it.id }
        if (ids.toSet().size != ids.size) root.issue("fields", "Must not repeat a field ID")
        return fields
    }

    /** The public and editor projections, or null when either is unreadable. */
    private fun projections(
        reader: ObjectReader,
        ids: List<String>,
    ): Pair<List<String>, List<String>>? {
        reader.closed(setOf("public", "editor"))
        val public = projection(reader, "public", ids)
        val editor = projection(reader, "editor", ids)
        if (public == null || editor == null) return null
        if (!editor.containsAll(public)) reader.issue("public", "Must be contained in the editor projection")
        return public to editor
    }

    private fun checkDisplay(
        core: PresentationCore,
        field: PagesField,
        shape: List<PagesField>,
        path: String,
    ) {
        if (field.display == null && field.displayScale == null && field.type != PagesType.DECIMAL) return
        when (val check = core.validateField(field, shape)) {
            FieldCheck.Valid, FieldCheck.LocalCurrencyMissing -> Unit
            is FieldCheck.InvalidDescriptor -> issues.invalid("$path/display", check.message)
            FieldCheck.LimitExceeded -> issues.invalid("$path/display_scale", "No number fits this display scale")
        }
    }

    private fun projection(
        reader: ObjectReader,
        key: String,
        ids: List<String>,
    ): List<String>? {
        val raw = reader.array(key) ?: return null
        val names = raw.filterIsInstance<String>()
        when {
            names.size != raw.size || names.isEmpty() -> reader.issue(key, "Must be a nonempty list of field IDs")
            names.toSet().size != names.size -> reader.issue(key, "Must not repeat a field ID")
            names.any { it !in ids } -> reader.issue(key, "Names a field the shape does not declare")
        }
        return names
    }

    private fun field(reader: ObjectReader): PagesField? {
        reader.closed(FIELD_REQUIRED, FIELD_OPTIONAL)
        val id = reader.matching("id", IDENTIFIER, "a field ID")
        val label = FieldParts.label(reader)
        val type = FieldParts.type(reader)
        val nullable = reader.boolean("nullable")
        if (type == null || id == null) return null
        if (label == null || nullable == null) return null
        val precision = size(reader, "precision", 1)
        val scale = size(reader, "scale", 0, precision ?: Int.MAX_VALUE)
        val decimal = type == PagesType.DECIMAL || type == PagesType.BIGDECIMAL
        if (!decimal && (precision != null || scale != null)) {
            reader.issue("precision", "Only a decimal has a precision or scale")
        }
        val base =
            PagesField(
                id = id,
                label = label,
                type = type,
                nullable = nullable,
                precision = precision,
                scale = scale,
                maxLength = maxLength(reader, type),
                choices = FieldParts.choices(reader, type, nullable),
                display = FieldParts.display(reader),
                displayScale = size(reader, "display_scale", 0),
            )
        return FieldParts.bounds(reader, base).copy(control = control(reader, base))
    }

    private fun size(
        reader: ObjectReader,
        key: String,
        minimum: Int,
        maximum: Int = Int.MAX_VALUE,
    ): Int? {
        val number = reader.integer(key) ?: return null
        if (number !in minimum..maximum) {
            reader.issue(key, "Must be $minimum to $maximum")
            return null
        }
        return number.toInt()
    }

    private fun maxLength(
        reader: ObjectReader,
        type: PagesType,
    ): Int? {
        val length = size(reader, "max_length", 1, WireValues.MAX_LENGTH_CEILING)
        if (length != null && type != PagesType.STRING) {
            reader.issue("max_length", "Only a STRING has a maximum length")
            return null
        }
        return length
    }

    private fun control(
        reader: ObjectReader,
        field: PagesField,
    ): PagesControl? {
        val wire = reader.string("control") ?: return null
        val free = field.type == PagesType.STRING && field.choices == null
        if (wire != PagesControl.MULTILINE.wire || !free) reader.issue("control", "Only a free STRING may be multiline")
        return PagesControl.MULTILINE
    }

    companion object {
        const val MAX_FIELDS: Int = 64

        /** DP versioned-object naming: an optional folder path, then the object name. */
        val SHAPE_NAME = Regex("([a-z0-9][a-z0-9_.-]{0,63}/){0,9}[A-Za-z][A-Za-z0-9_-]{0,63}")

        private val FIELD_REQUIRED = setOf("id", "label", "type", "nullable")
        private val FIELD_OPTIONAL =
            setOf("precision", "scale", "min", "max", "max_length", "choices", "control", "display", "display_scale")
    }
}
