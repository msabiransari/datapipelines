package co.datapipelines.application.promotion

import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.dependencies.StoredPointerState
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

        val adapter =
            StandardVersionedAdapter<Def>(
                StandardVersionedAdapter.Callbacks(
                    conflictCode = "test.version.conflict",
                    listStoredObjects = { emptyList() },
                    listReleasedVersions = { _, _ -> emptyList() },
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

        val def = Def(LogicalObjectKey.of("ns", "item"), 1, "body-v1")
        val ctx = SaveContext(workspace, actor)

        // First insert -> Added
        val first = adapter.saveRelease(ctx, def, "hash-v1").shouldBeInstanceOf<SaveOutcome.Added>()
        first.version shouldBe 1
        first.objectCreated shouldBe true
        calls shouldBe listOf("lock", "validate", "insert")

        // First-install sets pointer; second call is sticky (no move)
        val scopedKey = ScopedObjectKey(workspace, def.key)
        adapter.setPointerIfNone(workspace, scopedKey, 1) shouldBe true
        adapter.setPointerIfNone(workspace, scopedKey, 2) shouldBe false

        // Exact replay -> Unchanged with zero validate/insert calls
        calls.clear()
        val replay = adapter.saveRelease(ctx, def, "hash-v1").shouldBeInstanceOf<SaveOutcome.Unchanged>()
        replay.version shouldBe 1
        replay.servingVersion shouldBe 1
        calls shouldBe listOf("lock")

        // Same-number content drift -> Conflict with zero writes
        calls.clear()
        val conflict = adapter.saveRelease(ctx, def, "hash-drift").shouldBeInstanceOf<SaveOutcome.Conflict>()
        conflict.code shouldBe "test.version.conflict"
        calls shouldBe listOf("lock")

        // Draft collision at version 2 -> Conflict
        stored[scopedKey to 2] = StoredVersionState(released = false, bodyHash = "hash-v2")
        val draftCollision = adapter.saveRelease(ctx, def.copy(version = 2), "hash-v2").shouldBeInstanceOf<SaveOutcome.Conflict>()
        draftCollision.code shouldBe "test.version.conflict"
    }
}
