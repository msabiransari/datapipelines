package co.datapipelines.dependencies

import java.util.UUID

/** Pointer classification of a stored object on a source or target deployment. */
enum class PointerState(
    val wire: String,
) {
    RELEASE("release"),
    OTHER("other"),
    NONE("none"),
    ;

    companion object {
        fun fromWire(wire: String): PointerState =
            entries.firstOrNull { it.wire == wire }
                ?: throw IllegalArgumentException("unknown pointer state: '$wire'")
    }
}

/**
 * One object that stores at least one RELEASED version, returned by a family's scoped inventory query.
 * [legacyId] carries the existing single-string wire identifier for legacy compatibility bridges (`PromotionWire`).
 */
data class StoredObjectSummary(
    val family: FamilyKey,
    val key: ScopedObjectKey,
    val legacyId: String,
    val name: String,
    val displayName: String,
    val newestVersion: Int,
    val newestHash: String,
    val pointer: PointerState,
    val currentVersion: Int?,
    val legacy: Boolean = false,
) {
    init {
        require(newestVersion >= 1) { "newestVersion must be positive, got $newestVersion" }
        require(legacyId.isNotEmpty()) { "legacyId must not be empty" }
        require(name.isNotEmpty()) { "name must not be empty" }
        require(currentVersion == null || currentVersion >= 1) { "currentVersion must be positive when set" }
        require(pointer != PointerState.RELEASE || currentVersion != null) {
            "pointer RELEASE requires a non-null currentVersion"
        }
    }
}

/** One RELEASED version summary for a single object, ascending by version. */
data class StoredReleaseSummary(
    val version: Int,
    val bodyHash: String,
    val name: String,
) {
    init {
        require(version >= 1) { "version must be positive, got $version" }
    }
}

/** Existing stored version row state at an exact number (any lifecycle status). */
data class StoredVersionState(
    val released: Boolean,
    val bodyHash: String,
)

/** Current pointer state of a stored object on a target deployment. */
data class StoredPointerState(
    val currentVersion: Int?,
)

/** Outcome of saving one immutable released definition through [PromotableStoragePort]. */
sealed interface SaveOutcome {
    data class Added(
        val version: Int,
        val objectCreated: Boolean,
        val servingVersion: Int?,
    ) : SaveOutcome

    data class Unchanged(
        val version: Int,
        val servingVersion: Int?,
    ) : SaveOutcome

    data class Conflict(
        val code: String,
        val message: String,
        val details: Map<String, Any?> = emptyMap(),
    ) : SaveOutcome
}

/** Inputs passed to [PromotableStoragePort.saveRelease] inside the engine's transaction and lock boundary. */
data class SaveContext(
    val scope: OwnerScope,
    val actorId: UUID,
    val prepared: Any? = null,
)

/**
 * Neutral storage port owned by a portable family and implemented for ordinary versioned resources by
 * `StandardVersionedAdapter<T>` in `:modules:application`.
 *
 * The promotion engine owns transaction demarcation, ordering, audit and retry; the storage port supplies scoped reads,
 * validation, absent-only prechecks outside the transaction, row locks, locked re-read and immutable insert callbacks.
 */
@Suppress("TooManyFunctions") // cohesive neutral storage port shared across read, precheck and transactional save
interface PromotableStoragePort<T : Any> {
    /**
     * Whether this port can persist a release: `true` only when every write callback is a real one. Read-only ports (pure
     * codec and inventory uses) answer `false`, and [PromotableFamilyRegistry.assemble] refuses them in a usable assembly.
     */
    val isSaveCapable: Boolean get() = false

    /** Scoped grouped inventory of all objects storing at least one RELEASED version, ordered by [LogicalObjectKey]. */
    fun listStoredObjects(scope: OwnerScope): List<StoredObjectSummary>

    /**
     * [listStoredObjects] with its row work counted on [meter], so a caller's deadline also bounds the mapping. A port
     * whose store can count rows as it maps them overrides this; the default counts each returned row.
     */
    fun listStoredObjects(
        scope: OwnerScope,
        meter: WorkMeter,
    ): List<StoredObjectSummary> = listStoredObjects(scope).onEach { meter.unit() }

    /** All RELEASED versions of [key] within [scope], ascending numerically. */
    fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): List<StoredReleaseSummary>

    /** [listReleasedVersions] with its row work counted on [meter] (the metered twin of [listStoredObjects]). */
    fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
        meter: WorkMeter,
    ): List<StoredReleaseSummary> = listReleasedVersions(scope, key).onEach { meter.unit() }

    /** Reads one immutable RELEASED definition at [version], or null when absent or not RELEASED. */
    fun readReleased(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): T?

    /** Whether any object with logical [name] exists in [scope] in any lifecycle state. */
    fun existsByName(
        scope: OwnerScope,
        name: String,
    ): Boolean

    /** Reads any stored version row at exact [version] (any status), or null when absent. */
    fun findStoredVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): StoredVersionState?

    /** Reads the target object's registry row pointer state, or null when the object does not exist yet. */
    fun findPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): StoredPointerState?

    /** Resolves a pin's [lookupKey] to its target-local [ScopedObjectKey], or null when absent. */
    fun resolvePinTarget(
        scope: OwnerScope,
        lookupKey: String,
    ): ScopedObjectKey?

    /** Semantic validation of a decoded released definition before persistence. */
    fun validate(
        scope: OwnerScope,
        definition: T,
    )

    /**
     * Customer-data or external prechecks executed OUTSIDE any metadata transaction for ABSENT releases only.
     * Returns one opaque prepared artifact per input item (same order and size).
     */
    fun precheckAbsent(
        scope: OwnerScope,
        absent: List<T>,
        actorId: UUID,
    ): List<Any?> = absent.map { null }

    /** Acquires family-specific row locks under the engine's outer workspace writer guard before locked re-read. */
    fun lockForSave(
        scope: OwnerScope,
        keys: Collection<ScopedObjectKey>,
    ) = Unit

    /**
     * Re-reads under lock and persists [definition] immutably if absent, returning [SaveOutcome.Added],
     * [SaveOutcome.Unchanged] (exact hash match), or [SaveOutcome.Conflict] (drift or non-released collision).
     */
    fun saveRelease(
        context: SaveContext,
        definition: T,
        expectedHash: String,
    ): SaveOutcome

    /** Sticky-pointer / first-install rule: sets the serving pointer to [version] only when the object has none. */
    fun setPointerIfNone(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean
}
