package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.util.ServiceLoader
import java.util.UUID

/**
 * #1290 P01a A4 / D2 — every extension family on the test classpath, through the REAL promotion engine over PostgreSQL
 * ([PromotionEngineRig]): inventory rows and labels read from registered storage, a plan walked over the real dependency
 * graph, generic steps built by the sender and saved by the receiver. No row, no planned object and no step is built by hand
 * here, and no type of an extension module is named: the families arrive through [PromotableExtensionTestSpi].
 */
class PromotionExtensionHarnessTest {
    private class Scene(
        spi: PromotableExtensionTestSpi,
    ) {
        val rig = PromotionEngineRig(spi)
        val family = spi.declaration().key
        val spec = spi.fixtureSpec()
        val pipelineId: UUID = rig.releasePipeline(spec.sampleRecords.first().pinnedPipelineName, RELEASED_PIPELINES)
        val warehouse =
            spec.sampleRecords
                .first()
                .localRequirement.name
        val key = spec.ambiguousKeyPair.first
        val other = spec.ambiguousKeyPair.second

        @Suppress("UNCHECKED_CAST")
        val typed = rig.extension as PromotableFamily<Any>
        val storage = checkNotNull(typed.storage)

        init {
            rig.registerDatasource(warehouse)
            rig.grantDatasource(warehouse, rig.source)
            val context = SaveContext(OwnerScope.Workspace(rig.source), rig.actor)
            spec.sampleRecords.forEach { record ->
                val definition = typed.decode(pinned(record.payloadBytes), record.formatVersion)
                storage.saveRelease(context, definition, typed.digest(definition, record.formatVersion))
                storage.setPointerIfNone(context.scope, typed.identity(context.scope, definition), record.version)
            }
            rig.bridge.inserts.set(0)
            rig.bridge.prechecks.set(0)
        }

        /** A fixture record names a placeholder pipeline hash: the released pipeline's own hash takes its place. */
        private fun pinned(payload: ByteArray): ByteArray {
            val hash =
                checkNotNull(
                    rig.jdbc.queryForObject(
                        "SELECT body_hash FROM pipeline_versions WHERE pipeline_id = :id AND version = :version",
                        mapOf("id" to pipelineId, "version" to spec.sampleRecords.first().pinnedPipelineVersion),
                        String::class.java,
                    ),
                )
            return payload.decodeToString().replace(PLACEHOLDER_HASH, hash).encodeToByteArray()
        }

        /** Both ambiguous objects, ticked by their encoded keys. */
        fun planned(): PromotionPlan = rig.plan(mapOf(family to listOf(key.encode(), other.encode())))

        fun stored(
            logical: LogicalObjectKey,
            version: Int,
        ): StoredVersionState? {
            val scope = OwnerScope.Workspace(rig.target)
            return storage.findStoredVersion(scope, ScopedObjectKey(scope, logical), version)
        }

        fun pointer(logical: LogicalObjectKey): Int? {
            val scope = OwnerScope.Workspace(rig.target)
            return storage.findPointer(scope, ScopedObjectKey(scope, logical))?.currentVersion
        }
    }

    @Test
    fun `registered storage lists two ambiguous keys as two rows under the family's own labels`() {
        forEachExtension { scene ->
            val view = scene.rig.view()

            view.familyLabels[scene.family] shouldBe scene.typed.descriptor.label
            view.familyPluralLabels[scene.family] shouldBe scene.typed.descriptor.pluralLabel
            val rows = view.candidates(scene.family)
            rows.map { LogicalObjectKey(it.keyComponents) } shouldContainExactlyInAnyOrder listOf(scene.key, scene.other)
            rows.map { it.familyLabel }.toSet() shouldBe setOf(scene.typed.descriptor.label)
        }
    }

    @Test
    fun `a target without the datasource refuses the plan and with it the pinned pipeline travels first, only to its pinned release`() {
        forEachExtension { scene ->
            val refused = shouldThrow<ApiException> { scene.planned() }
            refused.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES
            refused.message shouldContain scene.warehouse

            scene.rig.grantDatasource(scene.warehouse, scene.rig.target)
            val plan = scene.planned()

            plan.steps.map { it.family } shouldContainExactly listOf(FamilyKey.PIPELINE, scene.family, scene.family)
            val pinnedVersion =
                scene.spec.sampleRecords
                    .first()
                    .pinnedPipelineVersion
            plan.steps
                .first()
                .releases
                .map { it.id to it.version } shouldContainExactly (1..pinnedVersion).map { scene.pipelineId.toString() to it }
            val pins = plan.steps.drop(1).flatMap { step -> step.releases.flatMap { it.pins } }
            pins.map { Triple(it.family, it.id, it.version) }.toSet() shouldBe
                setOf(Triple(FamilyKey.PIPELINE, scene.pipelineId.toString(), pinnedVersion))
            pins.map { it.bodyHash }.toSet() shouldBe
                setOf(
                    plan.steps
                        .first()
                        .releases
                        .last()
                        .bodyHash,
                )

            val preflight = shouldThrow<ApiException> { PromotionWireBridge.requireWireRepresentable(plan) }
            preflight.code shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
            preflight.message shouldContain scene.family.wire
        }
    }

    @Test
    fun `the sender's generic steps install once, keep the sticky pointer, replay without a write and refuse drift`() {
        forEachExtension { scene ->
            scene.rig.grantDatasource(scene.warehouse, scene.rig.target)
            val steps = scene.rig.stepsOf(scene.planned())
            scene.rig.forgetSourcePipelines()
            val receiver = scene.rig.receiver

            // The family's releases one step each: a first install serves what it installs, a later release moves nothing.
            val sent = steps.flatMap { if (it.family == scene.family) singles(it) else listOf(it) }
            val objects = sent.flatMap { receiver.applyGenericStep(it, scene.rig.peer).objects.orEmpty() }
            withClue("$objects") {
                objects.filter { it.family == scene.family.wire }.groupBy({ it.id }, { it.objectCreated to it.servingVersion }) shouldBe
                    mapOf(
                        scene.key.encode() to listOf(true to FIRST, false to FIRST),
                        scene.other.encode() to listOf(true to FIRST),
                    )
            }
            listOf(FIRST, SECOND).map { scene.stored(scene.key, it)?.released } shouldBe listOf(true, true)
            scene.pointer(scene.key) shouldBe FIRST
            audited(scene.rig, steps.first().runId) shouldBe sent.size

            val replayed = steps.single { it.family == scene.family && it.entries.first().key == scene.key }
            scene.rig.bridge.inserts
                .set(0)
            scene.rig.bridge.prechecks
                .set(0)
            val again =
                receiver
                    .applyGenericStep(replayed, scene.rig.peer)
                    .objects
                    .orEmpty()
                    .single()
            again.objectCreated shouldBe false
            again.servingVersion shouldBe FIRST
            again.outcomes.map { it.outcome }.toSet() shouldBe setOf(PromotionWire.AppliedOutcome.UNCHANGED)
            withClue("an identical replay asks the family for neither a precheck nor an insert") {
                (
                    scene.rig.bridge.inserts
                        .get() to
                        scene.rig.bridge.prechecks
                            .get()
                ) shouldBe (0 to 0)
            }

            verifyDriftIsRefused(scene, replayed)
        }
    }

    private fun singles(step: GenericPromotionStep) = step.entries.map { step.copy(entries = listOf(it)) }

    /** The same number with another body and that body's own hash: refused by the family's conflict, the stored row unchanged. */
    private fun verifyDriftIsRefused(
        scene: Scene,
        step: GenericPromotionStep,
    ) {
        val before = listOf(FIRST, SECOND).map { scene.stored(scene.key, it) }
        val first = step.entries.first()
        val changed = first.payloadBytes.decodeToString().replace(""""display_name":"""", """"display_name":"Changed """)
        val definition = scene.typed.decode(changed.encodeToByteArray(), first.formatVersion)
        val drifted =
            first.copy(
                bodyHash = scene.typed.digest(definition, first.formatVersion),
                payloadBytes = scene.typed.encode(definition, first.formatVersion),
            )
        (drifted.bodyHash == first.bodyHash) shouldBe false

        val refused =
            shouldThrow<ApiException> {
                scene.rig.receiver.applyGenericStep(step.copy(entries = listOf(drifted)), scene.rig.peer)
            }

        refused.code shouldBe scene.typed.descriptor.conflictCode()
        listOf(FIRST, SECOND).map { scene.stored(scene.key, it) } shouldBe before
        scene.pointer(scene.key) shouldBe FIRST
        scene.rig.bridge.inserts
            .get() shouldBe 0
    }

    @Test
    fun `a generic step is refused before any write - corrupt hash, unknown format, local family, missing datasource, undeclared pins`() {
        forEachExtension { scene ->
            scene.rig.grantDatasource(scene.warehouse, scene.rig.target)
            val steps = scene.rig.stepsOf(scene.planned())
            scene.rig.forgetSourcePipelines()
            val step = steps.last { it.family == scene.family }
            val entry = step.entries.first()
            val prefix = scene.typed.descriptor.errorPrefix

            fun refusal(sent: GenericPromotionStep): String =
                shouldThrow<ApiException> { scene.rig.receiver.applyGenericStep(sent, scene.rig.peer) }.code

            refusal(step.copy(entries = listOf(entry.copy(bodyHash = "f".repeat(HASH_LENGTH))))) shouldBe "$prefix.promotion.hash_mismatch"
            refusal(step.copy(formatVersion = scene.spec.unsupportedFormatVersion)) shouldBe
                PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
            refusal(step.copy(family = FamilyKey.DATASOURCE)) shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEPS_UNSUPPORTED
            refusal(step.copy(entries = emptyList())) shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
            refusal(step.copy(runId = "run-1")) shouldBe PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
            refusal(step.copy(entries = listOf(entry.copy(pins = emptyList())))) shouldBe
                PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
            refusal(step.copy(entries = listOf(entry.copy(version = entry.version + 1)))) shouldBe
                PipelineErrorCodes.Versioning.PROMOTION_STEP_MALFORMED
            withClue("its pipeline has not arrived: the pinning family's own missing-dependency refusal") {
                refusal(step) shouldBe "$prefix.release.dependency_not_released"
            }
            scene.rig.jdbc.update("DELETE FROM datasource_workspaces WHERE workspace_id = :ws", mapOf("ws" to scene.rig.target))
            refusal(step) shouldBe PipelineErrorCodes.Versioning.PROMOTION_MISSING_DATASOURCES

            withClue("nothing was stored, and no refused step left an audit row") {
                scene.rig.bridge.inserts
                    .get() shouldBe 0
                audited(scene.rig, step.runId) shouldBe 0
            }
        }
    }

    @Test
    fun `an extension's codec keeps its bounds and its registration is checked one to one`() {
        loadSpis().forEach { spi ->
            val declaration = spi.declaration()
            val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(InMemoryExtensionBridge(declaration.key)))
            val spec = spi.fixtureSpec()
            val first = spec.sampleRecords.first()
            verifyCodecAndSecurityBounds(family, first.payloadBytes, first.formatVersion, spec)

            val builtIns = BuiltInPromotableFamilies.readOnlyRegistry(mockk(), mockk(), mockk(), mockk(), mockk(), mockk()).all
            shouldThrow<IllegalArgumentException> {
                PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + declaration, builtIns)
            }.message shouldContain "declared family missing provider"
            shouldThrow<IllegalArgumentException> {
                PromotableFamilyRegistry.assemble(BuiltInPromotableFamilies.ALL + declaration + declaration, builtIns + family)
            }.message shouldContain "duplicate family declaration"
        }
    }

    private fun forEachExtension(check: (Scene) -> Unit) = loadSpis().forEach { check(Scene(it)) }

    private fun audited(
        rig: PromotionEngineRig,
        runId: String,
    ): Int =
        checkNotNull(
            rig.jdbc.queryForObject(
                "SELECT count(*) FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json ->> 'run_id' = :run",
                mapOf("run" to runId),
                Int::class.java,
            ),
        )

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

    private fun loadSpis(): List<PromotableExtensionTestSpi> {
        val spis = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()
        spis.shouldNotBeEmpty()
        return spis
    }

    private companion object {
        const val RELEASED_PIPELINES = 3
        const val FIRST = 1
        const val SECOND = 2
        const val HASH_LENGTH = 64
        val PLACEHOLDER_HASH = "1".repeat(HASH_LENGTH)
    }
}
