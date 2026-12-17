package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.WorkspaceSessionRequiredException
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.PromotionRun
import co.datapipelines.web.pipelines.PromotionSendState
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionStepShape
import co.datapipelines.web.pipelines.PromotionTargetClient
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import java.util.UUID

/**
 * The promotion screen (ui-screens.md §4.17, versioning §10.1 D8, #1291 A1/A3).
 *
 * Descriptor-driven rendering over all registered portable families, single-use `submission_id` tokens,
 * durable incomplete-operation visibility and human resume via `operation_id`, guarded by existing
 * `PROMOTION_READ` / `PROMOTION_PROMOTE` permissions, OIDC session checks, and CSRF.
 */
@Controller
class PromotionUiController(
    private val promotionService: PromotionService,
    private val client: PromotionTargetClient,
    private val themeResolver: ThemeResolver,
    private val runFlash: PromotionRunFlash,
) : ShellPage {
    private val log = LoggerFactory.getLogger(PromotionUiController::class.java)

    @GetMapping("/promotion")
    @RequiredScope(Permission.PROMOTION_READ)
    fun screen(
        model: Model,
        request: HttpServletRequest,
        @RequestParam(name = "result", required = false) result: String?,
    ): String {
        val principal = requirePrincipal()
        model.addAttribute("pageOwnsFlash", true)
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        RoleModel.stamp(model, principal)
        model.addAttribute("hasTarget", client.hasTarget)
        model.addAttribute("targetBaseUrl", client.targetBaseUrl)
        model.addAttribute("submissionId", UUID.randomUUID().toString())
        val workspace = principal.workspace
        val session = request.getSession(false)
        if (result != null && workspace != null && session != null) {
            runFlash.take(session, result, principal.userId, workspace.id)?.let { taken ->
                model.addAttribute("result", PromotionResultView.of(taken.content))
            }
        }
        if (!client.hasTarget) return VIEW

        val active = principal.requireWorkspace()
        model.addAttribute("incompleteOperations", promotionService.incompleteOperations(active.id, principal.userId))
        try {
            val plan = promotionService.plan(active.id, active.name)
            model.addAttribute("plan", plan)
        } catch (e: DatapipelinesException) {
            log.info("event=ui.promotion.plan_failed code={} target={}", e.code, client.targetBaseUrl)
            model.addAttribute("planError", e.code)
            model.addAttribute("planErrorMessage", e.message)
        }
        return VIEW
    }

    /**
     * Starts a new durable promotion operation from uniform `selection` (`family|encodedIdentity`) tokens
     * with a single-use `submission_id`, or resumes an incomplete operation identified by `operation_id`.
     */
    @PostMapping("/promotion/promote")
    @RequiredScope(Permission.PROMOTION_PROMOTE)
    fun promote(
        request: HttpServletRequest,
        @RequestParam(name = "selection", required = false) selections: List<String>?,
        @RequestParam(name = "submission_id", required = false) submissionId: String? = null,
        @RequestParam(name = "operation_id", required = false) operationId: String? = null,
    ): String {
        val principal =
            try {
                requireSessionPrincipal()
            } catch (e: DatapipelinesException) {
                log.info("event=ui.promotion.refused code={}", e.code)
                return "redirect:/promotion?error=${PromotionResultView.keyOf(e.code)}"
            }
        val workspace = principal.requireWorkspace()
        val trimmedOp = operationId?.trim()?.takeIf { it.isNotEmpty() }
        val decodedSelection = PromotionSendState.decodeUiSelections(selections.orEmpty())
        if (trimmedOp == null && decodedSelection.isEmpty()) {
            return "redirect:/promotion?error=nothing_selected"
        }
        val content =
            try {
                val run =
                    if (trimmedOp != null) {
                        val opUuid = parseUuidOrRefuse("operation_id", trimmedOp)
                        promotionService.resumeOperation(workspace.id, workspace.name, principal.userId, opUuid)
                    } else {
                        val subUuid = submissionId?.trim()?.takeIf { it.isNotEmpty() }?.let { parseUuidOrRefuse("submission_id", it) }
                        promotionService.promoteSelection(
                            workspaceId = workspace.id,
                            workspaceName = workspace.name,
                            actor = principal.userId,
                            lensed = principal.isLensed,
                            selection = decodedSelection,
                            submissionId = subUuid,
                        )
                    }
                PromotionRunFlash.Content.Run(run.asTree())
            } catch (e: DatapipelinesException) {
                log.info("event=ui.promotion.refused code={}", e.code)
                PromotionRunFlash.Content.Refusal(e.code, e.message ?: e.code, e.details)
            }
        val token = runFlash.hold(request.getSession(true), principal.userId, workspace.id, content)
        return "redirect:/promotion?" +
            when (content) {
                is PromotionRunFlash.Content.Refusal -> "error=${PromotionResultView.keyOf(content.code)}"
                is PromotionRunFlash.Content.Run -> outcomeQuery(content.state)
            } + "&result=" + token
    }

    private fun parseUuidOrRefuse(
        field: String,
        value: String,
    ): UUID {
        if (!PromotionStepShape.canonicalUuid(value)) {
            throw ApiException(
                PipelineErrorCodes.Execution.INVALID_PARAMETER_TYPE,
                "'$field' must be a canonical UUID.",
                mapOf("path" to field),
            )
        }
        return UUID.fromString(value)
    }

    private fun outcomeQuery(state: String): String =
        when (state) {
            PromotionRun.STATE_COMPLETED -> "ok=promoted"
            PromotionRun.STATE_PAUSED -> "ok=paused"
            PromotionRun.STATE_UNKNOWN -> "error=unknown"
            else -> "error=stopped"
        }

    private fun requirePrincipal(): AuthenticatedPrincipal =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
            ?: error("No authenticated principal")

    private fun requireSessionPrincipal(): AuthenticatedPrincipal =
        requirePrincipal().also {
            if (it.authMethod != AuthMethod.OIDC) throw WorkspaceSessionRequiredException()
        }

    private companion object {
        const val VIEW = "promotion/index"
    }
}
