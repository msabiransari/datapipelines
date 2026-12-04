package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.WorkspaceSessionRequiredException
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PromotionRun
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam

/**
 * The promotion screen (ui-screens.md §4.17, versioning §10.1 D8).
 *
 * Promotion is **triggered by a human, from the UI, and only from there**: §10.1 forbids an
 * MCP tool and forbids a schedule, and this round's fence excludes `modules/mcp-server` so
 * that is mechanical rather than remembered. This controller and the REST pair it calls are
 * the whole surface.
 *
 * The screen renders exactly [PromotionService.plan] — §10.2's set and nothing else, because
 * the listing rule lives in that function rather than in this template. The Promote action
 * re-runs every §10.3 guard against a fresh inventory server-side, so what the screen showed
 * is a convenience, never the authority.
 *
 * Session-only, for the same reason the workspace mutations are: this is a browser form post
 * that acts on a whole environment, and the programmatic surface is the REST pair with its own
 * credential. An API-key principal driving it would be a second, unintended path into a
 * deployment-to-deployment channel.
 */
@Controller
class PromotionUiController(
    private val promotionService: PromotionService,
    private val client: PromotionTargetClient,
    private val themeResolver: ThemeResolver,
    /** #523 (§F) — the held result of a press, read once by the next GET of this session. */
    private val runFlash: PromotionRunFlash,
) : ShellPage {
    private val log = LoggerFactory.getLogger(PromotionUiController::class.java)

    /**
     * §10.2's listing. Three states the screen must tell apart, because they need different
     * actions from the operator:
     *
     * - **no target configured** — this deployment promotes nowhere; a config change, not a
     *   promotion;
     * - **target reachable, nothing to promote** — everything released here is already there;
     * - **target unreachable / refusing** — the error is rendered in place with its code,
     *   rather than a generic error page, because the operator's next step depends on WHICH
     *   refusal it was.
     *
     * #523 (§F): with a [result] this session can take, the result block AND the toast render from the TAKEN entry,
     * never from `ok`/`error`; a result it cannot take, or `ok`/`error` without one, renders no outcome. Only
     * `nothing_selected` and `session_required` render from the query string alone (the template's own branch).
     *
     * `PROMOTION_READ` (owner rule 13, 2026-09-20): author, promoter and admins read the page —
     * the author who released sees what is promotable; the promote verb below stays
     * `PROMOTE_VERSION` and renders by `canPromote`. A viewer has no business here and is
     * refused by role, which is also why the rail draws the item only for those three.
     */
    @GetMapping("/promotion")
    @RequiredScope(Permission.PROMOTION_READ)
    fun screen(
        model: Model,
        request: HttpServletRequest,
        @RequestParam(name = "result", required = false) result: String?,
    ): String {
        val principal = requirePrincipal()
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        RoleModel.stamp(model, principal)
        model.addAttribute("hasTarget", client.hasTarget)
        model.addAttribute("targetBaseUrl", client.targetBaseUrl)
        val workspace = principal.workspace
        val session = request.getSession(false)
        if (result != null && workspace != null && session != null) {
            runFlash.take(session, result, principal.userId, workspace.id)?.let { taken ->
                model.addAttribute("result", PromotionResultView.of(taken.content))
            }
        }
        if (!client.hasTarget) return VIEW

        val active = principal.requireWorkspace()
        try {
            val plan = promotionService.plan(active.id, active.name)
            model.addAttribute("plan", plan)
        } catch (e: DatapipelinesException) {
            // The target's own refusal, or a transport failure. Both are states of the
            // SCREEN — an operator needs to see which, on the page they were on.
            log.info("event=ui.promotion.plan_failed code={} target={}", e.code, client.targetBaseUrl)
            model.addAttribute("planError", e.code)
            model.addAttribute("planErrorMessage", e.message)
        }
        return VIEW
    }

    /**
     * The Promote action (#523 §F, in THIS order): the session principal (an API key gets today's
     * `session_required` answer, holds nothing and never reaches the service); nothing ticked → `nothing_selected`; the
     * service's press with the six selections — [templateNames] the fifth, [endpointKeys] (route keys, level 2) the
     * sixth — and the caller's authority from the
     * SESSION principal only (`userId`, `isLensed`; no request member feeds either).
     *
     * The outcome is HELD ([PromotionRunFlash]) and the redirect carries its token: a refusal before the first push →
     * `?error=<last segment>&result=`, a run → `?ok=promoted`, `?ok=paused` or `?error=stopped` with `&result=`. Today's
     * count and #791's warning parameters left the URL: their values are in the held tree.
     */
    @PostMapping("/promotion/promote")
    @RequiredScope(Permission.PROMOTION_PROMOTE)
    @Suppress("LongParameterList") // the form's six selections and the session
    fun promote(
        request: HttpServletRequest,
        @RequestParam(name = "name", required = false) names: List<String>?,
        @RequestParam(name = "parameter_set", required = false) parameterSetNames: List<String>?,
        @RequestParam(name = "visualization", required = false) visualizationNames: List<String>?,
        @RequestParam(name = "dashboard", required = false) dashboardNames: List<String>?,
        @RequestParam(name = "template", required = false) templateNames: List<String>?,
        @RequestParam(name = "endpoint", required = false) endpointKeys: List<String>?,
    ): String {
        val principal =
            try {
                requireSessionPrincipal()
            } catch (e: DatapipelinesException) {
                log.info("event=ui.promotion.refused code={}", e.code)
                return "redirect:/promotion?error=${PromotionResultView.keyOf(e.code)}"
            }
        val templates = templateNames.selection()
        val sets = parameterSetNames.selection()
        val pipelines = names.selection()
        val visualizations = visualizationNames.selection()
        val dashboards = dashboardNames.selection()
        val endpoints = endpointKeys.selection()
        if (listOf(templates, sets, pipelines, visualizations, dashboards, endpoints).all { it.isEmpty() }) {
            return "redirect:/promotion?error=nothing_selected"
        }
        val workspace = principal.requireWorkspace()
        val content =
            try {
                val run =
                    promotionService.promote(
                        workspaceId = workspace.id,
                        workspaceName = workspace.name,
                        actor = principal.userId,
                        lensed = principal.isLensed,
                        templates = templates,
                        parameterSets = sets,
                        pipelines = pipelines,
                        visualizations = visualizations,
                        dashboards = dashboards,
                        endpoints = endpoints,
                    )
                PromotionRunFlash.Content.Run(run.asTree())
            } catch (e: DatapipelinesException) {
                // A refusal before the first push. The full code and message are already logged where they were
                // raised; a target refusal was logged by the client with the target named.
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

    private fun outcomeQuery(state: String): String =
        when (state) {
            PromotionRun.STATE_COMPLETED -> "ok=promoted"
            PromotionRun.STATE_PAUSED -> "ok=paused"
            else -> "error=stopped"
        }

    /** The form's selection: trimmed, empty entries dropped, null-safe to an empty list (the 313 mould). */
    private fun List<String>?.selection(): List<String> = orEmpty().map { it.trim() }.filter { it.isNotEmpty() }

    private fun requirePrincipal(): AuthenticatedPrincipal =
        SecurityContextHolder.getContext().authentication?.principal as? AuthenticatedPrincipal
            ?: error("No authenticated principal")

    /**
     * Session-only (see the class KDoc). An API-key principal gets the catalogued
     * `workspace.session_required` refusal, which the action's own catch turns into the
     * screen's `session_required` flash.
     */
    private fun requireSessionPrincipal(): AuthenticatedPrincipal =
        requirePrincipal().also {
            if (it.authMethod != AuthMethod.OIDC) throw WorkspaceSessionRequiredException()
        }

    private companion object {
        const val VIEW = "promotion/index"
    }
}
