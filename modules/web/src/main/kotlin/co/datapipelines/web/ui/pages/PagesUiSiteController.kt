package co.datapipelines.web.ui.pages

import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.EditorialSessionAuthority
import co.datapipelines.application.pages.SiteManagementService
import co.datapipelines.application.pages.SiteStatusOutcome
import co.datapipelines.application.pages.SiteStatusReader
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesTextKey
import co.datapipelines.pages.PagesTextProvider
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

/**
 * Platform UI views and forms for site management, settings, keyed approvals, exposure confirmations,
 * and held-workspace reconciliation (#1354 A2).
 */
@Controller
@RequestMapping("/pages-admin/{workspaceId}/sites")
@RequiredScope(Permission.SITE_MANAGE)
@Suppress("TooManyFunctions", "LargeClass")
class PagesUiSiteController(
    private val sites: SiteManagementService,
    private val statusReader: SiteStatusReader,
    private val sessionAuthority: EditorialSessionAuthority,
    private val compatibility: DesignCompatibility,
    private val text: PagesTextProvider,
) : ShellPage {
    @GetMapping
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
            val auth = siteAuth(principal, workspaceId)
            val page = statusReader.listSites(workspaceId, principal.userId, limit, cursor, beforeDisclosure = auth)
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("items", page.items)
            model.addAttribute("nextCursor", page.nextCursor)
            "pages/sites-list"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @GetMapping("/new")
    fun newForm(
        @PathVariable workspaceId: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            auth()
            if (pin != null) continuity.revalidate(pin)
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("nameValue", "")
            "pages/site-new"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping
    fun create(
        @PathVariable workspaceId: UUID,
        @RequestParam(defaultValue = "") name: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val created = sites.createSite(workspaceId, name, auth)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/${created.id}")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("nameValue", name)
            "pages/site-new"
        }
    }

    @GetMapping("/{site}")
    @Suppress("ReturnCount")
    fun detail(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
        @RequestParam(name = "open_kind", required = false) openKind: String? = null,
        @RequestParam(name = "open_key", required = false) openKey: String? = null,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            if (openKind != null) {
                auth()
                return PagesUiSupport.seeOther(resolveKeyedLauncherTarget(workspaceId, site, openKind, openKey))
            }
            model.addAttribute("workspaceId", workspaceId)
            when (val status = statusReader.readSiteStatus(workspaceId, site, beforeDisclosure = auth)) {
                is SiteStatusOutcome.Ready -> {
                    val exposedIds =
                        status.pages.mapNotNull { runCatching { UUID.fromString(it["page_id"]?.toString()) }.getOrNull() }.toSet()
                    model.addAttribute("site", status)
                    model.addAttribute("newGrantId", UUID.randomUUID().toString())
                    model.addAttribute(
                        "unexposedPages",
                        statusReader.listUnexposedReleasedPages(workspaceId, status.name, exposedIds),
                    )
                    "pages/site-detail"
                }

                is SiteStatusOutcome.HeldRecovery -> {
                    model.addAttribute("held", status)
                    "pages/site-held"
                }

                is SiteStatusOutcome.CompactPending -> {
                    model.addAttribute("pending", status)
                    "pages/site-detail"
                }
            }
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    private fun resolveKeyedLauncherTarget(
        workspaceId: UUID,
        site: UUID,
        openKind: String,
        openKey: String?,
    ): String {
        val raw = openKey?.trim().orEmpty()
        if (raw.isEmpty() || raw.contains('/') || raw.contains("..")) {
            throw DatapipelinesException(
                PagesErrorCodes.PAGE_INVALID_REQUEST,
                "Field 'open_key' is required",
                mapOf("field" to "open_key"),
            )
        }
        return when (openKind) {
            "policy" -> {
                "/pages-admin/$workspaceId/sites/$site/policies/$raw/edit"
            }

            "editor-shape" -> {
                "/pages-admin/$workspaceId/sites/$site/editor-shapes/$raw/edit"
            }

            "grant" -> {
                val id = PagesSystemJsonSupport.parseCanonicalUuid(raw, "open_key")
                "/pages-admin/$workspaceId/sites/$site/grants/$id/edit"
            }

            else -> {
                throw DatapipelinesException(PagesErrorCodes.PAGE_INVALID_REQUEST, "Unknown setting kind '$openKind'")
            }
        }
    }

    @GetMapping("/{site}/origin/edit")
    fun originEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "origin", "/origin/save", response, model)

    @PostMapping("/{site}/origin/save")
    fun originSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "value", required = false) value: String?,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "origin", "/origin/save", expectedRevision, value.orEmpty(), response, model) { auth ->
            sites.setOrigin(workspaceId, site, expectedRevision, if (remove) null else value, auth)
        }

    @GetMapping("/{site}/enabled/edit")
    fun enabledEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "enabled", "/enabled/save", response, model)

    @PostMapping("/{site}/enabled/save")
    fun enabledSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "value", defaultValue = "false") enabled: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "enabled", "/enabled/save", expectedRevision, enabled.toString(), response, model) { auth ->
            sites.setEnabled(workspaceId, site, expectedRevision, enabled, auth)
        }

    @GetMapping("/{site}/branding/edit")
    fun brandingEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "branding", "/branding/save", response, model)

    @PostMapping("/{site}/branding/save")
    @Suppress("LongParameterList")
    fun brandingSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "alt", required = false) alt: String?,
        @RequestParam(name = "png_base64", required = false) pngBase64: String?,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "branding", "/branding/save", expectedRevision, alt.orEmpty(), response, model) { auth ->
            if (remove) {
                sites.setBranding(workspaceId, site, expectedRevision, null, null, auth)
            } else {
                sites.setBranding(workspaceId, site, expectedRevision, alt, pngBase64, auth)
            }
        }

    @GetMapping("/{site}/store/edit")
    fun storeEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "store", "/store/save", response, model)

    @PostMapping("/{site}/store/save")
    fun storeSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "value", defaultValue = "") valueJson: String,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "store", "/store/save", expectedRevision, valueJson, response, model) { auth ->
            val req =
                if (remove) {
                    null
                } else {
                    val node = PagesSystemJsonSupport.parseObject(valueJson, PagesErrorCodes.PAGE_INVALID_REQUEST)
                    PagesSystemJsonSupport.parseStoreAttachRequest(workspaceId, site, expectedRevision, node)
                }
            sites.setStore(workspaceId, site, expectedRevision, req, auth)
        }

    @GetMapping("/{site}/grants/{grantId}/edit")
    fun grantEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable grantId: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "grant", "/grants/$grantId/save", response, model, settingKey = grantId.toString())

    @PostMapping("/{site}/grants/{grantId}/save")
    @Suppress("LongParameterList")
    fun grantSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable grantId: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "value", defaultValue = "") valueJson: String,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "grant", "/grants/$grantId/save", expectedRevision, valueJson, response, model) { auth ->
            val input =
                if (remove) {
                    null
                } else {
                    val node = PagesSystemJsonSupport.parseObject(valueJson, PagesErrorCodes.PAGE_INVALID_REQUEST)
                    PagesSystemJsonSupport.parseGrantInput(node)
                }
            sites.setGrant(workspaceId, site, grantId, expectedRevision, input, auth)
        }

    @GetMapping("/{site}/policies/{name}/edit")
    fun policyEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable name: String,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "policy", "/policies/$name/save", response, model, settingKey = name)

    @PostMapping("/{site}/policies/{name}/save")
    @Suppress("LongParameterList")
    fun policySave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable name: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "mode", required = false) mode: String?,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(workspaceId, site, "policy", "/policies/$name/save", expectedRevision, mode.orEmpty(), response, model) { auth ->
            sites.setPolicy(workspaceId, site, name, expectedRevision, if (remove) null else mode, auth)
        }

    @GetMapping("/{site}/editor-shapes/{type}/edit")
    fun editorShapeEdit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        response: HttpServletResponse,
        model: Model,
    ): String = ordinarySettingForm(workspaceId, site, "editor-shape", "/editor-shapes/$type/save", response, model, settingKey = type)

    @PostMapping("/{site}/editor-shapes/{type}/save")
    @Suppress("LongParameterList")
    fun editorShapeSave(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable type: String,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "shape", required = false) shape: String?,
        @RequestParam(name = "approved_added_public_fields", required = false) approvedFields: String?,
        @RequestParam(name = "remove", defaultValue = "false") remove: Boolean,
        response: HttpServletResponse,
        model: Model,
    ): Any =
        submitSetting(
            workspaceId,
            site,
            "editor-shape",
            "/editor-shapes/$type/save",
            expectedRevision,
            shape.orEmpty(),
            response,
            model,
        ) { _ ->
            val principal = currentPrincipal()
            val fields =
                approvedFields
                    ?.split(',')
                    ?.map { it.trim() }
                    ?.filter { it.isNotEmpty() }
                    ?.toSet()
                    .orEmpty()
            sites.setEditorShape(principal, workspaceId, site, type, expectedRevision, if (remove) null else shape, fields)
        }

    @GetMapping("/{site}/pages/{id}/activate")
    fun activateForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = sitePageConfirmForm(workspaceId, site, id, "activate", version, response, model)

    @PostMapping("/{site}/pages/{id}/activate")
    @Suppress("LongParameterList")
    fun activateSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "inputs", required = false) inputsJson: String?,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val probeInputs =
                inputsJson?.takeIf { it.isNotBlank() }?.let { raw ->
                    val node = PagesSystemJsonSupport.parseObject(raw, PagesErrorCodes.PAGE_INVALID_REQUEST)
                    buildMap { for ((k, v) in node.properties()) if (!v.isNull) put(k, v.asText()) }
                }
            sites.activatePage(workspaceId, site, id, version, expectedRevision, probeInputs, auth)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$site")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateSitePageConfirm(model, workspaceId, site, id, "activate", version, expectedRevision)
            "pages/site-page-confirm"
        }
    }

    @GetMapping("/{site}/pages/{id}/deactivate")
    fun deactivateForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestParam(required = false) version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String = sitePageConfirmForm(workspaceId, site, id, "deactivate", version, response, model)

    @PostMapping("/{site}/pages/{id}/deactivate")
    fun deactivateSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @PathVariable id: UUID,
        @RequestParam version: Int,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            sites.deactivatePage(workspaceId, site, id, version, expectedRevision, auth)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$site")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateSitePageConfirm(model, workspaceId, site, id, "deactivate", version, expectedRevision)
            "pages/site-page-confirm"
        }
    }

    @GetMapping("/{site}/reconcile")
    fun reconcileForm(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            val held = statusReader.readHeldRecoveryStatus(workspaceId, site, beforeDisclosure = auth)
            model.addAttribute("workspaceId", workspaceId)
            model.addAttribute("held", held)
            model.addAttribute("evidenceIdValue", "")
            "pages/site-reconcile"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @PostMapping("/{site}/reconcile")
    fun reconcileSubmit(
        @PathVariable workspaceId: UUID,
        @PathVariable site: UUID,
        @RequestParam(name = "expected_revision") expectedRevision: Long,
        @RequestParam(name = "evidence_id", defaultValue = "") evidenceIdRaw: String,
        response: HttpServletResponse,
        model: Model,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val evidenceId =
                try {
                    UUID.fromString(evidenceIdRaw.trim())
                } catch (_: IllegalArgumentException) {
                    throw DatapipelinesException(
                        PagesErrorCodes.PAGE_INVALID_REQUEST,
                        "Invalid evidence_id",
                        mapOf("field" to "evidence_id"),
                    )
                }
            sites.reconcile(workspaceId, site, expectedRevision, evidenceId, auth)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$site")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            if (ex.code in RECONCILE_FATAL_ERROR_CODES) {
                "pages/error"
            } else {
                val held =
                    runCatching {
                        statusReader.readHeldRecoveryStatus(
                            workspaceId,
                            site,
                            beforeDisclosure = siteAuth(principal, workspaceId),
                        )
                    }.getOrElse { SiteStatusOutcome.HeldRecovery(site, site.toString(), expectedRevision, null, null) }
                model.addAttribute("workspaceId", workspaceId)
                model.addAttribute("held", held)
                model.addAttribute("expectedRevision", expectedRevision)
                model.addAttribute("evidenceIdValue", evidenceIdRaw)
                "pages/site-reconcile"
            }
        }
    }

    @Suppress("LongParameterList")
    private fun ordinarySettingForm(
        workspaceId: UUID,
        siteId: UUID,
        settingKind: String,
        actionSuffix: String,
        response: HttpServletResponse,
        model: Model,
        settingKey: String? = null,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            val status = statusReader.readSiteStatus(workspaceId, siteId, beforeDisclosure = auth)
            if (status !is SiteStatusOutcome.Ready) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Site setting edits are blocked during recovery hold")
            }
            auth()
            if (pin != null) continuity.revalidate(pin)
            populateSettingModel(
                model,
                workspaceId,
                siteId,
                settingKind,
                actionSuffix,
                status.revision,
                currentSettingValue(status, settingKind, settingKey),
            )
            "pages/site-setting-form"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    @Suppress("LongParameterList")
    private fun submitSetting(
        workspaceId: UUID,
        siteId: UUID,
        settingKind: String,
        actionSuffix: String,
        expectedRevision: Long,
        submittedValue: String,
        response: HttpServletResponse,
        model: Model,
        action: (() -> Unit) -> Long,
    ): Any {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            action(auth)
            PagesUiSupport.seeOther("/pages-admin/$workspaceId/sites/$siteId")
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            populateSettingModel(model, workspaceId, siteId, settingKind, actionSuffix, expectedRevision, submittedValue)
            "pages/site-setting-form"
        }
    }

    @Suppress("LongParameterList")
    private fun sitePageConfirmForm(
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        action: String,
        version: Int?,
        response: HttpServletResponse,
        model: Model,
    ): String {
        PagesUiSupport.noStore(response)
        PagesUiSupport.stampCommon(model, text)
        val principal = currentPrincipal()
        return try {
            val auth = siteAuth(principal, workspaceId)
            auth()
            val continuity = compatibility.continuity
            val pin = continuity?.pin(workspaceId)
            val status = statusReader.readSiteStatus(workspaceId, siteId, beforeDisclosure = auth)
            if (status !is SiteStatusOutcome.Ready) {
                throw DatapipelinesException(PagesErrorCodes.PAGE_RECOVERY_HOLD, "Exposure actions are blocked during recovery hold")
            }
            statusReader.requireWorkspacePage(workspaceId, pageId)
            auth()
            if (pin != null) continuity.revalidate(pin)
            val resolvedVersion =
                version
                    ?: status.pages.firstOrNull { it["page_id"] == pageId.toString() }?.get("exposed_version") as? Int
                    ?: 1
            populateSitePageConfirm(model, workspaceId, siteId, pageId, action, resolvedVersion, status.revision)
            "pages/site-page-confirm"
        } catch (ex: DatapipelinesException) {
            PagesUiSupport.applyError(model, response, ex, text)
            "pages/error"
        }
    }

    private fun siteAuth(
        principal: co.datapipelines.auth.AuthenticatedPrincipal,
        workspaceId: UUID,
    ): () -> Unit =
        {
            sessionAuthority.authorizeSiteManage(principal, workspaceId)
        }

    @Suppress("LongParameterList")
    private fun populateSettingModel(
        model: Model,
        workspaceId: UUID,
        siteId: UUID,
        settingKind: String,
        actionSuffix: String,
        expectedRevision: Long,
        currentValue: String,
    ) {
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("siteId", siteId)
        model.addAttribute("settingKind", settingKind)
        model.addAttribute("actionUrl", "/pages-admin/$workspaceId/sites/$siteId$actionSuffix")
        model.addAttribute("cancelUrl", "/pages-admin/$workspaceId/sites/$siteId")
        model.addAttribute("expectedRevision", expectedRevision)
        model.addAttribute("currentValue", currentValue)
    }

    @Suppress("LongParameterList")
    private fun populateSitePageConfirm(
        model: Model,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        action: String,
        version: Int,
        expectedRevision: Long,
    ) {
        model.addAttribute("workspaceId", workspaceId)
        model.addAttribute("siteId", siteId)
        model.addAttribute("pageId", pageId)
        model.addAttribute("action", action)
        model.addAttribute("heading", text.text(PagesTextKey.CONFIRM_SITE_PAGE_HEADING, mapOf("action" to action)))
        model.addAttribute("actionUrl", "/pages-admin/$workspaceId/sites/$siteId/pages/$pageId/$action")
        model.addAttribute("cancelUrl", "/pages-admin/$workspaceId/sites/$siteId")
        model.addAttribute("version", version)
        model.addAttribute("expectedRevision", expectedRevision)
    }

    private fun currentSettingValue(
        status: SiteStatusOutcome.Ready,
        settingKind: String,
        settingKey: String?,
    ): String =
        when (settingKind) {
            "origin" -> status.origin.orEmpty()
            "enabled" -> status.enabled.toString()
            "branding" -> (status.settings["branding"] as? Map<*, *>)?.get("alt")?.toString().orEmpty()
            "store" -> currentStoreSettingValue(status)
            "policy", "grant", "editor-shape" -> currentKeyedSettingValue(status, settingKind, settingKey)
            else -> ""
        }

    private fun currentStoreSettingValue(status: SiteStatusOutcome.Ready): String =
        status.settings["store_binding_id"]
            ?.toString()
            ?.let { JSON.writeValueAsString(mapOf("binding_id" to it)) }
            .orEmpty()

    private fun currentKeyedSettingValue(
        status: SiteStatusOutcome.Ready,
        settingKind: String,
        settingKey: String?,
    ): String {
        val key = settingKey ?: return ""
        return when (settingKind) {
            "policy" -> {
                val entry = (status.settings["policies"] as? Map<*, *>)?.get(key)
                (entry as? Map<*, *>)?.get("mode")?.toString() ?: entry?.toString().orEmpty()
            }

            "grant" -> {
                val raw = (status.settings["grants"] as? Map<*, *>)?.get(key) as? Map<*, *>
                raw?.filterKeys { it != "source_current" }?.let { JSON.writeValueAsString(it) }.orEmpty()
            }

            "editor-shape" -> {
                (status.settings["editor_shapes"] as? Map<*, *>)?.get(key)?.toString().orEmpty()
            }

            else -> {
                ""
            }
        }
    }

    private companion object {
        val JSON =
            com.fasterxml.jackson.databind
                .ObjectMapper()
        val RECONCILE_FATAL_ERROR_CODES =
            setOf(
                PagesErrorCodes.PAGE_NOT_FOUND,
                EditorialSessionAuthority.AUTH_FORBIDDEN,
                EditorialSessionAuthority.AUTH_SESSION_REQUIRED,
                EditorialSessionAuthority.AUTH_MFA_REQUIRED,
                EditorialSessionAuthority.WORKSPACE_NOT_FOUND,
            )
    }
}
