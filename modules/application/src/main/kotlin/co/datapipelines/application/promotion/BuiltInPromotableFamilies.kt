package co.datapipelines.application.promotion

import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.LocalOnlyPromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationErrorCodes
import co.datapipelines.visualization.VisualizationRepository

/**
 * The ten built-in System family declarations (design record §8, P01a #1290 A1):
 * eight `PORTABLE` families at ranks 1..6 and 8..9 and two `LOCAL_ONLY` graph families (`schedule`, `datasource`) at ranks
 * 901..902 (reserving rank 7 and leaving 10..900 free for test extensions and future Business families 101..104).
 */
object BuiltInPromotableFamilies {
    private val PORTABLE_CAPS = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT)

    val TEMPLATE =
        PromotableFamilyDescriptor(
            key = FamilyKey.TEMPLATE,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 1,
            label = "Template",
            pluralLabel = "Templates",
            supportedFormatVersions = setOf(1),
            errorPrefix = "template",
            supportedPinTargets = setOf(FamilyKey.TEMPLATE),
            groupingPolicy = GroupingPolicy.SAME_FAMILY_TIED,
            sidecarFields = emptySet(),
            conflictErrorCode = PipelineErrorCodes.Template.VERSION_CONFLICT,
            notFoundErrorCode = PipelineErrorCodes.Template.NOT_FOUND,
        )

    val PARAMETER_SET =
        PromotableFamilyDescriptor(
            key = FamilyKey.PARAMETER_SET,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 2,
            label = "Parameter set",
            pluralLabel = "Parameter sets",
            supportedFormatVersions = setOf(1),
            errorPrefix = "parameter",
            supportedPinTargets = setOf(FamilyKey.TEMPLATE),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = ParameterErrorCodes.VERSION_CONFLICT,
            notFoundErrorCode = ParameterErrorCodes.NOT_FOUND,
            checksNameHeld = true,
        )

    val PIPELINE =
        PromotableFamilyDescriptor(
            key = FamilyKey.PIPELINE,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 3,
            label = "Pipeline",
            pluralLabel = "Pipelines",
            supportedFormatVersions = setOf(1),
            errorPrefix = "pipeline",
            supportedPinTargets = setOf(FamilyKey.TEMPLATE, FamilyKey.PIPELINE),
            groupingPolicy = GroupingPolicy.SAME_FAMILY_TIED,
            sidecarFields = setOf("caller_output"),
            conflictErrorCode = PipelineErrorCodes.Import.VERSION_CONFLICT,
            notFoundErrorCode = PipelineErrorCodes.Execution.NOT_FOUND,
            checksNameHeld = true,
            checksPinNames = true,
        )

    val VISUALIZATION =
        PromotableFamilyDescriptor(
            key = FamilyKey.VISUALIZATION,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 4,
            label = "Visualization",
            pluralLabel = "Visualizations",
            supportedFormatVersions = setOf(1),
            errorPrefix = "visualization",
            supportedPinTargets = setOf(FamilyKey.TEMPLATE),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = VisualizationErrorCodes.VERSION_CONFLICT,
            notFoundErrorCode = VisualizationErrorCodes.NOT_FOUND,
            checksNameHeld = true,
        )

    val DASHBOARD =
        PromotableFamilyDescriptor(
            key = FamilyKey.DASHBOARD,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 5,
            label = "Dashboard",
            pluralLabel = "Dashboards",
            supportedFormatVersions = setOf(1),
            errorPrefix = "dashboard",
            supportedPinTargets =
                setOf(
                    FamilyKey.TEMPLATE,
                    FamilyKey.PARAMETER_SET,
                    FamilyKey.PIPELINE,
                    FamilyKey.VISUALIZATION,
                ),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = DashboardErrorCodes.VERSION_CONFLICT,
            notFoundErrorCode = DashboardErrorCodes.NOT_FOUND,
            checksNameHeld = true,
        )

    val API_ENDPOINT =
        PromotableFamilyDescriptor(
            key = FamilyKey.API_ENDPOINT,
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 6,
            label = "API endpoint",
            pluralLabel = "API endpoints",
            supportedFormatVersions = setOf(1),
            errorPrefix = "endpoint",
            supportedPinTargets = setOf(FamilyKey.PIPELINE),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = PipelineErrorCodes.Endpoint.VERSION_CONFLICT,
            notFoundErrorCode = PipelineErrorCodes.Endpoint.NOT_FOUND,
            transportCapabilities =
                linkedMapOf(
                    "methods" to EndpointMethod.ALL.map { it.name },
                    "exact_pin" to true,
                    "request_body_modes" to EndpointBodyContract.Mode.entries.map { it.wire },
                ),
        )

    val SHAPE =
        PromotableFamilyDescriptor(
            key = FamilyKey("shape"),
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 8,
            label = "Shape",
            pluralLabel = "Shapes",
            supportedFormatVersions = setOf(1),
            errorPrefix = "shape",
            supportedPinTargets = emptySet(),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = "shape.conflict",
            notFoundErrorCode = "shape.not_found",
            checksNameHeld = true,
        )

    val PAGE =
        PromotableFamilyDescriptor(
            key = FamilyKey("page"),
            classification = TransferClassification.PORTABLE,
            capabilities = PORTABLE_CAPS,
            rank = 9,
            label = "Page",
            pluralLabel = "Pages",
            supportedFormatVersions = setOf(1, 2),
            errorPrefix = "page",
            supportedPinTargets = setOf(SHAPE.key, FamilyKey.PIPELINE),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
            conflictErrorCode = "page.conflict",
            notFoundErrorCode = "page.not_found",
            checksNameHeld = true,
            checksPinNames = true,
        )

    val SCHEDULE =
        PromotableFamilyDescriptor(
            key = FamilyKey.SCHEDULE,
            classification = TransferClassification.LOCAL_ONLY,
            capabilities = Capabilities.NONE,
            rank = 901,
            label = "Schedule",
            pluralLabel = "Schedules",
            supportedFormatVersions = emptySet(),
            errorPrefix = "schedule",
            supportedPinTargets = emptySet(),
            groupingPolicy = GroupingPolicy.NONE,
        )

    val DATASOURCE =
        PromotableFamilyDescriptor(
            key = FamilyKey.DATASOURCE,
            classification = TransferClassification.LOCAL_ONLY,
            capabilities = Capabilities.NONE,
            rank = 902,
            label = "Datasource",
            pluralLabel = "Datasources",
            supportedFormatVersions = emptySet(),
            errorPrefix = "datasource",
            supportedPinTargets = emptySet(),
            groupingPolicy = GroupingPolicy.NONE,
        )

    private val ORIGINAL =
        listOf(TEMPLATE, PARAMETER_SET, PIPELINE, VISUALIZATION, DASHBOARD, API_ENDPOINT)

    val PORTABLE: List<PromotableFamilyDescriptor> = ORIGINAL + SHAPE + PAGE

    /** The two built-in `LOCAL_ONLY` System graph family declarations. */
    val LOCAL_ONLY: List<PromotableFamilyDescriptor> = listOf(SCHEDULE, DATASOURCE)

    /** All ten built-in System family declarations in rank order. */
    val ALL: List<PromotableFamilyDescriptor> = PORTABLE + LOCAL_ONLY

    /** The exact declaration set of the pre-Pages peer, also used by read-only repository clients. */
    val BEFORE_PAGES: List<PromotableFamilyDescriptor> = ORIGINAL + LOCAL_ONLY

    /** Standard non-transferable providers for `schedule` and `datasource`. */
    fun localOnlyProviders(): List<LocalOnlyPromotableFamily> = LOCAL_ONLY.map(::LocalOnlyPromotableFamily)

    /**
     * The eight built-in providers over their repositories alone, for inventory and codec reads that save nothing: every
     * storage port answers `isSaveCapable == false`, so a production assembly refuses them.
     */
    @Suppress("LongParameterList") // the six families' repositories
    fun readOnlyRegistry(
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        parameterSets: ParameterSetRepository,
        visualizations: VisualizationRepository,
        dashboards: DashboardRepository,
        endpoints: PublishedEndpointVersionRepository,
    ): PromotableFamilyRegistry =
        PromotableFamilyRegistry.assemble(
            BEFORE_PAGES,
            listOf(
                TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest()),
                ParameterSetPromotableFamily(parameterSets, templates, FamilySaveHooks.readOnlyForUnitTest()),
                PipelinePromotableFamily(pipelines, templates, FamilySaveHooks.readOnlyForUnitTest()),
                VisualizationPromotableFamily(visualizations, templates, hooks = FamilySaveHooks.readOnlyForUnitTest()),
                DashboardPromotableFamily(
                    dashboards,
                    templates,
                    parameterSets,
                    pipelines,
                    visualizations,
                    hooks = FamilySaveHooks.readOnlyForUnitTest(),
                ),
                EndpointPromotableFamily(endpoints, pipelines, FamilySaveHooks.readOnlyForUnitTest()),
            ) + localOnlyProviders(),
        )
}
