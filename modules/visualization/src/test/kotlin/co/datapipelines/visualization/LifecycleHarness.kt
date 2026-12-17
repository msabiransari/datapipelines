package co.datapipelines.visualization

import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateReleaser
import co.datapipelines.pipeline.TemplateVersionStatuses
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleasePin
import co.datapipelines.pipeline.release.RestoreDependencyGuard
import co.datapipelines.pipeline.release.RestoreReach
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.visualization.VisualizationTestDb.WORKSPACE
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * The real repositories and services over [VisualizationTestDb], with a REAL transaction manager (the atomicity
 * cases need a rollback that means something) and the validators' ports faked as [ValidatorFakes] seeds them. The
 * template side of the visualization release is two recording fakes: [templateStatuses] answers the pin's status,
 * [templateReleaser] records what the cascade released. [evidence] defaults to PASS — the gate's own default
 * (`NOT_INSTALLED`, refusing) is proven by its own cases. [charts] is the chart rules the validator runs (a planted D-A
 * row makes a save warn, #860). [newId] is the id source both services share, so a case can know a created id (#1291).
 */
internal class LifecycleHarness(
    authoringEnabled: Boolean = true,
    evidence: ReleaseEvidence = ReleaseEvidence { _, _ -> EvidenceVerdict.Pass },
    charts: ChartDocumentRules = ChartDocumentRules.DEFAULT,
    lookupPreparation: DashboardLookupPreparation = DashboardLookupPreparation.UNAVAILABLE,
    stagedReservation: StagedVersionReservation = StagedVersionReservation.NONE,
    newId: () -> UUID = UUID::randomUUID,
) {
    val jdbc = VisualizationTestDb.jdbc
    val fakes = ValidatorFakes.Fakes()
    val transactions = TransactionTemplate(DataSourceTransactionManager(VisualizationTestDb.dataSource))
    val visualizationRepository = VisualizationRepository(jdbc)
    val dashboardRepository = DashboardRepository(jdbc)

    /** The transform pins' statuses by `name@version`; a pin absent here is MISSING. */
    val templateStatuses = mutableMapOf(ValidatorFakes.TRANSFORM_REF to PipelineVersionStatus.RELEASED)
    val templatesReleased = mutableListOf<TemplateRef>()

    /**
     * #873 §D — what the transitive restore walk answers per restored root family (empty: a fully released closure),
     * and every root it was asked about, in order.
     */
    val restoreReaches = mutableMapOf<ReleaseFamily, List<RestoreReach>>()
    val restoreRechecked = mutableListOf<ReleaseNodeIdentity>()
    private val restoreGuard =
        object : RestoreDependencyGuard {
            override fun recheck(root: ReleaseNodeIdentity): List<RestoreReach> {
                restoreRechecked += root
                return restoreReaches[root.family].orEmpty()
            }

            override fun recheck(
                root: ReleaseNodeIdentity,
                pins: List<ReleasePin>,
            ): List<RestoreReach> = error("a visualization or dashboard restore walks its stored body, never extracted pins")
        }

    val visualizations =
        VisualizationService(
            repository = visualizationRepository,
            validator = VisualizationValidator(fakes.templateFacts, charts = charts),
            dashboards = dashboardRepository,
            authoring = AuthoringGuard(authoringEnabled),
            templateStatuses = TemplateVersionStatuses { _, name, version -> templateStatuses[ArtifactRef(name, version)] },
            templateReleaser =
                TemplateReleaser { _, name, version, _ ->
                    TemplateRef(name, version).also { templatesReleased += it }
                },
            evidence = evidence,
            transactions = transactions,
            newId = newId,
            restoreGuard = restoreGuard,
            stagedReservation = stagedReservation,
        )

    val dashboards =
        DashboardService(
            repository = dashboardRepository,
            validator = DashboardValidator(fakes.pipelineFacts, fakes.setFacts, visualizationRepository.pins),
            visualizations = visualizations,
            sets = fakes.setFacts,
            authoring = AuthoringGuard(authoringEnabled),
            transactions = transactions,
            newId = newId,
            restoreGuard = restoreGuard,
            lookupPreparation = lookupPreparation,
            stagedReservation = stagedReservation,
        )

    /** The production-shaped release judge (O2) over this harness's ports — statuses and facts as seeded. */
    val importReleaseRules =
        ArtifactImportReleaseRules(
            templateStatuses = TemplateVersionStatuses { _, name, version -> templateStatuses[ArtifactRef(name, version)] },
            sets = fakes.setFacts,
            visualizations = visualizationRepository.pins,
        )

    fun visualizationDocument(
        name: String = DocumentFixtures.VISUALIZATION_NAME,
        edit: (com.fasterxml.jackson.databind.node.ObjectNode) -> Unit = {},
    ): VisualizationDocument = ValidatorFakes.visualizationDocument(DocumentFixtures.visualization().put("name", name).also(edit))

    /** The spec's dashboard, its visualization pin pointed at the version this database holds. */
    fun dashboardDocument(
        visualizationVersion: Int,
        name: String = DocumentFixtures.DASHBOARD_NAME,
        edit: (com.fasterxml.jackson.databind.node.ObjectNode) -> Unit = {},
    ): DashboardDocument {
        val tree = DocumentFixtures.dashboard().put("name", name)
        (
            (
                tree
                    .get(
                        "visualizations",
                    ).get(0) as com.fasterxml.jackson.databind.node.ObjectNode
            ).get("visualization") as com.fasterxml.jackson.databind.node.ObjectNode
        ).put("version", visualizationVersion)
        return ValidatorFakes.dashboardDocument(tree.also(edit))
    }

    /** A visualization created as v1 DRAFT (MCP) in [WORKSPACE]. */
    fun createVisualization(name: String = DocumentFixtures.VISUALIZATION_NAME): ArtifactVersion<VisualizationBody> =
        visualizations
            .create(
                WORKSPACE,
                visualizationDocument(name),
                VisualizationTestDb.AUTHOR,
                co.datapipelines.pipeline.WriteSurface.MCP,
            ).version
}
