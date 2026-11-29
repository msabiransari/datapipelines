package co.datapipelines.mcp

import java.io.File

/**
 * The source reader behind [DashboardErrorReferenceCoverageTest]'s backward scan (#1127 r2): it
 * computes, from the producers' own call sites, which catalogued error codes a set of Kotlin
 * files can raise. Repo-tree text, never the classpath — the producers live in modules this
 * module's tests cannot load.
 *
 * What one file contributes (comments stripped first, string contents kept):
 * - a qualified reference to a catalog constant (`AuthErrorCodes.API_KEY_MISSING`,
 *   `PipelineErrorCodes.Execution.TIMEOUT`, `DashboardErrorCodes.REFRESH_SATURATED`, with or
 *   without its package) — a reference whose root is a catalog object but whose constant does not
 *   exist is recorded in [unresolved], never dropped;
 * - a string literal whose value is a catalogued code (an audit event name is not one);
 * - a construction `XException(` of an exception class whose super call passes a catalog
 *   constant first (`class ApiKeyMissingException : AuthException(AuthErrorCodes.API_KEY_MISSING`);
 * - a call of a code-making helper: `ApiErrors.<fn>(` resolves to the codes in that function's
 *   body, `ArtifactFamily.<ENTRY>.<fn>(` to the enum entry's `<x>Code =` argument the function
 *   reads. A helper that resolves to nothing is recorded in [unresolved].
 *
 * What it cannot see: a code computed at run time from data (a script's or driver's own code), a
 * code passed through a variable from another file, a class declared in a file of another name
 * (the collaborator walk indexes files by name), and which METHOD of a collaborator a caller
 * reaches — a traced file contributes every code it names. Those limits are why the test's
 * cannot-reach list carries a reason per code.
 */
internal class ProducerCodeScan(
    private val root: File,
) {
    /** Qualified constant name (object path + name) to its value, for every catalog object. */
    val dictionary: Map<String, String> = CATALOGS.flatMap { constants(File(root, it)).entries }.associate { it.key to it.value }

    /** Every catalogued code value. */
    val catalogValues: Set<String> = dictionary.values.toSet()

    private val catalogRoots: Set<String> = dictionary.keys.map { it.substringBefore('.') }.toSet()

    /** References and helper calls that did not resolve — must stay empty (a typo or a renamed helper). */
    val unresolved: MutableList<String> = mutableListOf()

    /** Every main Kotlin source of every module, by file name without `.kt`. */
    val sourcesByName: Map<String, List<File>> =
        File(root, "modules")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" && "/src/main/kotlin/" in it.invariantSeparatorsPath }
            .groupBy { it.nameWithoutExtension }

    /** Exception class name to the code its super call passes first. */
    val exceptionCodes: Map<String, String> =
        sourcesByName.values
            .flatten()
            .flatMap { file ->
                EXCEPTION_CLASS.findAll(code(file)).mapNotNull { m -> resolve(m.groupValues[2])?.let { m.groupValues[1] to it } }
            }.toMap()

    private val apiErrors: String by lazy { code(File(root, API_ERRORS)) }
    private val artifactHttp: String by lazy { code(File(root, ARTIFACT_HTTP)) }

    /** The codes [file] raises, each with how it was found (for the failure message). */
    fun codesOf(file: File): Map<String, Set<String>> {
        val text = code(file)
        val where = file.nameWithoutExtension
        val found = mutableMapOf<String, MutableSet<String>>()

        fun add(
            value: String,
            via: String,
        ) = found.getOrPut(value) { mutableSetOf() }.add(via)
        for (m in QUALIFIED.findAll(text)) {
            val ref = m.groupValues[1]
            val value = resolve(ref)
            if (value != null) {
                add(value, where)
            } else if (ref.substringBefore('.') in catalogRoots) {
                unresolved += "$where: $ref"
            }
        }
        CODE_LITERAL
            .findAll(text)
            .map { it.groupValues[1] }
            .filter { it in catalogValues }
            .forEach { add(it, where) }
        for (m in CONSTRUCTION.findAll(text)) exceptionCodes[m.groupValues[1]]?.let { add(it, "$where: ${m.groupValues[1]}") }
        for (m in API_ERRORS_CALL.findAll(text)) {
            val codes = apiErrorsCodes(m.groupValues[1])
            if (codes.isEmpty()) unresolved += "$where: ApiErrors.${m.groupValues[1]}"
            codes.forEach { add(it, "$where -> ApiErrors.${m.groupValues[1]}") }
        }
        for (m in ARTIFACT_CALL.findAll(text)) {
            val codes = artifactCodes(m.groupValues[1], m.groupValues[2])
            if (codes.isEmpty()) unresolved += "$where: ${m.value}"
            codes.forEach { add(it, "$where -> ${m.value}") }
        }
        return found
    }

    /** The type names [file] mentions that name a main source file (the collaborator walk's edges). */
    fun referencedSources(file: File): Set<String> =
        TYPE_NAME
            .findAll(code(file))
            .map { it.value }
            .filter { it in sourcesByName && it != file.nameWithoutExtension }
            .toSet()

    private fun resolve(ref: String): String? {
        if (ref.startsWith("\"")) return ref.trim('"').takeIf { it in catalogValues }
        val parts = ref.split('.')
        return parts.indices.firstNotNullOfOrNull { dictionary[parts.drop(it).joinToString(".")] }
    }

    private fun bodyOf(
        text: String,
        fn: String,
    ): String? =
        Regex("""\bfun $fn\((.*?)(?=\n {4}(?:(?:private|internal|override) )*(?:fun |val |@)|\z)""", RegexOption.DOT_MATCHES_ALL)
            .find(text)
            ?.value

    private fun apiErrorsCodes(fn: String): Set<String> {
        val body = bodyOf(apiErrors, fn) ?: return emptySet()
        return QUALIFIED.findAll(body).mapNotNull { resolve(it.groupValues[1]) }.toSet()
    }

    private fun artifactCodes(
        entry: String,
        fn: String,
    ): Set<String> {
        val body = bodyOf(artifactHttp, fn) ?: return emptySet()
        val args =
            Regex("""\b$entry\((.*?)\n {4}\),""", RegexOption.DOT_MATCHES_ALL).find(artifactHttp)?.groupValues?.get(1) ?: return emptySet()
        return Regex("""\b(\w+Code)\b""")
            .findAll(body)
            .mapNotNull { p ->
                Regex("""\b${p.groupValues[1]}\s*=\s*([\w.]+)""")
                    .find(args)
                    ?.groupValues
                    ?.get(1)
                    ?.let(::resolve)
            }.toSet()
    }

    /** `const val`s of the `*ErrorCodes` objects (and the objects nested in them) whose value is a code. */
    private fun constants(file: File): Map<String, String> {
        val out = linkedMapOf<String, String>()
        val stack = ArrayDeque<Pair<String, Int>>()
        var depth = 0
        for (line in code(file).lines()) {
            OBJECT.find(line)?.let { m ->
                if (stack.isNotEmpty() || m.groupValues[1].endsWith("ErrorCodes")) stack.addLast(m.groupValues[1] to depth)
            }
            CONST.find(line)?.let { m ->
                if (stack.isNotEmpty() && CODE_VALUE.matches(m.groupValues[2])) {
                    out[(stack.map { it.first } + m.groupValues[1]).joinToString(".")] = m.groupValues[2]
                }
            }
            val bare = line.replace(STRING, "\"\"")
            depth += bare.count { it == '{' } - bare.count { it == '}' }
            while (stack.isNotEmpty() && depth <= stack.last().second) stack.removeLast()
        }
        return out
    }

    companion object {
        val CATALOGS: List<String> =
            listOf(
                "modules/pipeline-contract/src/main/kotlin/co/datapipelines/pipeline/PipelineErrorCodes.kt",
                "modules/visualization/src/main/kotlin/co/datapipelines/visualization/DashboardErrorCodes.kt",
                "modules/visualization/src/main/kotlin/co/datapipelines/visualization/VisualizationErrorCodes.kt",
                "modules/parameters/src/main/kotlin/co/datapipelines/parameters/ParameterErrorCodes.kt",
                "modules/auth/src/main/kotlin/co/datapipelines/auth/AuthErrors.kt",
                "modules/auth/src/main/kotlin/co/datapipelines/auth/WorkspaceErrors.kt",
            )
        const val API_ERRORS: String = "modules/web/src/main/kotlin/co/datapipelines/web/api/ApiErrors.kt"
        const val ARTIFACT_HTTP: String = "modules/web/src/main/kotlin/co/datapipelines/web/visualizations/ArtifactHttp.kt"

        private val QUALIFIED = Regex("""\b([A-Z][A-Za-z0-9]*(?:\.[A-Z][A-Za-z0-9_]*)*\.[A-Z][A-Z0-9_]+)\b""")
        private val CODE_LITERAL = Regex("\"([a-z0-9_]+(?:\\.[a-z0-9_]+)+)\"")
        private val CODE_VALUE = Regex("[a-z0-9_]+(?:\\.[a-z0-9_]+)+")
        private val CONSTRUCTION = Regex("""\b(\w+Exception)\(""")
        private val API_ERRORS_CALL = Regex("""\bApiErrors\.(\w+)\(""")
        private val ARTIFACT_CALL = Regex("""\bArtifactFamily\.([A-Z_]+)\.(\w+)\(""")
        private val TYPE_NAME = Regex("""\b[A-Z][A-Za-z0-9]+\b""")
        private val OBJECT = Regex("""^\s*(?:internal |private )?object (\w+)""")
        private val CONST = Regex("""^\s*(?:internal |private )?const val (\w+)\s*=\s*"([^"]*)"""")
        private val STRING = Regex("\"(?:\\\\.|[^\"\\\\])*\"")

        /** `class X…(…) : SomeException(<code>,` — the span may not cross another `class` keyword. */
        private val EXCEPTION_CLASS =
            Regex(
                """class\s+(\w+Exception)\b(?:(?!\bclass\b)[^{}]){0,600}?:\s*\w+Exception\(\s*(?:code\s*=\s*)?""" +
                    """([A-Z][\w.]*[A-Z0-9_]|"[a-z0-9_.]+")\s*[,)]""",
            )

        /** The source with every comment removed (block comments nest in Kotlin) and string contents kept. */
        fun code(file: File): String = stripComments(file.readText())

        /**
         * One pass over the text: a block comment (nesting) or a line comment is dropped, keeping its
         * newlines; a string — plain, raw or a char literal — is copied whole, so a comment marker
         * inside one is text, and a quote inside a raw string does not end it.
         */
        @Suppress("NestedBlockDepth") // one scanner loop whose single when IS the lexer — splitting it would hide the order
        fun stripComments(src: String): String {
            val out = StringBuilder(src.length)
            var i = 0
            while (i < src.length) {
                i =
                    when {
                        src.startsWith("/*", i) -> skipBlock(src, i, out)
                        src.startsWith("//", i) -> src.indexOf('\n', i).let { if (it < 0) src.length else it }
                        src.startsWith(RAW_QUOTE, i) -> copyUntil(src, i, rawEnd(src, i), out)
                        src[i] == '"' || src[i] == '\'' -> copyUntil(src, i, closingQuote(src, i), out)
                        else -> copyUntil(src, i, i + 1, out)
                    }
            }
            return out.toString()
        }

        private const val RAW_QUOTE = "\"\"\""

        private fun rawEnd(
            src: String,
            open: Int,
        ): Int = src.indexOf(RAW_QUOTE, open + RAW_QUOTE.length).let { if (it < 0) src.length else it + RAW_QUOTE.length }

        private fun copyUntil(
            src: String,
            from: Int,
            to: Int,
            out: StringBuilder,
        ): Int {
            out.append(src, from, to)
            return to
        }

        private fun closingQuote(
            src: String,
            open: Int,
        ): Int {
            var j = open + 1
            while (j < src.length && src[j] != src[open] && src[j] != '\n') j += if (src[j] == '\\') 2 else 1
            return minOf(j + 1, src.length)
        }

        private fun skipBlock(
            src: String,
            open: Int,
            out: StringBuilder,
        ): Int {
            var depth = 0
            var j = open
            while (j < src.length) {
                val opens = src.startsWith("/*", j)
                val closes = !opens && src.startsWith("*/", j)
                if (opens) depth++
                if (closes) depth--
                if (closes && depth == 0) return j + 2
                if (!opens && !closes && src[j] == '\n') out.append('\n')
                j += if (opens || closes) 2 else 1
            }
            return j
        }
    }
}
