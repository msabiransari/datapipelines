package co.datapipelines.integration

import co.datapipelines.pages.PagesErrorCodes
import com.fasterxml.jackson.databind.SerializationFeature
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.testcontainers.postgresql.PostgreSQLContainer

/**
 * One saved page that meets all four design ceilings exactly: a peer with those ceilings mints it, and a peer with any one
 * of them lowered by one refuses the same version and inputs and changes nothing (`1354:336`, `B` 66/526).
 */
internal object PagesMintLimitScenario {
    private const val COMPONENTS = "DATAPIPELINES_PAGES_MAX_COMPONENTS"
    private const val BINDINGS = "DATAPIPELINES_PAGES_MAX_BINDINGS"
    private const val ROWS = "DATAPIPELINES_PAGES_MAX_ROWS"
    private const val DESIGN_BYTES = "DATAPIPELINES_PAGES_MAX_DESIGN_BYTES"

    /** The environment name of each ceiling and the setting a refusal must name. */
    private val SETTINGS =
        mapOf(
            COMPONENTS to "max-components",
            BINDINGS to "max-bindings",
            ROWS to "max-rows",
            DESIGN_BYTES to "max-design-bytes",
        )
    private const val PAGE_ROWS = 3

    private class Fitted(
        val target: MintTarget,
        val ceilings: Map<String, Long>,
    )

    fun verify(postgres: PostgreSQLContainer) =
        PagesMintWorld.with(postgres, ::author) { world, page ->
            val fit = world.peer("exact-fit", page.ceilings.mapValues { it.value.toString() })
            for (transport in MintTransport.entries) world.mintedAndSeen(fit, transport, page.target, viewer = fit)
            for ((variable, setting) in SETTINGS) {
                val lowered = page.ceilings + (variable to page.ceilings.getValue(variable) - 1)
                val peer = world.peer("one less $setting", lowered.mapValues { it.value.toString() })
                val before = world.rows()
                for (transport in MintTransport.entries) {
                    world.refused(
                        peer,
                        transport,
                        page.target,
                        PagesMintWorld.TOO_LARGE,
                        PagesErrorCodes.PAGE_LIMIT_EXCEEDED,
                        setting,
                    )
                }
                withClue(setting) { world.rows() shouldBe before }
                world.retire(peer)
            }
            for (transport in MintTransport.entries) world.minted(fit, transport, page.target)
        }

    /** Three components over two bindings, the larger of which pages by three rows. */
    private fun author(world: PagesMintWorld): Fitted {
        val side = world.side
        val name = "LclExactFit"
        val base = side.pageBody(name, "Exact fit")

        fun table(
            id: String,
            binding: String,
        ) = mapOf(
            "id" to id,
            "component" to "table@1",
            "binding" to binding,
            "props" to mapOf("caption" to id, "columns" to listOf(mapOf("field" to "title", "label" to "Title"))),
        )

        fun binding(rows: Int) =
            mapOf(
                "type" to side.type,
                "records" to "${side.shapeRef}/public",
                "cardinality" to "many",
                "required" to true,
                "paging" to mapOf("size" to rows),
            )
        val heading = mapOf("id" to "h1", "component" to "heading@1", "props" to mapOf("text" to "Exact fit"))
        val instances = listOf(heading, table("t1", "wide"), table("t2", "narrow"))
        val bindings = mapOf("wide" to binding(PAGE_ROWS), "narrow" to binding(PAGE_ROWS - 1))
        val body = base - "demo" + mapOf("slots" to mapOf("main" to instances), "bindings" to bindings)
        val page = side.design(IsolationSide.PAGES, body)
        side.release(IsolationSide.PAGES, page, 1)
        val target = world.target(page, 1, "${side.at.label} published value")
        val ceilings =
            mapOf(
                COMPONENTS to instances.size.toLong(),
                BINDINGS to bindings.size.toLong(),
                ROWS to PAGE_ROWS.toLong(),
                DESIGN_BYTES to canonicalSize(body, target.hash),
            )
        return Fitted(target, ceilings)
    }

    /** The size of the saved canonical body, proven by its digest. */
    private fun canonicalSize(
        body: Map<String, Any>,
        hash: String,
    ): Long {
        val canonical = IsolationHttp.MAPPER.writer(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(body)
        PagesHostDispatchBudgetSeeding.sha256Hex(canonical) shouldBe hash
        return canonical.size.toLong()
    }
}
