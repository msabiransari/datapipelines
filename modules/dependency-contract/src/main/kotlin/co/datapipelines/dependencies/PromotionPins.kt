package co.datapipelines.dependencies

/** Runtime visibility of a verified released version on a deployment (`eligible` in runtime tables, `staged` inert). */
enum class ReleaseVisibility(
    val wire: String,
) {
    ELIGIBLE("eligible"),
    STAGED("staged"),
    ;

    companion object {
        fun fromWire(wire: String): ReleaseVisibility =
            entries.firstOrNull { it.wire == wire }
                ?: throw IllegalArgumentException("unknown release visibility: '$wire'")
    }
}

/**
 * Pure body-derived dependency reference extracted from a decoded released definition with zero repository or database
 * calls (#1291 D1).
 *
 * - [directKey] is non-null when the family's body carries the target's canonical [LogicalObjectKey] directly without
 *   local name-to-UUID indirection (for example `template` -> `LogicalObjectKey.of(importId)`).
 * - [directKey] is `null` when the target family resolves a logical [lookupKey] name to its canonical identity
 *   (for example `pipeline`, `parameter_set`, `visualization`, `dashboard`).
 * - [assertedBodyHash] is non-null only when the decoded body itself embeds an expected target `body_hash` (for example
 *   `CompositeRuleDefinition.pipelineBodyHash`).
 */
data class DeclaredPin(
    val family: FamilyKey,
    val lookupKey: String,
    val version: Int,
    val directKey: LogicalObjectKey? = null,
    val assertedBodyHash: String? = null,
) {
    init {
        require(lookupKey.isNotEmpty()) { "declared pin lookupKey must not be empty" }
        require(version >= 1) { "declared pin version must be positive, got $version" }
        require(assertedBodyHash == null || assertedBodyHash.isNotEmpty()) {
            "declared pin assertedBodyHash must not be empty when set"
        }
    }
}

/** Canonical wire pin tuple `{family, identity, version, body_hash}` carried in envelope v1 step entries. */
data class WirePin(
    val family: FamilyKey,
    val identity: LogicalObjectKey,
    val version: Int,
    val bodyHash: String,
) {
    init {
        require(version >= 1) { "wire pin version must be positive, got $version" }
        require(bodyHash.isNotEmpty()) { "wire pin bodyHash must not be empty" }
    }
}

/** A verified released version resolved from [PromotionPinView] (eligible, staged, or earlier same-step entry). */
data class ResolvedPinRelease(
    val family: FamilyKey,
    val key: ScopedObjectKey,
    val version: Int,
    val bodyHash: String,
    val visibility: ReleaseVisibility,
) {
    init {
        require(version >= 1) { "resolved pin version must be positive, got $version" }
        require(bodyHash.isNotEmpty()) { "resolved pin bodyHash must not be empty" }
    }
}

/**
 * Bounded promotion-only view of verified releases in one [OwnerScope], combining:
 * 1. Authoritative eligible `RELEASED` definitions in runtime tables,
 * 2. Authoritative staged definitions in `promotion_staged_version`, and
 * 3. Verified earlier entries of the current atomic step in step order (`[B1, A1, B2]`).
 *
 * Never admits `DRAFT` or `DISCARDED` rows or unverified wire tuples.
 */
interface PromotionPinView {
    val scope: OwnerScope

    /**
     * Resolves a [DeclaredPin]'s target identity in [scope]. When [directKey] is non-null, returns
     * `ScopedObjectKey(scope, directKey)` iff that identity exists in the view; when [directKey] is `null`, resolves
     * logical [lookupKey] name to its canonical [ScopedObjectKey] across live, staged and earlier step entries.
     */
    fun resolveIdentity(
        family: FamilyKey,
        lookupKey: String,
        directKey: LogicalObjectKey? = null,
    ): ScopedObjectKey?

    /**
     * Returns the verified release at `(family, key, version)` iff it is eligible `RELEASED`, staged, or an earlier
     * verified entry of the current atomic step. Returns `null` when absent or held only by `DRAFT`/`DISCARDED`.
     */
    fun findVerifiedRelease(
        family: FamilyKey,
        key: ScopedObjectKey,
        version: Int,
    ): ResolvedPinRelease?
}

/** One verified release entry added to an in-memory overlay (staged table snapshot or earlier entry of the current step). */
data class OverlayPinEntry(
    val family: FamilyKey,
    val key: ScopedObjectKey,
    val lookupKey: String,
    val version: Int,
    val bodyHash: String,
    val visibility: ReleaseVisibility,
) {
    init {
        require(lookupKey.isNotEmpty()) { "overlay pin lookupKey must not be empty" }
        require(version >= 1) { "overlay pin version must be positive, got $version" }
        require(bodyHash.isNotEmpty()) { "overlay pin bodyHash must not be empty" }
    }
}

/**
 * Mutable promotion-only overlay over a base [PromotionPinView] for staged entries and verified earlier entries of an
 * atomic step (`[B1, A1, B2]` in step order). Never modifies ordinary runtime storage.
 */
class LayeredPromotionPinView(
    private val base: PromotionPinView,
    initialEntries: Collection<OverlayPinEntry> = emptyList(),
) : PromotionPinView {
    override val scope: OwnerScope = base.scope

    private val identitiesByName = LinkedHashMap<Pair<FamilyKey, String>, ScopedObjectKey>()
    private val knownIdentities = LinkedHashSet<Pair<FamilyKey, ScopedObjectKey>>()
    private val releases = LinkedHashMap<Triple<FamilyKey, ScopedObjectKey, Int>, ResolvedPinRelease>()

    init {
        initialEntries.forEach(::recordVerified)
    }

    /** Records one verified entry (decoded, digest-verified, and validated/saved in step order) into this view. */
    fun recordVerified(entry: OverlayPinEntry) {
        require(entry.key.scope == scope) { "overlay entry scope ${entry.key.scope} does not match view scope $scope" }
        identitiesByName[entry.family to entry.lookupKey] = entry.key
        knownIdentities += entry.family to entry.key
        releases[Triple(entry.family, entry.key, entry.version)] =
            ResolvedPinRelease(entry.family, entry.key, entry.version, entry.bodyHash, entry.visibility)
    }

    override fun resolveIdentity(
        family: FamilyKey,
        lookupKey: String,
        directKey: LogicalObjectKey?,
    ): ScopedObjectKey? {
        val fromBase = base.resolveIdentity(family, lookupKey, directKey)
        if (fromBase != null) return fromBase
        return if (directKey != null) {
            val candidate = ScopedObjectKey(scope, directKey)
            candidate.takeIf { (family to candidate) in knownIdentities }
        } else {
            identitiesByName[family to lookupKey]
        }
    }

    override fun findVerifiedRelease(
        family: FamilyKey,
        key: ScopedObjectKey,
        version: Int,
    ): ResolvedPinRelease? =
        base.findVerifiedRelease(family, key, version)
            ?: releases[Triple(family, key, version)]
}

/** Resolved wire pin for sending or onward sending, carrying target [visibility] for A4 staging propagation. */
data class ResolvedSendPin(
    val declared: DeclaredPin,
    val wirePin: WirePin,
    val visibility: ReleaseVisibility,
)

/** Outcome of resolving all body-declared pins on the sender or onward sender (`A -> B -> C`). */
sealed interface PinSendResolution {
    data class Resolved(
        val pins: List<ResolvedSendPin>,
    ) : PinSendResolution {
        val anyStagedOnly: Boolean get() = pins.any { it.visibility == ReleaseVisibility.STAGED }
    }

    data class Unresolved(
        val pin: DeclaredPin,
    ) : PinSendResolution

    data class AssertedHashMismatch(
        val pin: DeclaredPin,
        val actualBodyHash: String,
    ) : PinSendResolution
}

/** Outcome of structural body-vs-wire pin verification before writes (`400 pipeline.promotion.step_malformed`). */
sealed interface StructuralPinResult {
    data object Valid : StructuralPinResult

    data object Missing : StructuralPinResult

    data class Mismatch(
        val detail: String,
        val family: FamilyKey? = null,
        val version: Int? = null,
    ) : StructuralPinResult
}

/** One pin verified under lock against [PromotionPinView]. */
data class VerifiedPin(
    val declared: DeclaredPin,
    val wirePin: WirePin,
    val resolvedKey: ScopedObjectKey,
    val visibility: ReleaseVisibility,
)

/** Outcome of locked target pin verification under `MetadataWriterGuard` and object locks. */
sealed interface LockedPinResult {
    data class Verified(
        val pins: List<VerifiedPin>,
    ) : LockedPinResult {
        val anyStagedOnly: Boolean get() = pins.any { it.visibility == ReleaseVisibility.STAGED }
    }

    data class MissingDependency(
        val declared: DeclaredPin,
        val resolvedKey: ScopedObjectKey? = null,
    ) : LockedPinResult

    data class IdentityMismatch(
        val declared: DeclaredPin,
        val expectedId: LogicalObjectKey,
        val foundId: LogicalObjectKey,
    ) : LockedPinResult

    data class VersionConflict(
        val declared: DeclaredPin,
        val resolvedKey: ScopedObjectKey,
        val expectedHash: String,
        val actualHash: String,
    ) : LockedPinResult
}

/**
 * Pure Kotlin/JDK pin resolution and verification logic shared across sender, onward sender (`A -> B -> C`), and
 * receiver structural + locked verification (#1291 D1).
 */
object PromotionPinResolver {
    const val UNRESOLVED_HASH: String = "unresolved"

    /**
     * Backward-compatible `#1290` `PromotableFamily.pins(scope, definition)` projection over a repository-only
     * [PromotionPinView]: falls back to [DeclaredPin.lookupKey] and `"unresolved"` when absent from live tables.
     */
    fun resolveExactPinsWithFallback(
        view: PromotionPinView,
        declaredPins: List<DeclaredPin>,
    ): List<ExactPin> =
        declaredPins.map { declared ->
            val found = view.resolveIdentity(declared.family, declared.lookupKey, declared.directKey)
            val resolvedKey = found ?: ScopedObjectKey(view.scope, declared.directKey ?: LogicalObjectKey.of(declared.lookupKey))
            val verified = found?.let { view.findVerifiedRelease(declared.family, it, declared.version) }
            ExactPin(
                family = declared.family,
                key = resolvedKey,
                lookupKey = declared.lookupKey,
                version = declared.version,
                bodyHash = verified?.bodyHash ?: declared.assertedBodyHash ?: UNRESOLVED_HASH,
            )
        }

    /**
     * Resolves all deduplicated [declaredPins] for envelope v1 sending or onward sending over a promotion-visible
     * [PromotionPinView] (eligible + staged). Every emitted [WirePin] carries canonical target `identity` and verified
     * `body_hash`, never a lookup name in `identity` and never `"unresolved"`.
     */
    fun resolveForSend(
        view: PromotionPinView,
        declaredPins: List<DeclaredPin>,
    ): PinSendResolution {
        val unique = declaredPins.distinct()
        val resolved = ArrayList<ResolvedSendPin>(unique.size)
        for (declared in unique) {
            val foundKey =
                view.resolveIdentity(declared.family, declared.lookupKey, declared.directKey)
                    ?: return PinSendResolution.Unresolved(declared)
            val release =
                view.findVerifiedRelease(declared.family, foundKey, declared.version)
                    ?: return PinSendResolution.Unresolved(declared)
            if (declared.assertedBodyHash != null && declared.assertedBodyHash != release.bodyHash) {
                return PinSendResolution.AssertedHashMismatch(declared, release.bodyHash)
            }
            resolved +=
                ResolvedSendPin(
                    declared = declared,
                    wirePin = WirePin(declared.family, foundKey.key, declared.version, release.bodyHash),
                    visibility = release.visibility,
                )
        }
        return PinSendResolution.Resolved(resolved)
    }

    /**
     * Structural body-vs-wire check executed BEFORE writes (`400 pipeline.promotion.step_malformed`):
     * - `wirePins == null` -> [StructuralPinResult.Missing] (no wire body reaches it: the receiver's strict binder refuses one)
     * - Disallowed target family via [PromotableFamilyRegistry.validatePin] -> `pins_mismatch`
     * - Duplicate `(family, identity, version)` in [wirePins] -> `pins_mismatch`
     * - Count mismatch vs deduplicated [declaredPins] or `(family, version)` multiset mismatch -> `pins_mismatch`
     * - Any `directKey != null` absent from [wirePins] -> `pins_mismatch`
     * - Any `assertedBodyHash != null` disagreeing with [wirePins] -> `pins_mismatch`
     */
    @Suppress("ReturnCount")
    fun verifyStructural(
        stepFamily: FamilyKey,
        registry: PromotableFamilyRegistry,
        declaredPins: List<DeclaredPin>,
        wirePins: List<WirePin>?,
    ): StructuralPinResult {
        if (wirePins == null) return StructuralPinResult.Missing
        val uniqueDeclared = declaredPins.distinct()
        validateDeclaredTargets(stepFamily, registry, uniqueDeclared)?.let { return it }
        checkWireDuplicatesAndCounts(uniqueDeclared, wirePins)?.let { return it }
        return checkDirectKeysAndAssertedHashes(uniqueDeclared, wirePins)
    }

    /**
     * Locked target verification under `MetadataWriterGuard` + object locks over the locked [PromotionPinView]
     * (eligible + `promotion_staged_version` + verified earlier entries of the current atomic step).
     * Assumes [verifyStructural] already succeeded.
     */
    @Suppress("ReturnCount")
    fun verifyLocked(
        view: PromotionPinView,
        declaredPins: List<DeclaredPin>,
        wirePins: List<WirePin>,
    ): LockedPinResult {
        val uniqueDeclared = declaredPins.distinct()
        val resolvedIdentities = ArrayList<Pair<DeclaredPin, ScopedObjectKey>>(uniqueDeclared.size)
        for (declared in uniqueDeclared) {
            val found =
                view.resolveIdentity(declared.family, declared.lookupKey, declared.directKey)
                    ?: return LockedPinResult.MissingDependency(declared)
            resolvedIdentities += declared to found
        }
        val paired = pairIdentitiesWithWire(resolvedIdentities, wirePins)
        if (paired is PairOutcome.Mismatch) {
            return LockedPinResult.IdentityMismatch(paired.declared, paired.expectedId, paired.foundId)
        }
        val verified = ArrayList<VerifiedPin>(uniqueDeclared.size)
        for ((declared, foundKey, wirePin) in (paired as PairOutcome.Matched).triples) {
            val release =
                view.findVerifiedRelease(declared.family, foundKey, declared.version)
                    ?: return LockedPinResult.MissingDependency(declared, foundKey)
            val hashMatches =
                release.bodyHash == wirePin.bodyHash &&
                    (declared.assertedBodyHash == null || declared.assertedBodyHash == release.bodyHash)
            if (!hashMatches) {
                return LockedPinResult.VersionConflict(declared, foundKey, wirePin.bodyHash, release.bodyHash)
            }
            verified += VerifiedPin(declared, wirePin, foundKey, release.visibility)
        }
        return LockedPinResult.Verified(verified)
    }

    private fun validateDeclaredTargets(
        stepFamily: FamilyKey,
        registry: PromotableFamilyRegistry,
        declaredPins: List<DeclaredPin>,
    ): StructuralPinResult.Mismatch? {
        for (declared in declaredPins) {
            try {
                registry.validatePin(stepFamily, declared.family)
            } catch (e: IllegalArgumentException) {
                return StructuralPinResult.Mismatch(
                    detail = e.message ?: "unsupported pin target '${declared.family.wire}'",
                    family = declared.family,
                    version = declared.version,
                )
            }
        }
        return null
    }

    @Suppress("ReturnCount")
    private fun checkWireDuplicatesAndCounts(
        declaredPins: List<DeclaredPin>,
        wirePins: List<WirePin>,
    ): StructuralPinResult.Mismatch? {
        val seen = LinkedHashSet<Triple<FamilyKey, LogicalObjectKey, Int>>(wirePins.size)
        for (wire in wirePins) {
            if (!seen.add(Triple(wire.family, wire.identity, wire.version))) {
                return StructuralPinResult.Mismatch("duplicate wire pin", wire.family, wire.version)
            }
        }
        if (wirePins.size != declaredPins.size) {
            return StructuralPinResult.Mismatch("wire pin count ${wirePins.size} != declared ${declaredPins.size}")
        }
        val declaredCounts = declaredPins.groupingBy { it.family to it.version }.eachCount()
        val wireCounts = wirePins.groupingBy { it.family to it.version }.eachCount()
        if (declaredCounts != wireCounts) {
            val diff = (declaredCounts.keys + wireCounts.keys).firstOrNull { declaredCounts[it] != wireCounts[it] }
            return StructuralPinResult.Mismatch("wire pin family/version multiset mismatch", diff?.first, diff?.second)
        }
        return null
    }

    private fun checkDirectKeysAndAssertedHashes(
        declaredPins: List<DeclaredPin>,
        wirePins: List<WirePin>,
    ): StructuralPinResult {
        val remaining = wirePins.toMutableList()
        val directMismatch = matchDirectKeys(declaredPins, remaining)
        if (directMismatch != null) return directMismatch
        return matchIndirectAssertedHashes(declaredPins, remaining) ?: StructuralPinResult.Valid
    }

    private fun matchDirectKeys(
        declaredPins: List<DeclaredPin>,
        remaining: MutableList<WirePin>,
    ): StructuralPinResult.Mismatch? {
        for (declared in declaredPins.filter { it.directKey != null }) {
            val direct = declared.directKey!!
            val idx = remaining.indexOfFirst { it.family == declared.family && it.identity == direct && it.version == declared.version }
            if (idx < 0) {
                return StructuralPinResult.Mismatch("missing direct-key wire pin", declared.family, declared.version)
            }
            val matched = remaining.removeAt(idx)
            if (declared.assertedBodyHash != null && matched.bodyHash != declared.assertedBodyHash) {
                return StructuralPinResult.Mismatch("asserted body_hash disagrees with wire pin", declared.family, declared.version)
            }
        }
        return null
    }

    private fun matchIndirectAssertedHashes(
        declaredPins: List<DeclaredPin>,
        remaining: MutableList<WirePin>,
    ): StructuralPinResult.Mismatch? {
        for (declared in declaredPins.filter { it.directKey == null && it.assertedBodyHash != null }) {
            val asserted = declared.assertedBodyHash!!
            val idx =
                remaining.indexOfFirst {
                    it.family == declared.family && it.version == declared.version && it.bodyHash == asserted
                }
            if (idx < 0) {
                return StructuralPinResult.Mismatch("asserted body_hash disagrees with wire pin", declared.family, declared.version)
            }
            remaining.removeAt(idx)
        }
        return null
    }

    private sealed interface PairOutcome {
        data class Matched(
            val triples: List<Triple<DeclaredPin, ScopedObjectKey, WirePin>>,
        ) : PairOutcome

        data class Mismatch(
            val declared: DeclaredPin,
            val expectedId: LogicalObjectKey,
            val foundId: LogicalObjectKey,
        ) : PairOutcome
    }

    private fun pairIdentitiesWithWire(
        resolved: List<Pair<DeclaredPin, ScopedObjectKey>>,
        wirePins: List<WirePin>,
    ): PairOutcome {
        val remaining = wirePins.toMutableList()
        val matched = arrayOfNulls<Triple<DeclaredPin, ScopedObjectKey, WirePin>>(resolved.size)
        val unmatchedIndices = ArrayList<Int>()
        for (i in resolved.indices) {
            val (declared, foundKey) = resolved[i]
            val wireIdx =
                remaining.indexOfFirst {
                    it.family == declared.family && it.identity == foundKey.key && it.version == declared.version
                }
            if (wireIdx >= 0) {
                matched[i] = Triple(declared, foundKey, remaining.removeAt(wireIdx))
            } else {
                unmatchedIndices += i
            }
        }
        if (unmatchedIndices.isNotEmpty()) {
            val (declared, foundKey) = resolved[unmatchedIndices.first()]
            val expected =
                remaining.firstOrNull { it.family == declared.family && it.version == declared.version }
                    ?: wirePins.first { it.family == declared.family && it.version == declared.version }
            return PairOutcome.Mismatch(declared, expected.identity, foundKey.key)
        }
        return PairOutcome.Matched(matched.map { checkNotNull(it) })
    }
}
