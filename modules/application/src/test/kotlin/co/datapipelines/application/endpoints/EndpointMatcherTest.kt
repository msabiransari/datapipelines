package co.datapipelines.application.endpoints

import co.datapipelines.auth.decodedPathOf
import co.datapipelines.pipeline.PipelineVersionStatus
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.springframework.http.server.PathContainer
import org.springframework.web.util.pattern.PathPattern
import org.springframework.web.util.pattern.PathPatternParser
import java.time.Instant
import java.util.UUID
import kotlin.random.Random

/**
 * The matcher, and the invariant that makes it allowed to be this simple.
 *
 * `EndpointMatcher` does no ranking: it returns the FIRST pattern that matches, with no
 * longest-literal precedence and no tie-break. That is only correct because §4.1 refuses to
 * publish an ambiguous pattern, so at most one can ever match. The fuzz test below is what turns
 * that sentence into something that can go red: it publishes a conflict-free set (checked with
 * the same [EndpointPath.overlaps] the repository uses) and fires 200 request paths at it,
 * failing if any path ever matches two patterns.
 *
 * If someone later weakened the publish-time refusal, this suite would keep passing — the fuzz
 * builds its OWN conflict-free set. What it protects is the other direction: a matcher that
 * started matching more broadly than the grammar says (a stray `**`, a trailing-slash tolerance,
 * a variable spanning two segments) shows up here immediately.
 */
class EndpointMatcherTest {
    @Test
    fun `a literal path matches its endpoint and binds no variables`() {
        val match = matcher("/nyc/v1/revenue").match("/nyc/v1/revenue", EndpointMethod.GET)
        assertAll(
            { match?.endpoint?.pathPattern shouldBe "/nyc/v1/revenue" },
            { match?.pathVariables shouldBe emptyMap() },
        )
    }

    @Test
    fun `a variable segment is extracted by name`() {
        val match = matcher("/nyc/v1/revenue/{borough}").match("/nyc/v1/revenue/Manhattan", EndpointMethod.GET)
        assertAll(
            { match?.endpoint?.pathPattern shouldBe "/nyc/v1/revenue/{borough}" },
            { match?.pathVariables shouldBe mapOf("borough" to "Manhattan") },
        )
    }

    @Test
    fun `several variables bind in one path`() {
        matcher("/nyc/v1/{a}/x/{b}").match("/nyc/v1/one/x/two", EndpointMethod.GET)?.pathVariables shouldBe
            mapOf("a" to "one", "b" to "two")
    }

    @Test
    fun `a variable binds exactly one segment — it never spans a slash`() {
        assertAll(
            { matcher("/nyc/v1/{borough}").match("/nyc/v1/a/b", EndpointMethod.GET) shouldBe null },
            { matcher("/nyc/v1/{borough}").match("/nyc/v1", EndpointMethod.GET) shouldBe null },
        )
    }

    @Test
    fun `an unmatched path is null, not an exception`() {
        matcher("/nyc/v1/revenue").match("/nope", EndpointMethod.GET) shouldBe null
    }

    @Test
    fun `an empty registry matches nothing and is not an error`() {
        val empty = EndpointMatcher(emptyList())
        assertAll(
            { empty.size shouldBe 0 },
            { empty.match("/anything", EndpointMethod.GET) shouldBe null },
        )
    }

    @Test
    fun `a GET and a POST at one pattern are two routes, each matched only by its method`() {
        // #1037's core identity: the method is half of the route. The two entities share a
        // pattern and coexist in one registry — the conflict refusal is per method — and a
        // request for a method the path does not publish resolves to NOTHING (the opaque 404),
        // never to the sibling entity.
        val matcher =
            EndpointMatcher(
                listOf(
                    endpoint("/nyc/v1/revenue"),
                    endpoint("/nyc/v1/revenue", EndpointMethod.POST),
                ),
            )
        assertAll(
            { matcher.size shouldBe 2 },
            { matcher.match("/nyc/v1/revenue", EndpointMethod.GET)?.endpoint?.method shouldBe EndpointMethod.GET },
            { matcher.match("/nyc/v1/revenue", EndpointMethod.POST)?.endpoint?.method shouldBe EndpointMethod.POST },
            { matcher.match("/nyc/v1/revenue", EndpointMethod.PUT) shouldBe null },
            { matcher.matchAll("/nyc/v1/revenue", EndpointMethod.GET).map { it.method } shouldBe listOf(EndpointMethod.GET) },
        )
    }

    @Test
    fun `no request path ever matches two patterns of one method of a conflict-free registry`() {
        // #1037: the fuzz registry is published under EVERY method — same-pattern twins across
        // methods are the legal cross-method shape, so this stresses the method filter as part of
        // the same run: a matcher that forgot it would see four patterns per path and go red.
        val endpoints = EndpointMethod.ALL.flatMap { method -> CONFLICT_FREE.map { endpoint(it, method) } }

        // The premise, asserted rather than assumed: this fixture really is conflict-free by the
        // same rule the repository enforces (path-only — the method layering is #1037's, and the
        // twins below share patterns BY DESIGN). Without this, a fixture that accidentally
        // contained a conflict would make the fuzz below fail for the wrong reason — or, worse,
        // a fixture where nothing overlapped anything trivially could hide a matcher that
        // over-matched.
        val perPattern = endpoints.distinctBy { it.pathPattern }
        val conflicts =
            perPattern.flatMap { a ->
                perPattern.filter { it !== a && EndpointPath.overlaps(a.parsed, it.parsed) }.map { a.pathPattern to it.pathPattern }
            }
        withClue("the fixture itself must satisfy §4.1") { conflicts.shouldBeEmpty() }

        val matcher = EndpointMatcher(endpoints)
        val random = Random(SEED)
        val matched = mutableMapOf<EndpointMethod, Int>().withDefault { 0 }
        val doubles = mutableListOf<Triple<EndpointMethod, String, List<String>>>()
        repeat(FUZZ_PATHS) {
            val path = randomPath(random)
            EndpointMethod.ALL.forEach { method ->
                val hits = matcher.matchAll(path, method)
                if (hits.size > 1) doubles += Triple(method, path, hits.map { it.pathPattern })
                if (hits.size == 1) matched[method] = matched.getValue(method) + 1
            }
        }

        // Non-vacuity, per method: a generator that produced 200 paths matching nothing would prove nothing at
        // all, and would pass the assertion above trivially.
        val nonVacuity: List<() -> Unit> =
            EndpointMethod.ALL.map { method ->
                {
                    withClue("the ${method.name} fuzz must actually hit the registry") {
                        matched.getValue(method) shouldBeGreaterThan 0
                    }
                }
            }
        assertAll(
            { withClue("paths matching more than one pattern of one method") { doubles.shouldBeEmpty() } },
            *nonVacuity.toTypedArray(),
        )
    }

    @Test
    fun `a row whose stored pattern the parser rejects is dropped, not fatal`() {
        // Only reachable if a row was written around EndpointPath (§4.1 is strictly narrower than
        // what PathPatternParser accepts). The other endpoints must keep serving.
        val good = endpoint("/nyc/v1/revenue")
        val bad = good.copy(pathPattern = "/nyc/v1/{", parsed = good.parsed)
        val matcher = EndpointMatcher(listOf(good, bad))
        assertAll(
            { matcher.size shouldBe 1 },
            { matcher.match("/nyc/v1/revenue", EndpointMethod.GET)?.endpoint?.pathPattern shouldBe "/nyc/v1/revenue" },
        )
    }

    @Test
    fun `a row whose category is reserved is dropped, not served — the publish rule re-checked at serve`() {
        // R-EP5's serve-time half: publish refuses a v<n> or 'api' category, and a row that
        // somehow bypassed that refusal (a direct write) is never served either. The row LOADS —
        // the grammar is legal — so every other endpoint keeps working.
        val bypassed = endpoint("/v1/v1/revenue")
        val good = endpoint("/nyc/v1/revenue")
        val matcher = EndpointMatcher(listOf(bypassed, good))
        assertAll(
            { matcher.size shouldBe 1 },
            { matcher.match("/v1/v1/revenue", EndpointMethod.GET) shouldBe null },
            { matcher.match("/nyc/v1/revenue", EndpointMethod.GET)?.endpoint?.pathPattern shouldBe "/nyc/v1/revenue" },
        )
    }

    // ------------------------------------------------- the matcher reads its text as it is (one decoding, upstream)

    @Test
    fun `a text that still holds an encoded letter is compared as it is - it is not decoded a second time`() {
        val matcher = matcher(*CONFLICT_FREE.toTypedArray())
        assertAll(
            { matcher.match("/nyc/v1/rev%65nue", EndpointMethod.GET) shouldBe null },
            { matcher.match("/nyc/v1/revenue/Man%68attan", EndpointMethod.GET)?.pathVariables shouldBe mapOf("borough" to "Man%68attan") },
        )
    }

    @Test
    fun `an encoded separator and a semicolon in a variable are bound byte for byte`() {
        val matcher = matcher("/nyc/v1/revenue/{borough}")
        assertAll(
            { matcher.match("/nyc/v1/revenue/a%2Fb", EndpointMethod.GET)?.pathVariables shouldBe mapOf("borough" to "a%2Fb") },
            { matcher.match("/nyc/v1/revenue/a%2fb", EndpointMethod.GET)?.pathVariables shouldBe mapOf("borough" to "a%2fb") },
            { matcher.match("/nyc/v1/revenue/a;b=1", EndpointMethod.GET)?.pathVariables shouldBe mapOf("borough" to "a;b=1") },
            { matcher.match("/nyc/v1/revenue/100%", EndpointMethod.GET)?.pathVariables shouldBe mapOf("borough" to "100%") },
            { matcher.matchAll("/nyc/v1/rev%65nue/x", EndpointMethod.GET).shouldBeEmpty() },
        )
    }

    /**
     * The invariant of one request path, generated: for a raw request path, `c` is the text the producer
     * (`decodedPathOf`) hands on. When `c` is readable, (i) the match of `c` is the route and the variables that
     * matching the RAW path with Spring's decoding parse answers (that parse is this test's oracle); (ii) at every
     * literal position of the matched pattern, `c`'s segment is byte-equal to the literal; (iii) at every variable
     * position the bound value is byte-equal to `c`'s segment; (iv) `EndpointPath.ancestors(c)` has exactly one node
     * per segment of the match, plus the root, each a prefix of `c`. So the segments the matcher compares are exactly
     * the segments the binding walk takes.
     */
    @Test
    fun `the match of the decoded path agrees with the walk segment for segment - generated`() {
        val patterns = CONFLICT_FREE
        val matcher = matcher(*patterns.toTypedArray())
        val compiled = patterns.map { PathPatternParser().parse(it) }
        val random = Random(SEED)
        var matched = 0
        var matchedWithEncodedLiteral = 0
        var matchedWithDoubleEncodedLetter = 0
        var unreadable = 0
        repeat(GENERATED_PATHS) {
            val drawn = rawPathOf(patterns[random.nextInt(patterns.size)], random)
            val c = decodedPathOf(drawn.raw)
            if (c == null) {
                unreadable++
                return@repeat
            }
            val expected = oracle(compiled, drawn.raw)
            val actual = matcher.match(c, EndpointMethod.GET)
            withClue("raw=${drawn.raw} c=$c") {
                (actual?.endpoint?.pathPattern) shouldBe expected?.first
                (actual?.pathVariables ?: emptyMap()) shouldBe (expected?.second ?: emptyMap())
                if (actual != null) {
                    matched++
                    if (drawn.encodedLiteral) matchedWithEncodedLiteral++
                    if (drawn.doubleEncodedLetter) matchedWithDoubleEncodedLetter++
                    val segments = c.removePrefix("/").split('/')
                    val patternSegments =
                        actual.endpoint.pathPattern
                            .removePrefix("/")
                            .split('/')
                    segments.size shouldBe patternSegments.size
                    patternSegments.zip(segments).forEach { (pattern, segment) ->
                        val variable = VARIABLE_IN_PATTERN.matchEntire(pattern)
                        if (variable == null) {
                            segment shouldBe pattern
                        } else {
                            actual.pathVariables[pattern.removeSurrounding("{", "}")] shouldBe segment
                        }
                    }
                    EndpointPath.ancestors(c) shouldBe
                        (segments.size downTo 1).map { "/" + segments.take(it).joinToString("/") } + "/"
                }
            }
        }
        println(
            "generated=$GENERATED_PATHS matched=$matched encodedLiteral=$matchedWithEncodedLiteral " +
                "doubleEncodedLetter=$matchedWithDoubleEncodedLetter unreadable=$unreadable",
        )
        assertAll(
            { matched shouldBeGreaterThan 199 },
            { matchedWithEncodedLiteral shouldBeGreaterThan 49 },
            { matchedWithDoubleEncodedLetter shouldBeGreaterThan 19 },
        )
    }

    /** The route and variables of matching [raw] with Spring's decoding parse — the oracle of one decoding. */
    private fun oracle(
        compiled: List<PathPattern>,
        raw: String,
    ): Pair<String, Map<String, String>>? {
        val parsed =
            try {
                PathContainer.parsePath(raw)
            } catch (_: IllegalArgumentException) {
                return null
            }
        val hit = compiled.firstOrNull { it.matches(parsed) } ?: return null
        return hit.patternString to hit.matchAndExtract(parsed)?.uriVariables.orEmpty()
    }

    private class Drawn(
        val raw: String,
        val encodedLiteral: Boolean,
        val doubleEncodedLetter: Boolean,
    )

    /**
     * A raw request path instantiating [pattern]: each literal character encoded once (either hex case) or twice now and
     * then, and each variable filled from the alphabet — letters and digits, `%XX` for every byte 0x20 to 0x7E in both
     * hex cases, `%25XX`, and `;p=1`.
     */
    private fun rawPathOf(
        pattern: String,
        random: Random,
    ): Drawn {
        var encodedLiteral = false
        var doubleEncodedLetter = false
        val segments =
            pattern.removePrefix("/").split('/').map { segment ->
                if (VARIABLE_IN_PATTERN.matches(segment)) {
                    (1..random.nextInt(1, 5)).joinToString("") {
                        when (random.nextInt(10)) {
                            in 0..3 -> {
                                LETTERS_AND_DIGITS[random.nextInt(LETTERS_AND_DIGITS.length)].toString()
                            }

                            in 4..6 -> {
                                hex(random.nextInt(PRINTABLE_FIRST, PRINTABLE_LAST + 1), random)
                            }

                            in 7..8 -> {
                                doubleEncodedLetter = true
                                "%25" + hex(LETTERS_AND_DIGITS[random.nextInt(LETTERS_AND_DIGITS.length)].code, random).drop(1)
                            }

                            else -> {
                                ";p=1"
                            }
                        }
                    }
                } else {
                    segment
                        .map { ch ->
                            if (random.nextInt(4) == 0) {
                                encodedLiteral = true
                                hex(ch.code, random)
                            } else {
                                ch.toString()
                            }
                        }.joinToString("")
                }
            }
        return Drawn("/" + segments.joinToString("/"), encodedLiteral, doubleEncodedLetter)
    }

    private fun hex(
        byte: Int,
        random: Random,
    ): String = "%02x".format(byte).let { if (random.nextBoolean()) "%" + it.uppercase() else "%$it" }

    private fun matcher(vararg patterns: String) = EndpointMatcher(patterns.map { endpoint(it) })

    private fun endpoint(
        pattern: String,
        method: EndpointMethod = EndpointMethod.GET,
    ) = PublishedEndpoint.of(
        id = UUID.randomUUID(),
        workspaceId = WORKSPACE,
        pathPattern = pattern,
        isEnabled = true,
        createdBy = ACTOR,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody("test/pipeline", 1, 30, "")),
        method = method,
    )

    /**
     * A request path drawn so a meaningful share of them hit: half the draws instantiate a
     * fixture pattern (its variables filled from the vocabulary), half are free draws over the
     * same words. A purely random draw over 13 words almost never assembles a 4-segment
     * published path — the non-vacuity floor below exists because that generator proved it.
     */
    private fun randomPath(random: Random): String {
        if (random.nextBoolean()) {
            val pattern = CONFLICT_FREE[random.nextInt(CONFLICT_FREE.size)]
            return VARIABLE_IN_PATTERN.replace(pattern) { WORDS[random.nextInt(WORDS.size)] }
        }
        return "/" + (1..random.nextInt(1, 6)).joinToString("/") { WORDS[random.nextInt(WORDS.size)] }
    }

    private companion object {
        val WORKSPACE: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-000000000001")

        /** Fixed so a failure is reproducible; the point is coverage of shapes, not randomness. */
        const val SEED = 74L
        const val FUZZ_PATHS = 200
        const val GENERATED_PATHS = 4000
        const val PRINTABLE_FIRST = 0x20
        const val PRINTABLE_LAST = 0x7E
        const val LETTERS_AND_DIGITS = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"

        /**
         * Conflict-free by construction and deliberately adversarial: a literal and a variable at
         * the same depth but in DIFFERENT positions, nested prefixes, and a pair that differs only
         * in its last literal. Every pattern carries the R-EP5 shape — a literal category, a
         * free-form literal version, then the path.
         */
        val CONFLICT_FREE =
            listOf(
                "/nyc/v1/revenue",
                "/nyc/v1/revenue/{borough}",
                "/nyc/v1/ridership/{borough}",
                "/lending/v1/{product}/home",
                // NOT "/lending/v1/summary/home" — that overlaps the line above (both match
                // '/lending/v1/summary/home'), which the premise assertion caught when this fixture
                // first claimed to be conflict-free. One segment fewer is the fix.
                "/lending/v1/summary",
                "/trade/v1/{partner}/{flow}",
                "/health/v1/live/deep/{probe}",
            )

        val WORDS =
            listOf(
                "nyc",
                "v1",
                "revenue",
                "ridership",
                "lending",
                "summary",
                "home",
                "trade",
                "health",
                "live",
                "deep",
                "manhattan",
                "queens",
            )

        val VARIABLE_IN_PATTERN = Regex("\\{[a-z_][a-z0-9_]*}")
    }
}
