package co.datapipelines.pages.internal

import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.CompiledDesign
import co.datapipelines.pages.DesignCompiler
import co.datapipelines.pages.DesignIssue
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.LimitSetting
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PlanBinding
import co.datapipelines.pages.PlanComponent
import co.datapipelines.pages.RenderPlan
import co.datapipelines.typesystem.body.StructuredBody
import co.datapipelines.typesystem.body.StructuredBodyDecoder
import co.datapipelines.typesystem.body.StructuredBodyDecoding
import co.datapipelines.typesystem.body.StructuredBodyLimits
import java.security.MessageDigest

/** The production body decoder: strict UTF-8 JSON, no duplicate members, exact numbers, one object root. */
internal object StructuredDecoder : BodyDecoder {
    private const val MAX_DEPTH = 16

    override fun decode(
        bytes: ByteArray,
        maxBytes: Long,
    ): Map<String, Any?>? {
        val decoding = StructuredBodyDecoder(StructuredBodyLimits(maxBytes, MAX_DEPTH)).decode(bytes)
        val body = (decoding as? StructuredBodyDecoding.Decoded)?.body
        return (body as? StructuredBody.ObjectRoot)?.members
    }
}

/**
 * The one compiler behind validate, save, receive and release (#1347). It bounds the raw bytes by max-design-bytes
 * before decoding, decodes once, compiles the closed body and returns the canonical form, plan, pins and
 * requirements, or the distinct refusal.
 */
internal class PagesDesignCompiler(
    private val decoder: BodyDecoder = StructuredDecoder,
) : DesignCompiler {
    override fun compile(
        definition: ByteArray,
        context: CompileContext,
    ): CompileResult {
        if (definition.size.toLong() > context.limits.maxDesignBytes) {
            return CompileResult.LimitRefused(LimitSetting.MAX_DESIGN_BYTES, context.limits.maxDesignBytes)
        }
        val structural = if (context.kind == DesignKind.SHAPE) PagesErrorCodes.SHAPE_INVALID_DESIGN else PagesErrorCodes.PAGE_INVALID_DESIGN
        val state = CompileState(context, decoder, structural)
        val members =
            decoder.decode(definition, context.limits.maxDesignBytes)
                ?: return structuralFailure(context, listOf(DesignIssue("", structural, "Must be one strict UTF-8 JSON object")))
        val root = ObjectReader(members, "", state.issues)
        return try {
            when (context.kind) {
                DesignKind.SHAPE -> finishShape(state, ShapeCompiler(state.issues, state.presentation).compile(root), members)
                DesignKind.PAGE -> finishPage(state, PageCompiler(state).compile(root), members)
            }
        } catch (_: ProviderUnavailableSignal) {
            CompileResult.ProviderUnavailable
        }
    }

    private fun finishShape(
        state: CompileState,
        shape: ShapeModel?,
        members: Map<String, Any?>,
    ): CompileResult {
        if (shape == null || !state.issues.empty) return structuralFailure(state.context, state.issues)
        val design = design(DesignKind.SHAPE, shape.name, members, page = null, shape = shape, plan = null)
        return CompileResult.Compiled(design, plan = null, pins = emptyList(), unmet = emptyList())
    }

    private fun finishPage(
        state: CompileState,
        page: PageModel?,
        members: Map<String, Any?>,
    ): CompileResult {
        state.limitRefusal?.let { return CompileResult.LimitRefused(it, state.context.limits.of(it)) }
        if (page == null || !state.issues.empty) return structuralFailure(state.context, state.issues)
        if (state.context.operation == DesignOperation.RELEASE && state.drafts.isNotEmpty()) {
            return CompileResult.Conflict(state.drafts.toList())
        }
        val plan = plan(page, state)
        val design = design(DesignKind.PAGE, page.name, members, page = page, shape = null, plan = plan)
        return CompileResult.Compiled(design, plan, state.pins.toList(), state.context.presentation.unmetRequirements(plan))
    }

    private fun plan(
        page: PageModel,
        state: CompileState,
    ): RenderPlan {
        val components = page.instances.map { PlanComponent(it.id, it.slot, it.component.wire, it.binding) }
        val bindings =
            page.bindings.values.map { binding ->
                val source = (binding as? BindingModel.Records)?.type ?: "pipeline"
                PlanBinding(binding.id, source, binding.many, binding.required, binding.paging?.size, binding.shape.publicFields)
            }
        return RenderPlan(components, bindings, state.requirements.toList(), page)
    }

    private fun structuralFailure(
        context: CompileContext,
        issues: List<DesignIssue>,
    ): CompileResult = if (context.origin == BodyOrigin.STORED) CompileResult.Incompatible(issues) else CompileResult.Invalid(issues)

    /** A reservation refusal is invalid for every origin; any other stored failure is an incompatible body. */
    private fun structuralFailure(
        context: CompileContext,
        issues: Issues,
    ): CompileResult = if (issues.reservation) CompileResult.Invalid(issues.all) else structuralFailure(context, issues.all)

    private fun design(
        kind: DesignKind,
        name: String,
        members: Map<String, Any?>,
        page: PageModel?,
        shape: ShapeModel?,
        plan: RenderPlan?,
    ): CompiledDesign {
        val canonical =
            StructuredBody
                .ObjectRoot(members)
                .canonical()
                .orEmpty()
                .toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical).joinToString("") { "%02x".format(it) }
        return CompiledDesign(kind, name, canonical, digest, page, shape, plan)
    }
}
