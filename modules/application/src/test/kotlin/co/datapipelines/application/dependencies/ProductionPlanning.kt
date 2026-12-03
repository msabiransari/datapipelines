package co.datapipelines.application.dependencies

import co.datapipelines.application.dependencies.dashboard.DashboardReleaseProvider
import co.datapipelines.application.dependencies.datasource.DatasourceDependencyFamily
import co.datapipelines.application.dependencies.parameterset.ParameterSetReleaseProvider
import co.datapipelines.application.dependencies.template.TemplateReleaseProvider
import co.datapipelines.application.dependencies.visualization.VisualizationReleaseProvider
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.dependencies.Authority
import co.datapipelines.dependencies.CycleHandling
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.DependencyWalker
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.GraphSnapshot
import co.datapipelines.dependencies.MetadataSnapshot
import co.datapipelines.dependencies.Purpose
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import io.kotest.matchers.shouldBe
import org.springframework.transaction.PlatformTransactionManager
import java.time.Clock
import java.time.Duration
import java.util.UUID

/**
 * #523 r13 §D — the release planner's snapshot walk exactly as production wires it, for the controls that execute the
 * real providers over PostgreSQL: every family the walk can reach (`PlanningReachabilityTest`) served by its production
 * provider over one [PostgresStatementCeiling], as `ReleaseConfiguration` and the graph configuration build them.
 */
internal object ProductionPlanning {
    /** The six reachable families' production descriptors; [dashboards] lets a control spy the real dashboard reader. */
    fun registry(
        ceiling: PostgresStatementCeiling,
        dashboards: DashboardRepository = DashboardRepository(ceiling.jdbc),
    ): FamilyRegistry =
        FamilyRegistry.production(
            listOf(
                PipelineReleaseFamily.descriptor(PipelineRepository(ceiling.jdbc), ceiling),
                TemplateReleaseProvider(TemplateRepository(ceiling.jdbc), ceiling).descriptor(),
                ParameterSetReleaseProvider(ParameterSetRepository(ceiling.jdbc), TemplateRepository(ceiling.jdbc), ceiling).descriptor(),
                VisualizationReleaseProvider(VisualizationRepository(ceiling.jdbc), ceiling).descriptor(),
                DashboardReleaseProvider(dashboards, ceiling).descriptor(),
                DatasourceDependencyFamily.descriptor(DatasourceRepository(ceiling.jdbc), ceiling),
            ),
        )

    /** The production planner's snapshot walk, its own deadline [own] after [clock]'s now. */
    fun walk(
        registry: FamilyRegistry,
        manager: PlatformTransactionManager,
        clock: Clock,
        own: Duration,
    ): ReleasePlanningWalk =
        ReleasePlanningWalk(
            registry,
            ReleaseBounds(),
            ReleasePlanningWalk.planningTransaction(manager),
            ReleasePlanningWalk.speculativeReads(manager),
            ReleasePlanningDeadline.after(own, clock),
            clock,
        )

    /** The same walk with no meter and no deadline, in the same kind of transaction: what a metered snapshot must equal. */
    fun unmetered(
        registry: FamilyRegistry,
        manager: PlatformTransactionManager,
        clock: Clock,
        root: ReleaseNodeIdentity,
        actor: UUID,
    ): GraphSnapshot =
        checkNotNull(
            ReleasePlanningWalk.planningTransaction(manager).execute {
                DependencyWalker(
                    registry,
                    ReleaseGraphLimits.of(ReleaseBounds(), ReleasePlanningLimits.DEFAULT),
                    clock,
                    CycleHandling.STOP,
                ).walk(
                    listOf(ReleaseDependencyFamilies.request(root)),
                    ResolveContext(
                        root.workspaceId,
                        MetadataSnapshot.SINGLE_REPEATABLE_READ,
                        Purpose.RELEASE_PLANNING,
                        Authority.Member(actor),
                        Deadline.none(),
                        ReleasePlanningWalk.speculativeReads(manager),
                    ),
                )
            },
        )

    /** Roots, nodes, edges, diagnostics, the three flags and the fingerprint: [metered] is [unmetered], exactly. */
    fun requireSame(
        metered: GraphSnapshot,
        unmetered: GraphSnapshot,
    ) {
        metered.roots shouldBe unmetered.roots
        metered.nodes shouldBe unmetered.nodes
        metered.edges shouldBe unmetered.edges
        metered.diagnostics shouldBe unmetered.diagnostics
        listOf(metered.complete, metered.acyclic, metered.dependencyFirst) shouldBe
            listOf(unmetered.complete, unmetered.acyclic, unmetered.dependencyFirst)
        metered.internalFingerprint shouldBe unmetered.internalFingerprint
    }
}
