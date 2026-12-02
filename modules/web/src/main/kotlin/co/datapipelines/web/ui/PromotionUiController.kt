package co.datapipelines.web.ui

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.auth.RequiredScope
import co.datapipelines.auth.WorkspaceSessionRequiredException
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.pipelines.PromotionService
import co.datapipelines.web.pipelines.PromotionTargetClient
import co.datapipelines.web.pipelines.PromotionWire
import jakarta.servlet.http.HttpServletRequest
import org.slf4j.LoggerFactory
import org.springframework.security.core.context.SecurityContextHolder
import org.springframework.stereotype.Controller
import org.springframework.ui.Model
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestParam
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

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
    ): String {
        val principal = requirePrincipal()
        model.addAttribute("activeTheme", themeResolver.resolve(request))
        RoleModel.stamp(model, principal)
        model.addAttribute("hasTarget", client.hasTarget)
        model.addAttribute("targetBaseUrl", client.targetBaseUrl)
        if (!client.hasTarget) return VIEW

        val workspace = principal.requireWorkspace()
        try {
            val plan = promotionService.plan(workspace.id, workspace.name)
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
     * The Promote action. [names] is the pipeline selection, [parameterSetNames] the parameter-set
     * selection and [visualizationNames]/[dashboardNames] the two transfer families' selections the
     * human ticked (#313, #10 L1c — D61's order: templates → sets → pipelines → visualizations →
     * dashboards; a dashboard brings its pinned visualizations with it). Every one of them is
     * re-guarded server-side (§10.3, the sender's six-argument `promote`) and the dependency closure
     * is recomputed from scratch.
     *
     * Outcomes bounce back to the screen as `?ok=` / `?error=` flashes — the layout's toast
     * contract (ui-screens §5.1) — so a refusal lands on the listing the operator can act on
     * rather than on a generic error page.
     */
    @PostMapping("/promotion/promote")
    @RequiredScope(Permission.PROMOTION_PROMOTE)
    fun promote(
        @RequestParam(name = "name", required = false) names: List<String>?,
        @RequestParam(name = "parameter_set", required = false) parameterSetNames: List<String>?,
        @RequestParam(name = "visualization", required = false) visualizationNames: List<String>?,
        @RequestParam(name = "dashboard", required = false) dashboardNames: List<String>?,
    ): String {
        val selected = names.selection()
        val selectedSets = parameterSetNames.selection()
        val selectedVisualizations = visualizationNames.selection()
        val selectedDashboards = dashboardNames.selection()
        if (listOf(selected, selectedSets, selectedVisualizations, selectedDashboards).all { it.isEmpty() }) {
            return "redirect:/promotion?error=nothing_selected"
        }
        return try {
            val principal = requireSessionPrincipal()
            val workspace = principal.requireWorkspace()
            val applied =
                promotionService.promote(workspace.id, workspace.name, selected, selectedSets, selectedVisualizations, selectedDashboards)
            "redirect:/promotion?ok=promoted&pipelines=${applied.pipelines}&templates=${applied.templates}" +
                "&parameter_sets=${applied.parameterSets}&visualizations=${applied.visualizations}&dashboards=${applied.dashboards}" +
                lakeWarningsQuery(applied.lakeWarnings)
        } catch (e: DatapipelinesException) {
            // The code's LAST segment is the flash key the template renders — the same idiom
            // the workspaces screen uses. The full code and message are already logged and,
            // for a target refusal, were logged by the client with the target named.
            log.info("event=ui.promotion.refused code={}", e.code)
            "redirect:/promotion?error=${e.code.substringAfterLast('.')}"
        }
    }

    /**
     * #791 §C — the lake warnings' part of the success redirect: nothing when the target did not compare or found no
     * difference (today's string, byte for byte); otherwise the EXACT total, the number of rows the reply listed, and
     * the first [MAX_SAMPLES] rows as samples. The page renders them as text only.
     */
    private fun lakeWarningsQuery(warnings: PromotionWire.LakeWarnings?): String {
        if (warnings == null || warnings.total <= 0) return ""
        return "&lake_warnings=${warnings.total}&lake_warnings_listed=${warnings.rows.size}" +
            warnings.rows.take(MAX_SAMPLES).joinToString("") { "&lake_warning=" + encode(sample(it)) }
    }

    /**
     * `<written> in <name> v<version>: <sender> here, <target> on the target` — the written name's non-null parts and
     * each identity's segments and table joined by a dot; every ISO control character a space; cut to
     * [MAX_SAMPLE_LENGTH] characters (never inside a surrogate pair).
     */
    private fun sample(warning: PromotionWire.LakeWarning): String {
        val written = listOfNotNull(warning.written.catalog, warning.written.schema, warning.written.table).joinToString(".")
        val text =
            "$written in ${warning.name} v${warning.version}: ${dotted(warning.sender)} here, ${dotted(warning.target)} on the target"
                .map { if (it.isISOControl()) ' ' else it }
                .joinToString("")
        if (text.length <= MAX_SAMPLE_LENGTH) return text
        val cut = if (text[MAX_SAMPLE_LENGTH - 1].isHighSurrogate()) MAX_SAMPLE_LENGTH - 1 else MAX_SAMPLE_LENGTH
        return text.take(cut)
    }

    private fun dotted(identity: PromotionWire.LakeIdentity): String = (identity.namespace + identity.table).joinToString(".")

    /** A query VALUE, percent-encoded as UTF-8: `&`, `#`, `%`, `+` and a space inside a name cannot change the query. */
    private fun encode(value: String): String = URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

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

        /** #791 — the redirect carries at most this many warning samples, each at most [MAX_SAMPLE_LENGTH] characters. */
        const val MAX_SAMPLES = 3
        const val MAX_SAMPLE_LENGTH = 200
    }
}
