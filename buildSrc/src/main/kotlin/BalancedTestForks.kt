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

    /**
     * Source-derived shared-context grouping for one test class (#1259).
     * Mirrors `SharedContextClassOrderer` / `IntegrationTraceState.classify` in `tests/integration-tests`.
     */
    data class GroupMember(
        val group: String?,
        val isDirty: Boolean,
    )

    internal val MULTI_CLASS_SHARED_BASES: Set<String> =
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
        (BrowserShards.unshardableSources(sourceRoot) + KotlinTestClassScanner.scan(sourceRoot).sorted()).distinct()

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
     *
     * Only the class a `*Test.kt` file is named for gets a row. [IntegrationShards.verifyPartition] and
     * [balanceIntegrationTestForks] refuse a `*Test.kt` file without one.
     */
    fun extractGroups(sourceRoot: File): Map<String, GroupMember> {
        val parsed = KotlinTopLevelClassParser.parseTopLevelClasses(sourceRoot)
        val bySimple = parsed.associateBy { it.simpleName }
        return parsed
            .filter { it.fileName.endsWith("Test.kt") && it.simpleName == it.fileName.removeSuffix(".kt") && !it.isAbstract }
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

    private fun inheritsDirtiesContext(
        info: KotlinTopLevelClassParser.ParsedClass,
        bySimple: Map<String, KotlinTopLevelClassParser.ParsedClass>,
    ): Boolean {
        val seen = mutableSetOf<String>()
        var curr: KotlinTopLevelClassParser.ParsedClass? = info
        while (curr != null && seen.add(curr.simpleName)) {
            if (curr.hasDirtiesContext) return true
            curr = curr.superSimple?.let { bySimple[it] }
        }
        return false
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
 * Reads the top-level classes of a Kotlin source tree from its tokens, for [BalancedTestForks.extractGroups].
 * Position on the line carries no meaning, so a class behind a block comment or an annotation on its own line
 * is read like any other (#1308). Nothing inside a body is ever reported as top-level.
 */
internal object KotlinTopLevelClassParser {
    private const val PROPERTY_SOURCE = "org.springframework.test.context.TestPropertySource"
    private const val DIRTIES_CONTEXT = "org.springframework.test.annotation.DirtiesContext"

    private val CONSTRUCTOR_MODIFIERS = setOf("public", "internal", "protected", "private")

    /** Hard keywords that can only start the next declaration once a class header's expression is under way. */
    private val DECLARATION_KEYWORDS = setOf("class", "interface", "fun", "val", "var", "typealias")

    /** [superSimple] is the superclass the header names, without its package; interfaces are left out. */
    data class ParsedClass(
        val fileName: String,
        val simpleName: String,
        val fqn: String,
        val isAbstract: Boolean,
        val superSimple: String?,
        val hasTestPropertySource: Boolean,
        val hasDirtiesContext: Boolean,
    )

    private class SuperEntry(
        val name: String?,
        val isInvoked: Boolean,
        val isDelegated: Boolean,
        val end: Int,
    )

    private class FileState(
        val fileName: String,
    ) {
        var pkg = ""
        val propertySourceNames = mutableSetOf(PROPERTY_SOURCE, PROPERTY_SOURCE.substringAfterLast('.'))
        val dirtiesContextNames = mutableSetOf(DIRTIES_CONTEXT, DIRTIES_CONTEXT.substringAfterLast('.'))
        val modifiers = mutableSetOf<String>()
        var pendingPropertySource = false
        var pendingDirties = false
        val classes = mutableListOf<ParsedClass>()

        /** Forgets the annotations and modifiers read so far: they belonged to what has just been passed. */
        fun clearHeader() {
            modifiers.clear()
            pendingPropertySource = false
            pendingDirties = false
        }
    }

    fun parseTopLevelClasses(sourceRoot: File): List<ParsedClass> =
        sourceRoot
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> parseFile(file) }
            .toList()

    private fun parseFile(file: File): List<ParsedClass> {
        val code = KotlinSourceStripper.stripKotlinCode(file.readText())
        val state = FileState(file.name)
        var pos = 0
        while (pos < code.length) {
            pos = advanceTopLevel(code, pos, state)
        }
        return state.classes
    }

    private fun advanceTopLevel(
        code: String,
        pos: Int,
        state: FileState,
    ): Int {
        val ch = code[pos]
        return when {
            ch.isWhitespace() -> {
                pos + 1
            }

            ch == '@' -> {
                handleTopLevelAnnotation(code, pos, state)
            }

            ch == '(' -> {
                KotlinTokens.skipBalancedParens(code, pos)
            }

            ch == '{' -> {
                state.clearHeader()
                KotlinTokens.skipBalancedBraces(code, pos)
            }

            ch == '`' || KotlinTokens.isIdentStart(ch) -> {
                handleTopLevelIdent(code, pos, state)
            }

            else -> {
                state.clearHeader()
                pos + 1
            }
        }
    }

    private fun handleTopLevelAnnotation(
        code: String,
        pos: Int,
        state: FileState,
    ): Int {
        val annotation = KotlinTokens.readAnnotation(code, pos) ?: return pos + 1
        if (annotation.useSiteTarget != "file") {
            if (annotation.names.any { it in state.propertySourceNames }) state.pendingPropertySource = true
            if (annotation.names.any { it in state.dirtiesContextNames }) state.pendingDirties = true
        }
        return annotation.end
    }

    private fun handleTopLevelIdent(
        code: String,
        pos: Int,
        state: FileState,
    ): Int {
        val tok = KotlinTokens.readIdent(code, pos)
        val isWord = tok != null && !tok.isBackticked && !KotlinTokens.isMemberOrClassLiteral(code, pos)
        if (tok == null || !isWord) {
            state.clearHeader()
            return tok?.end ?: (pos + 1)
        }
        return when {
            tok.name == "class" -> {
                parseClass(code, tok.end, state)
            }

            tok.name in KotlinTokens.CLASS_MODIFIERS -> {
                state.modifiers += tok.name
                tok.end
            }

            else -> {
                state.clearHeader()
                handleOtherWord(code, tok, state)
            }
        }
    }

    private fun handleOtherWord(
        code: String,
        tok: KotlinTokens.IdentToken,
        state: FileState,
    ): Int =
        when (tok.name) {
            "package" -> {
                val declared = KotlinTokens.readQualifiedName(code, KotlinTokens.skipWhitespace(code, tok.end))
                if (declared != null) state.pkg = declared.first
                declared?.second ?: tok.end
            }

            "import" -> {
                val (qualified, alias, end) = KotlinTokens.parseImportAlias(code, tok.end)
                if (alias != null && qualified == PROPERTY_SOURCE) state.propertySourceNames += alias
                if (alias != null && qualified == DIRTIES_CONTEXT) state.dirtiesContextNames += alias
                end
            }

            else -> {
                tok.end
            }
        }

    private fun parseClass(
        code: String,
        afterClass: Int,
        state: FileState,
    ): Int {
        val nameTok = KotlinTokens.readIdent(code, KotlinTokens.skipWhitespace(code, afterClass))
        if (nameTok == null || "enum" in state.modifiers || "annotation" in state.modifiers) {
            state.clearHeader()
            return nameTok?.end ?: afterClass
        }
        val afterConstructor = skipPrimaryConstructor(code, KotlinTokens.skipOptionalAngles(code, nameTok.end))
        val supers = parseSuperEntries(code, afterConstructor)
        val headerEnd = skipWhereClause(code, supers.lastOrNull()?.end ?: afterConstructor)
        val bodyStart = KotlinTokens.skipWhitespace(code, headerEnd)
        val end = if (code.getOrNull(bodyStart) == '{') KotlinTokens.skipBalancedBraces(code, bodyStart) else headerEnd
        state.classes +=
            ParsedClass(
                fileName = state.fileName,
                simpleName = nameTok.name,
                fqn = if (state.pkg.isEmpty()) nameTok.name else "${state.pkg}.${nameTok.name}",
                isAbstract = "abstract" in state.modifiers || "sealed" in state.modifiers,
                superSimple = superclassOf(supers),
                hasTestPropertySource = state.pendingPropertySource,
                hasDirtiesContext = state.pendingDirties || isAnnotated(code, headerEnd, end, state.dirtiesContextNames),
            )
        state.clearHeader()
        return end
    }

    /** Whether any annotation in `code[from, to)` is one of [names]. */
    private fun isAnnotated(
        code: String,
        from: Int,
        to: Int,
        names: Set<String>,
    ): Boolean {
        var i = from
        var found = false
        while (i < to && !found) {
            val annotation = if (code[i] == '@') KotlinTokens.readAnnotation(code, i) else null
            found = annotation != null && annotation.names.any { it in names }
            i = annotation?.end ?: KotlinTokens.readIdent(code, i)?.end ?: (i + 1)
        }
        return found
    }

    /** The invoked entry; without one, a shared base a secondary constructor calls through `super(...)`. */
    private fun superclassOf(supers: List<SuperEntry>): String? {
        val invoked = supers.firstOrNull { it.isInvoked }
        val named = invoked ?: supers.firstOrNull { !it.isDelegated && it.name in BalancedTestForks.MULTI_CLASS_SHARED_BASES }
        return named?.name
    }

    private fun skipPrimaryConstructor(
        code: String,
        start: Int,
    ): Int {
        val direct = KotlinTokens.skipWhitespace(code, start)
        val open =
            if (code.getOrNull(direct) == '(') {
                direct
            } else {
                findConstructorKeywordEnd(code, direct)?.let { KotlinTokens.skipWhitespace(code, it) }
            }
        return if (open != null && code.getOrNull(open) == '(') KotlinTokens.skipBalancedParens(code, open) else start
    }

    /** Null when the annotations and modifiers after a bodyless class belong to the next declaration. */
    private fun findConstructorKeywordEnd(
        code: String,
        start: Int,
    ): Int? {
        var tok = KotlinTokens.readIdent(code, skipAnnotations(code, start))
        while (tok != null && !tok.isBackticked && tok.name in CONSTRUCTOR_MODIFIERS) {
            tok = KotlinTokens.readIdent(code, skipAnnotations(code, tok.end))
        }
        return tok?.takeIf { !it.isBackticked && it.name == "constructor" }?.end
    }

    /** Past any annotations, their arguments and the whitespace after them. */
    private fun skipAnnotations(
        code: String,
        start: Int,
    ): Int {
        var pos = KotlinTokens.skipWhitespace(code, start)
        while (code.getOrNull(pos) == '@') {
            val end = KotlinTokens.readAnnotation(code, pos)?.end ?: (pos + 1)
            val afterArgs = if (code.getOrNull(end) == '(') KotlinTokens.skipBalancedParens(code, end) else end
            pos = KotlinTokens.skipWhitespace(code, afterArgs)
        }
        return pos
    }

    private fun parseSuperEntries(
        code: String,
        start: Int,
    ): List<SuperEntry> {
        val entries = mutableListOf<SuperEntry>()
        var pos = KotlinTokens.skipWhitespace(code, start)
        if (code.getOrNull(pos) != ':') return entries
        do {
            val entry = parseSuperEntry(code, pos + 1)
            entries += entry
            pos = KotlinTokens.skipWhitespace(code, entry.end)
        } while (code.getOrNull(pos) == ',')
        return entries
    }

    private fun parseSuperEntry(
        code: String,
        start: Int,
    ): SuperEntry {
        val typeStart = skipAnnotations(code, start)
        val name = KotlinTokens.readQualifiedName(code, typeStart)
        val argsStart = KotlinTokens.skipWhitespace(code, KotlinTokens.skipOptionalAngles(code, name?.second ?: typeStart))
        val typeEnd = skipTypeAtom(code, typeStart)
        val tailEnd = skipTypeTail(code, typeEnd)
        // A function type (`(Int) -> Unit`) or a member of a generic type names no class this scan knows.
        val isPlainName = tailEnd == typeEnd
        val byTok = KotlinTokens.readIdent(code, KotlinTokens.skipWhitespace(code, tailEnd))
        val isDelegated = byTok != null && !byTok.isBackticked && byTok.name == "by"
        return SuperEntry(
            name = name?.first?.substringAfterLast('.')?.takeIf { isPlainName },
            isInvoked = isPlainName && name != null && code.getOrNull(argsStart) == '(',
            isDelegated = isDelegated,
            end = if (byTok != null && isDelegated) skipHeaderExpression(code, byTok.end, stopAtComma = true) else tailEnd,
        )
    }

    /** Past one `a.b.Name<...>(...)` or `(...)`. */
    private fun skipTypeAtom(
        code: String,
        start: Int,
    ): Int {
        val typeStart = skipAnnotations(code, start)
        val nameEnd = KotlinTokens.readQualifiedName(code, typeStart)?.second ?: typeStart
        val end = KotlinTokens.skipOptionalAngles(code, nameEnd)
        val open = KotlinTokens.skipWhitespace(code, end)
        return if (code.getOrNull(open) == '(') KotlinTokens.skipBalancedParens(code, open) else end
    }

    private fun skipTypeTail(
        code: String,
        start: Int,
    ): Int {
        var end = start
        var next = KotlinTokens.skipWhitespace(code, end)
        while (code.startsWith("->", next) || code.getOrNull(next) == '.') {
            end = skipTypeAtom(code, if (code[next] == '.') next + 1 else next + 2)
            next = KotlinTokens.skipWhitespace(code, end)
        }
        return end
    }

    private fun skipWhereClause(
        code: String,
        start: Int,
    ): Int {
        val tok = KotlinTokens.readIdent(code, KotlinTokens.skipWhitespace(code, start))
        val isWhere = tok != null && !tok.isBackticked && tok.name == "where"
        return if (tok != null && isWhere) skipHeaderExpression(code, tok.end, stopAtComma = false) else start
    }

    /** Past a `by` delegate or `where` constraints, up to the class body or, without one, the next declaration. */
    private fun skipHeaderExpression(
        code: String,
        start: Int,
        stopAtComma: Boolean,
    ): Int {
        val first = KotlinTokens.skipWhitespace(code, start)
        var end = first
        var next = first
        while (next < code.length && !endsHeaderExpression(code, next, isFirst = next == first, stopAtComma)) {
            end = skipExpressionToken(code, next)
            next = KotlinTokens.skipWhitespace(code, end)
        }
        return end
    }

    private fun endsHeaderExpression(
        code: String,
        pos: Int,
        isFirst: Boolean,
        stopAtComma: Boolean,
    ): Boolean {
        val ch = code[pos]
        val startsLine = !isFirst && isLineStart(code, pos)
        val tok = KotlinTokens.readIdent(code, pos)?.takeUnless { it.isBackticked || KotlinTokens.isMemberOrClassLiteral(code, pos) }
        return when {
            ch == '{' || ch == '}' || ch == ';' -> true
            ch == ',' -> stopAtComma
            ch == '@' -> startsLine
            tok == null -> false
            tok.name in DECLARATION_KEYWORDS || tok.name == "where" -> true
            else -> startsLine && (tok.name in KotlinTokens.MEMBER_MODIFIERS || isNamedObject(code, tok))
        }
    }

    private fun isLineStart(
        code: String,
        pos: Int,
    ): Boolean {
        var back = pos - 1
        while (back >= 0 && code[back] != '\n' && code[back].isWhitespace()) back--
        return code.getOrNull(back) == '\n'
    }

    private fun isNamedObject(
        code: String,
        tok: KotlinTokens.IdentToken,
    ): Boolean = tok.name == "object" && KotlinTokens.readIdent(code, KotlinTokens.skipWhitespace(code, tok.end)) != null

    private fun skipExpressionToken(
        code: String,
        pos: Int,
    ): Int {
        val tok = KotlinTokens.readIdent(code, pos)
        return when {
            tok != null && !tok.isBackticked && tok.name == "object" -> skipObjectExpression(code, tok.end)
            tok != null -> tok.end
            code[pos] == '(' -> KotlinTokens.skipBalancedParens(code, pos)
            code[pos] == '[' -> KotlinTokens.skipBalancedBrackets(code, pos)
            code[pos] == '<' -> KotlinTokens.skipOptionalAngles(code, pos)
            else -> pos + 1
        }
    }

    private fun skipObjectExpression(
        code: String,
        afterObject: Int,
    ): Int {
        val headerEnd = parseSuperEntries(code, afterObject).lastOrNull()?.end ?: afterObject
        val body = KotlinTokens.skipWhitespace(code, headerEnd)
        return if (code.getOrNull(body) == '{') KotlinTokens.skipBalancedBraces(code, body) else headerEnd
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
                writeGroupMap(path, out, named, groups)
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
    path: String,
    out: File,
    named: List<String>,
    groups: Map<String, BalancedTestForks.GroupMember>,
) {
    val missing = named.filter { it !in groups }
    if (missing.isNotEmpty()) {
        throw GradleException("$path: missing source-derived group-map row(s) for $missing")
    }
    val groupLines =
        named.joinToString("\n") { fqn ->
            val member = groups.getValue(fqn)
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
