package co.datapipelines.web.pipelines

import co.datapipelines.application.pages.DesignCommands
import co.datapipelines.application.pages.DesignReleaseEntry
import co.datapipelines.application.pages.PageReleaseService
import co.datapipelines.application.pages.ShapeReleaseService
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignHead
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignTransition
import co.datapipelines.pages.ExpectedDesign
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.release.PromotionProductionWiring
import co.datapipelines.web.release.PromotionProductionWiring.withExtension
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.io.File
import java.util.ServiceLoader
import java.util.UUID

/**
 * Stage-3 completeness guard (#1290 P01a D1, `GUARDS[":modules:web"]` in `scripts/pregate-plan-lib.sh`): every versioned or
 * graph-registered object type found in the repository's own sources ([PromotionCompletenessScanner]) has a declared state,
 * and every declared state has a source. The registries compared are the ones the application's own configurations assemble
 * ([PromotionProductionWiring]); the discovery consults none of them.
 *
 * States: active `PORTABLE` (the eight System families), `LOCAL_ONLY` (schedule and datasource), and an evidenced
 * `DEFERRED_PORTABLE` whose evidence must still be true ([DEFERRED_PORTABLE]).
 */
class PromotionFamilyCompletenessTest {
    private val assembled: Pair<PromotableFamilyRegistry, FamilyRegistry> by lazy {
        lateinit var beans: Pair<PromotableFamilyRegistry, FamilyRegistry>
        PromotionProductionWiring.context().run { context ->
            context.startupFailure.shouldBeNull()
            beans = context.getBean(PromotableFamilyRegistry::class.java) to context.getBean(FamilyRegistry::class.java)
        }
        beans
    }
    private val registry get() = assembled.first

    @Test
    fun `every versioned, released or graph-registered type in the repository has a declared state`() {
        val discovered = PromotionCompletenessScanner(SOURCES).scan()

        // Floors, so a scan that stopped reading cannot pass as a repository with nothing in it.
        discovered.tables.size shouldBeGreaterThanOrEqual 60
        discovered.docRows.keys shouldBe discovered.tables.keys
        discovered.tables.values.count { it.versionColumn != null } shouldBeGreaterThanOrEqual 14
        discovered.releaseSources.size shouldBeGreaterThanOrEqual 20
        discovered.releaseSources.keys shouldContainAll listOf("LakeDefinitionService", "PipelineReleaseService", "EndpointReleaseSteps")
        discovered.graph.beans.values shouldContainExactlyInAnyOrder
            (PORTABLE + FamilyKey.SCHEDULE + FamilyKey.DATASOURCE).map { it.wire }

        val problems = problems()
        withClue(problems.joinToString("\n")) { problems.shouldBeEmpty() }

        registry.portableKeys shouldContainExactly PORTABLE
        registry.portable.map { it.descriptor.rank } shouldContainExactly ((1..6).toList() + listOf(8, 9))
        registry.localOnlyKeys shouldBe setOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE)
    }

    @Test
    fun `every family of the test module is offered by ServiceLoader and starts with the application`() {
        val discovered = PromotionCompletenessScanner(SOURCES).scan().testModuleFamilies
        val loaded = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        discovered.shouldNotBeEmpty()
        loaded.shouldNotBeEmpty()

        loaded.fold(PromotionProductionWiring.context()) { runner, spi -> runner.withExtension(spi) }.run { context ->
            context.startupFailure.shouldBeNull()
            val extended = context.getBean(PromotableFamilyRegistry::class.java)
            extended.portableKeys.size shouldBe PORTABLE.size + loaded.size
            extended.portableKeys.size shouldBe 9
            val expected = PORTABLE.take(6) + FamilyKey("composite_rule") + PORTABLE.drop(6)
            extended.portableKeys shouldContainExactly expected
            extended.rankOf(FamilyKey("composite_rule")) shouldBe 7
            extended.portable.map { it.descriptor.rank } shouldContainExactly (1..9).toList()
            fixtureProblems(discovered, loaded, extended).shouldBeEmpty()

            // Plant 3 — a service file that lost its line, and a family class that never had one.
            fixtureProblems(discovered, emptyList(), extended) shouldHaveProblem "has no PromotableExtensionTestSpi service"
            val planted =
                SOURCES.with(
                    "${RepositorySources.TEST_FAMILY_MODULE}src/main/kotlin/Rogue.kt",
                    "class RogueFamily(private val inner: CompositeRuleFamily) : PromotableFamily<String> by inner",
                )
            fixtureProblems(PromotionCompletenessScanner(planted).scan().testModuleFamilies, loaded, extended) shouldHaveProblem
                "test family 'RogueFamily'"
            fixtureProblems(emptySet(), loaded, extended) shouldHaveProblem "declares no PromotableFamily"
        }
    }

    @Test
    fun `an unclassified graph registration is reported however it is written`() {
        val literal = """FamilyDescriptor(key = FamilyKey("rogue_widget"), rootSelectors = roots, provider = provider)"""
        val bean = "@Configuration class Rogue { @Bean fun rogue(): FamilyDescriptor<*> = $literal }"
        problems(plant("Rogue.kt", bean)) shouldHaveProblem "graph registration 'rogue_widget' is in no assembled FamilyRegistry"
        problems(plant("Rogue.kt", "object Rogue { fun build() = $literal }")) shouldHaveProblem "graph registration 'rogue_widget'"
        problems(plant("Rogue.kt", "object Rogue { val KEY = FamilyKey(\"rogue_widget\")\n fun build() = FamilyDescriptor(KEY, roots) }"))
            .shouldHaveProblem("graph registration 'rogue_widget'")
        problems(plant("Rogue.kt", "class Rogue { fun build(k: FamilyKey) = FamilyDescriptor(k, roots) }"))
            .shouldHaveProblem("unresolvable key 'k'")
        problems(plant("Rogue.kt", "class Rogue { @Bean fun rogue(x: Maker): FamilyDescriptor<*> = x.make() }"))
            .shouldHaveProblem("graph descriptor bean 'rogue'")
        // The same words in a comment or a string register nothing.
        problems(plant("Rogue.kt", "/* $bean */ class Quiet { val text = \"\"\"$literal\"\"\" }")).shouldBeEmpty()

        val endpoints = "modules/web/src/main/kotlin/co/datapipelines/web/config/EndpointsConfiguration.kt"
        problems(SOURCES.without(endpoints)) shouldHaveProblem "holds 'api_endpoint', which no production bean registers"
    }

    @Test
    fun `an unclassified release lifecycle is reported for a participant, a provider and a service`() {
        val service = "class WidgetService { fun release(workspaceId: UUID, widgetId: UUID): Widget = store.release(widgetId) }"
        problems(plant("WidgetService.kt", service)) shouldHaveProblem "release lifecycle source 'WidgetService'"
        problems(plant("W.kt", "class WidgetSteps { fun prepare(id: UUID, actor: UUID) = Unit }")) shouldHaveProblem "'WidgetSteps'"
        problems(plant("W.kt", "class WidgetParticipant(\n  private val a: A,\n) : ReleaseRoot {\n}")) shouldHaveProblem
            "'WidgetParticipant'"
        problems(plant("W.kt", "class WidgetGraph : DependencyProvider<Widget>, CeilingBound")) shouldHaveProblem "'WidgetGraph'"
        // A lease, a lock or a client is released too; nobody authored it.
        problems(plant("W.kt", "class WidgetLease { fun release(operationId: UUID) = Unit }")).shouldBeEmpty()
        problems(plant("W.kt", "// $service")).shouldBeEmpty()

        val stale =
            CLASSIFICATIONS.copy(
                releaseSources =
                    RELEASE_SOURCES + ("GoneService" to ReleaseSourceClassification(FamilyKey.PIPELINE)),
            )
        problems(classifications = stale) shouldHaveProblem "classification 'GoneService' matches no class"
    }

    @Test
    fun `an unclassified version table is reported in any schema and any db directory`() {
        val ddl = "CREATE TABLE rogue_versions (widget_id UUID, version INT NOT NULL, PRIMARY KEY (widget_id, version));"
        problems(plantSql("migration/V999__rogue.sql", ddl)) shouldHaveProblem "version table 'rogue_versions'"
        problems(plantSql("business-auth/V99__rogue.sql", ddl.replace("rogue_versions", "business_auth.rogue_role_versions")))
            .shouldHaveProblem("version table 'business_auth.rogue_role_versions'")
        // An ALTER makes a version table of one that was none: environment-local `users`, then with a release state.
        val evolved = "ALTER TABLE users ADD COLUMN version INT, ADD COLUMN state TEXT CHECK (state IN ('DRAFT', 'RELEASED'));"
        problems(plantSql("migration/V999__late.sql", evolved)) shouldHaveProblem "authored version table 'users'"
        problems(plantSql("migration/V999__rogue.sql", "-- $ddl\n/* $ddl */")).shouldBeEmpty()

        val authored = "CREATE TABLE role_versions (id UUID, version INT, status TEXT CHECK (status IN ('DRAFT', 'RELEASED')));"
        val local = documented("role_versions", "environment-local")
        val planted = plantSql("migration/V999__roles.sql", authored, local)
        problems(planted) shouldHaveProblem "authored version table 'role_versions'"
        val declared =
            CLASSIFICATIONS.copy(
                localTables = LOCAL_ONLY_METADATA_TABLES + LocalOnlyTableDeclaration("Role", "role_versions", "roles stay local"),
            )
        problems(planted, declared).shouldBeEmpty()
        problems(classifications = declared) shouldHaveProblem "stale LOCAL_ONLY table 'role_versions'"
        problems(plantSql("migration/V999__roles.sql", authored, documented("role_versions", "promotable"))) shouldHaveProblem
            "has no PORTABLE, LOCAL_ONLY or DEFERRED_PORTABLE declaration"
        val sidecar = documented("role_versions", "promotable", "— (follows `nowhere_versions`)")
        problems(plantSql("migration/V999__roles.sql", authored, sidecar)) shouldHaveProblem "follows 'nowhere_versions'"
    }

    @Test
    fun `the P9 deferral is required, and each piece of its evidence is checked`() {
        val omitted = problems(classifications = CLASSIFICATIONS.copy(deferred = emptyList()))
        omitted shouldHaveProblem "version table 'lake_table_definition_versions' (resource=LakeTableDefinition"
        omitted shouldHaveProblem "release lifecycle source 'LakeDefinitionService'"

        val entry = DEFERRED_PORTABLE.single { it.familyKey == LAKE }
        val mention = "-- CREATE TABLE ${entry.versionTable} (table_id UUID, version INT);\nSELECT '${entry.versionTable}';"
        problems(SOURCES.with(entry.migrationPath, mention)) shouldHaveProblem "has no CREATE TABLE ${entry.versionTable}"
        deferral(entry.copy(migrationPath = "${RepositorySources.DB_RESOURCES}/migration/V999__missing.sql")) shouldHaveProblem
            "has no CREATE TABLE"

        deferral(entry.copy(releaseSourcePath = "modules/lake/src/main/kotlin/Missing.kt")) shouldHaveProblem
            "declares no class with an authored release"
        val commented = "// class LakeDefinitionService { fun release(tableId: UUID, actor: UUID) }\nclass LakeDefinitionService"
        problems(SOURCES.with(entry.releaseSourcePath, commented)) shouldHaveProblem "declares no class with an authored release"

        deferral(entry.copy(metadataDocAnchor = "| `lake_table_definition_versions` | derived |")) shouldHaveProblem "§5A has no promotable"
        deferral(entry.copy(owningPackage = "P12")) shouldHaveProblem "row naming P12"
        val undocumented =
            SOURCES.metadataDoc
                .lineSequence()
                .filterNot { it.startsWith("| `${entry.versionTable}` |") }
                .joinToString("\n")
        problems(SOURCES.with(RepositorySources.METADATA_DOC, undocumented)) shouldHaveProblem "§5A has no promotable"
    }

    @Test
    fun `a deferral whose family is already registered is stale`() {
        val spi = ServiceLoader.load(PromotableExtensionTestSpi::class.java).single()
        val claimed = DEFERRED_PORTABLE.single { it.familyKey == LAKE }.copy(familyKey = spi.declaration().key)
        PromotionProductionWiring.context().withExtension(spi).run { context ->
            val problems =
                PromotionCompletenessReconciler(
                    SOURCES,
                    context.getBean(PromotableFamilyRegistry::class.java),
                    context.getBean(FamilyRegistry::class.java),
                    CLASSIFICATIONS.copy(
                        deferred = DEFERRED_PORTABLE.map { if (it.familyKey == LAKE) claimed else it },
                    ),
                ).problems()
            problems shouldHaveProblem
                "stale deferral: 'LakeTableDefinition' (${claimed.familyKey}) is registered in PromotableFamilyRegistry"
            problems shouldHaveProblem "stale deferral: 'LakeTableDefinition' (${claimed.familyKey}) is registered in FamilyRegistry"
        }
    }

    @Test
    fun `managed lake boundary keeps lake_table_definition unregistered and preserves separate reference-scan path`() {
        registry[LAKE].shouldBeNull()
        assembled.second[LAKE].shouldBeNull()
        shouldThrow<IllegalArgumentException> { registry.requirePortable(LAKE) }.message shouldContain "unregistered family"
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey.PIPELINE, LAKE) }
            .message shouldContain "not a registered family"

        val target =
            PromotionIdentities.fromProjection(
                deployment = "uat",
                authoringEnabled = false,
                workspace = "acme",
                datasources = emptyList(),
                byFamily = emptyMap(),
                supportedFamilies = registry.portableKeys.toSet(),
            )
        val input =
            PromotionPlanner.Input(
                workspaceId = UUID.randomUUID(),
                lensed = false,
                selection = mapOf(LAKE to listOf("ns.tbl")),
                rows = emptyMap(),
                projection = emptyMap(),
                target = target,
                source = mockk(relaxed = true),
                deadline = Deadline.none(),
            )
        val planner = PromotionPlanner(maxPlanVersions = 100, planDeadlineSeconds = 30, registry = registry)
        shouldThrow<ApiException> { planner.plan(input) }.message shouldContain "lake_table_definition"

        // The separate lake reference-scan path (#778/#791/#792) is its own and stays.
        val names = SOURCES.kotlin.values.flatMap { file -> file.types.map { it.name } }
        names shouldContainAll listOf("LakePromotionCheck", "PromotionLakeReferences", "PromotionLakeTablesQuestion")
    }

    @Test
    fun `business P02 deferrals and local-only custom roles are enforced and refused from promotion export`() {
        val businessKeys = listOf(BUSINESS_PERMISSION, BUSINESS_STANDARD_ROLE, BUSINESS_POLICY, BUSINESS_CUSTOM_ROLE)
        val planner = PromotionPlanner(maxPlanVersions = 100, planDeadlineSeconds = 30, registry = registry)
        val target =
            PromotionIdentities.fromProjection(
                deployment = "uat",
                authoringEnabled = false,
                workspace = "acme",
                datasources = emptyList(),
                byFamily = emptyMap(),
                supportedFamilies = registry.portableKeys.toSet(),
            )
        businessKeys.forEach { key ->
            registry[key].shouldBeNull()
            assembled.second[key].shouldBeNull()
            val input =
                PromotionPlanner.Input(
                    workspaceId = UUID.randomUUID(),
                    lensed = false,
                    selection = mapOf(key to listOf("item.one")),
                    rows = emptyMap(),
                    projection = emptyMap(),
                    target = target,
                    source = mockk(relaxed = true),
                    deadline = Deadline.none(),
                )
            shouldThrow<ApiException> { planner.plan(input) }.message shouldContain key.wire
        }
        val missingBusinessDeferred =
            problems(classifications = CLASSIFICATIONS.copy(deferred = DEFERRED_PORTABLE.filter { it.familyKey == LAKE }))
        missingBusinessDeferred shouldHaveProblem "business_auth.permission_versions"
        missingBusinessDeferred shouldHaveProblem "business_auth.standard_role_versions"
        missingBusinessDeferred shouldHaveProblem "business_auth.policy_versions"
        missingBusinessDeferred shouldHaveProblem "BusinessDefinitionService"

        val missingLocalCustom = problems(classifications = CLASSIFICATIONS.copy(localTables = emptyList()))
        missingLocalCustom shouldHaveProblem "business_auth.custom_role_versions"
    }

    @Test
    fun `each portable family requires each of its release kinds independently`() {
        val cascade = PORTABLE.filter { ReleaseFamily.fromWireOrNull(it.wire) != null }
        cascade.size shouldBe 6
        cascade.map { it.wire } shouldContainExactlyInAnyOrder ReleaseFamily.entries.map { it.wire }
        val designs = PORTABLE - cascade.toSet()
        designs shouldContainExactlyInAnyOrder listOf(FamilyKey("shape"), FamilyKey("page"))
        val sources = PromotionCompletenessScanner(SOURCES).scan().releaseSources
        for (family in PORTABLE) {
            val required =
                if (family in cascade) ReleaseSource.Kind.entries else listOf(ReleaseSource.Kind.PROVIDER, ReleaseSource.Kind.SERVICE)
            for (kind in required) {
                withClue("'$family' without its $kind sources") {
                    val withheld = RELEASE_SOURCES.filter { (name, entry) -> entry.family == family && sources[name]?.kind == kind }.keys
                    withheld.shouldNotBeEmpty()
                    val findings = problems(classifications = CLASSIFICATIONS.copy(releaseSources = RELEASE_SOURCES - withheld))
                    findings.filter { "has no release" in it } shouldBe
                        listOf("active PORTABLE family '$family' has no release $kind in production sources")
                }
            }
        }
        for (family in designs) {
            val planted = plant("Rogue.kt", "class Rogue : ReleaseParticipant")
            val extra = RELEASE_SOURCES + serves(family, "Rogue")
            problems(planted, CLASSIFICATIONS.copy(releaseSources = extra)) shouldHaveProblem
                "family '$family' is outside the release cascade and declares a release PARTICIPANT"
        }
    }

    @OptIn(DesignReleaseEntry::class)
    @Test
    fun `each design declares its assembled provider and its own release service`() {
        val sources = PromotionCompletenessScanner(SOURCES).scan().releaseSources
        val commands = mockk<DesignCommands>()
        val workspace = UUID.randomUUID()
        val id = UUID.randomUUID()
        val expected = ExpectedDesign(1, "digest", 1L)
        val actor = UUID.randomUUID()
        every { commands.release(any(), expected, actor) } answers { DesignHead(firstArg(), "test", 2L, 1) }
        for (kind in listOf(DesignKind.SHAPE, DesignKind.PAGE)) {
            val key = FamilyKey(kind.name.lowercase())
            withClue("'$key'") {
                val result =
                    when (kind) {
                        DesignKind.PAGE -> PageReleaseService(commands).release(workspace, id, expected, actor)
                        DesignKind.SHAPE -> ShapeReleaseService(commands).release(workspace, id, expected, actor)
                    }
                result.address shouldBe DesignAddress(workspace, kind, id)
                val provider = requireNotNull(assembled.second[key]).provider.javaClass.simpleName
                val service =
                    if (kind ==
                        DesignKind.PAGE
                    ) {
                        PageReleaseService::class.java.simpleName
                    } else {
                        ShapeReleaseService::class.java.simpleName
                    }
                sources[provider]?.kind shouldBe ReleaseSource.Kind.PROVIDER
                sources[service]?.kind shouldBe ReleaseSource.Kind.SERVICE
                RELEASE_SOURCES.filterValues { it.family == key }.keys shouldBe setOf(provider, service)
            }
        }
        val guarded = DesignCommands(mockk(), mockk(), mockk(), true, mockk())
        shouldThrow<IllegalArgumentException> {
            guarded.change(DesignAddress(workspace, DesignKind.PAGE, id), expected, DesignTransition.RELEASE, actor)
        }
    }

    @Test
    fun `each design has its own permanent version table and reserved production rank`() {
        for ((key, rank) in listOf(FamilyKey("shape") to 8, FamilyKey("page") to 9)) {
            val lost = CLASSIFICATIONS.copy(versionTables = ACTIVE_PRODUCTION_VERSION_TABLES - key)
            problems(classifications = lost) shouldHaveProblem "authored version table '${key.wire}_versions'"
            registry.rankOf(key) shouldBe rank
            val collision = BuiltInPromotableFamilies.ALL.map { if (it.key == key) it.copy(rank = 1) else it }
            shouldThrow<IllegalArgumentException> {
                PromotableFamilyRegistry.assemble(collision, registry.families())
            }.message shouldContain "duplicate family rank 1"
        }
    }

    @Test
    fun `falsification guards catch invalid registry contracts`() {
        val spi = ServiceLoader.load(PromotableExtensionTestSpi::class.java).single()
        val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(InMemoryExtensionBridge(spi.declaration().key)))
        val declared = BuiltInPromotableFamilies.ALL
        val providers = registry.families()

        fun refusal(
            declarations: List<PromotableFamilyDescriptor>,
            count: Int = providers.size,
        ) = shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(
                declarations,
                providers.take(count) + family,
            )
        }.message

        refusal(declared + BuiltInPromotableFamilies.TEMPLATE) shouldContain "duplicate family declaration"
        refusal(declared + spi.declaration(), count = 1) shouldContain "declared family missing provider"
        refusal(declared + spi.declaration().copy(rank = 3)) shouldContain "duplicate family rank 3"
        refusal(declared + spi.declaration().copy(supportedPinTargets = emptySet())) shouldContain "disagrees with its declaration"
        val astray = spi.declaration().copy(supportedPinTargets = setOf(FamilyKey("unregistered_target")))
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declared + astray, providers + redeclared(family, astray))
        }.message shouldContain "unregistered pin target"
        shouldThrow<IllegalArgumentException> { spi.declaration().copy(supportedFormatVersions = setOf(0)) }
            .message shouldContain "format versions must be positive"
    }

    private fun <T : Any> redeclared(
        family: PromotableFamily<T>,
        declaration: PromotableFamilyDescriptor,
    ): PromotableFamily<T> =
        object : PromotableFamily<T> by family {
            override val descriptor = declaration
        }

    private fun PromotableFamilyRegistry.families() = keys.map { checkNotNull(this[it]) }

    private fun problems(
        sources: RepositorySources = SOURCES,
        classifications: CompletenessClassifications = CLASSIFICATIONS,
    ): List<String> = PromotionCompletenessReconciler(sources, registry, assembled.second, classifications).problems()

    private fun deferral(entry: DeferredPortableDeclaration) =
        problems(
            classifications =
                CLASSIFICATIONS.copy(
                    deferred = DEFERRED_PORTABLE.map { if (it.versionTable == entry.versionTable) entry else it },
                ),
        )

    private fun plant(
        name: String,
        text: String,
    ) = SOURCES.with("modules/web/src/main/kotlin/co/datapipelines/web/$name", text)

    private fun plantSql(
        name: String,
        sql: String,
        doc: String = SOURCES.metadataDoc,
    ) = SOURCES.with("${RepositorySources.DB_RESOURCES}/$name", sql).with(RepositorySources.METADATA_DOC, doc)

    private fun documented(
        table: String,
        classification: String,
        series: String = "`version`",
    ): String =
        SOURCES.metadataDoc.replace("\n| `pipelines` |", "\n| `$table` | $classification | Role | $series | — | planted |\n| `pipelines` |")

    private fun fixtureProblems(
        discovered: Set<String>,
        loaded: List<PromotableExtensionTestSpi>,
        extended: PromotableFamilyRegistry,
    ) = PromotionCompletenessReconciler.fixtureProblems(
        discovered,
        loaded.map { spi ->
            val bridge = InMemoryExtensionBridge(spi.declaration().key)
            spi to spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge))::class.simpleName.orEmpty()
        },
        extended,
    )

    private infix fun List<String>.shouldHaveProblem(text: String) =
        withClue("expected a problem containing '$text' in $this") { any { text in it } shouldBe true }

    private infix fun Collection<String>.shouldContainAll(expected: List<String>) = (expected - toSet()).shouldBeEmpty()

    companion object {
        private val LAKE = FamilyKey("lake_table_definition")
        private val BUSINESS_PERMISSION = FamilyKey("business_permission")
        private val BUSINESS_STANDARD_ROLE = FamilyKey("business_standard_role")
        private val BUSINESS_POLICY = FamilyKey("business_policy")
        private val BUSINESS_CUSTOM_ROLE = FamilyKey("business_custom_role")
        private val PORTABLE =
            listOf(
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.PIPELINE,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
                FamilyKey("shape"),
                FamilyKey("page"),
            )

        /** Read once: the sources do not change while the tests run. */
        private val SOURCES: RepositorySources by lazy { RepositorySources.load(repoRoot()) }

        /** Active System portable families mapped to their persisted authored version tables. */
        internal val ACTIVE_PRODUCTION_VERSION_TABLES: Map<FamilyKey, String> =
            linkedMapOf(
                FamilyKey.TEMPLATE to "template_versions",
                FamilyKey.PARAMETER_SET to "parameter_set_versions",
                FamilyKey.PIPELINE to "pipeline_versions",
                FamilyKey.VISUALIZATION to "visualization_versions",
                FamilyKey.DASHBOARD to "dashboard_versions",
                FamilyKey.API_ENDPOINT to "published_endpoint_versions",
                FamilyKey("shape") to "shape_versions",
                FamilyKey("page") to "page_versions",
            )

        /**
         * Future-portable definitions owned by later packages (D1). `#1292` adds the Business definitions staged for `P02`
         * under their schema-qualified table names; `#1297` removes those when their ranks activate.
         */
        internal val DEFERRED_PORTABLE: List<DeferredPortableDeclaration> =
            listOf(
                DeferredPortableDeclaration(
                    resourceName = "LakeTableDefinition",
                    familyKey = LAKE,
                    versionTable = "lake_table_definition_versions",
                    owningPackage = "P9",
                    migrationPath = "modules/app/src/main/resources/db/migration/V54__lake_definitions.sql",
                    releaseSourcePath = "modules/lake/src/main/kotlin/co/datapipelines/lake/definitions/LakeDefinitionService.kt",
                    metadataDocAnchor = "| `lake_table_definition_versions` | promotable | LakeTableDefinition |",
                ),
                DeferredPortableDeclaration(
                    resourceName = "BusinessPermission",
                    familyKey = BUSINESS_PERMISSION,
                    versionTable = "business_auth.permission_versions",
                    owningPackage = "P02",
                    migrationPath = "modules/app/src/main/resources/db/business-auth/V1__business_metadata.sql",
                    releaseSourcePath =
                        "modules/application/src/main/kotlin/co/datapipelines/application/business/BusinessDefinitionService.kt",
                    metadataDocAnchor = "| `business_auth.permission_versions` | promotable | BusinessPermission |",
                ),
                DeferredPortableDeclaration(
                    resourceName = "BusinessStandardRole",
                    familyKey = BUSINESS_STANDARD_ROLE,
                    versionTable = "business_auth.standard_role_versions",
                    owningPackage = "P02",
                    migrationPath = "modules/app/src/main/resources/db/business-auth/V1__business_metadata.sql",
                    releaseSourcePath =
                        "modules/application/src/main/kotlin/co/datapipelines/application/business/BusinessDefinitionService.kt",
                    metadataDocAnchor = "| `business_auth.standard_role_versions` | promotable | BusinessStandardRole |",
                ),
                DeferredPortableDeclaration(
                    resourceName = "BusinessPolicy",
                    familyKey = BUSINESS_POLICY,
                    versionTable = "business_auth.policy_versions",
                    owningPackage = "P02",
                    migrationPath = "modules/app/src/main/resources/db/business-auth/V1__business_metadata.sql",
                    releaseSourcePath =
                        "modules/application/src/main/kotlin/co/datapipelines/application/business/BusinessDefinitionService.kt",
                    metadataDocAnchor = "| `business_auth.policy_versions` | promotable | BusinessPolicy |",
                ),
            )

        /** Authored version tables that never leave their deployment; `#1292` adds `business_auth.custom_role_versions`. */
        internal val LOCAL_ONLY_METADATA_TABLES: List<LocalOnlyTableDeclaration> =
            listOf(
                LocalOnlyTableDeclaration(
                    resourceName = "BusinessCustomRole",
                    versionTable = "business_auth.custom_role_versions",
                    reason = "Custom role definitions stay local to one deployment and never promote (#1292)",
                ),
            )

        private fun serves(
            family: FamilyKey,
            vararg classes: String,
        ) = classes.associateWith { ReleaseSourceClassification(family) }

        private fun everyFamily(
            name: String,
            reason: String,
        ) = mapOf(name to ReleaseSourceClassification(null, reason))

        /** What each class the scan recognises as releasing, or reading a release of, an authored object serves. */
        private val RELEASE_SOURCES: Map<String, ReleaseSourceClassification> =
            serves(FamilyKey("shape"), "ShapeDependencyProvider", "ShapeReleaseService") +
                serves(FamilyKey("page"), "PageDependencyProvider", "PageReleaseService") +
                serves(
                    FamilyKey.TEMPLATE,
                    "TemplateReleaseParticipant",
                    "TemplateReleaseProvider",
                    "TemplateReleaseService",
                    "TemplateDependencySource",
                ) +
                serves(FamilyKey.PARAMETER_SET, "ParameterSetReleaseParticipant", "ParameterSetReleaseProvider", "ParameterSetService") +
                serves(
                    FamilyKey.PIPELINE,
                    "PipelineReleaseParticipant",
                    "PipelineReleaseProvider",
                    "PipelineReleaseService",
                    "PipelineService",
                    "PipelineDependencySource",
                ) +
                serves(
                    FamilyKey.VISUALIZATION,
                    "VisualizationReleaseParticipant",
                    "VisualizationReleaseProvider",
                    "VisualizationService",
                ) +
                serves(FamilyKey.DASHBOARD, "DashboardReleaseParticipant", "DashboardReleaseProvider", "DashboardService") +
                serves(
                    FamilyKey.API_ENDPOINT,
                    "EndpointReleaseParticipant",
                    "EndpointReleaseSteps",
                    "EndpointDependencySource",
                    "PublishedEndpointVersionRepository",
                ) +
                serves(FamilyKey.SCHEDULE, "ScheduleDependencyProvider") +
                serves(FamilyKey.DATASOURCE, "DatasourceDependencyProvider") +
                everyFamily("DesignCommands", "the locked command both design release services call") +
                everyFamily("ReleaseCoordinator", "runs the registered participants of whichever family is released") +
                everyFamily("ReleaseSourceProvider", "adapts any family's dependency source to the graph") +
                everyFamily("ReleaseReferences", "narrows any family's provider to its release references for a restore")

        internal val CLASSIFICATIONS =
            CompletenessClassifications(ACTIVE_PRODUCTION_VERSION_TABLES, RELEASE_SOURCES, DEFERRED_PORTABLE, LOCAL_ONLY_METADATA_TABLES)

        private fun repoRoot(): File =
            generateSequence(File(System.getProperty("user.dir")).absoluteFile) { it.parentFile }
                .first { File(it, "settings.gradle.kts").exists() }
    }
}
