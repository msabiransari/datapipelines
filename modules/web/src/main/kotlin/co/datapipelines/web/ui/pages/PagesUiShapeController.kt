package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.PagesAuthoringService
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.currentPrincipal
import co.datapipelines.web.pages.PagesSystemJsonSupport
import co.datapipelines.web.ui.ShellPage
import jakarta.servlet.http.HttpServletResponse
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID

/** Platform UI list, detail, authoring forms, and lifecycle confirmations for Shapes (#1354 A1/A2). */
@Controller
@RequestMapping("/pages-admin/{workspaceId}/shapes")
@Suppress("TooManyFunctions")
class PagesUiShapeController(
    private val authoring: PagesAuthoringService,
    private val access: PrivatePageAccess,
    private val sessionAuthority: EditorialSessionAuthority,
    private val compatibility: DesignCompatibility,
    private val text: PagesTextProvider,
) : ShellPage {
    @GetMapping
    @RequiredScope(Permission.SHAPE_READ)
    fun list(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "20") limit: Int,
        @RequestParam(required = false) cursor: String?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            var unavailable = false
            val page =
                authoring.listDesigns(
                    workspaceId = workspaceId,
                    kind = DesignKind.SHAPE,
                    actorId = principal.userId,
                    resolveLens = {
                        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_READ)
                        val view =
                            access.view(workspaceId, Permission.SHAPE_READ)
                                ?: throw DatapipelinesException("workspace.not_found", "Workspace not found")
                        if (!view.shapesAvailable) {
                            unavailable = true
                            ReadLens.Only(emptySet())
                        } else {
                            view.shapes
                        }
                    },
                    limit = limit,
                    cursor = cursor,
                )
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("unavailable", unavailable)
            model.addAttribute("items", page.items)
            model.addAttribute("nextCursor", page.nextCursor)
            "pages/shapes-list"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @GetMapping("/{id}")
    @RequiredScope(Permission.SHAPE_READ)
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val view =
                authoring.getDesign(
                    workspaceId = workspaceId,
                    kind = DesignKind.SHAPE,
                    id = id,
                    requestedVersion = version,
                    resolveLens = { resolveShapeLens(principal, workspaceId) },
                )
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("shape", view)
            "pages/shape-detail"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @GetMapping("/new")
    @RequiredScope(Permission.SHAPE_EDIT)
    fun newForm(
        @PathVariable workspaceId: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
            if (pin != null) continuity.revalidate(pin)
            populateForm(model, workspaceId, null, "", null)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping
    @RequiredScope(Permission.SHAPE_EDIT)
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") body: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = PagesUiDesignController.parseAndMergeDesignForm(body, "", DesignKind.SHAPE)
            val receipt =
                authoring.createDesign(workspaceId, DesignKind.SHAPE, principal.userId, payload) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
                }
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/shapes/${receipt.id}?version=${receipt.version}")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateForm(model, workspaceId, null, body, null)
            "pages/design-form"
        }
    }

    @GetMapping("/{id}/edit")
    @RequiredScope(Permission.SHAPE_EDIT)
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
                authoring.getDesign(workspaceId, DesignKind.SHAPE, id, null, {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
                    ReadLens.Everything
                })
            val draftSummary = detail.versions.firstOrNull { it.status == co.datapipelines.pages.DesignStatus.DRAFT }
            val editDetail =
                if (draftSummary != null && draftSummary.version != detail.version) {
                    authoring.getDesign(workspaceId, DesignKind.SHAPE, id, draftSummary.version, {
                        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
                        ReadLens.Everything
                    })
                } else {
                    detail
                }
            populateForm(model, workspaceId, id, editDetail.rawBody, draftSummary?.hash)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping("/{id}/save")
    @RequiredScope(Permission.SHAPE_EDIT)
    fun save(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(defaultValue = "") body: String,
        @RequestParam(name = "expected_hash", defaultValue = "") expectedHash: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = PagesUiDesignController.parseAndMergeDesignForm(body, "", DesignKind.SHAPE)
            val receipt =
                authoring.replaceDesign(
                    workspaceId,
                    DesignKind.SHAPE,
                    id,
                    principal.userId,
                    payload,
                    expectedHash.takeIf { it.isNotBlank() },
                ) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
                }
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/shapes/$id?version=${receipt.version}")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateForm(model, workspaceId, id, body, expectedHash)
            "pages/design-form"
        }
    }

    @PostMapping("/validate")
    @RequiredScope(Permission.SHAPE_EDIT)
    fun validate(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") body: String,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val payload = PagesUiDesignController.parseAndMergeDesignForm(body, "", DesignKind.SHAPE)
            val result =
                authoring.validateDesign(workspaceId, DesignKind.SHAPE, payload) {
                    sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_EDIT)
                }
            populateForm(model, workspaceId, null, body, null)
            model.addAttribute("validation", result)
            "pages/design-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateForm(model, workspaceId, null, body, null)
            "pages/design-form"
        }
    }

    @GetMapping("/{id}/release")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun releaseForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.RELEASE, version, response, model)

    @PostMapping("/{id}/release")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun releaseSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any = lifecycleSubmit(workspaceId, id, DesignTransition.RELEASE, version, expectedHash, expectedRevision, response, model)

    @GetMapping("/{id}/switch")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun switchForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.SWITCH, version, response, model)

    @PostMapping("/{id}/switch")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun switchSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any = lifecycleSubmit(workspaceId, id, DesignTransition.SWITCH, version, expectedHash, expectedRevision, response, model)

    @GetMapping("/{id}/discard")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun discardForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.DISCARD, version, response, model)

    @PostMapping("/{id}/discard")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun discardSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any = lifecycleSubmit(workspaceId, id, DesignTransition.DISCARD, version, expectedHash, expectedRevision, response, model)

    @GetMapping("/{id}/restore")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun restoreForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.RESTORE, version, response, model)

    @PostMapping("/{id}/restore")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun restoreSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any = lifecycleSubmit(workspaceId, id, DesignTransition.RESTORE, version, expectedHash, expectedRevision, response, model)

    @GetMapping("/{id}/purge")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun purgeForm(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = lifecycleForm(workspaceId, id, DesignTransition.PURGE, version, response, model)

    @PostMapping("/{id}/purge")
    @RequiredScope(Permission.SHAPE_RELEASE)
    fun purgeSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_hash") expectedHash: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any = lifecycleSubmit(workspaceId, id, DesignTransition.PURGE, version, expectedHash, expectedRevision, response, model)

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
                PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.SHAPE_RELEASE)
            }
            if (verb == DesignTransition.RESTORE) {
                val targetVersion =
                    version ?: throw DatapipelinesException(PagesErrorCodes.SHAPE_NOT_FOUND, "Discarded version required")
                val target = authoring.getRestoreTarget(workspaceId, DesignKind.SHAPE, id, targetVersion, authorize = authRelease)
                populateLifecycleModel(model, workspaceId, id, verb, target.version, target.hash, target.revision)
            } else {
                val detail =
                    authoring.getDesign(workspaceId, DesignKind.SHAPE, id, version, {
                        authRelease()
                        ReadLens.Everything
                    })
                populateLifecycleModel(model, workspaceId, id, verb, detail.version, detail.hash, detail.revision)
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
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val authWrite = {
                PagesSystemJsonSupport.verifyHumanPermission(sessionAuthority, principal, workspaceId, Permission.SHAPE_RELEASE)
            }
            authWrite()
            val receipt =
                authoring.lifecycleTransition(
                    workspaceId = workspaceId,
                    kind = DesignKind.SHAPE,
                    id = id,
                    verb = verb,
                    version = version,
                    expectedHash = expectedHash,
                    expectedRevision = expectedRevision,
                    expectedSiteRevision = null,
                    exposeFirst = false,
                    probeInputs = null,
                    actorId = principal.userId,
                    authorizeWrite = authWrite,
                )
            val target =
                if (verb == DesignTransition.PURGE && receipt.currentVersion == null) {
                    "/pages-admin/$workspaceId/shapes"
                } else {
                    val v = receipt.currentVersion ?: version
                    "/pages-admin/$workspaceId/shapes/$id?version=$v"
                }
            PagesUiSupport.seeOther(target)
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateLifecycleModel(model, workspaceId, id, verb, version, expectedHash, expectedRevision)
            "pages/lifecycle-confirm"
        }
    }

    private fun populateForm(
        model: Model,
        workspaceId: UUID,
        id: UUID?,
        body: String,
        expectedHash: String?,
    ) {
        model.addAttribute("family", "shapes")
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("objectId", id)
        model.addAttribute("actionUrl", if (id == null) "/pages-admin/$workspaceId/shapes" else "/pages-admin/$workspaceId/shapes/$id/save")
        model.addAttribute("validateUrl", "/pages-admin/$workspaceId/shapes/validate")
        model.addAttribute("cancelUrl", if (id == null) "/pages-admin/$workspaceId/shapes" else "/pages-admin/$workspaceId/shapes/$id")
        model.addAttribute("bodyValue", body)
        model.addAttribute("demoValue", "")
        model.addAttribute("expectedHash", expectedHash.orEmpty())
        model.addAttribute("showDemo", false)
    }

    @Suppress("LongParameterList")
    private fun populateLifecycleModel(
        model: Model,
        workspaceId: UUID,
        id: UUID,
        verb: DesignTransition,
        version: Int,
        hash: String,
        revision: Long,
    ) {
        val verbSlug = verb.name.lowercase()
        model.addAttribute("family", "shapes")
        model.addAttribute("verb", verbSlug)
        model.addAttribute(
            "heading",
            text.text(PagesTextKey.CONFIRM_LIFECYCLE_HEADING, mapOf("action" to verbSlug, "version" to version.toString())),
        )
        model.addAttribute("actionUrl", "/pages-admin/$workspaceId/shapes/$id/$verbSlug")
        model.addAttribute("cancelUrl", "/pages-admin/$workspaceId/shapes/$id?version=$version")
        model.addAttribute("version", version)
        model.addAttribute("expectedHash", hash)
        model.addAttribute("expectedRevision", revision)
        model.addAttribute("expectedSiteRevision", null)
        model.addAttribute("allowExposeFirst", false)
        model.addAttribute("allowInputs", false)
    }

    private fun resolveShapeLens(
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): ReadLens {
        sessionAuthority.authorizeWorkspacePermission(principal, workspaceId, Permission.SHAPE_READ)
        val view =
            access.view(workspaceId, Permission.SHAPE_READ) ?: throw DatapipelinesException("workspace.not_found", "Workspace not found")
        return if (view.shapesAvailable) view.shapes else ReadLens.Only(emptySet())
    }
}
