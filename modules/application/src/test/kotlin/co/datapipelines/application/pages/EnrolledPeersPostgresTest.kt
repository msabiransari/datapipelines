package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.RegistryReader
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A1/A3 (original lines 295 and 337): two serving peers of one enrolled installation, each with its own read-only registry
 * mount and the production [EnrolledStartup]. A metadata or a witness restore behind an active peer is refused by that peer
 * and by every peer that starts; a mount that is stale, missing or partly copied after a publication is refused on its own
 * peer until the original publication is verified there.
 */
class EnrolledPeersPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: EnrolledPeerRig

    @BeforeEach
    fun enroll() {
        rig = EnrolledPeerRig(root).also { it.enroll() }
    }

    @AfterEach
    fun drop() {
        rig.drop()
    }

    @Test
    fun `a metadata restore behind an active peer is refused by it and by a peer that starts`() {
        val active = rig.Peer("a").also { it.start() }
        val second = rig.Peer("b").also { it.start() }
        active.write("First")
        SharedPostgres.ownerJdbc.execute("""CREATE DATABASE "${rig.restored}" TEMPLATE "${rig.live}"""")
        active.write("Second")
        second.admitted()

        rig.serve(rig.restored)
        rig.name() shouldBe "First"
        refusedEverywhere(active, second, rig.Peer("c"))
        rig.name() shouldBe "First"

        // The control: the same peers and the same history admit the metadata they were written with.
        rig.serve(rig.live)
        listOf(active, second, rig.Peer("d")).forEach { it.start() }
        active.admitted()
        second.write("Third")
        rig.committed() shouldBe 3L
    }

    @Test
    fun `a witness restore behind an active peer is refused by it and by a peer that starts`() {
        val active = rig.Peer("a").also { it.start() }
        val second = rig.Peer("b").also { it.start() }
        active.write("First")
        val stale = Files.readAllBytes(rig.location.path.resolve("head"))
        active.write("Second")
        val current = Files.readAllBytes(rig.location.path.resolve("head"))

        Files.write(rig.location.path.resolve("head"), stale)
        refusedEverywhere(active, second, rig.Peer("c"))
        rig.name() shouldBe "Second"

        Files.write(rig.location.path.resolve("head"), current)
        active.admitted()
        second.write("Third")
        rig.committed() shouldBe 3L
    }

    @Test
    fun `a stale, missing or partial mount after a publication is refused on its peer until the original is verified on both`() {
        val first = rig.Peer("a").also { it.start() }
        val second = rig.Peer("b").also { it.start() }
        first.write("First")
        val before = rig.published
        val old = Files.readAllBytes(rig.operator)

        // Interrupted before the replacement: nothing was published, and both peers still verify the predecessor.
        shouldThrow<IllegalStateException> { rig.custodian.update(before) { error("interrupted") } }
        Files.readAllBytes(rig.operator).contentEquals(old) shouldBe true
        listOf(first, second).forEach { it.admitted() }

        val next = rig.custodian.update(before) { rig.record(3) }
        val bytes = Files.readAllBytes(rig.operator)
        first.mount(bytes, next)
        // A running peer keeps the pin it started with: the replacement admits nothing on it before a verified restart.
        first.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        first.start()
        first.write("Second")

        val mounts: Map<String, () -> Unit> =
            mapOf(
                "stale file" to { second.mount(old, next) },
                "stale receipt" to { second.mount(bytes, before) },
                "missing file" to { second.mount(null, next) },
                "partial file" to { second.mount(bytes.copyOf(bytes.size / 2), next) },
            )
        for ((state, arrange) in mounts) {
            withClue(state) {
                arrange()
                second.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
                shouldThrow<Exception> { second.start() }
                runCatching { RegistryReader.verified(second.registry, next) }.isSuccess shouldBe (state == "stale receipt")
            }
        }
        second.mount(bytes, next)
        listOf(first, second).forEach {
            RegistryReader.verified(it.registry, next).generation shouldBe 3L
            it.start()
        }
        second.write("Third")
        first.admitted()
        rig.committed() shouldBe 3L
    }

    private fun refusedEverywhere(
        active: EnrolledPeerRig.Peer,
        second: EnrolledPeerRig.Peer,
        starting: EnrolledPeerRig.Peer,
    ) {
        val head = rig.head()
        active.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        second.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        shouldThrow<IllegalStateException> { starting.start() }
        shouldThrow<IllegalStateException> { active.start() }
        rig.head() shouldBe head
    }

    /** B2 (red on `da3f37989`): the first durable step of a first use has landed and nothing else has. */
    @Test
    fun `a peer starts over a first use that stopped after its first durable step and serves the healthy sibling`() {
        val sibling = rig.workspace("sibling")
        val writing = rig.Peer("a").also { it.start() }
        writing.write("Healthy", sibling)
        rig.killed(writing) { rig.prefix().joined || rig.rows("site_continuity") > 0 }

        interrupted(rig.Peer("c"), sibling)
    }

    /** B3 (red on `da3f37989`): the reservation is witnessed and its writer is gone. */
    @Test
    fun `a peer starts over a pending reservation, serves the healthy sibling and recovers the reservation itself`() {
        val sibling = rig.workspace("sibling")
        val writing = rig.Peer("a").also { it.start() }
        writing.write("Healthy", sibling)
        rig.killed(writing) { rig.prefix().state == WorkspacePrefix.State.PENDING }

        interrupted(rig.Peer("c"), sibling)
    }

    /** K1: a witnessed membership with no metadata row is a lost marker. Nothing ever writes it again. */
    @Test
    fun `a joined workspace without its metadata row is held on every entry, refused at startup and never given a row`() {
        val active = rig.Peer("a").also { it.start() }
        rig.authority.join(rig.prefix())

        active.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        shouldThrow<IllegalStateException> { rig.Peer("c").start() }
        rig.aged(active.sweep(), SWEEPS).forEach { it shouldBe PagesRecoveryReport(true, 0, 0, 0, 0) }
        rig.rows("site_continuity") shouldBe 0
        active.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
    }

    /** [starting] is admitted, answers 503 only on the interrupted workspace, and its own sweep finishes that one. */
    private fun interrupted(
        starting: EnrolledPeerRig.Peer,
        sibling: UUID,
    ) {
        starting.start()
        starting.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        starting.admitted(sibling)
        rig.aged(starting.sweep(), SWEEPS).sumOf { it.recovered } shouldBe 1
        rig.name() shouldBe "Before"
        rig.committed() shouldBe 1L
        starting.write("Next")
        rig.name() shouldBe "Next"
        rig.committed() shouldBe 2L
    }

    private companion object {
        const val SWEEPS = 3
    }
}
