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

    @Test
    fun `storage port types and extension SPI value types enforce invariants and equality`() {
        val ws = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000055"))
        val actor = UUID.fromString("00000000-0000-0000-0000-000000000056")
        val key = LogicalObjectKey.of("ns", "code")
        val scoped = ScopedObjectKey(ws, key)

        PointerState.fromWire("release") shouldBe PointerState.RELEASE
        PointerState.fromWire("other") shouldBe PointerState.OTHER
        PointerState.fromWire("none") shouldBe PointerState.NONE
        shouldThrow<IllegalArgumentException> { PointerState.fromWire("invalid") }

        val summary = StoredObjectSummary(FamilyKey.PIPELINE, scoped, "id1", "p1", "P1", 2, "h", PointerState.RELEASE, 1)
        summary.legacy shouldBe false
        shouldThrow<IllegalArgumentException> { summary.copy(newestVersion = 0) }
        shouldThrow<IllegalArgumentException> { summary.copy(legacyId = "") }
        shouldThrow<IllegalArgumentException> { summary.copy(name = "") }
        shouldThrow<IllegalArgumentException> { summary.copy(currentVersion = 0) }
        shouldThrow<IllegalArgumentException> { summary.copy(currentVersion = null) }

        StoredReleaseSummary(1, "h", "p1").version shouldBe 1
        shouldThrow<IllegalArgumentException> { StoredReleaseSummary(0, "h", "p1") }
        StoredVersionState(true, "h").bodyHash shouldBe "h"
        StoredPointerState(1).currentVersion shouldBe 1
        SaveOutcome.Added(1, true, 1).version shouldBe 1
        SaveOutcome.Unchanged(1, 1).servingVersion shouldBe 1
        SaveOutcome.Conflict("c", "m", mapOf("k" to "v")).details["k"] shouldBe "v"
        SaveContext(ws, actor, "prep").prepared shouldBe "prep"

        val req = LocalRequirement(LocalRequirement.KIND_DATASOURCE, "wh")
        shouldThrow<IllegalArgumentException> { LocalRequirement("", "wh") }
        shouldThrow<IllegalArgumentException> { LocalRequirement("ds", "") }
        val pin = ExactPin(FamilyKey.PIPELINE, scoped, "p1", 1, "h")
        pin.lookupKey shouldBe "p1"
        shouldThrow<IllegalArgumentException> { pin.copy(lookupKey = "") }
        shouldThrow<IllegalArgumentException> { pin.copy(version = 0) }
        shouldThrow<IllegalArgumentException> { pin.copy(bodyHash = "") }
    }

    @Test
    fun `extension SPI records compare byte arrays by content and support adapter configs`() {
        val ws = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000055"))
        val actor = UUID.fromString("00000000-0000-0000-0000-000000000056")
        val key = LogicalObjectKey.of("ns", "code")
        val scoped = ScopedObjectKey(ws, key)
        val req = LocalRequirement(LocalRequirement.KIND_DATASOURCE, "wh")

        val write1 = ExtensionReleaseWrite(ws, scoped, "n", "d", 1, "h", byteArrayOf(1, 2), actor)
        val write2 = ExtensionReleaseWrite(ws, scoped, "n", "d", 1, "h", byteArrayOf(1, 2), actor)
        (write1 == write2) shouldBe true
        (write1 == write1) shouldBe true
        (write1.equals("other")) shouldBe false
        write1.hashCode() shouldBe write2.hashCode()
        (write1 == write2.copy(payloadBytes = byteArrayOf(9))) shouldBe false

        val rec1 = ExtensionFixtureRecord(key, "n", "d", 1, 1, byteArrayOf(3), "h", "p1", 1, req)
        val rec2 = ExtensionFixtureRecord(key, "n", "d", 1, 1, byteArrayOf(3), "h", "p1", 1, req)
        (rec1 == rec2) shouldBe true
        (rec1 == rec1) shouldBe true
        (rec1.equals("x")) shouldBe false
        rec1.hashCode() shouldBe rec2.hashCode()
        (rec1 == rec2.copy(payloadBytes = byteArrayOf(4))) shouldBe false

        val spec1 = ExtensionFixtureSpec("t", "tv", key to LogicalObjectKey.of("ns2", "c"), listOf(rec1), byteArrayOf(5), 2)
        val spec2 = ExtensionFixtureSpec("t", "tv", key to LogicalObjectKey.of("ns2", "c"), listOf(rec1), byteArrayOf(5), 2)
        (spec1 == spec2) shouldBe true
        (spec1 == spec1) shouldBe true
        (spec1.equals("x")) shouldBe false
        spec1.hashCode() shouldBe spec2.hashCode()
        (spec1 == spec2.copy(localFieldRejectionSample = byteArrayOf(6))) shouldBe false

        val cfg =
            ExtensionAdapterConfig<String>(
                conflictCode = "code",
                identityOf = { s, _ -> ScopedObjectKey(s, key) },
                versionOf = { 1 },
                nameOf = { it },
                displayNameOf = { it },
                decode = { "" },
                encode = { ByteArray(0) },
                validate = { _, _ -> },
            )
        cfg.conflictCode shouldBe "code"
    }

    @Test
    fun `identity decoding, local-only family refusals, and registry helpers cover error and lookup branches`() {
        val ws1 = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000001"))
        val ws2 = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000002"))
        val depKey = ScopedObjectKey(OwnerScope.Deployment, LogicalObjectKey.of("a"))
        val wsKey1 = ScopedObjectKey(ws1, LogicalObjectKey.of("a"))
        val wsKey2 = ScopedObjectKey(ws2, LogicalObjectKey.of("a"))
        (depKey < wsKey1) shouldBe true
        (wsKey1 > depKey) shouldBe true
        (wsKey1 < wsKey2) shouldBe true

        LogicalObjectKey.decodeOrNull("") shouldBe null
        LogicalObjectKey.decodeOrNull("abc") shouldBe null
        LogicalObjectKey.decodeOrNull("-1:a") shouldBe null
        LogicalObjectKey.decodeOrNull("5:ab") shouldBe null
        LogicalObjectKey.decodeOrNull("1:aX") shouldBe null
        shouldThrow<IllegalArgumentException> { LogicalObjectKey.decode("bad") }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey(emptyList()) }
        shouldThrow<IllegalArgumentException> { LogicalObjectKey(listOf("")) }
        shouldThrow<IllegalArgumentException> { VersionedObjectKey(FamilyKey.PIPELINE, 0, wsKey1, 1) }
        shouldThrow<IllegalArgumentException> { VersionedObjectKey(FamilyKey.PIPELINE, 1, wsKey1, 0) }
        PortableDigests.sha256Hex("hello".toByteArray()).length shouldBe 64

        val (declarations, providers, graphs) = fullBuiltInSet()
        val registry = PromotableFamilyRegistry.assemble(declarations, providers, graphs)
        registry.all.size shouldBe 8
        registry.keys.size shouldBe 8
        registry.descriptor(FamilyKey.TEMPLATE)?.errorCode("bad") shouldBe "template.bad"
        registry.descriptor(FamilyKey.TEMPLATE)?.highestFormatVersion() shouldBe 1
        registry.isLocalOnly(FamilyKey.SCHEDULE) shouldBe true
        registry.isPortable(FamilyKey.TEMPLATE) shouldBe true
        registry.rankOf(FamilyKey.PIPELINE) shouldBe 3
        registry.negotiateFormat(FamilyKey.PIPELINE, setOf(1, 2)) shouldBe 1
        registry.negotiateFormat(FamilyKey.PIPELINE, setOf(9)) shouldBe null
        shouldThrow<IllegalArgumentException> { registry.require(FamilyKey("absent")) }
        shouldThrow<IllegalArgumentException> { registry.rankOf(FamilyKey("absent")) }
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey("absent"), FamilyKey.TEMPLATE) }

        val local = registry.require(FamilyKey.SCHEDULE) as LocalOnlyPromotableFamily
        shouldThrow<IllegalArgumentException> { LocalOnlyPromotableFamily(declarations.first()) }
        shouldThrow<UnsupportedOperationException> { local.identity(ws1, "x") }
        shouldThrow<UnsupportedOperationException> { local.version("x") }
        shouldThrow<UnsupportedOperationException> { local.name("x") }
        shouldThrow<UnsupportedOperationException> { local.displayName("x") }
        shouldThrow<UnsupportedOperationException> { local.encode("x", 1) }
        shouldThrow<UnsupportedOperationException> { local.digest("x", 1) }
        shouldThrow<UnsupportedOperationException> { local.pins(ws1, "x") }
        shouldThrow<UnsupportedOperationException> { local.requirements(ws1, "x") }
        local.impact(ws1, "x") shouldBe ImpactFacts.UNCERTAIN
        local.activation(ws1, "x") shouldBe ActivationConstraints.CONSERVATIVE

        val stubPort = (providers.first() as StubPortableFamily).storage
        stubPort.precheckAbsent(ws1, listOf("a"), UUID.randomUUID()) shouldBe listOf(null)
        stubPort.lockForSave(ws1, listOf(wsKey1))
        (providers.first() as StubPortableFamily).displayName("x") shouldBe "x"
        registry.portable.size shouldBe 6
        registry.localOnly.size shouldBe 2
        registry.toGraphRegistry().keys.size shouldBe 8
        registry.descriptor(FamilyKey("absent")) shouldBe null
        registry.validatePin(FamilyKey.PIPELINE, FamilyKey.TEMPLATE)
        shouldThrow<IllegalArgumentException> { registry.validatePin(FamilyKey.TEMPLATE, FamilyKey.PIPELINE) }
    }

    @Test
    fun `descriptor and registry invariants refuse invalid capabilities, grouping, local-only pin targets and graph mismatches`() {
        val portable = portableDescriptor(FamilyKey("ext_one"), 7)
        val local = localOnlyDescriptor(FamilyKey("ext_loc"), 903)
        shouldThrow<IllegalArgumentException> {
            portable.copy(capabilities = Capabilities(ReleaseCapability.NONE, PromotionCapability.VERSIONED_ARTIFACT))
        }
        shouldThrow<IllegalArgumentException> {
            portable.copy(capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.NONE))
        }
        shouldThrow<IllegalArgumentException> { portable.copy(groupingPolicy = GroupingPolicy.NONE) }
        shouldThrow<IllegalArgumentException> {
            local.copy(capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT))
        }
        shouldThrow<IllegalArgumentException> { local.copy(groupingPolicy = GroupingPolicy.SINGLE_OBJECT) }

        val (declarations, providers, graphs) = fullBuiltInSet()
        // Missing graph descriptor
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations, providers, graphs.drop(1))
        }.message shouldContain "missing graph descriptor"
        // Stray graph descriptor
        val extraGraph = FakeFamily(FamilyKey("stray_graph")).descriptor()
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations, providers, graphs + extraGraph)
        }.message shouldContain "undeclared graph descriptor"
        // Graph capability mismatch
        val badCapGraph =
            FakeFamily(
                FamilyKey.SCHEDULE,
                capabilities = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT),
            ).descriptor()
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations, providers, graphs.filterNot { it.key == FamilyKey.SCHEDULE } + badCapGraph)
        }.message shouldContain "expected"
        // Local-only pin target declared by portable family
        val badPin = portable.copy(supportedPinTargets = setOf(FamilyKey.SCHEDULE))
        shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declarations + badPin, providers + StubPortableFamily(badPin), emptyList())
        }.message shouldContain "LOCAL_ONLY pin target"
    }

    @Test
    fun `a usable assembly refuses a read-only port, a provider at odds with its declaration and a misplaced storage port`() {
        val (declarations, providers, graphs) = fullBuiltInSet()

        fun refusal(
            declared: List<PromotableFamilyDescriptor> = declarations,
            provided: List<PromotableFamily<*>> = providers,
            usable: Boolean = false,
        ) = shouldThrow<IllegalArgumentException> {
            PromotableFamilyRegistry.assemble(declared, provided, graphs, requireUsableStorage = usable)
        }.message

        refusal(usable = true) shouldContain "portable family 'template' provides a read-only storage port"
        val relabelled = StubPortableFamily(declarations.first().copy(label = "Other"))
        refusal(provided = listOf(relabelled) + providers.drop(1)) shouldContain "disagrees with its declaration"
        val storing = StubPortableFamily(declarations.last())
        refusal(provided = providers.dropLast(1) + storing) shouldContain "local-only family 'datasource' must not provide a storage port"
        val unstored = LocalOnlyPromotableFamily(declarations.last())
        val bare =
            object : PromotableFamily<Any> by unstored {
                override val descriptor = declarations.first()
            }
        refusal(provided = listOf(bare) + providers.drop(1)) shouldContain "portable family 'template' must provide a non-null storage port"
        val schedule = declarations.single { it.key == FamilyKey.SCHEDULE }
        val promoted = portableDescriptor(schedule.key, schedule.rank)
        refusal(
            declared = declarations - schedule + promoted,
            provided = providers.filterNot { it.descriptor == schedule } + StubPortableFamily(promoted),
        ) shouldContain "built-in family 'schedule' declares"
    }

    @Test
    fun `a storage port that cannot meter its own rows counts each row it returns, once`() {
        val key = ScopedObjectKey(workspace, LogicalObjectKey.of("a"))
        val object1 = StoredObjectSummary(FamilyKey.TEMPLATE, key, "a", "a", "a", 2, "h", PointerState.RELEASE, 2)
        val stored = listOf(object1, object1.copy(legacyId = "b"))
        val port = StubPortableFamily(portableDescriptor(FamilyKey.TEMPLATE, 1), stored).storage
        var units = 0

        port.listStoredObjects(workspace) { units++ } shouldBe stored

        units shouldBe 2
        port.isSaveCapable shouldBe false
        port.precheckAbsent(workspace, listOf("x", "y"), UUID(0L, 1L)) shouldBe listOf(null, null)
    }

    private class StubPortableFamily(
        override val descriptor: PromotableFamilyDescriptor,
        private val stored: List<StoredObjectSummary> = emptyList(),
    ) : PromotableFamily<String> {
        override val storage: PromotableStoragePort<String> =
            object : PromotableStoragePort<String> {
                override fun listStoredObjects(scope: OwnerScope): List<StoredObjectSummary> = stored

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
