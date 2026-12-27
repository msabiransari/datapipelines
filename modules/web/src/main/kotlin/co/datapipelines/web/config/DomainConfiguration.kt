package co.datapipelines.web.config

import co.datapipelines.application.datasources.DatasourceCreateService
import co.datapipelines.application.datasources.DatasourceUpdateService
import co.datapipelines.application.dependencies.DatasourceReferencesAdapter
import co.datapipelines.application.dependencies.RegistryIncomingRows
import co.datapipelines.application.pages.ClosedDesignReader
import co.datapipelines.application.pages.DesignCompatibility
import co.datapipelines.application.pages.DesignFleetFence
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.promotion.DesignWorkspaceContent
import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.application.results.ReleasedResultDependencies
import co.datapipelines.application.results.VolatileTemplateScan
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContentCheck
import co.datapipelines.auth.WorkspaceDeletionGuard
import co.datapipelines.auth.WorkspaceErrorCodes
import co.datapipelines.auth.WorkspaceRepository
import co.datapipelines.datasources.DatasourceAuditSink
import co.datapipelines.datasources.DatasourceMetadataCache
import co.datapipelines.datasources.DatasourceReferences
import co.datapipelines.datasources.DatasourceRegistry
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.DatasourceValidator
import co.datapipelines.datasources.DatasourceWriteGuarding
import co.datapipelines.datasources.DefaultDatasourceRegistry
import co.datapipelines.datasources.DialectAdapters
import co.datapipelines.datasources.LakeIntrospectionCache
import co.datapipelines.datasources.LakeTableCatalog
import co.datapipelines.datasources.LakeViewOutcomeRecorder
import co.datapipelines.datasources.MetadataHostAliases
import co.datapipelines.datasources.MetadataTargetPolicy
import co.datapipelines.datasources.PoolInvalidationPublisher
import co.datapipelines.datasources.SchemaIntrospector
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.KeyProviderConfig
import co.datapipelines.datasources.crypto.KeyProviders
import co.datapipelines.datasources.pooling.PoolLifecycleMetrics
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.executor.ResultDependencyResolver
import co.datapipelines.lake.LakeProperties
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.AuthoringGuard
import co.datapipelines.pipeline.DatasourceFacts
import co.datapipelines.pipeline.PipelineNames
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.PipelineValidator
import co.datapipelines.pipeline.ResultReuseGraph
import co.datapipelines.pipeline.TemplateDryRenderer
import co.datapipelines.pipeline.VolatileTemplateReads
import co.datapipelines.pipeline.release.ReleaseBounds
import co.datapipelines.pipeline.release.StagedVersionReservation
import co.datapipelines.staging.DuckDbStagingFactory
import co.datapipelines.staging.DuckDbStagingProperties
import co.datapipelines.staging.EngineDispatchingStagingFactory
import co.datapipelines.staging.H2StagingFactory
import co.datapipelines.staging.H2StagingProperties
import co.datapipelines.staging.StagingFactory
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.TemplateValidator
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.Dialect
import co.datapipelines.web.pipelines.PipelineBodies
import co.datapipelines.web.pipelines.PipelineImportService
import co.datapipelines.web.pipelines.repositoryPipelineResolver
import co.datapipelines.web.templates.TemplateImportService
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.context.properties.bind.Bindable
import org.springframework.boot.context.properties.bind.Binder
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.Environment
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Path
import co.datapipelines.pipeline.DatasourceRegistry as ContractDatasourceRegistry

/**
 * The domain collaborators the surface assembles (module-structure §5.9 — `web` is the aggregation
 * layer).
 *
 * `datasources` and `staging` ship no Spring configuration of their own, deliberately: they are
 * libraries whose construction depends on values only the assembling layer holds (the encryption
 * key, the resolved staging properties, the pipeline-name lookup a datasource delete needs). This
 * is that layer.
 *
 * `pipeline-contract` ships no Spring configuration either, so its [PipelineRepository] is
 * declared here alongside [DatasourceRepository]; `templates` ships `TemplatesConfiguration`,
 * which declares its own `TemplateRepository` (015, module-structure.md §8.4).
 */
@Configuration
@EnableConfigurationProperties(
    SseProperties::class,
    RateLimitProperties::class,
    RequestLimitsProperties::class,
    ResultProperties::class,
    EndpointsProperties::class,
    ExecutorProperties::class,
    StagingH2Properties::class,
    IdempotencyProperties::class,
    PipelineProperties::class,
    ExecutionsProperties::class,
    DatasourcesProperties::class,
    ScriptProperties::class,
)
// One bean per collaborator is what a no-stereotype codebase looks like (015 /
// module-structure §8.4): every wiring decision is visible in one file, and the count grows
// with the domain rather than with any complexity here. The 21st is 097's
// `datasourceUpdateService`.
@Suppress("TooManyFunctions")
class DomainConfiguration {
    /**
     * #841 (G0, dependency-graph record §15.1) — the datasource writers' guarding: the datasource's prerequisite key,
     * then its affected workspaces, in the metadata transaction, on the ONE writer guard. Shared by the definition and
     * grant repositories (and the freshness tick's bounded grant repository), never [DatasourceWriteGuarding.UNGUARDED].
     */
    @Bean
    fun datasourceWriteGuarding(
        jdbc: NamedParameterJdbcTemplate,
        transactionManager: org.springframework.transaction.PlatformTransactionManager,
        writeGuard: co.datapipelines.typesystem.guard.MetadataWriterGuard,
        grantFence: ObjectProvider<co.datapipelines.datasources.DatasourceGrantFence>,
    ): DatasourceWriteGuarding =
        DatasourceWriteGuarding(
            jdbc,
            org.springframework.transaction.support
                .TransactionTemplate(transactionManager),
            writeGuard,
            // #1349 A2: the outermost definition write is one Pages operation; resolved per call (the Pages writer is
            // built after this bean).
            { grantFence.getIfAvailable { co.datapipelines.datasources.DatasourceGrantFence.NONE } },
        )

    @Bean
    fun datasourceRepository(
        jdbc: NamedParameterJdbcTemplate,
        writes: DatasourceWriteGuarding,
    ): DatasourceRepository = DatasourceRepository(jdbc, writes = writes)

    /**
     * `datasource_workspaces` (metadata-db §4.16) — the table that replaced
     * `datasources.workspace_id` and with it the "global" datasource (D-R7). Visibility is the
     * grant; `DatasourceRepository`'s reads carry the predicate, and this bean is the
     * management half.
     */
    @Bean
    fun datasourceGrantRepository(
        jdbc: NamedParameterJdbcTemplate,
        writes: DatasourceWriteGuarding,
    ): co.datapipelines.datasources.DatasourceGrantRepository = co.datapipelines.datasources.DatasourceGrantRepository(jdbc, writes)

    /** The D8 rules the REST datasource surface and the UI's form partial share (workspaces design §8). */
    @Bean
    fun datasourceWorkspaceRules(
        workspaceService: co.datapipelines.auth.WorkspaceService,
        workspacesProperties: co.datapipelines.auth.WorkspacesProperties,
    ): co.datapipelines.web.datasources.DatasourceWorkspaceRules =
        co.datapipelines.web.datasources
            .DatasourceWorkspaceRules(workspaceService, workspacesProperties)

    /**
     * The ONE validated datasource-registration path behind `POST /api/v1/datasources` (049's
     * principle: one validated path, however many entry points). It had two callers until 094
     * removed `datasources_create` from the MCP surface; REST is the remaining one.
     *
     * The D8 binding rule is passed as a method reference rather than the whole component: the
     * service lives in `application`, which sits below `web` and cannot import
     * [co.datapipelines.web.datasources.DatasourceWorkspaceRules]. Both surfaces therefore run
     * the SAME rules instance — there is no second copy of the permission matrix to drift.
     */
    @Bean
    fun datasourceCreateService(
        datasources: DatasourceRegistry,
        rules: co.datapipelines.web.datasources.DatasourceWorkspaceRules,
        grants: co.datapipelines.datasources.DatasourceGrantRepository,
        // #841 (G0) — the registration and its grant commit together under the datasource writer guard.
        writes: DatasourceWriteGuarding,
    ): DatasourceCreateService = DatasourceCreateService(datasources, rules::resolveCreateBinding, grants, writes)

    /**
     * The ONE gated datasource-update path behind `PUT /api/v1/datasources/{name}` and the
     * §4.5 edit dialog (097 §A). The rules component is passed whole here — unlike create's
     * single binding rule, an update runs FOUR of them in a fixed order, and that order is the
     * service's, so the port it implements is the four methods (see [DatasourceUpdateRules]).
     */
    @Bean
    fun datasourceUpdateService(
        datasources: DatasourceRegistry,
        rules: co.datapipelines.web.datasources.DatasourceWorkspaceRules,
    ): DatasourceUpdateService = DatasourceUpdateService(datasources, rules)

    @Bean
    fun pipelineRepository(jdbc: NamedParameterJdbcTemplate): PipelineRepository = PipelineRepository(jdbc)

    /**
     * The authoring capability (versioning §5.5, configuration.md §3.19) — the one object
     * every pipeline/template write path consults. Built from the Environment here and
     * consumed by both write surfaces; `mcp-server` builds its own instance from the same
     * property (immutable config — two instances cannot disagree).
     */
    @Bean
    fun authoringGuard(environment: Environment): AuthoringGuard = AuthoringGuard.from(environment)

    /**
     * The §7 boot checks around that capability (configuration.md §3.19): the deployment
     * posture line (the `name` label's ONLY consumer — no code branches on it, pinned by
     * [DeploymentNameBranchingGuardTest]), the receiver-also-authors WARN — currently
     * now BOTH-SIDED (055 wired the promotion half through [PromotionProperties]) — and the refusal
     * when an authoring-disabled deployment still holds drafts, naming them. #762 adds the WARN
     * naming saved dashboards this instance can never refresh.
     */
    @Bean
    @Suppress("LongParameterList") // one collaborator per check; #762 added the two refresh ceilings
    fun authoringStartupCheck(
        environment: Environment,
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        promotionProperties: PromotionProperties,
        // C14 (#194 lane D): parameter-set drafts join the drafts refusal.
        parameterSets: co.datapipelines.parameters.ParameterSetRepository,
        // #10 L1b: so do visualization and dashboard drafts (VisualizationConfiguration's repositories).
        visualizations: co.datapipelines.visualization.VisualizationRepository,
        dashboards: co.datapipelines.visualization.DashboardRepository,
        // #762: the saved-dashboards WARN reads the refresh admission's own two ceilings.
        slots: co.datapipelines.executor.ExecutionSlots,
        dashboardRuntime: co.datapipelines.visualization.DashboardRuntimeConfig,
        designDrafts: DesignDraftInventory,
    ): AuthoringStartupCheck =
        AuthoringStartupCheck(
            environment,
            pipelines,
            templates,
            parameterSets,
            visualizations,
            dashboards,
            slots,
            dashboardRuntime,
            designDrafts::read,
        ) { promotionProperties.receives }

    /**
     * #785 — the managed lake's boot check (catalog shape, fence triggers, control row, the object store's HEAD and
     * conditional PUT). A no-op unless `datapipelines.lake.enabled=true`, when `lake`'s auto-configuration
     * declares the [co.datapipelines.lake.LakeBootCheck] it calls.
     */
    @Bean
    fun lakeCatalogStartupCheck(
        bootCheck: org.springframework.beans.factory.ObjectProvider<co.datapipelines.lake.LakeBootCheck>,
    ): LakeCatalogStartupCheck = LakeCatalogStartupCheck(bootCheck)

    /**
     * #956 D3 — the `production` lake profile's one-time seed from the two `maintenance.*` keys, after the catalog check.
     * A no-op unless `datapipelines.lake.enabled=true`, when `lake`'s auto-configuration declares the seed it calls.
     */
    @Bean
    fun lakeProfileSeedStartup(
        seed: org.springframework.beans.factory.ObjectProvider<co.datapipelines.lake.profiles.LakeProfileSeed>,
        lakeCatalogStartupCheck: LakeCatalogStartupCheck,
    ): LakeProfileSeedStartup = LakeProfileSeedStartup(seed, lakeCatalogStartupCheck)

    /**
     * The system service account (auth.md §4.5, R7), provisioned at boot. Unconditional: it
     * is a referential precondition of the schema — `created_by` / `executed_by` are NOT NULL
     * — not a feature an operator opts into, and its absence would surface as a foreign-key
     * violation inside a promotion or a scheduled job.
     */
    @Bean
    fun systemActorSeeder(userService: UserService): SystemActorSeeder = SystemActorSeeder(userService)

    /**
     * D-R7's one narrow exception, wired: the workspace the PRODUCT ships gets the instance
     * datasources its shipped examples reference. See `InstanceDatasourceGrants`.
     */
    @Bean
    fun instanceDatasourceGrants(
        grants: co.datapipelines.datasources.DatasourceGrantRepository,
        bootstrap: ObjectProvider<co.datapipelines.datasources.BootstrapDatasourceRegistrar>,
    ): co.datapipelines.auth.InstanceDatasourceGrants =
        object : co.datapipelines.auth.InstanceDatasourceGrants {
            override fun grantAllTo(
                workspaceId: java.util.UUID,
                grantedBy: java.util.UUID,
            ): Int = grants.grantAllInstanceDatasourcesTo(workspaceId, grantedBy)

            // #1349 A2: a deferred bootstrap entry defers a new demo's creation.
            override fun deferred(): Boolean = bootstrap.ifAvailable?.deferred?.isNotEmpty() == true
        }

    /**
     * #823 (owner ruling 2026-11-07) — the managed lake granted to a workspace inside the transaction that creates it.
     * See `ManagedDatasourceGrants`. Resolved through an `ObjectProvider` at call time, not at wiring time: the
     * registrar is built after Flyway and the lake boot check, and `WorkspaceService` must not pull that ordering in.
     * The registrar owns the datasource's name and the system actor; this bean owns neither.
     */
    @Bean
    fun managedDatasourceGrants(
        registrar: org.springframework.beans.factory.ObjectProvider<ManagedLakeDatasourceRegistrar>,
    ): co.datapipelines.auth.ManagedDatasourceGrants =
        co.datapipelines.auth.ManagedDatasourceGrants { workspaceId -> registrar.ifAvailable?.grantTo(workspaceId) ?: false }

    /**
     * D-R11 — the `demo` workspace at first boot, and the example content into it. See
     * [DemoWorkspaceStartup] for the O-3 rule that a DEACTIVATED `demo` is never recreated.
     */
    @Bean
    // The examples gate asks whether the bootstrap datasources exist, so the order it depends
    // on is DECLARED rather than lucky: seeding before registration skips every example file.
    @org.springframework.context.annotation.DependsOn("bootstrapDatasourceStartup")
    fun demoWorkspaceStartup(seeder: co.datapipelines.auth.DemoWorkspaceSeeder): DemoWorkspaceStartup = DemoWorkspaceStartup(seeder)

    /**
     * The AES-256-GCM encryptor for stored datasource passwords (datasources §7.1), over the
     * `KeyProvider` its data keys come from.
     *
     * The provider is selected by `datapipelines.db.key-provider`, which defaults to `env` — so a
     * deployment that predates the provider seam is unchanged and needs no config edit.
     * `datapipelines.db.encryption-key` remains configuration.md §2's **required with no
     * fallback** value and is version 1 under `env`.
     *
     * Building both HERE, at startup wiring, is what makes an unreachable key service a STARTUP
     * failure rather than a first-password-write failure (`docs/key-providers.md` §2, invariant
     * 3): [KeyProviders.create] and every provider's own factory throw, [CredentialEncryptor]
     * reads `current()` once in its constructor, and a bean factory method that throws stops the
     * context.
     *
     * The provider is deliberately NOT a bean of its own: nothing else injects it, and it is an
     * implementation detail of this encryptor. A future KMS provider changes which class
     * [KeyProviders] returns, not this wiring.
     */
    @Bean
    fun credentialEncryptor(environment: Environment): CredentialEncryptor =
        CredentialEncryptor(
            KeyProviders.create(environment.getProperty(KeyProviders.PROPERTY), SpringKeyProviderConfig(environment)),
        )

    /**
     * D16 (179) — the auth module's [co.datapipelines.auth.SecretSealer] port, bound to the
     * credential encryptor: the login-minted MCP key's plaintext is sealed with the SAME key
     * and the SAME AES-256-GCM discipline as datasource passwords (datasources §7.1), with
     * the key id as the AAD so a blob lifted onto another row fails the tag. `auth` may not
     * name `datasources` (module-structure §4.2), so the port is declared there and bound
     * here. The encryptor's parameter is named `datasourceName`; here it carries the key id —
     * both are "the row's immutable identifier as associated data", which is all the
     * encryptor's contract asks.
     */
    @Bean
    fun secretSealer(encryptor: CredentialEncryptor): co.datapipelines.auth.SecretSealer =
        object : co.datapipelines.auth.SecretSealer {
            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray = encryptor.encrypt(plaintext, aad)

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String = encryptor.decrypt(sealed, aad)

            override fun currentKeyVersion(): Int = encryptor.currentKeyVersion
        }

    /**
     * The pipeline-name lookup a datasource delete needs (datasources §9, `datasource.in_use`).
     *
     * `datasources` cannot depend on `pipeline-contract` (§4.2), so it declares this port and the
     * aggregation layer supplies it: since #877 §C an adapter over the datasource family's two
     * inverse arms (`findIncoming`, paged to exhaustion, one bounded statement per page) — the
     * ANY-VERSION rule (061/T79) the scans it replaced kept. The working-version scan replaced here joined
     * `current_version` only, so a released pipeline whose OLDER version pinned the datasource
     * was invisible: the delete succeeded and that version's next execution failed at connect.
     * A delete guard reads every version ever stored; the pipelines LISTING keeps the
     * working-version scan, because "what am I looking at" and "what would I break" are
     * different questions (040's split, applied to datasources).
     *
     * The count ALWAYS aggregates across every workspace (023 verified, 025 A4): §6.2's
     * "any non-deleted pipeline" is unconditional, and a binding-scoped branch — however
     * appealing as loop avoidance — is a two-step bypass of it (`PUT {"global": false,
     * "workspace": "x"}` re-binds a referenced global datasource with no cross-workspace
     * check, and the bound branch would then count only the new workspace, orphaning every
     * other workspace's references). A bound row CAN be referenced from other workspaces:
     * references saved while the datasource was global survive the re-bind. Reading the
     * row's binding here serves nothing anymore; the caller's workspace never mattered
     * (022 review F5) and the row's own binding no longer does either.
     *
     * Every reference carries the workspace it was found in. The LOCK counts all of them; a refusal NAMES only those its
     * caller may read (`DatasourceUsages`, #873 §F.3 e — the delete refusal's details are scoped to the caller's
     * workspaces).
     */
    @Bean
    fun datasourceReferences(
        /** #877 §C — the datasource family's two inverse arms (pipeline + parameter set) behind `findIncoming`. */
        dependencyFamilyRegistry: ObjectProvider<FamilyRegistry>,
        workspaces: WorkspaceRepository,
    ): DatasourceReferences =
        DatasourceReferencesAdapter(RegistryIncomingRows(dependencyFamilyRegistry::getObject)) { workspaces.findAll().map { it.id } }

    @Bean
    // Ten collaborators: 089's registry + extension directory met 094's pool metrics + ceiling
    // and 109's view-outcome recorder at the merge; #818 adds the managed lake read and the
    // generation age bound, #818d the reaper's pool closer. Each is a distinct seam the registry owns; splitting the bean would
    // hide the wiring this class exists to make explicit (§8.4).
    @Suppress("LongParameterList")
    fun datasourceRegistry(
        repository: DatasourceRepository,
        encryptor: CredentialEncryptor,
        references: DatasourceReferences,
        invalidation: PoolInvalidationPublisher,
        lakeTableRepository: co.datapipelines.application.datasources.LakeTableRepository,
        lakeViewRecorder: LakeViewOutcomeRecorder,
        environment: Environment,
        poolMetrics: PoolLifecycleMetrics,
        datasourcesProperties: DatasourcesProperties,
        fileRootsProperties: co.datapipelines.datasources.DatasourceFileRootsProperties,
        executorProperties: ExecutorProperties,
        managedLake: co.datapipelines.datasources.ManagedLakeCatalog,
        lakeProperties: org.springframework.beans.factory.ObjectProvider<co.datapipelines.lake.LakeProperties>,
        poolCloser: co.datapipelines.datasources.pooling.PoolCloser,
        generationPins: co.datapipelines.datasources.pooling.ManagedGenerationPins,
        metadataTargets: MetadataTargetPolicy,
    ): DatasourceRegistry =
        DefaultDatasourceRegistry(
            repository = repository,
            encryptor = encryptor,
            // #186: the declared file roots for in-process file-backed URLs — an empty list
            // (the default) refuses every file-backed registration at the save boundary.
            validator = DatasourceValidator(fileRoots = fileRootsProperties.toFileRoots(), metadataTargets = metadataTargets),
            // #204 L4: the SAME roots instance re-checks every in-process file-backed pool build
            // (the second gate beside the validator's registration-time one).
            fileRoots = fileRootsProperties.toFileRoots(),
            references = references,
            auditSink = DatasourceAuditSink.NONE,
            cache = DatasourceMetadataCache(),
            invalidation = invalidation,
            // #818b B: the registry PROJECTION, never the enriched `lakeTableCatalog` bean: a managed build reads the
            // catalog once (its snapshot), and a node's CONNECT check reads no catalog (LakeConfiguration KDoc).
            lakeTables = LakeConfiguration.projectionCatalog(lakeTableRepository),
            lakeViewRecorder = lakeViewRecorder,
            // configuration.md §3.25 (089 §D): the bundled DuckDB extension directory. Empty =
            // unset — the LAKE adapter keeps its explicit INSTALL+LOAD pairs (a bare `java -jar`
            // has nothing bundled); the shipped image sets it via the Dockerfile's ENV.
            duckdbExtensionDirectory =
                environment.getProperty("datapipelines.duckdb.extension-directory")?.ifBlank { null },
            // configuration.md §3.25 (153, #136): the operator default `memory_limit` every LAKE
            // engine build gets when a datasource declares none. Empty = unset — the adapter
            // keeps its derived 25 %-of-container default; a restart is required to change it
            // because it is read once here, at wiring, not per pool build.
            duckdbMemoryLimit =
                environment.getProperty("datapipelines.duckdb.memory-limit")?.ifBlank { null }.also { value ->
                    // Refuse at the entry point: an operator typo must fail THIS bean's eager
                    // construction at context start (LakeDialectAdapter's own init-block grammar
                    // check, DialectAdapters.kt), never surface only when the first LAKE pool
                    // happens to build lazily.
                    DialectAdapters.forDialect(Dialect.LAKE, null, value)
                },
            poolMetrics = poolMetrics,
            // §5.2: the retirement ceiling defaults to the node query timeout + 30 s, which is
            // why the two properties meet here rather than inside either binding class.
            retireCeiling = datasourcesProperties.ceiling(executorProperties.nodeQueryTimeoutSeconds),
            // #824 (owner ruling 2026-11-07): a retired MANAGED generation's ceiling is derived from the node query
            // timeout's MAXIMUM, the longest statement a managed node may legitimately be running.
            managedRetireCeiling = datasourcesProperties.managedCeiling(executorProperties.nodeQueryTimeoutMaxSeconds),
            // #818 (record §10 RULING 4): the managed reader generations' age bound, applied in the pool
            // lookup. Unbound lake (disabled) = no bound; its managed rows then serve no view at all.
            managedLake = managedLake,
            maxGenerationAge =
                lakeProperties.ifAvailable
                    ?.takeIf { it.enabled }
                    ?.reads
                    ?.maxGenerationAgeSeconds
                    ?.let(java.time.Duration::ofSeconds),
            // #819 (owner ruling 2026-11-15): the retired managed generations that may still hold their engine (K).
            // Unbound or disabled lake = no cap, like the age bound above.
            maxRetiredGenerations =
                lakeProperties.ifAvailable
                    ?.takeIf { it.enabled }
                    ?.reads
                    ?.maxRetiredGenerations,
            // #818d (record §10 RULING 4 amended, item 6): the reaper hands each close to the `dp-pool-close`
            // threads (`PoolReaperSchedulingConfiguration.poolCloser`); application shutdown still closes in place.
            poolCloser = poolCloser,
            generationPins = generationPins,
            metadataTargets = metadataTargets,
        )

    /**
     * #1236 (datasources.md §5.9) — the rule that no datasource reaches the application's own database or signs in as
     * one of its logins. One instance, read off the connection settings this process really started with: the
     * validator refuses with it at save, the registry refuses with it before each connection.
     */
    @Bean
    fun metadataTargetPolicy(environment: Environment): MetadataTargetPolicy =
        MetadataTargetPolicy.of(
            metadataUrl = environment.getRequiredProperty("spring.datasource.url"),
            logins =
                listOf("spring.datasource.username", "spring.flyway.user")
                    .mapNotNullTo(mutableSetOf()) { key -> environment.getProperty(key)?.ifBlank { null } },
            hostAliases = MetadataHostAliases.parse(environment.getProperty(MetadataHostAliases.CONFIG_KEY)),
        )

    /** #1236 — reports, once per start, each saved datasource [metadataTargetPolicy] now refuses. */
    @Bean
    fun metadataTargetInventory(registry: DatasourceRegistry): MetadataTargetInventory = MetadataTargetInventory(registry)

    /**
     * The `pipeline-contract` port for "what do we know about this datasource" — the same
     * registry, narrowed. Declared explicitly because the two interfaces share a name across two
     * packages and Spring would otherwise have no bean of the contract-side type at all.
     *
     * Supplies BOTH facts the validator asks for (workspaces design §6): the dialect AND the
     * readonly flag, from the same registry lookup — so `pipeline.validation.datasource_readonly`
     * fires at save time on every write-shaped use of a flagged datasource.
     *
     * ## Workspace-scoped, and the workspace is an ARGUMENT (design §5.3; 134)
     *
     * Save-time validation resolves the datasource through the WORKSPACE THE PIPELINE IS
     * SAVED INTO: `getVisibleLive(name, workspaceId)` — owned or granted — so a pipeline in
     * workspace A cannot silently reference a datasource bound to workspace B. The workspace
     * arrives as the port's parameter, threaded from `PipelineValidator.validate(pipeline,
     * workspaceId)`; every save path passes what it already holds — REST the principal's
     * active workspace, an MCP tool the workspace pinned on `McpToolContext`'s principal,
     * promotion receive the batch's target workspace, the D9 seeder the workspace it seeds.
     *
     * Until 134 this adapter read the workspace off `SecurityContextHolder` — the Spring
     * Security thread-local. An MCP tool call runs on the SDK's `boundedElastic` scheduler
     * thread (`McpStatelessServerFeatures.AsyncToolSpecification.fromSync`, `immediateExecution`
     * unset), where that thread-local is EMPTY (measured: REST resolved on
     * `http-nio-…-exec-N` with the key's principal, MCP on `boundedElastic-1` with `auth=null`),
     * so every pipeline saved over MCP validated as "no principal" and could see only
     * owner-less datasources: a customer's own database was `unknown_datasource` over MCP and
     * `201` over REST for the same body. The acceptance run never hit it because the demo
     * datasources are owner-less + granted. A domain port must not depend on which thread it
     * is called on; the executor never did (`ExecuteRequest.workspaceId` →
     * `getVisible(name, ctx.workspaceId)`), which is why execution over MCP worked while save
     * did not. Guard: `McpSaveWorkspaceDatasourceE2eTest`.
     *
     * The scope is non-null (136 §C / T285): every save is workspace-scoped, a promotion
     * included — it saves into the TARGET workspace — so the port has no workspace-less
     * caller and this bean has no owner-less branch; `null` never meant "global" here.
     *
     * ## Live reads, not cached (044 F4)
     *
     * The resolution reads the LIVE row, past the §6.3 metadata cache — the same row
     * the executor's live backstop answers from. A row-level flag flip (manual SQL or a
     * restore, the D10 channel) never crosses the registry save boundary that invalidates the
     * cache, so a cached read here opened a window where saves validated against a stale flag
     * in BOTH directions — the un-flip direction refused VALID saves with a wrong 400 that no
     * layer covered. Live reads cost one indexed PK read per referenced datasource per save;
     * the REST GET hot path keeps the cache.
     */
    @Bean
    fun contractDatasourceRegistry(
        registry: DatasourceRegistry,
        environment: Environment,
    ): ContractDatasourceRegistry =
        ContractDatasourceRegistry { name, workspaceId ->
            // Every save is workspace-scoped, promotion included (136 §C / T285): the
            // visibility read is the grant predicate, and there is no workspace-less branch.
            registry.getVisibleLive(name, workspaceId)?.let {
                DatasourceFacts(
                    it.dialect,
                    it.isReadonly,
                    managedLake =
                        it.dialect == Dialect.LAKE &&
                            environment.getProperty("${LakeProperties.PREFIX}.enabled", Boolean::class.java, false) &&
                            name == environment.getProperty("${LakeProperties.PREFIX}.name", LakeProperties.DEFAULT_NAME),
                )
            }
        }

    @Bean
    fun privateDesignReader(): co.datapipelines.pages.SourceReader = ClosedDesignReader()

    @Bean
    fun designWriter(
        metadataTransactionManager: org.springframework.transaction.PlatformTransactionManager,
        writer: co.datapipelines.typesystem.guard.MetadataWriterGuard,
        jdbc: NamedParameterJdbcTemplate,
        bounds: ReleaseBounds,
        compatibility: DesignCompatibility,
    ): DesignWriter =
        DesignWriter(
            writer,
            org.springframework.transaction.support
                .TransactionTemplate(metadataTransactionManager),
            jdbc.jdbcOperations,
            DesignFleetFence(jdbc.jdbcOperations, bounds.lockWaitSeconds),
            compatibility,
        )

    @Bean
    fun workspaceDeletionGuard(
        metadataTransactionManager: org.springframework.transaction.PlatformTransactionManager,
        writer: co.datapipelines.typesystem.guard.MetadataWriterGuard,
    ): WorkspaceDeletionGuard {
        val transaction =
            org.springframework.transaction.support
                .TransactionTemplate(metadataTransactionManager)
        return WorkspaceDeletionGuard { id, delete ->
            writer.withinOneDeadline {
                transaction.execute {
                    writer.workspaces(listOf(id), WorkspaceErrorCodes.WRITE_BUSY)
                    delete()
                }
            }
        }
    }

    /** #1349 A2: Pages continuity around workspace deactivate, reactivate and delete (no-op until enrolled). */
    @Bean
    fun workspaceLifecycleFence(designWriter: DesignWriter): co.datapipelines.auth.WorkspaceLifecycleFence =
        co.datapipelines.application.pages
            .PagesWorkspaceLifecycleFence(designWriter)

    /** #1349 A2: Pages continuity around the REST and UI datasource grant and revoke (no-op until enrolled). */
    @Bean
    fun datasourceGrantFence(designWriter: DesignWriter): co.datapipelines.datasources.DatasourceGrantFence =
        co.datapipelines.application.pages
            .PagesDatasourceGrantFence(designWriter)

    @Bean
    fun designWorkspaceContent(
        jdbc: NamedParameterJdbcTemplate,
        staging: PromotionStagedVersionRepository,
    ): DesignWorkspaceContent = DesignWorkspaceContent(jdbc.jdbcOperations, staging)

    /**
     * The `workspace.in_use` port (auth's `WorkspaceService.delete`): the non-deleted content
     * counts of a workspace, by kind. Auth cannot query these tables (module-structure §4.2),
     * so the aggregation layer answers — `countAll` for pipelines, the active-page listing
     * without its LIMIT for templates (no count API exists and the templates module's write
     * window is T23-only), the registry's rows filtered to the workspace for bound
     * datasources, and the live schedules (#9). Counts are bounded by what a workspace owns; exact beats a UNION across
     * three modules' private schemas.
     */
    @Bean
    fun workspaceContentCheck(
        designs: DesignWorkspaceContent,
        pipelines: PipelineRepository,
        templates: TemplateRepository,
        datasources: DatasourceRegistry,
        // #9: a live schedule is workspace content — deleting its workspace under it would strand a
        // job that fires into a deleted workspace. Lazy: the scheduler's beans come later.
        schedules: org.springframework.beans.factory.ObjectProvider<co.datapipelines.scheduler.ScheduleService>,
    ): WorkspaceContentCheck =
        WorkspaceContentCheck { workspaceId ->
            buildMap {
                putAll(designs.counts(workspaceId))
                pipelines.countAll(workspaceId).takeIf { it > 0 }?.let { put("pipelines", it) }
                schedules.ifAvailable
                    ?.countLive(workspaceId)
                    ?.takeIf { it > 0 }
                    ?.let { put("schedules", it) }
                templates.list(workspaceId, offset = 0, limit = UNBOUNDED).takeIf { it.isNotEmpty() }?.let { put("templates", it.size) }
                datasources
                    .list()
                    .count { it.ownerWorkspaceId == workspaceId }
                    .takeIf { it > 0 }
                    ?.let { put("datasources", it) }
            }
        }

    private companion object {
        /** No LIMIT — the listing becomes the exact active count (bounded by workspace content). */
        const val UNBOUNDED = Int.MAX_VALUE
    }

    /**
     * The §7A introspector — reads JDBC metadata through the same registry pool (§5.2), except
     * LAKE datasources, whose schema IS the dp-lake registry (089 §C): [lakeTables] supplies
     * the rows and [lakeCache] the 60 s serving cache the registry service invalidates.
     */
    @Bean
    fun schemaIntrospector(
        registry: DatasourceRegistry,
        lakeTables: LakeTableCatalog,
        lakeCache: LakeIntrospectionCache,
    ): SchemaIntrospector = SchemaIntrospector(registry, lakeTables, lakeCache)

    /**
     * The repository-backed [PipelineResolver] composition validation resolves pinned references
     * through (design 2026-08-13-pipeline-node-type §3, D5). The resolution rules live in
     * [repositoryPipelineResolver]; this bean is the assembly.
     */
    @Bean
    fun pipelineResolver(repository: PipelineRepository): PipelineResolver = repositoryPipelineResolver(repository)

    @Bean
    @Suppress("LongParameterList") // one collaborator per rule family; #1288 added the volatile-read scan
    fun pipelineValidator(
        datasources: ContractDatasourceRegistry,
        dryRenderer: TemplateDryRenderer,
        pipelines: PipelineResolver,
        repository: PipelineRepository,
        properties: PipelineProperties,
        orgContext: co.datapipelines.pipeline.OrgContext,
        executor: ExecutorProperties,
        volatileReads: VolatileTemplateReads,
    ): PipelineValidator =
        PipelineValidator(
            datasources,
            dryRenderer,
            pipelines,
            // #723: §12.9 tells a missing pipeline from a missing version by the ENTITY row.
            PipelineNames.of(repository),
            properties.maxCompositionDepth,
            orgContext,
            // 108: §12.8's ceiling on a node's own `settings.timeout_seconds`. The OPERATOR's
            // number reaches save-time validation, so lowering it binds the pipelines already
            // stored at the next save — a ceiling only the executor knew would be a ceiling the
            // author is told about at 3am.
            executor.nodeTimeoutMaxSeconds,
            // 156, #2: the operator's default node WALL-CLOCK deadline, so §12.8's
            // query_timeout_seconds-vs-node-deadline invariant resolves a node's EFFECTIVE
            // deadline the same way the executor does when the node declares none.
            // `NodeSettings.timeoutSeconds` and PipelineValidator's ceiling are both Int
            // (pipeline-contract §4.11); ExecutorConfig's own field is Long (a Duration-like
            // executor-internal quantity) — the conversion happens here, at the one seam.
            executor.nodeTimeoutSeconds.toInt(),
            // 156, #2: the ceiling on `settings.query_timeout_seconds` (pipeline- and node-level).
            executor.nodeQueryTimeoutMaxSeconds,
            volatileReads,
        )

    /** #1288 — the clock, random and sequence reads of a template's pinned closure, for the reuse rule. */
    @Bean
    fun volatileTemplateReads(engines: WorkspaceTemplateEngines): VolatileTemplateReads = VolatileTemplateScan(engines::registryFor)

    /**
     * #1288 — what a result was computed from, for the reuse decision; null whenever the graph is not a released,
     * resolvable and deterministic one.
     */
    @Bean
    fun resultDependencyResolver(
        resolver: PipelineResolver,
        repository: PipelineRepository,
        dryRenderer: TemplateDryRenderer,
        volatileReads: VolatileTemplateReads,
        engines: WorkspaceTemplateEngines,
        datasources: DatasourceRepository,
        properties: PipelineProperties,
    ): ResultDependencyResolver =
        ReleasedResultDependencies(
            ResultReuseGraph(resolver, dryRenderer, volatileReads, properties.maxCompositionDepth),
            resolver,
            repository,
            engines::registryFor,
            datasources,
        )

    /**
     * The per-execution tempdb factory (staging §3), dispatching on the pipeline's
     * `settings.tempdb.engine` (staging §8.5, #795) — see [stagingFactoryFor] for the mapping.
     *
     * The DuckDB bounds are `datapipelines.lake.admission.*`, bound here with [Binder] rather than
     * by injecting `LakeProperties`: that bean exists only while `datapipelines.lake.enabled=true`
     * (`LakeAutoConfiguration`), and a DuckDB staging database needs its bounds with or without a
     * lake. Same prefix, same class, same defaults — so a lake deployment and a lake-less one read
     * one set of numbers.
     */
    @Bean
    fun stagingFactory(
        properties: StagingH2Properties,
        environment: Environment,
    ): StagingFactory =
        stagingFactoryFor(
            properties,
            Binder
                .get(environment)
                .bind(LAKE_ADMISSION_PREFIX, Bindable.of(LakeProperties.Admission::class.java))
                .orElseGet { LakeProperties.Admission() },
            DEFAULT_DUCKDB_SCRATCH_DIR,
        )

    /** Exposed so [PipelineBodies] and the controllers share one repository instance. */
    @Bean
    fun pipelineBodies(repository: PipelineRepository): PipelineBodies = PipelineBodies(repository)

    /**
     * The import acts, extracted from their controllers so the D9 example seeder performs the
     * same import the REST endpoints do (see each service's KDoc). The controllers now take
     * these as collaborators.
     */
    @Bean
    @Suppress("LongParameterList") // #1287 added local result retention policy collaborator
    fun pipelineImportService(
        pipelines: PipelineRepository,
        validator: PipelineValidator,
        orgContext: co.datapipelines.pipeline.OrgContext,
        dryRenderer: TemplateDryRenderer,
        // #517 — the import's metadata transaction and the workspace writer guard it acquires first.
        metadataTransactionManager: org.springframework.transaction.PlatformTransactionManager,
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        // #778 — the lake reference scanner, told of the RELEASED version each import lands (seam ruling 2026-11-02).
        observer: co.datapipelines.pipeline.release.ReleasedVersionObserver,
        // #1287 — local result retention policy evaluated before persistence on import and promotion receipt.
        resultRetentionPolicy: co.datapipelines.executor.ResultRetentionPolicy,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): PipelineImportService =
        PipelineImportService(
            pipelines = pipelines,
            validator = validator,
            // 072 §0.5: the RECEIVER's org tier and its template bodies, so an imported body that
            // reads an `org_*` key this deployment does not define is refused here rather than
            // producing plausible wrong numbers on its first run.
            orgContext = orgContext,
            templates = dryRenderer,
            transactions =
                org.springframework.transaction.support
                    .TransactionTemplate(metadataTransactionManager),
            guard = guard,
            observer = observer,
            resultRetentionPolicy = resultRetentionPolicy,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )

    @Bean
    fun templateImportService(
        templates: TemplateRepository,
        validator: TemplateValidator,
        // 7e — the lenient half of the §2.3 citation rule and the rows the kept ids land in
        // (owner ruling 2026-09-25: an import keeps what resolves here, drops the rest).
        citableFacts: co.datapipelines.templates.CitableFacts,
        citations: co.datapipelines.templates.TemplateImplementsRepository,
        // #517 — one guarded metadata transaction per entry.
        metadataTransactionManager: org.springframework.transaction.PlatformTransactionManager,
        guard: co.datapipelines.pipeline.release.ReleaseMutationGuard,
        stagedReservation: ObjectProvider<StagedVersionReservation>,
    ): TemplateImportService =
        TemplateImportService(
            templates,
            validator,
            citableFacts,
            citations,
            transactions =
                org.springframework.transaction.support
                    .TransactionTemplate(metadataTransactionManager),
            guard = guard,
            stagedReservation = stagedReservation.getIfAvailable { StagedVersionReservation.NONE },
        )
}

/** Where `datapipelines.lake.admission.*` lives; the staging bounds are read from it. */
internal const val LAKE_ADMISSION_PREFIX = "${LakeProperties.PREFIX}.admission"

/**
 * The DuckDB staging scratch directory: `java.io.tmpdir/dp-staging`. P1 binds no key of its own
 * (brief #795, stamped); an operator moves it by moving the JVM's temp directory.
 */
internal val DEFAULT_DUCKDB_SCRATCH_DIR: Path =
    Path.of(System.getProperty("java.io.tmpdir"), "dp-staging").toAbsolutePath()

/**
 * The tempdb factory's mapping from bound configuration (staging §3, §8.5) — a function apart
 * from the `@Bean` so the wiring tests drive it with bound values (an overload of the bean
 * method's name would be a second factory-method candidate to Spring).
 *
 * - **H2** is built exactly as before #795: every [StagingH2Properties] field copied into the
 *   staging module's own [H2StagingProperties]. The per-pipeline `max_memory_mb` override is applied
 *   by the executor, clamped to `max-memory-mb` (configuration.md §3.3). `maxConnections` (146 /
 *   #118) travels here too — this hand-written copy is the hop a new knob silently misses, which
 *   `StagingH2WiringTest` guards.
 * - **DuckDB** takes its bounds from [admission] — `staging-memory-limit` (the engine's locked
 *   `memory_limit`), `staging-expansion-factor` and the `scratch-bytes` aggregate one
 *   [co.datapipelines.staging.ScratchBudget] shares — and the engine-neutral knobs (batch sizes,
 *   query timeout, connection cap) from `datapipelines.staging.h2.*`, so no DuckDB-only key exists.
 *   Threads are [DuckDbStagingProperties.boundedThreads]. `StagingDuckDbWiringTest` guards the copy.
 *
 * Where the `max_memory_mb` clamp lands for DuckDB: the executor clamps the declared value to
 * `max-memory-mb` and compares it with the measured `duckdb_memory()` sum after each staging
 * operation, as on H2; the engine's `memory_limit` (`staging-memory-limit`) is locked before any
 * author SQL runs, so no pipeline value can raise it (staging §8.5).
 */
internal fun stagingFactoryFor(
    h2: StagingH2Properties,
    admission: LakeProperties.Admission,
    scratchDir: Path,
): EngineDispatchingStagingFactory =
    EngineDispatchingStagingFactory(
        h2 =
            H2StagingFactory(
                H2StagingProperties(
                    mode = h2.mode,
                    maxMemoryMb = h2.maxMemoryMb,
                    insertBatchSize = h2.insertBatchSize,
                    resultBatchSize = h2.resultBatchSize,
                    queryTimeoutSeconds = h2.queryTimeoutSeconds,
                    maxConnections = h2.maxConnections,
                ),
            ),
        duckDb =
            DuckDbStagingFactory(
                DuckDbStagingProperties(
                    scratchDir = scratchDir,
                    memoryLimitBytes = admission.stagingMemoryLimit.toBytes(),
                    expansionFactor = admission.stagingExpansionFactor,
                    scratchCapacityBytes = admission.scratchBytes.toBytes(),
                    threads = DuckDbStagingProperties.boundedThreads(),
                    insertBatchSize = h2.insertBatchSize,
                    resultBatchSize = h2.resultBatchSize,
                    queryTimeoutSeconds = h2.queryTimeoutSeconds,
                    maxConnections = h2.maxConnections,
                ),
            ),
    )

/**
 * [KeyProviderConfig] over Spring's [Environment] — the aggregation layer supplying the
 * configuration port `datasources` declares, exactly as it supplies `DatasourceReferences`.
 *
 * The map flavour goes through [Binder] rather than [Environment.getProperty] because a map's
 * ENTRIES cannot be enumerated through a property lookup, and `datapipelines.db.encryption-keys`
 * is a map whose keys the operator chooses.
 */
private class SpringKeyProviderConfig(
    private val environment: Environment,
) : KeyProviderConfig {
    override fun string(key: String): String? = environment.getProperty(key)

    override fun map(key: String): Map<String, String> =
        Binder
            .get(environment)
            .bind(key, Bindable.mapOf(String::class.java, String::class.java))
            .orElseGet { emptyMap() }
}
