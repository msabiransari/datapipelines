package co.datapipelines.web.pipelines

import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** A test extension family's rows in memory, keyed by scope and logical key; it counts the writes and prechecks it is asked for. */
internal class InMemoryExtensionBridge(
    private val family: FamilyKey,
) : ExtensionStorageBridge {
    /** The calls a replay must not repeat: releases inserted, and the customer-data checks run before a save. */
    val inserts = AtomicInteger()
    val prechecks = AtomicInteger()

    override fun precheckAbsent(
        scope: OwnerScope,
        absent: List<ScopedObjectKey>,
        actorId: UUID,
    ) {
        prechecks.incrementAndGet()
    }

    private data class StoredRow(
        val name: String,
        val displayName: String,
        val version: Int,
        val bodyHash: String,
        val payloadBytes: ByteArray,
    )

    private val versions = linkedMapOf<ScopedObjectKey, MutableMap<Int, StoredRow>>()
    private val pointers = linkedMapOf<ScopedObjectKey, Int>()

    override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> =
        versions.entries
            .filter { it.key.scope == scope && it.value.isNotEmpty() }
            .sortedBy { it.key }
            .map { (key, rows) ->
                val newest = rows.values.maxBy { it.version }
                val pointer = pointers[key]
                StoredObjectSummary(
                    family = family,
                    key = key,
                    legacyId = key.key.encode(),
                    name = newest.name,
                    displayName = newest.displayName,
                    newestVersion = newest.version,
                    newestHash = newest.bodyHash,
                    pointer = if (pointer != null) PointerState.RELEASE else PointerState.NONE,
                    currentVersion = pointer,
                )
            }

    override fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): List<StoredReleaseSummary> =
        versions[key]
            ?.values
            ?.sortedBy { it.version }
            ?.map { StoredReleaseSummary(it.version, it.bodyHash, it.name) }
            .orEmpty()

    override fun readReleasedBytes(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): ByteArray? = versions[key]?.get(version)?.payloadBytes

    override fun existsByName(
        scope: OwnerScope,
        name: String,
    ): Boolean = versions.entries.any { (k, rows) -> k.scope == scope && rows.values.any { it.name == name } }

    override fun findStoredVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): StoredVersionState? = versions[key]?.get(version)?.let { StoredVersionState(released = true, bodyHash = it.bodyHash) }

    override fun findPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): StoredPointerState? = versions[key]?.let { StoredPointerState(pointers[key]) }

    override fun resolvePinTarget(
        scope: OwnerScope,
        lookupKey: String,
    ): ScopedObjectKey? =
        versions.entries
            .firstOrNull { (k, rows) ->
                k.scope == scope && (k.key.encode() == lookupKey || rows.values.any { it.name == lookupKey })
            }?.key

    override fun insertReleased(write: ExtensionReleaseWrite): Boolean {
        inserts.incrementAndGet()
        val existing = versions[write.key]
        val created = existing == null
        val bucket = versions.getOrPut(write.key) { linkedMapOf() }
        bucket[write.version] =
            StoredRow(
                name = write.name,
                displayName = write.displayName,
                version = write.version,
                bodyHash = write.bodyHash,
                payloadBytes = write.payloadBytes.copyOf(),
            )
        return created
    }

    override fun setPointerIfNone(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean {
        if (pointers.containsKey(key)) return false
        pointers[key] = version
        return true
    }
}
