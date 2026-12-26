package co.datapipelines.web.navigation

import co.datapipelines.pipeline.NavigationFamily
import co.datapipelines.pipeline.NavigationRequest
import co.datapipelines.pipeline.NavigationRow
import co.datapipelines.pipeline.PipelineErrorCodes
import co.datapipelines.pipeline.ReadLens
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.util.UUID

class TreeProjectionTest {
    private val projection = TreeProjection()
    private val workspace = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val rows = List(201) { index -> NavigationRow("scope/a/match_$index", "Display $index", UUID.randomUUID(), 1, null) }

    @Test
    fun `Pages destinations carry only the selected workspace and resource and cursors remain view scoped`() {
        val first =
            projection.page(NavigationFamily.PAGES, workspace, actor, ReadLens.Everything, "scope", "scope", "match", null) { rows }
        val leaves = first.nodes.filter { it.kind == "artifact" }
        leaves.size shouldBe NavigationRequest.PAGE_SIZE
        leaves.forEach { it.href shouldBe "/pages-admin/$workspace/pages/${it.resourceId}" }
        val after = requireNotNull(first.nextCursor)
        shouldThrow<DatapipelinesException> {
            projection.page(NavigationFamily.PAGES, workspace, actor, ReadLens.NOTHING, "scope", "scope", "match", after) {
                error("a cursor crossed views")
            }
        }
    }

    /** #758: identical input/expected vectors live in reusable-tree.test.mjs. */
    @Test
    fun `tree query whitespace vectors reach the loader and query echo normalized`() {
        listOf(
            "\uFEFFa\u3000\u3000b\u00A0" to "a b",
            "\u00A0 x\t\ny " to "x y",
            "\u2028only" to "only",
            "\t\n\u000B\u000C\r \u00A0\u1680\u2000\u2001\u2002\u2003\u2004\u2005\u2006" +
                "\u2007\u2008\u2009\u200A\u2028\u2029\u202F\u205F\u3000\uFEFF" to "",
        ).forEach { (input, expected) ->
            val term = expected.ifEmpty { null }
            val row = NavigationRow("scope/a/${expected.ifEmpty { "browse" }}", "Display", UUID.randomUUID(), 1, null)
            val page =
                answer(query = input) { request ->
                    request.query shouldBe term
                    listOf(row).filter { request.query == null || it.path.contains(request.query.orEmpty()) }
                }
            page.query shouldBe term
            page.mode shouldBe if (term == null) "browse" else "search"
            page.nodes.count { it.match } shouldBe if (term == null) 0 else 1
        }
    }

    @Test
    fun `unicode whitespace runs share the normalized continuation identity`() {
        val cursor = answer(query = "a\u3000\u3000b") { rows }.nextCursor
        answer(query = "a b", cursor = cursor) { request ->
            request.query shouldBe "a b"
            request.after shouldBe rows[199].orderKey
            emptyList()
        }.query shouldBe "a b"
    }

    @Test
    fun `controls outside the tree whitespace alphabet are refused before loading`() {
        shouldThrow<DatapipelinesException> {
            answer(query = "\u0085x") { error("Control must be refused before loading") }
        }.code shouldBe INVALID
    }

    @Test
    fun `shared length bound runs before the tree collapse`() {
        val over = "a" + "\u3000".repeat(co.datapipelines.pipeline.SearchNeedle.MAX_LENGTH) + "b"
        shouldThrow<co.datapipelines.pipeline.SearchQueryTooLongException> {
            answer(query = over) { error("The shared raw term bound must run before collapse") }
        }
    }

    @Test
    fun `search includes all ancestors of each delivered match inside the root`() {
        val page = answer(query = "match") { rows }
        page.nodes.count { it.match } shouldBe 200
        page.nodes.filter { it.kind == "folder" }.map { it.path } shouldContainExactly listOf("scope/a")
        page.nodes.all { it.parentKey == null || it.parentKey == "folder:scope/a" } shouldBe true
        page.nextCursor.isNullOrEmpty() shouldBe false
        val resumed =
            answer(query = "match", cursor = page.nextCursor) { request ->
                request.after shouldBe rows[199].orderKey
                listOf(rows.last())
            }
        resumed.nextCursor shouldBe null
        resumed.nodes.count { it.match } shouldBe 1
    }

    @Test
    fun `continuation refuses a different query parent root workspace caller family or admitted view before loading`() {
        val cursor = answer(query = "match") { rows }.nextCursor
        val neverLoad: (NavigationRequest) -> List<NavigationRow> = { error("Foreign continuation reached repository") }
        listOf<() -> TreePage>(
            { answer(query = "other", cursor = cursor, load = neverLoad) },
            { answer(parent = "scope/other", cursor = cursor, load = neverLoad) },
            { answer(root = "", cursor = cursor, load = neverLoad) },
            { answer(workspaceId = UUID.randomUUID(), cursor = cursor, load = neverLoad) },
            { answer(actorId = UUID.randomUUID(), cursor = cursor, load = neverLoad) },
            { answer(family = NavigationFamily.TEMPLATES, cursor = cursor, load = neverLoad) },
            { answer(lens = ReadLens.Only(setOf("different")), cursor = cursor, load = neverLoad) },
            { answer(lens = ReadLens.Only(setOf("everything")), cursor = cursor, load = neverLoad) },
        ).forEach { call -> shouldThrow<DatapipelinesException> { call() }.code shouldBe INVALID }
    }

    @Test
    fun `malformed tampered cursor and escaping parent are safe bad requests`() {
        listOf("bad", "!.!", "x".repeat(5000)).forEach { cursor ->
            shouldThrow<DatapipelinesException> {
                answer(
                    cursor = cursor,
                ) { error("Must refuse before loading") }
            }.code shouldBe INVALID
        }
        val good = answer { rows }.nextCursor.orEmpty()
        shouldThrow<DatapipelinesException> { answer(cursor = good + "x") { error("Must refuse") } }.code shouldBe INVALID
        shouldThrow<DatapipelinesException> { answer(parent = "sibling") { error("Must refuse") } }.code shouldBe INVALID
        shouldThrow<DatapipelinesException> { answer(root = "scope/../escape") { error("Must refuse") } }.code shouldBe INVALID
        shouldThrow<DatapipelinesException> { answer(query = "bad\u0000query") { error("Must refuse") } }.code shouldBe INVALID
    }

    @Test
    fun `browse does not manufacture ancestors and folder leaf collisions retain distinct keys`() {
        val page =
            answer {
                listOf(
                    NavigationRow("scope/collision", "collision", null, null, null),
                    NavigationRow("scope/collision", "Leaf", UUID.randomUUID(), 1, 2),
                )
            }
        page.nodes.size shouldBe 2
        page.nodes
            .map { it.key }
            .distinct()
            .size shouldBe 2
        page.nodes.all { !it.match && it.parentKey == null } shouldBe true
        page.nodes.last().draftVersion shouldBe 2
    }

    @Test
    fun `response byte budget continues rather than dropping large search projections`() {
        val large =
            List(201) { index ->
                NavigationRow("scope/a/match_$index", "Display".repeat(2000), UUID.randomUUID(), 1, null)
            }
        val first = answer(query = "match") { large }
        (first.nodes.count { it.match } in 1..199) shouldBe true
        first.nextCursor.isNullOrEmpty() shouldBe false
        val count = first.nodes.count { it.match }
        val next =
            answer(query = "match", cursor = first.nextCursor) { request ->
                request.after shouldBe large[count - 1].orderKey
                large.drop(count)
            }
        next.nodes.any { it.key == "artifact:${large[count].id}" } shouldBe true
    }

    /**
     * #533 — the review hook is asked ONCE per page, with the page's artifacts only; every artifact
     * then carries the flag (true for the keys it named), folders carry none, and a page without
     * the hook — every family but templates — carries none at all.
     */
    @Test
    fun `the review hook marks the named artifacts once per page and leaves folders unflagged`() {
        val leaves = rows.take(2)
        val calls = mutableListOf<List<String>>()
        val page =
            answer(family = NavigationFamily.TEMPLATES, needsReview = { artifacts ->
                calls += artifacts.map { it.key }
                setOf(leaves[0].key)
            }) { listOf(NavigationRow("scope/sub", "sub", null, null, null)) + leaves }
        calls shouldBe listOf(leaves.map { it.key })
        page.nodes.associate { it.key to it.needsReview } shouldBe
            mapOf("folder:scope/sub" to null, leaves[0].key to true, leaves[1].key to false)

        answer { leaves }.nodes.map { it.needsReview } shouldBe listOf(null, null)
        answer(family = NavigationFamily.TEMPLATES, needsReview = { error("a page of folders must not ask") }) {
            listOf(NavigationRow("scope/sub", "sub", null, null, null))
        }.nodes.single().needsReview shouldBe null
    }

    /**
     * #533 — the byte budget costs every reviewed artifact with `needs_review: false`, the flag's
     * longest form, so marking can only shorten what was counted. The leaf width is chosen where
     * costing one byte shorter (`null`) would admit one more leaf, so the count tells the two apart.
     */
    @Test
    fun `the byte budget counts a template leaf's needs_review at its longest form`() {
        val mapper = jacksonObjectMapper()
        val budget = TreeProjection.MAX_RESPONSE_BYTES - TreeProjection.ENVELOPE_RESERVE

        fun leaves(width: Int) = List(201) { NavigationRow("scope/t_%03d".format(it), "d".repeat(width), UUID(0, it.toLong()), 1, null) }
        val clean: (List<TreeNode>) -> Set<String> = { emptySet() }

        fun cost(page: TreePage) = page.nodes.sumOf { mapper.writeValueAsBytes(it).size + 1 }
        val base = 6000
        val one = cost(answer(family = NavigationFamily.TEMPLATES, needsReview = clean) { leaves(base).take(1) })
        val width = (base..base + 2000).first { budget / (one + it - base) < budget / (one + it - base - 1) }
        val longest = one + width - base

        val page = answer(family = NavigationFamily.TEMPLATES, needsReview = clean) { leaves(width) }
        page.nodes.size shouldBe budget / longest
        (cost(page) <= budget) shouldBe true
        page.nextCursor.isNullOrEmpty() shouldBe false
    }

    /**
     * #504b — the shared needle rule runs FIRST in the projection: a whitespace-only query is no
     * search (the loader sees null and answers the plain browse level), and an over-long one is
     * the shared refusal before any loader runs.
     */
    @Test
    fun `a whitespace-only query is a browse, not a search`() {
        val loaded =
            answer(query = "   \t ") { request ->
                request.query shouldBe null
                rows.take(1)
            }
        loaded.nodes.count { it.match } shouldBe 0
    }

    @Test
    fun `an over-long query is the shared refusal before any load runs`() {
        val over = "r".repeat(co.datapipelines.pipeline.SearchNeedle.MAX_LENGTH + 1)
        shouldThrow<co.datapipelines.pipeline.SearchQueryTooLongException> {
            answer(query = over) { _ ->
                throw IllegalStateException("the loader must not run past the needle gate")
            }
        }
    }

    @Test
    fun `one node over the whole page budget is the catalogued metadata refusal, not a truncated page (#464)`() {
        val huge = NavigationRow("scope/huge", "x".repeat(TreeProjection.MAX_RESPONSE_BYTES), UUID.randomUUID(), 1, null)
        shouldThrow<DatapipelinesException> { answer { listOf(huge) } }.code shouldBe
            PipelineErrorCodes.Navigation.METADATA_TOO_LARGE
    }

    @Suppress("LongParameterList") // explicit identity substitutions are the security cases
    private fun answer(
        family: NavigationFamily = NavigationFamily.PIPELINES,
        workspaceId: UUID = workspace,
        actorId: UUID = actor,
        lens: ReadLens = ReadLens.Everything,
        root: String = "scope",
        parent: String = root,
        query: String? = null,
        cursor: String? = null,
        needsReview: ((List<TreeNode>) -> Set<String>)? = null,
        load: (NavigationRequest) -> List<NavigationRow>,
    ): TreePage = projection.page(family, workspaceId, actorId, lens, root, parent, query, cursor, needsReview, load)

    private companion object {
        const val INVALID = PipelineErrorCodes.Navigation.REQUEST_INVALID
    }
}
