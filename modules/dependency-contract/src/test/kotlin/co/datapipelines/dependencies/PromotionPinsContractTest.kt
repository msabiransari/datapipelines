package co.datapipelines.dependencies

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Pure Kotlin/JDK contract tests for [DeclaredPin], [WirePin], [PromotionPinView], [LayeredPromotionPinView], and
 * [PromotionPinResolver] (#1291 D1).
 */
class PromotionPinsContractTest {
    private val ws = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000101"))
    private val otherWs = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000202"))
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)
    private val hashC = "c".repeat(64)
    private val pipeUuid = UUID.fromString("11111111-1111-1111-1111-111111111111")
    private val pipeUuidOther = UUID.fromString("22222222-2222-2222-2222-222222222222")
    private val pipeUuid2 = UUID.fromString("33333333-3333-3333-3333-333333333333")

    @Test
    fun `visibility, pin types and overlay invariants validate inputs`() {
        ReleaseVisibility.fromWire("eligible") shouldBe ReleaseVisibility.ELIGIBLE
        ReleaseVisibility.fromWire("staged") shouldBe ReleaseVisibility.STAGED
        shouldThrow<IllegalArgumentException> { ReleaseVisibility.fromWire("draft") }

        shouldThrow<IllegalArgumentException> { DeclaredPin(FamilyKey.TEMPLATE, "", 1) }
        shouldThrow<IllegalArgumentException> { DeclaredPin(FamilyKey.TEMPLATE, "t", 0) }
        shouldThrow<IllegalArgumentException> { DeclaredPin(FamilyKey.TEMPLATE, "t", 1, assertedBodyHash = "") }

        shouldThrow<IllegalArgumentException> { WirePin(FamilyKey.TEMPLATE, LogicalObjectKey.of("t"), 0, hashA) }
        shouldThrow<IllegalArgumentException> { WirePin(FamilyKey.TEMPLATE, LogicalObjectKey.of("t"), 1, "") }

        val key = ScopedObjectKey(ws, LogicalObjectKey.of("t"))
        shouldThrow<IllegalArgumentException> { ResolvedPinRelease(FamilyKey.TEMPLATE, key, 0, hashA, ReleaseVisibility.ELIGIBLE) }
        shouldThrow<IllegalArgumentException> { ResolvedPinRelease(FamilyKey.TEMPLATE, key, 1, "", ReleaseVisibility.ELIGIBLE) }

        shouldThrow<IllegalArgumentException> { OverlayPinEntry(FamilyKey.TEMPLATE, key, "", 1, hashA, ReleaseVisibility.STAGED) }
        shouldThrow<IllegalArgumentException> { OverlayPinEntry(FamilyKey.TEMPLATE, key, "t", 0, hashA, ReleaseVisibility.STAGED) }
        shouldThrow<IllegalArgumentException> { OverlayPinEntry(FamilyKey.TEMPLATE, key, "t", 1, "", ReleaseVisibility.STAGED) }

        val emptyBase = emptyView(ws)
        val layered = LayeredPromotionPinView(emptyBase)
        shouldThrow<IllegalArgumentException> {
            layered.recordVerified(
                OverlayPinEntry(
                    FamilyKey.TEMPLATE,
                    ScopedObjectKey(otherWs, LogicalObjectKey.of("t")),
                    "t",
                    1,
                    hashA,
                    ReleaseVisibility.STAGED,
                ),
            )
        }
    }

    @Test
    fun `send resolution combines eligible, staged-only and fallback projections`() {
        val tplKey = ScopedObjectKey(ws, LogicalObjectKey.of("acme/lib"))
        val pipeKey = ScopedObjectKey(ws, LogicalObjectKey.of(pipeUuid.toString()))
        val base =
            inMemoryView(
                scope = ws,
                identities = mapOf((FamilyKey.TEMPLATE to "acme/lib") to tplKey),
                releases =
                    mapOf(
                        Triple(FamilyKey.TEMPLATE, tplKey, 1) to
                            ResolvedPinRelease(FamilyKey.TEMPLATE, tplKey, 1, hashA, ReleaseVisibility.ELIGIBLE),
                    ),
            )
        val staged =
            LayeredPromotionPinView(
                base,
                listOf(OverlayPinEntry(FamilyKey.PIPELINE, pipeKey, "orders", 2, hashB, ReleaseVisibility.STAGED)),
            )
        val declared =
            listOf(
                DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 1, directKey = LogicalObjectKey.of("acme/lib")),
                DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 1, directKey = LogicalObjectKey.of("acme/lib")),
                DeclaredPin(FamilyKey.PIPELINE, "orders", 2, assertedBodyHash = hashB),
            )

        val resolved = PromotionPinResolver.resolveForSend(staged, declared).shouldBeInstanceOf<PinSendResolution.Resolved>()
        resolved.pins.map { it.wirePin } shouldContainExactly
            listOf(
                WirePin(FamilyKey.TEMPLATE, LogicalObjectKey.of("acme/lib"), 1, hashA),
                WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeUuid.toString()), 2, hashB),
            )
        resolved.anyStagedOnly shouldBe true

        val mismatch =
            PromotionPinResolver
                .resolveForSend(
                    staged,
                    listOf(DeclaredPin(FamilyKey.PIPELINE, "orders", 2, assertedBodyHash = hashC)),
                ).shouldBeInstanceOf<PinSendResolution.AssertedHashMismatch>()
        mismatch.actualBodyHash shouldBe hashB

        PromotionPinResolver
            .resolveForSend(staged, listOf(DeclaredPin(FamilyKey.PIPELINE, "missing", 1)))
            .shouldBeInstanceOf<PinSendResolution.Unresolved>()

        PromotionPinResolver
            .resolveForSend(staged, listOf(DeclaredPin(FamilyKey.PIPELINE, "orders", 9)))
            .shouldBeInstanceOf<PinSendResolution.Unresolved>()

        val fallback =
            PromotionPinResolver.resolveExactPinsWithFallback(
                base,
                listOf(
                    DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 1, directKey = LogicalObjectKey.of("acme/lib")),
                    DeclaredPin(FamilyKey.PIPELINE, "missing", 1),
                    DeclaredPin(FamilyKey.PIPELINE, "with_assert", 1, assertedBodyHash = hashC),
                ),
            )
        fallback[0].bodyHash shouldBe hashA
        fallback[1].bodyHash shouldBe PromotionPinResolver.UNRESOLVED_HASH
        fallback[1].key.key shouldBe LogicalObjectKey.of("missing")
        fallback[2].bodyHash shouldBe hashC
    }

    @Test
    fun `structural verification checks missing, duplicates, counts, multisets, direct keys, asserted hashes and registry policy`() {
        val registry = minimalRegistry()
        val tplDeclared = DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 1, directKey = LogicalObjectKey.of("acme/lib"))
        val pipeDeclared = DeclaredPin(FamilyKey.PIPELINE, "orders", 1, assertedBodyHash = hashB)
        val tplWire = WirePin(FamilyKey.TEMPLATE, LogicalObjectKey.of("acme/lib"), 1, hashA)
        val pipeWire = WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeUuid.toString()), 1, hashB)

        PromotionPinResolver.verifyStructural(FamilyKey.PIPELINE, registry, listOf(tplDeclared), null) shouldBe StructuralPinResult.Missing
        PromotionPinResolver.verifyStructural(
            FamilyKey.PIPELINE,
            registry,
            listOf(tplDeclared, pipeDeclared),
            listOf(tplWire, pipeWire),
        ) shouldBe
            StructuralPinResult.Valid

        // Duplicate wire pin
        PromotionPinResolver
            .verifyStructural(FamilyKey.PIPELINE, registry, listOf(tplDeclared, pipeDeclared), listOf(tplWire, tplWire))
            .shouldBeInstanceOf<StructuralPinResult.Mismatch>()

        // Count mismatch
        PromotionPinResolver
            .verifyStructural(FamilyKey.PIPELINE, registry, listOf(tplDeclared), emptyList())
            .shouldBeInstanceOf<StructuralPinResult.Mismatch>()

        // Multiset mismatch (different version)
        PromotionPinResolver
            .verifyStructural(FamilyKey.PIPELINE, registry, listOf(tplDeclared), listOf(tplWire.copy(version = 2)))
            .shouldBeInstanceOf<StructuralPinResult.Mismatch>()

        // Wrong directKey
        PromotionPinResolver
            .verifyStructural(
                FamilyKey.PIPELINE,
                registry,
                listOf(tplDeclared),
                listOf(tplWire.copy(identity = LogicalObjectKey.of("other"))),
            ).shouldBeInstanceOf<StructuralPinResult.Mismatch>()

        // Asserted hash mismatch (both directKey and non-directKey)
        PromotionPinResolver
            .verifyStructural(
                FamilyKey.PIPELINE,
                registry,
                listOf(tplDeclared.copy(assertedBodyHash = hashC)),
                listOf(tplWire),
            ).shouldBeInstanceOf<StructuralPinResult.Mismatch>()
        PromotionPinResolver
            .verifyStructural(FamilyKey.PIPELINE, registry, listOf(pipeDeclared), listOf(pipeWire.copy(bodyHash = hashC)))
            .shouldBeInstanceOf<StructuralPinResult.Mismatch>()

        // Unsupported target family
        PromotionPinResolver
            .verifyStructural(
                FamilyKey.TEMPLATE,
                registry,
                listOf(DeclaredPin(FamilyKey.PIPELINE, "orders", 1)),
                listOf(pipeWire),
            ).shouldBeInstanceOf<StructuralPinResult.Mismatch>()
    }

    @Test
    fun `locked verification supports same-step tied ordering, staged propagation, identity mismatch and version conflict`() {
        val pipe1Key = ScopedObjectKey(ws, LogicalObjectKey.of(pipeUuid.toString()))
        val pipe2Key = ScopedObjectKey(ws, LogicalObjectKey.of(pipeUuid2.toString()))
        val tplKey = ScopedObjectKey(ws, LogicalObjectKey.of("acme/lib"))
        val layered = LayeredPromotionPinView(emptyView(ws))

        // Step order [B1, A1, B2]: B1 recorded first, then A1 resolves B1
        layered.recordVerified(OverlayPinEntry(FamilyKey.PIPELINE, pipe1Key, "b", 1, hashA, ReleaseVisibility.STAGED))
        layered.recordVerified(OverlayPinEntry(FamilyKey.TEMPLATE, tplKey, "acme/lib", 1, hashB, ReleaseVisibility.ELIGIBLE))
        layered.resolveIdentity(FamilyKey.TEMPLATE, "acme/lib", LogicalObjectKey.of("acme/lib")) shouldBe tplKey

        val verified =
            PromotionPinResolver
                .verifyLocked(
                    view = layered,
                    declaredPins =
                        listOf(
                            DeclaredPin(FamilyKey.PIPELINE, "b", 1),
                            DeclaredPin(FamilyKey.TEMPLATE, "acme/lib", 1, directKey = LogicalObjectKey.of("acme/lib")),
                        ),
                    wirePins =
                        listOf(
                            WirePin(FamilyKey.PIPELINE, pipe1Key.key, 1, hashA),
                            WirePin(FamilyKey.TEMPLATE, tplKey.key, 1, hashB),
                        ),
                ).shouldBeInstanceOf<LockedPinResult.Verified>()
        verified.anyStagedOnly shouldBe true

        // Same-(family, version) multiple pins paired accurately; wrong second UUID reported as IdentityMismatch
        layered.recordVerified(OverlayPinEntry(FamilyKey.PIPELINE, pipe2Key, "c", 1, hashC, ReleaseVisibility.ELIGIBLE))
        val idMismatch =
            PromotionPinResolver
                .verifyLocked(
                    view = layered,
                    declaredPins =
                        listOf(
                            DeclaredPin(FamilyKey.PIPELINE, "b", 1),
                            DeclaredPin(FamilyKey.PIPELINE, "c", 1),
                        ),
                    wirePins =
                        listOf(
                            WirePin(FamilyKey.PIPELINE, pipe1Key.key, 1, hashA),
                            WirePin(FamilyKey.PIPELINE, LogicalObjectKey.of(pipeUuidOther.toString()), 1, hashC),
                        ),
                ).shouldBeInstanceOf<LockedPinResult.IdentityMismatch>()
        idMismatch.expectedId shouldBe LogicalObjectKey.of(pipeUuidOther.toString())
        idMismatch.foundId shouldBe pipe2Key.key

        // Missing dependency when version not yet recorded (out-of-order tied step or cycle)
        assertLockedMissingAndConflict(layered, pipe1Key)
    }

    private fun assertLockedMissingAndConflict(
        layered: LayeredPromotionPinView,
        pipe1Key: ScopedObjectKey,
    ) {
        PromotionPinResolver
            .verifyLocked(
                view = layered,
                declaredPins = listOf(DeclaredPin(FamilyKey.PIPELINE, "b", 2)),
                wirePins = listOf(WirePin(FamilyKey.PIPELINE, pipe1Key.key, 2, hashB)),
            ).shouldBeInstanceOf<LockedPinResult.MissingDependency>()

        PromotionPinResolver
            .verifyLocked(
                view = layered,
                declaredPins = listOf(DeclaredPin(FamilyKey.PIPELINE, "absent", 1)),
                wirePins = listOf(WirePin(FamilyKey.PIPELINE, pipe1Key.key, 1, hashA)),
            ).shouldBeInstanceOf<LockedPinResult.MissingDependency>()

        val conflict =
            PromotionPinResolver
                .verifyLocked(
                    view = layered,
                    declaredPins = listOf(DeclaredPin(FamilyKey.PIPELINE, "b", 1)),
                    wirePins = listOf(WirePin(FamilyKey.PIPELINE, pipe1Key.key, 1, hashC)),
                ).shouldBeInstanceOf<LockedPinResult.VersionConflict>()
        conflict.expectedHash shouldBe hashC
        conflict.actualHash shouldBe hashA
    }

    @Test
    fun `local-only family refuses declaredPins`() {
        val local =
            LocalOnlyPromotableFamily(
                PromotableFamilyDescriptor(
                    key = FamilyKey.SCHEDULE,
                    classification = TransferClassification.LOCAL_ONLY,
                    capabilities = Capabilities.NONE,
                    rank = 901,
                    label = "Schedule",
                    pluralLabel = "Schedules",
                    supportedFormatVersions = emptySet(),
                    errorPrefix = "schedule",
                    supportedPinTargets = emptySet(),
                    groupingPolicy = GroupingPolicy.NONE,
                ),
            )
        shouldThrow<UnsupportedOperationException> { local.declaredPins(ws, "x") }
    }

    private fun emptyView(scope: OwnerScope): PromotionPinView = inMemoryView(scope, emptyMap(), emptyMap())

    private fun inMemoryView(
        scope: OwnerScope,
        identities: Map<Pair<FamilyKey, String>, ScopedObjectKey>,
        releases: Map<Triple<FamilyKey, ScopedObjectKey, Int>, ResolvedPinRelease>,
    ): PromotionPinView =
        object : PromotionPinView {
            override val scope: OwnerScope = scope

            override fun resolveIdentity(
                family: FamilyKey,
                lookupKey: String,
                directKey: LogicalObjectKey?,
            ): ScopedObjectKey? = identities[family to lookupKey]

            override fun findVerifiedRelease(
                family: FamilyKey,
                key: ScopedObjectKey,
                version: Int,
            ): ResolvedPinRelease? = releases[Triple(family, key, version)]
        }

    private fun minimalRegistry(): PromotableFamilyRegistry {
        val caps = Capabilities(ReleaseCapability.ARTIFACT_RELEASE, PromotionCapability.VERSIONED_ARTIFACT)
        val tplDesc =
            PromotableFamilyDescriptor(
                key = FamilyKey.TEMPLATE,
                classification = TransferClassification.PORTABLE,
                capabilities = caps,
                rank = 1,
                label = "Template",
                pluralLabel = "Templates",
                supportedFormatVersions = setOf(1),
                errorPrefix = "template",
                supportedPinTargets = setOf(FamilyKey.TEMPLATE),
                groupingPolicy = GroupingPolicy.SAME_FAMILY_TIED,
            )
        val pipeDesc =
            PromotableFamilyDescriptor(
                key = FamilyKey.PIPELINE,
                classification = TransferClassification.PORTABLE,
                capabilities = caps,
                rank = 3,
                label = "Pipeline",
                pluralLabel = "Pipelines",
                supportedFormatVersions = setOf(1),
                errorPrefix = "pipeline",
                supportedPinTargets = setOf(FamilyKey.TEMPLATE, FamilyKey.PIPELINE),
                groupingPolicy = GroupingPolicy.SAME_FAMILY_TIED,
            )
        return PromotableFamilyRegistry.assemble(
            declarations = listOf(tplDesc, pipeDesc),
            providers = listOf(stubFamily(tplDesc), stubFamily(pipeDesc)),
            requireBuiltIns = false,
            requireUsableStorage = false,
        )
    }

    private fun stubFamily(desc: PromotableFamilyDescriptor): PromotableFamily<String> =
        object : PromotableFamily<String> {
            override val descriptor: PromotableFamilyDescriptor = desc
            override val storage: PromotableStoragePort<String> = stubStorage()

            override fun identity(
                scope: OwnerScope,
                definition: String,
            ): ScopedObjectKey = ScopedObjectKey(scope, LogicalObjectKey.of(definition))

            override fun version(definition: String): Int = 1

            override fun name(definition: String): String = definition

            override fun encode(
                definition: String,
                formatVersion: Int,
            ): ByteArray = definition.toByteArray()

            override fun decode(
                bytes: ByteArray,
                formatVersion: Int,
                limits: CodecLimits,
            ): String = bytes.decodeToString()

            override fun digest(
                definition: String,
                formatVersion: Int,
            ): String = hashA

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

    private fun stubStorage(): PromotableStoragePort<String> =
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
}
