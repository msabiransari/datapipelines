package co.datapipelines.application.promotion

import co.datapipelines.dependencies.ExtensionAdapterConfig
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageAdapterFactory
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableStoragePort
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import co.datapipelines.dependencies.WorkMeter
import java.util.UUID

/**
 * Standard storage adapter implementing [PromotableStoragePort] for ordinary versioned resources (P01a #1290 A1,
 * design record §8).
 *
 * The promotion engine owns transaction demarcation, step ordering, audit and retry. Each family supplies typed
 * callbacks for scoped inventory, released-version reads, semantic validation, absent-only prechecks outside the
 * transaction, row locks, locked re-read and immutable insert. [saveRelease] enforces locked re-read, exact-hash
 * idempotency (`Unchanged`), same-number content drift refusal (`Conflict`), semantic validation, and immutable insert
 * (`Added`).
 */
class StandardVersionedAdapter<T : Any>(
    private val callbacks: Callbacks<T>,
) : PromotableStoragePort<T> {
    /** Family-supplied persistence and validation callbacks bound to one [StandardVersionedAdapter]. */
    data class Callbacks<T : Any>(
        val conflictCode: String,
        val listStoredObjects: (OwnerScope, WorkMeter) -> List<StoredObjectSummary>,
        val listReleasedVersions: (OwnerScope, ScopedObjectKey, WorkMeter) -> List<StoredReleaseSummary>,
        val readReleased: (OwnerScope, ScopedObjectKey, Int) -> T?,
        val existsByName: (OwnerScope, String) -> Boolean,
        val findStoredVersion: (OwnerScope, ScopedObjectKey, Int) -> StoredVersionState?,
        val findPointer: (OwnerScope, ScopedObjectKey) -> StoredPointerState?,
        val resolvePinTarget: (OwnerScope, String) -> ScopedObjectKey?,
        val identityOf: (OwnerScope, T) -> ScopedObjectKey,
        val versionOf: (T) -> Int,
        val validateDefinition: (OwnerScope, T) -> Unit,
        val precheckAbsent: (OwnerScope, List<T>, UUID) -> List<Any?> = { _, absent, _ -> absent.map { null } },
        val lockForSave: (OwnerScope, Collection<ScopedObjectKey>) -> Unit = { _, _ -> },
        /** Inserts the immutable version row (and parent row if absent). Returns true when a new parent row was created. */
        val insertImmutable: (SaveContext, T, String) -> Boolean,
        val setPointerIfNone: (OwnerScope, ScopedObjectKey, Int) -> Boolean,
        /** False when the write callbacks are the read-only test double's; production assembly then refuses the family. */
        val usableForSave: Boolean = true,
    )

    override val isSaveCapable: Boolean get() = callbacks.usableForSave

    override fun listStoredObjects(scope: OwnerScope): List<StoredObjectSummary> = listStoredObjects(scope, WorkMeter.NONE)

    override fun listStoredObjects(
        scope: OwnerScope,
        meter: WorkMeter,
    ): List<StoredObjectSummary> = callbacks.listStoredObjects(scope, meter)

    override fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): List<StoredReleaseSummary> = listReleasedVersions(scope, key, WorkMeter.NONE)

    override fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
        meter: WorkMeter,
    ): List<StoredReleaseSummary> = callbacks.listReleasedVersions(scope, key, meter)

    override fun readReleased(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): T? = callbacks.readReleased(scope, key, version)

    override fun existsByName(
        scope: OwnerScope,
        name: String,
    ): Boolean = callbacks.existsByName(scope, name)

    override fun findStoredVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): StoredVersionState? = callbacks.findStoredVersion(scope, key, version)

    override fun findPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): StoredPointerState? = callbacks.findPointer(scope, key)

    override fun resolvePinTarget(
        scope: OwnerScope,
        lookupKey: String,
    ): ScopedObjectKey? = callbacks.resolvePinTarget(scope, lookupKey)

    override fun validate(
        scope: OwnerScope,
        definition: T,
    ) = callbacks.validateDefinition(scope, definition)

    override fun precheckAbsent(
        scope: OwnerScope,
        absent: List<T>,
        actorId: UUID,
    ): List<Any?> = callbacks.precheckAbsent(scope, absent, actorId)

    override fun lockForSave(
        scope: OwnerScope,
        keys: Collection<ScopedObjectKey>,
    ) = callbacks.lockForSave(scope, keys)

    /**
     * Executes the standard locked re-read + immutable insert sequence for one released definition:
     * 1. Locks the logical object row(s) via [Callbacks.lockForSave].
     * 2. Re-reads exact `(key, version)` under lock.
     * 3. Returns [SaveOutcome.Unchanged] when stored RELEASED with matching [expectedHash], or [SaveOutcome.Conflict]
     *    when stored with a different hash or non-RELEASED status (never overwriting).
     * 4. Validates via [Callbacks.validateDefinition] and inserts immutably via [Callbacks.insertImmutable].
     */
    override fun saveRelease(
        context: SaveContext,
        definition: T,
        expectedHash: String,
    ): SaveOutcome {
        val key = callbacks.identityOf(context.scope, definition)
        val version = callbacks.versionOf(definition)
        callbacks.lockForSave(context.scope, listOf(key))
        val existing = callbacks.findStoredVersion(context.scope, key, version)
        if (existing != null) {
            return if (existing.released && existing.bodyHash == expectedHash) {
                SaveOutcome.Unchanged(version, currentServingVersion(context.scope, key))
            } else {
                SaveOutcome.Conflict(
                    code = callbacks.conflictCode,
                    message =
                        if (existing.released) {
                            "Version $version of '${key.key.encode()}' already exists with different content."
                        } else {
                            "Version $version of '${key.key.encode()}' is already taken by a non-released row."
                        },
                    details = mapOf("key" to key.key.components, "version" to version),
                )
            }
        }
        callbacks.validateDefinition(context.scope, definition)
        val created = callbacks.insertImmutable(context, definition, expectedHash)
        return SaveOutcome.Added(version, created, currentServingVersion(context.scope, key))
    }

    override fun setPointerIfNone(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean = callbacks.setPointerIfNone(scope, key, version)

    private fun currentServingVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): Int? {
        val pointer = callbacks.findPointer(scope, key)?.currentVersion ?: return null
        return pointer.takeIf { callbacks.findStoredVersion(scope, key, it)?.released == true }
    }

    companion object {
        /**
         * Returns an [ExtensionStorageAdapterFactory] backed by [StandardVersionedAdapter] over [bridge] so test
         * extension modules never import application, Spring or JDBC types while exercising exact standard adapter semantics.
         */
        fun factoryForBridge(bridge: ExtensionStorageBridge): ExtensionStorageAdapterFactory =
            object : ExtensionStorageAdapterFactory {
                override fun <T : Any> create(config: ExtensionAdapterConfig<T>): PromotableStoragePort<T> =
                    forExtensionBridge(bridge, config)
            }

        /**
         * Wraps a neutral [ExtensionStorageBridge] with [StandardVersionedAdapter] so test extension modules never
         * import application, Spring or JDBC types while exercising the exact standard adapter save semantics.
         */
        fun <T : Any> forExtensionBridge(
            bridge: ExtensionStorageBridge,
            config: ExtensionAdapterConfig<T>,
        ): StandardVersionedAdapter<T> =
            StandardVersionedAdapter(
                Callbacks(
                    conflictCode = config.conflictCode,
                    listStoredObjects = { scope, meter -> bridge.listObjects(scope).onEach { meter.unit() } },
                    listReleasedVersions = { scope, key, meter ->
                        bridge.listReleasedVersions(scope, key).onEach { meter.unit() }
                    },
                    readReleased = { scope, key, version -> bridge.readReleasedBytes(scope, key, version)?.let(config.decode) },
                    existsByName = bridge::existsByName,
                    findStoredVersion = bridge::findStoredVersion,
                    findPointer = bridge::findPointer,
                    resolvePinTarget = bridge::resolvePinTarget,
                    identityOf = config.identityOf,
                    versionOf = config.versionOf,
                    validateDefinition = config.validate,
                    precheckAbsent = { scope, absent, actorId ->
                        bridge.precheckAbsent(scope, absent.map { config.identityOf(scope, it) }, actorId)
                        absent.map { null }
                    },
                    lockForSave = bridge::lockForSave,
                    insertImmutable = { ctx, definition, expectedHash ->
                        val key = config.identityOf(ctx.scope, definition)
                        bridge.insertReleased(
                            ExtensionReleaseWrite(
                                scope = ctx.scope,
                                key = key,
                                name = config.nameOf(definition),
                                displayName = config.displayNameOf(definition),
                                version = config.versionOf(definition),
                                bodyHash = expectedHash,
                                payloadBytes = config.encode(definition),
                                actorId = ctx.actorId,
                            ),
                        )
                    },
                    setPointerIfNone = bridge::setPointerIfNone,
                ),
            )
    }
}
