package co.datapipelines.application.promotion

import co.datapipelines.dependencies.ExtensionAdapterConfig
import co.datapipelines.dependencies.ExtensionReleaseWrite
import co.datapipelines.dependencies.ExtensionStorageBridge
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PointerState
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredObjectSummary
import co.datapipelines.dependencies.StoredPointerState
import co.datapipelines.dependencies.StoredReleaseSummary
import co.datapipelines.dependencies.StoredVersionState
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.util.UUID

/** Unit tests for [StandardVersionedAdapter]: lock order, idempotent replay, content drift conflict, and immutable insert. */
class StandardVersionedAdapterTest {
    private val workspace = OwnerScope.Workspace(UUID.fromString("00000000-0000-0000-0000-000000000010"))
    private val actor = UUID.fromString("00000000-0000-0000-0000-000000000099")

    private data class Def(
        val key: LogicalObjectKey,
        val version: Int,
        val payload: String,
    )

    @Test
    fun `saveRelease locks, validates, inserts once, replays unchanged, and refuses same-number content drift`() {
        val stored = LinkedHashMap<Pair<ScopedObjectKey, Int>, StoredVersionState>()
        val pointers = LinkedHashMap<ScopedObjectKey, Int>()
        val calls = mutableListOf<String>()
        val adapter = buildAdapter(stored, pointers, calls)

        val def = Def(LogicalObjectKey.of("ns", "item"), 1, "body-v1")
        val ctx = SaveContext(workspace, actor)

        val first = adapter.saveRelease(ctx, def, "hash-v1").shouldBeInstanceOf<SaveOutcome.Added>()
        first.version shouldBe 1
        first.objectCreated shouldBe true
        calls shouldBe listOf("lock", "validate", "insert")

        val scopedKey = ScopedObjectKey(workspace, def.key)
        adapter.setPointerIfNone(workspace, scopedKey, 1) shouldBe true
        adapter.setPointerIfNone(workspace, scopedKey, 2) shouldBe false

        calls.clear()
        val replay = adapter.saveRelease(ctx, def, "hash-v1").shouldBeInstanceOf<SaveOutcome.Unchanged>()
        replay.version shouldBe 1
        replay.servingVersion shouldBe 1
        calls shouldBe listOf("lock")

        calls.clear()
        val conflict = adapter.saveRelease(ctx, def, "hash-drift").shouldBeInstanceOf<SaveOutcome.Conflict>()
        conflict.code shouldBe "test.version.conflict"
        calls shouldBe listOf("lock")

        stored[scopedKey to 2] = StoredVersionState(released = false, bodyHash = "hash-v2")
        val draftCollision = adapter.saveRelease(ctx, def.copy(version = 2), "hash-v2").shouldBeInstanceOf<SaveOutcome.Conflict>()
        draftCollision.code shouldBe "test.version.conflict"

        adapter.listStoredObjects(workspace) shouldBe emptyList()
        adapter.listReleasedVersions(workspace, scopedKey) shouldBe emptyList()
        adapter.readReleased(workspace, scopedKey, 1) shouldBe null
        adapter.existsByName(workspace, "item") shouldBe false
        adapter.findStoredVersion(workspace, scopedKey, 1)?.released shouldBe true
        adapter.findPointer(workspace, scopedKey)?.currentVersion shouldBe 1
        adapter.resolvePinTarget(workspace, "item") shouldBe null
        adapter.validate(workspace, def)
        adapter.precheckAbsent(workspace, listOf(def), actor) shouldBe listOf(null)
        adapter.lockForSave(workspace, listOf(scopedKey))
    }

    private fun buildAdapter(
        stored: LinkedHashMap<Pair<ScopedObjectKey, Int>, StoredVersionState>,
        pointers: LinkedHashMap<ScopedObjectKey, Int>,
        calls: MutableList<String>,
    ): StandardVersionedAdapter<Def> =
        StandardVersionedAdapter(
            StandardVersionedAdapter.Callbacks(
                conflictCode = "test.version.conflict",
                listStoredObjects = { _, _ -> emptyList() },
                listReleasedVersions = { _, _, _ -> emptyList() },
                readReleased = { _, _, _ -> null },
                existsByName = { _, _ -> false },
                findStoredVersion = { _, key, version -> stored[key to version] },
                findPointer = { _, key -> pointers[key]?.let(::StoredPointerState) },
                resolvePinTarget = { _, _ -> null },
                identityOf = { scope, def -> ScopedObjectKey(scope, def.key) },
                versionOf = { it.version },
                validateDefinition = { _, _ -> calls += "validate" },
                lockForSave = { _, _ -> calls += "lock" },
                insertImmutable = { ctx, def, hash ->
                    calls += "insert"
                    val key = ScopedObjectKey(ctx.scope, def.key)
                    val created = stored.keys.none { it.first == key }
                    stored[key to def.version] = StoredVersionState(released = true, bodyHash = hash)
                    created
                },
                setPointerIfNone = { _, key, version ->
                    if (key in pointers) {
                        false
                    } else {
                        pointers[key] = version
                        true
                    }
                },
            ),
        )

    @Test
    fun `factoryForBridge wraps neutral ExtensionStorageBridge with full read and save semantics`() {
        val payloads = LinkedHashMap<Pair<ScopedObjectKey, Int>, Pair<String, ByteArray>>()
        val pointers = LinkedHashMap<ScopedObjectKey, Int>()
        val bridge =
            object : ExtensionStorageBridge {
                override fun listObjects(scope: OwnerScope): List<StoredObjectSummary> =
                    payloads.keys
                        .map { it.first }
                        .distinct()
                        .map { key ->
                            StoredObjectSummary(FamilyKey.PIPELINE, key, key.key.encode(), "n", "d", 1, "h", PointerState.NONE, null)
                        }

                override fun listReleasedVersions(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                ): List<StoredReleaseSummary> =
                    payloads.entries
                        .filter { it.key.first == key }
                        .map { StoredReleaseSummary(it.key.second, it.value.first, "n") }

                override fun readReleasedBytes(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): ByteArray? = payloads[key to version]?.second

                override fun existsByName(
                    scope: OwnerScope,
                    name: String,
                ): Boolean = payloads.isNotEmpty()

                override fun findStoredVersion(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): StoredVersionState? = payloads[key to version]?.let { StoredVersionState(true, it.first) }

                override fun findPointer(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                ): StoredPointerState? = pointers[key]?.let(::StoredPointerState)

                override fun resolvePinTarget(
                    scope: OwnerScope,
                    lookupKey: String,
                ): ScopedObjectKey? = payloads.keys.firstOrNull()?.first

                override fun insertReleased(write: ExtensionReleaseWrite): Boolean {
                    val created = payloads.keys.none { it.first == write.key }
                    payloads[write.key to write.version] = write.bodyHash to write.payloadBytes
                    return created
                }

                override fun setPointerIfNone(
                    scope: OwnerScope,
                    key: ScopedObjectKey,
                    version: Int,
                ): Boolean = pointers.putIfAbsent(key, version) == null
            }

        val factory = StandardVersionedAdapter.factoryForBridge(bridge)
        val port =
            factory.create(
                ExtensionAdapterConfig<Def>(
                    conflictCode = "ext.conflict",
                    identityOf = { s, d -> ScopedObjectKey(s, d.key) },
                    versionOf = { it.version },
                    nameOf = { it.payload },
                    displayNameOf = { it.payload },
                    decode = { bytes -> Def(LogicalObjectKey.of("ns", "item"), 1, String(bytes)) },
                    encode = { it.payload.toByteArray() },
                    validate = { _, _ -> },
                ),
            )

        val def = Def(LogicalObjectKey.of("ns", "item"), 1, "hello")
        val key = ScopedObjectKey(workspace, def.key)
        port.saveRelease(SaveContext(workspace, actor), def, "h1").shouldBeInstanceOf<SaveOutcome.Added>()
        port.setPointerIfNone(workspace, key, 1) shouldBe true
        port.listStoredObjects(workspace).size shouldBe 1
        port.listReleasedVersions(workspace, key).size shouldBe 1
        port.readReleased(workspace, key, 1)?.payload shouldBe "hello"
        port.existsByName(workspace, "hello") shouldBe true
        port.resolvePinTarget(workspace, "hello") shouldBe key
    }
}
