package co.datapipelines.web.api

import co.datapipelines.parameters.SetEndUser
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.SearchNeedle
import co.datapipelines.scheduler.ScheduleErrorCodes
import co.datapipelines.visualization.DashboardEndUserText
import org.springframework.http.HttpStatus

/**
 * Code → HTTP status, and code → `user_message`, for the whole
 * [pipeline-contract §13](../../../../../../../docs/pipeline-contract.md) catalog.
 *
 * §13's tables carry an `HTTP` column, but no module turns it into code: `DatapipelinesException`
 * has a `code` and no status, and only `auth`'s subclasses carry one. The REST surface is the
 * layer that must answer "what status is this", so the mapping lives here — once, not once per
 * controller. `ApiErrorCatalogSpecDriftTest` parses §13's own tables (plus rest-api §7.6's
 * `result.*` table) and fails the build if this object and the documents ever disagree, in either
 * direction, so the table stays the authority and this stays its projection.
 *
 * ## Status resolution
 * Most families are uniform, so the rule is family-default plus explicit exceptions rather than
 * ninety hand-written rows — a table that repeats `400` thirty times invites a typo nobody sees.
 * `pipeline.validation.*` is uniformly 400 (§13's own "All validation errors use HTTP 400"),
 * `pipeline.staging.*` uniformly 500, `template.validation.*` uniformly 400. Everything whose
 * status is *not* its family default is listed in [EXCEPTIONS] explicitly.
 *
 * ## `user_message` (rest-api §4.2)
 * The envelope requires a non-technical message on every error. Writing ninety bespoke sentences
 * would produce ninety strings that drift from the codes they explain; instead each *family* has
 * one honest, actionable sentence, with per-code overrides where the family sentence would be
 * unhelpfully vague. `AuthException` carries its own `userMessage` and never reaches this table.
 */
object ApiErrorCatalog {
    /**
     * The status for [code]. Unknown codes are 500 — an uncatalogued code is a defect, and
     * reporting it as a client error would blame the caller for our bug.
     */
    fun statusFor(code: String): HttpStatus = EXCEPTIONS[code] ?: familyDefault(code)

    /**
     * The status for [code] as raised with [details]: a code whose §13 row documents a status per `details.reason`
     * answers that reason's status; every other code is [statusFor] — one code, one status. Today one code is
     * conditional: §13.23 `dashboard.end_user.refused` (#1124) is 403 for `caller_may_not_send`, 400 otherwise.
     */
    fun statusFor(
        code: String,
        details: Map<String, Any?>,
    ): HttpStatus = REASON_STATUSES[code]?.get(details["reason"]) ?: statusFor(code)

    /** Every status [code] may answer — the reason-dependent ones beside [statusFor]'s; one for an ordinary code. */
    fun statusesFor(code: String): Set<HttpStatus> = setOf(statusFor(code)) + REASON_STATUSES[code]?.values.orEmpty()

    /** Code → `details.reason` → status, for the codes whose §13 row names more than one status (`400 / 403`). */
    private val REASON_STATUSES: Map<String, Map<String, HttpStatus>> =
        mapOf(
            // #1124 D2: a caller that may not name an end user is refused 403, judged before the value is read;
            // a malformed value from a caller that may send it is the request's own fault, 400.
            PipelineErrorCodes.Dashboard.END_USER_REFUSED to mapOf(END_USER_REASON_CALLER to HttpStatus.FORBIDDEN),
        )

    /** The non-technical `user_message` for [code] (rest-api §4.2). */
    fun userMessageFor(code: String): String =
        USER_MESSAGE_OVERRIDES[code]
            ?: FAMILY_USER_MESSAGE.entries.firstOrNull { code.startsWith(it.key) }?.value
            ?: GENERIC_USER_MESSAGE

    /**
     * The public docs page for [code] (rest-api §4.2 `doc_url`).
     *
     * Delegates to `auth`'s derivation rather than re-deriving it: two spellings of the same URL
     * is one spelling too many, and `auth`'s writer already emits errors on this API.
     */
    fun docUrl(code: String): String =
        co.datapipelines.auth.AuthErrorCodes
            .docUrl(code)

    private fun familyDefault(code: String): HttpStatus =
        FAMILY_DEFAULTS.entries.firstOrNull { code.startsWith(it.key) }?.value ?: HttpStatus.INTERNAL_SERVER_ERROR

    /** Family prefix → the status the overwhelming majority of that family's codes carry. */
    private val FAMILY_DEFAULTS: Map<String, HttpStatus> =
        linkedMapOf(
            "pipeline.validation." to HttpStatus.BAD_REQUEST,
            "pipeline.import." to HttpStatus.BAD_REQUEST,
            "pipeline.execution." to HttpStatus.INTERNAL_SERVER_ERROR,
            "pipeline.node." to HttpStatus.INTERNAL_SERVER_ERROR,
            "pipeline.staging." to HttpStatus.INTERNAL_SERVER_ERROR,
            // The versioning lifecycle (versioning.md): every one of these is a state or
            // precondition conflict — a stale content hash, a release with no draft, a
            // promotion of something not released or not newer. §13 documents them all 409.
            "pipeline.version." to HttpStatus.CONFLICT,
            "pipeline.release." to HttpStatus.CONFLICT,
            "pipeline.promotion." to HttpStatus.CONFLICT,
            // 140 §13.17 — release refused because a check on the version failed: a state
            // conflict on the release path, same class as the lifecycle rows above.
            "pipeline.check." to HttpStatus.CONFLICT,
            // 7c §13.18 — the SCRIPT node's execution-time refusals: node failures in a run,
            // 500 like the pipeline.node family; the two gateway-class rows are EXCEPTIONS below.
            "pipeline.script." to HttpStatus.INTERNAL_SERVER_ERROR,
            // versioning §5.5: the authoring capability refusal — a promotion receiver's
            // write path refuses, naming the reason. §13.13 documents both mirrors 403.
            "pipeline.authoring." to HttpStatus.FORBIDDEN,
            "template.authoring." to HttpStatus.FORBIDDEN,
            "auth.api_key." to HttpStatus.UNAUTHORIZED,
            // versioning §10.6 — the promotion peer credential. Not a principal and not an
            // API key, so it gets its own family rather than borrowing `auth.api_key.`.
            "auth.promotion." to HttpStatus.UNAUTHORIZED,
            "auth.session." to HttpStatus.UNAUTHORIZED,
            // #215 — the undeclared-permission refusal (was `auth.scope.insufficient`, retired).
            "auth.permission." to HttpStatus.FORBIDDEN,
            "auth.csrf." to HttpStatus.FORBIDDEN,
            "auth.login." to HttpStatus.FORBIDDEN,
            "auth.password." to HttpStatus.FORBIDDEN,
            "datasource.validation." to HttpStatus.BAD_REQUEST,
            "template.validation." to HttpStatus.BAD_REQUEST,
            "template.version." to HttpStatus.CONFLICT,
            // #517 §13.9 — the template family's release-plan refusals (release-dependencies record §14): a state
            // conflict like every other family's `release.` prefix; the 428/400/422 rows are EXCEPTIONS below.
            "template.release." to HttpStatus.CONFLICT,
            "result." to HttpStatus.INTERNAL_SERVER_ERROR,
            "workspace." to HttpStatus.FORBIDDEN,
            // 074 §13.14 — the request validator is the biggest half of the family and every
            // one of its codes is a 400, so 400 is the honest default; the publish-time and
            // resolution-time refusals each name their own status in EXCEPTIONS below.
            // #786 §13.14 — the API version lifecycle and its release are state conflicts, the pipeline.version. /
            // pipeline.release. shape; listed BEFORE the family's 400 so the first matching prefix is the specific one.
            "endpoint.version." to HttpStatus.CONFLICT,
            "endpoint.release." to HttpStatus.CONFLICT,
            "endpoint." to HttpStatus.BAD_REQUEST,
            // #9 §13.19 — the scheduler's save-time validation: every one is the caller's request, 400.
            "schedule.validation." to HttpStatus.BAD_REQUEST,
            // #9 §13.19 — the rest of the family is a state conflict (a taken name, a stale
            // revision, an overlap, a block, the per-workspace cap); the two 404s are EXCEPTIONS.
            "schedule." to HttpStatus.CONFLICT,
            // #194 §13.20 — the parameter engine. Save-time validation and the evaluate request's own
            // refusals are the caller's (400); the lifecycle rows are the template.* twins (409 state
            // conflicts, 403 authoring, 400 import). The per-parameter evaluate codes are never a
            // response status (NEVER_RETURNED_LIVE); the 404, 409, 413 and 504 rows are EXCEPTIONS.
            "parameter.validation." to HttpStatus.BAD_REQUEST,
            "parameter.evaluate." to HttpStatus.BAD_REQUEST,
            "parameter.version." to HttpStatus.CONFLICT,
            "parameter.release." to HttpStatus.CONFLICT,
            "parameter.import." to HttpStatus.BAD_REQUEST,
            "parameter.authoring." to HttpStatus.FORBIDDEN,
            // #10 L1a §13.22/§13.23 — the two dashboard artifacts, the parameter.* shape: save-time validation 400,
            // the lifecycle and the release gate 409, import 400, authoring 403. Every other status (404, 409s
            // under a 400 family, 410, 413, 422, 429 and the key kind's 403) is an explicit row below.
            "visualization.validation." to HttpStatus.BAD_REQUEST,
            "visualization.version." to HttpStatus.CONFLICT,
            "visualization.release." to HttpStatus.CONFLICT,
            "visualization.import." to HttpStatus.BAD_REQUEST,
            "visualization.authoring." to HttpStatus.FORBIDDEN,
            "dashboard.validation." to HttpStatus.BAD_REQUEST,
            "dashboard.version." to HttpStatus.CONFLICT,
            "dashboard.release." to HttpStatus.CONFLICT,
            "dashboard.import." to HttpStatus.BAD_REQUEST,
            "dashboard.authoring." to HttpStatus.FORBIDDEN,
            // L5 §13.23 — the dashboard bindings' own validation row (a folder outside the caller's
            // tree or off the grammar), the caller's request: 400 like its validation cousins.
            "dashboard.binding." to HttpStatus.BAD_REQUEST,
            // #1124 §13.23 — the end user's id on the runtime routes: a malformed header and a missing one are the
            // request's fault (400); `refused` from a caller that may not send it is 403 by REASON_STATUSES above.
            "dashboard.end_user." to HttpStatus.BAD_REQUEST,
            // #279 §13.21 — the request-body cap: one code, and it IS the 413 (the family has no
            // other status to default away from), wired explicitly so the code owns a row rather
            // than being absorbed by the catalog's unknown-code 500.
            "request." to HttpStatus.CONTENT_TOO_LARGE,
            // #464 §13.24 — the navigation trees: the family's one caller refusal is the invalid
            // request or continuation (400); the two 503s are explicit rows below.
            "navigation." to HttpStatus.BAD_REQUEST,
            // #875 — the dependency trees: the family's one caller refusal is the invalid request (400); the two 503s are
            // explicit rows below. A hidden or absent root answers its own family's not-found, never a code here.
            "dependencies." to HttpStatus.BAD_REQUEST,
        )

    /**
     * The table itself is [EXCEPTION_STATUSES], file-private at the foot of this file: extracting it keeps
     * the object under the LargeClass limit. Both consumers — [statusFor]'s lookup and [GATEWAY_CODES]'s
     * derivation — read the same entries in the same order as when the table was declared here.
     */
    private val EXCEPTIONS: Map<String, HttpStatus> = EXCEPTION_STATUSES

    /**
     * `pipeline.execution.instance_lost` is recorded by the crash sweep and **never returned
     * live** (§13.4 marks its HTTP column `—`). It is listed here so the drift test can assert
     * the exclusion is deliberate rather than an omission.
     */
    val NEVER_RETURNED_LIVE: Set<String> =
        setOf(
            PipelineErrorCodes.Execution.INSTANCE_LOST,
            PipelineErrorCodes.TypeMapping.UNKNOWN_SOURCE_TYPE,
            PipelineErrorCodes.TypeMapping.SQL_VARIANT,
            // §13.13 (7e) — a WARNING in the release response's `warnings`, never an error
            // status: a fact edit never blocks a release (transform-nodes design §8.2).
            PipelineErrorCodes.Versioning.RELEASE_TEMPLATE_NEEDS_REVIEW,
            // §13.20 (#194) — the evaluate's per-parameter codes: reported in `state.errors[]` of a
            // 200 evaluate (its `valid` false), never as the response's status.
            PipelineErrorCodes.Parameters.EVALUATE_TOO_MANY_VALUES,
            PipelineErrorCodes.Parameters.EVALUATE_TOO_MANY_BINDS,
            PipelineErrorCodes.Parameters.EVALUATE_SELECTOR_ROWS_INVALID,
            PipelineErrorCodes.Parameters.EVALUATE_INVALID_VALUE_TYPE,
            PipelineErrorCodes.Parameters.EVALUATE_CONSTRAINT_VIOLATION,
            PipelineErrorCodes.Parameters.EVALUATE_REQUIRED_MISSING,
            PipelineErrorCodes.Parameters.EVALUATE_TOO_MANY_OPTIONS,
            PipelineErrorCodes.Parameters.EVALUATE_INPUT_SOURCE_MULTIPLE_ROWS,
            PipelineErrorCodes.Parameters.EVALUATE_SELECTOR_VALUE_TYPE_MISMATCH,
            PipelineErrorCodes.Parameters.EVALUATE_SELECTORS_SATURATED,
            // §13.25 (#785) — the managed lake's fence codes: raised inside DP's own catalog writes, which no
            // route reaches before P8. They have no family default, so `statusFor` answers 500 for them.
            PipelineErrorCodes.Lake.CATALOG_FENCED,
            PipelineErrorCodes.Lake.CATALOG_RESTORING,
            PipelineErrorCodes.Lake.CATALOG_OUTCOME_UNKNOWN,
            // §13.25 (#798) — the definitions' lifecycle and apply outcomes: the service has no route before P8.
            PipelineErrorCodes.Lake.DEFINITION_NOT_FOUND,
            PipelineErrorCodes.Lake.DEFINITION_NOT_DRAFT,
            PipelineErrorCodes.Lake.DEFINITION_NOT_RELEASED,
            PipelineErrorCodes.Lake.DEFINITION_VERSION_CONFLICT,
            PipelineErrorCodes.Lake.DEFINITION_INVALID_BODY,
            PipelineErrorCodes.Lake.DEFINITION_NAME_TAKEN,
            PipelineErrorCodes.Lake.DEFINITION_APPLIED_VERSION,
            // §13.25 (#820) — draft/release refusal against an unapplied current release; no route before P8.
            PipelineErrorCodes.Lake.DEFINITION_UNAPPLIED_RELEASE,
            PipelineErrorCodes.Lake.DEFINITION_REVIEWED_CHANGE,
            PipelineErrorCodes.Lake.DEFINITION_BREAKING_CHANGE,
            PipelineErrorCodes.Lake.DEFINITION_DRIFT,
            PipelineErrorCodes.Lake.DEFINITION_TABLE_BUSY,
            PipelineErrorCodes.Lake.DEFINITION_AUTHORING_DISABLED,
            // §13.25 (#811) — an apply outcome, returned in the release's result; no route before P8.
            PipelineErrorCodes.Lake.DEFINITION_APPLY_UNCLASSIFIED,
            // §13.25 (#957) — a maintenance run's deadline refusal: recorded in the run row, never returned by a route.
            PipelineErrorCodes.Lake.MAINTENANCE_DEADLINE,
            // §13.25 (#958) — the remover's clock-skew refusal: a maintenance pass's result, no route reaches it.
            PipelineErrorCodes.Lake.MAINTENANCE_CLOCK_SKEW,
            // §13.25 (#962) — a cleanup or purge deletion that did not finish its removal: a run's error, no route.
            PipelineErrorCodes.Lake.MAINTENANCE_CLEANUP_INCOMPLETE,
            // §13.25 (#956) — the profile and pause services have no route before P8.
            PipelineErrorCodes.Lake.PROFILE_INVALID,
            PipelineErrorCodes.Lake.PROFILE_NOT_FOUND,
            // §13.23 (#1156) — the embedded client's own action-gate code after disposal: the
            // client answers locally, no route returns it; the served error reference quotes it.
            PipelineErrorCodes.Dashboard.DISPOSED,
        )

    /**
     * Every code the catalog maps to HTTP 502 (BAD_GATEWAY) — derived from [EXCEPTIONS], so a
     * new 502 mapping lands here automatically. Each member is a deliberate per-code decision:
     * 502 means "a party behind us failed", which splits into the caller's own downstream
     * ([CALLER_DOWNSTREAM_DOWN]) and possibly-our-bug (`query_execution_failed` — the rendered
     * SQL can be the defect). [ApiErrorCatalogGatewayCodesTest] pins the partition so a future
     * gateway code cannot join either side silently.
     */
    val GATEWAY_CODES: Set<String> =
        EXCEPTIONS
            .entries
            .filter { it.value == HttpStatus.BAD_GATEWAY }
            .map { it.key }
            .toSet()

    /**
     * The codes whose 5xx status is demoted to WARN without a stack: a machine somebody ELSE
     * operates is down — the caller's own database, or (055) the operator's own promotion
     * peer — which is not an incident in THIS process. Membership is a deliberate per-code
     * decision; a status alone proves nothing (`query_execution_failed` is also 502 and stays
     * at ERROR with the stack, because the rendered SQL can be the defect). Kept beside
     * [GATEWAY_CODES] so the coupling test can hold the two sets together.
     */
    val CALLER_DOWNSTREAM_DOWN: Set<String> =
        setOf(
            PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE,
            PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED,
            PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE,
            // 109 §A — the caller's own object store served content the registered table's view
            // cannot read; the diagnosis is recorded on the registry row, so this is not an
            // incident in THIS process either.
            PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE,
        )

    /**
     * #464 — the codes whose 5xx is an EXPECTED, retryable unavailability of a view this process
     * derives from somebody else's machine, logged at WARN without a stack. Unlike
     * [CALLER_DOWNSTREAM_DOWN] there is no cause chain to summarize: the refusal is thrown
     * deliberately, after the view reported why. `navigation.metadata.too_large` is deliberately
     * NOT here — a node over the page budget is a server-side defect and keeps its stack. The same split holds for the
     * dependency trees (#875): `dependencies.metadata.unavailable` is here, `dependencies.response.too_large` is not.
     */
    val EXPECTED_UNAVAILABLE: Set<String> =
        // #786 E.3 — beside the view, the release-planning deadline's refusal, one per family (record §25.4: WARN
        // without stack).
        setOf(PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE, PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE) +
            RELEASE_METADATA_UNAVAILABLE

    /** #786 E.3 — every family's `<family>.release.metadata_unavailable` (record §25.4, erratum (6)). */
    private val RELEASE_METADATA_UNAVAILABLE: Set<String>
        get() =
            setOf(
                PipelineErrorCodes.Versioning.RELEASE_METADATA_UNAVAILABLE,
                PipelineErrorCodes.Template.RELEASE_METADATA_UNAVAILABLE,
                PipelineErrorCodes.Parameters.RELEASE_METADATA_UNAVAILABLE,
                PipelineErrorCodes.Visualization.RELEASE_METADATA_UNAVAILABLE,
                PipelineErrorCodes.Dashboard.RELEASE_METADATA_UNAVAILABLE,
                PipelineErrorCodes.Endpoint.RELEASE_METADATA_UNAVAILABLE,
            )

    /**
     * The `Retry-After` the navigation view 503 answers (#464 §13.24): a constant, never derived from input. The
     * dependency trees' metadata 503 (#875) answers the same wait.
     */
    const val RETRY_AFTER_VIEW_UNAVAILABLE_SECONDS = 5

    /** The `Retry-After` a release-planning deadline 503 answers (#786 E.3, record §25.4): a constant. */
    const val RETRY_AFTER_RELEASE_METADATA_SECONDS = 5

    /** The `Retry-After` seconds [code] answers with, or null when its response carries none. */
    fun retryAfterSeconds(code: String): Int? =
        when (code) {
            PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE -> RETRY_AFTER_VIEW_UNAVAILABLE_SECONDS
            PipelineErrorCodes.Dashboard.LOOKUP_SATURATED -> 1
            PipelineErrorCodes.Page.BUSY -> 1
            PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE -> RETRY_AFTER_VIEW_UNAVAILABLE_SECONDS
            in RELEASE_METADATA_UNAVAILABLE -> RETRY_AFTER_RELEASE_METADATA_SECONDS
            else -> null
        }

    /** #786 E.3 — the release plan could not be read in time; nothing was released. */
    private const val RELEASE_METADATA_USER_MESSAGE =
        "The release plan couldn't be read in time. Nothing was released; try again in a moment."

    private const val GENERIC_USER_MESSAGE = "Something went wrong on our side. Quote the correlation id when reporting this."

    /** #841 (G0): the exhausted writer-guard wait — another change holds the lock; nothing was written, retry. */
    private const val WRITER_BUSY_USER_MESSAGE =
        "Another change in this workspace is in progress. Nothing was written; try again in a moment."

    /** versioning §5.5: both authoring-disabled mirrors share one actionable sentence. */
    private const val RECEIVER_USER_MESSAGE =
        "This server doesn't allow creating or editing — it only receives promoted content. " +
            "Make your changes in the authoring environment."

    /** `dashboard.end_user.refused`'s `details.reason` that answers 403 (#1124 D2). */
    const val END_USER_REASON_CALLER = "caller_may_not_send"

    /**
     * #1124 D8 — the one sentence a person reads when a dashboard that shows each person their own data is opened where
     * no end user exists (the application's own page). It is the code's technical `message` as well.
     */
    const val END_USER_MISSING_SENTENCE = DashboardEndUserText.MISSING

    private val FAMILY_USER_MESSAGE: Map<String, String> =
        linkedMapOf(
            "pipeline.validation." to "This pipeline isn't valid yet. Check the highlighted problem and try again.",
            "pipeline.import." to "This pipeline couldn't be imported into this environment.",
            "pipeline.promotion." to "This item couldn't be promoted to the target environment.",
            "pipeline.check." to "Some release checks failed. Review the checks on this version and try again.",
            // #517 — the pipeline release-plan refusals (400/409/422/428, never ours): the twin of the other families' lines.
            "pipeline.release." to "This pipeline can't be released yet. The details say what to release first.",
            "pipeline.execution." to "The pipeline run couldn't be completed.",
            "pipeline.node." to "A step in the pipeline failed while it was running.",
            // 7c §13.18 — a SCRIPT node's refusal: the script, its inputs or its own
            // bounds are the place to look, exactly like the node family above.
            "pipeline.script." to
                "A script step in the pipeline refused its input or its result. Check the named input or row in the error details.",
            "pipeline.staging." to "The pipeline ran out of room, or produced a value the temporary database couldn't hold.",
            "datasource.validation." to "These connection details aren't valid. Check them and try again.",
            "template.validation." to "This SQL template isn't valid. Check the reported problem and try again.",
            // #517 — the template family's release-plan refusals, the parameter.release. sentence's twin.
            "template.release." to "This template can't be released yet. The details say what to release first.",
            "result." to "The results for this run aren't available.",
            "workspace." to "That workspace isn't available to you. Check the name, or ask a workspace admin for access.",
            // 074 — the request family is the one a caller of a published endpoint sees, so the
            // family message is written for THEM (a machine client's developer), not for an
            // author. The publish-time refusals carry their own overrides below.
            "endpoint.request." to "The request to this endpoint isn't valid. Every problem with it is listed in the error details.",
            // #786 — the API version lifecycle and its release are an AUTHOR's refusals, not a serve caller's.
            "endpoint.version." to "This API version can't do that right now. The details say why.",
            "endpoint.release." to "This API can't be released yet. The details say what to release first.",
            "endpoint.pipeline_version." to "That pipeline version can't be pinned by this API. The details say why.",
            "endpoint.authoring_disabled" to RECEIVER_USER_MESSAGE,
            "endpoint." to "This published endpoint couldn't serve the request.",
            // #9 — the schedule families: validation names the field in its details; the rest
            // is a state the schedule is in, which the message and details spell out.
            "schedule.validation." to "This schedule isn't valid yet. Check the reported field and try again.",
            "schedule." to "This schedule can't do that right now. The details say why.",
            // #194 — the parameter-set families: validation lists every problem with its field; the
            // evaluate request, the lifecycle and the receiver refusal say what to change.
            "parameter.validation." to "This parameter set isn't valid yet. Every problem is listed with the field it concerns.",
            "parameter.evaluate." to "These parameter values couldn't be evaluated. The details say why.",
            "parameter.version." to "This parameter set changed or isn't in the right state for that. Reload it and try again.",
            "parameter.release." to "This parameter set can't be released yet. The details say what to release first.",
            "parameter.import." to "This parameter set can't be imported here yet. The details say what is missing.",
            "parameter.authoring." to "Parameter sets can't be edited on this server. Edit them where authoring is enabled and promote.",
            "parameter." to "We couldn't find that parameter set.",
            // #10 L1a — the two dashboard artifacts' families (§13.22/§13.23), the parameter-set sentences' shape.
            "visualization.validation." to "This visualization isn't valid yet. Every problem is listed with the field it concerns.",
            "visualization.version." to "This visualization changed or isn't in the right state for that. Reload it and try again.",
            "visualization.release." to "This visualization can't be released yet. The details say what is missing.",
            "visualization.import." to "This visualization can't be imported here yet. The details say what is missing.",
            "visualization.authoring." to
                "Visualizations can't be edited on this server. Edit them where authoring is enabled and promote.",
            "visualization.test." to "That visualization test session isn't available. Start a new session and try again.",
            "visualization." to "We couldn't find that visualization.",
            "dashboard.validation." to "This dashboard isn't valid yet. Every problem is listed with the field it concerns.",
            "dashboard.version." to "This dashboard changed or isn't in the right state for that. Reload it and try again.",
            "dashboard.release." to "This dashboard can't be released yet. The details say what to release first.",
            "dashboard.import." to "This dashboard can't be imported here yet. The details say what is missing.",
            "dashboard.authoring." to "Dashboards can't be edited on this server. Edit them where authoring is enabled and promote.",
            "dashboard.runtime." to "This dashboard changed while it was open. Reload it and try again.",
            "dashboard.refresh." to "This dashboard couldn't be refreshed right now. Try again in a moment.",
            "dashboard.key." to "This key can't be used here.",
            "dashboard." to "We couldn't find that dashboard.",
            // #279 §13.21 — the body the caller sent is over the platform's cap; nothing about the
            // server refused them, so the sentence points at the payload.
            "request." to "That request is too large. Send less data and try again.",
            // #464 §13.24 — the family line is the 400's: the cursor or the folder it named is stale,
            // and reloading the tree is the remedy. The two 503s carry their own overrides.
            "navigation." to "The navigation tree changed under you. Reload it and try again.",
            // #875 — the family line is the 400's: the link or address that asked for the tree is malformed.
            "dependencies." to "That dependency view link isn't valid. Open the object again and retry.",
            // #785 §13.25 — the managed lake's fence: another operation holds the table, or the catalog is
            // being restored. Never returned live in P2 (NEVER_RETURNED_LIVE); the line is the manual's.
            // #798 §13.25 — the definitions' family line, placed BEFORE `lake.` (the first matching prefix wins).
            "lake.delivery." to "The delivery could not be read. Check its status and try again.",
            "lake.append." to "The pipeline is not ready to append to the lake. Check its validation details.",
            "lake.definition." to "That table definition can't be changed this way. Check the definition and try again.",
            "lake." to "The lake is busy with another change to this table. Try again shortly.",
            // #1365 §13.28 — the family line is the 400's: the edit or the address that asked for it is not valid.
            "configuration." to "That settings request isn't valid. The details name the field and the rule.",
        )

    private val AUTHORED_USER_MESSAGES: Map<String, String> =
        mapOf(
            PipelineErrorCodes.Configuration.PRECONDITION_REQUIRED to "Reload the settings and try again.",
            PipelineErrorCodes.Configuration.READ_ONLY to "That setting can't be changed here. Its help says how it is changed.",
            PipelineErrorCodes.Configuration.REVISION_MISSING to "That settings revision doesn't exist.",
            PipelineErrorCodes.Configuration.STALE to "The settings changed since you loaded them. Reload, compare and try again.",
            PipelineErrorCodes.Configuration.COMMAND_CONFLICT to
                "That save was already used for a different change. Reload and save again.",
            PipelineErrorCodes.Configuration.INCOMPATIBLE to "This server can't change settings until it is upgraded.",
            PipelineErrorCodes.Configuration.UNAVAILABLE to "Settings are temporarily unavailable on this server. Try again in a moment.",
            PipelineErrorCodes.ExecutionCapture.ALREADY_ACTIVE to
                "A capture is already active for this API method. Stop it before opening another.",
            PipelineErrorCodes.ExecutionCapture.NOT_FOUND to "No captured details exist for that capture or execution.",
            PipelineErrorCodes.ExecutionCapture.EXPIRED to "The captured details of this execution have expired and were removed.",
            PipelineErrorCodes.ExecutionCapture.INVALID to
                "Capture applies to POST, PUT and DELETE APIs, and a correlation filter must be one UUID.",
            PipelineErrorCodes.Auth.MFA_REQUIRED to
                "Authenticator verification is required. Sign in again and complete your authenticator check.",
            PipelineErrorCodes.Auth.AUTHORIZATION_UNAVAILABLE to
                "Sign-in and authorization are temporarily unavailable on our side. Try again in a moment.",
            PipelineErrorCodes.Auth.RATE_LIMITED to
                "Too many verification attempts. Wait a moment and try again.",
            PipelineErrorCodes.Lake.CAPACITY_BUSY to "Delivery capacity is busy. Retry when an ingestion slot and scratch are available.",
            PipelineErrorCodes.Lake.APPEND_GRANT_MISSING to "The execution has no checked authority to append to the lake.",
            PipelineErrorCodes.Lake.APPEND_OUTCOME_UNKNOWN to
                "Publication is unconfirmed. Wait for settlement before retrying this delivery.",
            PipelineErrorCodes.Lake.APPEND_FAILED to "The append failed. Inspect its recorded delivery outcome before retrying.",
            PipelineErrorCodes.Lake.APPEND_PROVENANCE_MISSING to
                "The execution lacks its required recovery provenance. Report this execution.",
            PipelineErrorCodes.Lake.APPEND_AUTHORITY_LOST to "The append lost its lease authority. Retry after settlement.",
            PipelineErrorCodes.Lake.COMMIT_CONTENDED to "The catalog remained contended. Retry the same immutable delivery.",
            PipelineErrorCodes.Lake.TABLE_BUSY to "This table has an active or unconfirmed publication. Retry after settlement.",
            PipelineErrorCodes.Lake.TABLE_DEPRECATED to "A deprecated table does not accept new deliveries.",
            PipelineErrorCodes.Lake.TABLE_UNAVAILABLE to "That managed lake table is unavailable. Check its state and the error details.",
            PipelineErrorCodes.Lake.DELIVERY_CHANGED to "This delivery id already names different files. Use a new id for corrected input.",
            PipelineErrorCodes.Lake.DELIVERY_CHANGED_DURING_READ to
                "The delivery changed while staging read it. Its files must be immutable.",
            PipelineErrorCodes.Lake.APPEND_FORBIDDEN to "Your current role cannot append deliveries to the lake.",
            PipelineErrorCodes.Lake.APPEND_AMBIGUOUS_COLUMN to "The staged result has column names that differ only by case.",
            PipelineErrorCodes.Lake.APPEND_UNKNOWN_COLUMN to "The staged result contains a column outside the managed table schema.",
            PipelineErrorCodes.Lake.APPEND_MISSING_REQUIRED_COLUMN to "The staged result omits a required managed table column.",
            PipelineErrorCodes.Lake.APPEND_NULL_IN_REQUIRED to
                "The staged result has null values in required columns; details contain every count.",
            PipelineErrorCodes.Lake.APPEND_TYPE_MISMATCH to "A staged native type cannot be stored without narrowing or coercion.",
            PipelineErrorCodes.Lake.APPEND_TOO_MANY_PARTITIONS to "The append exceeds the configured open partition limit.",
            PipelineErrorCodes.Lake.APPEND_PARTITION_VALUE_OUT_OF_RANGE to
                "The staged result has values a truncate partition cannot hold.",
            PipelineErrorCodes.Lake.APPEND_RECIPE_EXISTS to
                "This publication attempt has a conflicting recovery record. Report this execution for investigation.",
            PipelineErrorCodes.Lake.APPEND_RECIPE_WRITE_FAILED to
                "The delivery's recovery record could not be stored. Retry when storage is available.",
            // #353 — the two screenshot refusals are about the IMAGE, not the session: the `visualization.test.`
            // family line ("start a new session") would send an agent to restart a run its upload can still finish.
            PipelineErrorCodes.Visualization.TEST_SCREENSHOT_TOO_LARGE to
                "That screenshot is larger than 4 MiB. Upload a smaller PNG or WebP image.",
            PipelineErrorCodes.Visualization.TEST_SCREENSHOT_INVALID to
                "That screenshot isn't a PNG or WebP image this test run can store. The details say why.",
            PipelineErrorCodes.Endpoint.PATH_CONFLICT to
                "Another endpoint could already answer this URL. Pick a path that can't collide with it.",
            PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY to
                "Only read-only pipelines can be published as a GET endpoint. This one writes somewhere.",
            PipelineErrorCodes.Endpoint.PIPELINE_NOT_RELEASED to
                "This endpoint's pipeline has no released version yet. Release it and try again.",
            PipelineErrorCodes.Endpoint.KEY_NOT_BOUND to
                "This API key isn't bound to this part of the endpoint tree.",
            PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED to
                "This kind of API key can't be used here.",
            PipelineErrorCodes.Endpoint.PROMOTION_HASH_MISMATCH to
                "An API release arrived with content that does not match its hash. Promote it again from the source.",
            PipelineErrorCodes.Endpoint.PROMOTION_TIMEOUT_OUT_OF_BOUNDS to
                "This API's timeout is outside the limits this server allows, so the release was not stored.",
            // #1124 — the end user's id. Neither sentence carries the value the header held.
            PipelineErrorCodes.Dashboard.END_USER_REFUSED to
                "The application showing this dashboard sent who is viewing it in a way this server refuses. " +
                "Ask that application's team to check how it sends the viewer's id.",
            PipelineErrorCodes.Dashboard.END_USER_MISSING to END_USER_MISSING_SENTENCE,
            PipelineErrorCodes.Dashboard.LOOKUP_INVALID_REQUEST to "Check the search text or dashboard version.",
            PipelineErrorCodes.Dashboard.LOOKUP_ABSENT to "This dashboard version has no end-user lookup.",
            PipelineErrorCodes.Dashboard.LOOKUP_DEPENDENCY_UNAVAILABLE to "A dependency of this lookup is unavailable.",
            PipelineErrorCodes.Dashboard.LOOKUP_INVALID_ROW to "The lookup returned an invalid result.",
            PipelineErrorCodes.Dashboard.LOOKUP_TIMEOUT to "The lookup timed out.",
            PipelineErrorCodes.Dashboard.LOOKUP_SATURATED to "The lookup is busy. Try again shortly.",
            PipelineErrorCodes.Dashboard.LOOKUP_QUERY_FAILED to "The lookup query could not be completed.",
            // #1135 D4 — the person's sentence, the engine's one wording.
            PipelineErrorCodes.Parameters.EVALUATE_END_USER_REQUIRED to SetEndUser.EVALUATED_THROUGH_A_DASHBOARD,
            PipelineErrorCodes.Validation.CYCLE_DETECTED to
                "Your pipeline has a circular dependency. Remove one of the arrows.",
            PipelineErrorCodes.Execution.NOT_FOUND to
                "We couldn't find that pipeline. It may have been deleted.",
            PipelineErrorCodes.Execution.TIMEOUT to
                "The run took too long and was stopped. Try narrowing the date range or the amount of data.",
            PipelineErrorCodes.Execution.CONCURRENCY_LIMIT to
                "You already have the maximum number of runs in progress. Wait for one to finish and try again.",
            PipelineErrorCodes.Execution.NOT_RUNNING to
                "That run has already finished, so there is nothing to cancel.",
            PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED to
                "We couldn't reach the database this step uses. Check that it is online and reachable from this server.",
            PipelineErrorCodes.Datasource.IN_USE to
                "This connection is still used by one or more pipelines, so it can't be deleted yet.",
            PipelineErrorCodes.Template.IN_USE to
                "This template is still used by a pipeline, a parameter set or a visualization, so it can't be removed yet.",
            PipelineErrorCodes.Parameters.IN_USE to
                "This parameter set is still used by a dashboard, so it can't be removed yet.",
            // #490 — a search refusal, not a document-family one: "every problem is listed with
            // the field it concerns" would describe a set nobody sent. #504b — the refusal is the
            // shared `request.query_too_long` and the bound [SearchNeedle.MAX_LENGTH]; the wording
            // is unchanged.
            PipelineErrorCodes.Request.QUERY_TOO_LONG to
                "That search term is too long. Search with ${SearchNeedle.MAX_LENGTH} characters or fewer.",
            // #464 §13.24 — the tree's two 503s: an outage to wait out, and a listing too large for one page.
            PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE to
                "The navigation view isn't available right now. Try again in a few seconds.",
            PipelineErrorCodes.Navigation.METADATA_TOO_LARGE to
                "One item here has too much to list on one page. Quote the correlation id when reporting this.",
            // #875 — the dependency trees' two 503s: an outage to wait out, and a tree over the response budget.
            PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE to
                "The dependencies couldn't be read right now. Try again in a few seconds.",
            PipelineErrorCodes.Dependencies.RESPONSE_TOO_LARGE to
                "This object has too many dependencies to show at once. Quote the correlation id when reporting this.",
            // #1236 — the family line says "check the details"; these are refused however they are spelled.
            PipelineErrorCodes.Datasource.METADATA_TARGET_FORBIDDEN to
                "This connection points at the application's own database. Use a separate database and login for your data.",
            PipelineErrorCodes.Datasource.DUPLICATE_NAME to
                "A connection with that name already exists. Pick a different name.",
            PipelineErrorCodes.Datasource.NOT_FOUND to
                "We couldn't find that connection. It may have been deleted.",
            PipelineErrorCodes.Datasource.TABLE_NOT_FOUND to
                "That table isn't in this connection. Check the spelling against the table list.",
            PipelineErrorCodes.Datasource.TABLE_FORBIDDEN to
                "This connection's database user isn't allowed to read that table. Ask the database owner for access.",
            PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE to
                "A registered table on this data lake couldn't be read. The recorded reason is in the error details.",
            // #841 (G0) — the exhausted writer-guard wait; the family lines do not say "try again".
            PipelineErrorCodes.Datasource.WRITE_BUSY to WRITER_BUSY_USER_MESSAGE,
            PipelineErrorCodes.Endpoint.WRITE_BUSY to WRITER_BUSY_USER_MESSAGE,
            PipelineErrorCodes.Schedule.WRITE_BUSY to WRITER_BUSY_USER_MESSAGE,
            // #818 — the "lake." family line ("busy with another change") describes neither of these.
            PipelineErrorCodes.Datasource.MANAGED to
                "This connection is the server's managed lake. It is set in the server configuration and can't be changed here.",
            PipelineErrorCodes.Lake.UNAVAILABLE to
                "The lake can't be read right now because its catalog didn't answer. Try again in a moment.",
            PipelineErrorCodes.Template.NOT_FOUND to
                "We couldn't find that template. It may have been deleted.",
            PipelineErrorCodes.Template.DUPLICATE_NAME to
                "A template with that name already exists in this workspace. Pick a different name.",
            // 7e — a 400 the author fixes; without the override it read "went wrong on our side".
            PipelineErrorCodes.Template.IMPLEMENTS_UNRESOLVED to
                "A fact this template cites isn't one it can cite here. Cite a definition, exclusion or " +
                "preference recorded in this workspace, by its id.",
            PipelineErrorCodes.Workspace.DUPLICATE_NAME to
                "A workspace with that name already exists. Pick a different name.",
            PipelineErrorCodes.Workspace.INVITATION_NOT_FOUND to
                "There is no pending invitation for that email in this workspace.",
            PipelineErrorCodes.Workspace.WRITE_BUSY to WRITER_BUSY_USER_MESSAGE,
            PipelineErrorCodes.Workspace.IN_USE to
                "This workspace still has content in it, so it can't be deleted yet.",
            PipelineErrorCodes.Result.EXPIRED to
                "These results have expired. Run the pipeline again to get fresh ones.",
            PipelineErrorCodes.Result.EXECUTION_INCOMPLETE to
                "This run hasn't finished yet. Results appear once it completes.",
            PipelineErrorCodes.Result.EXECUTION_FAILED to
                "This run failed, so there are no results to show.",
            PipelineErrorCodes.Result.FORMAT_UNSUPPORTED to
                "That download format isn't supported. Choose JSON, Arrow or CSV.",
            PipelineErrorCodes.Result.TOO_LARGE to
                "This result is too large to return. Write it back to a database instead and return a summary.",
            PipelineErrorCodes.Result.POLICY_UNAVAILABLE to
                "This pipeline's result retention policy or workspace storage budget is not available right now.",
            PipelineErrorCodes.Import.RESULT_POLICY_CONFLICT to
                "This pipeline's result retention setting is not permitted by this deployment's configuration.",
            PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED to
                "You're sending requests faster than we allow. Wait a moment and try again.",
            PipelineErrorCodes.Limits.RATE_LIMIT_UNAVAILABLE to
                "We couldn't check your request against our limits just now, so it wasn't run. Try again shortly.",
            PipelineErrorCodes.Limits.IDEMPOTENCY_KEY_REUSED to
                "That idempotency key was already used with a different request. Use a new key.",
            // #280 — every schedule code the form places at a field (static/js/schedules/model.js
            // FIELD_BY_CODE) gets its OWN sentence: the family line ("Check the reported field and
            // try again.") is what the person saw while the server's refusal named the rule, which
            // is exactly the defect. All rows are STATIC strings — specifics travel in `message`
            // and `details`, never here. `ApiErrorCatalogUserMessageTest` holds this set to the
            // codes FIELD_BY_CODE names.
            ScheduleErrorCodes.NAME_INVALID to
                "A schedule name is a folder path: 2 to 10 lower-case segments separated by `/`, like `finance/daily/revenue`. " +
                "No leading slash, no spaces or capitals.",
            ScheduleErrorCodes.CRON_INVALID to
                "That isn't a five-field cron pattern (minute, hour, day of month, month, day of week). " +
                "Pick a preset, or fix the pattern.",
            ScheduleErrorCodes.NAME_TAKEN to
                "Another schedule in this workspace already has that name. Pick a different name.",
            ScheduleErrorCodes.INTERVAL_TOO_SHORT to
                "This pattern runs more often than this server allows — two runs must be at least five minutes apart.",
            ScheduleErrorCodes.TIMEZONE_INVALID to
                "Pick a region from the list — a fixed offset like `+02:00` isn't a timezone.",
            ScheduleErrorCodes.TARGET_NOT_FOUND to
                "No pipeline by that name exists in this workspace. Pick one from the suggestions.",
            ScheduleErrorCodes.TARGET_NOT_RELEASED to
                "This pipeline version isn't one this server runs — it was discarded, or it's a draft and drafts " +
                "don't run here. Pick a released version.",
            ScheduleErrorCodes.PAYLOAD_INVALID to
                "This schedule's job doesn't have the right shape — it must name one pipeline of this workspace " +
                "and the exact version number to run.",
            ScheduleErrorCodes.PAYLOAD_SCHEMA_UNSUPPORTED to
                "This schedule was saved in the older format that followed the current version. Edit it and pick " +
                "the exact version to run.",
            ScheduleErrorCodes.EXECUTOR_UNKNOWN to
                "That kind of job can't be scheduled on this server.",
            PipelineErrorCodes.Versioning.AUTHORING_DISABLED to RECEIVER_USER_MESSAGE,
            PipelineErrorCodes.Template.AUTHORING_DISABLED to RECEIVER_USER_MESSAGE,
            // #1354 (DP Pages P8): five newly registered operator and editorial content diagnostics (§13.29, §13.31).
            PipelineErrorCodes.Page.ENROLLMENT_REQUIRED to
                "This deployment is not enrolled for Pages sites yet. Ask an operator to complete enrollment first.",
            PipelineErrorCodes.Page.LIMIT_EXCEEDED to
                "This request or page exceeds a configured Pages limit. Reduce the size or complexity and try again.",
            PipelineErrorCodes.Page.BUSY to
                "Pages capacity is busy right now. Wait a moment and try again.",
            PipelineErrorCodes.Content.INVALID_RECORD to
                "This content record isn't valid yet. Check the highlighted fields and try again.",
            PipelineErrorCodes.Content.NOT_FOUND to
                "We couldn't find that content record.",
            PipelineErrorCodes.Content.CONFLICT to
                "This content record or its shape mapping changed while you were working. Reload and try again.",
            PipelineErrorCodes.Content.QUOTA to
                "This site has reached its content record limit. Remove or archive unused records and try again.",
        )

    /**
     * #786 E.3 — the planning deadline is an outage to wait out, not a dependency to release first. The family codes
     * come first, so an authored entry still wins a clash exactly as it did when they were spread at the literal's head.
     */
    private val USER_MESSAGE_OVERRIDES: Map<String, String> =
        RELEASE_METADATA_UNAVAILABLE.associateWith { RELEASE_METADATA_USER_MESSAGE } + AUTHORED_USER_MESSAGES
}

/**
 * Every code whose status differs from its family default (§13, rest-api §7.6) — [ApiErrorCatalog]'s exception
 * table, extracted to this file-private declaration so the object passes the LargeClass limit. The entries and
 * their order are exactly the ones the object carried when it was one piece.
 */
private val EXCEPTION_STATUSES: Map<String, HttpStatus> =
    mapOf(
        PipelineErrorCodes.Dashboard.LOOKUP_INVALID_REQUEST to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Dashboard.LOOKUP_ABSENT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.LOOKUP_DEPENDENCY_UNAVAILABLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.LOOKUP_INVALID_ROW to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.LOOKUP_TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        PipelineErrorCodes.Dashboard.LOOKUP_SATURATED to HttpStatus.TOO_MANY_REQUESTS,
        PipelineErrorCodes.Dashboard.LOOKUP_QUERY_FAILED to HttpStatus.BAD_GATEWAY,
        PipelineErrorCodes.Lake.CAPACITY_BUSY to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Lake.APPEND_GRANT_MISSING to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Lake.APPEND_OUTCOME_UNKNOWN to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Lake.APPEND_FAILED to HttpStatus.INTERNAL_SERVER_ERROR,
        PipelineErrorCodes.Lake.APPEND_PROVENANCE_MISSING to HttpStatus.INTERNAL_SERVER_ERROR,
        PipelineErrorCodes.Lake.APPEND_AUTHORITY_LOST to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.COMMIT_CONTENDED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.TABLE_BUSY to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.TABLE_DEPRECATED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.TABLE_UNAVAILABLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.DELIVERY_CHANGED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.DELIVERY_CHANGED_DURING_READ to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.DELIVERY_INVALID_KEY to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_FORBIDDEN to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Lake.APPEND_AMBIGUOUS_COLUMN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_UNKNOWN_COLUMN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_MISSING_REQUIRED_COLUMN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_NULL_IN_REQUIRED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_TYPE_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_TOO_MANY_PARTITIONS to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_PARTITION_VALUE_OUT_OF_RANGE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_RECIPE_EXISTS to HttpStatus.INTERNAL_SERVER_ERROR,
        PipelineErrorCodes.Lake.APPEND_RECIPE_WRITE_FAILED to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Lake.DELIVERY_INCOMPLETE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Lake.DELIVERY_TOO_LARGE to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.Lake.DELIVERY_UNSUPPORTED_FORMAT to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.DELIVERY_INVALID_MANIFEST to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.DELIVERY_LISTING_FAILED to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Lake.DELIVERY_ADMISSION_FAILED to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Lake.DELIVERY_ONE_PER_PIPELINE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_ONE_PER_TABLE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_REQUIRES_DELIVERY to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_REJECTS_NOT_STRICT to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_INVALID_NODE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_BARRIER to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.APPEND_REPLACE_REFUSED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.DELIVERY_INVALID_NODE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Lake.DELIVERY_REQUIRES_DUCKDB to HttpStatus.BAD_REQUEST,
        // 091 §13.7: the one `auth.api_key.` code that is not 401. The credential is fine;
        // the ISSUANCE BODY named an expiry that is not usable, which is a 400.
        co.datapipelines.auth.AuthErrorCodes.API_KEY_EXPIRY_INVALID to HttpStatus.BAD_REQUEST,
        // #9 §13.19 — a schedule or run the caller's workspace does not hold (or the lens hides).
        co.datapipelines.scheduler.ScheduleErrorCodes.NOT_FOUND to HttpStatus.NOT_FOUND,
        co.datapipelines.scheduler.ScheduleErrorCodes.RUN_NOT_FOUND to HttpStatus.NOT_FOUND,
        co.datapipelines.scheduler.ScheduleErrorCodes.NOTIFICATION_NOT_FOUND to HttpStatus.NOT_FOUND,
        // §13.21 / #504b — the shared search-needle refusal on every REST `q`: 400, an argument
        // to fix, before any read. (BODY_TOO_LARGE needs no row — the body-cap filter answers
        // 413 itself, never through the catalog.)
        PipelineErrorCodes.Request.QUERY_TOO_LONG to HttpStatus.BAD_REQUEST,
        // #464 §13.24 — the caller's promotion view cannot be computed: retryable, so a 503 with
        // `Retry-After` ([retryAfterSeconds]) rather than a completed empty level.
        PipelineErrorCodes.Navigation.VIEW_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #464 §13.24 — one node's metadata alone exceeds the page budget: no page can carry it.
        PipelineErrorCodes.Navigation.METADATA_TOO_LARGE to HttpStatus.SERVICE_UNAVAILABLE,
        // #875 — the metadata walk ran out of its deadline or a provider read failed: retryable, `Retry-After`
        // ([retryAfterSeconds]), never a partial tree.
        PipelineErrorCodes.Dependencies.METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #875 — the projected tree is over `max-wire-bytes` even reduced to its roots: a configuration defect.
        PipelineErrorCodes.Dependencies.RESPONSE_TOO_LARGE to HttpStatus.SERVICE_UNAVAILABLE,
        // §12's duplicate_name row documents HTTP 409 ("mapped from the UNIQUE constraint").
        PipelineErrorCodes.Validation.DUPLICATE_NAME to HttpStatus.CONFLICT,
        PipelineErrorCodes.Import.VERSION_CONFLICT to HttpStatus.CONFLICT,
        // 072 §13.2: a body binding an `org_*` key this deployment does not define. 409, not
        // 400: the payload is well-formed and was valid where it was authored — it is THIS
        // deployment's configuration that conflicts with it, and the fix is an operator's.
        PipelineErrorCodes.Import.CONTEXT_KEY_MISSING to HttpStatus.CONFLICT,
        // #1287 §13.2: valid pipeline definition whose result retention setting conflicts with local deployment policy.
        PipelineErrorCodes.Import.RESULT_POLICY_CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Execution.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Execution.PARAMETER_REQUIRED to HttpStatus.BAD_REQUEST,
        // §13.3 / #1038 — the structured request body refused (reason in details, never a value).
        PipelineErrorCodes.Execution.REQUEST_BODY_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE to HttpStatus.BAD_REQUEST,
        // §13.3 / #194 — a value breaking a declared constraint, precision or scale: 400 like
        // its invalid_parameter_type sibling — the execute input is not acceptable, nothing ran.
        PipelineErrorCodes.Execution.PARAMETER_CONSTRAINT_VIOLATION to HttpStatus.BAD_REQUEST,
        // §13.3 / #268 — a value judged against a STORED declaration save refuses today (a body
        // saved before #194): 409, not 400 — the request is well formed; the stored pipeline is
        // what conflicts with today's rules, and a re-save is the fix, not a different value.
        PipelineErrorCodes.Execution.PARAMETER_DECLARATION_INVALID to HttpStatus.CONFLICT,
        // §13.3 / 121 — a proper subset of a multi-output node's keys: 400 like its
        // invalid_parameter_type sibling — the execute input is not acceptable, nothing ran.
        PipelineErrorCodes.Execution.CALCULATOR_KEYS_PARTIAL to HttpStatus.BAD_REQUEST,
        // §13.3 / 139 — the MCP entry-point render check: a draft whose pinned draft
        // template postdates the key's last render. 400 — the execute request is premature,
        // nothing ran; the fix is the caller's (templates_render).
        PipelineErrorCodes.Execution.TEMPLATE_UNRENDERED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Execution.TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        PipelineErrorCodes.Execution.CONCURRENCY_LIMIT to HttpStatus.TOO_MANY_REQUESTS,
        PipelineErrorCodes.Execution.NOT_RUNNING to HttpStatus.CONFLICT,
        PipelineErrorCodes.Execution.DATASOURCE_UNREACHABLE to HttpStatus.BAD_GATEWAY,
        // §13.3 / #1033 — the write-set plan's refusal of a run whose durable writes cannot
        // share one local transaction: deterministic and author-side (one durable
        // destination, or one registration for the aliased server), so 400 against the
        // family's 500 default — the run ends FAILED before the first business write.
        PipelineErrorCodes.Execution.LOCAL_WRITE_REFUSED to HttpStatus.BAD_REQUEST,
        // §13.3 / #1033 — the root's settle of the family's shared local write transaction
        // was refused after the last node succeeded: the party behind us refused the
        // finalize, 502 like node commit_failed (and ERROR with the stack, not WARN —
        // the rendered writes can be the defect).
        PipelineErrorCodes.Execution.LOCAL_WRITE_COMMIT_FAILED to HttpStatus.BAD_GATEWAY,
        PipelineErrorCodes.Node.DATASOURCE_CONNECTION_FAILED to HttpStatus.BAD_GATEWAY,
        PipelineErrorCodes.Node.QUERY_EXECUTION_FAILED to HttpStatus.BAD_GATEWAY,
        // §13.4 (#336) — the streamed read's finalizing commit was refused: the source
        // connection's failure, not the SQL's, so 502 like its connection sibling.
        PipelineErrorCodes.Node.COMMIT_FAILED to HttpStatus.BAD_GATEWAY,
        // §13.4 — the node's statement outlived its JDBC query timeout: 504 like its sibling
        // `pipeline.execution.timeout`, not the 502 a wrong query earns.
        PipelineErrorCodes.Node.QUERY_TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        PipelineErrorCodes.Node.TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        // §13.4 — 500 like the pipeline.node family default, wired explicitly so the code
        // owns a row rather than being absorbed by the default (the 025 A2 convention).
        PipelineErrorCodes.Node.SQL_PARAMETER_MISSING to HttpStatus.INTERNAL_SERVER_ERROR,
        // §13.4 / 037 — the node-run debug query's refusals, against the family's 500
        // default: an unknown node is a 404, and a node with no standalone SQL to run
        // (tempdb source / PIPELINE node) is a 400.
        PipelineErrorCodes.Node.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Node.STANDALONE_EXECUTION_REFUSED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Datasource.DUPLICATE_NAME to HttpStatus.CONFLICT,
        PipelineErrorCodes.Datasource.IN_USE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Datasource.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Datasource.DRIVER_NOT_LOADED to HttpStatus.BAD_REQUEST,
        // 056 §E.2: a customer lease attempted inside a metadata transaction. Nothing a
        // caller sends can produce it — it means a service annotated @Transactional grew a
        // datasource lease, so it is a server fault, loudly, rather than a silent lock hold.
        PipelineErrorCodes.Datasource.LEASE_IN_TRANSACTION to HttpStatus.INTERNAL_SERVER_ERROR,
        // 089 §A — the dp-lake registry's two non-validation codes: a re-registered triple
        // is a conflict (the named UNIQUE's mapping, metadata-db §4.15) and unregistering an
        // absent table is a not-found. The validation family covers the five 400s.
        PipelineErrorCodes.Datasource.LAKE_TABLE_DUPLICATE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Datasource.LAKE_TABLE_NOT_FOUND to HttpStatus.NOT_FOUND,
        // 123 §A — the introspector's three-state table resolution: an absent table is a
        // 404 the caller can fix (the message names the nearest listed table); a present
        // table the credentials cannot read is a 403 — a table on a GRANTED datasource is
        // not invisible, so unlike `grant_required` there is no enumeration oracle to defend.
        PipelineErrorCodes.Datasource.TABLE_NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Datasource.TABLE_FORBIDDEN to HttpStatus.FORBIDDEN,
        // 109 §A — a node referenced a lake table whose connect-time view creation is
        // recorded as broken: the content a party behind us serves failed, like
        // `datasource_connection_failed`, so 502 and the WARN demotion below.
        PipelineErrorCodes.Datasource.LAKE_TABLE_UNAVAILABLE to HttpStatus.BAD_GATEWAY,
        // #818 (dp-lake record §6), #823 — the managed lake datasource is configuration's: the server owns
        // that datasource and its workspace grants, so a revoke of a grant (the REST and UI grant handlers
        // refuse it) or an edit or a delete (the registry refuses it) conflicts with that ownership: 409,
        // like `datasource.in_use`.
        PipelineErrorCodes.Datasource.MANAGED to HttpStatus.CONFLICT,
        // #841 (G0) — an exhausted writer-guard wait: another change holds the lock, retry later, like every
        // `<family>.release.busy`. `datasource.` and `endpoint.` have no 409 family default; `schedule.` does.
        PipelineErrorCodes.Datasource.WRITE_BUSY to HttpStatus.CONFLICT,
        PipelineErrorCodes.Endpoint.WRITE_BUSY to HttpStatus.CONFLICT,
        // #818 (record §10) — the catalog read a new managed generation needs failed, so none was built:
        // the metadata database is the dependency, and the condition is temporary.
        PipelineErrorCodes.Lake.UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // 109 §A — the registration pre-flight refusal: 400 like the family default, wired
        // explicitly so the code owns a row rather than being absorbed (the 025 A2 convention).
        PipelineErrorCodes.Datasource.LAKE_TABLE_UNREADABLE to HttpStatus.BAD_REQUEST,
        // 109 §B — a declared dialect property with an empty/blank/null value: 400 like the
        // family default, wired explicitly to own a row (the 025 A2 convention).
        PipelineErrorCodes.Datasource.PROPERTY_EMPTY to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.NOT_FOUND to HttpStatus.NOT_FOUND,
        // §13.9 (040 D4) — the in-use delete refusal, against any template-family default:
        // it is a conflict with live references, not a validation failure.
        PipelineErrorCodes.Template.IN_USE to HttpStatus.CONFLICT,
        // §13.9 — 400 like the template.validation family default, wired explicitly for
        // the same 025 A2 reason.
        PipelineErrorCodes.Template.PARAMETER_INTERPOLATED to HttpStatus.BAD_REQUEST,
        // §13.9 (046, typed templates) — 400 like the family default, wired explicitly so
        // each code owns a row rather than being absorbed by the default (025 A2).
        PipelineErrorCodes.Template.TYPE_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.DIALECT_NOT_ALLOWED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.TYPE_IMMUTABLE to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.HTML_ENTITY to HttpStatus.BAD_REQUEST,
        // §12.6 (046) — the html-reference refusal at pipeline save; 400 like the
        // pipeline.validation family default, wired explicitly for the same A2 reason.
        PipelineErrorCodes.Validation.TEMPLATE_TYPE_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Result.EXECUTION_NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Result.EXECUTION_INCOMPLETE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Result.EXECUTION_FAILED to HttpStatus.GONE,
        PipelineErrorCodes.Result.EXPIRED to HttpStatus.GONE,
        PipelineErrorCodes.Result.FORMAT_UNSUPPORTED to HttpStatus.BAD_REQUEST,
        // #487 (owner's ruling, 2026-10-09) — Redis did not answer: a transient fault of OUR
        // store, 503 like `pipeline.script.pool_exhausted`, against the family's 500. The row is what
        // keeps §10.3's unanswered replay read apart from the expiry's 410.
        PipelineErrorCodes.Result.STORAGE_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #1287 §13.10: local retention binding unavailable or workspace result budget exhausted before work.
        PipelineErrorCodes.Result.POLICY_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Limits.RATE_LIMIT_EXCEEDED to HttpStatus.TOO_MANY_REQUESTS,
        // 083 — the fail-closed refusal shares the 429 and differs only in the code, so a
        // client back-off written against `rate_limit.*` needs no change to honour it.
        PipelineErrorCodes.Limits.RATE_LIMIT_UNAVAILABLE to HttpStatus.TOO_MANY_REQUESTS,
        PipelineErrorCodes.Limits.IDEMPOTENCY_KEY_REUSED to HttpStatus.CONFLICT,
        // #1039 — the published mutation's durable reservation could not be read or written: nothing ran (503).
        PipelineErrorCodes.Limits.IDEMPOTENCY_RESERVATION_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Workspace.HEADER_FORBIDDEN to HttpStatus.BAD_REQUEST,
        // §13.13 (055) — 409 like the pipeline.promotion family default, wired explicitly
        // so each code owns a row rather than being absorbed by the default (025 A2).
        PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES to HttpStatus.CONFLICT,
        // §13.13 (#778) — the receiver's lake-table check: 409 like its sibling, its own row (025 A2).
        PipelineErrorCodes.Versioning.PROMOTION_LAKE_TABLE_UNAVAILABLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_TARGET_IS_AUTHORING to HttpStatus.CONFLICT,
        // §13.13 (#523, promotion-tree-walk) — nine codes of the stepped promotion, each its own row (025 A2): eight
        // 409 refusals like the family default, and step_malformed a 400 — a step that cannot be read is a bad
        // request, and no state of the target would make it valid.
        PipelineErrorCodes.Page.INVALID_DESIGN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Page.RESERVED_SELECTOR to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Page.INVALID_REQUEST to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Page.UNSAFE_HTML to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Page.INVALID_ASSET to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Page.AUTHORING_DISABLED to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Page.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Page.LIMIT_EXCEEDED to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.Page.CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.REQUIREMENT_MISSING to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.ENROLLMENT_REQUIRED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.INCOMPATIBLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.RECOVERY_HOLD to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.BUSY to HttpStatus.TOO_MANY_REQUESTS,
        PipelineErrorCodes.Page.BINDING_INVALID to HttpStatus.INTERNAL_SERVER_ERROR,
        PipelineErrorCodes.Page.UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Page.RELEASE_BUSY to HttpStatus.CONFLICT,
        PipelineErrorCodes.Page.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Shape.INVALID_DESIGN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Shape.AUTHORING_DISABLED to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Shape.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Shape.CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Shape.RELEASE_BUSY to HttpStatus.CONFLICT,
        PipelineErrorCodes.Shape.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Content.INVALID_RECORD to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Content.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Content.CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Content.QUOTA to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_SENDER_OUTDATED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_RECEIPT_CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Versioning.PROMOTION_TARGET_CHANGED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_PLAN_LIMIT_EXCEEDED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_CANNOT_BE_ORDERED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_NAME_HELD to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_PIN_NAME_UNKNOWN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Versioning.PROMOTION_PIN_IDENTITY_MISMATCH to HttpStatus.CONFLICT,
        // §13.13 (055) — a transport failure reaching the target: 502, against the
        // promotion family's 409. It is the one promotion code that is not a refusal.
        PipelineErrorCodes.Versioning.PROMOTION_TARGET_UNREACHABLE to HttpStatus.BAD_GATEWAY,
        // §13.13/§13.9 (102) — the typed-confirm dialog guard is a 400 against both
        // version families' 409 default: the caller's own input was wrong, nothing about
        // the version refused. Wired explicitly for that reason (025 A2).
        PipelineErrorCodes.Versioning.CONFIRM_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.VERSION_CONFIRM_MISMATCH to HttpStatus.BAD_REQUEST,
        // §13.20 (#194 lane D) — the parameter-set codes whose status differs from their
        // family default (or owns a row where no family status exists: `parameter.not_found`
        // has no status family at all, so unmapped it would answer 500). Wired explicitly so
        // each code owns a row, the 025 A2 convention:
        PipelineErrorCodes.Parameters.NOT_FOUND to HttpStatus.NOT_FOUND,
        // #320 — `parameter.in_use` shares no family prefix (`parameter.version.` is the 409 family): a dashboard
        // pins the set, so the purge or discard is refused like `template.in_use` and `pipeline.version.pinned`.
        PipelineErrorCodes.Parameters.IN_USE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Parameters.EVALUATE_UNKNOWN_PARAMETER to HttpStatus.BAD_REQUEST,
        // #1135 D4 — a set whose pickers read the end user, evaluated where no end user exists: the set's state
        // refuses the surface (409, against the evaluate family's 400), not the caller's input.
        PipelineErrorCodes.Parameters.EVALUATE_END_USER_REQUIRED to HttpStatus.CONFLICT,
        PipelineErrorCodes.Parameters.EVALUATE_RESPONSE_TOO_LARGE to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.Parameters.EVALUATE_TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        PipelineErrorCodes.Parameters.DUPLICATE_NAME to HttpStatus.CONFLICT,
        PipelineErrorCodes.Parameters.VERSION_CONFIRM_MISMATCH to HttpStatus.BAD_REQUEST,
        // §13.22 (#10 L1a) — the visualization codes whose status differs from their family default, or that
        // have no family status at all (`not_found`, `test.*`): wired explicitly, the 025 A2 convention.
        PipelineErrorCodes.Visualization.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Visualization.NAME_TAKEN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Visualization.IMPORT_ID_TAKEN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Visualization.TEST_SESSION_NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Visualization.TEST_SESSION_EXPIRED to HttpStatus.GONE,
        PipelineErrorCodes.Visualization.TEST_SCREENSHOT_TOO_LARGE to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.Visualization.TEST_SCREENSHOT_INVALID to HttpStatus.BAD_REQUEST,
        // §13.23 (#10 L1a) — the dashboard codes likewise; the runtime/refresh/key rows are L2's and L5's.
        PipelineErrorCodes.Dashboard.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Dashboard.NAME_TAKEN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.IMPORT_ID_TAKEN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.RUNTIME_CONFIGURATION_STALE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.RUNTIME_DEPENDENCY_MISSING to HttpStatus.CONFLICT,
        PipelineErrorCodes.Dashboard.REFRESH_SATURATED to HttpStatus.TOO_MANY_REQUESTS,
        PipelineErrorCodes.Dashboard.REFRESH_RESULT_TOO_LARGE to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Dashboard.REFRESH_NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Dashboard.KEY_KIND_REFUSED to HttpStatus.FORBIDDEN,
        // §13.9 (7b, the script types) — 400s, wired explicitly so each code owns a row
        // rather than being absorbed by a default (the 025 A2 convention).
        PipelineErrorCodes.Template.FREEMARKER_FORBIDDEN to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.CONTRACT_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.INVARIANT_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.TEST_FAILED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.BLOCKS_NOT_ALLOWED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.RENDER_NOT_APPLICABLE to HttpStatus.BAD_REQUEST,
        // §13.9 (7e, the semantic link) — an `implements` entry that is not a citable fact:
        // 400, not a 404 — the payload is the caller's to fix, and the one answer for
        // "absent" and "not yours" is what keeps it from being an existence oracle.
        PipelineErrorCodes.Template.IMPLEMENTS_UNRESOLVED to HttpStatus.BAD_REQUEST,
        // #517 (release-dependencies record §14) — every family's `<family>.release.` prefix defaults to 409; three
        // reasons are not state conflicts: a cascade consent without a preview digest is 428 (obtain a plan
        // first), a malformed plan is the caller's 400, and a closure over a configured bound is 422.
        PipelineErrorCodes.Versioning.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Versioning.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Versioning.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Template.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Template.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Template.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Parameters.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Parameters.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Parameters.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Visualization.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Visualization.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Visualization.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Dashboard.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Dashboard.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Dashboard.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        PipelineErrorCodes.Endpoint.RELEASE_PLAN_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Endpoint.RELEASE_PLAN_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Endpoint.RELEASE_DEPENDENCY_LIMIT to HttpStatus.UNPROCESSABLE_CONTENT,
        // #786 E.3 (record §25.4, erratum (6)) — the release-planning deadline expired: the metadata database did not
        // answer in time, so no plan was built. Retryable: 503 + the catalog's constant Retry-After, WARN without a
        // stack ([EXPECTED_UNAVAILABLE]); one row per family because the ROOT's family prefixes the code.
        PipelineErrorCodes.Versioning.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Template.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Parameters.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Visualization.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Dashboard.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Endpoint.RELEASE_METADATA_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // §13.7 (055) — 401 like the auth.promotion family default, same A2 reason.
        PipelineErrorCodes.Auth.PROMOTION_KEY_INVALID to HttpStatus.UNAUTHORIZED,
        // §13.7 — bad credentials is the one `auth.login.*` code that is a 401,
        // not the family's 403: it answers "not authenticated", not "forbidden".
        PipelineErrorCodes.Auth.LOGIN_BAD_CREDENTIALS to HttpStatus.UNAUTHORIZED,
        // §13.7 — 403 like the auth family default, wired explicitly so the code owns a
        // row rather than being absorbed by the default (the 025 A2 convention).
        PipelineErrorCodes.Auth.SESSION_REQUIRED to HttpStatus.FORBIDDEN,
        // RBAC round 1 §13.7. The two 403s are wired explicitly rather than absorbed by an
        // `auth.` family default, because there is no such default: `auth.role_required`
        // and `auth.key_issuer_role_lost` are bare `auth.` codes with no dotted family, so
        // a missing row here would resolve to the catalog's 500 for an unknown code.
        co.datapipelines.auth.AuthErrorCodes.ROLE_REQUIRED to HttpStatus.FORBIDDEN,
        co.datapipelines.auth.AuthErrorCodes.KEY_ISSUER_ROLE_LOST to HttpStatus.FORBIDDEN,
        // 131 §B — the owner ruled 2026-09-14 that a deactivated workspace answers
        // not-found on every surface, keys included; the code stays
        // `auth.key_workspace_inactive` because the holder already knows the workspace
        // exists and an operator greps for it.
        co.datapipelines.auth.AuthErrorCodes.KEY_WORKSPACE_INACTIVE to HttpStatus.NOT_FOUND,
        // 180 (D15) — a deactivated user's credential is refused with its own 401, a bare
        // `auth.` code with no dotted family, so it is wired explicitly like the two 403s
        // above rather than resolving to the catalog's 500 for an unknown code.
        co.datapipelines.auth.AuthErrorCodes.PRINCIPAL_DEACTIVATED to HttpStatus.UNAUTHORIZED,
        // #847 — the native secret verification could not answer: a server-side, transient fault,
        // so 503. A bare three-segment `auth.` code with no family default, wired explicitly
        // rather than resolving to the catalog's 500.
        co.datapipelines.auth.AuthErrorCodes.SECRET_VERIFICATION_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #1237 — management MFA session assurance, authoritative storage/limiter outage and shared rate limit.
        co.datapipelines.auth.AuthErrorCodes.MFA_REQUIRED to HttpStatus.UNAUTHORIZED,
        co.datapipelines.auth.AuthErrorCodes.AUTHORIZATION_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        co.datapipelines.auth.AuthErrorCodes.RATE_LIMITED to HttpStatus.TOO_MANY_REQUESTS,
        // 179 (D16) — a `user` key is minted by the login hook, never on demand. A 400 like
        // `auth.api_key.expiry_invalid`: the credential is fine, the KIND is not mintable on
        // a request surface.
        co.datapipelines.auth.AuthErrorCodes.KEY_KIND_NOT_MINTABLE to HttpStatus.BAD_REQUEST,
        // Keys v2 A18 — a bare `auth.` code, wired explicitly (the 025 A2 convention): the
        // create path named a live key's name. A 409, the one auth code that is a conflict.
        co.datapipelines.auth.AuthErrorCodes.KEY_NAME_TAKEN to HttpStatus.CONFLICT,
        // D-R7: an ungranted datasource is INVISIBLE, so its refusal is the not-found
        // status, not the datasource family's default.
        co.datapipelines.datasources.DatasourceErrorCodes.GRANT_REQUIRED to HttpStatus.NOT_FOUND,
        // §13.12's CRUD codes break the workspace.* family default (403, the resolution
        // codes) — the surfaces slice's rows each carry their own status.
        // SESSION_REQUIRED is 403 like the family default, but wired explicitly so the
        // code has a row here, not an absorption (025 A2).
        PipelineErrorCodes.Workspace.SESSION_REQUIRED to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Workspace.NOT_FOUND to HttpStatus.NOT_FOUND,
        // D-R5: a deactivated workspace is a 404 for the same reason an unreachable one is
        // — deactivation must not be a signal a caller can read off a status code.
        PipelineErrorCodes.Workspace.INACTIVE to HttpStatus.NOT_FOUND,
        // 113 §13.12: the workspace resolved; the invitation addressed did not exist.
        PipelineErrorCodes.Workspace.INVITATION_NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Workspace.LAST_ADMIN to HttpStatus.CONFLICT,
        PipelineErrorCodes.Workspace.SELF_MEMBERSHIP to HttpStatus.CONFLICT,
        PipelineErrorCodes.Workspace.NAME_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Workspace.DUPLICATE_NAME to HttpStatus.CONFLICT,
        PipelineErrorCodes.Workspace.IN_USE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Workspace.WRITE_BUSY to HttpStatus.CONFLICT,
        // §13.9 — the T23 mapping: the workspace UNIQUE(name) violation is a 409.
        PipelineErrorCodes.Template.DUPLICATE_NAME to HttpStatus.CONFLICT,
        // 074 §13.14 / rest-api §19.6 — the published-endpoint status table. Only the
        // request-validator codes take the family's 400 default.
        PipelineErrorCodes.Endpoint.PATH_CONFLICT to HttpStatus.CONFLICT,
        // Publish-time refusal. The SERVE path returns this same code as 503 (§19.4) and
        // sets that status on its own response rather than through this catalog: the code
        // says what is wrong, the surface says when it was found.
        PipelineErrorCodes.Endpoint.PIPELINE_NOT_READONLY to HttpStatus.CONFLICT,
        PipelineErrorCodes.Endpoint.PIPELINE_NOT_RELEASED to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Endpoint.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Endpoint.METHOD_NOT_ALLOWED to HttpStatus.METHOD_NOT_ALLOWED,
        PipelineErrorCodes.Endpoint.NOT_ACCEPTABLE to HttpStatus.NOT_ACCEPTABLE,
        PipelineErrorCodes.Endpoint.KEY_NOT_BOUND to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Endpoint.KEY_KIND_REFUSED to HttpStatus.FORBIDDEN,
        // #1037 §13.14 — the method era. A publish naming a method the surface does not
        // publish is the caller's request (400, the family default, stated here because §13
        // states it); the mutations gate is a withhold, not the caller's fault (503).
        PipelineErrorCodes.Endpoint.METHOD_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Endpoint.MUTATIONS_DISABLED to HttpStatus.SERVICE_UNAVAILABLE,
        // level 2 §13.14 — an API promoted as its own row: a release whose hash is not the receiver's recomputation is
        // the sender's malformed request (400); a release the target's timeout bounds refuse is a state conflict of
        // the target (409).
        PipelineErrorCodes.Endpoint.PROMOTION_HASH_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Endpoint.PROMOTION_TIMEOUT_OUT_OF_BOUNDS to HttpStatus.CONFLICT,
        // #1038 §13.14 — the structured request body. A GET pin of a body-requiring pipeline is a state conflict
        // like its read-only sibling (409); the transport refusals carry their own HTTP meanings (413, 415); the
        // per-defect body code takes the request family's 400.
        PipelineErrorCodes.Endpoint.REQUEST_BODY_INCOMPATIBLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.EndpointRequest.TOO_LARGE to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.EndpointRequest.UNSUPPORTED_MEDIA_TYPE to HttpStatus.UNSUPPORTED_MEDIA_TYPE,
        // #1039 §13.14 — a dependency a published mutation needs before admission was down: a withhold, not the
        // caller's fault (503). The Idempotency-Key entry takes the request family's 400.
        PipelineErrorCodes.Endpoint.DEPENDENCY_UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #1043 §13.27 — runtime capture: one active window per route and method (409), a window or a captured
        // detail absent in the selected workspace (404), a captured detail past its expiry (410, gone for good), and a
        // refused start (400: a GET route or a malformed correlation filter).
        PipelineErrorCodes.ExecutionCapture.ALREADY_ACTIVE to HttpStatus.CONFLICT,
        PipelineErrorCodes.ExecutionCapture.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.ExecutionCapture.EXPIRED to HttpStatus.GONE,
        PipelineErrorCodes.ExecutionCapture.INVALID to HttpStatus.BAD_REQUEST,
        // #1365 §13.28 — the managed settings' administration. No family default: each of the eight is explicit.
        PipelineErrorCodes.Configuration.INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Configuration.PRECONDITION_REQUIRED to HttpStatus.PRECONDITION_REQUIRED,
        PipelineErrorCodes.Configuration.READ_ONLY to HttpStatus.FORBIDDEN,
        PipelineErrorCodes.Configuration.REVISION_MISSING to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Configuration.STALE to HttpStatus.PRECONDITION_FAILED,
        PipelineErrorCodes.Configuration.COMMAND_CONFLICT to HttpStatus.CONFLICT,
        PipelineErrorCodes.Configuration.INCOMPATIBLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Configuration.UNAVAILABLE to HttpStatus.SERVICE_UNAVAILABLE,
        // #786 §13.14 — an unknown API version is a 404 under the version family's 409; an exact pin the caller's
        // posture does not admit, and an authoring-disabled deployment's API write, are state conflicts (409) under
        // the family's 400. `endpoint.pipeline_version.not_found` keeps the 400: the request names a version that
        // is not there (a restore's missing pin is the native 400, record §25.4).
        PipelineErrorCodes.Endpoint.VERSION_NOT_FOUND to HttpStatus.NOT_FOUND,
        // The purge dialog's typed confirm is the caller's input, never the version's state: 400, as its twins.
        PipelineErrorCodes.Endpoint.VERSION_CONFIRM_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Endpoint.PIPELINE_VERSION_NOT_ELIGIBLE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Endpoint.AUTHORING_DISABLED to HttpStatus.CONFLICT,
        // 118 §13.15 — the learned semantic layer. Bare `semantics.` codes with no family
        // default (the auth.role_required reasoning): each row is explicit.
        PipelineErrorCodes.Semantics.KIND_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.FACT_INVALID to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.REF_UNRESOLVED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.REF_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.EVIDENCE_REFUSED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.EVIDENCE_FAILED to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Semantics.DUPLICATE to HttpStatus.CONFLICT,
        PipelineErrorCodes.Semantics.NOT_FOUND to HttpStatus.NOT_FOUND,
        // 120 §13.16 — a bare `mcp.` code with no family default (the semantics reasoning):
        // the row is explicit. Emitted over MCP only; the status exists so the envelope's
        // mapping stays total.
        PipelineErrorCodes.Mcp.DOC_NOT_FOUND to HttpStatus.NOT_FOUND,
        // §13.18 (7c, the SCRIPT node) — the two rows against the family's 500 default:
        // the engine's own timeout is 504 like its node/statement-level siblings, and the
        // pool's exhaustion is a transient 503 (record §4.3). `script.js.unavailable` is
        // a save-time refusal (400); through the evaluate surface the rest keep the default.
        PipelineErrorCodes.Script.TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
        PipelineErrorCodes.Script.POOL_EXHAUSTED to HttpStatus.SERVICE_UNAVAILABLE,
        PipelineErrorCodes.Script.JS_UNAVAILABLE to HttpStatus.BAD_REQUEST,
        // #194 §13.20 — a taken set name is a 409 (the UNIQUE constraint, the pipeline/template twin);
        // an absent or lens-hidden set a 404; a wrong typed confirmation the caller's 400; the
        // evaluate's whole-request refusals 413 (response budget) and 504 (the house deadline mapping).
        PipelineErrorCodes.Parameters.DUPLICATE_NAME to HttpStatus.CONFLICT,
        PipelineErrorCodes.Parameters.NOT_FOUND to HttpStatus.NOT_FOUND,
        PipelineErrorCodes.Parameters.VERSION_CONFIRM_MISMATCH to HttpStatus.BAD_REQUEST,
        PipelineErrorCodes.Parameters.EVALUATE_RESPONSE_TOO_LARGE to HttpStatus.CONTENT_TOO_LARGE,
        PipelineErrorCodes.Parameters.EVALUATE_TIMEOUT to HttpStatus.GATEWAY_TIMEOUT,
    )
