package co.datapipelines.web.config

import co.datapipelines.application.datasources.LakeTableRegistryService
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContentSeeder
import co.datapipelines.datasources.BootstrapDatasourceRegistrar
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.web.bootstrap.BootstrapDatasourceStartup
import co.datapipelines.web.bootstrap.BootstrapProperties
import co.datapipelines.web.bootstrap.DemoEndpointSeeder
import co.datapipelines.web.bootstrap.ExampleContentSeeder
import co.datapipelines.web.bootstrap.LakeBootstrapSeeder
import co.datapipelines.web.parameters.ParameterSetTransferService
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.templates.TemplateImportService
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Wiring for config-declared bootstrap content (sample-data design §6/§6.1) — explicit `@Bean`s,
 * like every other module's (015, module-structure §8.4).
 *
 * All four beans exist unconditionally and are inert when their key is unset: `unset = off` is a
 * property check inside the bean, never a conditional bean definition. That keeps the bean graph
 * identical in every deployment — the same graph the smoke tests assert — and puts the "is this
 * feature on?" answer in exactly one place per feature.
 */
@Configuration
@EnableConfigurationProperties(BootstrapProperties::class)
class BootstrapConfiguration {
    /**
     * The lake seeder is `web`'s answer to the registrar's port (089 §E): the registry service's
     * one validated import path, with the bootstrap actor read back through [UserRepository] for
     * the principal. Inert for every file without a LAKE seed entry.
     */
    @Bean
    fun bootstrapDatasourceRegistrar(
        registry: DatasourceRegistry,
        repository: DatasourceRepository,
        lakeTables: LakeTableRegistryService,
        users: UserRepository,
    ): BootstrapDatasourceRegistrar =
        BootstrapDatasourceRegistrar(registry, repository, lakeSeeder = LakeBootstrapSeeder(lakeTables, users))

    @Bean
    fun bootstrapDatasourceStartup(
        properties: BootstrapProperties,
        userService: UserService,
        registrar: BootstrapDatasourceRegistrar,
    ): BootstrapDatasourceStartup = BootstrapDatasourceStartup(properties, userService, registrar)

    /**
     * The D9 hook `auth` consumes through an `ObjectProvider`. Constructing it reads and checks
     * the examples file, so a broken file fails startup here rather than at someone's first login.
     * [requestLimits] is the bean the request filter reads: each entry is held to its cap (#523 D54).
     */
    @Bean
    fun workspaceContentSeeder(
        properties: BootstrapProperties,
        pipelineImportService: PipelineImportService,
        templateImportService: TemplateImportService,
        parameterSetImportService: ParameterSetTransferService,
        datasources: DatasourceRegistry,
        requestLimits: RequestLimitsProperties,
    ): WorkspaceContentSeeder =
        ExampleContentSeeder(
            properties,
            pipelineImportService,
            templateImportService,
            parameterSetImportService,
            datasources,
            requestLimits,
        )

    /**
     * #224 — the demo workspace's public API: one endpoint per seeded pipeline, one configured
     * `api_caller` key bound to all of them. `@DependsOn` the demo workspace startup: on a fresh
     * database the examples must already be imported, and on every boot the workspace row and its
     * content must already be resolved before the wanted-path set is derived from them. The
     * budget filter it presupposes lives beside the serve path's other guards
     * (`EndpointKeyBudgetFilter`); the two settings the seeder reads are `datapipelines.bootstrap.demo-api-key`
     * (the plaintext) and `datapipelines.endpoints.key-request-budget` (the lake gate).
     */
    @Bean
    @org.springframework.context.annotation.DependsOn("demoWorkspaceStartup")
    // The wiring bean — every parameter is an @Bean reference (019 precedent).
    @Suppress("LongParameterList")
    fun demoEndpointSeeder(
        properties: BootstrapProperties,
        endpointsProperties: EndpointsProperties,
        examples: ExampleContentSeeder,
        demoWorkspaceSeeder: co.datapipelines.auth.DemoWorkspaceSeeder,
        pipelineRepository: co.datapipelines.pipeline.PipelineRepository,
        publishService: co.datapipelines.application.endpoints.EndpointPublishService,
        keyService: co.datapipelines.application.endpoints.EndpointKeyService,
        endpointRepository: co.datapipelines.application.endpoints.PublishedEndpointRepository,
        bindingRepository: co.datapipelines.application.endpoints.EndpointKeyBindingRepository,
        keyRepository: co.datapipelines.auth.ApiKeyRepository,
        apiKeyService: co.datapipelines.auth.ApiKeyService,
        secretHasher: co.datapipelines.auth.SecretHasher,
        users: UserService,
        authoring: co.datapipelines.pipeline.AuthoringGuard,
        endpointVersions: co.datapipelines.application.endpoints.PublishedEndpointVersionRepository,
        releases: co.datapipelines.web.release.ReleaseCoordinator,
        versionService: co.datapipelines.application.endpoints.EndpointVersionService,
    ): DemoEndpointSeeder =
        DemoEndpointSeeder(
            properties,
            endpointsProperties,
            examples,
            demoWorkspaceSeeder,
            pipelineRepository,
            publishService,
            keyService,
            bindingRepository,
            endpointRepository,
            keyRepository,
            apiKeyService,
            secretHasher,
            users,
            authoring,
            endpointVersions,
            releases,
            versionService,
        )
}
