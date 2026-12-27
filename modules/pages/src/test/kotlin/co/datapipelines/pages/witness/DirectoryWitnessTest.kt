package co.datapipelines.pages.witness

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class DirectoryWitnessTest {
    @TempDir
    lateinit var directory: Path

    private val identity = WitnessIdentity(UUID.randomUUID(), UUID.randomUUID())
    private val seed = "deployment".toByteArray()

    @Test
    fun `the committed selector excludes an orphan and history must verify before reconstruction`() {
        val backend = provisionedDirectory()
        val first = backend.provision(1, seed)
        val orphan = WitnessFrames.encode(identity, first, 2, WitnessKind.RESERVE, "interrupted".toByteArray())
        val digest = WitnessFrames.decode(orphan, identity).head.digest
        Files.write(directory.resolve(digest), orphan)
        val peer = DirectoryWitness(directory, identity)
        peer.read().head shouldBe first
        val winner = peer.advance(first, 2, WitnessKind.HOLD, "suspend".toByteArray())
        backend.verifyPrefix() shouldBe winner
        val selected = mutableListOf<WitnessHead>()
        backend.replay { selected.add(it.head) } shouldBe winner
        selected shouldBe listOf(winner, first)
        backend.read().predecessor shouldBe first.digest
        shouldThrow<IllegalStateException> { backend.advance(first, 2, WitnessKind.RESERVE, seed) }
        shouldThrow<IllegalArgumentException> { backend.advance(winner, 1, WitnessKind.RELEASE, seed) }
        backend.read().head shouldBe winner
        Files.delete(directory.resolve(first.digest))
        shouldThrow<IllegalStateException> { backend.verifyPrefix() }
    }

    @Test
    fun `a missing or broken selector cannot bootstrap from participant data or an orphan`() {
        val backend = provisionedDirectory()
        shouldThrow<IllegalStateException> { backend.read() }
        val first = backend.provision(0, seed)
        val wrong = DirectoryWitness(directory, identity.copy(installation = UUID.randomUUID()))
        shouldThrow<IllegalArgumentException> { wrong.read() }
        val entry = directory.resolve(first.digest)
        val damaged = Files.readAllBytes(entry)
        damaged[damaged.lastIndex] = 0
        Files.write(entry, damaged)
        shouldThrow<IllegalStateException> { backend.read() }
        Files.delete(directory.resolve("head"))
        shouldThrow<IllegalStateException> { backend.provision(0, seed) }
        Files.exists(directory.resolve("head")) shouldBe false
    }

    @Test
    fun `two independent handles compete against the same pinned predecessor`() {
        val backend = provisionedDirectory()
        val initial = backend.provision(0, seed)
        val start = CyclicBarrier(2)
        val results =
            Executors.newFixedThreadPool(2).use { pool ->
                val attempts =
                    listOf("left", "right").map { label ->
                        pool.submit(
                            Callable {
                                val peer = DirectoryWitness(directory, identity)
                                start.await(5, TimeUnit.SECONDS)
                                runCatching { peer.advance(initial, 0, WitnessKind.RESERVE, label.toByteArray()) }
                            },
                        )
                    }
                attempts.map { it.get(10, TimeUnit.SECONDS) }
            }
        val winner = results.single { it.isSuccess }.getOrThrow()
        checkNotNull(results.single { it.isFailure }.exceptionOrNull())::class shouldBe IllegalStateException::class
        winner.sequence shouldBe 1L
        DirectoryWitness(directory, identity).read().head shouldBe winner
        val retired = backend.advance(winner, 1, WitnessKind.RETIRE, seed)
        shouldThrow<IllegalStateException> { backend.advance(retired, 1, WitnessKind.RELEASE, seed) }
        backend.read().head shouldBe retired
    }

    private fun provisionedDirectory(): DirectoryWitness {
        Files.createFile(directory.resolve("writer.lock"))
        return DirectoryWitness(directory, identity)
    }
}
