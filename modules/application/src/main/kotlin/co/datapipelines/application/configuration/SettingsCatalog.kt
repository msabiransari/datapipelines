package co.datapipelines.application.configuration

import com.fasterxml.jackson.databind.JsonNode
import java.math.BigDecimal

/**
 * The release catalog of settings: what each documented setting means, its example, default, limits and change path.
 * [SettingsCatalogLoader] is the only producer, so every instance has passed the catalog's rules.
 *
 * It describes settings and holds no installation's values. Nothing here reads the running configuration.
 */
class SettingsCatalog internal constructor(
    /** Every release step in file order, with [SettingRelease.version] counting up from 1 for each key. */
    val releases: List<SettingRelease>,
    /** The layout of the manual's setting tables, in manual order. Empty for a catalog that renders no manual. */
    val reference: List<ReferenceTable>,
) {
    /** The definition in force for each key after its last step, by category and then key. */
    val settings: List<InstalledSetting> =
        releases
            .groupBy { it.key }
            .map { (_, steps) -> InstalledSetting(steps.mapNotNull { it.definition }.last(), steps.last()) }
            .sortedWith(compareBy({ it.definition.help.category }, { it.definition.key }))

    private val byKey = settings.associateBy { it.definition.key }

    fun find(key: String): InstalledSetting? = byKey[key]
}

/** One key's effective [definition] and the [latest] release step that touched it. */
data class InstalledSetting(
    val definition: SettingDefinition,
    val latest: SettingRelease,
)

/**
 * One step of one key. A `VALUE_ONLY` step carries no [definition], and a `DEFINITION_ONLY` step no [value]. A version 1
 * `BOTH` step may carry a typed seed in [value], the seed for existing installations of a key added to an initialized one.
 * A seed is a release input: never the default, and never shown by the projection or the manual.
 *
 * [authored] is the entry as its author wrote it, before any default is resolved. It alone decides whether two histories agree.
 */
data class SettingRelease(
    val key: String,
    val version: Int,
    val policy: SettingPolicy,
    val minimumReaderVersion: Int,
    val definition: SettingDefinition?,
    val value: JsonNode?,
    val authored: JsonNode,
)

data class SettingDefinition(
    val key: String,
    val aliases: List<String>,
    val help: SettingHelp,
    val shape: SettingShape,
    val change: SettingChange,
) {
    /** Derived, so the edit marker and the change path cannot disagree. */
    val uiEditable: Boolean get() = change.via == ChangeVia.CONFIGURATION

    /** A credential by name and type: it is never editable, and its public example is a placeholder. */
    val secret: Boolean get() = shape.type.holdsText && CredentialNames.matches(key)
}

data class SettingHelp(
    val category: String,
    val label: String,
    val description: String,
    val example: JsonNode,
    val exampleHelp: String,
    val anchor: String,
    val dependencies: List<String>,
    val risk: String?,
)

data class SettingShape(
    val type: SettingType,
    val unit: String?,
    val constraints: SettingConstraints,
    val default: SettingDefault,
)

data class SettingChange(
    val scope: SettingScope,
    val owner: SettingOwner,
    val via: ChangeVia,
    val applyMode: ApplyMode,
    val instructions: String?,
)

/** The limits of a value. [min] and [max] are inclusive, and the lengths count Unicode code points. */
data class SettingConstraints(
    val min: BigDecimal? = null,
    val max: BigDecimal? = null,
    val minLength: Int? = null,
    val maxLength: Int? = null,
    val choices: List<String> = emptyList(),
)

sealed interface SettingDefault {
    /** The deployment must supply a value. */
    data object Required : SettingDefault

    /** Optional, with nothing in its place when it is not set. */
    data object Absent : SettingDefault

    /** A typed value. `false`, `0` and the empty string are values, distinct from [Absent]. */
    data class Literal(
        val value: JsonNode,
    ) : SettingDefault

    /** Computed from something else, described in words. */
    data class Derived(
        val rule: String,
    ) : SettingDefault

    /** One default per profile. [profiles] always holds [FALLBACK] and never nests another [Profile]. */
    data class Profile(
        val profiles: Map<String, SettingDefault>,
    ) : SettingDefault

    companion object {
        const val FALLBACK = "default"
    }
}

/** A vocabulary token as the catalog file and the wire spell it. */
interface CatalogToken {
    val wire: String
}

enum class SettingPolicy(
    override val wire: String,
) : CatalogToken {
    DEFINITION_ONLY("DEFINITION_ONLY"),
    VALUE_ONLY("VALUE_ONLY"),
    BOTH("BOTH"),
}

/** [editable] types have an editor control. [holdsText] types can carry a credential. */
enum class SettingType(
    override val wire: String,
    val editable: Boolean,
    val holdsText: Boolean,
) : CatalogToken {
    INTEGER("integer", true, false),
    DURATION("duration", true, false),
    BOOLEAN("boolean", true, false),
    ENUM("enum", true, false),
    STRING("string", true, true),
    NUMBER("number", false, false),
    LIST_PATTERN("list_pattern", false, true),
    MAP_PATTERN("map_pattern", false, true),
    ;

    val pattern: Boolean get() = this == LIST_PATTERN || this == MAP_PATTERN
}

enum class SettingScope(
    override val wire: String,
) : CatalogToken {
    INSTALLATION("installation"),
    INSTANCE("instance"),
    WORKSPACE("workspace"),
    USER("user"),
}

enum class SettingOwner(
    override val wire: String,
) : CatalogToken {
    DATABASE("database"),
    DEPLOYMENT("deployment"),
    DEDICATED_ADMIN("dedicated_admin"),
}

enum class ChangeVia(
    override val wire: String,
) : CatalogToken {
    FIXED("fixed"),
    CONFIGURATION("configuration"),
    DEDICATED_ADMIN("dedicated_admin"),
    DEPLOYMENT("deployment"),
    ROTATION("rotation"),
}

enum class ApplyMode(
    override val wire: String,
) : CatalogToken {
    NEXT_REQUEST("next_request"),
    NEXT_RUN("next_run"),
    RESTART("restart"),
    REDEPLOY("redeploy"),
    PROCEDURE("procedure"),
    FIXED("fixed"),
    ;

    val live: Boolean get() = this == NEXT_REQUEST || this == NEXT_RUN
}

/**
 * One setting table of the manual: its header cells, what each column shows, and its keys in row order. [cells] holds the
 * few cells whose wording says more than the typed default or the aliases do.
 */
data class ReferenceTable(
    val id: String,
    val headers: List<String>,
    val columns: List<ReferenceColumn>,
    val keys: List<String>,
    val cells: Map<String, Map<ReferenceColumn, String>>,
)

enum class ReferenceColumn(
    override val wire: String,
) : CatalogToken {
    KEY("key"),
    ENVIRONMENT("environment"),
    DEFAULT("default"),
    DESCRIPTION("description"),
}

/** Which setting names denote a credential. `key-provider` and `encryption-key-current` name no secret. */
internal object CredentialNames {
    private val SEGMENT = Regex("""(.*-)?(password|password-hash|secret|token)|(.*-)?(encryption|access|secret|server|api)-keys?""")

    fun matches(key: String): Boolean = SEGMENT.matches(key.removeSuffix("[]").substringAfterLast('.'))
}
