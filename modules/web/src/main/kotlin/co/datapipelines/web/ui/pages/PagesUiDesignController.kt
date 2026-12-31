package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.LivePreviewCommand
import co.datapipelines.application.pages.LivePreviewMintOutcome
import co.datapipelines.application.pages.LivePreviewMintRequest
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.application.pages.PreviewSessionBinding
import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.JwtService
import co.datapipelines.auth.OidcSuccessHandler
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesIngressConfig
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pages.PreviewRecordsMode
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.pages.PagesSystemJsonSupport
import co.datapipelines.web.ui.ShellPage
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.beans.factory.ObjectProvider
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID

/**
 * Platform UI forms for page creation, draft replacement, validation, lifecycle confirmations,
 * and live preview form/exchange shell (#1354 A1–A3).
 */
@Controller
@RequestMapping("/pages-admin/{workspaceId}/pages")
@Suppress("LongParameterList", "TooManyFunctions", "LargeClass")
class PagesUiDesignController(
    private val authoring: PagesAuthoringService,
    private val access: PrivatePageAccess,
    private val sessionAuthority: EditorialSessionAuthority,
    private val livePreview: LivePreviewCommand,
    private val compatibility: DesignCompatibility,
    private val ingress: ObjectProvider<PagesIngressConfig>,
    private val pagesProperties: co.datapipelines.web.config.PagesProperties,
    private val jwtService: JwtService,
    private val authProperties: AuthProperties,
    private val text: PagesTextProvider,
) : ShellPage {
    @GetMapping("/catalog")
    @RequiredScope(Permission.PAGE_READ)
    fun catalog(
        @PathVariable workspaceId: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        model.addAttribute("pagesRoot", "/pages-admin/$workspaceId/pages")
        val principal = currentPrincipal()
        return try {
            val cat =
                authoring.catalog(workspaceId) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_READ)
                }
            model.addAttribute("catalog", cat)
            "pages/catalog"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @GetMapping("/new")
    @RequiredScope(Permission.PAGE_EDIT)
    fun newForm(
        @PathVariable workspaceId: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
            if (pin != null) continuity.revalidate(pin)
            populateDesignForm(model, workspaceId, null, "", "", null)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping
    @RequiredScope(Permission.PAGE_EDIT)
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") body: String,
        @RequestParam(defaultValue = "") demo: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = parseAndMergeDesignForm(body, demo, DesignKind.PAGE)
            val receipt =
                authoring.createDesign(workspaceId, DesignKind.PAGE, principal.userId, payload) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                }
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/pages/${receipt.id}?version=${receipt.version}")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateDesignForm(model, workspaceId, null, body, demo, null)
            "pages/design-form"
        }
    }

    @GetMapping("/{id}/edit")
    @RequiredScope(Permission.PAGE_EDIT)
    fun editForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val detail =
                authoring.getDesign(workspaceId, DesignKind.PAGE, id, null, {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                    ReadLens.Everything
                })
            val draftSummary = detail.versions.firstOrNull { it.status == co.datapipelines.pages.DesignStatus.DRAFT }
            val editDetail =
                if (draftSummary != null && draftSummary.version != detail.version) {
                    authoring.getDesign(workspaceId, DesignKind.PAGE, id, draftSummary.version, {
                        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                        ReadLens.Everything
                    })
                } else {
                    detail
                }
            populateDesignForm(model, workspaceId, id, editDetail.rawBody, "", draftSummary?.hash)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping("/{id}/save")
    @RequiredScope(Permission.PAGE_EDIT)
    fun save(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "") body: String,
        @RequestParam(defaultValue = "") demo: String,
        @RequestParam(name = "expected_hash", defaultValue = "") expectedHash: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = parseAndMergeDesignForm(body, demo, DesignKind.PAGE)
            val receipt =
                authoring.replaceDesign(
                    workspaceId,
                    DesignKind.PAGE,
                    id,
                    principal.userId,
                    payload,
                    expectedHash.takeIf { it.isNotBlank() },
                ) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                }
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/pages/$id?version=${receipt.version}")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateDesignForm(model, workspaceId, id, body, demo, expectedHash)
            "pages/design-form"
        }
    }

    @PostMapping("/validate")
    @RequiredScope(Permission.PAGE_EDIT)
    fun validate(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") body: String,
        @RequestParam(defaultValue = "") demo: String,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = parseAndMergeDesignForm(body, demo, DesignKind.PAGE)
            val result =
                authoring.validateDesign(workspaceId, DesignKind.PAGE, payload) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                }
            populateDesignForm(model, workspaceId, null, body, demo, null)
            model.addAttribute("validation", result)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateDesignForm(model, workspaceId, null, body, demo, null)
            "pages/design-form"
        }
    }

    @GetMapping("/{id}/release")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun releaseForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.RELEASE, version, response, model)

    @PostMapping("/{id}/release")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun releaseSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "expected_site_revision", required = false) expectedSiteRevision: Long?,
        @RequestParam(name = "expose_first", defaultValue = "false") exposeFirst: Boolean,
        @RequestParam(name = "inputs", required = false) inputsJson: String?,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        lifecycleSubmit(
            workspaceId,
            id,
            DesignTransition.RELEASE,
            version,
            expectedHash,
            expectedRevision,
            expectedSiteRevision,
            exposeFirst,
            inputsJson,
            response,
            model,
        )

    @GetMapping("/{id}/switch")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun switchForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.SWITCH, version, response, model)

    @PostMapping("/{id}/switch")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun switchSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "expected_site_revision", required = false) expectedSiteRevision: Long?,
        @RequestParam(name = "inputs", required = false) inputsJson: String?,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        lifecycleSubmit(
            workspaceId,
            id,
            DesignTransition.SWITCH,
            version,
            expectedHash,
            expectedRevision,
            expectedSiteRevision,
            false,
            inputsJson,
            response,
            model,
        )

    @GetMapping("/{id}/discard")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun discardForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.DISCARD, version, response, model)

    @PostMapping("/{id}/discard")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun discardSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        lifecycleSubmit(
            workspaceId,
            id,
            DesignTransition.DISCARD,
            version,
            expectedHash,
            expectedRevision,
            null,
            false,
            null,
            response,
            model,
        )

    @GetMapping("/{id}/restore")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun restoreForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.RESTORE, version, response, model)

    @PostMapping("/{id}/restore")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun restoreSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        lifecycleSubmit(
            workspaceId,
            id,
            DesignTransition.RESTORE,
            version,
            expectedHash,
            expectedRevision,
            null,
            false,
            null,
            response,
            model,
        )

    @GetMapping("/{id}/purge")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun purgeForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.PURGE, version, response, model)

    @PostMapping("/{id}/purge")
    @RequiredScope(Permission.PAGE_RELEASE)
    fun purgeSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        lifecycleSubmit(
            workspaceId,
            id,
            DesignTransition.PURGE,
            version,
            expectedHash,
            expectedRevision,
            null,
            false,
            null,
            response,
            model,
        )

    /** Live preview GET: displays a fresh authorized form without creating or consuming any handoff token (A3). */
    @GetMapping("/{id}/preview")
    @RequiredScope(Permission.PAGE_PREVIEW)
    @Suppress("ReturnCount")
    fun previewForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val cfg = ingress.ifAvailable
        if (cfg == null || pagesProperties.normalizedPreviewOrigin() == null) {
            PagesUiSupport.applyError(
                model,
                response,
                DatapipelinesException(PagesErrorCodes.PAGE_REQUIREMENT_MISSING, "Mixed preview origin is not configured"),
                text,
            )
            return "pages/error"
        }
        val principal = currentPrincipal()
        return try {
            val target =
                authoring.getPreviewTarget(workspaceId, id, version) {
                    val fresh = sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_PREVIEW)
                    co.datapipelines.application.pages.PreviewTargetAccess(
                        canReadDrafts = fresh.holds(Permission.PAGE_EDIT),
                        visiblePageNames = previewVisibleNames(fresh, workspaceId),
                    )
                }
            populatePreviewForm(model, workspaceId, id, target.name, target.version, target.hash, "published", "{}")
            "pages/preview-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    /** Live preview POST: mints a single-use handoff and returns the private no-store 200 exchange shell (A3). */
    @PostMapping("/{id}/preview")
    @RequiredScope(Permission.PAGE_PREVIEW)
    @Suppress("LongParameterList", "ReturnCount")
    fun previewSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        @RequestParam(name = "expected_hash", defaultValue = "") expectedHash: String,
        @RequestParam(name = "records", defaultValue = "published") records: String,
        @RequestParam(name = "inputs", defaultValue = "{}") inputsJson: String,
        @RequestParam(name = "detail", required = false) detailSlug: String?,
        @RequestParam(name = "site_id", required = false) siteIdParam: UUID?,
        request: HttpServletRequest,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        val trimmedHash = expectedHash.trim()
        if (trimmedHash.isEmpty()) {
            return previewFormValidationError(
                model,
                response,
                DatapipelinesException(
                    PagesErrorCodes.PAGE_INVALID_REQUEST,
                    "Field 'expected_hash' is required",
                    mapOf("field" to "expected_hash"),
                ),
                workspaceId,
                id,
                version,
                expectedHash,
                records,
                inputsJson,
            )
        }
        val parsed =
            try {
                parsePreviewSubmission(records, inputsJson)
            } catch (ex: DatapipelinesException) {
                return previewFormValidationError(model, response, ex, workspaceId, id, version, expectedHash, records, inputsJson)
            }
        val siteId = siteIdParam ?: resolveSiteId(principal, workspaceId, id, version)
        val sessionId = bindUiPreviewSession(request, principal, workspaceId)
        if (sessionId == null) {
            PagesUiSupport.applyError(
                model,
                response,
                DatapipelinesException(co.datapipelines.auth.AuthErrorCodes.SESSION_INVALID, "Valid interactive session required"),
                text,
            )
            return "pages/error"
        }
        val outcome =
            livePreview.mint(
                LivePreviewMintRequest(
                    workspaceId = workspaceId,
                    siteId = siteId,
                    pageId = id,
                    requestedVersion = version,
                    expectedBodyHash = trimmedHash,
                    rawQuery = parsed.second,
                    detail = detailSlug?.takeIf { it.isNotBlank() },
                    sessionId = sessionId,
                    actorId = principal.userId,
                    channel = PagesChannel.UI,
                    recordsMode = parsed.first,
                ),
            )
        return renderPreviewOutcome(outcome, workspaceId, id, version, expectedHash, records, inputsJson, response, model)
    }

    private fun parsePreviewSubmission(
        records: String,
        inputsJson: String,
    ): Pair<PreviewRecordsMode, Map<String, List<String>>> {
        val recordsMode =
            PreviewRecordsMode.parseOrNull(records)
                ?: throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Invalid records mode")
        val rawQuery =
            if (inputsJson.isBlank()) {
                emptyMap()
            } else {
                val node = PagesSystemJsonSupport.parseObject(inputsJson, PagesErrorCodes.PAGE_INVALID_REQUEST)
                buildMap<String, List<String>> {
                    for ((k, v) in node.properties()) {
                        if (v.isArray) {
                            put(k, v.map { it.asText() })
                        } else if (!v.isNull) {
                            put(k, listOf(v.asText()))
                        }
                    }
                }
            }
        return recordsMode to rawQuery
    }

    @Suppress("LongParameterList")
    private fun renderPreviewOutcome(
        outcome: LivePreviewMintOutcome,
        workspaceId: UUID,
        id: UUID,
        version: Int?,
        expectedHash: String,
        records: String,
        inputsJson: String,
        response: HttpServletResponse,
        model: Model,
    ): String =
        when (outcome) {
            is LivePreviewMintOutcome.Minted -> {
                val frameMode = if (outcome.previewOrigin.scheme == "https") "iframe" else "top-level"
                model.addAttribute("handoff", outcome.token)
                model.addAttribute("exchangeUrl", "${outcome.previewOrigin.url}/preview/exchange")
                model.addAttribute("previewMode", frameMode)
                model.addAttribute(
                    "frameTitle",
                    text.text(PagesTextKey.PREVIEW_FRAME_TITLE, mapOf("page" to id.toString())),
                )
                model.addAttribute("reviewUrl", "/pages-admin/$workspaceId/pages/$id/preview?version=${outcome.snapshot.pageVersion}")
                "pages/preview-exchange"
            }

            is LivePreviewMintOutcome.Refused -> {
                val ex =
                    DatapipelinesException(
                        outcome.code,
                        outcome.message,
                        outcome.setting?.let { mapOf("setting" to it) }.orEmpty(),
                    )
                PagesUiSupport.applyError(model, response, ex, text)
                // Opaque 404, disabled authoring, or missing configuration renders error document with NO mint form (A3).
                if (outcome.status == HttpServletResponse.SC_NOT_FOUND ||
                    outcome.code == PagesErrorCodes.PAGE_REQUIREMENT_MISSING ||
                    outcome.code == PagesErrorCodes.PAGE_AUTHORING_DISABLED
                ) {
                    "pages/error"
                } else {
                    populatePreviewForm(model, workspaceId, id, id.toString(), version, expectedHash, records, inputsJson)
                    "pages/preview-form"
                }
            }
        }

    private fun lifecycleForm(
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val authRelease = {
                PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.PAGE_RELEASE)
            }
            if (verb == DesignTransition.RESTORE) {
                val targetVersion =
                    version ?: throw DatapipelinesException(PagesErrorCodes.PAGE_NOT_FOUND, "Discarded version required")
                val target = authoring.getRestoreTarget(workspaceId, DesignKind.PAGE, id, targetVersion, authorize = authRelease)
                populateLifecycleModel(model, workspaceId, id, verb, target.version, target.hash, target.revision, target.siteRevision)
            } else {
                val detail =
                    authoring.getDesign(workspaceId, DesignKind.PAGE, id, version, {
                        authRelease()
                        ReadLens.Everything
                    })
                val formSiteRev =
                    if (verb == DesignTransition.SWITCH && detail.exposedVersion == null) null else detail.siteRevision
                populateLifecycleModel(model, workspaceId, id, verb, detail.version, detail.hash, detail.revision, formSiteRev)
            }
            "pages/lifecycle-confirm"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @Suppress("LongParameterList")
    private fun lifecycleSubmit(
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        expectedHash: String,
        expectedRevision: Long,
        expectedSiteRevision: Long?,
        exposeFirst: Boolean,
        inputsJson: String?,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val authWrite = {
                PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.PAGE_RELEASE)
            }
            authWrite()
            val probeInputs = parseOptionalInputs(inputsJson)
            val receipt =
                authoring.lifecycleTransition(
                    workspaceId = workspaceId,
                    kind = DesignKind.PAGE,
                    id = id,
                    verb = verb,
                    version = version,
                    expectedHash = expectedHash,
                    expectedRevision = expectedRevision,
                    expectedSiteRevision = expectedSiteRevision,
                    exposeFirst = exposeFirst,
                    probeInputs = probeInputs,
                    actorId = principal.userId,
                    authorizeWrite = authWrite,
                )
            val target =
                if (verb == DesignTransition.PURGE && receipt.currentVersion == null) {
                    "/pages-admin/$workspaceId/pages"
                } else {
                    val v = receipt.currentVersion ?: version
                    "/pages-admin/$workspaceId/pages/$id?version=$v"
                }
            PagesUiSupport.seeOther(target)
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateLifecycleModel(model, workspaceId, id, verb, version, expectedHash, expectedRevision, expectedSiteRevision)
            "pages/lifecycle-confirm"
        }
    }

    private fun populateDesignForm(
        model: Model,
        workspaceId: UUID,
        id: UUID?,
        body: String,
        demo: String,
        expectedHash: String?,
    ) = PagesUiDesignFormSupport.populateDesignForm(model, workspaceId, id, body, demo, expectedHash)

    @Suppress("LongParameterList")
    private fun populateLifecycleModel(
        model: Model,
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        hash: String,
        revision: Long,
        siteRevision: Long?,
    ) = PagesUiDesignFormSupport.populateLifecycleModel(model, text, workspaceId, id, verb, version, hash, revision, siteRevision)

    @Suppress("LongParameterList")
    private fun populatePreviewForm(
        model: Model,
        workspaceId: UUID,
        id: UUID,
        pageName: String,
        version: Int?,
        expectedHash: String,
        records: String,
        inputsJson: String,
    ) = PagesUiDesignFormSupport.populatePreviewForm(model, workspaceId, id, pageName, version, expectedHash, records, inputsJson)

    private fun parseOptionalInputs(raw: String?): Map<String, String>? = PagesUiDesignFormSupport.parseOptionalInputs(raw)

    @Suppress("LongParameterList")
    private fun previewFormValidationError(
        model: Model,
        response: HttpServletResponse,
        ex: DatapipelinesException,
        workspaceId: UUID,
        id: UUID,
        version: Int?,
        expectedHash: String,
        records: String,
        inputsJson: String,
    ): String {
        PagesUiSupport.applyError(model, response, ex, text)
        populatePreviewForm(model, workspaceId, id, id.toString(), version, expectedHash, records, inputsJson)
        return "pages/preview-form"
    }

    private fun bindUiPreviewSession(
        request: HttpServletRequest,
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): String? {
        val rawSessionJwt = request.cookies?.firstOrNull { it.name == OidcSuccessHandler.SESSION_COOKIE }?.value
        return PreviewSessionBinding.bindFromSessionCookie(
            rawJwt = rawSessionJwt,
            principal = principal,
            workspaceId = workspaceId,
            channel = PagesChannel.UI,
            jwtService = jwtService,
            authProperties = authProperties,
        )
    }

    private fun previewVisibleNames(
        fresh: AuthenticatedPrincipal,
        workspaceId: UUID,
    ): Set<String>? {
        if (!fresh.isLensed) return null
        val view = access.view(workspaceId, Permission.PAGE_READ)
        return if (view == null || !view.pagesAvailable) emptySet() else (view.pages as? ReadLens.Only)?.names
    }

    private fun resolveSiteId(
        principal: AuthenticatedPrincipal,
        workspaceId: UUID,
        pageId: UUID,
        requestedVersion: Int? = null,
    ): UUID {
        val canReadDrafts =
            runCatching {
                sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.PAGE_EDIT)
                true
            }.getOrDefault(false)
        val visibleNames = previewVisibleNames(principal, workspaceId)
        return authoring.resolvePreviewSiteId(
            workspaceId = workspaceId,
            id = pageId,
            requestedVersion = requestedVersion,
            access =
                co.datapipelines.application.pages
                    .PreviewTargetAccess(canReadDrafts, visibleNames),
        )
    }

    companion object {
        fun parseAndMergeDesignForm(
            body: String,
            demo: String,
            kind: DesignKind,
        ): ByteArray = PagesUiDesignFormSupport.parseAndMergeDesignForm(body, demo, kind)
    }
}

private object PagesUiDesignFormSupport {
    fun populateDesignForm(
        model: Model,
        workspaceId: UUID,
        id: UUID?,
        body: String,
        demo: String,
        expectedHash: String?,
    ) {
        model.addAttribute("family", "pages")
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("objectId", id)
        model.addAttribute("actionUrl", if (id == null) "/pages-admin/$workspaceId/pages" else "/pages-admin/$workspaceId/pages/$id/save")
        model.addAttribute("validateUrl", "/pages-admin/$workspaceId/pages/validate")
        model.addAttribute("cancelUrl", if (id == null) "/pages-admin/$workspaceId/pages" else "/pages-admin/$workspaceId/pages/$id")
        model.addAttribute("bodyValue", body)
        model.addAttribute("demoValue", demo)
        model.addAttribute("expectedHash", expectedHash.orEmpty())
        model.addAttribute("showDemo", true)
    }

    @Suppress("LongParameterList")
    fun populateLifecycleModel(
        model: Model,
        text: PagesTextProvider,
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        hash: String,
        revision: Long,
        siteRevision: Long?,
    ) {
        val verbSlug = verb.name.lowercase()
        model.addAttribute("family", "pages")
        model.addAttribute("verb", verbSlug)
        model.addAttribute(
            "heading",
            text.text(PagesTextKey.CONFIRM_LIFECYCLE_HEADING, mapOf("action" to verbSlug, "version" to version.toString())),
        )
        model.addAttribute("actionUrl", "/pages-admin/$workspaceId/pages/$id/$verbSlug")
        model.addAttribute("cancelUrl", "/pages-admin/$workspaceId/pages/$id?version=$version")
        model.addAttribute("version", version)
        model.addAttribute("expectedHash", hash)
        model.addAttribute("expectedRevision", revision)
        model.addAttribute("expectedSiteRevision", siteRevision)
        model.addAttribute("allowExposeFirst", verb == DesignTransition.RELEASE)
        model.addAttribute("allowInputs", verb == DesignTransition.RELEASE || verb == DesignTransition.SWITCH)
    }

    @Suppress("LongParameterList")
    fun populatePreviewForm(
        model: Model,
        workspaceId: UUID,
        id: UUID,
        pageName: String,
        version: Int?,
        expectedHash: String,
        records: String,
        inputsJson: String,
    ) {
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("pageId", id)
        model.addAttribute("pageName", pageName)
        model.addAttribute("actionUrl", "/pages-admin/$workspaceId/pages/$id/preview")
        model.addAttribute("cancelUrl", "/pages-admin/$workspaceId/pages/$id")
        model.addAttribute("version", version)
        model.addAttribute("expectedHash", expectedHash)
        model.addAttribute("records", records)
        model.addAttribute("inputsJson", inputsJson)
    }

    fun parseOptionalInputs(raw: String?): Map<String, String>? {
        if (raw.isNullOrBlank()) return null
        val node = PagesSystemJsonSupport.parseObject(raw, PagesErrorCodes.PAGE_INVALID_REQUEST)
        return buildMap {
            for ((k, v) in node.properties()) {
                if (!v.isNull) put(k, v.asText())
            }
        }
    }

    fun parseAndMergeDesignForm(
        body: String,
        demo: String,
        kind: DesignKind,
    ): ByteArray {
        val code = if (kind == DesignKind.PAGE) PagesErrorCodes.PAGE_INVALID_DESIGN else PagesErrorCodes.SHAPE_INVALID_DESIGN
        val root = PagesSystemJsonSupport.parseObject(body, code)
        if (demo.isNotBlank()) {
            val demoNode = PagesSystemJsonSupport.parseObject(demo, code)
            val obj = root as com.fasterxml.jackson.databind.node.ObjectNode
            obj.set<com.fasterxml.jackson.databind.JsonNode>("demo", demoNode)
            return PagesSystemJsonSupport.requestMapper.writeValueAsBytes(obj)
        }
        return body.toByteArray(Charsets.UTF_8)
    }
}
