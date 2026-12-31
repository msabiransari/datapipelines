package co.datapipelines.integration

import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PreviewRedisScripts
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Redis runs the mint and its answer is lost: the caller learns only that the store is unavailable, no peer mints until
 * preview recovery has run against the running Redis, and then one handoff is used once (`1354:336`).
 */
internal object PagesLostReplyScenario {
    fun verify(postgres: PostgreSQLContainer) =
        PagesMintWorld.with(postgres, author = {}) { world, _ ->
            val a = world.peer("peer-A")
            val b = world.peer("peer-B")
            val target = world.seededTarget()
            for (transport in MintTransport.entries) world.mintedAndSeen(a, transport, target, viewer = b)

            val written = MintTransport.entries.map { lostMint(world, a, it, target) }.toSet()
            written shouldHaveSize MintTransport.entries.size

            world.fleet.restartRedis()
            world.tokenKeys() shouldContainAll written
            MintTransport.entries.forEach { unavailable(world, a, it, target) }
            b.restart()
            MintTransport.entries.forEach { unavailable(world, b, it, target) }
            world.tokenKeys() shouldContainAll written

            world.fleet.recoverPreview()
            world.tokenKeys().shouldBeEmpty()
            for (transport in MintTransport.entries) {
                world.mintedAndSeen(a, transport, target, viewer = b)
                world.mintedAndSeen(b, transport, target, viewer = a)
                consumedOnce(world, a, b, world.minted(a, transport, target))
            }
        }

    /** One mint whose reply is lost; answers the token key that Redis nevertheless wrote. */
    fun lostMint(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
    ): String =
        withClue("${peer.name} $transport") {
            val tokens = world.tokenKeys()
            val reads = peer.liveReads()
            val (calls, bytes) = peer.link.lost
            val answer = peer.link.losing { world.mint(peer, transport, target) }
            withClue(answer.body) {
                (answer.status to answer.code) shouldBe (PagesMintWorld.UNAVAILABLE to PagesErrorCodes.PAGE_UNAVAILABLE)
                answer.handoff shouldBe null
            }
            peer.liveReads() shouldBe reads
            peer.link.lost.first shouldBe calls + 1
            peer.link.lost.second shouldBeGreaterThan bytes
            val added = world.tokenKeys() - tokens
            added shouldHaveSize 1
            world.fleet.keep(added.single())
            added.single()
        }

    fun unavailable(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        target: MintTarget,
    ) = world.refused(peer, transport, target, PagesMintWorld.UNAVAILABLE, PagesErrorCodes.PAGE_UNAVAILABLE)

    /** Both peers exchange the same handoff at the same time and one of them wins. */
    private fun consumedOnce(
        world: PagesMintWorld,
        a: MintPeer,
        b: MintPeer,
        handoff: String,
    ) {
        val pool = Executors.newFixedThreadPool(2)
        try {
            val answers = pool.invokeAll(listOf(a, b).map { Callable { world.exchange(it, handoff) } }).map { it.get() }
            answers.map { it.status } shouldContainExactlyInAnyOrder listOf(PagesMintWorld.SEE_OTHER, PagesMintWorld.NOT_FOUND)
            answers.count { it.header("set-cookie") != null } shouldBe 1
        } finally {
            pool.shutdownNow()
        }
        world.tokenKeys().none { PreviewRedisScripts.sha256Hex(handoff) in it } shouldBe true
    }
}
