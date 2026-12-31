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

    // ---- P8 authoring, site management and live preview UI (#1354 A1–A3) ----------------------------------------
    PAGES_TITLE("pages.ui.pages.title", "Pages"),
    PAGES_NEW_TITLE("pages.ui.pages.new_title", "New page"),
    PAGES_EDIT_TITLE("pages.ui.pages.edit_title", "Edit page"),
    PAGES_CATALOG_TITLE("pages.ui.catalog.title", "Component catalog"),
    SHAPES_TITLE("pages.ui.shapes.title", "Shapes"),
    SHAPES_NEW_TITLE("pages.ui.shapes.new_title", "New shape"),
    SHAPES_EDIT_TITLE("pages.ui.shapes.edit_title", "Edit shape"),
    SITES_TITLE("pages.ui.sites.title", "Sites"),
    SITES_NEW_TITLE("pages.ui.sites.new_title", "New site"),
    SITES_DETAIL_TITLE("pages.ui.sites.detail_title", "Site settings"),
    RECORDS_TITLE("pages.ui.records.title", "Editorial records"),
    RECORDS_NEW_TITLE("pages.ui.records.new_title", "New record"),
    RECORDS_EDIT_TITLE("pages.ui.records.edit_title", "Edit record"),
    FIELD_BODY_LABEL("pages.ui.field.body", "Design JSON"),
    FIELD_DEMO_LABEL("pages.ui.field.demo", "Demo sample values"),
    FIELD_NAME_LABEL("pages.ui.field.name", "Name"),
    FIELD_VALUE_LABEL("pages.ui.field.value", "Setting value"),
    FIELD_SLUG_LABEL("pages.ui.field.slug", "Slug"),
    FIELD_ORIGIN_LABEL("pages.ui.field.origin", "Origin URL"),
    FIELD_ENABLED_LABEL("pages.ui.field.enabled", "Site enabled"),
    FIELD_BRANDING_ALT_LABEL("pages.ui.field.branding_alt", "Logo alt text"),
    FIELD_BRANDING_PNG_LABEL("pages.ui.field.branding_png", "Logo PNG (base64)"),
    FIELD_STORE_LABEL("pages.ui.field.store", "Content store"),
    FIELD_EVIDENCE_ID_LABEL("pages.ui.field.evidence_id", "Recovery evidence ID"),
    FIELD_RECORDS_MODE_LABEL("pages.ui.field.records_mode", "Records mode"),
    FIELD_INPUTS_LABEL("pages.ui.field.inputs", "Preview inputs (JSON)"),
    FIELD_VERSION_LABEL("pages.ui.field.version", "Version"),
    FIELD_EXPOSE_FIRST_LABEL("pages.ui.field.expose_first", "Expose on first release"),
    SECTION_POLICIES("pages.ui.site.policies", "Policies"),
    SECTION_GRANTS("pages.ui.site.grants", "Exposure grants"),
    SECTION_EDITOR_SHAPES("pages.ui.site.editor_shapes", "Editor shapes"),
    SECTION_PAGES("pages.ui.site.pages", "Site pages"),
    SECTION_DIAGNOSTICS("pages.ui.site.diagnostics", "Diagnostics"),
    DIAGNOSTICS_PENDING("pages.ui.site.diagnostics_pending", "Diagnostics pending"),
    SOURCE_CURRENT("pages.ui.site.source_current", "Source current"),
    SOURCE_STALE("pages.ui.site.source_stale", "Source stale"),
    ACTION_OPEN_RECORDS("pages.ui.action.open_records", "Open records"),
    ACTION_EDIT("pages.ui.action.edit", "Edit"),
    ACTION_SAVE("pages.ui.action.save", "Save"),
    ACTION_CREATE("pages.ui.action.create", "Create"),
    ACTION_VALIDATE("pages.ui.action.validate", "Validate"),
    ACTION_REMOVE("pages.ui.action.remove", "Remove"),
    ACTION_CANCEL("pages.ui.action.cancel", "Cancel"),
    ACTION_RELEASE("pages.ui.action.release", "Release version"),
    ACTION_SWITCH("pages.ui.action.switch", "Switch current version"),
    ACTION_DISCARD("pages.ui.action.discard", "Discard version"),
    ACTION_RESTORE("pages.ui.action.restore", "Restore version"),
    ACTION_PURGE("pages.ui.action.purge", "Purge draft"),
    ACTION_ACTIVATE("pages.ui.action.activate", "Activate page on site"),
    ACTION_DEACTIVATE("pages.ui.action.deactivate", "Deactivate page on site"),
    ACTION_RECONCILE("pages.ui.action.reconcile", "Reconcile held workspace"),
    ACTION_PUBLISH("pages.ui.action.publish", "Publish record"),
    ACTION_WITHDRAW("pages.ui.action.withdraw", "Withdraw record"),
    ACTION_ARCHIVE("pages.ui.action.archive", "Archive record"),
    ACTION_START_PREVIEW("pages.ui.action.start_preview", "Start live preview"),
    ACTION_OPEN_PREVIEW_TOP_LEVEL("pages.ui.action.open_preview_top_level", "Open live preview in this window"),
    CONFIRM_LIFECYCLE_HEADING("pages.ui.confirm.lifecycle", "Confirm {action} for version {version}"),
    CONFIRM_SITE_PAGE_HEADING("pages.ui.confirm.site_page", "Confirm {action} for site page"),
    CONFIRM_RECORD_HEADING("pages.ui.confirm.record", "Confirm {action} for record"),
    HELD_STATUS_HEADING("pages.ui.held.heading", "Workspace recovery hold"),
    HELD_STATUS_SUMMARY("pages.ui.held.summary", "This workspace is held pending verified recovery reconciliation."),
    PREVIEW_FORM_TITLE("pages.ui.preview.form_title", "Live preview"),
    PREVIEW_FRAME_TITLE("pages.ui.preview.frame_title", "Live preview of {page}"),
    PREVIEW_STARTING("pages.ui.preview.starting", "Starting live preview..."),
    PREVIEW_FALLBACK_NOTICE(
        "pages.ui.preview.fallback_notice",
        "If the embedded preview does not open automatically, continue below.",
    ),
    ERROR_SUMMARY_HEADING("pages.ui.error.heading", "Could not complete request"),
    ERROR_VALIDATION_FAILED("pages.ui.error.validation", "Fix the highlighted errors and try again."),
    ERROR_LIMIT_EXCEEDED("pages.ui.error.limit_exceeded", "This input exceeds the allowed limit."),
    ERROR_RECOVERY_HOLD("pages.ui.error.recovery_hold", "This workspace is on recovery hold. Reconcile before continuing."),
    ERROR_REQUIREMENT_MISSING("pages.ui.error.requirement_missing", "A required deployment or site setting is missing."),
    ERROR_CONFLICT("pages.ui.error.conflict", "This item changed while you were editing it. Reload and try again."),
    ERROR_BUSY("pages.ui.error.busy", "Pages capacity is busy right now. Try again in a moment."),
    ERROR_AUTHORING_DISABLED("pages.ui.error.authoring_disabled", "Authoring is disabled on this deployment."),
    ERROR_ENROLLMENT_REQUIRED("pages.ui.error.enrollment_required", "Operator enrollment is required before creating sites."),
    ERROR_INCOMPATIBLE("pages.ui.error.incompatible", "The content store marker or binding is incompatible."),
    ERROR_QUOTA("pages.ui.error.quota", "This site has reached its record limit."),
    ERROR_INVALID_ASSET("pages.ui.error.invalid_asset", "The uploaded PNG asset is invalid."),
    ERROR_FORBIDDEN("pages.ui.error.forbidden", "You do not have permission to perform this action."),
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

/** Injectable text binding used by P8 views and overridable in tests to prove every string resolves via [PagesTextKey]. */
fun interface PagesTextProvider {
    fun text(
        key: PagesTextKey,
        arguments: Map<String, String>,
    ): String

    fun text(key: PagesTextKey): String = text(key, emptyMap())

    companion object {
        val ENGLISH: PagesTextProvider = PagesTextProvider(PagesText::english)
    }
}
