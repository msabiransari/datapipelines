package co.datapipelines.pipeline

import co.datapipelines.typesystem.Dialect
import java.util.UUID

/**
 * The pipeline validator's view of the template registry and the Freemarker engine
 * (pipeline-contract §12.6).
 *
 * Same inversion as [DatasourceRegistry]: the engine lives in the `templates` module, which
 * depends on *this* one (§4.2), so the contract is declared here and implemented there.
 *
 * ## Why a dry **render**, not a variable list
 *
 * D3 deleted the template's own `params_schema`: the pipeline's `parameters` map is the
 * single declaration point for template variables. Proving the two agree therefore means
 * actually rendering — a Freemarker template's variable references can be conditional,
 * come from a macro in an imported library, or be built by an expression, and no static
 * scan of the body sees all of them. §7.4 is explicit that validation "dry-renders every
 * referenced template against the pipeline's declared parameters (using defaults where
 * present, type-appropriate sample values otherwise)".
 */
interface TemplateDryRenderer {
    /** Resolves a `{id, version}` reference against the registry, within [workspaceId] (design §3: refs are workspace-local). */
    fun lookup(
        workspaceId: UUID,
        ref: TemplateRef,
    ): TemplateLookup

    /**
     * Renders [ref] against [context] and reports whether it succeeded.
     *
     * [context] is the pipeline's parameter map after defaults and sample values are
     * applied — the same shape the executor builds at run time (§7.1 step 4), so a render
     * that passes here is a render that passes then.
     *
     * Implementations must not let a render failure escape as an exception: a broken
     * template is one §12 failure among possibly many, and §17.2 requires them collected.
     */
    fun dryRender(
        workspaceId: UUID,
        ref: TemplateRef,
        context: Map<String, Any?>,
    ): DryRenderOutcome

    /**
     * 042 B2 — which of [declared] does the referenced template body reference inside `${}`
     * interpolations. A declared parameter is a VALUE and must be referenced as `:name`, bound
     * as a SQL parameter; interpolation is for structure only. Every name returned here fails
     * validation with `template.validation.parameter_interpolated`.
     *
     * [guarded] names (078 A1 — the pipeline's CALCULATOR output keys) are additionally reported
     * from a conditional's test (`<#if x??>`, `<#elseif x>`): a derived value gating SQL
     * structure is the same hole as an interpolated one, one directive earlier.
     *
     * Empty when the body interpolates none of [declared] and conditions on none of [guarded] —
     * including when the reference resolves to no stored version, which [lookup] reports with
     * its own outcome.
     */
    fun interpolatedParameters(
        workspaceId: UUID,
        ref: TemplateRef,
        declared: Set<String>,
        guarded: Set<String> = emptySet(),
    ): List<String>

    /**
     * 072 — every `:name` bind parameter the referenced template body carries.
     *
     * §12.10's ordering rule needs it: a SQL node binding a CALCULATOR node's `context_key` is
     * correct only when it `depends_on` the node that writes it, and that is decidable at save
     * time only if the bind names are visible. The import check needs it too, to refuse a body
     * binding an `org_*` key the receiving deployment does not define.
     *
     * Empty when the reference resolves to no stored version — [lookup] reports that with its
     * own outcome, and returning a failure shape here would duplicate a verdict §12.6 owns.
     */
    fun boundParameters(
        workspaceId: UUID,
        ref: TemplateRef,
    ): List<String>

    /**
     * #1135 D3 — does the referenced template's EXECUTABLE SQL bind `:`[name]? Unlike [boundParameters] (a text scan of
     * one body, which reports a `:word` in a comment and misses a bind inside an imported macro), the answer is read from
     * the parsed structure of the WHOLE pinned closure: the body and, transitively, every library its `imports` pin, every
     * branch of every conditional and every macro's text included, with the dialect's quoted strings and comments left out.
     *
     * [BindReading.UNDECIDED] whenever the closure is not completely resolved or the structure cannot decide it: a pin or an
     * import that resolves to no stored version, a body that does not parse, an expression that names [name] (a bind built
     * by an expression is not static text), an unterminated quote or comment. The default answers UNDECIDED for every pin,
     * so an implementation that does not analyse never claims a template is free of the bind (fail closed).
     */
    fun bindReading(
        workspaceId: UUID,
        ref: TemplateRef,
        name: String,
    ): BindReading = BindReading.UNDECIDED

    /**
     * 7c (#7, §12.13) — the pinned version's script contract, as [ScriptContractView].
     *
     * Null when the reference resolves to no stored version ([lookup] owns the
     * not-found/version-not-found verdicts) or to a non-script type (the caller's
     * `script_template_type` verdict covers it) — a null here must never double-report
     * either. Defaulted so the seam's existing test doubles keep compiling; the templates
     * module's implementation is the only production one.
     */
    fun scriptContract(
        workspaceId: UUID,
        ref: TemplateRef,
    ): ScriptContractView? = null
}

/** [TemplateDryRenderer.bindReading]'s three answers (#1135 D3). */
enum class BindReading {
    /** Some static SQL text of the closure binds the name: a known reader. */
    BINDS,

    /** The closure resolved completely and no static SQL text of it binds the name. */
    DOES_NOT_BIND,

    /** The closure did not resolve completely, or its structure cannot decide; a caller omits the fact and refuses. */
    UNDECIDED,
}

/** What the registry knows about a `{id, version}` reference. */
sealed interface TemplateLookup {
    /** No template with this id exists — §12.6 `template_not_found`. */
    data object TemplateNotFound : TemplateLookup

    /** The id exists but not at this version — §12.6 `template_version_not_found`. */
    data object VersionNotFound : TemplateLookup

    /**
     * Resolved. [dialect] is the template's declared target dialect, checked against the
     * node's source dialect by §12.6 `template_dialect_mismatch` — non-null exactly when
     * [type] is [TemplateType.SQL], per the `chk_type_dialect` invariant (046,
     * template-hierarchy-design §5.1): an `html` template declares no dialect, and §12.6
     * refuses the reference itself with `template_type_mismatch` before any dialect could
     * be compared.
     */
    data class Found(
        val dialect: Dialect?,
        val type: TemplateType = TemplateType.SQL,
    ) : TemplateLookup
}

/**
 * The result of a save-time dry render.
 *
 * Three outcomes, not two, and the split is the contract: §12.6 gives the undeclared-variable
 * case its own code because it is the one an author fixes by declaring a parameter, and gives
 * everything else `template_render_failed` because those are fixed by editing the template.
 * Reporting a type-mismatched built-in as `template_parameter_undeclared` would send the
 * author to the wrong file.
 */
sealed interface DryRenderOutcome {
    /** The template rendered against the pipeline's declared parameters. */
    data object Success : DryRenderOutcome

    /**
     * The render referenced something the pipeline does not declare — §12.6
     * `template_parameter_undeclared` (D3).
     *
     * [variable] is the undefined name when the engine reports one; [detail] is the
     * engine's own message, which reaches the author's error response and must therefore
     * already be safe to echo.
     */
    data class UndeclaredVariable(
        val variable: String?,
        val detail: String,
    ) : DryRenderOutcome

    /**
     * The render failed for any other reason — §12.6 `template_render_failed` (added
     * 2026-08-08).
     *
     * This variant is why [TemplateDryRenderer.dryRender] must not throw: a broken template is
     * one §12 failure among possibly many, and an exception escaping the engine would abort
     * §17.2's exhaustive collection and surface as a 500 for what is an author error.
     */
    data class RenderFailed(
        val detail: String,
    ) : DryRenderOutcome
}
