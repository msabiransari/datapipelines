package co.datapipelines.application.configuration

/**
 * One broken rule. [where] is a setting ID or a position in the file and [detail] names the rule. Neither quotes the
 * rejected input, which could hold a credential.
 */
data class CatalogProblem(
    val code: Code,
    val where: String,
    val detail: String,
) {
    enum class Code {
        INVALID_YAML,
        UNKNOWN_FIELD,
        MISSING_FIELD,
        INVALID_FIELD,
        UNSAFE_TEXT,
        INVALID_DEFAULT,
        INVALID_EXAMPLE,
        INVALID_VALUE,
        USABLE_SECRET,
        INVALID_POLICY,
        VERSION_SEQUENCE,
        DUPLICATE_ALIAS,
        UNRESOLVED_REFERENCE,
        SECOND_FIXED_TARGET,
        CONTRADICTORY_CHANGE_PATH,
        EDITABLE_SECRET,
        INELIGIBLE_SETTING,
        MISSING_ADAPTER,
        DUPLICATE_ADAPTER,
        UNKNOWN_ADAPTER,
        INVALID_LAYOUT,
    }

    override fun toString(): String = "$code $where: $detail"
}

/** The catalog, or the manual rendered from it, breaks at least one rule. Carries every problem found, not only the first. */
class SettingsCatalogException(
    val problems: List<CatalogProblem>,
) : RuntimeException(problems.joinToString("\n", prefix = "The settings catalog is not valid:\n"))
