package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.EndpointDependencySource
import co.datapipelines.application.dependencies.PostgresStatementCeiling
import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.ReleasePlanningDeadline
import co.datapipelines.application.dependencies.ReleasePlanningLimits
import co.datapipelines.application.dependencies.ReleasePlanningWalk
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.FamilySaveHooks
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.PipelineReleasedDef
import co.datapipelines.application.promotion.PromotionReceiveRepository
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuditLogger
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.DefaultDatasourceRegistry
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineDeserializer
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineSerializer
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.ValidationResult
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.SharedPostgres
import co.datapipelines.web.config.DependencyGraphNonArtifactConfiguration
import co.datapipelines.web.release.JdbcReleaseMutationGuard
import co.datapipelines.web.release.ReleaseArtifactSeed
import co.datapipelines.web.release.ReleaseConfiguration
import com.fasterxml.jackson.databind.ObjectMapper
import io.mockk.every
import io.mockk.mockk
import org.springframework.beans.factory.support.DefaultListableBeanFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.util.UUID
import javax.sql.DataSource

/**
 * The production promotion engine over a real PostgreSQL, with one test extension family registered: the inventory read, the
 * view, the planner over the real graph walk, the sender's generic steps and the receiver's save. Two workspaces of one
 * database stand for the two servers, so a built-in object (its id is global) is taken off the source before it is saved on
 * the target ([forgetSourcePipelines]). Only the pipeline validator is a double: it judges content no case here is about.
 *
 * [dataSource] lets a case watch the statements, and [exposure] gives the receiver its exposure check, built over the rig's
 * own connections, with the durable receipts and the staging table; without one the receiver has none of the three.
 */
internal class PromotionEngineRig(
    spi: PromotableExtensionTestSpi,
    dataSource: DataSource = SharedPostgres.dataSource(),
    exposure: ((PromotionEngineRig) -> PromotionExposureClassifier)? = null,
) {
    val jdbc = NamedParameterJdbcTemplate(dataSource)
    val ceiling = PostgresStatementCeiling(dataSource)
    private val manager = DataSourceTransactionManager(dataSource)
    private val limits = ReleasePlanningLimits()
    private val seed = ReleaseArtifactSeed(jdbc, SharedPostgres.ownerJdbc).also { it.reset() }

    val source: UUID = seed.workspaceId
    val target: UUID = UUID.randomUUID()
    val targetName = "w_target_1290"
    val actor: UUID = seed.userId

    val bridge = InMemoryExtensionBridge(spi.declaration().key)
    val extension: PromotableFamily<*> = spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge))

    private val pipelines = PipelineRepository(jdbc)
    private val templates = TemplateRepository(jdbc)
    private val parameterSets = ParameterSetRepository(jdbc)
    private val visualizations = VisualizationRepository(jdbc)
    private val dashboards = DashboardRepository(jdbc)
    private val endpoints = PublishedEndpointVersionRepository(jdbc)

    private val validator =
        mockk<PipelineValidator> {
            every { validate(any(), any()) } returns ValidationResult.VALID
            every { writesManagedLake(any(), any()) } returns false
        }

    private val pipelinePort = PipelineStepPort(PipelineImportService(pipelines, validator), pipelines, mockk())

    val registry: PromotableFamilyRegistry =
        PromotableFamilyRegistry.assemble(
            BuiltInPromotableFamilies.ALL + spi.declaration(),
            providers() + extension,
            graphDescriptors() + spi.createGraphDescriptor(bridge),
        )

    private val storedReleases = PromotionStoredReleases(registry)

    private val inventory =
        PromotionInventoryService(
            workspaces = WorkspaceRepository(jdbc),
            datasources = DefaultDatasourceRegistry(DatasourceRepository(jdbc), mockk()),
            deploymentName = "uat",
            authoringEnabled = false,
            storedReleases = storedReleases,
        )

    val receiver =
        PromotionReceiveService(
            inventory,
            PromotionStepFamilies(registry.portable.map { PromotionStepFamilies.portFor(it) }, registry.portableKeys.toSet(), registry),
            AuditLogger(jdbc, ObjectMapper()),
            TransactionTemplate(manager),
            authoringEnabled = false,
            guard = JdbcReleaseMutationGuard(JdbcTemplate(dataSource), GUARD_WAIT_SECONDS),
            receiveRepository = exposure?.let { PromotionReceiveRepository(jdbc) },
            stagedVersionRepository = exposure?.let { PromotionStagedVersionRepository(jdbc) },
            exposureClassifier = exposure?.invoke(this) ?: PromotionExposureClassifier(),
        )

    val peer =
        AuthenticatedPrincipal(
            userId = actor,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    private val payloads = PromotionStepPayloads(registry)

    init {
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, 'T', :owner)",
            mapOf("id" to target, "name" to targetName, "owner" to actor),
        )
    }

    private fun providers(): List<PromotableFamily<*>> =
        listOf(
            TemplatePromotableFamily(templates, FamilySaveHooks.readOnlyForUnitTest()),
            ParameterSetPromotableFamily(parameterSets, templates, FamilySaveHooks.readOnlyForUnitTest()),
            StepPortSaveHooks.family<PipelineReleasedDef>({ pipelinePort }) { PipelinePromotableFamily(pipelines, templates, it) },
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
        ) + BuiltInPromotableFamilies.localOnlyProviders()

    /** The production descriptors of the eight System families, from the configurations that declare them. */
    private fun graphDescriptors(): List<FamilyDescriptor<*>> {
        val release = ReleaseConfiguration()
        val others = DependencyGraphNonArtifactConfiguration()
        return listOf(
            release.templateDependencyFamily(ceiling),
            release.parameterSetDependencyFamily(ceiling),
            release.pipelineDependencyFamily(ceiling),
            release.visualizationDependencyFamily(ceiling),
            release.dashboardDependencyFamily(ceiling),
            ReleaseDependencyFamilies.descriptor(
                ReleaseFamily.ENDPOINT,
                EndpointDependencySource(PublishedEndpointVersionRepository(ceiling.jdbc)),
                ceiling,
            ),
            others.datasourceDependencyFamily(ceiling),
            others.scheduleDependencyFamily(
                ceiling,
                DefaultListableBeanFactory().getBeanProvider(co.datapipelines.scheduler.JobExecutor::class.java),
            ),
        )
    }

    /**
     * Releases [versions] of the pipeline [name] in [workspace], each with the hash its own body has. Two versions differ in
     * their description alone, a presentation change, unless [parameterised]: then each takes a parameter of its own.
     * [child] names the pipeline release a version runs, if any.
     */
    fun releasePipeline(
        name: String,
        versions: Int,
        workspace: UUID = source,
        parameterised: Boolean = false,
        child: (Int) -> Pair<String, Int>? = { null },
    ): UUID {
        val id = UUID.randomUUID()
        (1..versions).forEach { version ->
            val nodes =
                child(version)
                    ?.let { (pinned, at) -> """{"id":"c","type":"PIPELINE","pipeline":{"name":"$pinned","version":$at},"depends_on":[]}""" }
                    .orEmpty()
            val parameters = if (parameterised) """"parameters":{"p$version":{"type":"INTEGER"}},""" else ""
            val head = """"schema_version":1,"name":"$name","display_name":"Orders","description":"v$version",$parameters"""
            val body = """{$head"nodes":[$nodes]}"""
            val pipeline = PipelineDeserializer().readOrThrow(body)
            if (version == 1) pipelines.createStepPipeline(workspace, NewPipeline.from(pipeline, ownerId = actor, id = id))
            val canonical = PipelineSerializer().write(pipeline)
            jdbc.update(
                "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by, released_by, released_at)" +
                    " VALUES (:id, :version, CAST(:body AS jsonb), :hash, 'RELEASED', :actor, :actor, NOW())",
                mapOf(
                    "id" to id,
                    "version" to version,
                    "body" to canonical,
                    "hash" to pipelines.computeBodyHash(canonical),
                    "actor" to actor,
                ),
            )
        }
        jdbc.update("UPDATE pipelines SET current_version = :v WHERE id = :id", mapOf("v" to versions, "id" to id))
        return id
    }

    fun registerDatasource(name: String) {
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by)" +
                " VALUES (:name, 'Warehouse', 'POSTGRES', 'jdbc:postgresql://warehouse.invalid/db', 'none', :actor)",
            mapOf("name" to name, "actor" to actor),
        )
    }

    fun grantDatasource(
        name: String,
        workspace: UUID,
    ) {
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (:name, :ws, :actor)",
            mapOf("name" to name, "ws" to workspace, "actor" to actor),
        )
    }

    /** The source's pipelines leave the shared database, as they are absent from any other server's. */
    fun forgetSourcePipelines() {
        jdbc.update("UPDATE pipelines SET current_version = NULL WHERE workspace_id = :ws", mapOf("ws" to source))
        SharedPostgres.ownerJdbc.update(
            "DELETE FROM pipeline_versions WHERE pipeline_id IN (SELECT id FROM pipelines WHERE workspace_id = ?)",
            source,
        )
        SharedPostgres.ownerJdbc.update("DELETE FROM pipelines WHERE workspace_id = ?", source)
    }

    fun view(): PromotableView = PromotableView.of(storedReleases.projection(source), targetProjection(), registry)

    /** One press of [selection], planned as the sender plans it: the real view, the real graph walk, the real order. */
    fun plan(selection: Map<FamilyKey, List<String>>): PromotionPlan {
        val reads =
            PromotionSourceReads(
                storedReleases,
                walk(),
                ceiling,
                ReleasePlanningWalk.planningTransaction(manager),
                limits.statementTimeout,
            )
        val deadline = Deadline.after(Duration.ofSeconds(PLAN_SECONDS.toLong()))
        val projection = reads.projection(source, deadline)
        val stored = targetProjection()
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

    /** The generic steps of [plan], one run. */
    fun stepsOf(plan: PromotionPlan): List<GenericPromotionStep> {
        val runId = UUID.randomUUID().toString()
        return plan.steps.map { payloads.stepOf(source, targetName, "dev", runId, it) }
    }

    private fun walk(): ReleasePlanningWalk =
        ReleasePlanningWalk(
            registry.toGraphRegistry(),
            ReleaseBounds(),
            ReleasePlanningWalk.planningTransaction(manager),
            ReleasePlanningWalk.speculativeReads(manager),
            ReleasePlanningDeadline { Deadline.after(limits.metadataTimeout) },
            planning = limits,
        )

    private fun targetProjection(): TargetInventoryProjection =
        PromotionIdentities.fromProjection(
            deployment = "uat",
            authoringEnabled = false,
            workspace = targetName,
            datasources = inventory.datasourceNames(target),
            byFamily = storedReleases.projection(target).byFamily,
            supportedFamilies = registry.portableKeys.toSet(),
        )

    private companion object {
        const val GUARD_WAIT_SECONDS = 5
        const val PLAN_SECONDS = 60
        const val MAX_VERSIONS = 200
    }
}
