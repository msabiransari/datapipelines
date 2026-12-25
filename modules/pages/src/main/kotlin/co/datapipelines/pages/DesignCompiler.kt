package co.datapipelines.pages

import co.datapipelines.pages.internal.PageModel
import co.datapipelines.pages.internal.ShapeModel

/** The two closed bodies of behavior record §4. */
enum class DesignKind {
    PAGE,
    SHAPE,
}

/** The operation a compile serves. Save and receive never execute; release adds the draft-pin rule. */
enum class DesignOperation {
    VALIDATE,
    SAVE,
    RECEIVE,
    RELEASE,
}

/**
 * Where the bytes come from. A [SUBMITTED] body that breaks a structural or count rule is invalid (400); a
 * [STORED] one is incompatible (409) or, for a limit the deployment lowered, refused with that setting (413).
 */
enum class BodyOrigin {
    SUBMITTED,
    STORED,
}

private const val COMPONENTS_CEILING = 32L
private const val BINDINGS_CEILING = 4L
private const val ROWS_CEILING = 100L
private const val PROJECTED_BYTES_CEILING = 1_048_576L
private const val DESIGN_BYTES_CEILING = 262_144L

/** The five execution limits a compile checks, with their §4 setting names and ceilings. */
enum class LimitSetting(
    val key: String,
    val ceiling: Long,
) {
    MAX_COMPONENTS("max-components", COMPONENTS_CEILING),
    MAX_BINDINGS("max-bindings", BINDINGS_CEILING),
    MAX_ROWS("max-rows", ROWS_CEILING),
    MAX_PROJECTED_BYTES("max-projected-bytes", PROJECTED_BYTES_CEILING),
    MAX_DESIGN_BYTES("max-design-bytes", DESIGN_BYTES_CEILING),
}

/** The caller's effective limits. Each is positive and at most its ceiling; the defaults are the ceilings. */
data class DesignLimits(
    val maxComponents: Long = LimitSetting.MAX_COMPONENTS.ceiling,
    val maxBindings: Long = LimitSetting.MAX_BINDINGS.ceiling,
    val maxRows: Long = LimitSetting.MAX_ROWS.ceiling,
    val maxProjectedBytes: Long = LimitSetting.MAX_PROJECTED_BYTES.ceiling,
    val maxDesignBytes: Long = LimitSetting.MAX_DESIGN_BYTES.ceiling,
) {
    init {
        LimitSetting.entries.forEach { setting ->
            val value = of(setting)
            require(value in 1..setting.ceiling) { "${setting.key} must be in 1..${setting.ceiling}, got $value" }
        }
    }

    /** The effective value of [setting]. */
    fun of(setting: LimitSetting): Long =
        when (setting) {
            LimitSetting.MAX_COMPONENTS -> maxComponents
            LimitSetting.MAX_BINDINGS -> maxBindings
            LimitSetting.MAX_ROWS -> maxRows
            LimitSetting.MAX_PROJECTED_BYTES -> maxProjectedBytes
            LimitSetting.MAX_DESIGN_BYTES -> maxDesignBytes
        }
}

/** An authored `name@version` reference, before resolution. */
data class ObjectReference(
    val name: String,
    val version: Int,
)

/**
 * A resolved pin: the object family (`shape` or `pipeline`), its canonical scoped name, exact version, whether that
 * version is released and its body digest. The compiler builds every pin it returns through dependency-contract's
 * `DeclaredPin`, so the identity and version here are the declared ones.
 */
data class DesignPin(
    val family: String,
    val name: String,
    val version: Int,
    val released: Boolean,
    val digest: String,
)

/** What the resolver found for a shape reference. */
sealed interface ShapeResolution {
    /** [definition] is the stored shape body the pin names. */
    class Resolved(
        val pin: DesignPin,
        definition: ByteArray,
    ) : ShapeResolution {
        private val bytes = definition.copyOf()
        val definition: ByteArray get() = bytes.copyOf()
    }

    data object NotFound : ShapeResolution

    data object Unavailable : ShapeResolution
}

/** What the resolver found for a pipeline reference. */
sealed interface PipelineResolution {
    data class Resolved(
        val pin: DesignPin,
    ) : PipelineResolution

    data object NotFound : PipelineResolution

    data object Unavailable : PipelineResolution
}

/** Resolves authored references under the verified workspace. P2 supplies the repository-backed implementation. */
interface DesignResolver {
    fun shape(
        workspaceId: String,
        reference: ObjectReference,
    ): ShapeResolution

    fun pipeline(
        workspaceId: String,
        reference: ObjectReference,
    ): PipelineResolution
}

/**
 * The verified context of one compile: workspace, operation and origin, the effective limits, the resolver and
 * reader for references, and the deployment presentation descriptors are validated against.
 */
data class CompileContext(
    val workspaceId: String,
    val kind: DesignKind,
    val operation: DesignOperation,
    val origin: BodyOrigin,
    val limits: DesignLimits,
    val resolver: DesignResolver,
    val reader: SourceReader,
    val presentation: PagesPresentation,
)

/**
 * One diagnostic: the field or instance [path] (a JSON pointer into the body), the §7 [code], the component
 * [instance] when the path is inside one, and a plain [message].
 */
data class DesignIssue(
    val path: String,
    val code: String,
    val message: String,
    val instance: String? = null,
)

/** The kinds of local requirement a plan can carry. */
enum class RequirementKind {
    /** A displayed local-money field needs `datapipelines.org.currency.code`. */
    DOMESTIC_CURRENCY,
}

/** A requirement of one displayed field: where it is displayed and the deployment setting it needs. */
data class FieldRequirement(
    val path: String,
    val kind: RequirementKind,
    val setting: String,
)

/** A compiled body: its canonical bytes and digest, and the typed summary of a page or a shape. */
class CompiledDesign internal constructor(
    val kind: DesignKind,
    val name: String,
    canonical: ByteArray,
    val digest: String,
    internal val page: PageModel?,
    internal val shape: ShapeModel?,
    internal val plan: RenderPlan?,
) {
    private val canonicalBytes = canonical.copyOf()

    /** The canonical UTF-8 serialization: sorted object keys, preserved array order, exact numbers. */
    val canonical: ByteArray get() = canonicalBytes.copyOf()

    /** The page's site, route, layout, policy and IDs, or null for a shape. */
    val pageSummary: PageSummary? get() = page?.summary

    /** The shape's fields and projections, or null for a page. */
    val shapeSummary: ShapeSummary? get() = shape?.summary
}

/** What a page body declares, in body order. */
data class PageSummary(
    val site: String,
    val route: String,
    val title: String,
    val layout: String,
    val accessPolicy: String,
    val instanceIds: List<String>,
    val bindingIds: List<String>,
    val parameterIds: List<String>,
    val hasDemo: Boolean,
)

/** What a shape body declares. */
data class ShapeSummary(
    val fields: List<PagesField>,
    val publicProjection: List<String>,
    val editorProjection: List<String>,
)

/** One component of the plan, in document reading order. */
data class PlanComponent(
    val instanceId: String,
    val slot: String,
    val component: String,
    val bindingId: String?,
)

/** One binding of the plan: its public fields in shape order, cardinality and paging. */
data class PlanBinding(
    val id: String,
    val source: String,
    val many: Boolean,
    val required: Boolean,
    val pageSize: Int?,
    val fields: List<PagesField>,
)

/**
 * The ordered render plan of a compiled page: components in reading order, the bindings they read and the
 * displayed fields' local requirements. A requirement stays in the plan whether or not the current deployment
 * meets it, and with zero rows; [PagesPresentation.unmetRequirements] evaluates it.
 */
class RenderPlan internal constructor(
    val components: List<PlanComponent>,
    val bindings: List<PlanBinding>,
    val requirements: List<FieldRequirement>,
    internal val page: PageModel,
)

/** Compiles the closed bodies of behavior record §4 for validate, save, receive and release. */
fun interface DesignCompiler {
    /** Compiles [definition], the raw UTF-8 bytes, in [context]. Checks max-design-bytes before decoding. */
    fun compile(
        definition: ByteArray,
        context: CompileContext,
    ): CompileResult
}
