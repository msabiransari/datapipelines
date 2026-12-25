package co.datapipelines.pages

/** The outcome of [DesignCompiler.compile]; every refusal carries its HTTP status and §7 code. */
sealed interface CompileResult {
    val status: Int
    val code: String?

    /**
     * A valid body. [plan] is null for a shape. [unmet] lists the plan's requirements the context presentation
     * leaves unmet: reported apart from issues, so the design can still be stored, transferred and released.
     */
    data class Compiled(
        val design: CompiledDesign,
        val plan: RenderPlan?,
        val pins: List<DesignPin>,
        val unmet: List<FieldRequirement>,
    ) : CompileResult {
        override val status: Int get() = PagesErrorCodes.OK
        override val code: String? get() = null
        val requirements: List<FieldRequirement> get() = plan?.requirements.orEmpty()
    }

    /** A submitted body broke the closed contract. [code] is the first issue's. */
    data class Invalid(
        val issues: List<DesignIssue>,
    ) : CompileResult {
        override val code: String get() = issues.first().code
        override val status: Int get() = PagesErrorCodes.status(code)
    }

    /** A release names a draft shape or pipeline pin (409 page.conflict before any probe or write). */
    data class Conflict(
        val issues: List<DesignIssue>,
    ) : CompileResult {
        override val code: String get() = PagesErrorCodes.PAGE_CONFLICT
        override val status: Int get() = PagesErrorCodes.status(code)
    }

    /** A stored body no longer meets the contract (409 page.incompatible). */
    data class Incompatible(
        val issues: List<DesignIssue>,
    ) : CompileResult {
        override val code: String get() = PagesErrorCodes.PAGE_INCOMPATIBLE
        override val status: Int get() = PagesErrorCodes.status(code)
    }

    /** A saved fact exceeds an effective limit: [setting] is the exceeded key (413 page.limit_exceeded). */
    data class LimitRefused(
        val setting: LimitSetting,
        val limit: Long,
    ) : CompileResult {
        override val code: String get() = PagesErrorCodes.PAGE_LIMIT_EXCEEDED
        override val status: Int get() = PagesErrorCodes.status(code)
    }

    /** A required describe could not be answered: no design, plan, pins, requirements or issues (503). */
    data object ProviderUnavailable : CompileResult {
        override val code: String get() = PagesErrorCodes.PAGE_UNAVAILABLE
        override val status: Int get() = PagesErrorCodes.status(code)
    }
}
