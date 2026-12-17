package co.datapipelines.integration

import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningLimits
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.lake.LakePromotionCheck
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.auth.AuditLogger
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseMutationGuard
import co.datapipelines.web.pipelines.GenericPromotionStep
import co.datapipelines.web.pipelines.PromotableView
import co.datapipelines.web.pipelines.PromotionExposureClassifier
import co.datapipelines.web.pipelines.PromotionIdentities
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionPlan
import co.datapipelines.web.pipelines.PromotionPlanner
import co.datapipelines.web.pipelines.PromotionReceiveService
import co.datapipelines.web.pipelines.PromotionSourceReads
import co.datapipelines.web.pipelines.PromotionStepFamilies
import co.datapipelines.web.pipelines.PromotionStepPayloads
import co.datapipelines.web.pipelines.PromotionStoredReleases
import co.datapipelines.web.pipelines.PromotionWebFamilyAdapter
import co.datapipelines.web.pipelines.TargetInventoryProjection
import org.springframework.context.ApplicationContext
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID

/**
 * The booted application's promotion engine with one extension family joined to its registry (#1290 P01a A4): the same
 * providers, graph descriptors, web adapters, guard, audit and transactions, every one a bean of [context]. Two workspaces of
 * the one server stand for the two servers of a promotion.
 */
internal class ExtensionPromotionEngine(
    private val context: ApplicationContext,
    spi: PromotableExtensionTestSpi,
    extension: PromotableFamily<*>,
    bridge: PostgresExtensionStorageBridge,
    private val source: UUID,
    private val target: Pair<UUID, String>,
    private val actor: UUID,
) {
    private val manager = context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java)

    val registry: PromotableFamilyRegistry =
        PromotableFamilyRegistry.assemble(
            BuiltInPromotableFamilies.ALL + spi.declaration(),
            context.getBean(PromotableFamilyRegistry::class.java).all + extension,
            context.getBeansOfType(FamilyDescriptor::class.java).values.toList() + spi.createGraphDescriptor(bridge),
            requireBuiltIns = true,
            requireUsableStorage = true,
        )

    private val adapters = context.getBeansOfType(PromotionWebFamilyAdapter::class.java).values.toList()
    private val storedReleases = PromotionStoredReleases(registry)
    private val inventory = context.getBean(PromotionInventoryService::class.java)

    val receiver =
        PromotionReceiveService(
            inventory,
            PromotionStepFamilies.assemble(adapters, registry),
            context.getBean(AuditLogger::class.java),
            TransactionTemplate(manager),
            authoringEnabled = false,
            guard = context.getBean(ReleaseMutationGuard::class.java),
            lakeCheck = context.getBean(LakePromotionCheck::class.java),
            exposureClassifier = context.getBean(PromotionExposureClassifier::class.java),
        )

    fun view(): PromotableView = PromotableView.of(storedReleases.projection(source), stored(), registry)

    fun plan(selection: Map<FamilyKey, List<String>>): PromotionPlan {
        val limits = ReleasePlanningLimits()
        val walk =
            ReleasePlanningWalk(
                registry.toGraphRegistry(),
                context.getBean(ReleaseBounds::class.java),
                ReleasePlanningWalk.planningTransaction(manager),
                ReleasePlanningWalk.speculativeReads(manager),
                context.getBean(ReleasePlanningDeadline::class.java),
                planning = limits,
            )
        val reads =
            PromotionSourceReads(
                storedReleases,
                walk,
                context.getBean(StatementCeiling::class.java),
                ReleasePlanningWalk.planningTransaction(manager),
                limits.statementTimeout,
            )
        val deadline = Deadline.after(Duration.ofSeconds(PLAN_SECONDS.toLong()))
        val projection = reads.projection(source, deadline)
        val stored = stored()
        val view = PromotableView.of(projection, stored, registry)
        return PromotionPlanner(MAX_VERSIONS, PLAN_SECONDS, registry = registry).plan(
            PromotionPlanner.Input(
                workspaceId = source,
                lensed = false,
                selection = selection,
                rows = registry.portableKeys.associateWith { view.rows(it) },
                projection = projection.byFamily,
                target = stored,
                source = reads.forPress(source, actor),
                deadline = deadline,
            ),
        )
    }

    /** The generic steps of [plan], as the sender builds them for one run. */
    fun stepsOf(plan: PromotionPlan): List<GenericPromotionStep> {
        val runId = UUID.randomUUID().toString()
        val payloads = PromotionStepPayloads(registry)
        return plan.steps.map { payloads.stepOf(source, target.second, "dev", runId, it) }
    }

    private fun stored(): TargetInventoryProjection =
        PromotionIdentities.fromProjection(
            deployment = "uat",
            authoringEnabled = false,
            workspace = target.second,
            datasources = inventory.datasourceNames(target.first),
            byFamily = storedReleases.projection(target.first).byFamily,
            supportedFamilies = registry.portableKeys.toSet(),
        )

    private companion object {
        const val PLAN_SECONDS = 60
        const val MAX_VERSIONS = 200
    }
}
