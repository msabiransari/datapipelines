package co.datapipelines.application.pages

import co.datapipelines.pages.OperationOutcome
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.WitnessReconstruction
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID

/**
 * A restore, a hold or a retirement around a first use (#1431; B 384, 398, 400, 410). What only an interruption can leave is
 * served as 503 and finished by the sweep; everything a restore can leave is refused with 409 by running and starting peers
 * and is never written. The one shape that both can leave, an older record behind a committed reservation, is told apart by the
 * operator's hold alone.
 */
class RestoredEnrolledPeersPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: EnrolledPeerRig
    private lateinit var active: EnrolledPeerRig.Peer

    @BeforeEach
    fun enroll() {
        rig = EnrolledPeerRig(root).also { it.enroll() }
        active = rig.Peer("a").also { it.start() }
    }

    @AfterEach
    fun drop() {
        rig.drop()
    }

    /** How far the witness was when its metadata went back to a time before the first use. */
    enum class Lost(
        val code: String,
    ) {
        JOINED(PagesErrorCodes.PAGE_RECOVERY_HOLD),
        WRITTEN(PagesErrorCodes.PAGE_RECOVERY_HOLD),
        RESERVED(PagesErrorCodes.PAGE_UNAVAILABLE),
    }

    @ParameterizedTest
    @EnumSource(Lost::class)
    fun `a witnessed workspace over metadata that has no row of it is refused and never given one`(lost: Lost) {
        rig.backup()
        when (lost) {
            Lost.JOINED -> rig.authority.join(rig.prefix())
            Lost.WRITTEN -> active.write("After")
            Lost.RESERVED -> rig.killed(active) { rig.prefix().state == WorkspacePrefix.State.PENDING }
        }
        rig.serve(rig.restored)

        untouched(lost.code, scanned = 0)
        rig.rows("site_continuity") shouldBe 0
        rig.rows("site_operations") shouldBe 0
    }

    @ParameterizedTest
    @EnumSource(Confirmed::class)
    fun `a confirmed marker that the witness never saw is refused, and only a record in its place is finished`(marker: Confirmed) {
        val insert = "INSERT INTO site_continuity(workspace_id, installation_id, committed_sequence, metadata_epoch) VALUES (?, ?, ?, ?)"
        rig.jdbc.update(insert, rig.workspace, rig.identity.installation, marker.sequence, marker.sequence) shouldBe 1

        untouched(PagesErrorCodes.PAGE_RECOVERY_HOLD, scanned = 1)

        rig.owner.update("DELETE FROM site_continuity") shouldBe 1
        rig.journal { it.initializeFirstUse(rig.scope(), 1L, UUID.randomUUID()) }
        recovers()
    }

    enum class Confirmed(
        val sequence: Long,
    ) {
        ZERO(0L),
        ONE(1L),
    }

    @Test
    fun `a settled first use over its own restored record is refused and the record is never run again`() {
        rig.killed(active) { rig.recorded() }
        rig.backup()
        rig.aged(active.sweep(), 2).sumOf { it.recovered } shouldBe 1
        rig.committed() shouldBe 1L
        rig.serve(rig.restored)

        untouched(PagesErrorCodes.PAGE_RECOVERY_HOLD, scanned = 1)
    }

    /** B 400: the effect committed and the metadata went back behind it. Without the hold this would look like a free slot. */
    @Test
    fun `a held restore of the record over its committed effect is refused everywhere and cancels nothing`() {
        var saved = false
        rig.killed(active) {
            if (!saved && rig.recorded()) {
                rig.backup()
                saved = true
            }
            rig.rows("site_operations") == 1
        }
        rig.name() shouldBe "After"
        val reserved = checkNotNull(rig.prefix().pending)
        val generation = checkNotNull(rig.authority.close(rig.prefix()).holdGeneration)
        rig.serve(rig.restored)
        rig.name() shouldBe "Before"
        val before = rig.evidence()

        val starting = rig.Peer("c").also { it.start() }
        for (peer in listOf(active, starting)) {
            peer.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
            rig.aged(peer.sweep(), SWEEPS) shouldBe List(SWEEPS) { PagesRecoveryReport(true, 1, 0, 0, 0) }
        }
        rig.evidence() shouldBe before
        rig.rows("site_operations") shouldBe 0
        val held = rig.prefix()
        held.state shouldBe WorkspacePrefix.State.HELD
        held.pending shouldBe reserved
        held.holdGeneration shouldBe generation
    }

    @Test
    fun `the same record and reservation without a hold are an interruption that is cancelled once`() {
        rig.killed(active) { rig.prefix().state == WorkspacePrefix.State.PENDING }
        val reserved = checkNotNull(rig.prefix().pending)

        recovers()
        rig.prefix().settledOutcome(reserved) shouldBe OperationOutcome.CANCELLED
        rig.owner.queryForList("SELECT status FROM site_operations ORDER BY reserved_sequence", String::class.java) shouldBe
            listOf(OperationOutcome.CANCELLED.name, OperationOutcome.COMMITTED.name)
    }

    /** B 384: a journal that lost nothing but the membership says what it said before the first use's second step. */
    @Test
    fun `a witness rewound by the membership alone is the first use before it joined`() {
        var saved = byteArrayOf()
        rig.killed(active) {
            if (rig.recorded()) saved = Files.readAllBytes(rig.location.path.resolve("head"))
            rig.prefix().joined
        }
        Files.write(rig.location.path.resolve("head"), saved)
        rig.recorded() shouldBe true

        recovers()
    }

    /** The four columns of V83 cannot tell the record from a confirmed marker at zero; this schema's pair does (B 410). */
    @Test
    fun `a record and a confirmed zero are one row to the previous schema and two answers here`() {
        val confirmed = rig.workspace("confirmed")
        rig.authority.join(rig.prefix(confirmed))
        rig.journal { it.initialize(rig.scope(confirmed)) }
        rig.killed(active) { rig.prefix().joined }

        val previous = "SELECT installation_id, committed_sequence, metadata_epoch, binding_id, binding_generation FROM site_continuity"
        val rows = rig.jdbc.queryForList(previous)
        rows.size shouldBe 2
        rows.first() shouldBe rows.last()
        active.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        active.admitted(confirmed)
        active.write("Served", confirmed)
        rig.name(confirmed) shouldBe "Served"
    }

    @Test
    fun `a workspace hold is refused on a serving installation and a retired installation serves nothing`() {
        active.write("First")
        rig.authority.close(rig.prefix())
        active.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        rig.Peer("b").also { it.start() }.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)

        rig.retire()
        active.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        shouldThrow<IllegalStateException> { rig.Peer("c").start() }
    }

    /** H4: the reconstruction's barrier holds a workspace that the journal has never named. */
    @Test
    fun `a reconstruction holds a recorded first use that never joined`() {
        rig.killed(active) { rig.recorded() }
        WitnessReconstruction(DirectoryWitness(rig.location.path, rig.identity)).rebuild(rig.head(), 2L, "deployment_owner")
        active.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        val before = rig.evidence()

        val starting = rig.Peer("c")
        starting.mount(epoch = 2L)
        starting.start()
        starting.refused(PagesErrorCodes.PAGE_RECOVERY_HOLD)
        rig.aged(starting.sweep(), SWEEPS) shouldBe List(SWEEPS) { PagesRecoveryReport(true, 1, 0, 0, 0) }
        rig.evidence() shouldBe before
        rig.prefix().holdGeneration shouldNotBe null
        rig.recorded() shouldBe true
    }

    /** F1, F2: another installation's marker refuses the whole process, whatever the witness says of the workspace. */
    @ParameterizedTest
    @EnumSource(Witnessed::class)
    fun `a marker of another installation refuses every start`(witnessed: Witnessed) {
        active.write("First")
        if (witnessed == Witnessed.HELD) rig.authority.close(rig.prefix())
        rig.Peer("b").start()
        rig.owner.update("UPDATE site_continuity SET installation_id = ?", UUID.randomUUID()) shouldBe 1
        val before = rig.evidence()

        active.refused(witnessed.code)
        shouldThrow<IllegalStateException> { rig.Peer("c").start() }
        rig.evidence() shouldBe before
    }

    enum class Witnessed(
        val code: String,
    ) {
        READY(PagesErrorCodes.PAGE_UNAVAILABLE),
        HELD(PagesErrorCodes.PAGE_RECOVERY_HOLD),
    }

    /** Refused with [code] by the running peer, refused at a start, and left exactly as it is by every sweep. */
    private fun untouched(
        code: String,
        scanned: Int,
    ) {
        val before = rig.evidence()
        active.refused(code)
        shouldThrow<IllegalStateException> { rig.Peer("c").start() }
        rig.aged(active.sweep(), SWEEPS) shouldBe List(SWEEPS) { PagesRecoveryReport(true, scanned, 0, 0, 0) }
        rig.evidence() shouldBe before
        active.refused(code)
    }

    /** A new peer starts over it, answers 503, finishes it as a cancellation at 1, and the next write lands at 2. */
    private fun recovers() {
        val starting = rig.Peer("d").also { it.start() }
        starting.refused(PagesErrorCodes.PAGE_UNAVAILABLE)
        rig.aged(starting.sweep(), SWEEPS).sumOf { it.recovered } shouldBe 1
        rig.committed() shouldBe 1L
        rig.name() shouldBe "Before"
        starting.write("Next")
        rig.name() shouldBe "Next"
        rig.committed() shouldBe 2L
    }

    private companion object {
        const val SWEEPS = 3
    }
}
