package co.datapipelines.pages

/**
 * The closed inventory of Pages interface text (#1347, behavior record lines 582–591). [key] is the message name;
 * [english] the en-US text, whose `{name}` placeholders are the only arguments the text accepts. P12 adds the
 * other packs under the same keys.
 */
enum class PagesTextKey(
    val key: String,
    val english: String,
) {
    // ---- saved samples (B §4 Saved sample data) -----------------------------------------------------------------
    DEMO_VERSION("pages.demo.version", "Version {version}"),
    DEMO_SAMPLE_DATA("pages.demo.sample_data", "Sample data"),
    DEMO_NO_SAMPLES("pages.demo.no_samples", "No sample data"),
    DEMO_READERS(
        "pages.demo.readers",
        "Use synthetic values. Anyone entitled to this design, including a promotion receiver, can read the saved samples.",
    ),

    // ---- pager, states and landmarks ----------------------------------------------------------------------------
    NEXT("pages.next", "Next"),
    PREVIOUS("pages.previous", "Previous"),
    POSITION("pages.position", "Page {page}"),
    PAGER_LABEL("pages.pager.label", "Pages of results"),
    EMPTY("pages.empty", "Nothing to show yet."),
    UNAVAILABLE("pages.unavailable", "This content is unavailable right now."),
    NAVIGATION_LABEL("pages.navigation.label", "Site navigation"),
    ASIDE_LABEL("pages.aside.label", "Related content"),
    LIST_LINK("pages.list.link", "Open {item}"),
    RAIL_LINK("pages.rail.link", "Open page {page}"),
    FRAME_TITLE("pages.frame.title", "Saved version of {page}"),

    // ---- GET filters (B §4 GET form) ----------------------------------------------------------------------------
    FILTERS_LABEL("pages.filters.label", "Filters"),
    FILTERS_SUBMIT("pages.filters.submit", "Apply filters"),
    INPUT_UTC("pages.input.utc", "Time in UTC"),
    INPUT_ANY("pages.input.any", "Any"),
    INPUT_TRUE("pages.input.true", "Yes"),
    INPUT_FALSE("pages.input.false", "No"),

    // ---- presentation -------------------------------------------------------------------------------------------
    CURRENCY_UNCONFIGURED(
        "pages.currency_unconfigured",
        "This page shows local amounts, and the deployment has no currency configured.",
    ),

    // ---- typed invalid input (B §4 parameters) ------------------------------------------------------------------
    INVALID_REQUIRED("pages.invalid.required", "Enter a value for {field}."),
    INVALID_TYPE("pages.invalid.type", "Enter a valid value for {field}."),
    INVALID_RANGE("pages.invalid.range", "Enter a value for {field} within the allowed range."),
    INVALID_CHOICE("pages.invalid.choice", "Choose one of the listed values for {field}."),
    INVALID_LENGTH("pages.invalid.length", "Shorten the value for {field}."),
    INVALID_REPEATED("pages.invalid.repeated", "Give {field} only once."),
    INVALID_UNDECLARED("pages.invalid.undeclared", "This page does not accept {field}."),
    INVALID_PAGE("pages.invalid.page", "Choose a page between 1 and 1000."),
    INVALID_SLUG("pages.invalid.slug", "This address does not name a page."),
    INVALID_SELECTOR("pages.invalid.selector", "{field} is chosen by the server and cannot be set here."),

    // ---- status and refusal documents (B §7) --------------------------------------------------------------------
    STATUS_BAD_REQUEST("pages.status.bad_request", "The sample request is invalid."),
    STATUS_UNAUTHORIZED("pages.status.unauthorized", "Sign in to view this sample."),
    STATUS_FORBIDDEN("pages.status.forbidden", "Access to this sample is denied."),
    STATUS_CHANGED("pages.status.changed", "This version has changed. Select it again."),
    STATUS_NOT_FOUND("pages.status.not_found", "Page not found"),
    STATUS_UNAVAILABLE("pages.status.unavailable", "This page is unavailable. Try again shortly."),
    STATUS_LIMIT_EXCEEDED("pages.status.limit_exceeded", "This page is larger than this deployment allows."),
    STATUS_REQUIREMENT_MISSING("pages.status.requirement_missing", "This page needs a setting the deployment lacks."),
    STATUS_INCOMPATIBLE("pages.status.incompatible", "The saved sample no longer matches this design."),
    STATUS_BUSY("pages.status.busy", "Too many requests. Try again in a moment."),
    STATUS_FAULT("pages.status.fault", "Something went wrong while building this page."),
    STATUS_CODE("pages.status.code", "Code: {code}"),
    STATUS_SETTING("pages.status.setting", "Setting: {setting}"),

    // ---- workspace, preview and site errors ---------------------------------------------------------------------
    LENS_UNAVAILABLE("pages.lens.unavailable", "Pages are unavailable in this view right now."),
    NAVIGATION_ERROR("pages.navigation.error", "This page could not be opened."),
    EXCHANGE_FALLBACK("pages.preview.exchange_fallback", "The live preview could not start. Open it again."),
    TEMPORARY_REFUSAL("pages.refusal.temporary", "This action is unavailable right now. Try again shortly."),
    SITE_CONFLICT("pages.site.conflict", "The site changed while you were working. Reload and try again."),
    ;

    /** The placeholder names [english] declares, in order of first use. */
    val placeholders: List<String>
        get() =
            PLACEHOLDER
                .findAll(english)
                .map { it.groupValues[1] }
                .distinct()
                .toList()

    private companion object {
        val PLACEHOLDER = Regex("\\{([a-z_]+)\\}")
    }
}

/** Resolves [PagesTextKey]s. Arguments are plain text: escape the result once, for where it is printed. */
object PagesText {
    /**
     * The English text of [key] with each placeholder replaced by its argument. Raises [IllegalArgumentException]
     * when an argument is missing or [arguments] names one the text does not declare, so a caller cannot print a
     * value (such as an unknown total) the text has no place for.
     */
    fun english(
        key: PagesTextKey,
        arguments: Map<String, String> = emptyMap(),
    ): String {
        val declared = key.placeholders.toSet()
        require(arguments.keys == declared) {
            "'${key.key}' takes ${declared.sorted()}, not ${arguments.keys.sorted()}"
        }
        return declared.fold(key.english) { text, name -> text.replace("{$name}", arguments.getValue(name)) }
    }

    /** The key named [name], or null when the inventory has none. */
    fun key(name: String): PagesTextKey? = PagesTextKey.entries.firstOrNull { it.key == name }
}
