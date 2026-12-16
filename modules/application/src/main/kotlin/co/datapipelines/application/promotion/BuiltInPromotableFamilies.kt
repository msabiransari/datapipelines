package co.datapipelines.application.promotion

import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.LocalOnlyPromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.parameters.ParameterErrorCodes
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.visualization.VisualizationErrorCodes

/**
 * The eight built-in System family declarations (design record §8, P01a #1290 A1):
 * six `PORTABLE` families at ranks 1..6 and two `LOCAL_ONLY` graph families (`schedule`, `datasource`) at ranks
 * 901..902 (leaving ranks 7..900 free for test extensions and future Business families 101..104).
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
            sidecarFields = setOf("implements"),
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

    /** The six built-in `PORTABLE` System family declarations in rank order. */
    val PORTABLE: List<PromotableFamilyDescriptor> =
        listOf(TEMPLATE, PARAMETER_SET, PIPELINE, VISUALIZATION, DASHBOARD, API_ENDPOINT)

    /** The two built-in `LOCAL_ONLY` System graph family declarations. */
    val LOCAL_ONLY: List<PromotableFamilyDescriptor> = listOf(SCHEDULE, DATASOURCE)

    /** All eight built-in System family declarations in rank order. */
    val ALL: List<PromotableFamilyDescriptor> = PORTABLE + LOCAL_ONLY

    /** Standard non-transferable providers for `schedule` and `datasource`. */
    fun localOnlyProviders(): List<LocalOnlyPromotableFamily> = LOCAL_ONLY.map(::LocalOnlyPromotableFamily)
}
