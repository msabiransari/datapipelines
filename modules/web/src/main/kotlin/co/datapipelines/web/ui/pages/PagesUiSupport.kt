package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignRefusal
import co.datapipelines.pages.ContentStoreBusyException
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.ui.RoleModel
import jakarta.servlet.http.HttpServletResponse
import org.springframework.http.CacheControl
import org.springframework.http.HttpHeaders
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.ui.Model

/** Bound UI error view rendered without Spring form-binding tags (`SpringAdvisoryExemptionsTest`). */
data class PagesUiError(
    val status: Int,
    val code: String,
    val message: String,
    val fieldDiagnostics: Map<String, String> = emptyMap(),
    val setting: String? = null,
    val retryAfterSeconds: Int? = null,
)

/** Shared helpers for Pages UI controllers: 303 redirects, PagesText stamping, and error mapping (#1354 A1–A3). */
internal object PagesUiSupport {
    fun noStore(response: HttpServletResponse) {
        response.setHeader("Cache-Control", "private, no-store")
    }

    fun seeOther(location: String): ResponseEntity<Void> =
        ResponseEntity
            .status(HttpStatus.SEE_OTHER)
            .cacheControl(CacheControl.noStore())
            .header(HttpHeaders.LOCATION, location)
            .build()

    fun stampCommon(
        model: Model,
        text: PagesTextProvider,
    ) {
        RoleModel.stamp(model)
        model.addAttribute("t", buildTextMap(text))
    }

    fun applyError(
        model: Model,
        response: HttpServletResponse,
        ex: Throwable,
        text: PagesTextProvider,
    ): PagesUiError {
        val mapped = mapError(ex, text)
        response.status = mapped.status
        mapped.retryAfterSeconds?.let { response.setHeader(HttpHeaders.RETRY_AFTER, it.toString()) }
        model.addAttribute("error", mapped)
        return mapped
    }

    @Suppress("CyclomaticComplexMethod")
    fun mapError(
        ex: Throwable,
        text: PagesTextProvider,
    ): PagesUiError {
        if (ex is ContentStoreBusyException) {
            return PagesUiError(
                status = HttpStatus.TOO_MANY_REQUESTS.value(),
                code = PagesErrorCodes.PAGE_BUSY,
                message = text.text(PagesTextKey.ERROR_BUSY),
                retryAfterSeconds = ex.retryAfterSeconds.toInt().coerceAtLeast(1),
            )
        }
        if (ex is DesignRefusal) {
            val fields = ex.issues.associate { it.path to it.message }
            return PagesUiError(
                status = PagesErrorCodes.status(ex.code),
                code = ex.code,
                message = text.text(PagesTextKey.ERROR_VALIDATION_FAILED),
                fieldDiagnostics = fields,
            )
        }
        if (ex is DatapipelinesException) {
            val status = ApiErrorCatalog.statusFor(ex.code, ex.details).value()
            val retryAfter =
                ApiErrorCatalog.retryAfterSeconds(ex.code)
                    ?: (ex.details["retry_after_seconds"] as? Number)?.toInt()
            val setting = ex.details["setting"] as? String
            val field = ex.details["field"] as? String
            val diagnostics = if (field != null) mapOf(field to (ex.message ?: ex.code)) else emptyMap()
            return PagesUiError(
                status = status,
                code = ex.code,
                message = messageForCode(ex.code, text),
                fieldDiagnostics = diagnostics,
                setting = setting,
                retryAfterSeconds = retryAfter,
            )
        }
        return PagesUiError(
            status = HttpServletResponse.SC_INTERNAL_SERVER_ERROR,
            code = PipelineErrorCodes.Execution.ABORTED,
            message = text.text(PagesTextKey.STATUS_FAULT),
        )
    }

    @Suppress("CyclomaticComplexMethod")
    private fun messageForCode(
        code: String,
        text: PagesTextProvider,
    ): String =
        when (code) {
            PagesErrorCodes.PAGE_LIMIT_EXCEEDED -> {
                text.text(PagesTextKey.ERROR_LIMIT_EXCEEDED)
            }

            PagesErrorCodes.PAGE_RECOVERY_HOLD -> {
                text.text(PagesTextKey.ERROR_RECOVERY_HOLD)
            }

            PagesErrorCodes.PAGE_REQUIREMENT_MISSING -> {
                text.text(PagesTextKey.ERROR_REQUIREMENT_MISSING)
            }

            PagesErrorCodes.PAGE_CONFLICT, PagesErrorCodes.SHAPE_CONFLICT, PagesErrorCodes.CONTENT_CONFLICT,
            PagesErrorCodes.PAGE_RELEASE_BUSY, PagesErrorCodes.SHAPE_RELEASE_BUSY,
            PipelineErrorCodes.Versioning.PROMOTION_ACTIVATION_CONFLICT,
            -> {
                text.text(PagesTextKey.ERROR_CONFLICT)
            }

            PagesErrorCodes.PAGE_BUSY -> {
                text.text(PagesTextKey.ERROR_BUSY)
            }

            PagesErrorCodes.PAGE_AUTHORING_DISABLED, PagesErrorCodes.SHAPE_AUTHORING_DISABLED -> {
                text.text(PagesTextKey.ERROR_AUTHORING_DISABLED)
            }

            PagesErrorCodes.PAGE_ENROLLMENT_REQUIRED -> {
                text.text(PagesTextKey.ERROR_ENROLLMENT_REQUIRED)
            }

            PagesErrorCodes.PAGE_INCOMPATIBLE -> {
                text.text(PagesTextKey.ERROR_INCOMPATIBLE)
            }

            PagesErrorCodes.CONTENT_QUOTA -> {
                text.text(PagesTextKey.ERROR_QUOTA)
            }

            PagesErrorCodes.PAGE_INVALID_ASSET -> {
                text.text(PagesTextKey.ERROR_INVALID_ASSET)
            }

            PagesErrorCodes.PAGE_NOT_FOUND, PagesErrorCodes.SHAPE_NOT_FOUND, PagesErrorCodes.CONTENT_NOT_FOUND -> {
                text.text(PagesTextKey.STATUS_NOT_FOUND)
            }

            PagesErrorCodes.PAGE_UNAVAILABLE, PagesErrorCodes.PAGE_RELEASE_METADATA_UNAVAILABLE,
            PagesErrorCodes.SHAPE_RELEASE_METADATA_UNAVAILABLE,
            -> {
                text.text(PagesTextKey.TEMPORARY_REFUSAL)
            }

            "auth.role_required", "auth.session.required", "auth.session.invalid", "auth.session.expired" -> {
                text.text(PagesTextKey.ERROR_FORBIDDEN)
            }

            else -> {
                text.text(PagesTextKey.ERROR_VALIDATION_FAILED)
            }
        }

    @Suppress("LongMethod")
    internal fun buildTextMap(text: PagesTextProvider): Map<String, String> =
        mapOf(
            "pagesTitle" to text.text(PagesTextKey.PAGES_TITLE),
            "pagesNewTitle" to text.text(PagesTextKey.PAGES_NEW_TITLE),
            "pagesEditTitle" to text.text(PagesTextKey.PAGES_EDIT_TITLE),
            "catalogTitle" to text.text(PagesTextKey.PAGES_CATALOG_TITLE),
            "shapesTitle" to text.text(PagesTextKey.SHAPES_TITLE),
            "shapesNewTitle" to text.text(PagesTextKey.SHAPES_NEW_TITLE),
            "shapesEditTitle" to text.text(PagesTextKey.SHAPES_EDIT_TITLE),
            "sitesTitle" to text.text(PagesTextKey.SITES_TITLE),
            "sitesNewTitle" to text.text(PagesTextKey.SITES_NEW_TITLE),
            "sitesDetailTitle" to text.text(PagesTextKey.SITES_DETAIL_TITLE),
            "recordsTitle" to text.text(PagesTextKey.RECORDS_TITLE),
            "recordsNewTitle" to text.text(PagesTextKey.RECORDS_NEW_TITLE),
            "recordsEditTitle" to text.text(PagesTextKey.RECORDS_EDIT_TITLE),
            "demoReaders" to text.text(PagesTextKey.DEMO_READERS),
            "sampleLabel" to text.text(PagesTextKey.DEMO_SAMPLE_DATA),
            "fieldBody" to text.text(PagesTextKey.FIELD_BODY_LABEL),
            "fieldDemo" to text.text(PagesTextKey.FIELD_DEMO_LABEL),
            "fieldName" to text.text(PagesTextKey.FIELD_NAME_LABEL),
            "fieldValue" to text.text(PagesTextKey.FIELD_VALUE_LABEL),
            "fieldSlug" to text.text(PagesTextKey.FIELD_SLUG_LABEL),
            "fieldOrigin" to text.text(PagesTextKey.FIELD_ORIGIN_LABEL),
            "fieldEnabled" to text.text(PagesTextKey.FIELD_ENABLED_LABEL),
            "fieldBrandingAlt" to text.text(PagesTextKey.FIELD_BRANDING_ALT_LABEL),
            "fieldBrandingPng" to text.text(PagesTextKey.FIELD_BRANDING_PNG_LABEL),
            "fieldStore" to text.text(PagesTextKey.FIELD_STORE_LABEL),
            "fieldEvidenceId" to text.text(PagesTextKey.FIELD_EVIDENCE_ID_LABEL),
            "fieldRecordsMode" to text.text(PagesTextKey.FIELD_RECORDS_MODE_LABEL),
            "fieldInputs" to text.text(PagesTextKey.FIELD_INPUTS_LABEL),
            "fieldVersion" to text.text(PagesTextKey.FIELD_VERSION_LABEL),
            "fieldExposeFirst" to text.text(PagesTextKey.FIELD_EXPOSE_FIRST_LABEL),
            "sectionPolicies" to text.text(PagesTextKey.SECTION_POLICIES),
            "sectionGrants" to text.text(PagesTextKey.SECTION_GRANTS),
            "sectionEditorShapes" to text.text(PagesTextKey.SECTION_EDITOR_SHAPES),
            "sectionPages" to text.text(PagesTextKey.SECTION_PAGES),
            "sectionDiagnostics" to text.text(PagesTextKey.SECTION_DIAGNOSTICS),
            "diagnosticsPending" to text.text(PagesTextKey.DIAGNOSTICS_PENDING),
            "sourceCurrent" to text.text(PagesTextKey.SOURCE_CURRENT),
            "sourceStale" to text.text(PagesTextKey.SOURCE_STALE),
            "actionOpenRecords" to text.text(PagesTextKey.ACTION_OPEN_RECORDS),
            "actionEdit" to text.text(PagesTextKey.ACTION_EDIT),
            "actionSave" to text.text(PagesTextKey.ACTION_SAVE),
            "actionCreate" to text.text(PagesTextKey.ACTION_CREATE),
            "actionValidate" to text.text(PagesTextKey.ACTION_VALIDATE),
            "actionRemove" to text.text(PagesTextKey.ACTION_REMOVE),
            "actionCancel" to text.text(PagesTextKey.ACTION_CANCEL),
            "actionRelease" to text.text(PagesTextKey.ACTION_RELEASE),
            "actionSwitch" to text.text(PagesTextKey.ACTION_SWITCH),
            "actionDiscard" to text.text(PagesTextKey.ACTION_DISCARD),
            "actionRestore" to text.text(PagesTextKey.ACTION_RESTORE),
            "actionPurge" to text.text(PagesTextKey.ACTION_PURGE),
            "actionActivate" to text.text(PagesTextKey.ACTION_ACTIVATE),
            "actionDeactivate" to text.text(PagesTextKey.ACTION_DEACTIVATE),
            "actionReconcile" to text.text(PagesTextKey.ACTION_RECONCILE),
            "actionPublish" to text.text(PagesTextKey.ACTION_PUBLISH),
            "actionWithdraw" to text.text(PagesTextKey.ACTION_WITHDRAW),
            "actionArchive" to text.text(PagesTextKey.ACTION_ARCHIVE),
            "actionStartPreview" to text.text(PagesTextKey.ACTION_START_PREVIEW),
            "actionOpenPreviewTopLevel" to text.text(PagesTextKey.ACTION_OPEN_PREVIEW_TOP_LEVEL),
            "heldHeading" to text.text(PagesTextKey.HELD_STATUS_HEADING),
            "heldSummary" to text.text(PagesTextKey.HELD_STATUS_SUMMARY),
            "previewFormTitle" to text.text(PagesTextKey.PREVIEW_FORM_TITLE),
            "previewStarting" to text.text(PagesTextKey.PREVIEW_STARTING),
            "previewFallbackNotice" to text.text(PagesTextKey.PREVIEW_FALLBACK_NOTICE),
            "exchangeFallback" to text.text(PagesTextKey.EXCHANGE_FALLBACK),
            "errorHeading" to text.text(PagesTextKey.ERROR_SUMMARY_HEADING),
            "currencyUnconfigured" to text.text(PagesTextKey.CURRENCY_UNCONFIGURED),
            "lensUnavailable" to text.text(PagesTextKey.LENS_UNAVAILABLE),
            "empty" to text.text(PagesTextKey.EMPTY),
        )
}
