package co.datapipelines.parameters

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.typesystem.DatapipelinesException
import java.util.UUID

/**
 * The end user's id in a parameter set (#1135; design record U11, decisions D16 and D17): a picker's query binds
 * `:end_user_id` as a context value, the name is reserved for every parameter of a set, and a set whose queries bind it
 * is evaluated through a dashboard only. The words of one place, read by the save-time rules, the lifecycle rechecks,
 * the evaluator and the surfaces.
 */
object SetEndUser {
    /** The context key, the pipeline parameter's name (`EndUserParameter.NAME`): one namespace (pipeline-contract §7.2). */
    const val NAME = EndUserParameter.NAME

    /** `parameter.validation.name_reserved`'s `details.reason` for a parameter named [NAME]. */
    const val REASON_RESERVED = "end_user"

    /** `parameter.evaluate.end_user_required`'s `details.reason`: the set's queries bind [NAME] (D4). */
    const val REASON_READS = "reads_end_user"

    /** `parameter.evaluate.end_user_required`'s `details.reason`: whether the set's queries bind [NAME] is not decidable. */
    const val REASON_UNDECIDED = "undecided"

    /** D4's sentence for a person: the catalogue's `user_message` and the refusal's technical message alike. */
    const val EVALUATED_THROUGH_A_DASHBOARD = "This set shows each person their own options. It is evaluated through a dashboard."

    /**
     * D2 — every parameter of [parameters] named [NAME], as `name_reserved` at its `name`. Save and import judge it
     * through [DefinitionRules]; release and restore through this, on a stored body written before the name was reserved.
     */
    internal fun reservedNames(
        parameters: List<ParameterDefinition>,
        failures: ParameterSetFailures,
    ) {
        parameters.forEachIndexed { index, parameter ->
            if (parameter.name == NAME) reserved("parameters[$index].name", failures)
        }
    }

    internal fun reserved(
        path: String,
        failures: ParameterSetFailures,
    ) = failures.add(
        ParameterErrorCodes.NAME_RESERVED,
        path,
        "'$NAME' is reserved: a picker's query binds :$NAME as the end user's id, which only a dashboard passes " +
            "(the relay's DP-End-User-Id header). No parameter may carry it, so no selection can fill it.",
        mapOf("parameter" to NAME, "reason" to REASON_RESERVED),
    )

    /** D4 (and D3's undecided set) — the refusal before any query runs. */
    fun required(reason: String): DatapipelinesException =
        DatapipelinesException(
            code = ParameterErrorCodes.EVALUATE_END_USER_REQUIRED,
            message =
                if (reason == REASON_READS) {
                    EVALUATED_THROUGH_A_DASHBOARD
                } else {
                    "Whether this set's queries bind :$NAME cannot be decided: a pinned template or one of its imports " +
                        "could not be read, or a template names it in an expression. Nothing was evaluated."
                },
            details = mapOf("reason" to reason),
        )
}

/** Whether a set's queries read the end user (D3) — the three answers of [EndUserReadings.of]. */
enum class EndUserReading {
    /** At least one picker's pinned query binds `:end_user_id`. */
    READS,

    /** Every template-backed picker's closure resolved and none binds it (a set with no template source included). */
    DOES_NOT_READ,

    /** Neither: a closure did not resolve or cannot be decided, or a stored parameter carries the reserved name. */
    UNDECIDED,
}

/**
 * D3 — "does this set read the end user", answered ONCE per set body from every template-backed picker's pinned closure
 * through [TemplateDryRenderer.bindReading]. The dashboard's validate answer (through the visualization module's
 * production `ParameterSetFacts` adapter), its runtime, and the three surfaces that evaluate a set alone all ask this one
 * class over the one dry-renderer bean, so they cannot disagree.
 *
 * A stored parameter named `end_user_id` (a version saved before the name was reserved) makes the answer UNDECIDED: what
 * its picker binds would be that parameter, not the end user, and the meaning is not changed silently.
 */
class EndUserReadings(
    private val templates: TemplateDryRenderer,
) {
    fun of(
        workspaceId: UUID,
        body: ParameterSetBody,
    ): EndUserReading {
        if (body.parameters.any { it.name == SetEndUser.NAME }) return EndUserReading.UNDECIDED
        val readings =
            body.parameters.mapNotNull { parameter ->
                parameter.source?.template?.let { ref -> templates.bindReading(workspaceId, ref, SetEndUser.NAME) }
            }
        return when {
            BindReading.BINDS in readings -> EndUserReading.READS
            BindReading.UNDECIDED in readings -> EndUserReading.UNDECIDED
            else -> EndUserReading.DOES_NOT_READ
        }
    }

    /**
     * D4 — a surface that evaluates a set ALONE (the REST evaluate, the observed evaluation stream, MCP
     * `parameter_sets_evaluate`) refuses a set that reads the end user, or whose reading is undecided, before any query
     * runs. Called after the surface's own authorization, body and visibility checks.
     *
     * @throws DatapipelinesException `parameter.evaluate.end_user_required` (409)
     */
    fun refuseEvaluatedAlone(
        workspaceId: UUID,
        set: ParameterSetVersion,
    ) {
        when (of(workspaceId, set.body)) {
            EndUserReading.READS -> throw SetEndUser.required(SetEndUser.REASON_READS)
            EndUserReading.UNDECIDED -> throw SetEndUser.required(SetEndUser.REASON_UNDECIDED)
            EndUserReading.DOES_NOT_READ -> Unit
        }
    }
}

/**
 * The end user's id as the evaluator binds it (D3): never printed — [toString] carries no value, so a log line or an
 * exception message that names the argument cannot leak it. Only a dashboard's evaluation passes one.
 */
@JvmInline
value class EndUserBind(
    val value: String,
) {
    override fun toString(): String = "EndUserBind(redacted)"
}
