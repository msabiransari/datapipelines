package co.datapipelines.pages.store

import co.datapipelines.pages.witness.WitnessLocation
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class ReaderCustodyTest {
    @TempDir
    lateinit var directory: Path
    private val target = WitnessLocation.Postgres("primary.invalid", 5432, "core", "public")
    private val registry get() = directory.resolve("registry")
    private val reader get() = ReaderCustody(registry, target, "84571", "reader")

    @Test
    fun `only a completed creation on the same cluster and database permits rotation`() {
        val rotations = mutableListOf<Long>()

        fun rotate(
            owner: ReaderCustody,
            oid: Long = 41L,
        ) {
            owner.provision(oid, { error("unexpected creation") }) { rotations.add(it) }
        }
        shouldThrow<IllegalStateException> { rotate(reader) }
        reader.provision(null, { 41L }) { error("unexpected rotation") }
        rotate(reader)
        shouldThrow<IllegalStateException> { rotate(reader, 42L) }
        shouldThrow<IllegalStateException> { rotate(ReaderCustody(registry, target, "84572", "reader")) }
        shouldThrow<IllegalStateException> { rotate(ReaderCustody(registry, target.copy(database = "other"), "84571", "reader")) }
        shouldThrow<IllegalStateException> { rotate(ReaderCustody(registry, target, "84571", "other")) }
        shouldThrow<IllegalStateException> { reader.provision(null, { 42L }) { rotations.add(it) } }
        rotations shouldBe listOf(41L)
        Files.notExists(registry) shouldBe true
    }

    @Test
    fun `pending intent after an interrupted creation never authorizes changing a login`() {
        val record = directory.resolve("registry.metadata-reader.json")
        shouldThrow<IllegalStateException> { reader.provision(null, { error("lost commit reply") }) {} }
        val pending = Files.readString(record)
        var changed = false
        shouldThrow<IllegalStateException> { reader.provision(41L, { 11L }) { changed = true } }
        changed shouldBe false
        Files.readString(record) shouldBe pending
        reader.provision(null, { 52L }) { error("unexpected rotation") }
        reader.provision(52L, { error("unexpected creation") }) { it shouldBe 52L }
    }
}
