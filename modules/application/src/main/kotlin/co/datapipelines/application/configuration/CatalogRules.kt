package co.datapipelines.application.configuration

import co.datapipelines.application.configuration.CatalogProblem.Code
import com.fasterxml.jackson.databind.JsonNode

/**
 * The rules between fields, between steps and between settings. Runs only on a file whose every field was readable. The last
 * one measures the file against the adapters of a build and is left out without them, for a file another build published.
 */
internal class CatalogRules(
    private val adapters: SettingsAdapterRegistry?,
) {
    private val problems = mutableListOf<CatalogProblem>()

    fun check(releases: List<SettingRelease>): List<CatalogProblem> {
        releases.groupBy { it.key }.forEach { (key, steps) -> steps(key, steps) }
        releases.mapNotNull { it.definition }.forEach(::definition)
        val installed = releases.groupBy { it.key }.mapNotNull { (_, steps) -> steps.mapNotNull { it.definition }.lastOrNull() }
        between(installed)
        return problems
    }

    private fun report(
        code: Code,
        where: String,
        detail: String,
    ) {
        problems += CatalogProblem(code, where, detail)
    }

    private fun steps(
        key: String,
        steps: List<SettingRelease>,
    ) {
        if (steps.map { it.version } != (1..steps.size).toList()) {
            report(Code.VERSION_SEQUENCE, key, "its versions do not count up from 1 in file order without a gap or a repeat")
        }
        if (steps.zipWithNext().any { (a, b) -> b.minimumReaderVersion < a.minimumReaderVersion }) {
            report(Code.VERSION_SEQUENCE, key, "`minimum_reader_version` goes down")
        }
        var current: SettingDefinition? = null
        steps.forEachIndexed { index, step ->
            policyProblem(step, current, first = index == 0)?.let { report(Code.INVALID_POLICY, key, it) }
            current = step.definition ?: current
            step.value?.let { value -> current?.let { valueProblem(key, value, it) } }
        }
    }

    private fun valueProblem(
        key: String,
        value: JsonNode,
        definition: SettingDefinition,
    ) {
        SettingValues.problem(value, definition.shape)?.let { report(Code.INVALID_VALUE, key, "`value` does not fit because $it") }
        if (definition.secret) report(Code.USABLE_SECRET, key, "a credential has a release `value`")
    }

    private fun policyProblem(
        step: SettingRelease,
        before: SettingDefinition?,
        first: Boolean,
    ): String? = ownershipProblem(step, before) ?: valuePresenceProblem(step, first)

    /** Who owns the setting before and after [step], and the policy that hand-over requires. */
    private fun ownershipProblem(
        step: SettingRelease,
        before: SettingDefinition?,
    ): String? {
        val wasManaged = before?.change?.owner == SettingOwner.DATABASE
        val isManaged = step.definition?.let { it.change.owner == SettingOwner.DATABASE } ?: wasManaged
        return when {
            wasManaged && !isManaged -> "a setting the database owns cannot be handed back to files"
            !isManaged && step.policy != SettingPolicy.DEFINITION_ONLY -> "a setting outside the database accepts only DEFINITION_ONLY"
            isManaged && !wasManaged && step.policy != SettingPolicy.BOTH -> "a setting enters the database under BOTH"
            else -> null
        }
    }

    /**
     * Whether [step] carries a `value` exactly when its policy and position require one. The first step of a key the
     * database owns may carry a seed under `BOTH` and needs none: this loader reads one file and no earlier release, so it
     * cannot tell a key present when the module first ships from one added to an initialized installation.
     */
    private fun valuePresenceProblem(
        step: SettingRelease,
        first: Boolean,
    ): String? =
        when {
            step.policy == SettingPolicy.DEFINITION_ONLY && step.value != null -> "DEFINITION_ONLY carries no `value`"
            !first && step.policy != SettingPolicy.DEFINITION_ONLY && step.value == null -> "${step.policy.wire} needs a `value`"
            else -> null
        }

    private fun definition(setting: SettingDefinition) {
        val hasMember = '<' in setting.key || "[]" in setting.key
        if (hasMember && !setting.shape.type.pattern) {
            report(Code.INVALID_FIELD, setting.key, "a key with a variable member needs a pattern type")
        }
        default(setting, setting.shape.default)
        example(setting)
        changePath(setting)
    }

    private fun default(
        setting: SettingDefinition,
        default: SettingDefault,
    ) {
        when (default) {
            is SettingDefault.Profile -> {
                default.profiles.values.forEach { default(setting, it) }
            }

            is SettingDefault.Literal -> {
                SettingValues.problem(default.value, setting.shape)?.let {
                    report(Code.INVALID_DEFAULT, setting.key, "`default` does not fit because $it")
                }
                val texts = SettingValues.texts(default.value)
                unsafeTexts(setting, "default", texts)
                if (setting.secret && texts.any { it.isNotEmpty() }) {
                    report(Code.USABLE_SECRET, setting.key, "a credential has a literal default")
                }
            }

            else -> {
                return
            }
        }
    }

    private fun unsafeTexts(
        setting: SettingDefinition,
        field: String,
        texts: List<String>,
    ) {
        texts.mapNotNull(CatalogText::exampleProblem).forEach {
            report(Code.UNSAFE_TEXT, setting.key, "`$field` cannot be published because $it")
        }
    }

    private fun example(setting: SettingDefinition) {
        val example = setting.help.example
        SettingValues.problem(example, setting.shape)?.let {
            report(Code.INVALID_EXAMPLE, setting.key, "`example` does not fit because $it")
        }
        val texts = SettingValues.texts(example)
        unsafeTexts(setting, "example", texts)
        val values = if (example.isObject) example.flatMap(SettingValues::texts) else texts
        if (example.isTextual && example.textValue().isBlank()) {
            report(Code.INVALID_EXAMPLE, setting.key, "`example` is blank")
        }
        if (setting.secret && (values.isEmpty() || !values.all(CatalogText::isPlaceholder))) {
            report(Code.USABLE_SECRET, setting.key, "the example of a credential is not a `<placeholder>`")
        }
    }

    private fun changePath(setting: SettingDefinition) {
        val change = setting.change
        val fixed = change.via == ChangeVia.FIXED
        when {
            fixed && setting.key != METADATA_TARGET -> {
                report(Code.SECOND_FIXED_TARGET, setting.key, "only `$METADATA_TARGET` may be fixed")
            }

            !fixed && setting.key == METADATA_TARGET -> {
                report(Code.CONTRADICTORY_CHANGE_PATH, setting.key, "the metadata database target must be fixed")
            }

            fixed != (change.applyMode == ApplyMode.FIXED) -> {
                report(Code.CONTRADICTORY_CHANGE_PATH, setting.key, "`change_via` and `apply_mode` disagree about being fixed")
            }

            setting.uiEditable -> {
                eligibility(setting)
            }

            change.instructions == null -> {
                report(Code.MISSING_FIELD, setting.key, "`instructions` is required for a setting changed outside the editor")
            }

            setting.secret && change.via != ChangeVia.ROTATION -> {
                report(Code.CONTRADICTORY_CHANGE_PATH, setting.key, "a credential is changed by `rotation`")
            }

            change.via == ChangeVia.DEDICATED_ADMIN && change.owner != SettingOwner.DEDICATED_ADMIN -> {
                report(Code.CONTRADICTORY_CHANGE_PATH, setting.key, "`dedicated_admin` must also own the setting")
            }

            change.owner != SettingOwner.DATABASE && change.applyMode.live -> {
                report(Code.CONTRADICTORY_CHANGE_PATH, setting.key, "only a setting in the database can apply to the next request or run")
            }
        }
    }

    /** What the editor needs. A failing entry fails the build and is never shown as read-only instead. */
    private fun eligibility(setting: SettingDefinition) {
        if (setting.secret) {
            report(Code.EDITABLE_SECRET, setting.key, "a credential can never be edited through Configuration")
            return
        }
        val limits = setting.shape.constraints
        val bounded =
            when (setting.shape.type) {
                SettingType.INTEGER, SettingType.DURATION -> limits.min != null && limits.max != null
                SettingType.STRING -> limits.minLength != null && limits.maxLength != null
                else -> true
            }
        listOfNotNull(
            "it must be owned by the database".takeIf { setting.change.owner != SettingOwner.DATABASE },
            "its scope must be the installation".takeIf { setting.change.scope != SettingScope.INSTALLATION },
            "its type has no editor control".takeIf { !setting.shape.type.editable },
            "both of its bounds are required".takeIf { !bounded },
            "it must apply to the next request or run".takeIf { !setting.change.applyMode.live },
        ).forEach { report(Code.INELIGIBLE_SETTING, setting.key, "an editable setting is not eligible because $it") }
    }

    private fun between(installed: List<SettingDefinition>) {
        val keys = installed.mapTo(mutableSetOf()) { it.key }
        val owners = installed.flatMap { setting -> setting.aliases.map { it to setting.key } }.groupBy({ it.first }, { it.second })
        owners.filterValues { it.size > 1 }.forEach { (alias, claims) ->
            report(Code.DUPLICATE_ALIAS, claims.last(), "`$alias` already belongs to `${claims.first()}`")
        }
        installed.forEach { setting ->
            setting.help.dependencies.filter { it !in keys || it == setting.key }.forEach {
                report(Code.UNRESOLVED_REFERENCE, setting.key, "`dependencies` names `$it`, which is not another setting of this catalog")
            }
        }
        val permitted = installed.filter { (it.managed || it.uiEditable) && !it.secret }.mapTo(mutableSetOf()) { it.key }
        val required = installed.filter { it.uiEditable && !it.secret }.mapTo(mutableSetOf()) { it.key }
        problems += adapters?.problems(required, permitted).orEmpty()
    }

    companion object {
        /** The one setting that can never be retargeted: where the product's own metadata lives. */
        const val METADATA_TARGET = "spring.datasource.url"
    }
}
