package co.datapipelines.parameters

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.DatasourceRegistry
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.typesystem.Dialect
import java.util.UUID

/**
 * #1135 r5 F3 — the owner's ruling of 2026-12-06 (option 2): **a picker whose query reads the end user's id is
 * unsupported on every H2 datasource.** H2 writes its own driver trace (to a file or to standard output, past every
 * logger an application governs), and whether a given H2 database traces is a property of how it was opened, not of
 * anything this server can check per statement. So no H2 form — memory, file, bare path or network — receives the id,
 * whatever its tracing, driver properties or URL settings; there is no opt-in.
 *
 * The rule is read **per template-backed source**, over that source's exact pinned closure ([BindReading], the same
 * executable reading the set-level fact uses) and its own destination datasource. One PostgreSQL reader makes a whole set
 * need the end user (D3), but it does not make an ordinary H2 sibling unsupported; a constant or an unsourced control
 * runs no query and needs no check. An H2 source whose reading is UNDECIDED cannot be certified as an ordinary picker
 * either, and is refused with its own reason. Other dialects keep their existing rules for uncertainty.
 *
 * The one place the rule is written: the save-time validator ([PinRules]), the release and restore rechecks, both import
 * paths (through [refusals] over the incoming closure), the dashboard's validate (through [unsupported]) and the selector
 * runtime ([SelectorRunner], before any H2 statement) all ask [refusal]. The JDBC lease refuses any translated H2
 * statement that carries the identity independently of all of them.
 */
object EndUserDatasources {
    /** The dialects that never receive the end user's id. The owner's ruling names H2; an operator cannot widen it. */
    val UNSUPPORTED: Set<Dialect> = setOf(Dialect.H2)

    /** `details.reason`: the source's closure binds `:end_user_id` on an unsupported datasource. */
    const val REASON_READS = SetEndUser.REASON_READS

    /** `details.reason`: whether the source's closure binds `:end_user_id` cannot be decided, on an unsupported datasource. */
    const val REASON_UNDECIDED = SetEndUser.REASON_UNDECIDED

    /** The author's sentence for [REASON_READS] — the owner's wording. */
    const val MESSAGE_READS = "This picker reads the end user's id. H2 does not support that. Use a supported datasource for this picker."

    /** The author's sentence for [REASON_UNDECIDED]. */
    const val MESSAGE_UNDECIDED =
        "Whether this picker reads the end user's id cannot be decided, and H2 does not support a picker that reads it. " +
            "Use a supported datasource for this picker, or simplify its query so it can be read."

    /**
     * The refusal reason for a source on [dialect] whose closure reads as [reading], or null when it is supported. The
     * reading is asked only for an unsupported dialect, so a PostgreSQL picker costs no analysis here.
     */
    fun refusal(
        dialect: Dialect,
        reading: () -> BindReading,
    ): String? {
        if (dialect !in UNSUPPORTED) return null
        return when (reading()) {
            BindReading.BINDS -> REASON_READS
            BindReading.UNDECIDED -> REASON_UNDECIDED
            BindReading.DOES_NOT_BIND -> null
        }
    }

    /**
     * Every template-backed source of [body] the rule refuses, in parameter order: its datasource resolved from
     * [workspaceId] through [datasources] (a datasource that is not visible is left to `datasource.not_found`), its
     * closure read through [reading].
     */
    fun unsupported(
        workspaceId: UUID,
        body: ParameterSetBody,
        datasources: DatasourceRegistry,
        reading: (TemplateRef) -> BindReading,
    ): List<UnsupportedPicker> =
        body.parameters.mapIndexedNotNull { index, parameter -> unsupportedAt(workspaceId, index, parameter, datasources, reading) }

    /** The rule for one parameter: null when it has no template source, its datasource is not visible, or it is supported. */
    fun unsupportedAt(
        workspaceId: UUID,
        index: Int,
        parameter: ParameterDefinition,
        datasources: DatasourceRegistry,
        reading: (TemplateRef) -> BindReading,
    ): UnsupportedPicker? {
        val ref = parameter.source?.template ?: return null
        val datasource = parameter.source.datasource ?: return null
        val dialect = datasources.describe(datasource, workspaceId)?.dialect ?: return null
        return refusal(dialect) { reading(ref) }?.let { reason ->
            UnsupportedPicker(index, parameter.name, datasource, dialect, ref, reason)
        }
    }

    /**
     * [unsupported] as the save rules' failures, for a caller that judges a body before anything is written (the REST
     * import's pre-check over its bundle, #1135 r5 F3): VALID when every source is supported.
     */
    fun refusals(
        workspaceId: UUID,
        body: ParameterSetBody,
        datasources: DatasourceRegistry,
        reading: (TemplateRef) -> BindReading,
    ): ValidationResult {
        val failures = ParameterSetFailures()
        unsupported(workspaceId, body, datasources, reading).forEach { add(it, failures) }
        return failures.toResult()
    }

    /** One refused source as `parameter.validation.end_user_unsupported` at its datasource field. */
    internal fun add(
        picker: UnsupportedPicker,
        failures: ParameterSetFailures,
    ) = failures.add(
        ParameterErrorCodes.END_USER_UNSUPPORTED,
        "parameters[${picker.index}].source.datasource",
        if (picker.reason == REASON_READS) MESSAGE_READS else MESSAGE_UNDECIDED,
        mapOf(
            "parameter" to picker.parameter.safeEcho(),
            "datasource" to picker.datasource.safeEcho(),
            "dialect" to picker.dialect.wire,
            "template_id" to picker.template.id.safeEcho(),
            "template_version" to picker.template.version,
            "reason" to picker.reason,
        ),
    )
}

/** One template-backed source [EndUserDatasources] refuses: where it is, what it pins, and why. */
data class UnsupportedPicker(
    val index: Int,
    val parameter: String,
    val datasource: String,
    val dialect: Dialect,
    val template: TemplateRef,
    /** [EndUserDatasources.REASON_READS] or [EndUserDatasources.REASON_UNDECIDED]. */
    val reason: String,
)
