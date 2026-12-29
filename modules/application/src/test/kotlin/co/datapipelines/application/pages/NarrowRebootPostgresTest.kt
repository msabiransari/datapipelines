package co.datapipelines.application.pages

import co.datapipelines.application.promotion.PromotionStagedVersionRepository
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.EnumSource
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

/**
 * A restart scans the whole installation (r3 H.2.2 d2 and d5(2)): a compatible workspace that is visited first never admits
 * an incompatible one behind it, and nothing opens before the refusal.
 */
class NarrowRebootPostgresTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: EnrolledPeerRig
    private lateinit var wide: EnrolledPeerRig.Peer
    private lateinit var actor: UUID

    @AfterEach
    fun cleanup() {
        if (::rig.isInitialized) rig.drop()
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d2-i a retained page of format 2 behind a compatible one refuses a page-narrow restart`(backend: CustodyBackend) {
        enroll(backend)
        val (first, second) = workspaces()
        wide.page(first, SurvivorBodies.PLAIN, actor)
        rig.releasedShape(wide, second, actor)
        wide.page(second, SurvivorBodies.SAMPLE, actor)
        refusesNarrowBootsWide(rig.fleet.pageNarrow)
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d2-ii a retained newer component behind a compatible page refuses a catalog-narrow restart`(backend: CustodyBackend) {
        enroll(backend)
        val (first, second) = workspaces()
        wide.page(first, SurvivorBodies.PLAIN, actor)
        wide.page(second, SurvivorBodies.NEWER_COMPONENT, actor)
        boots(rig.fleet.pageNarrow) shouldBe 1
        refusesNarrowBootsWide(rig.fleet.without("text@1"))
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d2-iii a staged page of format 2 behind a compatible one refuses a page-narrow restart`(backend: CustodyBackend) {
        enroll(backend)
        val (first, second) = workspaces()
        rig.stageEnvelope(wide, first, actor, SurvivorBodies.PLAIN, 1)
        boots(rig.fleet.pageNarrow) shouldBe 1
        rig.stageEnvelope(wide, second, actor, SurvivorBodies.SAMPLE, 2)
        refusesNarrowBootsWide(rig.fleet.pageNarrow)
    }

    /** The envelope's format is not the body's: a sample-free page of a newer sender stays readable for a narrow peer. */
    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d2 control a format-2 transfer of a sample-free page boots and a format-1 registry refuses`(backend: CustodyBackend) {
        enroll(backend)
        val (first, _) = workspaces()
        rig.stageEnvelope(wide, first, actor, SurvivorBodies.PLAIN, 2)
        boots(rig.fleet.pageNarrow) shouldBe 1

        val registry = WitnessCoordinates.encode(WitnessCoordinates.document(Files.readAllBytes(rig.operator)) + ("format" to 1L))
        val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(registry))
        val old = rig.Peer("registry-one")
        old.mount(registry, RegistryPin(rig.published.generation, digest))
        val before = rig.evidence()
        var opened = 0
        shouldThrow<Exception> { restart(old, rig.fleet) { opened++ } }
        opened shouldBe 0
        rig.evidence() shouldBe before
    }

    @ParameterizedTest
    @EnumSource(CustodyBackend::class)
    internal fun `d5-2 an enrollment that requires a component refuses a peer without it`(backend: CustodyBackend) {
        enroll(backend, listOf("table@1"))
        val before = rig.evidence()
        val narrow = rig.Peer("narrow", rig.fleet.without("table@1"))
        shouldThrow<IllegalStateException> { narrow.start() }
        shouldThrow<DatapipelinesException> { narrow.write("Refused") }.code shouldBe PagesErrorCodes.PAGE_UNAVAILABLE
        refusesNarrowBootsWide(rig.fleet.without("table@1"))
        rig.evidence() shouldBe before
        rig.Peer("other", rig.fleet.without("text@1")).start()
    }

    private fun refusesNarrowBootsWide(narrow: PagesCapabilities) {
        val before = rig.evidence()
        var opened = 0
        shouldThrow<IllegalStateException> { restart(rig.Peer("narrow-${UUID.randomUUID()}", narrow), narrow) { opened++ } }
        opened shouldBe 0
        rig.evidence() shouldBe before
        boots(rig.fleet) shouldBe 1
    }

    /** How often the stores were opened by a restart that is admitted. */
    private fun boots(fleet: PagesCapabilities): Int {
        var opened = 0
        restart(rig.Peer("boot-${UUID.randomUUID()}", fleet), fleet) { opened++ }
        return opened
    }

    private fun restart(
        peer: EnrolledPeerRig.Peer,
        fleet: PagesCapabilities,
        open: () -> Unit,
    ) {
        peer.startup.verifyWithStores(fleet, rig.jdbc, null, open) {
            DesignCompatibility(fleet).verifyRetained(rig.jdbc, PromotionStagedVersionRepository(NamedParameterJdbcTemplate(rig.jdbc)))
        }
    }

    /** In the order in which both scans visit them. */
    private fun workspaces(): Pair<UUID, UUID> {
        val (first, second) = List(2) { UUID.randomUUID() }.sortedBy { it.toString() }
        listOf(first, second).forEach {
            rig.jdbc.update("INSERT INTO workspaces(id, name, display_name) VALUES (?, ?, 'Before')", it, "w-$it") shouldBe 1
        }
        return first to second
    }

    private fun enroll(
        backend: CustodyBackend,
        requiredIds: List<String> = emptyList(),
    ) {
        rig = EnrolledPeerRig(root, backend)
        rig.enroll(requiredIds)
        wide = rig.Peer("wide").also { it.start() }
        actor = rig.designer()
    }
}
