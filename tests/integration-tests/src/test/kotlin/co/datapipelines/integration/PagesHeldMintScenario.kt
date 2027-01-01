package co.datapipelines.integration

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.witness.WorkspacePrefix
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/**
 * One confirmed hold refuses the preview mint on both transports and both peers, also as the first request after a peer
 * restarts, and only a reconciliation lifts it (`1354:346`, `B` 516/519).
 */
internal object PagesHeldMintScenario {
    fun verify(postgres: PostgreSQLContainer) =
        PagesMintWorld.with(postgres, author = {}) { world, _ ->
            val a = world.peer("peer-A")
            val b = world.peer("peer-B")
            val target = world.seededTarget()
            for (transport in MintTransport.entries) {
                world.mintedAndSeen(a, transport, target, viewer = b)
                world.mintedAndSeen(b, transport, target, viewer = a)
            }
            heldRun(world, target, restarted = b, reconciler = a, reconcileBy = MintTransport.JSON)
            heldRun(world, target, restarted = a, reconciler = b, reconcileBy = MintTransport.FORM)
        }

    private fun heldRun(
        world: PagesMintWorld,
        target: MintTarget,
        restarted: MintPeer,
        reconciler: MintPeer,
        reconcileBy: MintTransport,
    ) {
        val both = listOf(reconciler, restarted)
        val editing = HeldEditing(world)
        both.forEach(editing::works)
        val evidence = world.fleet.hold(world.workspace)
        world.fleet.workspaceState(world.workspace).state shouldBe WorkspacePrefix.State.HELD

        both.forEach { peer -> MintTransport.entries.forEach { refused(world, peer, it, target) } }
        for (first in MintTransport.entries) {
            restarted.restart { refused(world, reconciler, first, target) }
            refused(world, restarted, first, target)
            MintTransport.entries.filter { it != first }.forEach { refused(world, restarted, it, target) }
        }
        both.forEach(editing::refused)
        both.forEach { readable(world, it) }

        reconcile(world, reconciler, reconcileBy, evidence)
        for (transport in MintTransport.entries) {
            world.mintedAndSeen(reconciler, transport, target, viewer = restarted)
            world.mintedAndSeen(restarted, transport, target, viewer = reconciler)
        }
        both.forEach(editing::works)
    }

    fun refused(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
    ) = world.refused(peer, transport, target, PagesMintWorld.CONFLICT, PagesErrorCodes.PAGE_RECOVERY_HOLD)

    /** The redacted status names the hold, and the reconciliation form opens, on a peer whose workspace is held. */
    private fun readable(
        world: PagesMintWorld,
        peer: MintPeer,
    ) {
        for (path in listOf("", "/reconcile")) {
            val page = peer.http.send(world.jwt, "GET", "/pages-admin/${world.workspace}/sites/${world.side.at.site}$path")
            withClue("${peer.name} $path ${page.body}") { page.status shouldBe PagesMintWorld.OK }
        }
        val json = peer.http.send(world.jwt, "GET", "/api/system/v1/workspaces/${world.workspace}/sites/${world.side.at.site}")
        withClue("${peer.name} ${json.body}") {
            json.status shouldBe PagesMintWorld.OK
            json.body.lowercase() shouldContain "held"
            json.body shouldNotContain world.side.at.schema
        }
    }

    /** One release: the evidence is used by one operation, the workspace is ready again, and a second attempt is refused. */
    fun reconcile(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        evidence: UUID,
    ) {
        world.fleet.evidenceConsumedBy(evidence) shouldBe emptyList()
        val fields = arrayOf<Pair<String, Any?>>("expected_revision" to world.side.siteRevision(), "evidence_id" to evidence.toString())
        val tail = "${world.workspace}/sites/${world.side.at.site}/reconcile"

        fun send() =
            when (transport) {
                MintTransport.JSON -> {
                    peer.http.send(world.jwt, "POST", "/api/system/v1/workspaces/$tail", IsolationHttp.json(fields.toMap()))
                }

                MintTransport.FORM -> {
                    peer.http.send(world.jwt, "POST", "/pages-admin/$tail", IsolationHttp.form(*fields))
                }
            }
        val released = send()
        withClue("${peer.name} $transport ${released.body}") {
            released.status shouldBe if (transport == MintTransport.JSON) PagesMintWorld.OK else PagesMintWorld.SEE_OTHER
        }
        val state = world.fleet.workspaceState(world.workspace)
        state.state shouldBe WorkspacePrefix.State.READY
        state.markers shouldNotBe null
        val consumer = world.fleet.evidenceConsumedBy(evidence)
        consumer shouldHaveSize 1
        send().status shouldBe PagesMintWorld.CONFLICT
        world.fleet.evidenceConsumedBy(evidence) shouldBe consumer
    }

    /** A working-record edit and a sample read that succeed on a ready workspace and must have no effect on a held one. */
    private class HeldEditing(
        private val world: PagesMintWorld,
    ) {
        private val side = world.side
        private val page = side.exposedPage
        private val version = IsolationSide.CURRENT_VERSION
        private val sampleText = "${side.at.label} title $version"

        fun works(peer: MintPeer) {
            val before = revision()
            val saved = edit(peer)
            withClue("${peer.name} ${saved.body}") { saved.status shouldBe PagesMintWorld.OK }
            revision() shouldBe before + 1
            val sample = sample(peer)
            withClue("${peer.name} ${sample.body}") {
                sample.status shouldBe PagesMintWorld.OK
                sample.body shouldContain sampleText
            }
        }

        fun refused(peer: MintPeer) {
            val before = world.rows()
            val edit = edit(peer)
            val sample = sample(peer)
            withClue("${peer.name} edit ${edit.body}") {
                edit.status shouldBe PagesMintWorld.CONFLICT
                edit.body shouldContain PagesErrorCodes.PAGE_RECOVERY_HOLD
            }
            withClue("${peer.name} sample ${sample.body}") {
                sample.status shouldBe PagesMintWorld.CONFLICT
                sample.body shouldNotContain sampleText
            }
            world.rows() shouldBe before
        }

        private fun revision(): Long =
            requireNotNull(
                world.content.queryForObject("SELECT edit_revision FROM content_records WHERE id = ?", Long::class.java, side.record),
            )

        private fun edit(peer: MintPeer): IsolationResponse {
            val value = side.recordValue(side.next(), "held-run working value") + ("expected_revision" to revision())
            val path = "/api/system/v1/workspaces/${world.workspace}/sites/${side.at.site}/types/${side.type}/records/${side.record}"
            return peer.http.send(world.jwt, "PUT", path, IsolationHttp.json(value))
        }

        private fun sample(peer: MintPeer): IsolationResponse {
            val hash = side.hash(IsolationSide.PAGES, page, version)
            val path = "/pages-admin/${world.workspace}/pages/$page/sample?version=$version&hash=$hash"
            return peer.http.send(world.jwt, "GET", path)
        }
    }
}
