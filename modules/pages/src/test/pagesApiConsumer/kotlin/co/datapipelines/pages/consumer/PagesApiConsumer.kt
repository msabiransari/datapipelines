package co.datapipelines.pages.consumer

import co.datapipelines.pages.CompileContext
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.CompiledDesign
import co.datapipelines.pages.DesignCompiler
import co.datapipelines.pages.FieldCheck
import co.datapipelines.pages.FormatResult
import co.datapipelines.pages.LiveReadDecision
import co.datapipelines.pages.LiveReadPolicy
import co.datapipelines.pages.MeasureResult
import co.datapipelines.pages.PageNavigation
import co.datapipelines.pages.PageRenderer
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesField
import co.datapipelines.pages.PagesPresentation
import co.datapipelines.pages.PagesText
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.RenderAssets
import co.datapipelines.pages.RenderPlan
import co.datapipelines.pages.RenderRequest
import co.datapipelines.pages.RenderResult
import co.datapipelines.pages.SampleResult
import co.datapipelines.pages.SourceReader

/**
 * The public-API consumer of #1347 A1: compiled against the built Pages JAR and Kotlin/JDK alone. Every call reads
 * its result members, so a public signature that names a component model, a style token or a Locale type fails to
 * compile here at the call. The Pages tests drive these functions with their runtime fixtures.
 */
object PagesApiConsumer {
    /** What a compile produced, in the consumer's own terms. */
    data class Compiled(
        val status: Int,
        val code: String?,
        val issues: List<Pair<String, String>>,
        val pins: List<String>,
        val requirements: List<String>,
        val unmet: List<String>,
        val plan: RenderPlan?,
        val limit: String?,
        val digest: String?,
    )

    fun compile(
        compiler: DesignCompiler,
        definition: ByteArray,
        context: CompileContext,
    ): Compiled =
        when (val result = compiler.compile(definition, context)) {
            is CompileResult.Compiled -> {
                Compiled(
                    status = result.status,
                    code = result.code,
                    issues = emptyList(),
                    pins = result.pins.map { "${it.family}:${it.name}@${it.version}" },
                    requirements = result.requirements.map { "${it.path}=${it.setting}" },
                    unmet = result.unmet.map { it.path },
                    plan = result.plan,
                    limit = null,
                    digest = result.design.digest,
                )
            }

            is CompileResult.Invalid -> {
                refused(result.status, result.code, result.issues.map { it.path to it.code })
            }

            is CompileResult.Conflict -> {
                refused(result.status, result.code, result.issues.map { it.path to it.code })
            }

            is CompileResult.Incompatible -> {
                refused(result.status, result.code, result.issues.map { it.path to it.code })
            }

            is CompileResult.LimitRefused -> {
                refused(result.status, result.code, emptyList()).copy(limit = result.setting.key)
            }

            CompileResult.ProviderUnavailable -> {
                refused(result.status, result.code, emptyList())
            }
        }

    private fun refused(
        status: Int,
        code: String?,
        issues: List<Pair<String, String>>,
    ) = Compiled(status, code, issues, emptyList(), emptyList(), emptyList(), plan = null, limit = null, digest = null)

    /** One live-read decision: the arm, its typed reason, and what it does to the response. */
    data class Decided(
        val arm: String,
        val reason: String?,
        val rows: List<Map<String, PagesValue?>>,
        val decision: String,
    )

    fun read(
        reader: SourceReader,
        request: ReadRequest,
        required: Boolean,
    ): Decided {
        val outcome = reader.read(request)
        val decision =
            when (val decided = LiveReadPolicy.decide(outcome, required)) {
                LiveReadDecision.Render -> "render"
                LiveReadDecision.UnavailableBlock -> "unavailable-block"
                is LiveReadDecision.Refuse -> "refuse ${decided.status} ${decided.code} discard=${decided.discardBuffered}"
            }
        return when (outcome) {
            is ReadOutcome.Rows -> Decided("rows", null, drain(outcome), decision)
            is ReadOutcome.Permanent -> Decided("permanent", outcome.reason.name, emptyList(), decision)
            is ReadOutcome.Temporary -> Decided("temporary", outcome.reason.name, emptyList(), decision)
            is ReadOutcome.ProjectedBytesExceeded -> Decided("projected-bytes", null, emptyList(), decision)
        }
    }

    private fun drain(outcome: ReadOutcome.Rows): List<Map<String, PagesValue?>> =
        outcome.rows.use { rows -> generateSequence { rows.next() }.toList() }

    /** The presentation port: settings, one validation, one formatted value and one message. */
    data class Presented(
        val languageTag: String,
        val direction: String,
        val zoneId: String,
        val currency: String?,
        val check: String,
        val formatted: String?,
        val message: String,
    )

    fun present(
        presentation: PagesPresentation,
        field: PagesField,
        shape: List<PagesField>,
        value: PagesValue?,
    ): Presented {
        val settings = presentation.settings
        val check =
            when (presentation.validateField(field, shape)) {
                FieldCheck.Valid -> "valid"
                FieldCheck.LocalCurrencyMissing -> "local-currency-missing"
                is FieldCheck.InvalidDescriptor -> "invalid"
                FieldCheck.LimitExceeded -> "limit"
            }
        val formatted = (presentation.format(field, value) as? FormatResult.Formatted)?.value?.text
        return Presented(
            settings.languageTag,
            settings.direction.attribute,
            settings.zoneId,
            settings.domesticCurrency,
            check,
            formatted,
            PagesText.english(PagesTextKey.DEMO_READERS),
        )
    }

    /** One render's body text, or the name of its refusal. */
    fun render(
        renderer: PageRenderer,
        request: RenderRequest,
    ): String =
        when (val result = renderer.render(request)) {
            is RenderResult.Html -> result.text
            RenderResult.Overflow -> "overflow:${RenderResult.Overflow.setting}"
            is RenderResult.InvalidAsset -> "invalid-asset"
            is RenderResult.ValueRejected -> "rejected:${result.path}"
        }

    /** The canonical measurement: the exact length, or -1 for overflow. */
    fun measure(
        renderer: PageRenderer,
        plan: RenderPlan,
        assets: RenderAssets,
        presentation: PagesPresentation,
        navigation: PageNavigation,
        limit: Long,
    ): Long =
        when (val result = renderer.measureCanonical(plan, assets, presentation, navigation, limit)) {
            is MeasureResult.Fits -> result.length
            MeasureResult.Overflow -> -1
        }

    data class Frame(
        val status: Int,
        val code: String?,
        val policy: String,
        val bytes: ByteArray,
    )

    private fun SampleResult.Document.frame(): Frame = Frame(status, code, contentSecurityPolicy, body)

    fun status(
        status: Int,
        presentation: PagesPresentation,
        setting: String? = null,
    ): Frame =
        Pages
            .statusDocuments()
            .render(
                status,
                PagesTextKey.STATUS_LIMIT_EXCEEDED,
                PagesTextKey.NAVIGATION_ERROR,
                setting,
                presentation,
            ).frame()

    fun sample(
        design: CompiledDesign,
        presentation: PagesPresentation,
        limit: Long,
    ): Frame =
        when (val result = Pages.sampleRenderer().render(design, presentation, null, 1, limit)) {
            is SampleResult.Document -> result.frame()
            SampleResult.Overflow -> status(413, presentation, SampleResult.Overflow.setting)
        }
}
