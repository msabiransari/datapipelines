package co.datapipelines.web.pipelines

import co.datapipelines.application.dependencies.ReleaseDependencyFamilies
import co.datapipelines.application.dependencies.StatementCeiling
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.dependencies.Capabilities
import co.datapipelines.dependencies.Deadline
import co.datapipelines.dependencies.FamilyDescriptor
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.GroupingPolicy
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.TransferClassification
import co.datapipelines.pipeline.release.DependencySource
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.io.File
import java.util.ServiceLoader
import java.util.UUID

/**
 * Stage-3 completeness guard (P01a #1290 Gates & D1, registered in `GUARDS[":modules:web"]` in
 * `scripts/pregate-plan-lib.sh`).
 *
 * Independently discovers versioned and dependency-graph object types from:
 * 1. Persisted migration DDL (`modules/app/src/main/resources/db/migration/V*.sql`, both `CREATE TABLE` and
 *    `ALTER TABLE`) cross-checked against `docs/metadata-db.md` §5A;
 * 2. Release participants / authored `*ReleaseService` and `release(...)` lifecycle definitions across `modules/`;
 * 3. Dependency-graph root descriptors (`FamilyDescriptor` registrations);
 * 4. Test-only extension fixtures in `modules/promotion-test-family` and `ServiceLoader`.
 *
 * Reconciles every discovered type 1-to-1 across three closed states:
 * - Active `PORTABLE` (the six System keys in production; plus rank 7 in the test extension context);
 * - Explicit `LOCAL_ONLY` (`schedule` and `datasource` in the active System graph, extensible by downstream metadata);
 * - Evidenced, staleness-checked `DEFERRED_PORTABLE` (currently `LakeTableDefinition` / `lake_table_definition_versions`
 *   owned by lake package `P9`; extensible by `#1292` for `"P02"` and removable by `#1297` on activation).
 */
class PromotionFamilyCompletenessTest {
    /** Evidenced future-portable persisted version mapping outside the active production registry (D1). */
    data class DeferredPortableDeclaration(
        val resourceName: String,
        val familyKey: FamilyKey,
        val versionTable: String,
        val owningPackage: String,
        val migrationPath: String,
        val releaseSourcePath: String,
        val metadataDocAnchor: String,
    )

    /** Explicit local-only persisted metadata classification for downstream lanes (#1292/#1298). */
    data class LocalOnlyTableDeclaration(
        val resourceName: String,
        val versionTable: String,
        val reason: String,
    )

    /** Result of independent repository discovery across SQL migrations, docs, release services, graph roots, and fixtures. */
    data class DiscoveredInventory(
        val authoredVersionTables: Map<String, String>,
        val metadataPromotableTables: Map<String, MetadataDocRow>,
        val releaseSources: Map<String, String>,
        val graphRootKeys: Set<FamilyKey>,
        val testModuleFamilies: List<String>,
        val sourcePaths: List<String>,
    )

    data class MetadataDocRow(
        val table: String,
        val classification: String,
        val resource: String,
        val versionColumn: String,
        val notes: String,
        val rawLine: String,
    )

    @Test
    fun `independently discovered versioned and graph types reconcile cleanly with portable, local-only and deferred declarations`() {
        val root = repoRoot()
        val discovered = discoverInventory(root)
        val registry = productionRegistry()

        // Non-vacuity floors so an empty or narrowed scan can never read green.
        discovered.authoredVersionTables.size shouldBeGreaterThanOrEqual 7
        discovered.releaseSources.size shouldBeGreaterThanOrEqual 7
        discovered.graphRootKeys.size shouldBeGreaterThanOrEqual 8
        discovered.sourcePaths.shouldNotBeEmpty()

        val problems = reconcile(root, discovered, registry, DEFERRED_PORTABLE, LOCAL_ONLY_METADATA_TABLES)
        withClue("Completeness reconciliation failed (discovered sources: ${discovered.sourcePaths}):\n${problems.joinToString("\n")}") {
            problems.shouldBeEmpty()
        }

        // Active production registry has exact 6 portable keys and 2 local-only keys.
        registry.portableKeys shouldContainExactly
            listOf(
                FamilyKey.TEMPLATE,
                FamilyKey.PARAMETER_SET,
                FamilyKey.PIPELINE,
                FamilyKey.VISUALIZATION,
                FamilyKey.DASHBOARD,
                FamilyKey.API_ENDPOINT,
            )
        registry.localOnlyKeys shouldBe setOf(FamilyKey.SCHEDULE, FamilyKey.DATASOURCE)

        // Test extension reconciliation: every PromotableFamily class in modules/promotion-test-family must be loadable via ServiceLoader.
        val loadedSpis = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        if (discovered.testModuleFamilies.isNotEmpty()) {
            withClue("promotion-test-family declares ${discovered.testModuleFamilies} but ServiceLoader found none") {
                loadedSpis.shouldNotBeEmpty()
            }
            val spi = loadedSpis.single()
            val bridge = EmptyExtensionStorageBridge()
            val extDecl = spi.declaration()
            val extFamily = spi.createFamily(bridge)
            val extGraph = spi.createGraphDescriptor(bridge)
            val extended =
                PromotableFamilyRegistry.assemble(
                    declarations = BuiltInPromotableFamilies.ALL + extDecl,
                    providers = productionProviders() + extFamily,
                    graphDescriptors = productionGraphDescriptors() + extGraph,
                    requireBuiltIns = true,
                )
            extended.portableKeys.size shouldBe 7
            extended.portableKeys.last() shouldBe extDecl.key
            extended.rankOf(extDecl.key) shouldBe 7
        }
    }

    @Test
    fun `managed lake boundary keeps lake_table_definition unregistered and preserves separate reference-scan path`() {
        val root = repoRoot()
        val registry = productionRegistry()
        val lakeKey = FamilyKey("lake_table_definition")

        registry[lakeKey] shouldBe null
        shouldThrow<IllegalArgumentException> { registry.requirePortable(lakeKey) }
            .message shouldContain "unregistered family"
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey.PIPELINE, lakeKey) }
            .message shouldContain "not a registered family"

        val planner = PromotionPlanner(maxPlanVersions = 100, planDeadlineSeconds = 30, registry = registry)
        val target =
            TargetInventoryProjection(
                deployment = "uat",
                authoringEnabled = false,
                workspace = "acme",
                promotionSteps = PromotionWire.PROMOTION_STEPS,
                datasources = emptyList(),
                storedByFamily = emptyMap(),
                supportedFamilies = registry.portableKeys.toSet(),
            )
        val input =
            PromotionPlanner.Input(
                workspaceId = UUID.randomUUID(),
                lensed = false,
                selection = mapOf(lakeKey to listOf("ns.tbl")),
                rows = emptyMap(),
                projection = emptyMap(),
                target = target,
                source = mockk(relaxed = true),
                deadline = Deadline.none(),
            )
        shouldThrow<ApiException> { planner.plan(input) }
            .message shouldContain "lake_table_definition"

        // Separate lake reference-scan classes (#778/#791/#792) remain intact on their own path.
        File(root, "modules/application/src/main/kotlin/co/datapipelines/application/lake/LakePromotionCheck.kt").isFile shouldBe true
        File(root, "modules/web/src/main/kotlin/co/datapipelines/web/pipelines/PromotionLakeReferences.kt").isFile shouldBe true
        File(root, "modules/web/src/main/kotlin/co/datapipelines/web/pipelines/PromotionLakeTablesQuestion.kt").isFile shouldBe true
    }

    @Test
    fun `falsification guards catch unclassified discovery, omitted P9 deferral, and stale deferrals`() {
        val root = repoRoot()
        val discovered = discoverInventory(root)
        val registry = productionRegistry()

        val missingP9 = reconcile(root, discovered, registry, deferred = emptyList(), localTables = LOCAL_ONLY_METADATA_TABLES)
        missingP9.any { "lake_table_definition_versions" in it && "LakeTableDefinition" in it } shouldBe true

        val withRogueTable =
            discovered.copy(
                authoredVersionTables = discovered.authoredVersionTables + ("rogue_widget_versions" to "V999__rogue.sql"),
            )
        val unclassified = reconcile(root, withRogueTable, registry, DEFERRED_PORTABLE, LOCAL_ONLY_METADATA_TABLES)
        unclassified.any { "rogue_widget_versions" in it } shouldBe true

        val staleEvidence =
            listOf(
                DEFERRED_PORTABLE.first().copy(migrationPath = "modules/app/src/main/resources/db/migration/V999__missing.sql"),
            )
        val staleMissing = reconcile(root, discovered, registry, staleEvidence, LOCAL_ONLY_METADATA_TABLES)
        staleMissing.any { "stale deferral" in it && "LakeTableDefinition" in it } shouldBe true

        val lakeDecl = sampleLakeDeclaration()
        val activeWithLake =
            PromotableFamilyRegistry.assemble(
                declarations = BuiltInPromotableFamilies.ALL + lakeDecl,
                providers = productionProviders() + StubExtensionFamily(lakeDecl),
                requireBuiltIns = true,
            )
        val staleActive = reconcile(root, discovered, activeWithLake, DEFERRED_PORTABLE, LOCAL_ONLY_METADATA_TABLES)
        staleActive.any { "stale deferral" in it && "lake_table_definition" in it } shouldBe true
    }

    @Test
    fun `falsification guards catch invalid registry contracts and missing test SPI`() {
        val lakeDecl = sampleLakeDeclaration()
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + BuiltInPromotableFamilies.TEMPLATE, productionProviders())
        }.message shouldContain "duplicate family declaration"
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL, productionProviders().drop(1))
        }.message shouldContain "declared family missing provider"
        val dupRank = lakeDecl.copy(key = FamilyKey("dup_rank_ext"), rank = 3)
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + dupRank, productionProviders() + StubExtensionFamily(dupRank))
        }.message shouldContain "duplicate family rank 3"
        shouldThrow<IllegalArgumentException> {
            lakeDecl.copy(supportedFormatVersions = setOf(0))
        }.message shouldContain "format versions must be positive"
        val badPin = lakeDecl.copy(key = FamilyKey("bad_pin_ext"), supportedPinTargets = setOf(FamilyKey("unregistered_target")))
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + badPin, productionProviders() + StubExtensionFamily(badPin))
        }.message shouldContain "unregistered pin target"

        val missingTestSpi =
            reconcileTestFixtures(
                discoveredTestFamilies = listOf("CompositeRuleFamily"),
                loadedSpis = emptyList(),
            )
        missingTestSpi.any { "CompositeRuleFamily" in it } shouldBe true
    }

    private fun sampleLakeDeclaration(): PromotableFamilyDescriptor =
        PromotableFamilyDescriptor(
            key = FamilyKey("lake_table_definition"),
            classification = TransferClassification.PORTABLE,
            capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT),
            rank = 8,
            label = "Lake table definition",
            pluralLabel = "Lake table definitions",
            supportedFormatVersions = setOf(1),
            errorPrefix = "lake_definition",
            supportedPinTargets = emptySet(),
            groupingPolicy = GroupingPolicy.SINGLE_OBJECT,
        )

    internal fun reconcile(
        root: File,
        discovered: DiscoveredInventory,
        registry: PromotableFamilyRegistry,
        deferred: List<DeferredPortableDeclaration>,
        localTables: List<LocalOnlyTableDeclaration>,
    ): List<String> {
        val problems = mutableListOf<String>()
        reconcileAuthoredTables(root, discovered, registry, deferred, localTables, problems)
        reconcileActiveRegistry(discovered, registry, deferred, problems)
        reconcileReleaseAndGraphSources(discovered, registry, deferred, problems)
        for (entry in deferred) {
            if (entry.versionTable !in discovered.authoredVersionTables) {
                problems += "stale deferral: '${entry.resourceName}' (${entry.versionTable}) was not discovered in migrations"
            }
            verifyDeferredEvidence(root, discovered, registry, entry, problems)
        }
        return problems.distinct()
    }

    private fun reconcileAuthoredTables(
        root: File,
        discovered: DiscoveredInventory,
        registry: PromotableFamilyRegistry,
        deferred: List<DeferredPortableDeclaration>,
        localTables: List<LocalOnlyTableDeclaration>,
        problems: MutableList<String>,
    ) {
        val deferredByTable = deferred.associateBy { it.versionTable }
        val localByTable = localTables.associateBy { it.versionTable }
        for ((table, migrationRelPath) in discovered.authoredVersionTables) {
            val activeFamily = ACTIVE_PRODUCTION_VERSION_TABLES.entries.firstOrNull { it.value == table }?.key
            val deferredEntry = deferredByTable[table]
            val localEntry = localByTable[table]
            val resourceLabel = discovered.metadataPromotableTables[table]?.resource ?: "unclassified"
            when {
                activeFamily != null -> {
                    checkActiveTable(table, migrationRelPath, activeFamily, deferredEntry, registry, problems)
                }

                localEntry != null -> {
                    if (deferredEntry != null) problems += "ambiguous classification: '$table'"
                }

                deferredEntry != null -> {
                    verifyDeferredEvidence(root, discovered, registry, deferredEntry, problems)
                }

                else -> {
                    problems +=
                        "unclassified authored version table '$table' (resource=$resourceLabel, source=$migrationRelPath) " +
                        "has no PORTABLE, LOCAL_ONLY or DEFERRED_PORTABLE declaration"
                }
            }
        }
    }

    private fun checkActiveTable(
        table: String,
        migrationRelPath: String,
        activeFamily: FamilyKey,
        deferredEntry: DeferredPortableDeclaration?,
        registry: PromotableFamilyRegistry,
        problems: MutableList<String>,
    ) {
        if (!registry.isPortable(activeFamily)) {
            problems += "authored version table '$table' ($migrationRelPath) maps to '$activeFamily' which is not active PORTABLE"
        }
        if (deferredEntry != null) {
            problems += "stale deferral: '$table' (${deferredEntry.resourceName}) is simultaneously active as '$activeFamily'"
        }
    }

    private fun reconcileActiveRegistry(
        discovered: DiscoveredInventory,
        registry: PromotableFamilyRegistry,
        deferred: List<DeferredPortableDeclaration>,
        problems: MutableList<String>,
    ) {
        for (family in registry.portableKeys) {
            val deferredCollision = deferred.firstOrNull { it.familyKey == family }
            if (deferredCollision != null) {
                problems +=
                    "stale deferral: deferred family '${deferredCollision.familyKey}' (${deferredCollision.resourceName}) " +
                    "is actively registered in PromotableFamilyRegistry"
            }
            val expectedTable = ACTIVE_PRODUCTION_VERSION_TABLES[family]
            if (expectedTable != null && expectedTable !in discovered.authoredVersionTables) {
                problems += "active PORTABLE family '$family' expects version table '$expectedTable' which was not discovered in migrations"
            }
        }
    }

    private fun reconcileReleaseAndGraphSources(
        discovered: DiscoveredInventory,
        registry: PromotableFamilyRegistry,
        deferred: List<DeferredPortableDeclaration>,
        problems: MutableList<String>,
    ) {
        val deferredByReleasePath = deferred.associateBy { it.releaseSourcePath }
        for ((name, relPath) in discovered.releaseSources) {
            if (name !in BUILT_IN_RELEASE_PARTICIPANTS && relPath !in deferredByReleasePath) {
                problems += "unclassified release lifecycle source '$name' ($relPath) has no PORTABLE or DEFERRED_PORTABLE declaration"
            }
        }
        for (graphKey in discovered.graphRootKeys) {
            if (registry[graphKey] == null) {
                problems += "discovered dependency-graph root '$graphKey' has no declaration in PromotableFamilyRegistry"
            }
        }
    }

    internal fun reconcileTestFixtures(
        discoveredTestFamilies: List<String>,
        loadedSpis: List<PromotableExtensionTestSpi>,
    ): List<String> {
        val problems = mutableListOf<String>()
        if (discoveredTestFamilies.isNotEmpty() && loadedSpis.isEmpty()) {
            problems +=
                "test module promotion-test-family defines ${discoveredTestFamilies.joinToString()} " +
                "but exposes no PromotableExtensionTestSpi service registration"
        }
        return problems
    }

    private fun verifyDeferredEvidence(
        root: File,
        discovered: DiscoveredInventory,
        registry: PromotableFamilyRegistry,
        entry: DeferredPortableDeclaration,
        problems: MutableList<String>,
    ) {
        if (registry[entry.familyKey] != null) {
            problems +=
                "stale deferral: '${entry.resourceName}' (${entry.familyKey}) " +
                "is actively registered while still listed as DEFERRED_PORTABLE"
        }
        val migrationFile = File(root, entry.migrationPath)
        if (!migrationFile.isFile || entry.versionTable !in migrationFile.readText()) {
            problems += "stale deferral: '${entry.resourceName}' missing table '${entry.versionTable}' in ${entry.migrationPath}"
        }
        val releaseFile = File(root, entry.releaseSourcePath)
        if (!releaseFile.isFile || !RELEASE_FN_PATTERN.containsMatchIn(releaseFile.readText())) {
            problems += "stale deferral: '${entry.resourceName}' missing release lifecycle in ${entry.releaseSourcePath}"
        }
        val docRow = discovered.metadataPromotableTables[entry.versionTable]
        if (docRow == null ||
            entry.metadataDocAnchor !in docRow.rawLine ||
            entry.owningPackage !in docRow.notes
        ) {
            problems +=
                "stale deferral: '${entry.resourceName}' missing docs/metadata-db.md §5A promotable + " +
                "'${entry.owningPackage}' ownership evidence for '${entry.versionTable}'"
        }
    }

    internal fun discoverInventory(root: File): DiscoveredInventory {
        val sources = mutableListOf(METADATA_DOC_PATH)
        val docRows = parseMetadataDocSection5A(File(root, METADATA_DOC_PATH))
        val (authoredVersionTables, promotableDocRows) = discoverVersionTables(root, docRows, sources)
        val releaseSources = discoverReleaseSources(root, sources)
        val graphRootKeys = LinkedHashSet<FamilyKey>(FamilyKey.PRODUCTION.keys)
        sources += "modules/web/src/main/kotlin/co/datapipelines/web/release/ReleaseConfiguration.kt"
        sources += "modules/web/src/main/kotlin/co/datapipelines/web/config/EndpointsConfiguration.kt"
        sources += "modules/web/src/main/kotlin/co/datapipelines/web/config/DependencyGraphNonArtifactConfiguration.kt"
        val testFamilies = discoverTestModuleFamilies(root, sources)
        return DiscoveredInventory(
            authoredVersionTables = authoredVersionTables,
            metadataPromotableTables = promotableDocRows,
            releaseSources = releaseSources,
            graphRootKeys = graphRootKeys,
            testModuleFamilies = testFamilies,
            sourcePaths = sources.distinct().sorted(),
        )
    }

    private fun discoverVersionTables(
        root: File,
        docRows: Map<String, MetadataDocRow>,
        sources: MutableList<String>,
    ): Pair<Map<String, String>, Map<String, MetadataDocRow>> {
        val candidates = scanMigrationCandidates(root)
        val authoredVersionTables = linkedMapOf<String, String>()
        val promotableDocRows = linkedMapOf<String, MetadataDocRow>()
        for ((table, rel) in candidates) {
            val row = docRows[table]
            if (row == null) {
                authoredVersionTables[table] = rel
            } else if (row.classification == "promotable" && !row.versionColumn.startsWith("—")) {
                authoredVersionTables[table] = rel
                promotableDocRows[table] = row
                sources += rel
            }
        }
        for ((table, row) in docRows) {
            if (row.classification == "promotable" && table.endsWith("_versions") && table !in authoredVersionTables) {
                authoredVersionTables[table] = METADATA_DOC_PATH
                promotableDocRows[table] = row
            }
        }
        return authoredVersionTables to promotableDocRows
    }

    private fun scanMigrationCandidates(root: File): Map<String, String> {
        val migrationFiles =
            File(root, MIGRATIONS_DIR)
                .listFiles { f -> f.isFile && f.name.endsWith(".sql") }
                ?.sortedBy { it.name }
                .orEmpty()
        val candidateTables = linkedMapOf<String, String>()
        for (file in migrationFiles) {
            val sql = file.readText()
            val rel = file.relativeTo(root).invariantSeparatorsPath
            for (match in CREATE_TABLE_PATTERN.findAll(sql)) {
                val table = match.groupValues[1].substringAfterLast('.')
                val body = match.groupValues[2]
                if (VERSION_PK_PATTERN.containsMatchIn(body) || VERSION_STATUS_PATTERN.containsMatchIn(body)) {
                    candidateTables.putIfAbsent(table, rel)
                }
            }
            for (match in ALTER_TABLE_VERSION_PATTERN.findAll(sql)) {
                candidateTables.putIfAbsent(match.groupValues[1].substringAfterLast('.'), rel)
            }
        }
        return candidateTables
    }

    private fun discoverReleaseSources(
        root: File,
        sources: MutableList<String>,
    ): Map<String, String> {
        val releaseSources = linkedMapOf<String, String>()
        File(root, "modules")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && "/src/main/kotlin/" in it.invariantSeparatorsPath }
            .sortedBy { it.invariantSeparatorsPath }
            .forEach { file ->
                val text = file.readText()
                val rel = file.relativeTo(root).invariantSeparatorsPath
                for (match in RELEASE_PARTICIPANT_PATTERN.findAll(text)) {
                    releaseSources[match.groupValues[1]] = rel
                    sources += rel
                }
                if (file.name == "LakeDefinitionService.kt" && RELEASE_FN_PATTERN.containsMatchIn(text)) {
                    releaseSources["LakeDefinitionService"] = rel
                    sources += rel
                }
            }
        return releaseSources
    }

    private fun discoverTestModuleFamilies(
        root: File,
        sources: MutableList<String>,
    ): List<String> {
        val testFamilies = mutableListOf<String>()
        val testModuleMain = File(root, "modules/promotion-test-family/src/main/kotlin")
        if (!testModuleMain.isDirectory) return testFamilies
        testModuleMain
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .sortedBy { it.invariantSeparatorsPath }
            .forEach { file ->
                val text = file.readText()
                for (match in PROMOTABLE_FAMILY_IMPL_PATTERN.findAll(text)) {
                    testFamilies += match.groupValues[1]
                    sources += file.relativeTo(root).invariantSeparatorsPath
                }
            }
        return testFamilies
    }

    private fun parseMetadataDocSection5A(docFile: File): Map<String, MetadataDocRow> {
        val text = docFile.readText()
        val section = text.substringAfter("## 5A.").substringBefore("\n## 6.")
        val rows = linkedMapOf<String, MetadataDocRow>()
        for (line in section.lineSequence()) {
            val match = DOC_ROW_PATTERN.matchEntire(line.trim()) ?: continue
            val table = match.groupValues[1]
            rows[table] =
                MetadataDocRow(
                    table = table,
                    classification = match.groupValues[2].trim(),
                    resource = match.groupValues[3].trim(),
                    versionColumn = match.groupValues[4].trim(),
                    notes = match.groupValues[6].trim(),
                    rawLine = line.trim(),
                )
        }
        return rows
    }

    private fun productionRegistry(): PromotableFamilyRegistry =
        PromotableFamilyRegistry.assemble(
            declarations = BuiltInPromotableFamilies.ALL,
            providers = productionProviders(),
            graphDescriptors = productionGraphDescriptors(),
            requireBuiltIns = true,
        )

    private fun productionProviders(): List<PromotableFamily<*>> =
        listOf(
            TemplatePromotableFamily(mockk(relaxed = true)),
            ParameterSetPromotableFamily(mockk(relaxed = true), mockk(relaxed = true)),
            PipelinePromotableFamily(mockk(relaxed = true), mockk(relaxed = true)),
            VisualizationPromotableFamily(mockk(relaxed = true), mockk(relaxed = true)),
            DashboardPromotableFamily(
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
                mockk(relaxed = true),
            ),
            EndpointPromotableFamily(mockk(relaxed = true), mockk(relaxed = true)),
        ) + BuiltInPromotableFamilies.localOnlyProviders()

    private fun productionGraphDescriptors(): List<FamilyDescriptor<*>> =
        BuiltInPromotableFamilies.ALL.map { decl ->
            val base = ReleaseDependencyFamilies.descriptor(ReleaseFamily.PIPELINE, DependencySource { null }, StatementCeiling.NONE)
            FamilyDescriptor(
                key = decl.key,
                rootSelectors = base.rootSelectors,
                capabilities = decl.capabilities,
                extractorSchemaVersion = 1,
                provider = base.provider,
                safeSummary = FamilyDescriptor.NO_SAFE_SUMMARY,
            )
        }

    private fun repoRoot(): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir) { "repository root not found" }
    }

    private class EmptyExtensionStorageBridge : co.datapipelines.dependencies.ExtensionStorageBridge {
        override fun listObjects(scope: co.datapipelines.dependencies.OwnerScope) =
            emptyList<co.datapipelines.dependencies.StoredObjectSummary>()

        override fun listReleasedVersions(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
        ) = emptyList<co.datapipelines.dependencies.StoredReleaseSummary>()

        override fun readReleasedBytes(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
            version: Int,
        ): ByteArray? = null

        override fun existsByName(
            scope: co.datapipelines.dependencies.OwnerScope,
            name: String,
        ): Boolean = false

        override fun findStoredVersion(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
            version: Int,
        ) = null

        override fun findPointer(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
        ) = null

        override fun resolvePinTarget(
            scope: co.datapipelines.dependencies.OwnerScope,
            lookupKey: String,
        ) = null

        override fun insertReleased(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
            name: String,
            displayName: String,
            version: Int,
            bodyHash: String,
            payloadBytes: ByteArray,
            actorId: UUID,
        ): Boolean = false

        override fun setPointerIfNone(
            scope: co.datapipelines.dependencies.OwnerScope,
            key: co.datapipelines.dependencies.ScopedObjectKey,
            version: Int,
        ): Boolean = false
    }

    private class StubExtensionFamily(
        override val descriptor: PromotableFamilyDescriptor,
    ) : PromotableFamily<String> {
        override val storage: co.datapipelines.dependencies.PromotableStoragePort<String> = mockk(relaxed = true)

        override fun identity(
            scope: co.datapipelines.dependencies.OwnerScope,
            definition: String,
        ) = co.datapipelines.dependencies.ScopedObjectKey(
            scope,
            co.datapipelines.dependencies.LogicalObjectKey
                .of(definition),
        )

        override fun version(definition: String) = 1

        override fun name(definition: String) = definition

        override fun encode(
            definition: String,
            formatVersion: Int,
        ) = definition.toByteArray()

        override fun decode(
            bytes: ByteArray,
            formatVersion: Int,
            limits: co.datapipelines.dependencies.CodecLimits,
        ) = String(bytes)

        override fun digest(
            definition: String,
            formatVersion: Int,
        ) = co.datapipelines.dependencies.PortableDigests
            .sha256Hex(encode(definition, formatVersion))

        override fun pins(
            scope: co.datapipelines.dependencies.OwnerScope,
            definition: String,
        ) = emptyList<co.datapipelines.dependencies.ExactPin>()

        override fun requirements(
            scope: co.datapipelines.dependencies.OwnerScope,
            definition: String,
        ) = emptyList<co.datapipelines.dependencies.LocalRequirement>()

        override fun impact(
            scope: co.datapipelines.dependencies.OwnerScope,
            definition: String,
        ) = co.datapipelines.dependencies.ImpactFacts.UNCERTAIN

        override fun activation(
            scope: co.datapipelines.dependencies.OwnerScope,
            definition: String,
        ) = co.datapipelines.dependencies.ActivationConstraints.CONSERVATIVE
    }

    companion object {
        private const val METADATA_DOC_PATH = "docs/metadata-db.md"
        private const val MIGRATIONS_DIR = "modules/app/src/main/resources/db/migration"

        /** Active System portable families mapped to their persisted authored version tables. */
        val ACTIVE_PRODUCTION_VERSION_TABLES: Map<FamilyKey, String> =
            linkedMapOf(
                FamilyKey.TEMPLATE to "template_versions",
                FamilyKey.PARAMETER_SET to "parameter_set_versions",
                FamilyKey.PIPELINE to "pipeline_versions",
                FamilyKey.VISUALIZATION to "visualization_versions",
                FamilyKey.DASHBOARD to "dashboard_versions",
                FamilyKey.API_ENDPOINT to "published_endpoint_versions",
            )

        private val BUILT_IN_RELEASE_PARTICIPANTS: Set<String> =
            setOf(
                "TemplateReleaseParticipant",
                "ParameterSetReleaseParticipant",
                "PipelineReleaseParticipant",
                "VisualizationReleaseParticipant",
                "DashboardReleaseParticipant",
                "EndpointReleaseParticipant",
            )

        /**
         * Explicit staleness-checked future-portable deferrals owned by later packages (D1).
         * Downstream `#1292:124` extends this list for `business_auth.{permission_versions, standard_role_versions,
         * policy_versions}` staged for `"P02"`; `#1297` removes them when ranks 101–103 activate.
         */
        val DEFERRED_PORTABLE: List<DeferredPortableDeclaration> =
            listOf(
                DeferredPortableDeclaration(
                    resourceName = "LakeTableDefinition",
                    familyKey = FamilyKey("lake_table_definition"),
                    versionTable = "lake_table_definition_versions",
                    owningPackage = "P9",
                    migrationPath = "modules/app/src/main/resources/db/migration/V54__lake_definitions.sql",
                    releaseSourcePath = "modules/lake/src/main/kotlin/co/datapipelines/lake/definitions/LakeDefinitionService.kt",
                    metadataDocAnchor = "| `lake_table_definition_versions` | promotable | LakeTableDefinition |",
                ),
            )

        /** Explicit local-only version tables outside the System dependency graph; extended by `#1292` for `custom_role_versions`. */
        val LOCAL_ONLY_METADATA_TABLES: List<LocalOnlyTableDeclaration> = emptyList()

        private val CREATE_TABLE_PATTERN = Regex("""(?ims)^CREATE\s+TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?([\w.]+)\s*\((.*?)^\);""")
        private val VERSION_PK_PATTERN = Regex("""(?i)\bPRIMARY\s+KEY\s*\([^)]*\bversion\b[^)]*\)""")
        private val VERSION_STATUS_PATTERN = Regex("""(?i)\bstatus\b[^,\n]*'DRAFT'[^,\n]*'RELEASED'""")
        private val ALTER_TABLE_VERSION_PATTERN =
            Regex("""(?i)ALTER\s+TABLE\s+([\w.]+)\s+ADD\s+(?:COLUMN\s+(?:IF\s+NOT\s+EXISTS\s+)?)?version\b""")
        private val DOC_ROW_PATTERN = Regex("""^\|\s*`([^`]+)`\s*\|\s*([^|]+)\|\s*([^|]+)\|\s*([^|]+)\|\s*([^|]+)\|\s*(.+)\|$""")
        private val RELEASE_PARTICIPANT_PATTERN = Regex("""\bclass\s+(\w+ReleaseParticipant)\b""")
        private val RELEASE_FN_PATTERN = Regex("""\bfun\s+release\s*\(""")
        private val PROMOTABLE_FAMILY_IMPL_PATTERN = Regex("""\bclass\s+(\w+)\b[^{]*:\s*PromotableFamily<""")
    }
}
