package co.datapipelines.integration

import co.datapipelines.pages.PagesErrorCodes
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.testcontainers.postgresql.PostgreSQLContainer
import java.util.UUID

/**
 * Local money without a configured currency, on both transports (`1354:338, 340`, `B` 532): the version is released
 * privately, but it is neither exposed, nor switched to from a healthy fixed-money exposure, nor previewed. The same
 * requests succeed once the peer is restarted with a currency.
 */
internal object PagesMintCurrencyScenario {
    private const val REQUIREMENT = "datapipelines.org.currency.code"
    private const val FIXED = 1
    private const val LOCAL = 2
    private const val FIXED_AMOUNT = "41.75"
    private const val LOCAL_AMOUNT = "63.25"

    /** The two pages one transport works on, and the version of each that shows local money. */
    private class Pages(
        val exposed: UUID,
        val unexposed: UUID,
    )

    fun verify(postgres: PostgreSQLContainer) =
        PagesMintWorld.with(postgres, ::author) { world, pages ->
            val peer = world.peer("no-currency")
            val other = world.peer("other")
            for ((transport, own) in pages) {
                withClue(transport) {
                    releasedPrivately(world, peer, transport, own.exposed, LOCAL)
                    releasedPrivately(world, peer, transport, own.unexposed, 1)
                    val local = world.target(own.exposed, LOCAL, LOCAL_AMOUNT)
                    exposureRefused(world, peer, transport, own.unexposed, 1)
                    exposureRefused(world, peer, transport, own.exposed, LOCAL)
                    exposedVersion(world, own.exposed) shouldBe FIXED
                    onCustomerHost(world, other, own.exposed) shouldContain FIXED_AMOUNT
                    world.refused(peer, transport, local, PagesMintWorld.CONFLICT, PagesErrorCodes.PAGE_REQUIREMENT_MISSING)
                    world.mintedAndSeen(peer, transport, world.target(own.exposed, FIXED, FIXED_AMOUNT), viewer = other)
                }
            }
            val currency = mapOf("DATAPIPELINES_ORG_CURRENCY_CODE" to "USD")
            peer.restart(currency)
            other.restart(currency)
            for ((transport, own) in pages) {
                withClue("$transport with a currency") {
                    exposed(world, peer, transport, own.unexposed, 1)
                    exposed(world, peer, transport, own.exposed, LOCAL)
                    onCustomerHost(world, other, own.exposed) shouldContain LOCAL_AMOUNT
                    world.mintedAndSeen(peer, transport, world.target(own.exposed, LOCAL, LOCAL_AMOUNT), viewer = other)
                }
            }
        }

    /** The version becomes current, no exposure moves, and the released page names the missing currency. */
    private fun releasedPrivately(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        page: UUID,
        version: Int,
    ) {
        val exposure = exposedVersion(world, page)
        val site = world.side.siteRevision()
        val fields =
            arrayOf<Pair<String, Any?>>(
                "version" to version,
                "expected_hash" to world.side.hash(IsolationSide.PAGES, page, version),
                "expected_revision" to world.side.designRevision(IsolationSide.PAGES, page),
            )
        val released = send(world, peer, transport, "pages/$page/release", fields)
        withClue(released.body) { released.status shouldBe success(transport) }
        world.db.queryForObject("SELECT current_version FROM pages WHERE id = ?", Int::class.java, page) shouldBe version
        exposedVersion(world, page) shouldBe exposure
        world.side.siteRevision() shouldBe site
        val path =
            when (transport) {
                MintTransport.JSON -> "/api/system/v1/workspaces/${world.workspace}/pages/$page"
                MintTransport.FORM -> requireNotNull(released.location)
            }
        val detail = peer.http.send(world.jwt, "GET", path)
        detail.status shouldBe PagesMintWorld.OK
        detail.body shouldContain REQUIREMENT
    }

    private fun exposureRefused(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        page: UUID,
        version: Int,
    ) {
        val before = world.rows()
        val answer = world.withoutMint { activate(world, peer, transport, page, version) }
        withClue(answer.body) {
            answer.status shouldBe PagesMintWorld.CONFLICT
            answer.body shouldContain PagesErrorCodes.PAGE_REQUIREMENT_MISSING
        }
        world.rows() shouldBe before
    }

    private fun exposed(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        page: UUID,
        version: Int,
    ) {
        val answer = activate(world, peer, transport, page, version)
        withClue(answer.body) { answer.status shouldBe success(transport) }
        exposedVersion(world, page) shouldBe version
    }

    private fun activate(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        page: UUID,
        version: Int,
    ): IsolationResponse {
        val fields = arrayOf<Pair<String, Any?>>("version" to version, "expected_revision" to world.side.siteRevision())
        return send(world, peer, transport, "sites/${world.side.at.site}/pages/$page/activate", fields)
    }

    private fun send(
        world: PagesMintWorld,
        peer: MintPeer,
        transport: MintTransport,
        tail: String,
        fields: Array<Pair<String, Any?>>,
    ): IsolationResponse =
        when (transport) {
            MintTransport.JSON -> {
                peer.http.send(world.jwt, "POST", "/api/system/v1/workspaces/${world.workspace}/$tail", IsolationHttp.json(fields.toMap()))
            }

            MintTransport.FORM -> {
                peer.http.send(world.jwt, "POST", "/pages-admin/${world.workspace}/$tail", IsolationHttp.form(*fields))
            }
        }

    private fun success(transport: MintTransport) = if (transport == MintTransport.JSON) PagesMintWorld.OK else PagesMintWorld.SEE_OTHER

    private fun exposedVersion(
        world: PagesMintWorld,
        page: UUID,
    ): Int? =
        world.db
            .queryForList("SELECT exposed_version FROM site_routes WHERE page_id = ? AND active", Int::class.java, page)
            .singleOrNull()

    /** The page as a visitor reads it on the customer host. */
    private fun onCustomerHost(
        world: PagesMintWorld,
        peer: MintPeer,
        page: UUID,
    ): String {
        val route = world.db.queryForObject("SELECT route FROM site_routes WHERE page_id = ? AND active", String::class.java, page)
        val answer = PagesHostDispatchTestSupport.rawHttp(peer.port, "GET", requireNotNull(route), world.side.at.customerHost)
        withClue(answer.body) { answer.status shouldBe PagesMintWorld.OK }
        return answer.body
    }

    /** Per transport: a page exposed with fixed money whose draft shows local money, and a draft that shows local money. */
    private fun author(world: PagesMintWorld): Map<MintTransport, Pages> {
        val fixed = Money(world, "fixed", mapOf("fixed" to "USD"), FIXED_AMOUNT)
        val local = Money(world, "local", mapOf("money" to "local"), LOCAL_AMOUNT)
        val side = world.side
        return MintTransport.entries.associateWith { transport ->
            val name = "LclMoney${transport.name.lowercase()}"
            val exposed = side.design(IsolationSide.PAGES, fixed.page(name))
            side.release(IsolationSide.PAGES, exposed, FIXED)
            side.expose(exposed, FIXED)
            side.saveDraft(exposed, local.page(name))
            Pages(exposed, side.design(IsolationSide.PAGES, local.page("${name}New")))
        }
    }

    /** One money shape with its source, its public grant and one published record. */
    private class Money(
        private val world: PagesMintWorld,
        kind: String,
        display: Map<String, String>,
        amount: String,
    ) {
        private val side = world.side
        private val shape = "LclPrice${kind.replaceFirstChar(Char::uppercase)}"
        private val source = "${side.at.label}-price-$kind"

        init {
            val field =
                mapOf(
                    "id" to "amount",
                    "label" to "Amount",
                    "type" to "DECIMAL",
                    "precision" to 10,
                    "scale" to 2,
                    "nullable" to false,
                    "display" to display,
                )
            val seen = mapOf("public" to listOf("amount"), "editor" to listOf("amount"))
            val id = side.design(IsolationSide.SHAPES, mapOf("name" to shape, "fields" to listOf(field), "projections" to seen))
            side.release(IsolationSide.SHAPES, id, 1)
            side.setting("editor-shapes/$source", mapOf("shape" to "$shape@1"))
            side.setting(
                "grants/${UUID.randomUUID()}",
                side.grantValue(source) + mapOf("shape" to "$shape@1", "fields" to listOf("amount")),
            )
            side.publishedRecord(source, "$shape@1", mapOf("amount" to amount.toBigDecimal()))
        }

        fun page(name: String): Map<String, Any> {
            val table =
                mapOf(
                    "id" to "t1",
                    "component" to "table@1",
                    "binding" to "prices",
                    "props" to mapOf("caption" to "Prices", "columns" to listOf(mapOf("field" to "amount", "label" to "Amount"))),
                )
            val prices = mapOf("type" to source, "records" to "$shape@1/public", "cardinality" to "many", "required" to true)
            return side.pageBody(name, "Prices") - "demo" +
                mapOf("slots" to mapOf("main" to listOf(table)), "bindings" to mapOf("prices" to prices))
        }
    }
}
