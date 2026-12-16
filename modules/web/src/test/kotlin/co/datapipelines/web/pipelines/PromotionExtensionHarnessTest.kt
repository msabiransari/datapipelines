package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.DashboardPromotableFamily
import co.datapipelines.application.promotion.EndpointPromotableFamily
import co.datapipelines.application.promotion.ParameterSetPromotableFamily
import co.datapipelines.application.promotion.PipelinePromotableFamily
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.application.promotion.TemplatePromotableFamily
import co.datapipelines.application.promotion.VisualizationPromotableFamily
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.FamilyRegistry
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyDescriptor
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.parameters.ParameterSetRepository
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.visualization.DashboardRepository
import co.datapipelines.visualization.VisualizationRepository
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.ServiceLoader
import java.util.UUID

/**
 * #1290 P01a A4 — generic SPI-driven extension harness in `:modules:web`.
 *
 * Imports ZERO types from any test-extension module. Discovers every test extension purely through
 * [ServiceLoader] for [PromotableExtensionTestSpi] and proves it plugs into [PromotableFamilyRegistry],
 * [FamilyRegistry], [StandardVersionedAdapter], [PromotableView], [PromotionOrder], and [PromotionWireBridge]
 * without editing a single line of shared promotion code.
 */
class PromotionExtensionHarnessTest {
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000701"))
    private val actorId = UUID.fromString("00000000-0000-0000-0000-000000000702")

    @Test
    fun `discovered extension family registers, lists with label, separates ambiguous keys and orders after dependencies`() {
        val spis = loadSpis()
        for (spi in spis) {
            val decl = spi.declaration()
            val bridge = InMemoryExtensionBridge(decl.key)
            val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge))
            val graphDescriptor = spi.createGraphDescriptor(bridge)
            val registry = assembleWithExtension(decl, family, graphDescriptor)

            registry.portableKeys shouldContain decl.key
            val registered = registry.descriptor(decl.key).shouldNotBeNull()
            registered.label shouldBe decl.label
            registered.rank shouldBe decl.rank

            val spec = spi.fixtureSpec()
            val (ambigA, ambigB) = spec.ambiguousKeyPair
            (ambigA != ambigB) shouldBe true
            (ambigA.encode() != ambigB.encode()) shouldBe true

            seedAndVerifySaves(family, spec)
            verifyListingAndAmbiguousKeySeparation(registry, family, spec)
            verifyDependencyFirstOrderingAndWirePreflight(registry, decl, spec)
        }
    }

    @Test
    fun `discovered extension family enforces bounded codec, rejects local fields and corrupt digests, and fails missing registration`() {
        val spis = loadSpis()
        for (spi in spis) {
            val decl = spi.declaration()
            val bridge = InMemoryExtensionBridge(decl.key)
            val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge))
            val spec = spi.fixtureSpec()
            val first = spec.sampleRecords.first()

            verifyCodecAndSecurityBounds(family, first.payloadBytes, first.formatVersion, spec)

            // Duplicate or missing provider fails startup assembly loudly.
            shouldThrow<IllegalArgumentException> {
                PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + decl, builtInProviders(), emptyList())
            }.message shouldContain "declared family missing provider"
            shouldThrow<IllegalArgumentException> {
                PromotableFamilyRegistry.assemble(
                    BuiltInPromotableFamilies.ALL + decl + decl,
                    builtInProviders() + family,
                    emptyList(),
                )
            }.message shouldContain "duplicate family declaration"
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun seedAndVerifySaves(
        family: PromotableFamily<*>,
        spec: co.datapipelines.dependencies.ExtensionFixtureSpec,
    ) {
        val typed = family as PromotableFamily<Any>
        val port = typed.storage.shouldNotBeNull()
        val ctx = SaveContext(workspace, actorId)

        for (record in spec.sampleRecords) {
            val def = typed.decode(record.payloadBytes, record.formatVersion)
            typed.digest(def, record.formatVersion) shouldBe record.expectedBodyHash
            typed.pins(workspace, def).any { it.family == FamilyKey.PIPELINE && it.version == record.pinnedPipelineVersion } shouldBe true
            typed.requirements(workspace, def) shouldContain record.localRequirement
            typed.impact(workspace, def).uncertain shouldBe true
            typed.activation(workspace, def).requiresApproval shouldBe true

            val added = port.saveRelease(ctx, def, record.expectedBodyHash)
            (added is SaveOutcome.Added) shouldBe true
            port.setPointerIfNone(workspace, typed.identity(workspace, def), record.version)

            // Idempotent replay with same hash is Unchanged.
            val replay = port.saveRelease(ctx, def, record.expectedBodyHash)
            (replay is SaveOutcome.Unchanged) shouldBe true

            // Drift conflict with mismatched hash is refused without overwriting.
            val conflict = port.saveRelease(ctx, def, "f".repeat(64))
            (conflict is SaveOutcome.Conflict) shouldBe true
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyListingAndAmbiguousKeySeparation(
        registry: PromotableFamilyRegistry,
        family: PromotableFamily<*>,
        spec: co.datapipelines.dependencies.ExtensionFixtureSpec,
    ) {
        val typed = family as PromotableFamily<Any>
        val port = typed.storage.shouldNotBeNull()
        val listedObjects = port.listStoredObjects(workspace)
        val listedKeys = listedObjects.map { it.key.key }
        listedKeys shouldContain spec.ambiguousKeyPair.first
        listedKeys shouldContain spec.ambiguousKeyPair.second

        val storedRows =
            listedObjects.map { obj ->
                StoredReleaseRow(
                    id = obj.key.key.encode(),
                    name = obj.name,
                    displayName = obj.displayName,
                    newestVersion = obj.newestVersion,
                    newestHash = obj.newestHash,
                    pointer = StoredReleaseRow.POINTER_RELEASE,
                    currentVersion = obj.currentVersion,
                    keyComponents = obj.key.key.components,
                )
            }
        val sourceProjection =
            PromotionStoredReleases.Projection(
                byFamily = mapOf(family.descriptor.key to storedRows),
                endpoints = emptyList(),
            )
        val emptyTarget =
            PromotionWireBridge.fromProjection(
                deployment = "prod",
                authoringEnabled = false,
                workspace = "default",
                datasources = emptyList(),
                byFamily = emptyMap(),
                supportedFamilies = registry.portableKeys.toSet(),
            )
        val view = PromotableView.of(sourceProjection, emptyTarget, registry)
        view.familyLabels[family.descriptor.key] shouldBe family.descriptor.label
        view.familyPluralLabels[family.descriptor.key] shouldBe family.descriptor.pluralLabel
        val candidates = view.candidates(family.descriptor.key)
        candidates.map { LogicalObjectKey(it.keyComponents) } shouldContain spec.ambiguousKeyPair.first
        candidates.map { LogicalObjectKey(it.keyComponents) } shouldContain spec.ambiguousKeyPair.second
        candidates.all { it.familyLabel == family.descriptor.label } shouldBe true
    }

    private fun verifyDependencyFirstOrderingAndWirePreflight(
        registry: PromotableFamilyRegistry,
        decl: PromotableFamilyDescriptor,
        spec: co.datapipelines.dependencies.ExtensionFixtureSpec,
    ) {
        val first = spec.sampleRecords.first()
        val pipelineObj =
            PromotionOrder.PlannedObjectReleases(
                family = FamilyKey.PIPELINE,
                id = "pipe-1",
                name = first.pinnedPipelineName,
                releases =
                    listOf(
                        PlannedRelease("pipe-1", first.pinnedPipelineVersion, "p".repeat(64), first.pinnedPipelineName, emptyList()),
                    ),
            )
        val extObj =
            PromotionOrder.PlannedObjectReleases(
                family = decl.key,
                id = first.key.encode(),
                name = first.name,
                releases =
                    listOf(
                        PlannedRelease(
                            id = first.key.encode(),
                            version = first.version,
                            bodyHash = first.expectedBodyHash,
                            name = first.name,
                            pins =
                                listOf(
                                    PlannedPin(
                                        family = FamilyKey.PIPELINE,
                                        key = first.pinnedPipelineName,
                                        version = first.pinnedPipelineVersion,
                                        id = "pipe-1",
                                        bodyHash = "p".repeat(64),
                                    ),
                                ),
                        ),
                    ),
                rank = decl.rank,
                keyComponents = first.key.components,
            )

        PromotionOrder.unorderable(listOf(extObj, pipelineObj), registry = registry).shouldBeNull()
        val steps = PromotionOrder.steps(listOf(extObj, pipelineObj), registry = registry)
        steps.map { it.family } shouldContainExactly listOf(FamilyKey.PIPELINE, decl.key)

        val preflight = shouldThrow<ApiException> { PromotionWireBridge.requireWireRepresentable(PromotionPlan(steps)) }
        preflight.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
        preflight.message shouldContain decl.key.wire
    }

    @Suppress("UNCHECKED_CAST")
    private fun verifyCodecAndSecurityBounds(
        family: PromotableFamily<*>,
        validPayload: ByteArray,
        validFormat: Int,
        spec: co.datapipelines.dependencies.ExtensionFixtureSpec,
    ) {
        val typed = family as PromotableFamily<Any>
        val decoded = typed.decode(validPayload, validFormat)
        val reEncoded = typed.encode(decoded, validFormat)
        typed.decode(reEncoded, validFormat) shouldBe decoded

        shouldThrow<IllegalArgumentException> {
            typed.decode(spec.localFieldRejectionSample, validFormat)
        }
        shouldThrow<IllegalArgumentException> {
            typed.decode(validPayload, spec.unsupportedFormatVersion)
        }
        shouldThrow<IllegalArgumentException> {
            typed.decode(validPayload, validFormat, CodecLimits(maxBytes = 8))
        }
        shouldThrow<IllegalArgumentException> {
            typed.encode(decoded, spec.unsupportedFormatVersion)
        }
    }

    private fun assembleWithExtension(
        decl: PromotableFamilyDescriptor,
        family: PromotableFamily<*>,
        graphDescriptor: co.datapipelines.dependencies.FamilyDescriptor<*>,
    ): PromotableFamilyRegistry {
        val allGraphDescriptors = builtInGraphDescriptors() + graphDescriptor
        val admitted = LinkedHashMap(FamilyKey.PRODUCTION).apply { put(decl.key, decl.capabilities) }
        val graphRegistry = FamilyRegistry.assemble(allGraphDescriptors, admitted, label = "declared")
        graphRegistry.keys shouldContain decl.key
        return PromotableFamilyRegistry.assemble(
            declarations = BuiltInPromotableFamilies.ALL + decl,
            providers = builtInProviders() + family,
            graphDescriptors = allGraphDescriptors,
            requireBuiltIns = true,
        )
    }

    private fun builtInGraphDescriptors(): List<co.datapipelines.dependencies.FamilyDescriptor<*>> =
        BuiltInPromotableFamilies.ALL.map { desc ->
            val provider = mockk<co.datapipelines.dependencies.DependencyProvider<Any>>(relaxed = true)
            co.datapipelines.dependencies.FamilyDescriptor(
                key = desc.key,
                rootSelectors = setOf(co.datapipelines.dependencies.SelectorKind.EXACT_VERSION),
                capabilities = desc.capabilities,
                extractorSchemaVersion = 1,
                provider = provider,
                safeSummary = co.datapipelines.dependencies.FamilyDescriptor.NO_SAFE_SUMMARY,
            )
        }

    private fun builtInProviders(): List<PromotableFamily<*>> {
        val templates = mockk<TemplateRepository>(relaxed = true)
        val parameterSets = mockk<ParameterSetRepository>(relaxed = true)
        val pipelines = mockk<PipelineRepository>(relaxed = true)
        val visualizations = mockk<VisualizationRepository>(relaxed = true)
        val dashboards = mockk<DashboardRepository>(relaxed = true)
        val endpoints = mockk<PublishedEndpointVersionRepository>(relaxed = true)
        return listOf(
            TemplatePromotableFamily(templates),
            ParameterSetPromotableFamily(parameterSets, templates),
            PipelinePromotableFamily(pipelines, templates),
            VisualizationPromotableFamily(visualizations, templates, null),
            DashboardPromotableFamily(dashboards, templates, parameterSets, pipelines, visualizations, null),
            EndpointPromotableFamily(endpoints, pipelines),
        ) + BuiltInPromotableFamilies.localOnlyProviders()
    }

    private fun loadSpis(): List<PromotableExtensionTestSpi> {
        val spis = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        spis.shouldNotBeEmpty()
        return spis
    }

    private class InMemoryExtensionBridge(
        private val family: FamilyKey,
    ) : ExtensionStorageBridge {
        private data class StoredRow(
            val name: String,
            val displayName: String,
            val version: Int,
            val bodyHash: String,
            val payloadBytes: ByteArray,
        )

        private val versions = linkedMapOf<ScopedObjectKey, MutableMap<Int, StoredRow>>()
        private val pointers = linkedMapOf<ScopedObjectKey, Int>()

        override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> =
            versions.entries
                .filter { it.key.scope == scope && it.value.isNotEmpty() }
                .sortedBy { it.key }
                .map { (key, rows) ->
                    val newest = rows.values.maxBy { it.version }
                    val pointer = pointers[key]
                    StoredObjectSummary(
                        family = family,
                        key = key,
                        legacyId = key.key.encode(),
                        name = newest.name,
                        displayName = newest.displayName,
                        newestVersion = newest.version,
                        newestHash = newest.bodyHash,
                        pointer = if (pointer != null) PointerState.RELEASE else PointerState.NONE,
                        currentVersion = pointer,
                    )
                }

        override fun listReleasedVersions(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): List<StoredReleaseSummary> =
            versions[key]
                ?.values
                ?.sortedBy { it.version }
                ?.map { StoredReleaseSummary(it.version, it.bodyHash, it.name) }
                .orEmpty()

        override fun readReleasedBytes(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): ByteArray? = versions[key]?.get(version)?.payloadBytes

        override fun existsByName(
            scope: OwnerScope,
            name: String,
        ): Boolean = versions.entries.any { (k, rows) -> k.scope == scope && rows.values.any { it.name == name } }

        override fun findStoredVersion(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): StoredVersionState? = versions[key]?.get(version)?.let { StoredVersionState(released = true, bodyHash = it.bodyHash) }

        override fun findPointer(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): StoredPointerState? = versions[key]?.let { StoredPointerState(pointers[key]) }

        override fun resolvePinTarget(
            scope: OwnerScope,
            lookupKey: String,
        ): ScopedObjectKey? =
            versions.entries
                .firstOrNull { (k, rows) ->
                    k.scope == scope && (k.key.encode() == lookupKey || rows.values.any { it.name == lookupKey })
                }?.key

        override fun insertReleased(write: ExtensionReleaseWrite): Boolean {
            val existing = versions[write.key]
            val created = existing == null
            val bucket = versions.getOrPut(write.key) { linkedMapOf() }
            bucket[write.version] =
                StoredRow(
                    name = write.name,
                    displayName = write.displayName,
                    version = write.version,
                    bodyHash = write.bodyHash,
                    payloadBytes = write.payloadBytes.copyOf(),
                )
            return created
        }

        override fun setPointerIfNone(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): Boolean {
            if (pointers.containsKey(key)) return false
            pointers[key] = version
            return true
        }
    }
}
