package co.datapipelines.application.endpoints

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldEndWith
import io.kotest.matchers.string.shouldStartWith
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlin.random.Random

/**
 * The deciding nodes of a pattern (promotion-tree-walk R9), against the AUTHORIZER as the oracle, exhaustively.
 *
 * For generated trees the expected set is [EndpointAuthorizer.decidingNode] over EVERY concrete path the pattern matches
 * when each variable position takes every segment text the rows hold plus two fresh texts; [EndpointDecidingNodes] must
 * answer exactly that set from its finite representatives.
 *
 * The alphabet is what a request can present to the authorizer, as measured at the real GET's authorization call: the
 * serve path hands over the decoded, matched path, so a literal position holds the pattern's own text and a variable
 * position any decoded segment text — `east`, `plain`, and a text spelled `{region}` (a request for `%7Bregion%7D`). No
 * percent-encoded string is in it: none reached the authorizer.
 */
class EndpointDecidingNodesTest {
    private val authorizer = EndpointAuthorizer()

    @Test
    fun `the generated trees - the function's set equals the authorizer's over every concrete path, with floors`() {
        val seeds = listOf(FIXED_SEED, System.nanoTime())
        val tally = Tally()
        val failures = mutableListOf<String>()
        for (seed in seeds) {
            val random = Random(seed)
            repeat(CASES_PER_SEED) { index ->
                val case = generate(random)
                val expected = oracle(case)
                val actual = EndpointDecidingNodes.of(case.pattern, WORKSPACE, case.rows).nodes
                if (actual.toSet() != expected.nodes || actual.size != actual.toSet().size) {
                    failures += "seed=$seed case=$index pattern=${case.pattern.pattern} rows=${case.rows.map { it.label() }} " +
                        "expected=${expected.nodes} actual=$actual"
                }
                tally.add(expected)
            }
        }
        println("EndpointDecidingNodesTest seeds=$seeds tally=$tally")
        assertAll(
            { withClue("first failures: ${failures.take(FAILURES_SHOWN)}") { failures.size shouldBe 0 } },
            { withClue("a nearer node shadows a farther one; tally=$tally") { tally.shadowed shouldBeGreaterThanOrEqual FLOOR } },
            { withClue("a bound concrete branch inside a variable; tally=$tally") { tally.branch shouldBeGreaterThanOrEqual FLOOR } },
            { withClue("nothing bound; tally=$tally") { tally.nothing shouldBeGreaterThanOrEqual FLOOR } },
            {
                withClue("the only nearer row is another workspace's; tally=$tally") {
                    tally.foreignOnlyNearer shouldBeGreaterThanOrEqual FOREIGN_FLOOR
                }
            },
        )
    }

    @Test
    fun `the measured case - a node spelled with a variable decides the call whose segment carries that text`() {
        val rows = listOf(row("/m5/v1/{region}", "dpk_M5"))
        val pattern = parsed("/m5/v1/{region}/detail")

        val answer = EndpointDecidingNodes.of(pattern, WORKSPACE, rows)

        // The string the serve path handed the authorizer for GET /api/m5/v1/%7Bregion%7D/detail, as measured.
        val handed = "/m5/v1/{region}/detail"
        assertAll(
            { answer.nodes shouldBe listOf("/m5/v1/{region}") },
            { authorizer.decidingNode(handed, WORKSPACE, rows) shouldBe "/m5/v1/{region}" },
            { authorizer.authorize(handed, endpointKey("dpk_M5"), WORKSPACE, rows) shouldBe EndpointAuthorizer.Decision.Allowed },
            { authorizer.decidingNode("/m5/v1/east/detail", WORKSPACE, rows) shouldBe null },
        )
    }

    @Test
    fun `the six shapes of the count, by name`() {
        assertAll(
            {
                withClue("two keys at a parent") {
                    nodes("/lending/v1/home", row("/lending", "dpk_A"), row("/lending", "dpk_B")) shouldBe listOf("/lending")
                }
            },
            {
                withClue("a nearer bound node shadows the parent") {
                    nodes("/lending/v1/home", row("/lending", "dpk_A"), row("/lending/v1", "dpk_B")) shouldBe listOf("/lending/v1")
                }
            },
            {
                withClue("a concrete branch under a variable, nothing bound at the variable's parent or above") {
                    nodes("/sales/v1/{region}", row("/sales/v1/east", "dpk_A")) shouldBe listOf("/sales/v1/east")
                }
            },
            {
                withClue("a variable, a bound parent and a nearer bound concrete branch") {
                    nodes(
                        "/sales/v1/{region}/detail",
                        row("/sales", "dpk_K1"),
                        row("/sales", "dpk_K2"),
                        row("/sales/v1/east", "dpk_K1"),
                        row("/sales/v1/east", "dpk_K3"),
                    ) shouldContainExactlyInAnyOrder listOf("/sales", "/sales/v1/east")
                }
            },
            {
                withClue("another workspace's row at a nearer node neither counts nor shadows") {
                    nodes("/lending/v1/home", row("/lending", "dpk_A"), row("/lending/v1", "dpk_F", FOREIGN)) shouldBe listOf("/lending")
                }
            },
            { withClue("nothing bound") { nodes("/lending/v1/{id}", row("/trade", "dpk_A", FOREIGN)) shouldBe emptyList() } },
        )
    }

    /**
     * [EndpointKeyCount] over these nodes (R9): a GET counts the DISTINCT keys bound at its deciding nodes that the key
     * service would serve, each asked once with ONE instant for the whole count and the app path of a GET of the first
     * representative; a row of another workspace is never asked about; a mutation is 0 and 0 and reads no binding.
     */
    @Test
    fun `the count over the deciding nodes - distinct served keys, one instant, one path, and 0 and 0 for a mutation`() {
        val bindings = mockk<EndpointKeyBindingRepository>()
        every { bindings.findGetBindings(WORKSPACE) } returns
            listOf(
                row("/sales", "dpk_K1"),
                row("/sales", "dpk_K2"),
                row("/sales/v1/east", "dpk_K1"),
                row("/sales/v1/east", "dpk_K3"),
                row("/sales/v1", "dpk_F", FOREIGN),
            )
        val asked = mutableListOf<Triple<String, String, Instant>>()
        val count =
            EndpointKeyCount(
                bindings,
                { keyId, uri, at ->
                    asked += Triple(keyId, uri, at)
                    keyId != "dpk_K2"
                },
                Clock.fixed(AT, ZoneOffset.UTC),
            )

        val get = count.of(WORKSPACE, EndpointMethod.GET, parsed("/sales/v1/{region}/detail"))
        val post = count.of(WORKSPACE, EndpointMethod.POST, parsed("/sales/v1/{region}/detail"))

        assertAll(
            { withClue("K1 and K3 served, K2 not; two deciding nodes") { get shouldBe EndpointKeyCount.Count(2, 2) } },
            { withClue("each key once, the foreign one never") { asked.map { it.first } shouldContainExactlyInAnyOrder KEYS_ASKED } },
            { withClue("one instant for the whole count") { asked.map { it.third }.toSet() shouldBe setOf(AT) } },
            {
                withClue("one path, a GET of the first representative under /api") {
                    asked.map { it.second }.toSet().single() shouldStartWith "/api/sales/v1/"
                    asked.map { it.second }.toSet().single() shouldEndWith "/detail"
                }
            },
            { withClue("a mutation route: 0 and 0") { post shouldBe EndpointKeyCount.Count(0, 0) } },
            { withClue("the mutation read no binding") { verify(exactly = 1) { bindings.findGetBindings(WORKSPACE) } } },
        )
    }

    @Test
    fun `the first representative never depends on the rows, and holds the pattern's literals`() {
        val pattern = parsed("/sales/v1/{region}/detail")
        val bare = EndpointDecidingNodes.of(pattern, WORKSPACE, emptyList()).representatives
        val bound = EndpointDecidingNodes.of(pattern, WORKSPACE, listOf(row("/sales/v1/east", "dpk_A"))).representatives

        assertAll(
            { bare.first() shouldBe bound.first() },
            { bare.first() shouldStartWith "/sales/v1/" },
            { bare.first().split('/').last() shouldBe "detail" },
            { bound shouldContainExactlyInAnyOrder listOf(bare.first(), "/sales/v1/east/detail") },
        )
    }

    // ---------------------------------------------------------------------------------------
    // The oracle and the generator
    // ---------------------------------------------------------------------------------------

    private data class Case(
        val pattern: EndpointPath.Parsed,
        val rows: List<EndpointKeyBinding>,
    )

    private data class Expected(
        val nodes: Set<String>,
        val shadowed: Boolean,
        val branch: Boolean,
        val foreignOnlyNearer: Boolean,
    )

    private data class Tally(
        var shadowed: Int = 0,
        var branch: Int = 0,
        var nothing: Int = 0,
        var foreignOnlyNearer: Int = 0,
    ) {
        fun add(expected: Expected) {
            if (expected.shadowed) shadowed++
            if (expected.branch) branch++
            if (expected.nodes.isEmpty()) nothing++
            if (expected.foreignOnlyNearer) foreignOnlyNearer++
        }
    }

    /** `decidingNode` over every concrete path: each variable position takes every text the rows hold plus two fresh ones. */
    private fun oracle(case: Case): Expected {
        val segments = case.pattern.segments
        val held =
            case.rows
                .flatMap { it.pathPrefix.trim('/').split('/') }
                .filter { it.isNotEmpty() }
                .toSet()
        val alphabet = (held + listOf("unheld-one", "unheld-two")).toList()
        val paths =
            segments
                .fold(listOf(emptyList<String>())) { prefixes, segment ->
                    when (segment) {
                        is EndpointPath.Segment.Literal -> prefixes.map { it + segment.value }
                        is EndpointPath.Segment.Variable -> prefixes.flatMap { prefix -> alphabet.map { prefix + it } }
                    }
                }.map { "/" + it.joinToString("/") }
        val own =
            case.rows
                .filter { it.workspaceId == WORKSPACE }
                .map { it.pathPrefix }
                .toSet()
        val foreign =
            case.rows
                .filter { it.workspaceId != WORKSPACE }
                .map { it.pathPrefix }
                .toSet()
        val nodes = paths.mapNotNull { authorizer.decidingNode(it, WORKSPACE, case.rows) }.toSet()
        val variables = segments.indices.filter { segments[it] is EndpointPath.Segment.Variable }.toSet()
        return Expected(
            nodes = nodes,
            shadowed = paths.any { path -> EndpointPath.ancestors(path).count { it in own } >= 2 },
            branch =
                own.any { prefix ->
                    val parts = prefix.trim('/').split('/').filter { it.isNotEmpty() }
                    parts.indices.any { it in variables } && parts.size <= segments.size
                },
            foreignOnlyNearer =
                paths.any { path ->
                    val chain = EndpointPath.ancestors(path)
                    val decidingIndex = chain.indexOfFirst { it in own }.let { if (it < 0) chain.size else it }
                    chain.take(decidingIndex).any { it in foreign }
                },
        )
    }

    private fun generate(random: Random): Case {
        val size = random.nextInt(MIN_SEGMENTS, MAX_SEGMENTS + 1)
        val variableCount = random.nextInt(0, minOf(MAX_VARIABLES, size) + 1)
        val variablePositions = (0 until size).shuffled(random).take(variableCount).toSet()
        val segments: List<EndpointPath.Segment> =
            (0 until size).map { index ->
                if (index in variablePositions) {
                    EndpointPath.Segment.Variable("v$index")
                } else {
                    EndpointPath.Segment.Literal(LITERALS.random(random))
                }
            }
        val text =
            "/" +
                segments.joinToString("/") { segment ->
                    when (segment) {
                        is EndpointPath.Segment.Literal -> segment.value
                        is EndpointPath.Segment.Variable -> "{${segment.name}}"
                    }
                }
        val pattern = EndpointPath.Parsed(text, segments)
        val rows =
            (0 until random.nextInt(0, MAX_ROWS + 1)).map { index ->
                val workspace = if (random.nextInt(FOREIGN_ONE_IN) == 0) FOREIGN else WORKSPACE
                row(prefixFor(segments, random), "dpk_${index % KEYS}", workspace)
            }
        return Case(pattern, rows)
    }

    /** An ancestor of the pattern with concrete texts at variable positions, an unrelated branch, or the root. */
    private fun prefixFor(
        segments: List<EndpointPath.Segment>,
        random: Random,
    ): String =
        when (random.nextInt(PREFIX_SHAPES)) {
            0 -> {
                "/"
            }

            1 -> {
                "/" + (0 until random.nextInt(1, segments.size + 1)).joinToString("/") { LITERALS.random(random) }
            }

            else -> {
                val depth = random.nextInt(1, segments.size + 1)
                "/" +
                    segments.take(depth).joinToString("/") { segment ->
                        when (segment) {
                            is EndpointPath.Segment.Literal -> segment.value
                            is EndpointPath.Segment.Variable -> VARIABLE_TEXTS.random(random)
                        }
                    }
            }
        }

    private fun nodes(
        pattern: String,
        vararg rows: EndpointKeyBinding,
    ): List<String> = EndpointDecidingNodes.of(parsed(pattern), WORKSPACE, rows.toList()).nodes

    private fun parsed(pattern: String): EndpointPath.Parsed =
        EndpointPath.Parsed(
            pattern,
            pattern.trim('/').split('/').map { text ->
                EndpointPath.VARIABLE_SEGMENT.find(text)?.let { EndpointPath.Segment.Variable(it.groupValues[1]) }
                    ?: EndpointPath.Segment.Literal(text)
            },
        )

    private fun row(
        prefix: String,
        keyId: String,
        workspace: UUID = WORKSPACE,
    ) = EndpointKeyBinding(prefix, keyId, workspace, ACTOR, Instant.EPOCH)

    private fun EndpointKeyBinding.label() = "$pathPrefix:$apiKeyId${if (workspaceId == WORKSPACE) "" else "@foreign"}"

    private fun endpointKey(keyId: String) =
        AuthenticatedPrincipal(
            userId = ACTOR,
            email = "e2e@datapipelines.test",
            displayName = "E2E",
            authMethod = AuthMethod.API_KEY,
            keyId = keyId,
            workspaceName = "w",
            workspace = WorkspaceContext(WORKSPACE, "w"),
            keyKind = ApiKeyKind.ENDPOINT,
        )

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000a1")
        val FOREIGN: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000f1")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000b1")
        val AT: Instant = Instant.parse("2026-12-04T00:00:00Z")
        val KEYS_ASKED = listOf("dpk_K1", "dpk_K2", "dpk_K3")
        const val FIXED_SEED = 879L
        const val CASES_PER_SEED = 2000
        const val MIN_SEGMENTS = 2
        const val MAX_SEGMENTS = 4
        const val MAX_VARIABLES = 2
        const val MAX_ROWS = 5
        const val KEYS = 3
        const val FOREIGN_ONE_IN = 4
        const val PREFIX_SHAPES = 5
        const val FLOOR = 50
        const val FOREIGN_FLOOR = 20
        const val FAILURES_SHOWN = 5

        /** Literal texts, few so that branches collide. */
        val LITERALS = listOf("a", "b", "east", "plain")

        /** The texts a variable position of a bound prefix holds: the literals, and a text spelled like a variable. */
        val VARIABLE_TEXTS = LITERALS + listOf("{region}", "{v2}")
    }
}
