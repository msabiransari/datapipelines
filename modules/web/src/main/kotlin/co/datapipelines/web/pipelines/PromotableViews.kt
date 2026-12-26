package co.datapipelines.web.pipelines

import co.datapipelines.application.dashboards.DashboardKeyAuthorizer
import co.datapipelines.application.dashboards.DashboardKeyBindingRepository
import co.datapipelines.application.lens.LensedView
import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.pages.DesignBrowser
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pages.DesignFormat
import co.datapipelines.pages.DesignKind
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.visualization.DashboardService
import java.util.UUID

/**
 * The [PromoterLens] port's implementation — [PromotableView] built per request for a lensed principal,
 * fail-closed when the target is unavailable or unsupported, with lazy dashboard/visualization reads.
 */
class PromotableViews(
    private val storedReleases: PromotionStoredReleases,
    private val client: PromotionTargetClient,
    private val dashboards: DashboardService,
    private val dashboardKeyBindings: DashboardKeyBindingRepository,
    private val registry: PromotableFamilyRegistry? = null,
    private val privateDesigns: DesignBrowser? = null,
) : PromoterLens {
    override fun viewFor(principal: AuthenticatedPrincipal): LensedView {
        if (principal.keyKind == ApiKeyKind.DASHBOARD && principal.keyRole == KeyRole.DASHBOARD_VIEWER) {
            return dashboardKeyView(principal)
        }
        if (!principal.isLensed) return LensedView.EVERYTHING
        val workspace = principal.workspace ?: return unavailable("no_workspace")
        return when (val cached = client.cachedInventory(workspace.name)) {
            is PromotionTargetClient.CachedInventory.Present -> presentView(workspace.id, cached.inventory)
            is PromotionTargetClient.CachedInventory.Unreachable -> unavailable(cached.reason)
        }
    }

    private fun presentView(
        workspaceId: UUID,
        inventory: PromotionWire.Inventory,
    ): LensedView {
        if (!PromotionStoredReleases.readable(inventory)) return unavailable(STEPS_UNSUPPORTED)
        val families =
            PromotableView.ofLazyArms(
                templates = storedReleases.rowsOf(workspaceId, FamilyKey.TEMPLATE),
                parameterSets = storedReleases.rowsOf(workspaceId, FamilyKey.PARAMETER_SET),
                pipelines = storedReleases.rowsOf(workspaceId, FamilyKey.PIPELINE),
                endpoints = storedReleases.rowsOf(workspaceId, FamilyKey.API_ENDPOINT),
                inventory = inventory,
            ) { PromotableView.DashboardArms(emptyList(), emptyList()) }
        return LensedView.withLazyDashboardArms(
            pipelines = families.pipelineLens,
            templates = families.templateLens,
            parameterSets = families.parameterSetLens,
            endpoints = families.endpointLens,
            pages = { admittedDesigns(workspaceId, inventory, DesignKind.PAGE) },
            shapes = { admittedDesigns(workspaceId, inventory, DesignKind.SHAPE) },
            arms = {
                PromotableView
                    .dashboardArms(
                        inventory,
                        storedReleases.rowsOf(workspaceId, FamilyKey.VISUALIZATION),
                        storedReleases.rowsOf(workspaceId, FamilyKey.DASHBOARD),
                    ).let { it.visualizationsLens to it.dashboardsLens }
            },
        )
    }

    private fun admittedDesigns(
        workspaceId: UUID,
        inventory: PromotionWire.Inventory,
        kind: DesignKind,
    ): ReadLens? {
        val family = kind.name.lowercase(java.util.Locale.ROOT)
        val target = inventory.families[family] ?: return null
        if (target.formatVersions.none { it in DesignFormat.formats.getValue(family) }) return null
        val latest = target.storedReleases.groupingBy { it.name }.fold(0) { version, row -> maxOf(version, row.version) }
        return privateDesigns?.admitted(workspaceId, kind, latest)
    }

    private fun dashboardKeyView(principal: AuthenticatedPrincipal): LensedView {
        val workspace = principal.workspace
        val keyId = principal.keyId
        val admitted =
            if (workspace == null || keyId == null) {
                emptySet()
            } else {
                val bindings = dashboardKeyBindings.findByWorkspace(workspace.id)
                val authorizer = DashboardKeyAuthorizer()
                val names = dashboards.currentVersions(workspace.id).map { it.name }
                names
                    .filter { name ->
                        authorizer.authorize(name, workspace.id, keyId, bindings) == DashboardKeyAuthorizer.Decision.Allowed
                    }.toSet()
            }
        return LensedView(
            ReadLens.Everything,
            ReadLens.Everything,
            dashboards = ReadLens.Only(admitted),
            endpoints = ReadLens.NOTHING,
            pages = null,
            shapes = null,
        )
    }

    fun compute(
        workspaceId: UUID,
        workspaceName: String,
    ): Computed =
        when (val cached = client.cachedInventory(workspaceName)) {
            is PromotionTargetClient.CachedInventory.Present -> {
                if (PromotionStoredReleases.readable(cached.inventory)) {
                    Computed.Ready(compute(workspaceId, cached.inventory), cached.inventory)
                } else {
                    Computed.Unavailable(STEPS_UNSUPPORTED, PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED)
                }
            }

            is PromotionTargetClient.CachedInventory.Unreachable -> {
                Computed.Unavailable(cached.reason, cached.code)
            }
        }

    fun compute(
        workspaceId: UUID,
        inventory: PromotionWire.Inventory,
    ): PromotableView = PromotableView.of(storedReleases.projection(workspaceId), PromotionIdentities.fromWire(inventory), registry)

    private fun unavailable(reason: String): LensedView =
        LensedView(
            ReadLens.NOTHING,
            ReadLens.NOTHING,
            LensedView.Unavailable(client.targetBaseUrl, reason),
            ReadLens.NOTHING,
            visualizations = ReadLens.NOTHING,
            dashboards = ReadLens.NOTHING,
            endpoints = ReadLens.NOTHING,
        )

    private companion object {
        const val STEPS_UNSUPPORTED = "steps_unsupported"
    }

    sealed interface Computed {
        data class Ready(
            val view: PromotableView,
            val inventory: PromotionWire.Inventory,
        ) : Computed

        data class Unavailable(
            val reason: String,
            val code: String,
        ) : Computed
    }
}
