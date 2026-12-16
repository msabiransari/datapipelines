package co.datapipelines.dependencies

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Pure contract tests for [PromotableFamily], [PromotableFamilyDescriptor], [LogicalObjectKey], [VersionedObjectKey],
 * and [PromotableFamilyRegistry] (P01a #1290 A1).
 */
class PromotionFamiliesContractTest {
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000001"))

    @Test
    fun `logical object key uses reversible length-delimited encoding and distinguishes ambiguous concatenations`() {
        val left = LogicalObjectKey.of("a/b", "c")
        val right = LogicalObjectKey.of("a", "b/c")
        val withColons = LogicalObjectKey.of("ns:1:2", "item:3", "日本語")

        left.encode() shouldBe "3:a/b1:c"
        right.encode() shouldBe "1:a3:b/c"
        (left.encode() == right.encode()) shouldBe false
        LogicalObjectKey.decode(left.encode()) shouldBe left
        LogicalObjectKey.decode(right.encode()) shouldBe right
        LogicalObjectKey.decode(withColons.encode()) shouldBe withColons

        // Component-wise unsigned UTF-8 ordering: "a" < "a/b" on first component
        (right < left) shouldBe true
        // Reject malformed encodings
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("") }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("0:") }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("01:a") }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("5:abc") }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("abc") }
    }

    @Test
    fun `versioned object keys order by rank, unsigned UTF-8 components, then numeric version`() {
        val k1 = VersionedObjectKey(FamilyKey.TEMPLATE, 1, ScopedObjectKey(workspace, LogicalObjectKey.of("z")), 10)
        val k2 = VersionedObjectKey(FamilyKey.TEMPLATE, 1, ScopedObjectKey(workspace, LogicalObjectKey.of("z")), 2)
        val k3 = VersionedObjectKey(FamilyKey.TEMPLATE, 1, ScopedObjectKey(workspace, LogicalObjectKey.of("Z")), 1)
        val k4 = VersionedObjectKey(FamilyKey.PIPELINE, 3, ScopedObjectKey(workspace, LogicalObjectKey.of("a")), 1)

        // Unsigned UTF-8: 'Z' (0x5A) < 'z' (0x7A); numeric version: 2 < 10; rank: 1 < 3
        listOf(k1, k4, k2, k3).sorted() shouldContainExactly listOf(k3, k2, k1, k4)
    }

    @Test
    fun `descriptor invariants enforce portable and local-only classification boundaries`() {
        shouldThrow<IllegalArgumentException> {
            portableDescriptor(FamilyKey.TEMPLATE, rank = 0)
        }.message shouldContain "rank must be positive"

        shouldThrow<IllegalArgumentException> {
            portableDescriptor(FamilyKey.TEMPLATE, rank = 1, formats = emptySet())
        }.message shouldContain "at least one positive format version"

        shouldThrow<IllegalArgumentException> {
            portableDescriptor(FamilyKey.TEMPLATE, rank = 1, formats = setOf(0))
        }.message shouldContain "format versions must be positive"

        shouldThrow<IllegalArgumentException> {
            PromotableFamilyDescriptor(
                key = FamilyKey.SCHEDULE,
                classification = TransferClassification.LOCAL_ONLY,
                capabilities = Capabilities.NONE,
                rank = 901,
                label = "Schedule",
                pluralLabel = "Schedules",
                supportedFormatVersions = setOf(1),
                errorPrefix = "schedule",
                supportedPinTargets = emptySet(),
                groupingPolicy = GroupingPolicy.NONE,
            )
        }.message shouldContain "must not declare portable format versions"

        shouldThrow<IllegalArgumentException> {
            PromotableFamilyDescriptor(
                key = FamilyKey.SCHEDULE,
                classification = TransferClassification.LOCAL_ONLY,
                capabilities = Capabilities.NONE,
                rank = 901,
                label = "Schedule",
                pluralLabel = "Schedules",
                supportedFormatVersions = emptySet(),
                errorPrefix = "schedule",
                supportedPinTargets = setOf(FamilyKey.PIPELINE),
                groupingPolicy = GroupingPolicy.NONE,
            )
        }.message shouldContain "must not declare portable pin targets"
    }

    @Test
    fun `registry validates 1-to-1 declarations, providers, ranks, built-ins, pin targets and local-only refusal`() {
        val (declarations, providers, graphs) = fullBuiltInSet()
        val registry = PromotableFamilyRegistry.assemble(declarations, providers, graphs, requireBuiltIns = true)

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
        registry.negotiateFormat(FamilyKey.PIPELINE, setOf(1, 2)) shouldBe 1
        registry.validatePin(FamilyKey.PIPELINE, FamilyKey.TEMPLATE)

        // LOCAL_ONLY cannot be exported, selected or pinned
        shouldThrow<IllegalArgumentException> { registry.requirePortable(FamilyKey.SCHEDULE) }
            .message shouldContain "LOCAL_ONLY"
        shouldThrow<IllegalArgumentException> { registry.requirePortable(FamilyKey.DATASOURCE) }
            .message shouldContain "LOCAL_ONLY"
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey.PIPELINE, FamilyKey.DATASOURCE) }
            .message shouldContain "LOCAL_ONLY"
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey.PIPELINE, FamilyKey("unregistered_kind")) }
            .message shouldContain "not a registered family"
        shouldThrow<UnsupportedOperationException> { registry.require(FamilyKey.SCHEDULE).decode(ByteArray(0), 1) }
            .message shouldContain "LOCAL_ONLY"
    }

    @Test
    fun `registry refuses duplicate keys, missing or stray providers, duplicate ranks, bad pins and missing built-ins`() {
        val (declarations, providers, graphs) = fullBuiltInSet()

        // Duplicate declaration
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations + declarations.first(), providers, graphs)
        }.message shouldContain "duplicate family declaration"

        // Missing provider
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations, providers.drop(1), graphs)
        }.message shouldContain "declared family missing provider"

        // Stray provider
        val extDecl = portableDescriptor(FamilyKey("rank7_ext"), rank = 7, pinTargets = setOf(FamilyKey.PIPELINE))
        val extProvider = StubPortableFamily(extDecl)
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations, providers + extProvider, graphs)
        }.message shouldContain "undeclared family provider"

        // Duplicate rank
        val dupRankDecl = portableDescriptor(FamilyKey("rank7_ext"), rank = 3)
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(
                declarations + dupRankDecl,
                providers + StubPortableFamily(dupRankDecl),
                requireBuiltIns = true,
            )
        }.message shouldContain "duplicate family rank 3"

        // Unregistered pin target
        val badPinDecl = portableDescriptor(FamilyKey("rank7_ext"), rank = 7, pinTargets = setOf(FamilyKey("ghost")))
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations + badPinDecl, providers + StubPortableFamily(badPinDecl), requireBuiltIns = true)
        }.message shouldContain "unregistered pin target 'ghost'"

        // Missing built-in
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations.drop(1), providers.drop(1), requireBuiltIns = true)
        }.message shouldContain "missing required built-in family declarations"

        // Explicitly declared extension succeeds with matching graph descriptor
        val extGraph = FakeFamily(extDecl.key, capabilities = extDecl.capabilities).descriptor()
        val extended = PromotableFamilyRegistry.assemble(declarations + extDecl, providers + extProvider, graphs + extGraph)
        extended.portableKeys.last() shouldBe extDecl.key
        extended.toGraphRegistry().keys.contains(extDecl.key) shouldBe true
    }

    @Test
    fun `impact and activation defaults stay conservative without implicit unchanged-access claims`() {
        val decl = portableDescriptor(FamilyKey("rank7_ext"), rank = 7)
        val family = StubPortableFamily(decl)
        family.impact(workspace, "def").uncertain shouldBe true
        family.activation(workspace, "def").requiresApproval shouldBe true
    }

    private fun fullBuiltInSet(): Triple<List<PromotableFamilyDescriptor>, List<PromotableFamily<*>>, List<FamilyDescriptor<*>>> {
        val declarations =
            listOf(
                portableDescriptor(
                    FamilyKey.TEMPLATE,
                    1,
                    pinTargets = setOf(FamilyKey.TEMPLATE),
                    grouping = GroupingPolicy.SAME_FAMILY_TIED,
                ),
                portableDescriptor(FamilyKey.PARAMETER_SET, 2, pinTargets = setOf(FamilyKey.TEMPLATE)),
                portableDescriptor(
                    FamilyKey.PIPELINE,
                    3,
                    pinTargets = setOf(FamilyKey.TEMPLATE, FamilyKey.PIPELINE),
                    grouping = GroupingPolicy.SAME_FAMILY_TIED,
                ),
                portableDescriptor(FamilyKey.VISUALIZATION, 4, pinTargets = setOf(FamilyKey.TEMPLATE)),
                portableDescriptor(
                    FamilyKey.DASHBOARD,
                    5,
                    pinTargets = setOf(FamilyKey.TEMPLATE, FamilyKey.PARAMETER_SET, FamilyKey.PIPELINE, FamilyKey.VISUALIZATION),
                ),
                portableDescriptor(FamilyKey.API_ENDPOINT, 6, pinTargets = setOf(FamilyKey.PIPELINE)),
                localOnlyDescriptor(FamilyKey.SCHEDULE, 901),
                localOnlyDescriptor(FamilyKey.DATASOURCE, 902),
            )
        val providers =
            declarations.map { decl ->
                if (decl.classification == TransferClassification.PORTABLE) {
                    StubPortableFamily(decl)
                } else {
                    LocalOnlyPromotableFamily(decl)
                }
            }
        val graphs = declarations.map { FakeFamily(it.key, capabilities = it.capabilities).descriptor() }
        return Triple(declarations, providers, graphs)
    }

    private fun portableDescriptor(
        key: FamilyKey,
        rank: Int,
        formats: Set<Int> = setOf(1),
        pinTargets: Set<FamilyKey> = emptySet(),
        grouping: GroupingPolicy = GroupingPolicy.SINGLE_OBJECT,
    ) = PromotableFamilyDescriptor(
        key = key,
        classification = TransferClassification.PORTABLE,
        capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT),
        rank = rank,
        label = key.wire,
        pluralLabel = "${key.wire}s",
        supportedFormatVersions = formats,
        errorPrefix = key.wire,
        supportedPinTargets = pinTargets,
        groupingPolicy = grouping,
    )

    private fun localOnlyDescriptor(
        key: FamilyKey,
        rank: Int,
    ) = PromotableFamilyDescriptor(
        key = key,
        classification = TransferClassification.LOCAL_ONLY,
        capabilities = Capabilities.NONE,
        rank = rank,
        label = key.wire,
        pluralLabel = "${key.wire}s",
        supportedFormatVersions = emptySet(),
        errorPrefix = key.wire,
        supportedPinTargets = emptySet(),
        groupingPolicy = GroupingPolicy.NONE,
    )

    private class StubPortableFamily(
        override val descriptor: PromotableFamilyDescriptor,
    ) : PromotableFamily<String> {
        override val storage: PromotableStoragePort<String> =
            object : PromotableStoragePort<String> {
                override fun listStoredObjects(scope: OwnerScope): List<StoredObjectSummary> = emptyList()

                override fun listReleasedVersions(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                ): List<StoredReleaseSummary> = emptyList()

                override fun readReleased(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): String? = null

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
                    definition: String,
                ) = Unit

                override fun saveRelease(
                    context: SaveContext,
                    definition: String,
                    expectedHash: String,
                ): SaveOutcome = SaveOutcome.Added(1, true, 1)

                override fun setPointerIfNone(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): Boolean = false
            }

        override fun identity(
            scope: OwnerScope,
            definition: String,
        ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition))

        override fun version(definition: String): Int = 1

        override fun name(definition: String): String = definition

        override fun encode(
            definition: String,
            formatVersion: Int,
        ): ByteArray = definition.toByteArray(Charsets.UTF_8)

        override fun decode(
            bytes: ByteArray,
            formatVersion: Int,
            limits: CodecLimits,
        ): String = String(bytes, Charsets.UTF_8)

        override fun digest(
            definition: String,
            formatVersion: Int,
        ): String = PortableDigests.sha256Hex(encode(definition, formatVersion))

        override fun pins(
            scope: OwnerScope,
            definition: String,
        ): List<ExactPin> = emptyList()

        override fun requirements(
            scope: OwnerScope,
            definition: String,
        ): List<LocalRequirement> = emptyList()

        override fun impact(
            scope: OwnerScope,
            definition: String,
        ): ImpactFacts = ImpactFacts.UNCERTAIN

        override fun activation(
            scope: OwnerScope,
            definition: String,
        ): ActivationConstraints = ActivationConstraints.CONSERVATIVE
    }
}
