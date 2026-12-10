package co.datapipelines.parameters

import co.datapipelines.pipeline.BindReading
import co.datapipelines.pipeline.EndUserParameter
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.TemplateReadSession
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

    /**
     * D4 (and D3's undecided set) — the refusal before any query runs. Both reasons carry D4's sentence as the message:
     * the Parameter Sets page renders the wire `message` in its refusal state (#1135 r3 F5), and an author fixes either
     * case the same way; `details.reason` says which one it was.
     */
    fun required(reason: String): DatapipelinesException =
        DatapipelinesException(
            code = ParameterErrorCodes.EVALUATE_END_USER_REQUIRED,
            message = EVALUATED_THROUGH_A_DASHBOARD,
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
    /** The reading of [body] over a fresh read of the workspace's templates. */
    fun of(
        workspaceId: UUID,
        body: ParameterSetBody,
    ): EndUserReading = preflight(workspaceId, body).reading

    /**
     * #1135 r3 F1 — the reading of [body], with the read it was made over: the evaluation that follows renders every
     * pinned version from [SetPreflight.session], so what was classified is what runs, mutable drafts included.
     */
    fun preflight(
        workspaceId: UUID,
        body: ParameterSetBody,
    ): SetPreflight = preflightCaptured(body, templates.session(workspaceId))

    /** Classifies a set over the caller's captured template read. */
    fun preflightCaptured(
        body: ParameterSetBody,
        session: TemplateReadSession,
    ): SetPreflight {
        if (body.parameters.any { it.name == SetEndUser.NAME }) return SetPreflight(EndUserReading.UNDECIDED, session)
        val readings =
            body.parameters.mapNotNull { parameter -> parameter.source?.template?.let { ref -> session.bindReading(ref, SetEndUser.NAME) } }
        val reading =
            when {
                BindReading.BINDS in readings -> EndUserReading.READS
                BindReading.UNDECIDED in readings -> EndUserReading.UNDECIDED
                else -> EndUserReading.DOES_NOT_READ
            }
        return SetPreflight(reading, session)
    }

    /**
     * D4 — a surface that evaluates a set ALONE (the REST evaluate, the observed evaluation stream, MCP
     * `parameter_sets_evaluate`) refuses a set that reads the end user, or whose reading is undecided, before any query
     * runs. Called after the surface's own authorization, body, visibility and transport checks. Answers the preflight the
     * surface then evaluates with.
     *
     * @throws DatapipelinesException `parameter.evaluate.end_user_required` (409)
     */
    fun refuseEvaluatedAlone(
        workspaceId: UUID,
        set: ParameterSetVersion,
    ): SetPreflight {
        val preflight = preflight(workspaceId, set.body)
        when (preflight.reading) {
            EndUserReading.READS -> throw SetEndUser.required(SetEndUser.REASON_READS)
            EndUserReading.UNDECIDED -> throw SetEndUser.required(SetEndUser.REASON_UNDECIDED)
            EndUserReading.DOES_NOT_READ -> Unit
        }
        return preflight
    }
}

/**
 * One request's decision about a set version (#1135 r3 F1): its [reading] and the template [session] it was read over.
 * Passed to the evaluator inside an [EvaluationScope], which renders from that session and binds the end user's id only
 * when the reading is [EndUserReading.READS].
 */
class SetPreflight internal constructor(
    val reading: EndUserReading,
    val session: TemplateReadSession,
)

/**
 * What a caller decided before evaluating (#1135 r3 F1, F3): the [preflight] of the set it resolved and the end user's
 * id it may pass. The evaluator then holds to it:
 * - [EndUserReading.READS] binds [endUser] as `:end_user_id` (an identity-safe bind); without one the whole request is
 *   refused `parameter.evaluate.end_user_required` before any selector — never bound as null;
 * - [EndUserReading.UNDECIDED] is refused the same way, reason `undecided`;
 * - [EndUserReading.DOES_NOT_READ] binds nothing for the name, even when [endUser] is given (a dashboard that reads the
 *   end user through its pipelines): a rendered statement that binds it anyway is refused per statement.
 *
 * [UNSCOPED] (no preflight) is the unit suites' shape: the live registry, and [endUser] bound when given.
 */
class EvaluationScope(
    val preflight: SetPreflight?,
    val endUser: EndUserBind? = null,
    val physicalWorker: (() -> AutoCloseable)? = null,
    val checkTemplate: ((co.datapipelines.pipeline.TemplateRef) -> Unit)? = null,
    val onParameter: ((String, ParameterState) -> Unit)? = null,
) {
    override fun toString(): String = "EvaluationScope(reading=${preflight?.reading}, endUser=${endUser != null})"

    companion object {
        val UNSCOPED = EvaluationScope(preflight = null)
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
