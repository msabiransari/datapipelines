package co.datapipelines.application.promotion

import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LayeredPromotionPinView
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.PromotionPinView
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ResolvedPinRelease
import co.datapipelines.dependencies.ScopedObjectKey

/**
 * Promotion-only [PromotionPinView] over the ordinary eligible `RELEASED` storage ports of [registry] (#1291 D1).
 *
 * Admits ONLY verified `RELEASED` rows (`stored.released == true` and non-empty `bodyHash`). Never admits `DRAFT` or
 * `DISCARDED` rows. Compose with [LayeredPromotionPinView] to include `promotion_staged_version` rows and verified
 * earlier entries of the current atomic step (`[B1, A1, B2]`).
 */
class RegistryPromotionPinView(
    private val registry: PromotableFamilyRegistry,
    override val scope: OwnerScope,
) : PromotionPinView {
    override fun resolveIdentity(
        family: FamilyKey,
        lookupKey: String,
        directKey: LogicalObjectKey?,
    ): ScopedObjectKey? {
        val port = registry[family]?.storage ?: return null
        val resolved = port.resolvePinTarget(scope, lookupKey)
        if (resolved != null) return resolved
        if (directKey != null) {
            val candidate = ScopedObjectKey(scope, directKey)
            if (port.findPointer(scope, candidate) != null) return candidate
        }
        return null
    }

    override fun findVerifiedRelease(
        family: FamilyKey,
        key: ScopedObjectKey,
        version: Int,
    ): ResolvedPinRelease? {
        val port = registry[family]?.storage ?: return null
        val stored = port.findStoredVersion(scope, key, version) ?: return null
        if (!stored.released || stored.bodyHash.isEmpty()) return null
        return ResolvedPinRelease(
            family = family,
            key = key,
            version = version,
            bodyHash = stored.bodyHash,
            visibility = ReleaseVisibility.ELIGIBLE,
        )
    }

    companion object {
        /** Composes [registry]'s eligible releases with [staged] entries and optional same-step entries into one view. */
        fun layered(
            registry: PromotableFamilyRegistry,
            scope: OwnerScope,
            staged: Collection<OverlayPinEntry> = emptyList(),
        ): LayeredPromotionPinView = LayeredPromotionPinView(RegistryPromotionPinView(registry, scope), staged)
    }
}

/**
 * Narrow repository-only [PromotionPinView] used by built-in `PromotableFamily.pins(scope, definition)` delegates so
 * `#1290` callers keep exact single-argument behavior while every family extracts [co.datapipelines.dependencies.DeclaredPin]
 * purely from its decoded definition without DB calls.
 */
internal class SingleRepositoryPinView(
    override val scope: OwnerScope,
    private val resolve: (FamilyKey, String, LogicalObjectKey?) -> ScopedObjectKey?,
    private val lookupHash: (FamilyKey, ScopedObjectKey, Int) -> String?,
) : PromotionPinView {
    override fun resolveIdentity(
        family: FamilyKey,
        lookupKey: String,
        directKey: LogicalObjectKey?,
    ): ScopedObjectKey? = resolve(family, lookupKey, directKey)

    override fun findVerifiedRelease(
        family: FamilyKey,
        key: ScopedObjectKey,
        version: Int,
    ): ResolvedPinRelease? {
        val hash = lookupHash(family, key, version)?.takeIf { it.isNotEmpty() } ?: return null
        return ResolvedPinRelease(family, key, version, hash, ReleaseVisibility.ELIGIBLE)
    }
}
