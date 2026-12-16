package co.datapipelines.promotionfixture

import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.ExtensionAdapterConfig
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageAdapterFactory
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.LookupScope
import co.datapipelines.dependencies.ObjectAddress
import co.datapipelines.dependencies.ObjectRequest
import co.datapipelines.dependencies.Outcome
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.ResolveContext
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.Selector
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.nio.charset.StandardCharsets
import java.util.ServiceLoader
import java.util.UUID

class CompositeRuleFamilyTest {
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000901"))
    private val spi = CompositeRuleExtensionSpi()

    @Test
    fun `ServiceLoader discovers CompositeRuleExtensionSpi and ambiguous keys remain distinct`() {
        val loaded = ServiceLoader.load(co.datapipelines.dependencies.PromotableExtensionTestSpi::class.java).toList()
        loaded shouldHaveSize 1
        loaded.single().declaration() shouldBe CompositeRuleFamily.DESCRIPTOR

        val spec = spi.fixtureSpec()
        val (k1, k2) = spec.ambiguousKeyPair
        (k1 != k2) shouldBe true
        (k1.encode() != k2.encode()) shouldBe true
        spec.sampleRecords shouldHaveSize 3
    }

    @Test
    fun `codec round-trips with escapes, computes stable digest, and rejects undeclared fields, bad formats and oversize payloads`() {
        val family = CompositeRuleFamily(StubAdapterFactory())
        val def =
            CompositeRuleDefinition(
                namespace = "a/b",
                ruleCode = "c",
                displayName = "Rule \"quoted\"\nline\t2\\end",
                version = 1,
                pipelineName = "orders_etl",
                pipelineVersion = 2,
                pipelineBodyHash = "1".repeat(64),
                datasourceName = "warehouse_pg",
                expression = "amount > 0\r\n",
            )

        val encoded = family.encode(def, 1)
        val decoded = family.decode(encoded, 1)
        decoded shouldBe def
        family.identity(workspace, def).key shouldBe LogicalObjectKey.of("a/b", "c")
        family.version(def) shouldBe 1
        family.name(def) shouldBe "a/b::c"
        family.displayName(def) shouldBe def.displayName
        family.digest(decoded, 1) shouldBe family.digest(def, 1)
        family.pins(workspace, def).single().family shouldBe FamilyKey.PIPELINE
        family.requirements(workspace, def).single().kind shouldBe co.datapipelines.dependencies.LocalRequirement.KIND_DATASOURCE
        family.impact(workspace, def).uncertain shouldBe true
        family.activation(workspace, def).requiresApproval shouldBe true

        val spec = spi.fixtureSpec()
        shouldThrow<IllegalArgumentException> {
            family.decode(spec.localFieldRejectionSample, 1)
        }.message shouldContain "undeclared payload fields"
        shouldThrow<IllegalArgumentException> {
            family.decode(encoded, spec.unsupportedFormatVersion)
        }.message shouldContain "unsupported format version"
        shouldThrow<IllegalArgumentException> {
            family.encode(def, spec.unsupportedFormatVersion)
        }.message shouldContain "unsupported format version"
        shouldThrow<IllegalArgumentException> {
            family.decode(encoded, 1, CodecLimits(maxBytes = 10))
        }.message shouldContain "exceeds codec limit"
        shouldThrow<IllegalArgumentException> {
            family.decode(ByteArray(0), 1)
        }
        shouldThrow<IllegalArgumentException> {
            family.decode("""{"namespace":"a","namespace":"b"}""".toByteArray(StandardCharsets.UTF_8), 1)
        }.message shouldContain "duplicate JSON field"
        shouldThrow<IllegalArgumentException> {
            family.decode("""{"namespace":{"nested":1}}""".toByteArray(StandardCharsets.UTF_8), 1)
        }
        shouldThrow<IllegalArgumentException> {
            family.decode("""{"namespace":"a"} trailing""".toByteArray(StandardCharsets.UTF_8), 1)
        }
    }

    @Test
    fun `graph provider resolves stored composite rules and emits pipeline and datasource references`() {
        val spec = spi.fixtureSpec()
        val first = spec.sampleRecords.first()
        val bridge = SingleRecordBridge(first.key, first.version, first.payloadBytes)
        val descriptor = spi.createGraphDescriptor(bridge)
        val ctx =
            ResolveContext(
                workspaceId = workspace.workspaceId,
                snapshot = co.datapipelines.dependencies.MetadataSnapshot.SINGLE_REPEATABLE_READ,
                purpose = co.datapipelines.dependencies.Purpose.RELEASE_PLANNING,
                authority = co.datapipelines.dependencies.Authority.System,
                deadline =
                    co.datapipelines.dependencies.Deadline
                        .none(),
                readIsolation = co.datapipelines.dependencies.ReadIsolation.NONE,
            )

        val encodedKey = first.key.encode()
        val lookupScope = LookupScope(workspace.workspaceId)
        val presentReq =
            ObjectRequest(ObjectAddress(CompositeRuleFamily.KEY, lookupScope, encodedKey), Selector.ExactVersion(1))
        val missingReq = ObjectRequest(ObjectAddress(CompositeRuleFamily.KEY, lookupScope, "bad"), Selector.ExactVersion(1))
        val entityReq = ObjectRequest(ObjectAddress(CompositeRuleFamily.KEY, lookupScope, encodedKey), Selector.Entity)

        val resolvedMap = descriptor.provider.resolveMany(listOf(presentReq, missingReq, entityReq), ctx)
        val resolved = resolvedMap[presentReq] as Outcome.Resolved<*>
        resolvedMap[missingReq] shouldBe Outcome.Missing
        resolvedMap[entityReq] shouldBe Outcome.Unsupported

        @Suppress("UNCHECKED_CAST")
        val refs = (descriptor.provider as co.datapipelines.dependencies.DependencyProvider<Any>).outgoing(resolved)
        refs.map { it.request.address.family } shouldBe listOf(FamilyKey.PIPELINE, FamilyKey.DATASOURCE)
    }

    private class StubAdapterFactory : ExtensionStorageAdapterFactory {
        override fun <T : Any> create(config: ExtensionAdapterConfig<T>): PromotableStoragePort<T> =
            object : PromotableStoragePort<T> {
                override fun listStoredObjects(scope: OwnerScope): List<StoredObjectSummary> = emptyList()

                override fun listReleasedVersions(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                ): List<StoredReleaseSummary> = emptyList()

                override fun readReleased(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): T? = null

                override fun existsByName(
                    scope: OwnerScope,
                    name: String,
                ): Boolean = false

                override fun findStoredVersion(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): StoredVersionState? = null

                override fun findPointer(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                ): StoredPointerState? = null

                override fun resolvePinTarget(
                    scope: OwnerScope,
                    lookupKey: String,
                ): ScopedObjectKey? = null

                override fun validate(
                    scope: OwnerScope,
                    definition: T,
                ) = config.validate(scope, definition)

                override fun saveRelease(
                    context: SaveContext,
                    definition: T,
                    expectedHash: String,
                ): SaveOutcome = SaveOutcome.Added(config.versionOf(definition), true, null)

                override fun setPointerIfNone(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): Boolean = true
            }
    }

    private class SingleRecordBridge(
        private val key: LogicalObjectKey,
        private val version: Int,
        private val bytes: ByteArray,
    ) : ExtensionStorageBridge {
        override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> = emptyList()

        override fun listReleasedVersions(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): List<StoredReleaseSummary> = emptyList()

        override fun readReleasedBytes(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): ByteArray? = if (key.key == this.key && version == this.version) bytes else null

        override fun existsByName(
            scope: OwnerScope,
            name: String,
        ): Boolean = false

        override fun findStoredVersion(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): StoredVersionState? = null

        override fun findPointer(
            scope: OwnerScope,
            key: ScopedObjectKey,
        ): StoredPointerState? = null

        override fun resolvePinTarget(
            scope: OwnerScope,
            lookupKey: String,
        ): ScopedObjectKey? = null

        override fun insertReleased(write: ExtensionReleaseWrite): Boolean = false

        override fun setPointerIfNone(
            scope: OwnerScope,
            key: ScopedObjectKey,
            version: Int,
        ): Boolean = false
    }
}
