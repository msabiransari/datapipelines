package co.datapipelines.dependencies

import java.util.UUID

/**
 * Neutral test-only SPI for loading an extension family contribution via `java.util.ServiceLoader` on test classpaths.
 *
 * No production code scans the classpath for this interface. Test harnesses in `:modules:web` and
 * `:tests:integration-tests` discover implementations explicitly on the test classpath and pass their neutral storage
 * callbacks into `StandardVersionedAdapter<T>` without importing any extension-module types.
 */
interface PromotableExtensionTestSpi {
    /** Stable declarative metadata for the test extension family. */
    fun declaration(): PromotableFamilyDescriptor

    /**
     * Creates the extension family's [PromotableFamily] whose storage port is constructed through [storageFactory]
     * (wired by the harness to `StandardVersionedAdapter<T>` over in-memory or PostgreSQL storage).
     */
    fun createFamily(storageFactory: ExtensionStorageAdapterFactory): PromotableFamily<*>

    /** Creates the extension family's dependency-graph [FamilyDescriptor] over the same [storage] callbacks. */
    fun createGraphDescriptor(storage: ExtensionStorageBridge): FamilyDescriptor<*>

    /**
     * Neutral persistence schema/fixture contract for the test harness:
     * table DDL (provisioned outside product Flyway by the test harness) and deterministic fixture records.
     */
    fun fixtureSpec(): ExtensionFixtureSpec
}

/** Typed callbacks supplied by an extension family so the harness can wrap storage with `StandardVersionedAdapter`. */
data class ExtensionAdapterConfig<T : Any>(
    val conflictCode: String,
    val identityOf: (OwnerScope, T) -> ScopedObjectKey,
    val versionOf: (T) -> Int,
    val nameOf: (T) -> String,
    val displayNameOf: (T) -> String,
    val decode: (ByteArray) -> T,
    val encode: (T) -> ByteArray,
    val validate: (OwnerScope, T) -> Unit,
)

/** Factory provided by the generic test harness to instantiate `StandardVersionedAdapter<T>` without coupling the extension module. */
interface ExtensionStorageAdapterFactory {
    fun <T : Any> create(config: ExtensionAdapterConfig<T>): PromotableStoragePort<T>
}

/**
 * Neutral storage bridge supplied by the shared test harness (in-memory or PostgreSQL-backed via
 * `StandardVersionedAdapter`) so the test extension module imports zero application, Spring or JDBC types.
 */
@Suppress("TooManyFunctions") // one function per operation of the storage port the bridge stands behind
interface ExtensionStorageBridge {
    fun listObjects(scope: OwnerScope): List<StoredObjectSummary>

    fun listReleasedVersions(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): List<StoredReleaseSummary>

    fun readReleasedBytes(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): ByteArray?

    fun existsByName(
        scope: OwnerScope,
        name: String,
    ): Boolean

    fun findStoredVersion(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): StoredVersionState?

    fun findPointer(
        scope: OwnerScope,
        key: ScopedObjectKey,
    ): StoredPointerState?

    fun resolvePinTarget(
        scope: OwnerScope,
        lookupKey: String,
    ): ScopedObjectKey?

    /** Told the ABSENT releases' objects before any metadata transaction opens; never told an identical replay. */
    fun precheckAbsent(
        scope: OwnerScope,
        absent: List<ScopedObjectKey>,
        actorId: UUID,
    ) = Unit

    fun lockForSave(
        scope: OwnerScope,
        keys: Collection<ScopedObjectKey>,
    ) = Unit

    /**
     * Inserts one immutable released version row and creates the parent object row if absent.
     * Returns true when a new parent object row was created.
     */
    fun insertReleased(write: ExtensionReleaseWrite): Boolean

    /** Sets the serving pointer to [version] only when the object currently has no pointer. */
    fun setPointerIfNone(
        scope: OwnerScope,
        key: ScopedObjectKey,
        version: Int,
    ): Boolean
}

/** Immutable write payload passed to [ExtensionStorageBridge.insertReleased]. */
data class ExtensionReleaseWrite(
    val scope: OwnerScope,
    val key: ScopedObjectKey,
    val name: String,
    val displayName: String,
    val version: Int,
    val bodyHash: String,
    val payloadBytes: ByteArray,
    val actorId: UUID,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtensionReleaseWrite) return false
        return scope == other.scope &&
            key == other.key &&
            name == other.name &&
            displayName == other.displayName &&
            version == other.version &&
            bodyHash == other.bodyHash &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            actorId == other.actorId
    }

    override fun hashCode(): Int {
        var result = scope.hashCode()
        result = 31 * result + key.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + version
        result = 31 * result + bodyHash.hashCode()
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + actorId.hashCode()
        return result
    }
}

/** One deterministic test fixture record emitted by [PromotableExtensionTestSpi.fixtureSpec]. */
data class ExtensionFixtureRecord(
    val key: LogicalObjectKey,
    val name: String,
    val displayName: String,
    val version: Int,
    val formatVersion: Int,
    val payloadBytes: ByteArray,
    val expectedBodyHash: String,
    val pinnedPipelineName: String,
    val pinnedPipelineVersion: Int,
    val localRequirement: LocalRequirement,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtensionFixtureRecord) return false
        return key == other.key &&
            name == other.name &&
            displayName == other.displayName &&
            version == other.version &&
            formatVersion == other.formatVersion &&
            payloadBytes.contentEquals(other.payloadBytes) &&
            expectedBodyHash == other.expectedBodyHash &&
            pinnedPipelineName == other.pinnedPipelineName &&
            pinnedPipelineVersion == other.pinnedPipelineVersion &&
            localRequirement == other.localRequirement
    }

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + name.hashCode()
        result = 31 * result + displayName.hashCode()
        result = 31 * result + version
        result = 31 * result + formatVersion
        result = 31 * result + payloadBytes.contentHashCode()
        result = 31 * result + expectedBodyHash.hashCode()
        result = 31 * result + pinnedPipelineName.hashCode()
        result = 31 * result + pinnedPipelineVersion
        result = 31 * result + localRequirement.hashCode()
        return result
    }
}

/** Fixture metadata exposed by a test-only extension module to the generic test harness. */
data class ExtensionFixtureSpec(
    val tableName: String,
    val versionsTableName: String,
    val ambiguousKeyPair: Pair<LogicalObjectKey, LogicalObjectKey>,
    val sampleRecords: List<ExtensionFixtureRecord>,
    val localFieldRejectionSample: ByteArray,
    val unsupportedFormatVersion: Int,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ExtensionFixtureSpec) return false
        return tableName == other.tableName &&
            versionsTableName == other.versionsTableName &&
            ambiguousKeyPair == other.ambiguousKeyPair &&
            sampleRecords == other.sampleRecords &&
            localFieldRejectionSample.contentEquals(other.localFieldRejectionSample) &&
            unsupportedFormatVersion == other.unsupportedFormatVersion
    }

    override fun hashCode(): Int {
        var result = tableName.hashCode()
        result = 31 * result + versionsTableName.hashCode()
        result = 31 * result + ambiguousKeyPair.hashCode()
        result = 31 * result + sampleRecords.hashCode()
        result = 31 * result + localFieldRejectionSample.contentHashCode()
        result = 31 * result + unsupportedFormatVersion
        return result
    }
}
