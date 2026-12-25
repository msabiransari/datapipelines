package co.datapipelines.config

/**
 * Source policy that stood behind the Spring advisory exemptions of `osv-scanner.toml` (#461), kept after #834 retired
 * them with Spring Framework 7. Scan every main source/resource and lockfile,
 * not today's sender filenames. SSE sources cannot mix view types with emitters; sends must build
 * an event inline, with Jackson-serialized JSON or a constant comment. An opaque builder/helper
 * requires review rather than silently inheriting the exemption. This is a conservative lexical
 * audit, not whole-program data-flow analysis. Import aliases and qualified type names are covered.
 *
 * WebFlux: every product lock file refuses any WebFlux row, in any version. One lock file is the exception, the Kotlin
 * example relay's own ([EXAMPLE_LOCKFILE], owner ruling 2026-12-02, #1125): it may lock
 * `org.springframework:spring-webflux` at [WEBFLUX_FLOOR] or later (three plain numbers), the line both advisories are
 * fixed in, and Spring Boot's own WebFlux modules beside such a row. Any other WebFlux row there is refused, and so is a
 * spring-webflux below the floor, a pre-release, or a two-number version.
 */
internal object SpringAdvisoryPolicy {
    private val XSLT = Regex("""(?i)\b(?:XsltView(?:Resolver)?|XSLT)\b|<\s*xsl:(?:stylesheet|transform)\b|\btext/xsl\b""")
    private val VIEW = Regex("""\b(?:ModelAndView|FragmentsRendering)\b""")
    private val WEBFLUX = Regex("""(?mi)^\s*[^:#\s]+:[^:\s=]*webflux[^:\s=]*:""")
    private val ALIAS = Regex("""\btypealias\s+(\w+)\s*=\s*(?:[\w]+\.)*(\w+)""")
    private val IMPORT_ALIAS = Regex("""\bimport\s+(?:[\w]+\.)*(SseEmitter|ResponseBodyEmitter)\s+as\s+(\w+)""")
    private val CONSTANT = Regex("""(?:[\w]+\.)*[A-Z][A-Z_0-9]*""")
    private val JSON = Regex("""(?:org\.springframework\.http\.)?MediaType\.APPLICATION_JSON""")
    private val SERIALIZE = Regex("""[\w.]+\.writeValueAsString\s*\(""")
    private val FIELD_ERROR_ACCESSOR = Regex("""(?i)\b(?:getFieldErrors?|fieldErrors?)\b""")

    // codeOnly masks comments to whitespace. Kotlin name components can also be backtick-quoted.
    private const val QUALIFIED_NAME_SEPARATOR = """`?\s*\.\s*`?"""
    private val ESCAPED_ERRORS_TYPE =
        Regex(
            """\b(?:EscapedErrors|BindStatus)\b|""" +
                """\borg${QUALIFIED_NAME_SEPARATOR}springframework${QUALIFIED_NAME_SEPARATOR}web$QUALIFIED_NAME_SEPARATOR""" +
                """(?:servlet${QUALIFIED_NAME_SEPARATOR}support|""" +
                """reactive${QUALIFIED_NAME_SEPARATOR}result${QUALIFIED_NAME_SEPARATOR}view)$QUALIFIED_NAME_SEPARATOR""" +
                """(?:RequestContext\b|\*)""",
        )
    private val FIELD_ERROR_TAG =
        Regex(
            """(?i)\b(?:data-)?th[:-](?:errors|errorclass|field|object)\b|#fields\.|""" +
                """\bspring:(?:bind|hasBindErrors|nestedPath)\b|\bform:errors\b|<@spring\.""",
        )
    private val TEMPLATE_ATTRIBUTE = Regex("""(?i)(?<![\w:-])(?:th:|data-th-)[a-z-]+\s*=""")
    private const val FIELD_ERROR_INVALIDATES = "invalidates the GHSA-549f-4rpc-3rw9 exemption (#834)"

    /**
     * GHSA-549f-4rpc-3rw9 needs an `Errors` obtained with HTML escaping and its no-argument field-error accessors. In
     * `.kt` and `.java` code (comments and literals masked) the two accessors are refused by name in any letter case, as
     * a call, a Kotlin property, a reference or the `FieldError` type itself, and so are the types that hand out an
     * escaped `Errors`. In every main source and resource the field-error and form-binding tags of Thymeleaf, JSP and
     * FreeMarker are refused. A product identifier that merely shares a name is reported too: review it, never widen the
     * exemption silently.
     */
    fun fieldErrorAudit(files: List<AdvisorySource>): FieldErrorAudit {
        val violations = mutableListOf<String>()
        var code = 0
        var templates = 0
        files.forEach { file ->
            if (file.path.endsWith(".kt") || file.path.endsWith(".java")) {
                code++
                val masked = codeOnly(file.text)
                FIELD_ERROR_ACCESSOR.findAll(masked).forEach {
                    violations += "${file.path}:${line(masked, it.range.first)}: field-error accessor $FIELD_ERROR_INVALIDATES"
                }
                ESCAPED_ERRORS_TYPE.findAll(masked).forEach {
                    violations += "${file.path}:${line(masked, it.range.first)}: escaped Errors type $FIELD_ERROR_INVALIDATES"
                }
            }
            if (TEMPLATE_ATTRIBUTE.containsMatchIn(file.text)) templates++
            FIELD_ERROR_TAG.findAll(file.text).forEach {
                violations += "${file.path}:${line(file.text, it.range.first)}: field-error or form-binding tag $FIELD_ERROR_INVALIDATES"
            }
        }
        return FieldErrorAudit(code, templates, violations.distinct())
    }

    fun xsltViolations(files: List<AdvisorySource>): List<String> =
        files.flatMap { file ->
            val extension = file.path.substringAfterLast('.').lowercase()
            if (extension in setOf("xsl", "xslt")) {
                listOf("${file.path}: XSLT resource invalidates #461")
            } else {
                XSLT
                    .findAll(file.text)
                    .map { "${file.path}:${line(file.text, it.range.first)}: XSLT invalidates #461" }
                    .distinct()
                    .toList()
            }
        }

    /** The one lock file that may lock WebFlux, compared as the exact repository-relative path. */
    const val EXAMPLE_LOCKFILE = "examples/dashboard-relay-spring/gradle.lockfile"

    /** The first Spring Framework line in which both WebFlux advisories are fixed. */
    const val WEBFLUX_FLOOR = "7.0.9"

    private const val INVALIDATES = "WebFlux invalidates #461"

    fun webfluxViolations(files: List<AdvisorySource>): List<String> =
        files.flatMap { file ->
            val rows = WEBFLUX.findAll(file.text).map { line(file.text, it.range.first) to rowAt(file.text, it.range.first) }.toList()
            if (file.path != EXAMPLE_LOCKFILE) {
                rows.map { (at, _) -> "${file.path}:$at: WebFlux invalidates #461" }
            } else {
                val admitted = rows.any { (_, row) -> admittedFramework(row) }
                rows.mapNotNull { (at, row) -> exampleViolation(file.path, at, row, admitted) }
            }
        }

    /** Whether [files] holds the example's lock file with an admitted spring-webflux row: the allowance's reason to exist. */
    fun exampleLocksAdmittedWebflux(files: List<AdvisorySource>): Boolean =
        files.any { file -> file.path == EXAMPLE_LOCKFILE && file.text.lines().any { admittedFramework(it.trim()) } }

    private fun exampleViolation(
        path: String,
        at: Int,
        row: String,
        admitted: Boolean,
    ): String? {
        val coordinate = row.substringBefore('=').split(':')
        val group = coordinate.getOrNull(0)
        val artifact = coordinate.getOrNull(1).orEmpty()
        val framework = group == "org.springframework" && artifact == "spring-webflux"
        val bootModule = group == "org.springframework.boot" && "webflux" in artifact
        val floor = "$WEBFLUX_FLOOR or later"
        return when {
            framework && admittedFramework(row) -> null
            framework -> "$path:$at: spring-webflux ${coordinate.getOrNull(2)} is not $floor in three plain numbers; $INVALIDATES"
            bootModule && admitted -> null
            bootModule -> "$path:$at: $artifact without an admitted spring-webflux row ($floor); $INVALIDATES"
            else -> "$path:$at: $INVALIDATES"
        }
    }

    /** `org.springframework:spring-webflux:V=…` with V three plain numbers at [WEBFLUX_FLOOR] or later, compared as numbers. */
    private fun admittedFramework(row: String): Boolean {
        val coordinate = row.substringBefore('=').split(':')
        if (coordinate.size != 3 || coordinate[0] != "org.springframework" || coordinate[1] != "spring-webflux") return false
        val version = coordinate[2]
        if (!PLAIN_VERSION.matches(version)) return false
        val parts = version.split('.').map { it.toBigInteger() }
        val floor = WEBFLUX_FLOOR.split('.').map { it.toBigInteger() }
        val first = parts.zip(floor).firstOrNull { (a, b) -> a != b } ?: return true
        return first.first > first.second
    }

    private fun rowAt(
        text: String,
        offset: Int,
    ): String =
        text
            .substring(offset)
            .lineSequence()
            .first()
            .trim()

    private val PLAIN_VERSION = Regex("""^\d+\.\d+\.\d+$""")

    fun sseAudit(files: List<AdvisorySource>): SseSourceAudit {
        val types = emitterTypes(files)
        val type = Regex("\\b(?:${types.joinToString("|") { Regex.escape(it) }})\\b")
        val event = Regex("(?:[\\w]+\\.)*(?:${types.joinToString("|") { Regex.escape(it) }})\\s*\\.\\s*event\\s*\\(\\s*\\)")
        val violations = mutableListOf<String>()
        var sends = 0
        var data = 0
        files.filter { it.path.endsWith(".kt") || it.path.endsWith(".java") }.forEach { file ->
            val code = codeOnly(file.text)
            if (!type.containsMatchIn(code)) return@forEach
            VIEW.findAll(code).forEach {
                violations += "${file.path}:${line(code, it.range.first)}: view type in SSE source invalidates #461"
            }
            calls(code, "send").forEach { call ->
                sends++
                val body = call.arguments.singleOrNull().orEmpty()
                val payloads = calls(body, "data")
                data += payloads.size
                val comments = calls(body, "comment")
                val json = payloads.size == 1 && comments.isEmpty() && serializedJson(payloads.single().arguments)
                val comment =
                    payloads.isEmpty() && comments.size == 1 &&
                        comments
                            .single()
                            .arguments
                            .singleOrNull()
                            ?.matches(CONSTANT) == true
                if (!inlineEvent(body, event) || (!json && !comment)) {
                    violations += "${file.path}:${line(code, call.start)}: SSE send must carry serialized JSON or a constant comment (#461)"
                }
            }
        }
        return SseSourceAudit(sends, data, violations)
    }

    private fun serializedJson(arguments: List<String>): Boolean {
        if (arguments.size != 2 || !arguments[1].matches(JSON)) return false
        val value = arguments[0]
        val serializer = SERIALIZE.find(value) ?: return false
        return serializer.range.first == 0 && closingParen(value, serializer.range.last) == value.lastIndex
    }

    private fun emitterTypes(files: List<AdvisorySource>): Set<String> {
        val types = mutableSetOf("SseEmitter", "ResponseBodyEmitter")
        val sources = files.filter { it.path.endsWith(".kt") || it.path.endsWith(".java") }.map { codeOnly(it.text) }
        sources.flatMap { IMPORT_ALIAS.findAll(it).toList() }.forEach { types += it.groupValues[2] }
        val aliases = sources.flatMap { ALIAS.findAll(it).toList() }
        do {
            val before = types.size
            aliases.filter { it.groupValues[2] in types }.forEach { types += it.groupValues[1] }
        } while (types.size != before)
        return types
    }

    private fun inlineEvent(
        body: String,
        event: Regex,
    ): Boolean {
        val start = event.find(body)?.takeIf { it.range.first == 0 } ?: return false
        var cursor = start.range.last + 1
        val member = Regex("""\s*\.\s*(?:name|id|data|comment|reconnectTime)\s*\(""")
        while (body.substring(cursor).isNotBlank()) {
            val next = member.find(body, cursor)?.takeIf { it.range.first == cursor } ?: return false
            cursor = closingParen(body, next.range.last) + 1
        }
        return true
    }

    private fun calls(
        code: String,
        name: String,
    ): List<SourceCall> =
        Regex("\\.\\s*$name\\s*\\(")
            .findAll(code)
            .mapNotNull { match ->
                if (Regex("""\bfun\s+$""").containsMatchIn(code.substring(0, match.range.first))) return@mapNotNull null
                val open = match.range.last
                val close = closingParen(code, open)
                SourceCall(match.range.first, arguments(code.substring(open + 1, close)))
            }.toList()

    private fun closingParen(
        code: String,
        open: Int,
    ): Int {
        var depth = 1
        var cursor = open + 1
        while (cursor < code.length) {
            when (code[cursor]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return cursor
            }
            cursor++
        }
        error("Unclosed source call at $open")
    }

    private fun arguments(body: String): List<String> {
        var depth = 0
        var start = 0
        val result = mutableListOf<String>()
        body.forEachIndexed { index, char ->
            when (char) {
                '(', '[', '{' -> {
                    depth++
                }

                ')', ']', '}' -> {
                    depth--
                }

                ',' -> {
                    if (depth == 0) {
                        result += body.substring(start, index).trim()
                        start = index + 1
                    }
                }
            }
        }
        body
            .substring(start)
            .trim()
            .takeIf { it.isNotEmpty() }
            ?.let { result += it }
        return result
    }

    /** The house source-audit lexer: mask comments and literals, retaining offsets and newlines. */
    private fun codeOnly(source: String): String {
        val code = source.toCharArray()
        val starts = Regex("//|/\\*|\"\"\"|\"|'")
        var cursor = 0
        while (cursor < source.length) {
            val match = starts.find(source, cursor) ?: break
            val start = match.range.first
            val end = tokenEnd(source, start, match.value)
            for (index in start until end) if (code[index] != '\n') code[index] = ' '
            if (!match.value.startsWith('/')) code[start] = '_'
            cursor = end
        }
        return String(code)
    }

    private fun tokenEnd(
        source: String,
        start: Int,
        token: String,
    ): Int =
        when (token) {
            "//" -> {
                source.indexOf('\n', start).takeIf { it >= 0 } ?: source.length
            }

            "/*" -> {
                var depth = 1
                var cursor = start + token.length
                val delimiters = Regex("/\\*|\\*/")
                while (depth > 0) {
                    val next = delimiters.find(source, cursor) ?: error("Unclosed source comment")
                    depth += if (next.value == "/*") 1 else -1
                    cursor = next.range.last + 1
                }
                cursor
            }

            "\"\"\"" -> {
                source.indexOf(token, start + token.length).takeIf { it >= 0 }?.plus(token.length) ?: source.length
            }

            else -> {
                var cursor = start + 1
                while (cursor < source.length && source[cursor].toString() != token) {
                    cursor += if (source[cursor] == '\\') 2 else 1
                }
                (cursor + 1).coerceAtMost(source.length)
            }
        }

    private fun line(
        text: String,
        offset: Int,
    ): Int = text.take(offset).count { it == '\n' } + 1

    private data class SourceCall(
        val start: Int,
        val arguments: List<String>,
    )
}

internal data class AdvisorySource(
    val path: String,
    val text: String,
)

internal data class FieldErrorAudit(
    val code: Int,
    val templates: Int,
    val violations: List<String>,
)

internal data class SseSourceAudit(
    val sends: Int,
    val data: Int,
    val violations: List<String>,
)
