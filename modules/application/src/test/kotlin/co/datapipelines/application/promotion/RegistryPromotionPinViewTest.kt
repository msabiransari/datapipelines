package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ResolvedPinRelease
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredVersionState
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/** Unit tests for [RegistryPromotionPinView] and [SingleRepositoryPinView] (#1291). */
class RegistryPromotionPinViewTest {
    private val wsId = UUID.fromString("00000000-0000-0000-0000-000000007001")
    private val scope = OwnerScope.Workspace(wsId)
    private val hashA = "a".repeat(64)
    private val hashB = "b".repeat(64)

    private fun registryWith(
        familyKey: FamilyKey,
        storage: PromotableStoragePort<Any>,
    ): PromotableFamilyRegistry {
        val family = mockk<PromotableFamily<Any>>()
        every { family.storage } returns storage
        val registry = mockk<PromotableFamilyRegistry>()
        every { registry[FamilyKey.DASHBOARD] } returns null
        every { registry[familyKey] } returns family
        return registry
    }

    @Test
    fun `A5a resolveIdentity handles unknown family, resolved lookup, directKey with and without pointer`() {
        val storage = mockk<PromotableStoragePort<Any>>()
        val resolvedKey = ScopedObjectKey(scope, LogicalObjectKey.of("resolved-1"))
        val directKey = LogicalObjectKey.of("direct-1")
        val directScoped = ScopedObjectKey(scope, directKey)
        val missingDirect = LogicalObjectKey.of("direct-missing")
        val missingScoped = ScopedObjectKey(scope, missingDirect)

        every { storage.resolvePinTarget(scope, "known-name") } returns resolvedKey
        every { storage.resolvePinTarget(scope, "direct-lookup") } returns null
        every { storage.findPointer(scope, directScoped) } returns StoredPointerState(1)
        every { storage.findPointer(scope, missingScoped) } returns null

        val view = RegistryPromotionPinView(registryWith(FamilyKey.PIPELINE, storage), scope)

        view.resolveIdentity(FamilyKey.DASHBOARD, "known-name", null).shouldBeNull()

        view.resolveIdentity(FamilyKey.PIPELINE, "known-name", directKey) shouldBe resolvedKey
        verify(exactly = 0) { storage.findPointer(any(), any()) }

        view.resolveIdentity(FamilyKey.PIPELINE, "direct-lookup", directKey) shouldBe directScoped
        view.resolveIdentity(FamilyKey.PIPELINE, "direct-lookup", missingDirect).shouldBeNull()
        view.resolveIdentity(FamilyKey.PIPELINE, "direct-lookup", null).shouldBeNull()
    }

    @Test
    fun `A5b findVerifiedRelease admits only released versions with non-empty bodyHash`() {
        val storage = mockk<PromotableStoragePort<Any>>()
        val key = ScopedObjectKey(scope, LogicalObjectKey.of("obj-1"))

        every { storage.findStoredVersion(scope, key, 1) } returns StoredVersionState(released = true, bodyHash = hashA)
        every { storage.findStoredVersion(scope, key, 2) } returns StoredVersionState(released = false, bodyHash = hashA)
        every { storage.findStoredVersion(scope, key, 3) } returns StoredVersionState(released = true, bodyHash = "")
        every { storage.findStoredVersion(scope, key, 4) } returns null

        val view = RegistryPromotionPinView(registryWith(FamilyKey.PIPELINE, storage), scope)

        view.findVerifiedRelease(FamilyKey.PIPELINE, key, 1) shouldBe
            ResolvedPinRelease(FamilyKey.PIPELINE, key, 1, hashA, ReleaseVisibility.ELIGIBLE)
        view.findVerifiedRelease(FamilyKey.PIPELINE, key, 2).shouldBeNull()
        view.findVerifiedRelease(FamilyKey.PIPELINE, key, 3).shouldBeNull()
        view.findVerifiedRelease(FamilyKey.PIPELINE, key, 4).shouldBeNull()
        view.findVerifiedRelease(FamilyKey.DASHBOARD, key, 1).shouldBeNull()
    }

    @Test
    fun `A5c RegistryPromotionPinView layered combines eligible releases with staged overlay entries`() {
        val storage = mockk<PromotableStoragePort<Any>>()
        val eligibleKey = ScopedObjectKey(scope, LogicalObjectKey.of("eligible-1"))
        val stagedKey = ScopedObjectKey(scope, LogicalObjectKey.of("staged-1"))

        every { storage.resolvePinTarget(scope, "staged-name") } returns null
        every { storage.findPointer(scope, stagedKey) } returns null
        every { storage.findStoredVersion(scope, eligibleKey, 1) } returns StoredVersionState(released = true, bodyHash = hashA)
        every { storage.findStoredVersion(scope, stagedKey, 2) } returns null

        val stagedEntry =
            OverlayPinEntry(
                family = FamilyKey.PIPELINE,
                key = stagedKey,
                lookupKey = "staged-name",
                version = 2,
                bodyHash = hashB,
                visibility = ReleaseVisibility.STAGED,
            )
        val layered = RegistryPromotionPinView.layered(registryWith(FamilyKey.PIPELINE, storage), scope, listOf(stagedEntry))

        layered.findVerifiedRelease(FamilyKey.PIPELINE, eligibleKey, 1) shouldBe
            ResolvedPinRelease(FamilyKey.PIPELINE, eligibleKey, 1, hashA, ReleaseVisibility.ELIGIBLE)
        layered.resolveIdentity(FamilyKey.PIPELINE, "staged-name", null) shouldBe stagedKey
        layered.resolveIdentity(FamilyKey.PIPELINE, "staged-name", stagedKey.key) shouldBe stagedKey
        layered.findVerifiedRelease(FamilyKey.PIPELINE, stagedKey, 2) shouldBe
            ResolvedPinRelease(FamilyKey.PIPELINE, stagedKey, 2, hashB, ReleaseVisibility.STAGED)
    }

    @Test
    fun `A5d SingleRepositoryPinView delegates identity resolution and filters null or empty hashes`() {
        val key = ScopedObjectKey(scope, LogicalObjectKey.of("single-1"))
        val view =
            SingleRepositoryPinView(
                scope = scope,
                resolve = { family, lookup, _ -> if (family == FamilyKey.TEMPLATE && lookup == "tpl/1") key else null },
                lookupHash = { _, _, version ->
                    when (version) {
                        1 -> hashA
                        2 -> ""
                        else -> null
                    }
                },
            )

        view.resolveIdentity(FamilyKey.TEMPLATE, "tpl/1", null) shouldBe key
        view.resolveIdentity(FamilyKey.TEMPLATE, "tpl/missing", null).shouldBeNull()
        view.findVerifiedRelease(FamilyKey.TEMPLATE, key, 1) shouldBe
            ResolvedPinRelease(FamilyKey.TEMPLATE, key, 1, hashA, ReleaseVisibility.ELIGIBLE)
        view.findVerifiedRelease(FamilyKey.TEMPLATE, key, 2).shouldBeNull()
        view.findVerifiedRelease(FamilyKey.TEMPLATE, key, 3).shouldBeNull()
    }
}
