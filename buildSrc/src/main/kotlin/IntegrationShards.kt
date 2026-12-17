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
 * `-Pdp.integration.shard=<i>/<n>`. Whole multi-class shared-context groups from
 * [BalancedTestForks.extractGroups] are assigned intact to one shard (largest group first, tie-broken
 * by group name) onto the shard with the fewest classes, followed by byte-sorted singletons onto the
 * shard with the fewest classes — zero timing weights in shard membership, deterministic, complete,
 * and disjoint by construction.
 */
object IntegrationShards {
    /** The CI integration shard count. CI's `integration-shard` matrix lists 1..this. */
    const val INTEGRATION_SHARDS = 3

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

    /**
     * Group-preserving deterministic partition of [names] into [count] shards, returning the sorted
     * class list for 1-based shard [index]. Whole multi-class groups (size >= 2) are placed first in
     * `(-members.size, groupName)` order onto the least-populated shard, followed by byte-sorted
     * remaining classes onto the least-populated shard.
     */
    fun partition(
        names: List<String>,
        groups: Map<String, BalancedTestForks.GroupMember>,
        index: Int,
        count: Int,
    ): List<String> {
        require(count >= 1) { "shard count must be >= 1, was $count" }
        require(index in 1..count) { "shard index $index is outside 1..$count" }
        val unique = names.distinct().sorted()
        val byGroup = unique.groupBy { groups[it]?.group }
        val multiClassGroups =
            byGroup
                .filter { (group, members) -> group != null && members.size >= 2 }
                .entries
                .map { (group, members) -> group!! to members.sorted() }
                .sortedWith(compareByDescending<Pair<String, List<String>>> { it.second.size }.thenBy { it.first })
        val groupedMembers = multiClassGroups.flatMapTo(mutableSetOf()) { it.second }
        val singletons = unique.filter { it !in groupedMembers }

        val shards = List(count) { mutableListOf<String>() }
        for ((_, members) in multiClassGroups) {
            val target = shards.indices.minWith(compareBy<Int>({ shards[it].size }, { it }))
            shards[target].addAll(members)
        }
        for (singleton in singletons) {
            val target = shards.indices.minWith(compareBy<Int>({ shards[it].size }, { it }))
            shards[target].add(singleton)
        }
        return shards[index - 1].sorted()
    }

    /** Convenience overload reading class names and shared-context groups directly from [sourceRoot]. */
    fun partition(
        sourceRoot: File,
        index: Int,
        count: Int,
    ): List<String> =
        partition(
            names = BrowserShards.testClassNames(sourceRoot),
            groups = BalancedTestForks.extractGroups(sourceRoot),
            index = index,
            count = count,
        )

    /**
     * Verifies the source-only partition invariants for [sourceRoot]: no unshardable sources,
     * non-vacuity floor [minClasses], non-empty disjoint complete shards, and every multi-class
     * shared-context group placed wholly within one shard.
     */
    fun verifyPartition(
        sourceRoot: File,
        minClasses: Int = MIN_CLASSES,
        shardCount: Int = INTEGRATION_SHARDS,
        shardsOverride: List<List<String>>? = null,
    ): List<List<String>> {
        val names = BrowserShards.testClassNames(sourceRoot)
        val groups = BalancedTestForks.extractGroups(sourceRoot)
        val problems = unshardableSources(sourceRoot).toMutableList()
        if (names.size < minClasses) {
            problems += "only ${names.size} *Test.kt classes under $sourceRoot (floor $minClasses)"
        }
        val shards = shardsOverride ?: (1..shardCount).map { partition(names, groups, it, shardCount) }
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

internal object KotlinTestClassScanner {
    private const val TEST_FILE_SUFFIX = "Test.kt"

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

    private val USE_SITE_TARGETS =
        setOf("field", "property", "get", "set", "receiver", "param", "setparam", "delegate", "all")

    private val CLASS_MODIFIERS =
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

    private val DECLARATION_BREAKERS =
        setOf("fun", "val", "var", "interface", "object", "typealias", "package", "import")

    private data class IdentToken(
        val name: String,
        val end: Int,
        val isBackticked: Boolean,
    )

    private data class PendingClass(
        val name: String,
        val isAbstract: Boolean,
        val isInner: Boolean,
        val isTopLevel: Boolean,
        val startBraceDepth: Int,
        val startParenDepth: Int,
    )

    private data class ClassScope(
        val name: String,
        val isAbstract: Boolean,
        val isInner: Boolean,
        val isTopLevel: Boolean,
        val parent: ClassScope?,
        val bodyDepth: Int,
        var hasTestAnnotation: Boolean = false,
    )

    private class BracketCursor(
        var bracketDepth: Int = 1,
        var parenDepth: Int = 0,
        var angleDepth: Int = 0,
    ) {
        fun atTopLevel(): Boolean = bracketDepth == 1 && parenDepth == 0 && angleDepth == 0
    }

    private class ScanState {
        var braceDepth = 0
        var parenDepth = 0
        val modifiers = mutableSetOf<String>()
        val testAnnotations = DEFAULT_JUNIT_ANNOTATIONS.toMutableSet()
        var pending: PendingClass? = null
        val stack = ArrayDeque<ClassScope>()
        val completed = mutableListOf<ClassScope>()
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
        while (state.stack.isNotEmpty()) {
            state.completed += state.stack.removeLast()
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
                .map(::owningNonInnerClass)
                .filterNot { it.isAbstract }
                .distinct()
        for (owner in concreteOwners) {
            if (!isTestFile) {
                findings += "$path: concrete class ${owner.name} declares JUnit tests outside a *Test.kt file"
            } else if (!owner.isTopLevel || owner.name != file.nameWithoutExtension) {
                findings +=
                    "$path: concrete class ${owner.name} declares JUnit tests in a file named for ${file.nameWithoutExtension}"
            }
        }
        val concreteOwnerSet = concreteOwners.toSet()
        for (nested in state.completed) {
            if (isUnscannableNestedTest(nested, concreteOwnerSet)) {
                findings += "$path: nested class ${nested.name} is neither `inner` nor top-level"
            }
        }
        if (state.hasTestOutsideClass) {
            findings += "$path: JUnit tests declared outside any class"
        }
        return findings
    }

    private fun isUnscannableNestedTest(
        nested: ClassScope,
        concreteOwnerSet: Set<ClassScope>,
    ): Boolean {
        val isConcreteNested = nested.parent != null && !nested.isInner && !nested.isAbstract
        return isConcreteNested && nested.name.endsWith("Test") && nested !in concreteOwnerSet
    }

    private fun owningNonInnerClass(scope: ClassScope): ClassScope {
        var current = scope
        while (current.isInner && current.parent != null) {
            current = current.parent
        }
        return current
    }

    private fun walkTokens(
        code: String,
        state: ScanState,
    ) {
        var i = 0
        val n = code.length
        while (i < n) {
            val ch = code[i]
            i =
                when {
                    ch == '@' -> {
                        handleAnnotation(code, i, state)
                    }

                    ch == '{' -> {
                        handleOpenBrace(i, state)
                    }

                    ch == '}' -> {
                        handleCloseBrace(i, state)
                    }

                    ch == '(' -> {
                        state.parenDepth++
                        i + 1
                    }

                    ch == ')' -> {
                        state.parenDepth = (state.parenDepth - 1).coerceAtLeast(0)
                        i + 1
                    }

                    ch == '`' || isIdentStart(ch) -> {
                        handleIdentifier(code, i, state)
                    }

                    ch.isWhitespace() -> {
                        i + 1
                    }

                    else -> {
                        if (state.parenDepth == 0) state.modifiers.clear()
                        i + 1
                    }
                }
        }
    }

    private fun handleAnnotation(
        code: String,
        pos: Int,
        state: ScanState,
    ): Int {
        if (pos > 0 && (isIdentPart(code[pos - 1]) || code[pos - 1] == '`')) return pos + 1
        val targetStart = skipUseSiteTarget(code, skipWhitespace(code, pos + 1))
        if (targetStart < code.length && code[targetStart] == '[') {
            return handleBracketAnnotations(code, targetStart, state)
        }
        val qualified = readQualifiedName(code, targetStart) ?: return pos + 1
        if (qualified.first in state.testAnnotations) {
            markTestAnnotation(state)
        }
        return qualified.second
    }

    private fun skipUseSiteTarget(
        code: String,
        start: Int,
    ): Int {
        val tok = readIdent(code, start) ?: return start
        val colonPos = if (!tok.isBackticked && tok.name in USE_SITE_TARGETS) skipWhitespace(code, tok.end) else -1
        val isSingleColon =
            colonPos in code.indices &&
                code[colonPos] == ':' &&
                (colonPos + 1 >= code.length || code[colonPos + 1] != ':')
        return if (isSingleColon) skipWhitespace(code, colonPos + 1) else start
    }

    private fun handleBracketAnnotations(
        code: String,
        openBracket: Int,
        state: ScanState,
    ): Int {
        val cursor = BracketCursor()
        var i = openBracket + 1
        while (i < code.length && cursor.bracketDepth > 0) {
            i = advanceBracketToken(code, i, cursor, state)
        }
        return i
    }

    private fun advanceBracketToken(
        code: String,
        pos: Int,
        cursor: BracketCursor,
        state: ScanState,
    ): Int {
        val ch = code[pos]
        if (updateBracketDepth(ch, cursor)) return pos + 1
        return advanceBracketFallback(code, pos, ch, cursor, state)
    }

    private fun updateBracketDepth(
        ch: Char,
        cursor: BracketCursor,
    ): Boolean =
        when (ch) {
            '[' -> {
                cursor.bracketDepth++
                true
            }

            ']' -> {
                cursor.bracketDepth--
                true
            }

            '(' -> {
                cursor.parenDepth++
                true
            }

            ')' -> {
                cursor.parenDepth = (cursor.parenDepth - 1).coerceAtLeast(0)
                true
            }

            '<' -> {
                if (cursor.parenDepth == 0 && cursor.bracketDepth == 1) cursor.angleDepth++
                true
            }

            '>' -> {
                if (cursor.parenDepth == 0 && cursor.angleDepth > 0) cursor.angleDepth--
                true
            }

            else -> {
                false
            }
        }

    private fun advanceBracketFallback(
        code: String,
        pos: Int,
        ch: Char,
        cursor: BracketCursor,
        state: ScanState,
    ): Int =
        when {
            cursor.atTopLevel() && (ch == '`' || isIdentStart(ch)) -> readBracketEntry(code, pos, state)
            ch == '`' -> readIdent(code, pos)?.end ?: (pos + 1)
            else -> pos + 1
        }

    private fun readBracketEntry(
        code: String,
        pos: Int,
        state: ScanState,
    ): Int {
        val qualified = readQualifiedName(code, pos) ?: return pos + 1
        if (qualified.first in state.testAnnotations) {
            markTestAnnotation(state)
        }
        return qualified.second
    }

    private fun markTestAnnotation(state: ScanState) {
        val current = state.stack.lastOrNull()
        if (current == null) {
            state.hasTestOutsideClass = true
        } else {
            current.hasTestAnnotation = true
        }
    }

    private fun handleOpenBrace(
        pos: Int,
        state: ScanState,
    ): Int {
        state.braceDepth++
        val pending = state.pending
        if (pending != null &&
            state.parenDepth == pending.startParenDepth &&
            state.braceDepth == pending.startBraceDepth + 1
        ) {
            state.stack.addLast(
                ClassScope(
                    name = pending.name,
                    isAbstract = pending.isAbstract,
                    isInner = pending.isInner,
                    isTopLevel = pending.isTopLevel,
                    parent = state.stack.lastOrNull(),
                    bodyDepth = state.braceDepth,
                ),
            )
            state.pending = null
        }
        state.modifiers.clear()
        return pos + 1
    }

    private fun handleCloseBrace(
        pos: Int,
        state: ScanState,
    ): Int {
        if (state.stack.isNotEmpty() && state.stack.last().bodyDepth == state.braceDepth) {
            state.completed += state.stack.removeLast()
        }
        state.braceDepth = (state.braceDepth - 1).coerceAtLeast(0)
        val pending = state.pending
        if (pending != null && shouldClearPending(state, pending)) {
            state.pending = null
        }
        state.modifiers.clear()
        return pos + 1
    }

    private fun shouldClearPending(
        state: ScanState,
        pending: PendingClass,
    ): Boolean =
        state.braceDepth < pending.startBraceDepth ||
            (state.braceDepth == pending.startBraceDepth && state.parenDepth <= pending.startParenDepth)

    private fun handleIdentifier(
        code: String,
        start: Int,
        state: ScanState,
    ): Int {
        val tok = readIdent(code, start)
        if (tok == null) {
            if (state.parenDepth == 0) state.modifiers.clear()
            return start + 1
        }
        if (tok.isBackticked) {
            if (state.parenDepth == 0) state.modifiers.clear()
            return tok.end
        }
        return handleKeywordOrWord(code, start, tok, state)
    }

    private fun handleKeywordOrWord(
        code: String,
        start: Int,
        tok: IdentToken,
        state: ScanState,
    ): Int {
        if (tok.name == "class" && !isMemberOrClassLiteral(code, start)) {
            return parseClassKeyword(code, tok.end, state)
        }
        if (tok.name == "import" && !isMemberOrClassLiteral(code, start)) {
            if (isAtPendingHeaderLevel(state)) state.pending = null
            state.modifiers.clear()
            return parseImportAlias(code, tok.end, state)
        }
        if (tok.name in CLASS_MODIFIERS) {
            state.modifiers.add(tok.name)
            return tok.end
        }
        if (tok.name in DECLARATION_BREAKERS) {
            if (isAtPendingHeaderLevel(state)) state.pending = null
            state.modifiers.clear()
        } else if (state.parenDepth == 0) {
            state.modifiers.clear()
        }
        return tok.end
    }

    private fun parseImportAlias(
        code: String,
        afterImport: Int,
        state: ScanState,
    ): Int {
        val qStart = skipWhitespace(code, afterImport)
        val qualified = readQualifiedName(code, qStart) ?: return afterImport
        val asStart = skipWhitespace(code, qualified.second)
        val asTok = readIdent(code, asStart)
        if (asTok == null || asTok.isBackticked || asTok.name != "as") return qualified.second
        val aliasStart = skipWhitespace(code, asTok.end)
        val aliasTok = readIdent(code, aliasStart) ?: return asTok.end
        if (qualified.first in QUALIFIED_JUNIT_ANNOTATIONS) {
            state.testAnnotations.add(aliasTok.name)
        }
        return aliasTok.end
    }

    private fun parseClassKeyword(
        code: String,
        afterClass: Int,
        state: ScanState,
    ): Int {
        val pos = skipWhitespace(code, afterClass)
        val nameTok = readIdent(code, pos)
        if (nameTok != null) {
            state.pending =
                PendingClass(
                    name = nameTok.name,
                    isAbstract = "abstract" in state.modifiers,
                    isInner = "inner" in state.modifiers,
                    isTopLevel = state.stack.isEmpty(),
                    startBraceDepth = state.braceDepth,
                    startParenDepth = state.parenDepth,
                )
            state.modifiers.clear()
            return nameTok.end
        }
        state.modifiers.clear()
        return afterClass
    }

    private fun isMemberOrClassLiteral(
        code: String,
        pos: Int,
    ): Boolean {
        var back = pos - 1
        while (back >= 0 && code[back].isWhitespace()) back--
        return back >= 0 && (code[back] == '.' || code[back] == ':')
    }

    private fun isAtPendingHeaderLevel(state: ScanState): Boolean {
        val pending = state.pending ?: return false
        return state.braceDepth == pending.startBraceDepth && state.parenDepth == pending.startParenDepth
    }

    private fun skipWhitespace(
        code: String,
        start: Int,
    ): Int {
        var i = start
        while (i < code.length && code[i].isWhitespace()) i++
        return i
    }

    private fun readIdent(
        code: String,
        pos: Int,
    ): IdentToken? =
        when {
            pos >= code.length -> {
                null
            }

            code[pos] == '`' -> {
                var i = pos + 1
                while (i < code.length && code[i] != '`' && code[i] != '\n') i++
                if (i < code.length && code[i] == '`') {
                    IdentToken(name = code.substring(pos + 1, i), end = i + 1, isBackticked = true)
                } else {
                    null
                }
            }

            isIdentStart(code[pos]) -> {
                val end = scanIdentEnd(code, pos)
                IdentToken(name = code.substring(pos, end), end = end, isBackticked = false)
            }

            else -> {
                null
            }
        }

    private fun readQualifiedName(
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
        if (dotPos >= code.length || code[dotPos] != '.') return null
        if (dotPos + 1 < code.length && code[dotPos + 1] == '.') return null
        return readIdent(code, skipWhitespace(code, dotPos + 1))
    }

    private fun isIdentStart(ch: Char): Boolean = ch == '_' || ch.isLetter()

    private fun isIdentPart(ch: Char): Boolean = ch == '_' || ch.isLetterOrDigit()

    private fun scanIdentEnd(
        code: String,
        start: Int,
    ): Int {
        var i = start + 1
        while (i < code.length && isIdentPart(code[i])) i++
        return i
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
