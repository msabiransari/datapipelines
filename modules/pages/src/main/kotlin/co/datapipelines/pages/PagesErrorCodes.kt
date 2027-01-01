package co.datapipelines.pages

/**
 * The 28 base DP Pages diagnostics of behavior record §7 (#1347). Domain and operator paths use these constants; each
 * code is registered in the product error catalog with the first handler that produces it (P2 registers 21, P7
 * `page.busy` and `page.binding_invalid`, P8 `page.enrollment_required` and the four content codes). The three
 * `page.locale.*` codes belong to #1249 and are not here.
 */
object PagesErrorCodes {
    // ---- page.* (18) ------------------------------------------------------------------------------------------
    const val PAGE_INVALID_DESIGN = "page.invalid_design"
    const val PAGE_RESERVED_SELECTOR = "page.reserved_selector"
    const val PAGE_INVALID_REQUEST = "page.invalid_request"
    const val PAGE_UNSAFE_HTML = "page.unsafe_html"
    const val PAGE_INVALID_ASSET = "page.invalid_asset"
    const val PAGE_AUTHORING_DISABLED = "page.authoring_disabled"
    const val PAGE_NOT_FOUND = "page.not_found"
    const val PAGE_LIMIT_EXCEEDED = "page.limit_exceeded"
    const val PAGE_CONFLICT = "page.conflict"
    const val PAGE_ENROLLMENT_REQUIRED = "page.enrollment_required"
    const val PAGE_REQUIREMENT_MISSING = "page.requirement_missing"
    const val PAGE_INCOMPATIBLE = "page.incompatible"
    const val PAGE_RECOVERY_HOLD = "page.recovery_hold"
    const val PAGE_BUSY = "page.busy"
    const val PAGE_BINDING_INVALID = "page.binding_invalid"
    const val PAGE_UNAVAILABLE = "page.unavailable"
    const val PAGE_RELEASE_BUSY = "page.release.busy"
    const val PAGE_RELEASE_METADATA_UNAVAILABLE = "page.release.metadata_unavailable"

    // ---- shape.* (6) ------------------------------------------------------------------------------------------
    const val SHAPE_INVALID_DESIGN = "shape.invalid_design"
    const val SHAPE_AUTHORING_DISABLED = "shape.authoring_disabled"
    const val SHAPE_NOT_FOUND = "shape.not_found"
    const val SHAPE_CONFLICT = "shape.conflict"
    const val SHAPE_RELEASE_BUSY = "shape.release.busy"
    const val SHAPE_RELEASE_METADATA_UNAVAILABLE = "shape.release.metadata_unavailable"

    // ---- content.* (4) ----------------------------------------------------------------------------------------
    const val CONTENT_INVALID_RECORD = "content.invalid_record"
    const val CONTENT_NOT_FOUND = "content.not_found"
    const val CONTENT_CONFLICT = "content.conflict"
    const val CONTENT_QUOTA = "content.quota"

    /** The HTTP statuses the codes map to. */
    const val OK: Int = 200
    const val BAD_REQUEST: Int = 400
    const val FORBIDDEN: Int = 403
    const val NOT_FOUND: Int = 404
    const val CONFLICT: Int = 409
    const val CONTENT_TOO_LARGE: Int = 413
    const val TOO_MANY_REQUESTS: Int = 429
    const val INTERNAL_ERROR: Int = 500
    const val UNAVAILABLE: Int = 503

    /** Every base code with its HTTP status (behavior record §7), in the order above. */
    val ALL: Map<String, Int> =
        linkedMapOf(
            PAGE_INVALID_DESIGN to BAD_REQUEST,
            PAGE_RESERVED_SELECTOR to BAD_REQUEST,
            PAGE_INVALID_REQUEST to BAD_REQUEST,
            PAGE_UNSAFE_HTML to BAD_REQUEST,
            PAGE_INVALID_ASSET to BAD_REQUEST,
            PAGE_AUTHORING_DISABLED to FORBIDDEN,
            PAGE_NOT_FOUND to NOT_FOUND,
            PAGE_LIMIT_EXCEEDED to CONTENT_TOO_LARGE,
            PAGE_CONFLICT to CONFLICT,
            PAGE_ENROLLMENT_REQUIRED to CONFLICT,
            PAGE_REQUIREMENT_MISSING to CONFLICT,
            PAGE_INCOMPATIBLE to CONFLICT,
            PAGE_RECOVERY_HOLD to CONFLICT,
            PAGE_BUSY to TOO_MANY_REQUESTS,
            PAGE_BINDING_INVALID to INTERNAL_ERROR,
            PAGE_UNAVAILABLE to UNAVAILABLE,
            PAGE_RELEASE_BUSY to CONFLICT,
            PAGE_RELEASE_METADATA_UNAVAILABLE to UNAVAILABLE,
            SHAPE_INVALID_DESIGN to BAD_REQUEST,
            SHAPE_AUTHORING_DISABLED to FORBIDDEN,
            SHAPE_NOT_FOUND to NOT_FOUND,
            SHAPE_CONFLICT to CONFLICT,
            SHAPE_RELEASE_BUSY to CONFLICT,
            SHAPE_RELEASE_METADATA_UNAVAILABLE to UNAVAILABLE,
            CONTENT_INVALID_RECORD to BAD_REQUEST,
            CONTENT_NOT_FOUND to NOT_FOUND,
            CONTENT_CONFLICT to CONFLICT,
            CONTENT_QUOTA to CONFLICT,
        )

    /** The HTTP status of a base [code]. */
    fun status(code: String): Int = requireNotNull(ALL[code]) { "$code is not a base Pages code" }
}
