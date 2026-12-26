package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.TextNode

/** Turns the parsed file into typed releases and tables, checking each field on its own. [CatalogRules] checks the rest. */
internal class CatalogReader(
    private val problems: MutableList<CatalogProblem>,
    private val allowEmpty: Boolean = false,
) {
    fun releases(root: JsonNode): List<SettingRelease> {
        val file = CatalogFields("the file", root, problems)
        file.allowOnly(setOf("settings", "reference"))
        val settings = file.required("settings")
        val listed = settings == null || (settings.isArray && (allowEmpty || !settings.isEmpty))
        if (!listed) {
            file.report(Code.INVALID_FIELD, "`settings` is not a list of entries")
        }
        return settings?.mapIndexed(::release).orEmpty()
    }

    fun tables(root: JsonNode): List<ReferenceTable> {
        val reference = root.get("reference") ?: return emptyList()
        if (!reference.isArray) problems += CatalogProblem(Code.INVALID_FIELD, "reference", "it is not a list of tables")
        return reference.mapIndexed(::table)
    }

    private fun release(
        index: Int,
        node: JsonNode,
    ): SettingRelease {
        val key = node.get("key")?.takeIf { it.isTextual && KEY.matches(it.textValue()) }?.textValue()
        val fields = CatalogFields(key ?: "settings[$index]", node, problems)
        val policy = fields.token("policy", SettingPolicy.entries)
        val defines = policy != SettingPolicy.VALUE_ONLY
        fields.allowOnly(STEP_FIELDS + if (defines) DEFINITION_FIELDS else emptySet())
        return SettingRelease(
            key = fields.name("key", KEY),
            version = fields.positiveInt("version"),
            policy = policy,
            minimumReaderVersion = fields.positiveInt("minimum_reader_version"),
            definition = if (defines) definition(fields) else null,
            value = node.get("value"),
            authored = node.deepCopy(),
        )
    }

    private fun definition(fields: CatalogFields): SettingDefinition {
        val key = fields.name("key", KEY)
        return SettingDefinition(
            key = key,
            aliases = fields.names("aliases", ALIAS),
            help =
                SettingHelp(
                    category = fields.text("category"),
                    label = fields.text("label"),
                    description = fields.text("description"),
                    example = fields.required("example") ?: MISSING,
                    exampleHelp = fields.text("example_help"),
                    anchor = if (fields.has("help_anchor")) fields.name("help_anchor", ANCHOR) else key,
                    dependencies = if (fields.has("dependencies")) fields.names("dependencies", KEY) else emptyList(),
                    risk = fields.optionalText("risk"),
                ),
            shape = shape(fields),
            change =
                SettingChange(
                    scope = fields.token("scope", SettingScope.entries),
                    owner = fields.token("owner", SettingOwner.entries),
                    via = fields.token("change_via", ChangeVia.entries),
                    applyMode = fields.token("apply_mode", ApplyMode.entries),
                    instructions = fields.optionalText("instructions"),
                ),
        )
    }

    private fun shape(fields: CatalogFields): SettingShape {
        val type = fields.token("type", SettingType.entries)
        return SettingShape(
            type = type,
            unit = if (type == SettingType.DURATION) fields.text("unit") else fields.optionalText("unit"),
            constraints = fields.nested("constraints")?.let { constraints(it, type) } ?: SettingConstraints(),
            default = fields.nested("default")?.let(::default) ?: SettingDefault.Absent,
        )
    }

    private fun constraints(
        fields: CatalogFields,
        type: SettingType,
    ): SettingConstraints {
        fields.allowOnly(CONSTRAINT_FIELDS.getValue(type))
        val read =
            SettingConstraints(
                min = fields.decimal("min"),
                max = fields.decimal("max"),
                minLength = fields.length("min_length"),
                maxLength = fields.length("max_length"),
                choices = if (type == SettingType.ENUM) fields.strings("choices") else emptyList(),
            )
        if (type != SettingType.NUMBER && listOfNotNull(read.min, read.max).any { it.stripTrailingZeros().scale() > 0 }) {
            fields.report(Code.INVALID_FIELD, "`constraints` of a whole number has a fraction")
        }
        val inverted = read.min != null && read.max != null && read.min > read.max
        if (inverted || (read.minLength ?: 0) > (read.maxLength ?: Int.MAX_VALUE)) {
            fields.report(Code.INVALID_FIELD, "`constraints` has a lower bound above its upper bound")
        }
        if (type == SettingType.ENUM && read.choices.isEmpty()) fields.report(Code.INVALID_FIELD, "`choices` is empty")
        return read
    }

    private fun default(fields: CatalogFields): SettingDefault =
        when (val kind = fields.name("kind", KIND)) {
            "profile" -> profile(fields)
            else -> simpleDefault(kind, fields)
        }

    private fun simpleDefault(
        kind: String,
        fields: CatalogFields,
    ): SettingDefault {
        fields.allowOnly(setOf("kind") + DEFAULT_FIELDS[kind].orEmpty())
        return when (kind) {
            "required" -> SettingDefault.Required
            "absent" -> SettingDefault.Absent
            "literal" -> SettingDefault.Literal(fields.required("value") ?: MISSING)
            "derived" -> SettingDefault.Derived(fields.text("rule"))
            else -> SettingDefault.Absent.also { fields.report(Code.INVALID_DEFAULT, "`kind` is not a known default") }
        }
    }

    private fun profile(fields: CatalogFields): SettingDefault {
        fields.allowOnly(setOf("kind", "profiles"))
        val profiles = fields.nested("profiles")
        val named =
            profiles?.entries().orEmpty().associate { (name, node) ->
                if (!PROFILE.matches(name)) fields.report(Code.INVALID_DEFAULT, "a profile name is not valid")
                val nested = CatalogFields(fields.position, node, problems)
                name to simpleDefault(nested.name("kind", KIND), nested)
            }
        if (SettingDefault.FALLBACK !in named) {
            fields.report(Code.INVALID_DEFAULT, "`profiles` has no `${SettingDefault.FALLBACK}` fallback")
        }
        return SettingDefault.Profile(named)
    }

    private fun table(
        index: Int,
        node: JsonNode,
    ): ReferenceTable {
        val fields = CatalogFields("reference[$index]", node, problems)
        fields.allowOnly(setOf("id", "headers", "columns", "keys", "cells"))
        val columns = fields.strings("columns")
        val known = columns.mapNotNull { name -> ReferenceColumn.entries.firstOrNull { it.wire == name } }
        if (known.size != columns.size) fields.report(Code.INVALID_FIELD, "`columns` names an unknown column")
        val headers = fields.strings("headers")
        headers.mapNotNull(CatalogText::problem).forEach { fields.report(Code.UNSAFE_TEXT, "`headers` cannot be published because $it") }
        return ReferenceTable(
            id = fields.name("id", TABLE_ID),
            headers = headers,
            columns = known,
            keys = fields.names("keys", KEY),
            cells = if (fields.has("cells")) fields.nested("cells")?.let(::cells).orEmpty() else emptyMap(),
        )
    }

    private fun cells(fields: CatalogFields): Map<String, Map<ReferenceColumn, String>> =
        fields.entries().associate { (key, node) ->
            val row = CatalogFields(if (KEY.matches(key)) key else "cells", node, problems)
            row.allowOnly(OVERRIDABLE.mapTo(mutableSetOf()) { it.wire })
            key to OVERRIDABLE.mapNotNull { column -> row.optionalText(column.wire)?.let { column to it } }.toMap()
        }

    private companion object {
        /** Dotted names, with `[]` for a list member and `<name>` for a map key. It admits no path separator and no `..`. */
        val KEY = Regex("""[a-z][a-z0-9-]*(\.([A-Za-z][A-Za-z0-9-]*(\[])?|<[a-z]+>))+""")
        val ALIAS = Regex("[A-Z][A-Z0-9_]*")
        val ANCHOR = Regex("[a-z0-9]+([.-][a-z0-9]+)*")
        val TABLE_ID = Regex("[a-z0-9]+(-[a-z0-9]+)*")
        val PROFILE = Regex("[a-z][a-z0-9-]*")
        val KIND = Regex("[a-z]+")
        val MISSING: JsonNode = TextNode.valueOf("")
        val STEP_FIELDS = setOf("key", "version", "policy", "minimum_reader_version", "value")
        val DEFINITION_FIELDS =
            setOf(
                "category",
                "label",
                "description",
                "example",
                "example_help",
                "default",
                "aliases",
                "type",
                "unit",
                "constraints",
                "scope",
                "owner",
                "change_via",
                "apply_mode",
                "help_anchor",
                "dependencies",
                "risk",
                "instructions",
            )
        val DEFAULT_FIELDS = mapOf("literal" to setOf("value"), "derived" to setOf("rule"))
        val RANGE = setOf("min", "max")
        val CONSTRAINT_FIELDS =
            mapOf(
                SettingType.INTEGER to RANGE,
                SettingType.DURATION to RANGE,
                SettingType.NUMBER to RANGE,
                SettingType.BOOLEAN to emptySet(),
                SettingType.ENUM to setOf("choices"),
                SettingType.STRING to setOf("min_length", "max_length"),
                SettingType.LIST_PATTERN to emptySet(),
                SettingType.MAP_PATTERN to emptySet(),
            )
        val OVERRIDABLE = listOf(ReferenceColumn.ENVIRONMENT, ReferenceColumn.DEFAULT)
    }
}
