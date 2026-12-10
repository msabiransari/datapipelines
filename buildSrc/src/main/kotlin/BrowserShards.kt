import java.io.File

/**
 * The browser suite's CI partition (#669): CI runs `:tests:browser-tests:test` as
 * [BROWSER_SHARDS] parallel jobs, each passing `-Pdp.browser.shard=<i>/<n>`.
 *
 * The rule is sorted round-robin over the class list READ FROM THE TREE at
 * configuration time: every `*Test.kt` under the test source root, its FQN derived
 * from the path (package = directory), sorted by plain `String` order (no locale).
 * Shard i of n (1-based) holds the classes at sorted index ≡ i−1 (mod n). A
 * round-robin over one sorted list is complete and disjoint by construction, so no
 * weight table can drift from the tree (the owner, #669: "an equal-weight split is a
 * parity test away from drifting"). A new class lands in a shard with no edit here.
 *
 * The rule only holds while every test class sits in a file of its own name, in the
 * package its directory names: a class the filter never names would run unsharded and in
 * NO shard, and a `*Test.kt` whose package differs would be filtered for an FQN that does
 * not exist. [unshardableSources] finds both, and the browser module's
 * `verifyBrowserShardPartition` (wired into its `check`) refuses them by name.
 * DEVELOPMENT.md §9.4.
 */
object BrowserShards {
    /** The shard count. CI's `browser` matrix lists 1..this; a `-P` with another n is refused. */
    const val BROWSER_SHARDS = 3

    /** The project property carrying `<i>/<n>`; absent = the unfiltered suite. */
    const val PROPERTY = "dp.browser.shard"

    /** Non-vacuity floor for the partition guard: 153 classes on 2026-11-13 (was 100 over 126, 2026-10-22). */
    const val MIN_CLASSES = 140

    private const val TEST_FILE_SUFFIX = "Test.kt"
    private const val STATIC_CHART_BASE_WEIGHT = 600L
    private const val STATIC_CHART_BYTE_DIVISOR = 40L
    private const val E2E_BASE_WEIGHT = 1_000L
    private const val MAX_WEIGHTED_SOURCE_BYTES = 50_000
    private const val SOURCE_BYTE_DIVISOR = 8L
    private const val CASE_WEIGHT = 750L
    private const val ENUM_SOURCE_ESTIMATED_CASES = 3
    private const val PLANTED_FAILURE_WEIGHT = 1_600L
    private const val NAVIGATION_WEIGHT = 420L
    private const val WAIT_WEIGHT = 180L
    private const val SCREENSHOT_WEIGHT = 350L
    private const val LOOP_WEIGHT = 280L

    private val PACKAGE = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
    private val TEST_METHOD_ANNOTATION = Regex("""@(?:Test|ParameterizedTest|TestFactory)\b""")
    private val PARAM_SOURCE_BLOCK = Regex("""@(?:ValueSource|CsvSource)\s*\(([\s\S]*?)\)\s*(?=@|\bfun\b)""")
    private val QUOTED_LITERAL = Regex(""""[^"\n]*"""")
    private val ENUM_SOURCE = Regex("""@EnumSource\b""")
    private val PLANTED_CALL = Regex("""\bplanted\s*\(""")
    private val NAVIGATION_CALL =
        Regex("""\.navigate\(|signedInWorkspace\(|enterWorkspace\(|landOnDashboard\(|ready\(|open\(""")
    private val WAIT_CALL = Regex("""\bwaitFor\w*\(""")
    private val SCREENSHOT_CALL = Regex("""screenshot|captureShot|Shots""")
    private val LOOP_CONSTRUCT = Regex("""\.forEach\b|\bfor\s*\(""")

    // A top-level (unindented) class declaration whose name ends in `Test`, any modifiers.
    private val TOP_LEVEL_TEST_CLASS =
        Regex(
            """^(?:(?:public|internal|private|open|abstract|final|data|sealed|annotation|inner)\s+)*class\s+(\w+Test)\b""",
            RegexOption.MULTILINE,
        )

    /** One shard: 1-based [index] of [count]. */
    data class Shard(
        val index: Int,
        val count: Int,
    )

    /**
     * Parses `<i>/<n>`, refusing anything but integers with n == [expectedCount] and
     * 1 ≤ i ≤ n — a CI matrix that drifts from [BROWSER_SHARDS] is red on its first leg,
     * never silently unbalanced.
     */
    fun parseShard(
        value: String,
        expectedCount: Int = BROWSER_SHARDS,
    ): Shard {
        val parts = value.trim().split("/")
        val index = parts.getOrNull(0)?.toIntOrNull()
        val count = parts.getOrNull(1)?.toIntOrNull()
        require(parts.size == 2 && index != null && count != null) {
            "-P$PROPERTY='$value' is not <i>/<n> with integers i and n (e.g. 1/$expectedCount)"
        }
        require(count == expectedCount) {
            "-P$PROPERTY='$value': n=$count but BrowserShards.BROWSER_SHARDS=$expectedCount " +
                "(buildSrc/src/main/kotlin/BrowserShards.kt) — the CI matrix and the constant must agree"
        }
        require(index in 1..count) { "-P$PROPERTY='$value': i=$index is outside 1..$count" }
        return Shard(index, count)
    }

    /** Shard [index] (1-based) of [count] over [names]: sorted, then every count-th from index−1. */
    fun partition(
        names: List<String>,
        index: Int,
        count: Int,
    ): List<String> {
        require(count >= 1) { "shard count must be ≥ 1, was $count" }
        require(index in 1..count) { "shard index $index is outside 1..$count" }
        return names.sorted().filterIndexed { i, _ -> i % count == index - 1 }
    }

    /** Every `*Test.kt` under [sourceRoot] as an FQN (package = the directory path), sorted. */
    fun testClassNames(sourceRoot: File): List<String> =
        sourceRoot
            .walkTopDown()
            .filter { it.isFile && it.name.endsWith(TEST_FILE_SUFFIX) }
            .map { file ->
                val relative = file.relativeTo(sourceRoot).invariantSeparatorsPath.removeSuffix(".kt")
                relative.replace('/', '.')
            }.toList()
            .sorted()

    /**
     * Every source the partition would mis-shard, as `<relative path>: <why>`: a top-level
     * `class …Test` in a file not named after it (it would run unsharded and in no shard),
     * and a `*Test.kt` whose `package` is not its directory (its derived FQN would not exist).
     */
    fun unshardableSources(sourceRoot: File): List<String> =
        sourceRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file ->
                val path = file.relativeTo(sourceRoot).invariantSeparatorsPath
                val text = file.readText()
                val misnamed =
                    TOP_LEVEL_TEST_CLASS
                        .findAll(text)
                        .map { it.groupValues[1] }
                        .filter { it != file.nameWithoutExtension }
                        .map { "$path: class $it is not in a file of its own name" }
                val directoryPackage = path.substringBeforeLast('/', "").replace('/', '.')
                val declared =
                    PACKAGE
                        .find(text)
                        ?.groupValues
                        ?.get(1)
                        .orEmpty()
                val misplaced =
                    if (file.name.endsWith(TEST_FILE_SUFFIX) && declared != directoryPackage) {
                        sequenceOf("$path: package '$declared' is not its directory '$directoryPackage'")
                    } else {
                        emptySequence()
                    }
                misnamed + misplaced
            }.toList()
            .sorted()

    /**
     * Orders [names] so Gradle's round-robin `MaxNParallelTestDefinitionProcessor` (`pos % forks`)
     * assigns each fork a balanced bucket using Longest-Processing-Time-first (LPT) packing over
     * structural weights derived directly from [sourceRoot].
     *
     * No static weight table exists, so new or renamed `*Test.kt` files cannot drift (#669).
     * Every element of [names] appears exactly once in the returned list.
     */
    fun lptRoundRobinOrder(
        sourceRoot: File,
        names: List<String>,
        forks: Int,
    ): List<String> {
        require(forks >= 1) { "fork count must be >= 1, was $forks" }
        val unique = names.distinct().sorted()
        if (forks == 1 || unique.size <= 1) return unique
        val weights = unique.associateWith { fqn -> structuralWeight(File(sourceRoot, fqn.replace('.', '/') + ".kt")) }
        val baseSize = unique.size / forks
        val extraBuckets = unique.size % forks
        val buckets = List(forks) { mutableListOf<String>() }
        val bucketWeights = LongArray(forks)
        var filledExtra = 0
        val descending = unique.sortedWith(compareByDescending<String> { weights.getValue(it) }.thenBy { it })
        for (fqn in descending) {
            val target =
                (0 until forks)
                    .filter { i -> buckets[i].size < baseSize || (buckets[i].size == baseSize && filledExtra < extraBuckets) }
                    .minWith(compareBy<Int> { bucketWeights[it] }.thenBy { buckets[it].size }.thenBy { it })
            buckets[target] += fqn
            bucketWeights[target] += weights.getValue(fqn)
            if (buckets[target].size == baseSize + 1) filledExtra += 1
        }
        val orderedBuckets =
            buckets.sortedWith(
                compareByDescending<List<String>> { it.size }
                    .thenByDescending { list -> list.sumOf(weights::getValue) },
            )
        val maxRounds = baseSize + if (extraBuckets > 0) 1 else 0
        val interleaved = ArrayList<String>(unique.size)
        for (round in 0 until maxRounds) {
            for (fork in 0 until forks) {
                if (round < orderedBuckets[fork].size) interleaved += orderedBuckets[fork][round]
            }
        }
        check(interleaved.size == unique.size && interleaved.toSet() == unique.toSet()) {
            "LPT round-robin order lost or duplicated classes (expected ${unique.size}, got ${interleaved.size})"
        }
        return interleaved
    }

    internal fun structuralWeight(sourceFile: File): Long {
        if (!sourceFile.isFile) return 1L
        val text = sourceFile.readText()
        if (text.contains("JsRenderedEngineFiles") && !text.contains("@EnumSource")) {
            return STATIC_CHART_BASE_WEIGHT + text.length.toLong() / STATIC_CHART_BYTE_DIVISOR
        }
        val methods = TEST_METHOD_ANNOTATION.findAll(text).count()
        val paramEntries =
            PARAM_SOURCE_BLOCK
                .findAll(text)
                .sumOf { block -> maxOf(1, QUOTED_LITERAL.findAll(block.groupValues[1]).count()) }
        val enumEntries = ENUM_SOURCE.findAll(text).count() * ENUM_SOURCE_ESTIMATED_CASES
        val planted = PLANTED_CALL.findAll(text).count().toLong()
        val navigations = NAVIGATION_CALL.findAll(text).count().toLong()
        val waits = WAIT_CALL.findAll(text).count().toLong()
        val screenshots = SCREENSHOT_CALL.findAll(text).count().toLong()
        val loops = LOOP_CONSTRUCT.findAll(text).count().toLong()
        val cases = (methods + paramEntries + enumEntries).toLong()
        val cappedBytes = minOf(text.length, MAX_WEIGHTED_SOURCE_BYTES).toLong() / SOURCE_BYTE_DIVISOR
        return E2E_BASE_WEIGHT +
            cappedBytes +
            cases * CASE_WEIGHT +
            planted * PLANTED_FAILURE_WEIGHT +
            navigations * NAVIGATION_WEIGHT +
            waits * WAIT_WEIGHT +
            screenshots * SCREENSHOT_WEIGHT +
            loops * LOOP_WEIGHT
    }
}
