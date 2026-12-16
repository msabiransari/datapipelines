import org.gradle.api.GradleException
import org.gradle.api.Project
import org.gradle.api.file.FileCollection
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.SourceSetContainer
import org.gradle.api.tasks.testing.Test
import org.gradle.kotlin.dsl.named
import org.gradle.kotlin.dsl.register
import org.gradle.kotlin.dsl.the
import java.io.File

/**
 * Spreads a module's test classes over its forked test JVMs by how long each class takes.
 *
 * Gradle deals the classes it scans to the forks in turn (`position % forks`) and never rebalances:
 * measured 2026-12-10, the integration suite's twelve forks were all busy for five minutes and one
 * ran alone at the end of sixteen. [order] lists the classes so that the same dealing gives every
 * fork an equal share of the measured seconds.
 *
 * The seconds are hints, read from the module's `test-class-seconds.txt` (written by
 * `scripts/test-class-seconds.py`). A class without a line weighs the median; a line without a class
 * is ignored. A stale file costs minutes. It can never drop, repeat or rename a test.
 */
object BalancedTestForks {
    const val SECONDS_FILE = "test-class-seconds.txt"
    const val GROUP_MAP_FILE = "group-map.tsv"
    const val DEFAULT_FORK_EVERY = 64
    private const val SUPERCLASS_LOOKAHEAD = 200
    private const val TRIPLE_QUOTE_LEN = 3

    /**
     * Source-derived shared-context grouping for one test class (#1259).
     * Mirrors `SharedContextClassOrderer` / `IntegrationTraceState.classify` in `tests/integration-tests`.
     */
    data class GroupMember(
        val group: String?,
        val isDirty: Boolean,
    )

    private val MULTI_CLASS_SHARED_BASES: Set<String> =
        setOf(
            "SharedTwoProviderOidcE2eBase",
            "SharedOneProviderOidcE2eBase",
            "SharedLocalAuthE2eBase",
            "SharedOneProviderNoSchedulerE2eBase",
            "SharedLocalAuthHighRateLimitE2eBase",
            "SharedLocalAuthMutationsKeyBudgetE2eBase",
            "SharedLocalAuthMutationsE2eBase",
            "SharedTwoProviderHighRateLimitE2eBase",
            "SharedTwoProviderMemberDatasourcesE2eBase",
        )

    private val CLASS_DECL =
        Regex(
            """^(?:(?:public|internal|private|open|abstract|final|sealed)\s+)*class\s+(\w+)\b""",
            RegexOption.MULTILINE,
        )
    private val PACKAGE_DECL = Regex("""^package\s+([\w.]+)""", RegexOption.MULTILINE)
    private val DIRECT_SUPER = Regex("""^\s*:\s*([A-Za-z_]\w*)\s*\(""")
    private val ANNOTATION_TPS = Regex("""@(?:org\.springframework\.test\.context\.)?TestPropertySource\b""")
    private val ANNOTATION_DIRTIES = Regex("""@(?:org\.springframework\.test\.annotation\.)?DirtiesContext\b""")

    private val TEST_ANNOTATION = Regex("""@(?:Test|ParameterizedTest|RepeatedTest|TestFactory|TestTemplate)\b""")
    private val NESTED_STATIC_TEST =
        Regex("""^[ \t]+(?:(?:public|internal|open|final)\s+)*class\s+(\w+Test)\b""", RegexOption.MULTILINE)
    private val LINE = Regex("""(\d+(?:\.\d+)?) ([\w.]+)""")

    /** `<seconds> <class>` per line; blank lines and `#` comments are skipped, anything else is refused. */
    fun parseSeconds(text: String): Map<String, Double> =
        text
            .lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .associate { line ->
                val (seconds, name) =
                    requireNotNull(LINE.matchEntire(line)) { "$SECONDS_FILE: '$line' is not '<seconds> <class>'" }.destructured
                name to seconds.toDouble()
            }

    /**
     * Every test source the one-directory-per-`*Test.kt` scan would miss, as `<path>: <why>`: a class
     * [BrowserShards.unshardableSources] refuses, a JUnit test in a concrete class of any other file,
     * and a nested class the plain scan would have found by itself.
     */
    fun unscannableSources(sourceRoot: File): List<String> =
        BrowserShards.unshardableSources(sourceRoot) +
            sourceRoot
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .flatMap { file ->
                    val text = file.readText()
                    val path = file.relativeTo(sourceRoot).invariantSeparatorsPath
                    val stray = !file.name.endsWith("Test.kt") && "abstract class" !in text && TEST_ANNOTATION.containsMatchIn(text)
                    listOfNotNull("$path: JUnit tests outside a *Test.kt file".takeIf { stray }) +
                        NESTED_STATIC_TEST.findAll(text).map { "$path: nested class ${it.groupValues[1]} is neither `inner` nor top-level" }
                }.sorted()

    /**
     * [names], each exactly once, ordered for `position % forks` dealing: longest class first, each to
     * the fork with the least work so far. Every fork gets the same number of classes, give or take one,
     * because that is all the dealing can express.
     */
    fun order(
        names: List<String>,
        seconds: Map<String, Double>,
        forks: Int,
    ): List<String> {
        require(forks >= 1) { "fork count must be >= 1, was $forks" }
        val unique = names.distinct().sorted()
        val known = unique.mapNotNull { seconds[it] }.sorted()
        val median = if (known.isEmpty()) 1.0 else known[known.size / 2]
        val weight = unique.associateWith { seconds[it] ?: median }
        // The first `size % forks` positions of the last round are the only ones the dealing fills.
        val capacity = IntArray(forks) { unique.size / forks + if (it < unique.size % forks) 1 else 0 }
        val load = DoubleArray(forks)
        val dealt = List(forks) { mutableListOf<String>() }
        for (name in unique.sortedWith(compareByDescending<String> { weight.getValue(it) }.thenBy { it })) {
            val fork = (0 until forks).filter { dealt[it].size < capacity[it] }.minBy { load[it] }
            dealt[fork] += name
            load[fork] += weight.getValue(name)
        }
        return (0 until (capacity.maxOrNull() ?: 0)).flatMap { round -> dealt.mapNotNull { it.getOrNull(round) } }
    }

    /**
     * Extracts the `(fqn -> GroupMember)` map from Kotlin sources under [sourceRoot] using the
     * common §C group rule: a concrete `*Test` class belongs to `directSuperclass` iff
     * `directSuperclass` is one of [MULTI_CLASS_SHARED_BASES] and the concrete class declares no
     * `@TestPropertySource`. `@DirtiesContext` is resolved across the local superclass chain.
     */
    fun extractGroups(sourceRoot: File): Map<String, GroupMember> {
        val parsed = parseTopLevelClasses(sourceRoot)
        val bySimple = parsed.associateBy { it.simpleName }
        return parsed
            .filter { it.fileName.endsWith("Test.kt") && !it.isAbstract }
            .associate { info ->
                val group =
                    if (info.superSimple != null && info.superSimple in MULTI_CLASS_SHARED_BASES && !info.hasTestPropertySource) {
                        info.superSimple
                    } else {
                        null
                    }
                val isDirty = inheritsDirtiesContext(info, bySimple)
                info.fqn to GroupMember(group = group, isDirty = isDirty)
            }
    }

    private data class ParsedClass(
        val fileName: String,
        val simpleName: String,
        val fqn: String,
        val isAbstract: Boolean,
        val superSimple: String?,
        val hasTestPropertySource: Boolean,
        val hasDirtiesContext: Boolean,
    )

    private fun parseTopLevelClasses(sourceRoot: File): List<ParsedClass> =
        sourceRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> parseFileClasses(file) }
            .toList()

    private fun parseFileClasses(file: File): List<ParsedClass> {
        val stripped = stripCommentsAndStrings(file.readText())
        val pkg =
            PACKAGE_DECL
                .find(stripped)
                ?.groupValues
                ?.get(1)
                .orEmpty()
        val matches = CLASS_DECL.findAll(stripped).toList()
        if (matches.isEmpty()) return emptyList()
        return matches.mapIndexed { idx, match ->
            val prevEnd = if (idx == 0) 0 else matches[idx - 1].range.last + 1
            val nextStart = if (idx + 1 < matches.size) matches[idx + 1].range.first else stripped.length
            val regionBefore = stripped.substring(prevEnd, match.range.first)
            val lastCloseBrace = regionBefore.lastIndexOf('}')
            val headerSlice = if (lastCloseBrace >= 0) regionBefore.substring(lastCloseBrace + 1) else regionBefore
            val bodySlice = stripped.substring(match.range.first, nextStart)
            val simpleName = match.groupValues[1]
            val fqn = if (pkg.isEmpty()) simpleName else "$pkg.$simpleName"
            val isAbstract = Regex("""\babstract\s+class\b""").containsMatchIn(match.value)
            val superSimple = extractDirectSuperclass(stripped, match.range.last + 1)
            ParsedClass(
                fileName = file.name,
                simpleName = simpleName,
                fqn = fqn,
                isAbstract = isAbstract,
                superSimple = superSimple,
                hasTestPropertySource = ANNOTATION_TPS.containsMatchIn(headerSlice),
                hasDirtiesContext = ANNOTATION_DIRTIES.containsMatchIn(headerSlice) || ANNOTATION_DIRTIES.containsMatchIn(bodySlice),
            )
        }
    }

    private fun extractDirectSuperclass(
        code: String,
        afterNameIdx: Int,
    ): String? {
        var pos = skipWhitespace(code, afterNameIdx)
        if (pos < code.length && code[pos] == '(') {
            pos = skipBalancedParens(code, pos)
            pos = skipWhitespace(code, pos)
        }
        val rest = code.substring(pos, minOf(code.length, pos + SUPERCLASS_LOOKAHEAD))
        return DIRECT_SUPER.find(rest)?.groupValues?.get(1)
    }

    private fun skipWhitespace(
        code: String,
        start: Int,
    ): Int {
        var i = start
        while (i < code.length && code[i].isWhitespace()) i++
        return i
    }

    private fun skipBalancedParens(
        code: String,
        openPos: Int,
    ): Int {
        var depth = 0
        var i = openPos
        while (i < code.length) {
            if (code[i] == '(') depth++
            if (code[i] == ')') {
                depth--
                if (depth == 0) return i + 1
            }
            i++
        }
        return code.length
    }

    private fun inheritsDirtiesContext(
        info: ParsedClass,
        bySimple: Map<String, ParsedClass>,
    ): Boolean {
        val seen = mutableSetOf<String>()
        var curr: ParsedClass? = info
        while (curr != null && seen.add(curr.simpleName)) {
            if (curr.hasDirtiesContext) return true
            curr = curr.superSimple?.let { bySimple[it] }
        }
        return false
    }

    /** Strips Kotlin line/block comments and string literals while preserving line structure. */
    private fun stripCommentsAndStrings(text: String): String {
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

            text.startsWith("\"\"\"", start) -> {
                skipTripleString(text, start, n, out)
            }

            text[start] == '"' -> {
                skipDoubleString(text, start, n, out)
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

    private fun skipTripleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append("\"\"")
        var i = start + TRIPLE_QUOTE_LEN
        while (i < n) {
            if (text.startsWith("\"\"\"", i)) return i + TRIPLE_QUOTE_LEN
            if (text[i] == '\n') out.append('\n')
            i++
        }
        return n
    }

    private fun skipDoubleString(
        text: String,
        start: Int,
        n: Int,
        out: StringBuilder,
    ): Int {
        out.append("\"\"")
        var i = start + 1
        while (i < n) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                else -> i++
            }
        }
        return n
    }

    private data class PackingUnit(
        val id: String,
        val members: List<String>,
        val weightSeconds: Double,
    )

    /**
     * Group-aware deterministic packing for integration tests (#1259): keeps classes sharing a
     * canonical context base together within one worker JVM and one `forkEvery` batch while
     * balancing fork durations (`forks > 1`) or preserving 64-class batch contiguity (`forks == 1`).
     */
    fun orderGrouped(
        names: List<String>,
        seconds: Map<String, Double>,
        groups: Map<String, GroupMember>,
        forks: Int,
        forkEvery: Int = DEFAULT_FORK_EVERY,
    ): List<String> {
        require(forks >= 1) { "fork count must be >= 1, was $forks" }
        require(forkEvery >= 1) { "forkEvery must be >= 1, was $forkEvery" }
        val unique = names.distinct().sorted()
        if (unique.isEmpty()) return emptyList()
        val known = unique.mapNotNull { seconds[it] }.sorted()
        val median = if (known.isEmpty()) 1.0 else known[known.size / 2]
        val weight = unique.associateWith { seconds[it] ?: median }
        val memberOf: (String) -> GroupMember = { groups[it] ?: GroupMember(group = null, isDirty = false) }
        val withinWorker =
            compareBy<String>(
                { memberOf(it).group?.let { g -> "0:$g" } ?: "1:$it" },
                { memberOf(it).isDirty },
                { it },
            )
        return if (forks == 1) {
            orderSingleForkGrouped(unique, memberOf, withinWorker, forkEvery)
        } else {
            orderMultiForkGrouped(unique, weight, memberOf, withinWorker, forks, forkEvery)
        }
    }

    private fun splitBalancedContiguous(
        members: List<String>,
        bucketCap: Int,
    ): List<List<String>> {
        if (members.size <= bucketCap) return listOf(members)
        val k = (members.size + bucketCap - 1) / bucketCap
        val base = members.size / k
        val extra = members.size % k
        val chunks = mutableListOf<List<String>>()
        var offset = 0
        for (i in 0 until k) {
            val size = base + if (i < extra) 1 else 0
            chunks += members.subList(offset, offset + size)
            offset += size
        }
        return chunks
    }

    private fun orderSingleForkGrouped(
        unique: List<String>,
        memberOf: (String) -> GroupMember,
        withinWorker: Comparator<String>,
        forkEvery: Int,
    ): List<String> {
        val numBatches = (unique.size + forkEvery - 1) / forkEvery
        val remaining = IntArray(numBatches) { b -> minOf(forkEvery, unique.size - b * forkEvery) }
        val batches = List(numBatches) { mutableListOf<String>() }
        val grouped =
            unique
                .filter { memberOf(it).group != null }
                .groupBy { memberOf(it).group!! }
                .mapValues { (_, list) -> list.sortedWith(compareBy<String>({ memberOf(it).isDirty }, { it })) }
        val singletons = unique.filter { memberOf(it).group == null }.sorted()

        data class BatchChunk(
            val groupId: String,
            val chunkIdx: Int,
            val members: List<String>,
        )

        val chunks =
            grouped.entries
                .flatMap { (g, members) ->
                    splitBalancedContiguous(members, forkEvery).mapIndexed { idx, chunk -> BatchChunk(g, idx, chunk) }
                }.sortedWith(compareByDescending<BatchChunk> { it.members.size }.thenBy { it.groupId }.thenBy { it.chunkIdx })

        for (chunk in chunks) {
            placeSingleForkChunk(chunk.members, batches, remaining)
        }
        for (singleton in singletons) {
            val batch = (0 until numBatches).first { remaining[it] > 0 }
            batches[batch] += singleton
            remaining[batch] -= 1
        }
        return batches.flatMap { it.sortedWith(withinWorker) }
    }

    private fun placeSingleForkChunk(
        members: List<String>,
        batches: List<MutableList<String>>,
        remaining: IntArray,
    ) {
        val whole = remaining.indices.firstOrNull { remaining[it] >= members.size }
        if (whole != null) {
            batches[whole].addAll(members)
            remaining[whole] -= members.size
            return
        }
        var offset = 0
        while (offset < members.size) {
            val left = members.size - offset
            val batch =
                remaining.indices
                    .filter { remaining[it] > 0 }
                    .minWith(compareByDescending<Int> { minOf(left, remaining[it]) }.thenBy { it })
            val take = minOf(left, remaining[batch])
            batches[batch].addAll(members.subList(offset, offset + take))
            remaining[batch] -= take
            offset += take
        }
    }

    private fun orderMultiForkGrouped(
        unique: List<String>,
        weight: Map<String, Double>,
        memberOf: (String) -> GroupMember,
        withinWorker: Comparator<String>,
        forks: Int,
        forkEvery: Int,
    ): List<String> {
        val capacity = IntArray(forks) { unique.size / forks + if (it < unique.size % forks) 1 else 0 }
        val remaining = capacity.copyOf()
        val load = DoubleArray(forks)
        val dealt = List(forks) { mutableListOf<String>() }
        val units = buildMultiForkUnits(unique, weight, memberOf, capacity[0])

        for (unit in units) {
            placeMultiForkUnit(unit, weight, dealt, remaining, load)
        }
        val orderedForks = dealt.map { forkClasses -> forkClasses.chunked(forkEvery).flatMap { it.sortedWith(withinWorker) } }
        return (0 until (capacity.maxOrNull() ?: 0)).flatMap { round -> orderedForks.mapNotNull { it.getOrNull(round) } }
    }

    private fun buildMultiForkUnits(
        unique: List<String>,
        weight: Map<String, Double>,
        memberOf: (String) -> GroupMember,
        bucketCap: Int,
    ): List<PackingUnit> {
        val grouped =
            unique
                .filter { memberOf(it).group != null }
                .groupBy { memberOf(it).group!! }
                .mapValues { (_, list) -> list.sortedWith(compareBy<String>({ memberOf(it).isDirty }, { it })) }
        val groupUnits =
            grouped.entries.flatMap { (groupId, members) ->
                splitBalancedContiguous(members, bucketCap).mapIndexed { idx, chunk ->
                    PackingUnit(
                        id = "0:$groupId#%04d".format(idx),
                        members = chunk,
                        weightSeconds = chunk.sumOf(weight::getValue),
                    )
                }
            }
        val singletonUnits =
            unique
                .filter { memberOf(it).group == null }
                .map { fqn -> PackingUnit(id = "1:$fqn", members = listOf(fqn), weightSeconds = weight.getValue(fqn)) }
        return (groupUnits + singletonUnits).sortedWith(
            compareByDescending<PackingUnit> { it.weightSeconds }
                .thenByDescending { it.members.size }
                .thenBy { it.id },
        )
    }

    private fun placeMultiForkUnit(
        unit: PackingUnit,
        weight: Map<String, Double>,
        dealt: List<MutableList<String>>,
        remaining: IntArray,
        load: DoubleArray,
    ) {
        val whole =
            remaining.indices
                .filter { remaining[it] >= unit.members.size }
                .minWithOrNull(compareBy<Int>({ load[it] }, { -remaining[it] }, { it }))
        if (whole != null) {
            dealt[whole].addAll(unit.members)
            remaining[whole] -= unit.members.size
            load[whole] += unit.weightSeconds
            return
        }
        var offset = 0
        while (offset < unit.members.size) {
            val left = unit.members.size - offset
            val fork =
                remaining.indices
                    .filter { remaining[it] > 0 }
                    .minWith(
                        compareByDescending<Int> { minOf(left, remaining[it]) }
                            .thenBy { load[it] }
                            .thenBy { it },
                    )
            val take = minOf(left, remaining[fork])
            val slice = unit.members.subList(offset, offset + take)
            dealt[fork].addAll(slice)
            remaining[fork] -= take
            load[fork] += slice.sumOf(weight::getValue)
            offset += take
        }
    }
}

/**
 * Deals this module's `test` classes to [forks] JVMs in [BalancedTestForks.order]: one scan directory
 * per class, in that order. Only the scan changes; the classes still load from the test runtime classpath.
 */
fun Project.balanceTestForks(forks: Int) {
    if (forks <= 1) return
    val sources = layout.projectDirectory.dir("src/test/kotlin").asFile
    val secondsFile = layout.projectDirectory.file(BalancedTestForks.SECONDS_FILE).asFile
    val compiled =
        the<SourceSetContainer>()
            .named("test")
            .get()
            .output.classesDirs
    val scanRoot = layout.buildDirectory.dir("balanced-test-classes")
    val stage =
        tasks.register("stageBalancedTestClasses") {
            group = "verification"
            description = "Orders the test classes so that every test fork gets an equal share of the work."
            dependsOn("testClasses")
            inputs.files(compiled).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.file(secondsFile).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.property("forks", forks)
            outputs.dir(scanRoot)
            doLast {
                requireScannable(path, sources)
                val named = BrowserShards.testClassNames(sources)
                val out = scanRoot.get().asFile
                if (out.exists() && !out.deleteRecursively()) throw GradleException("Could not clear $out")
                BalancedTestForks
                    .order(named, BalancedTestForks.parseSeconds(secondsFile.readText()), forks)
                    .forEachIndexed { position, name ->
                        val relative = name.replace('.', '/') + ".class"
                        val from =
                            compiled.files.map { it.resolve(relative) }.firstOrNull { it.isFile }
                                ?: throw GradleException("$path: $name has a source file and no compiled class")
                        from.copyTo(out.resolve("%04d/%s".format(position, relative)))
                    }
            }
        }
    val count = BrowserShards.testClassNames(sources).size
    tasks.named<Test>("test") {
        dependsOn(stage)
        testClassesDirs = files((0 until count).map { position -> scanRoot.map { it.dir("%04d".format(position)) } }).builtBy(stage)
    }
}

/**
 * Deals `tests/integration-tests`'s `test` classes to [forks] JVMs in
 * [BalancedTestForks.orderGrouped], keeping shared-context groups contiguous within one worker JVM
 * and one [forkEvery] batch for every `forks >= 1` (including `forks == 1`). Also writes
 * `build/balanced-test-classes/group-map.tsv` over all `*Test.kt` classes in the module so the §C
 * parity test (`SharedContextSchedulingTest`) still verifies every class even when [selectedClasses]
 * stages only one CI shard (#1308).
 */
fun Project.balanceIntegrationTestForks(
    forks: Int,
    forkEvery: Int = BalancedTestForks.DEFAULT_FORK_EVERY,
    selectedClasses: List<String>? = null,
) {
    require(forks >= 1) { "fork count must be >= 1, was $forks" }
    require(forkEvery >= 1) { "forkEvery must be >= 1, was $forkEvery" }
    val sources = layout.projectDirectory.dir("src/test/kotlin").asFile
    val secondsFile = layout.projectDirectory.file(BalancedTestForks.SECONDS_FILE).asFile
    val compiled =
        the<SourceSetContainer>()
            .named("test")
            .get()
            .output.classesDirs
    val scanRoot = layout.buildDirectory.dir("balanced-test-classes")
    val stage =
        tasks.register("stageBalancedTestClasses") {
            group = "verification"
            description = "Orders integration test classes by shared-context group and fork weight."
            dependsOn("testClasses")
            inputs.files(compiled).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.dir(sources).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.file(secondsFile).withPathSensitivity(PathSensitivity.RELATIVE)
            inputs.property("forks", forks)
            inputs.property("forkEvery", forkEvery)
            inputs.property("selectedClasses", selectedClasses?.joinToString(",") ?: "*")
            outputs.dir(scanRoot)
            doLast {
                requireScannable(path, sources)
                val named = BrowserShards.testClassNames(sources)
                val groups = BalancedTestForks.extractGroups(sources)
                val out = scanRoot.get().asFile
                if (out.exists() && !out.deleteRecursively()) throw GradleException("Could not clear $out")
                out.mkdirs()
                writeGroupMap(out, named, groups)
                val active = resolveActiveClasses(path, named, selectedClasses)
                val activeSet = active.toSet()
                val activeGroups = if (selectedClasses == null) groups else groups.filterKeys { it in activeSet }
                val ordered =
                    BalancedTestForks.orderGrouped(
                        active,
                        BalancedTestForks.parseSeconds(secondsFile.readText()),
                        activeGroups,
                        forks,
                        forkEvery,
                    )
                stageCompiledClasses(path, ordered, compiled, out)
            }
        }
    val count = selectedClasses?.distinct()?.size ?: BrowserShards.testClassNames(sources).size
    tasks.named<Test>("test") {
        dependsOn(stage)
        testClassesDirs = files((0 until count).map { position -> scanRoot.map { it.dir("%04d".format(position)) } }).builtBy(stage)
    }
}

private fun writeGroupMap(
    out: File,
    named: List<String>,
    groups: Map<String, BalancedTestForks.GroupMember>,
) {
    val groupLines =
        named.joinToString("\n") { fqn ->
            val member = groups[fqn] ?: BalancedTestForks.GroupMember(group = null, isDirty = false)
            "$fqn\t${member.group ?: "-"}\t${member.isDirty}"
        }
    out.resolve(BalancedTestForks.GROUP_MAP_FILE).writeText("$groupLines\n")
}

private fun resolveActiveClasses(
    path: String,
    named: List<String>,
    selectedClasses: List<String>?,
): List<String> {
    if (selectedClasses == null) return named
    val unknown = (selectedClasses.toSet() - named.toSet()).sorted()
    if (unknown.isNotEmpty()) throw GradleException("$path: unknown shard classes $unknown")
    return selectedClasses.distinct().sorted()
}

private fun stageCompiledClasses(
    path: String,
    ordered: List<String>,
    compiled: FileCollection,
    out: File,
) {
    ordered.forEachIndexed { position, name ->
        val relative = name.replace('.', '/') + ".class"
        val from =
            compiled.files.map { it.resolve(relative) }.firstOrNull { it.isFile }
                ?: throw GradleException("$path: $name has a source file and no compiled class")
        from.copyTo(out.resolve("%04d/%s".format(position, relative)))
    }
}

/** Refuses a test the per-class scan would never see (a test class in a file not named after it, a nested class). */
private fun requireScannable(
    path: String,
    sources: File,
) {
    val lost = BalancedTestForks.unscannableSources(sources)
    if (lost.isNotEmpty()) throw GradleException("$path: these tests would not run:\n  ${lost.joinToString("\n  ")}")
}
