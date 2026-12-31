import org.gradle.api.GradleException
import org.gradle.api.file.Directory
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.testing.Test
import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestListener
import org.gradle.api.tasks.testing.TestOutputEvent
import org.gradle.api.tasks.testing.TestOutputListener
import org.gradle.api.tasks.testing.TestResult
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.net.InetAddress
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Locale

/**
 * The integration suite's CI partition and durable incremental XML checkpoints (#1308).
 *
 * CI runs `:tests:integration-tests:test` across [INTEGRATION_SHARDS] parallel legs, each passing
 * `-Pdp.integration.shard=<i>/<n>`. Shared contexts stay intact. CI uses frozen class seconds and
 * charges each distinct release build once per shard. Local fork order uses its own samples.
 */
object IntegrationShards {
    /** The CI integration shard count. CI's `integration-shard` matrix lists 1..this. */
    const val INTEGRATION_SHARDS = 7

    /** The project property carrying `<i>/<n>`; absent = the unfiltered local suite. */
    const val PROPERTY = "dp.integration.shard"

    /** Non-vacuity floor for the partition guard (212 classes on 2026-12-15). */
    const val MIN_CLASSES = 200

    private const val CHECKPOINT_TMP_PREFIX = ".tmp-"
    private const val CHECKPOINT_TMP_SUFFIX = ".part"

    /**
     * Parses `<i>/<n>`, refusing anything other than integers with `n == expectedCount` and
     * `1 <= i <= n` so matrix drift fails configuration immediately.
     */
    fun parseShard(
        value: String,
        expectedCount: Int = INTEGRATION_SHARDS,
    ): BrowserShards.Shard {
        val parts = value.trim().split("/")
        val index = parts.getOrNull(0)?.toIntOrNull()
        val count = parts.getOrNull(1)?.toIntOrNull()
        require(parts.size == 2 && index != null && count != null) {
            "-P$PROPERTY='$value' is not <i>/<n> with integers i and n (e.g. 1/$expectedCount)"
        }
        require(count == expectedCount) {
            "-P$PROPERTY='$value': n=$count but IntegrationShards.INTEGRATION_SHARDS=$expectedCount " +
                "(buildSrc/src/main/kotlin/IntegrationShards.kt) — the CI matrix and the constant must agree"
        }
        require(index in 1..count) { "-P$PROPERTY='$value': i=$index is outside 1..$count" }
        return BrowserShards.Shard(index, count)
    }

    /**
     * Strengthened source scanner combining [BalancedTestForks.unscannableSources] with a
     * comment/string-stripped class scan detecting unqualified and fully-qualified JUnit 5 test
     * annotations (`@Test`, `@ParameterizedTest`, `@RepeatedTest`, `@TestFactory`, `@TestTemplate`)
     * in concrete classes outside a matching `*Test.kt` file or in non-`inner` nested classes.
     */
    fun unshardableSources(sourceRoot: File): List<String> =
        BalancedTestForks
            .unscannableSources(sourceRoot)
            .distinct()
            .sorted()

    /** CI times exclude the fixed setup shared by all legs. The shipped JAR needs only a copy. */
    data class Estimates(
        val seconds: Map<String, Double> = emptyMap(),
        val consumers: Map<String, List<String>> = emptyMap(),
    ) {
        fun medianSeconds(names: List<String>): Double {
            val known = names.mapNotNull { seconds[it] }.filter { it > 0 }.sorted()
            return known.getOrNull(known.size / 2) ?: 1.0
        }

        fun builds(names: List<String>): Set<String> = names.flatMap { consumers[it].orEmpty() }.toSet() - "shipped"
    }

    private const val BUILD_SECONDS = 210

    private data class Batch(
        val key: String,
        val members: List<String>,
        val seconds: Double,
        val builds: Set<String>,
    ) {
        val cost = seconds + builds.size * BUILD_SECONDS
    }

    private class Leg {
        val classes = mutableListOf<String>()
        private val builds = mutableSetOf<String>()
        private var seconds = 0.0

        fun including(batch: Batch) = seconds + batch.seconds + (builds + batch.builds).size * BUILD_SECONDS

        fun add(batch: Batch) {
            classes.addAll(batch.members)
            builds.addAll(batch.builds)
            seconds += batch.seconds
        }
    }

    /** Largest standalone cost first. Equal candidate costs go to the first leg in index order. */
    private fun assign(
        names: List<String>,
        groups: Map<String, BalancedTestForks.GroupMember>,
        count: Int,
        estimates: Estimates,
    ): List<List<String>> {
        require(count >= 1) { "shard count must be >= 1, was $count" }
        val unique = names.distinct().sorted()
        val median = estimates.medianSeconds(unique)
        val batches =
            unique.groupBy { groups[it]?.group ?: it }.map { (key, members) ->
                val seconds = members.sumOf { estimates.seconds[it] ?: median }
                Batch(key, members, seconds, estimates.builds(members))
            }
        val legs = List(count) { Leg() }
        for (batch in batches.sortedWith(compareByDescending<Batch> { it.cost }.thenBy { it.key })) {
            legs.minBy { it.including(batch) }.add(batch)
        }
        return legs.map { it.classes.sorted() }
    }

    fun partition(
        names: List<String>,
        groups: Map<String, BalancedTestForks.GroupMember>,
        index: Int,
        count: Int,
        estimates: Estimates = Estimates(),
    ): List<String> {
        require(index in 1..count) { "shard index $index is outside 1..$count" }
        return assign(names, groups, count, estimates)[index - 1]
    }

    fun partition(
        sourceRoot: File,
        index: Int,
        count: Int,
        estimates: Estimates = Estimates(),
    ): List<String> =
        partition(
            names = BrowserShards.testClassNames(sourceRoot),
            groups = BalancedTestForks.extractGroups(sourceRoot),
            index = index,
            count = count,
            estimates = estimates,
        )

    /**
     * Verifies the source-only partition invariants for [sourceRoot]: no unshardable sources,
     * non-vacuity floor [minClasses], a group-map row for every class, non-empty disjoint complete
     * shards, and every multi-class shared-context group placed wholly within one shard.
     */
    fun verifyPartition(
        sourceRoot: File,
        minClasses: Int = MIN_CLASSES,
        shardCount: Int = INTEGRATION_SHARDS,
        shardsOverride: List<List<String>>? = null,
        estimates: Estimates = Estimates(),
    ): List<List<String>> {
        val names = BrowserShards.testClassNames(sourceRoot)
        val groups = BalancedTestForks.extractGroups(sourceRoot)
        val problems = unshardableSources(sourceRoot).toMutableList()
        if (names.size < minClasses) {
            problems += "only ${names.size} *Test.kt classes under $sourceRoot (floor $minClasses)"
        }
        (names.toSet() - groups.keys).sorted().forEach {
            problems += "$it has no source-derived group-map row (expected concrete top-level class)"
        }
        val shards = shardsOverride ?: assign(names, groups, shardCount, estimates)
        checkShardCoverage(names, shards, shardCount, problems)
        checkGroupContainment(names, groups, shards, problems)
        if (problems.isNotEmpty()) {
            throw GradleException("integration shard partition refused:\n  " + problems.joinToString("\n  "))
        }
        return shards
    }

    private fun checkShardCoverage(
        names: List<String>,
        shards: List<List<String>>,
        shardCount: Int,
        problems: MutableList<String>,
    ) {
        if (shards.size != shardCount) {
            problems += "expected $shardCount shards but got ${shards.size}"
        }
        shards.forEachIndexed { idx, shard ->
            if (shard.isEmpty()) problems += "shard ${idx + 1} is empty"
        }
        val placed = shards.flatten()
        placed
            .groupingBy { it }
            .eachCount()
            .filterValues { it > 1 }
            .keys
            .sorted()
            .forEach { problems += "$it is in multiple shards" }
        (names.toSet() - placed.toSet()).sorted().forEach { problems += "$it is in no shard" }
        (placed.toSet() - names.toSet()).sorted().forEach { problems += "$it is not a *Test.kt class in source root" }
    }

    private fun checkGroupContainment(
        names: List<String>,
        groups: Map<String, BalancedTestForks.GroupMember>,
        shards: List<List<String>>,
        problems: MutableList<String>,
    ) {
        val shardSets = shards.map { it.toSet() }
        names
            .groupBy { groups[it]?.group }
            .filter { (group, members) -> group != null && members.size >= 2 }
            .toSortedMap(compareBy { it })
            .forEach { (group, members) ->
                val owningShards =
                    shardSets.indices
                        .filter { idx -> members.any { it in shardSets[idx] } }
                        .map { it + 1 }
                if (owningShards.size != 1) {
                    problems +=
                        "shared-context group $group (${members.size} classes) is split across shards $owningShards"
                }
            }
    }

    /**
     * Verifies that [resultsDir] contains canonical `TEST-<fqn>.xml` reports for exactly
     * [shardClasses] — none missing and none outside the shard.
     */
    fun verifyShardExecuted(
        shardLabel: String,
        shardClasses: List<String>,
        resultsDir: File,
    ) {
        val expected = shardClasses.map { "TEST-$it.xml" }.toSet()
        val present =
            resultsDir
                .listFiles { file -> file.isFile && file.name.startsWith("TEST-") && file.name.endsWith(".xml") }
                ?.map { it.name }
                ?.toSet()
                .orEmpty()
        val missing = (expected - present).sorted()
        val extra = (present - expected).sorted()
        if (missing.isNotEmpty() || extra.isNotEmpty()) {
            throw GradleException(
                "integration shard $shardLabel: ${expected.size} classes expected in $resultsDir; " +
                    "missing ${missing.size} $missing, outside the shard ${extra.size} $extra",
            )
        }
    }

    /**
     * Attaches the enclosing-class incremental JUnit XML checkpoint listener to [testTask],
     * writing `PARTIAL-<fqn>.xml` after each leaf test and atomically promoting to
     * `COMPLETED-<fqn>.xml` when the top-level class suite finishes. Call only on sharded runs so
     * unsharded local runs attach no extra listener and write nothing outside `build/test-results/`.
     */
    fun attachIncrementalXml(
        testTask: Test,
        checkpointDirProvider: Provider<Directory>,
    ) {
        testTask.doFirst {
            val dir = checkpointDirProvider.get().asFile
            if (dir.exists() && !dir.deleteRecursively()) {
                throw GradleException("Could not clear checkpoint directory $dir")
            }
            if (!dir.mkdirs() && !dir.isDirectory) {
                throw GradleException("Could not create checkpoint directory $dir")
            }
        }
        val listener = IncrementalXmlListener { checkpointDirProvider.get().asFile.toPath() }
        testTask.addTestListener(listener)
        testTask.addTestOutputListener(listener)
    }

    /** Resolves the outermost (top-level) class name for any Gradle [TestDescriptor]. */
    fun topLevelClassName(descriptor: TestDescriptor): String? =
        generateSequence(descriptor) { it.parent }.mapNotNull { it.className }.lastOrNull()

    /** Atomically writes UTF-8 [xml] into `dir/targetName` via a unique temp file in [dir]. */
    fun atomicWriteXml(
        dir: Path,
        targetName: String,
        xml: String,
    ) {
        Files.createDirectories(dir)
        val tmp = Files.createTempFile(dir, "$CHECKPOINT_TMP_PREFIX$targetName-", CHECKPOINT_TMP_SUFFIX)
        try {
            Files.writeString(tmp, xml, Charsets.UTF_8)
            val dst = dir.resolve(targetName)
            try {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(tmp)
        }
    }
}

internal object KotlinSourceStripper {
    private const val TRIPLE_QUOTE_LEN = 3

    fun stripKotlinCode(text: String): String {
        val out = StringBuilder(text.length)
        var i = 0
        val n = text.length
        while (i < n) {
            i = advanceStripper(text, i, n, out)
        }
        return out.toString()
    }

    private fun advanceStripper(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int =
        when {
            text.startsWith("//", start) -> {
                skipLineComment(text, start, n, out)
            }

            text.startsWith("/*", start) -> {
                skipBlockComment(text, start, n, out)
            }

            text[start] == '$' -> {
                skipDollarOrString(text, start, n, out)
            }

            text.startsWith("\"\"\"", start) -> {
                skipTripleString(text, start, n, out, interpDollars = 1)
            }

            text[start] == '"' -> {
                skipDoubleString(text, start, n, out, interpDollars = 1)
            }

            text[start] == '\'' -> {
                skipCharLiteral(text, start, n, out)
            }

            text[start] == '`' -> {
                skipBacktickIdentifier(text, start, n, out)
            }

            else -> {
                out.append(text[start])
                start + 1
            }
        }

    private fun skipLineComment(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        var i = start + 2
        while (i < n && text[i] != '\n') i++
        if (i < n) {
            out.append('\n')
            i++
        }
        return i
    }

    private fun skipBlockComment(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append(' ')
        var i = start + 2
        var depth = 1
        while (i < n && depth > 0) {
            when {
                text.startsWith("/*", i) -> {
                    depth++
                    i += 2
                }

                text.startsWith("*/", i) -> {
                    depth--
                    i += 2
                }

                else -> {
                    if (text[i] == '\n') out.append('\n')
                    i++
                }
            }
        }
        return i
    }

    private fun dollarRun(
        text: String,
        start: Int,
        n: Int,
    ): Int {
        var d = 0
        while (start + d < n && text[start + d] == '$') d++
        return d
    }

    /** A multi-dollar string prefix (`$$"…"`): an interpolation then needs that many `$` before its brace. */
    private fun skipDollarOrString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        val dollars = dollarRun(text, start, n)
        val quotePos = start + dollars
        return when {
            text.startsWith("\"\"\"", quotePos) -> {
                skipTripleString(text, quotePos, n, out, dollars)
            }

            quotePos < n && text[quotePos] == '"' -> {
                skipDoubleString(text, quotePos, n, out, dollars)
            }

            else -> {
                repeat(dollars) { out.append('$') }
                quotePos
            }
        }
    }

    /** Past a `$` run inside a string: past the whole interpolation it opens, or just past literal `$`s. */
    private fun skipDollarsInString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
        interpDollars: Int,
    ): Int {
        val run = dollarRun(text, start, n)
        val next = start + run
        val opensTemplate = run >= interpDollars && next < n && text[next] == '{'
        return if (opensTemplate) skipTemplateBlock(text, next + 1, n, out) else next
    }

    private fun skipTripleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
        interpDollars: Int,
    ): Int {
        out.append("\"\"")
        var i = start + TRIPLE_QUOTE_LEN
        while (i < n) {
            when {
                text[i] == '$' -> {
                    i = skipDollarsInString(text, i, n, out, interpDollars)
                }

                text.startsWith("\"\"\"", i) -> {
                    var end = i + TRIPLE_QUOTE_LEN
                    while (end < n && text[end] == '"') end++
                    return end
                }

                else -> {
                    if (text[i] == '\n') out.append('\n')
                    i++
                }
            }
        }
        return n
    }

    private fun skipDoubleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
        interpDollars: Int,
    ): Int {
        out.append("\"\"")
        var i = start + 1
        while (i < n && text[i] != '\n') {
            when (text[i]) {
                '\\' -> i = if (i + 1 < n && text[i + 1] != '\n') i + 2 else i + 1
                '$' -> i = skipDollarsInString(text, i, n, out, interpDollars)
                '"' -> return i + 1
                else -> i++
            }
        }
        return i
    }

    /** Past the `}` that closes an interpolation. Its code is dropped; its line breaks are kept in [out]. */
    private fun skipTemplateBlock(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        var i = start
        var depth = 1
        val discard = StringBuilder()
        while (i < n && depth > 0) {
            when (text[i]) {
                '{' -> {
                    depth++
                    i++
                }

                '}' -> {
                    depth--
                    i++
                }

                else -> {
                    i = advanceStripper(text, i, n, discard)
                }
            }
        }
        repeat(discard.count { it == '\n' }) { out.append('\n') }
        return i
    }

    private fun skipCharLiteral(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append("''")
        var i = start + 1
        while (i < n) {
            when (text[i]) {
                '\\' -> i = if (i + 1 < n && text[i + 1] != '\n') i + 2 else i + 1
                '\'' -> return i + 1
                '\n' -> return i
                else -> i++
            }
        }
        return n
    }

    private fun skipBacktickIdentifier(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        var i = start + 1
        while (i < n) {
            if (text[i] == '`') {
                out.append(text, start, i + 1)
                return i + 1
            }
            if (text[i] == '\n') {
                out.append(text, start, i)
                return i
            }
            i++
        }
        out.append(text, start, n)
        return n
    }
}

/**
 * The token readers both source scanners share, over code [KotlinSourceStripper] has already stripped of
 * comments and literals. A position is an index into that code; a reader returns the position after what
 * it read. Any whitespace may separate tokens: the stripper leaves a space where a block comment stood.
 */
internal object KotlinTokens {
    val CLASS_MODIFIERS: Set<String> =
        setOf(
            "public",
            "internal",
            "private",
            "protected",
            "open",
            "abstract",
            "final",
            "sealed",
            "data",
            "value",
            "inline",
            "inner",
            "enum",
            "annotation",
            "expect",
            "actual",
            "external",
            "companion",
        )

    /** Everything that can lead a declaration: a line starting with one of these does not continue a header. */
    val MEMBER_MODIFIERS: Set<String> =
        CLASS_MODIFIERS +
            setOf(
                "override",
                "lateinit",
                "const",
                "operator",
                "infix",
                "tailrec",
                "suspend",
                "vararg",
                "noinline",
                "crossinline",
                "reified",
            )

    private val USE_SITE_TARGETS =
        setOf("file", "field", "property", "get", "set", "receiver", "param", "setparam", "delegate", "all")

    data class IdentToken(
        val name: String,
        val end: Int,
        val isBackticked: Boolean,
    )

    /** One `@Name`, `@target:Name<...>` or `@[A B]`; [end] is before any argument list of the single form. */
    data class ParsedAnnotation(
        val useSiteTarget: String?,
        val names: List<String>,
        val end: Int,
    )

    private class BracketCursor {
        var bracketDepth = 1
        var parenDepth = 0
        var angleDepth = 0

        fun atTopLevel(): Boolean = bracketDepth == 1 && parenDepth == 0 && angleDepth == 0
    }

    fun isIdentStart(ch: Char): Boolean = ch == '_' || ch.isLetter()

    fun isIdentPart(ch: Char): Boolean = ch == '_' || ch.isLetterOrDigit()

    fun skipWhitespace(
        code: String,
        start: Int,
    ): Int {
        var i = start
        while (i < code.length && code[i].isWhitespace()) i++
        return i
    }

    /** Whether the keyword at [pos] is the tail of `Foo::class` or of a member access, not a declaration. */
    fun isMemberOrClassLiteral(
        code: String,
        pos: Int,
    ): Boolean {
        var back = pos - 1
        while (back >= 0 && code[back].isWhitespace()) back--
        val before = code.getOrNull(back)
        return before == '.' || (before == ':' && code.getOrNull(back - 1) == ':')
    }

    fun readIdent(
        code: String,
        pos: Int,
    ): IdentToken? {
        val first = code.getOrNull(pos)
        return when {
            first == null -> null
            first == '`' -> readBacktickedIdent(code, pos)
            isIdentStart(first) -> readPlainIdent(code, pos)
            else -> null
        }
    }

    private fun readPlainIdent(
        code: String,
        pos: Int,
    ): IdentToken {
        var end = pos + 1
        while (end < code.length && isIdentPart(code[end])) end++
        return IdentToken(name = code.substring(pos, end), end = end, isBackticked = false)
    }

    private fun readBacktickedIdent(
        code: String,
        pos: Int,
    ): IdentToken? {
        var close = pos + 1
        while (close < code.length && code[close] != '`' && code[close] != '\n') close++
        return if (code.getOrNull(close) == '`') {
            IdentToken(name = code.substring(pos + 1, close), end = close + 1, isBackticked = true)
        } else {
            null
        }
    }

    /** `a . b.c` as `a.b.c` with its end, or null when no identifier starts at [start]. */
    fun readQualifiedName(
        code: String,
        start: Int,
    ): Pair<String, Int>? {
        val first = readIdent(code, start) ?: return null
        val parts = mutableListOf(first.name)
        var end = first.end
        var next = nextQualifiedSegment(code, end)
        while (next != null) {
            parts += next.name
            end = next.end
            next = nextQualifiedSegment(code, end)
        }
        return parts.joinToString(".") to end
    }

    private fun nextQualifiedSegment(
        code: String,
        end: Int,
    ): IdentToken? {
        val dotPos = skipWhitespace(code, end)
        if (code.getOrNull(dotPos) != '.' || code.getOrNull(dotPos + 1) == '.') return null
        return readIdent(code, skipWhitespace(code, dotPos + 1))
    }

    /** The imported name, its `as` alias if it has one, and the end. */
    fun parseImportAlias(
        code: String,
        afterImport: Int,
    ): Triple<String, String?, Int> {
        val (qualified, end) =
            readQualifiedName(code, skipWhitespace(code, afterImport)) ?: return Triple("", null, afterImport)
        val asTok = readIdent(code, skipWhitespace(code, end))
        if (asTok == null || asTok.isBackticked || asTok.name != "as") return Triple(qualified, null, end)
        val aliasTok = readIdent(code, skipWhitespace(code, asTok.end)) ?: return Triple(qualified, null, asTok.end)
        return Triple(qualified, aliasTok.name, aliasTok.end)
    }

    /** The annotation whose `@` is at [atPos]; null for a label (`return@Test`, `Test@`) or a bare `@`. */
    fun readAnnotation(
        code: String,
        atPos: Int,
    ): ParsedAnnotation? {
        val before = code.getOrNull(atPos - 1)
        if (before != null && (isIdentPart(before) || before == '`')) return null
        val afterAt = skipWhitespace(code, atPos + 1)
        val target = readUseSiteTarget(code, afterAt)
        val start = target?.end ?: afterAt
        if (code.getOrNull(start) == '[') return readBracketAnnotations(code, start, target?.name)
        val (name, end) = readQualifiedName(code, start) ?: return null
        return ParsedAnnotation(target?.name, listOf(name), skipOptionalAngles(code, end))
    }

    /** `get:` and the like, its end past the colon; null when the annotation names no target. */
    private fun readUseSiteTarget(
        code: String,
        start: Int,
    ): IdentToken? {
        val tok = readIdent(code, start)
        if (tok == null || tok.isBackticked || tok.name !in USE_SITE_TARGETS) return null
        val colonPos = skipWhitespace(code, tok.end)
        val isSingleColon = code.getOrNull(colonPos) == ':' && code.getOrNull(colonPos + 1) != ':'
        return if (isSingleColon) tok.copy(end = skipWhitespace(code, colonPos + 1)) else null
    }

    private fun readBracketAnnotations(
        code: String,
        openBracket: Int,
        useSiteTarget: String?,
    ): ParsedAnnotation {
        val cursor = BracketCursor()
        val names = mutableListOf<String>()
        var i = openBracket + 1
        while (i < code.length && cursor.bracketDepth > 0) {
            i = advanceBracketToken(code, i, cursor, names)
        }
        return ParsedAnnotation(useSiteTarget, names, i)
    }

    private fun advanceBracketToken(
        code: String,
        pos: Int,
        cursor: BracketCursor,
        names: MutableList<String>,
    ): Int {
        val ch = code[pos]
        val startsIdent = ch == '`' || isIdentStart(ch)
        return when {
            updateBracketDepth(code, pos, cursor) -> {
                pos + 1
            }

            startsIdent && cursor.atTopLevel() -> {
                val qualified = readQualifiedName(code, pos)
                if (qualified != null) names += qualified.first
                qualified?.second ?: (pos + 1)
            }

            startsIdent -> {
                readIdent(code, pos)?.end ?: (pos + 1)
            }

            else -> {
                pos + 1
            }
        }
    }

    private fun updateBracketDepth(
        code: String,
        pos: Int,
        cursor: BracketCursor,
    ): Boolean {
        when (code[pos]) {
            '[' -> cursor.bracketDepth++
            ']' -> cursor.bracketDepth--
            '(' -> cursor.parenDepth++
            ')' -> cursor.parenDepth = (cursor.parenDepth - 1).coerceAtLeast(0)
            '<' -> if (cursor.parenDepth == 0 && cursor.bracketDepth == 1) cursor.angleDepth++
            '>' -> if (closesAngle(code, pos) && cursor.parenDepth == 0 && cursor.angleDepth > 0) cursor.angleDepth--
            else -> return false
        }
        return true
    }

    /** A `>` that is not the head of a function type's `->`. */
    private fun closesAngle(
        code: String,
        pos: Int,
    ): Boolean = code[pos] == '>' && code.getOrNull(pos - 1) != '-'

    /** Past a `<...>` list that follows [start], or [start] itself when none does. */
    fun skipOptionalAngles(
        code: String,
        start: Int,
    ): Int {
        val open = skipWhitespace(code, start)
        return if (code.getOrNull(open) == '<') skipBalanced(code, open, '<', '>') else start
    }

    fun skipBalancedParens(
        code: String,
        openPos: Int,
    ): Int = skipBalanced(code, openPos, '(', ')')

    fun skipBalancedBrackets(
        code: String,
        openPos: Int,
    ): Int = skipBalanced(code, openPos, '[', ']')

    fun skipBalancedBraces(
        code: String,
        openPos: Int,
    ): Int = skipBalanced(code, openPos, '{', '}')

    private fun skipBalanced(
        code: String,
        openPos: Int,
        open: Char,
        close: Char,
    ): Int {
        var depth = 0
        var i = openPos
        do {
            val ch = code[i]
            when {
                ch == '`' -> {
                    i = readIdent(code, i)?.end ?: (i + 1)
                }

                else -> {
                    if (ch == open) depth++
                    if (ch == close && (close != '>' || closesAngle(code, i))) depth--
                    i++
                }
            }
        } while (i < code.length && depth > 0)
        return i
    }
}

/**
 * Finds the JUnit tests a one-directory-per-`*Test.kt` scan would miss. It tracks every enclosing `class`,
 * `object` and `interface`, so a test class nested in any of them is never taken for the file's own class,
 * whatever its simple name (#1308).
 */
internal object KotlinTestClassScanner {
    private const val TEST_FILE_SUFFIX = "Test.kt"
    private const val TEST_CLASS_SUFFIX = "Test"
    private const val ANONYMOUS = "<anonymous>"

    private val QUALIFIED_JUNIT_ANNOTATIONS =
        setOf(
            "org.junit.jupiter.api.Test",
            "org.junit.jupiter.api.RepeatedTest",
            "org.junit.jupiter.api.TestFactory",
            "org.junit.jupiter.api.TestTemplate",
            "org.junit.jupiter.params.ParameterizedTest",
        )

    private val DEFAULT_JUNIT_ANNOTATIONS =
        QUALIFIED_JUNIT_ANNOTATIONS +
            setOf(
                "Test",
                "RepeatedTest",
                "TestFactory",
                "TestTemplate",
                "ParameterizedTest",
            )

    private val DECLARATION_BREAKERS =
        setOf("fun", "val", "var", "typealias", "package", "import", "init")

    /** Words that, on the line after a bare `companion object`, start the next declaration instead of naming it. */
    private val NEVER_A_NEXT_LINE_NAME =
        KotlinTokens.MEMBER_MODIFIERS + DECLARATION_BREAKERS + setOf("class", "interface", "object", "constructor")

    private enum class ScopeKind(
        val label: String,
    ) {
        CLASS("class"),
        OBJECT("object"),
        INTERFACE("interface"),
    }

    /** A declared type; compared by identity, because two scopes of one file can agree on every field. */
    private class TypeScope(
        val kind: ScopeKind,
        val name: String,
        val isAbstract: Boolean,
        val isInner: Boolean,
        val isTopLevel: Boolean,
        val parent: TypeScope?,
    ) {
        var hasTestAnnotation = false
    }

    /** A type whose header is being read: its body brace, if it has one, opens at exactly these depths. */
    private class PendingScope(
        val scope: TypeScope,
        val startBraceDepth: Int,
        val startParenDepth: Int,
    ) {
        var inByClause = false

        fun isAtCurrentHeader(state: ScanState): Boolean = state.braceDepth == startBraceDepth && state.parenDepth == startParenDepth

        fun isLeftBehind(state: ScanState): Boolean =
            state.braceDepth < startBraceDepth ||
                (state.braceDepth == startBraceDepth && state.parenDepth < startParenDepth)
    }

    private class OpenScope(
        val scope: TypeScope,
        val bodyDepth: Int,
    )

    private class ScanState {
        var braceDepth = 0
        var parenDepth = 0
        val modifiers = mutableSetOf<String>()
        val testAnnotations = DEFAULT_JUNIT_ANNOTATIONS.toMutableSet()

        /** Nested headers: an `object` expression in a header leaves the enclosing class pending below it. */
        val pendingStack = ArrayDeque<PendingScope>()
        val stack = ArrayDeque<OpenScope>()
        val completed = mutableListOf<TypeScope>()
        var hasTestOutsideClass = false
    }

    fun scan(sourceRoot: File): List<String> =
        sourceRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> scanFile(sourceRoot, file) }
            .toList()

    private fun scanFile(
        sourceRoot: File,
        file: File,
    ): List<String> {
        val path = file.relativeTo(sourceRoot).invariantSeparatorsPath
        val stripped = KotlinSourceStripper.stripKotlinCode(file.readText())
        val state = ScanState()
        walkTokens(stripped, state)
        completePendingWhile(state) { true }
        while (state.stack.isNotEmpty()) {
            state.completed += state.stack.removeLast().scope
        }
        return collectFindings(path, file, state)
    }

    private fun collectFindings(
        path: String,
        file: File,
        state: ScanState,
    ): List<String> {
        val findings = mutableListOf<String>()
        val isTestFile = file.name.endsWith(TEST_FILE_SUFFIX)
        val concreteOwners =
            state.completed
                .filter { it.hasTestAnnotation }
                .map(::owningNonInnerScope)
                .filterNot { it.isAbstract }
                .distinct()
        for (owner in concreteOwners) {
            val declared = "$path: concrete ${owner.kind.label} ${displayScopeName(owner)} declares JUnit tests"
            if (!isTestFile) {
                findings += "$declared outside a *Test.kt file"
            } else if (!isFilesOwnClass(owner, file)) {
                findings += "$declared in a file named for ${file.nameWithoutExtension}"
            }
        }
        for (scope in state.completed - concreteOwners.toSet()) {
            if (isUnscannableNestedTest(scope)) {
                findings += "$path: nested ${scope.kind.label} ${displayScopeName(scope)} is neither `inner` nor top-level"
            } else if (isMisnamedTopLevelTest(scope, file)) {
                findings += "$path: ${scope.kind.label} ${scope.name} is not in a file of its own name"
            }
        }
        if (state.hasTestOutsideClass) {
            findings += "$path: JUnit tests declared outside any class"
        }
        return findings
    }

    private fun isFilesOwnClass(
        owner: TypeScope,
        file: File,
    ): Boolean = owner.kind == ScopeKind.CLASS && owner.isTopLevel && owner.name == file.nameWithoutExtension

    /** Named like a test but annotated with none of its own: it can still inherit them, and JUnit runs it. */
    private fun isUnscannableNestedTest(scope: TypeScope): Boolean =
        !scope.isTopLevel && !scope.isInner && !scope.isAbstract && scope.name.endsWith(TEST_CLASS_SUFFIX)

    /** [BrowserShards.unshardableSources]'s rule, for the declarations its column-zero pattern cannot see. */
    private fun isMisnamedTopLevelTest(
        scope: TypeScope,
        file: File,
    ): Boolean {
        val isConcreteTopLevel = scope.isTopLevel && !scope.isAbstract
        return isConcreteTopLevel && scope.name.endsWith(TEST_CLASS_SUFFIX) && scope.name != file.nameWithoutExtension
    }

    private fun owningNonInnerScope(scope: TypeScope): TypeScope {
        var current = scope
        while (current.isInner && current.parent != null) {
            current = current.parent
        }
        return current
    }

    /** `Fixture.VisibleTest` for a nested type, the bare name for a top-level one. */
    private fun displayScopeName(scope: TypeScope): String {
        val chain =
            generateSequence(scope) { it.parent }
                .map { it.name }
                .toList()
                .asReversed()
        val prefix = if (!scope.isTopLevel && chain.size == 1) "<local>." else ""
        return prefix + chain.joinToString(".")
    }

    private fun walkTokens(
        code: String,
        state: ScanState,
    ) {
        var i = 0
        while (i < code.length) {
            val ch = code[i]
            i =
                when {
                    ch == '@' -> {
                        handleAnnotation(code, i, state)
                    }

                    ch == '`' || KotlinTokens.isIdentStart(ch) -> {
                        handleIdentifier(code, i, state)
                    }

                    else -> {
                        handlePunctuation(ch, state)
                        i + 1
                    }
                }
        }
    }

    private fun handlePunctuation(
        ch: Char,
        state: ScanState,
    ) {
        when {
            ch == '{' -> {
                handleOpenBrace(state)
            }

            ch == '}' -> {
                handleCloseBrace(state)
            }

            ch == '(' -> {
                state.parenDepth++
            }

            ch == ')' -> {
                state.parenDepth = (state.parenDepth - 1).coerceAtLeast(0)
                completePendingWhile(state) { it.isLeftBehind(state) }
            }

            ch == ';' -> {
                completePendingWhile(state) { it.isAtCurrentHeader(state) }
                state.modifiers.clear()
            }

            !ch.isWhitespace() && state.parenDepth == 0 -> {
                state.modifiers.clear()
            }
        }
    }

    private fun handleAnnotation(
        code: String,
        pos: Int,
        state: ScanState,
    ): Int {
        val annotation = KotlinTokens.readAnnotation(code, pos) ?: return pos + 1
        if (annotation.names.any { it in state.testAnnotations }) {
            markTestAnnotation(state)
        }
        return annotation.end
    }

    private fun markTestAnnotation(state: ScanState) {
        val current = state.stack.lastOrNull()
        if (current == null) {
            state.hasTestOutsideClass = true
        } else {
            current.scope.hasTestAnnotation = true
        }
    }

    private fun handleOpenBrace(state: ScanState) {
        val pending = state.pendingStack.lastOrNull()
        val opensBody = pending != null && pending.isAtCurrentHeader(state)
        state.braceDepth++
        if (opensBody) {
            state.stack.addLast(OpenScope(state.pendingStack.removeLast().scope, state.braceDepth))
        }
        state.modifiers.clear()
    }

    private fun handleCloseBrace(state: ScanState) {
        // A bodyless declaration at the end of this body completes before the body's owner does.
        state.braceDepth = (state.braceDepth - 1).coerceAtLeast(0)
        completePendingWhile(state) { it.isLeftBehind(state) }
        if (state.stack.isNotEmpty() && state.stack.last().bodyDepth > state.braceDepth) {
            state.completed += state.stack.removeLast().scope
        }
        state.modifiers.clear()
    }

    private fun completePendingWhile(
        state: ScanState,
        condition: (PendingScope) -> Boolean,
    ) {
        while (state.pendingStack.isNotEmpty() && condition(state.pendingStack.last())) {
            state.completed += state.pendingStack.removeLast().scope
        }
    }

    private fun handleIdentifier(
        code: String,
        start: Int,
        state: ScanState,
    ): Int {
        val tok = KotlinTokens.readIdent(code, start)
        if (tok == null || tok.isBackticked) {
            if (state.parenDepth == 0) state.modifiers.clear()
            return tok?.end ?: (start + 1)
        }
        return handleKeywordOrWord(code, start, tok, state)
    }

    private fun handleKeywordOrWord(
        code: String,
        start: Int,
        tok: KotlinTokens.IdentToken,
        state: ScanState,
    ): Int {
        val isStandalone = !KotlinTokens.isMemberOrClassLiteral(code, start)
        return when {
            isStandalone && tok.name == "class" -> {
                declareNamedType(code, tok.end, ScopeKind.CLASS, state)
            }

            isStandalone && tok.name == "interface" -> {
                declareNamedType(code, tok.end, ScopeKind.INTERFACE, state)
            }

            isStandalone && tok.name == "object" -> {
                declareObject(code, tok.end, state)
            }

            isStandalone && tok.name == "import" -> {
                handleImport(code, tok.end, state)
            }

            else -> {
                handleOtherWord(tok.name, isStandalone, state)
                tok.end
            }
        }
    }

    private fun handleOtherWord(
        word: String,
        isStandalone: Boolean,
        state: ScanState,
    ) {
        if (word in KotlinTokens.CLASS_MODIFIERS) {
            state.modifiers.add(word)
            return
        }
        val isBreaker = isStandalone && word in DECLARATION_BREAKERS
        if (isBreaker) completePendingWhile(state) { it.isAtCurrentHeader(state) }
        if (isBreaker || state.parenDepth == 0) state.modifiers.clear()
        val header = state.pendingStack.lastOrNull()
        if (word == "by" && header != null && header.isAtCurrentHeader(state)) header.inByClause = true
    }

    private fun handleImport(
        code: String,
        afterImport: Int,
        state: ScanState,
    ): Int {
        completePendingWhile(state) { it.isAtCurrentHeader(state) }
        state.modifiers.clear()
        val (qualified, alias, end) = KotlinTokens.parseImportAlias(code, afterImport)
        if (alias != null && qualified in QUALIFIED_JUNIT_ANNOTATIONS) {
            state.testAnnotations.add(alias)
        }
        return end
    }

    private fun declareNamedType(
        code: String,
        afterKeyword: Int,
        kind: ScopeKind,
        state: ScanState,
    ): Int {
        val nameTok = KotlinTokens.readIdent(code, KotlinTokens.skipWhitespace(code, afterKeyword))
        if (nameTok != null) {
            completePendingWhile(state) { it.isAtCurrentHeader(state) }
            pushPending(
                state = state,
                kind = kind,
                name = nameTok.name,
                isAbstract = kind == ScopeKind.INTERFACE || "abstract" in state.modifiers || "sealed" in state.modifiers,
                isInner = "inner" in state.modifiers,
            )
        }
        state.modifiers.clear()
        return nameTok?.end ?: afterKeyword
    }

    private fun declareObject(
        code: String,
        afterObject: Int,
        state: ScanState,
    ): Int {
        val isCompanion = "companion" in state.modifiers
        val nameTok = readObjectName(code, afterObject, isCompanion)
        val isExpression = nameTok == null && !isCompanion
        val isDelegate = isExpression && state.pendingStack.lastOrNull()?.inByClause == true
        // `class Foo : Bar by object : Bar { ... } { ... }`: Foo's own body is still to come.
        if (!isDelegate) completePendingWhile(state) { it.isAtCurrentHeader(state) }
        pushPending(
            state = state,
            kind = ScopeKind.OBJECT,
            name = nameTok?.name ?: if (isCompanion) "Companion" else ANONYMOUS,
            isAbstract = false,
            isInner = false,
        )
        state.modifiers.clear()
        return nameTok?.end ?: afterObject
    }

    /** The declared name, or null for an object expression and for an unnamed `companion object`. */
    private fun readObjectName(
        code: String,
        afterObject: Int,
        isCompanion: Boolean,
    ): KotlinTokens.IdentToken? {
        val nameStart = KotlinTokens.skipWhitespace(code, afterObject)
        val tok = KotlinTokens.readIdent(code, nameStart) ?: return null
        val isOnNextLine = code.substring(afterObject, nameStart).contains('\n')
        val startsNextDeclaration = isCompanion && isOnNextLine && !tok.isBackticked && tok.name in NEVER_A_NEXT_LINE_NAME
        return tok.takeUnless { startsNextDeclaration }
    }

    private fun pushPending(
        state: ScanState,
        kind: ScopeKind,
        name: String,
        isAbstract: Boolean,
        isInner: Boolean,
    ) {
        val scope =
            TypeScope(
                kind = kind,
                name = name,
                isAbstract = isAbstract,
                isInner = isInner,
                isTopLevel = isTopLevelHere(state),
                parent = state.stack.lastOrNull()?.scope,
            )
        state.pendingStack.addLast(PendingScope(scope, state.braceDepth, state.parenDepth))
    }

    private fun isTopLevelHere(state: ScanState): Boolean {
        val isOutsideEveryBracket = state.braceDepth == 0 && state.parenDepth == 0
        return isOutsideEveryBracket && state.stack.isEmpty() && state.pendingStack.isEmpty()
    }
}

internal class IncrementalXmlListener(
    private val checkpointDir: () -> Path,
) : TestListener,
    TestOutputListener {
    private val lock = Any()
    private val buffers = mutableMapOf<String, SuiteState>()

    override fun beforeSuite(suite: TestDescriptor) = Unit

    override fun beforeTest(testDescriptor: TestDescriptor) = Unit

    override fun onOutput(
        descriptor: TestDescriptor,
        outputEvent: TestOutputEvent,
    ) {
        val topClass = IntegrationShards.topLevelClassName(descriptor) ?: return
        synchronized(lock) {
            val state = buffers.getOrPut(topClass) { SuiteState() }
            when (outputEvent.destination) {
                TestOutputEvent.Destination.StdOut -> state.stdout.append(outputEvent.message)
                TestOutputEvent.Destination.StdErr -> state.stderr.append(outputEvent.message)
            }
        }
    }

    override fun afterTest(
        descriptor: TestDescriptor,
        result: TestResult,
    ) {
        if (descriptor.isComposite) return
        val topClass = IntegrationShards.topLevelClassName(descriptor) ?: return
        val caseName =
            if (descriptor.parent?.parent?.className != null) {
                "${descriptor.parent!!.name} ${descriptor.displayName}"
            } else {
                descriptor.displayName
            }
        val elapsed = (result.endTime - result.startTime).coerceAtLeast(0L) / MILLIS_PER_SECOND
        val xml =
            synchronized(lock) {
                val state = buffers.getOrPut(topClass) { SuiteState() }
                state.cases += CaseRecord(caseName, topClass, elapsed, result.resultType, result.exception)
                renderSuiteXml(topClass, state, partial = true)
            }
        IntegrationShards.atomicWriteXml(checkpointDir(), "PARTIAL-$topClass.xml", xml)
    }

    override fun afterSuite(
        suite: TestDescriptor,
        result: TestResult,
    ) {
        val className = suite.className ?: return
        if (suite.parent?.className != null) return
        val elapsed = (result.endTime - result.startTime).coerceAtLeast(0L) / MILLIS_PER_SECOND
        val xml =
            synchronized(lock) {
                val state = buffers.remove(className) ?: SuiteState()
                if (result.resultType == TestResult.ResultType.FAILURE &&
                    state.cases.none { it.resultType == TestResult.ResultType.FAILURE }
                ) {
                    state.cases += CaseRecord("classMethod", className, elapsed, TestResult.ResultType.FAILURE, result.exception)
                }
                renderSuiteXml(className, state, partial = false)
            }
        val dir = checkpointDir()
        IntegrationShards.atomicWriteXml(dir, "COMPLETED-$className.xml", xml)
        Files.deleteIfExists(dir.resolve("PARTIAL-$className.xml"))
    }

    private data class CaseRecord(
        val name: String,
        val className: String,
        val elapsedSeconds: Double,
        val resultType: TestResult.ResultType,
        val exception: Throwable?,
    )

    private class SuiteState {
        val cases = mutableListOf<CaseRecord>()
        val stdout = BoundedTailBuffer(MAX_OUTPUT_BYTES)
        val stderr = BoundedTailBuffer(MAX_OUTPUT_BYTES)
    }

    private class BoundedTailBuffer(
        private val maxBytes: Int,
    ) {
        private val builder = StringBuilder()
        private var byteCount = 0

        fun append(text: String) {
            if (text.isEmpty()) return
            builder.append(text)
            byteCount += text.toByteArray(Charsets.UTF_8).size
            if (byteCount > maxBytes) {
                trimToTail()
            }
        }

        private fun trimToTail() {
            val encoded = builder.toString().toByteArray(Charsets.UTF_8)
            if (encoded.size <= maxBytes) {
                byteCount = encoded.size
                return
            }
            var start = encoded.size - maxBytes
            while (start < encoded.size && (encoded[start].toInt() and UTF8_CONT_MASK) == UTF8_CONT_VALUE) {
                start++
            }
            val trimmed = String(encoded, start, encoded.size - start, Charsets.UTF_8)
            builder.setLength(0)
            builder.append(trimmed)
            byteCount = encoded.size - start
        }

        fun content(): String = builder.toString()
    }

    private fun renderSuiteXml(
        className: String,
        state: SuiteState,
        partial: Boolean,
    ): String {
        val total = state.cases.size
        val skipped = state.cases.count { it.resultType == TestResult.ResultType.SKIPPED }
        val failures = state.cases.count { it.resultType == TestResult.ResultType.FAILURE }
        val totalTime = state.cases.sumOf { it.elapsedSeconds }
        val timestamp = DateTimeFormatter.ISO_INSTANT.format(Instant.now())
        val partialAttr = if (partial) " partial=\"true\"" else ""
        return buildString {
            append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
            append("<testsuite name=\"").append(escapeAttr(className))
            append("\" tests=\"").append(total)
            append("\" skipped=\"").append(skipped)
            append("\" failures=\"").append(failures)
            append("\" errors=\"0\" timestamp=\"").append(escapeAttr(timestamp))
            append("\" hostname=\"").append(escapeAttr(HOSTNAME))
            append("\" time=\"").append(formatSeconds(totalTime)).append('"')
            append(partialAttr).append(">\n")
            for (case in state.cases) {
                appendTestCase(this, case)
            }
            append("  <system-out><![CDATA[").append(sanitizeCdata(state.stdout.content())).append("]]></system-out>\n")
            append("  <system-err><![CDATA[").append(sanitizeCdata(state.stderr.content())).append("]]></system-err>\n")
            append("</testsuite>\n")
        }
    }

    private fun appendTestCase(
        out: StringBuilder,
        case: CaseRecord,
    ) {
        out.append("  <testcase name=\"").append(escapeAttr(case.name))
        out.append("\" classname=\"").append(escapeAttr(case.className))
        out.append("\" time=\"").append(formatSeconds(case.elapsedSeconds)).append('"')
        when (case.resultType) {
            TestResult.ResultType.SUCCESS -> {
                out.append("/>\n")
            }

            TestResult.ResultType.SKIPPED -> {
                out.append(">\n    <skipped/>\n  </testcase>\n")
            }

            TestResult.ResultType.FAILURE -> {
                val message = case.exception?.message ?: case.exception?.toString() ?: "Test failed"
                val type = case.exception?.javaClass?.name ?: "java.lang.AssertionError"
                val trace = case.exception?.let(::stackTraceOf) ?: message
                out.append(">\n    <failure message=\"").append(escapeAttr(message))
                out.append("\" type=\"").append(escapeAttr(type)).append("\">")
                out.append(escapeText(trace)).append("</failure>\n  </testcase>\n")
            }
        }
    }

    private fun stackTraceOf(error: Throwable): String {
        val writer = StringWriter()
        error.printStackTrace(PrintWriter(writer))
        return writer.toString()
    }

    private fun formatSeconds(seconds: Double): String = String.format(Locale.ROOT, "%.3f", seconds)

    private fun escapeAttr(raw: String): String =
        sanitizeXmlChars(raw)
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
            .replace("\"", "&quot;")
            .replace("'", "&apos;")

    private fun escapeText(raw: String): String =
        sanitizeXmlChars(raw)
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")

    private fun sanitizeCdata(raw: String): String = sanitizeXmlChars(raw).replace("]]>", "]]]]><![CDATA[>")

    private fun sanitizeXmlChars(raw: String): String =
        buildString(raw.length) {
            var i = 0
            while (i < raw.length) {
                val cp = raw.codePointAt(i)
                val step = Character.charCount(cp)
                val valid =
                    cp == TAB_CODE ||
                        cp == LF_CODE ||
                        cp == CR_CODE ||
                        (cp in PRINTABLE_MIN..BMP_SURROGATE_END) ||
                        (cp in BMP_POST_SURROGATE_MIN..BMP_MAX) ||
                        (cp in SUPPLEMENTARY_MIN..SUPPLEMENTARY_MAX)
                if (valid) appendCodePoint(cp) else append('?')
                i += step
            }
        }

    private companion object {
        const val MAX_OUTPUT_BYTES = 64 * 1024
        const val MILLIS_PER_SECOND = 1000.0
        const val UTF8_CONT_MASK = 0xC0
        const val UTF8_CONT_VALUE = 0x80
        const val TAB_CODE = 0x09
        const val LF_CODE = 0x0A
        const val CR_CODE = 0x0D
        const val PRINTABLE_MIN = 0x20
        const val BMP_SURROGATE_END = 0xD7FF
        const val BMP_POST_SURROGATE_MIN = 0xE000
        const val BMP_MAX = 0xFFFD
        const val SUPPLEMENTARY_MIN = 0x10000
        const val SUPPLEMENTARY_MAX = 0x10FFFF
        val HOSTNAME: String =
            runCatching { InetAddress.getLocalHost().hostName }.getOrDefault("localhost")
    }
}
