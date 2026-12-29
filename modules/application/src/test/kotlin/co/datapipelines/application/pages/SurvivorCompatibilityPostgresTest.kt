package co.datapipelines.application.pages

import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import java.nio.file.Path
import java.util.UUID

/**
 * Peers that were admitted before a wider peer wrote (r3 H.2.2 d1 and d5(3)): a design-narrow one keeps serving what it
 * supports and refuses the rest before any reservation, and one that cannot read a newer witness frame stops altogether.
 */
class SurvivorCompatibilityPostgresTest {
    @TempDir
    lateinit var root: Path

    private var rig: EnrolledPeerRig? = null

    @AfterEach
    fun cleanup() {
        rig?.drop()
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d1 a page-format-narrow survivor refuses the newer format and settles a compatible edit`(backend: CustodyBackend) {
        designNarrow(backend, "schemas.page@2") { it.pageNarrow }
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d1 a catalog-narrow survivor refuses the newer component and settles a compatible edit`(backend: CustodyBackend) {
        designNarrow(backend, "catalogIds.table@1") { it.without("table@1") }
    }

    private fun designNarrow(
        backend: CustodyBackend,
        requirement: String,
        narrow: (PagesCapabilities) -> PagesCapabilities,
    ) {
        val scene = scene(backend)
        val survivor = scene.rig.Peer("narrow", narrow(scene.rig.fleet)).also { it.start() }
        scene.widenOther()

        val before = scene.rig.evidence()
        val sample = DesignAddress(scene.served, DesignKind.PAGE, UUID.randomUUID())
        val refusal =
            shouldThrow<DatapipelinesException> {
                survivor.commands().save(DesignEdit(sample, scene.actor, null), SurvivorBodies.SAMPLE)
            }
        refusal.code shouldBe PagesErrorCodes.PAGE_INCOMPATIBLE
        refusal.message shouldContain requirement
        scene.rig.evidence() shouldBe before
        scene.rig.rows("page_versions", scene.served) shouldBe 0

        survivor.browser().count(scene.served) shouldBe 0
        val settled = scene.sequence()
        survivor.page(scene.served, SurvivorBodies.PLAIN, scene.actor)
        scene.sequence() shouldBe settled + 1
        survivor.browser().count(scene.served) shouldBe 1
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d1 d5-3 a journal-1 peer stops reading and writing after the level-2 pin and does not restart`(backend: CustodyBackend) {
        val scene = scene(backend)
        val old = scene.rig.Peer("journal-one", scene.rig.fleet.journalOne).also { it.start() }
        old.admitted(scene.served)
        old.write("Settled before the pin", scene.served)
        scene.widenOther()

        val before = scene.rig.evidence()
        old.refused(PagesErrorCodes.PAGE_UNAVAILABLE, scene.served)
        shouldThrow<DatapipelinesException> { old.page(scene.served, SurvivorBodies.PLAIN, scene.actor) }.code shouldBe
            PagesErrorCodes.PAGE_UNAVAILABLE
        shouldThrow<IllegalStateException> { old.start() }
        scene.rig.evidence() shouldBe before
        scene.rig.rows("page_versions", scene.served) shouldBe 0
        scene.rig
            .Peer("current")
            .also { it.start() }
            .write("Served by the current peer", scene.served)
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d1 a level-2 pin between the preview and the reservation refuses before anything is reserved`(backend: CustodyBackend) {
        val scene = scene(backend)
        val old = scene.rig.Peer("journal-one", scene.rig.fleet.journalOne).also { it.start() }
        val (code, ran, unchanged) = scene.pinnedDuringPreview(old)
        code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        ran shouldBe false
        unchanged shouldBe true
    }

    /** The same interleaving on a peer that reads the new frame settles: the pin alone does not refuse the write. */
    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d1 control a current peer settles across the same level-2 pin`(backend: CustodyBackend) {
        val scene = scene(backend)
        val settled = scene.sequence()
        val (code, ran, unchanged) = scene.pinnedDuringPreview(scene.wide)
        code shouldBe null
        ran shouldBe true
        unchanged shouldBe false
        scene.sequence() shouldBe settled + 1
    }

    /** Two joined workspaces of one installation; both hold a released shape and neither holds a page. */
    private inner class Scene(
        val rig: EnrolledPeerRig,
    ) {
        val wide = rig.Peer("wide").also { it.start() }
        val actor = rig.designer()
        val served = rig.workspace
        val other = rig.workspace("other")

        init {
            listOf(served, other).forEach { rig.releasedShape(wide, it, actor) }
        }

        /** The wider peer's save and settled registration, both in the other workspace. */
        fun widenOther() {
            wide.page(other, SurvivorBodies.SAMPLE, actor)
            rig.registerSettlement(other)
        }

        fun sequence(): Long = checkNotNull(rig.prefix(served).markers).metadata.committedSequence

        /** The refusal code, whether the effect ran, and whether the pin is the last thing that was written anywhere. */
        fun pinnedDuringPreview(peer: EnrolledPeerRig.Peer): Triple<String?, Boolean, Boolean> {
            var ran = false
            var pinned: List<Any?>? = null
            val outcome =
                runCatching {
                    peer.writer().mutate(DesignAddress(served, DesignKind.SHAPE, UUID.randomUUID()), {
                        rig.registerSettlement(other)
                        pinned = rig.evidence()
                    }) {
                        ran = true
                        rig.rename("Raced", served)
                    }
                }
            val code = outcome.exceptionOrNull()?.let { (it as DatapipelinesException).code }
            return Triple(code, ran, rig.evidence() == checkNotNull(pinned))
        }
    }

    private fun scene(backend: CustodyBackend): Scene {
        val enrolled = EnrolledPeerRig(root, backend).also { rig = it }
        enrolled.enroll()
        enrolled.witness.installCustody()
        return Scene(enrolled)
    }
}
