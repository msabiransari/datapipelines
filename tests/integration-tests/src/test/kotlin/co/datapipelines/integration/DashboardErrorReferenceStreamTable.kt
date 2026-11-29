package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode

/**
 * The stream table of the dashboard error reference (record E3), read as DATA — the companion of
 * [DashboardErrorReferenceE2eTest], which observes the frames on a running instance and hands them
 * here. The table is found by its header (`frame`, `payload`, `codes it can carry`, `closed?`,
 * `fixed reason message`), and every cell is held against the frames its row describes: a
 * `source_failed` row describes every `source_failed` frame; a row whose frame cell names a state
 * (`` `visualization_status` `error` ``) only the frames in that state.
 *
 * The grammar the reference uses, and nothing else:
 * - **payload** — one backticked member per span: `name`, `name?` (seen present AND seen absent;
 *   a JSON `null` counts as absent), `name{a, b?}` (an object and its members), `name: A | B`
 *   (every value observed, and no other value on the wire), and `<x>{…}` for an object whose
 *   keys are data (each value is held against the braces). Members are compared both ways.
 * - **codes** — the backticked whole codes of the cell, grouped by `stage` `` `x` ``: markers when the
 *   row gives stages. Each is observed in that frame (at that stage), or declared.
 * - **closed?** — `OPEN …`, `closed`, or `<stages> OPEN, <stages> closed`. In a closed set, an
 *   observed code the cell does not list fails.
 * - **sentences** — the `"…"` quotations of the cell, grouped by stage the same way; a
 *   single-word `<placeholder>` matches any text. Every reason message on the wire matches a
 *   variant of its stage, and every variant is observed or declared.
 * - a `(not provoked: <reason>)` right after a member, a code or a quotation declares it: a code
 *   or quotation the walk cannot stage, a member's absent half (`name?`) or its presence. A
 *   declared item the walk DID observe fails as stale.
 * - a `(not provoked every run: <reason>)` right after a code marks a code whose frame the walk's
 *   provocation produces only when a race goes one way (the reason names the race): it is counted
 *   apart, as raced, and neither its presence nor its absence fails a run.
 * - **variants** — a payload member named by more than one span: each span is one variant, written
 *   `name{<key>{d: v, a, b{c}}}`, whose wildcard object names exactly one member with exactly one
 *   value (`d: v`, the discriminator; the same member in every variant, a different value in each)
 *   and no `?` anywhere. Every value of `name` on the wire is held, ALONE, against the variant its
 *   discriminator names, both ways: a member the variant does not name fails, a member it names and
 *   the value lacks fails. Each variant is observed or declared (a declaration follows its span); a
 *   discriminator value no variant names fails. The `refresh_completed` row writes its targets so:
 *   one span per outcome.
 *
 * Beyond the cells, [compare] asks [DashboardErrorReferenceTerminalTargets] two things the rows alone
 * cannot: every observed frame of E3's three failure classes is described by some row, and an error
 * target's stage and code are those of the status frame of the same refresh and target.
 */
internal object DashboardErrorReferenceStreamTable {
    private val HEADER = listOf("frame", "payload", "codes it can carry", "closed?", "fixed reason message")
    private val CODE = Regex("[a-z0-9_]+(?:\\.[a-z0-9_]+)+")
    private val PLACEHOLDER = Regex("<[A-Za-z_]+>")
    private const val DECLARATION = "(not provoked:"
    private const val RACED = "(not provoked every run:"

    /** A member the payload cell names. */
    data class Member(
        val name: String,
        val optional: Boolean,
        val children: List<Member>?,
        val values: List<String>?,
        val declared: String? = null,
        val variants: List<Member>? = null,
    ) {
        val wildcard: Boolean get() = name.startsWith("<")

        /** A variant span's wildcard object (`name{<key>{…}}`), or null for a span of another form. */
        val variantObject: Member? get() = children?.singleOrNull()?.takeIf { it.wildcard }

        /** A variant span's discriminator: the one member of its wildcard object that names exactly one value. */
        val discriminator: Member? get() = variantObject?.children?.singleOrNull { it.values?.size == 1 }
    }

    /** A code or quotation of a cell, with the reason when the reference declares it not provoked. */
    data class Item(
        val text: String,
        val declared: String?,
        val raced: Boolean = false,
    )

    /** One row of the stream table; a null stage key holds the items of a row that names no stages. */
    data class Row(
        val at: Int,
        val frame: String,
        val state: String?,
        val payload: List<Member>,
        val codes: Map<String?, List<Item>>,
        val closed: Map<String?, Boolean>,
        val sentences: Map<String?, List<Item>>,
    ) {
        fun label(): String = "line $at: $frame" + (state?.let { " $it" } ?: "")

        fun describes(frame: Observed): Boolean = frame.event == this.frame && (state == null || frame.data.path("state").asText() == state)
    }

    /** A frame the walk observed, with the provocation that produced it. */
    data class Observed(
        val where: String,
        val event: String,
        val data: JsonNode,
    )

    /** What the comparison found: the failures, and the counts the walk prints. */
    class Report {
        val failures = mutableListOf<String>()
        var items = 0
        var observed = 0
        var declared = 0
        var raced = 0

        /** Values held against a variant, by `name discriminator value` — terminal targets per outcome. */
        val variants = linkedMapOf<String, Int>()

        /** Error targets whose stage and code equal their status frame's, in the same refresh. */
        var matched = 0

        /** Status-frame errors the engine's abort rule turned into an `abort` target (the refresh ended ABORTED). */
        var normalized = 0

        fun item(
            seen: Boolean,
            declaration: String?,
            what: String,
            race: Boolean = false,
        ) {
            items++
            when {
                race -> {
                    raced++
                }

                seen && declaration != null -> {
                    failures +=
                        "$what is declared not provoked (${declaration.take(80)}…), yet the walk observed it"
                }

                seen -> {
                    observed++
                }

                declaration != null -> {
                    declared++
                }

                else -> {
                    failures += "$what is in the cell and the walk never observed it"
                }
            }
        }
    }

    // ------------------------------------------------------------------ parsing

    /** The rows under the stream table's header; the header with no rows fails — never a pass on nothing. */
    fun parse(
        reference: String,
        cells: (String) -> List<String>,
    ): List<Row> {
        val lines = reference.lines()
        val header = lines.indexOfFirst { it.startsWith("|") && cells(it) == HEADER }
        require(header >= 0) { "the reference has no stream table (header $HEADER)" }
        val rows =
            lines
                .drop(header + 1)
                .takeWhile { it.startsWith("|") }
                .withIndex()
                .filterNot { (_, line) -> cells(line).all { it.matches(Regex("-+")) } }
                .map { (i, line) -> row(header + 2 + i, cells(line)) }
        require(rows.isNotEmpty()) { "the stream table (line ${header + 1}) has a header and no rows" }
        return rows
    }

    private fun row(
        at: Int,
        c: List<String>,
    ): Row {
        require(c.size == HEADER.size) { "stream table line $at: ${c.size} cells, expected ${HEADER.size}" }
        val frameSpans = Regex("`([^`]+)`").findAll(c[0]).map { it.groupValues[1] }.toList()
        require(frameSpans.isNotEmpty()) { "stream table line $at: the frame cell names no frame" }
        return Row(
            at = at,
            frame = frameSpans[0],
            state = frameSpans.getOrNull(1),
            payload = payload(at, c[1]),
            codes = byStage(at, c[2], racedAllowed = true) { it is Token.Span && CODE.matches(it.text) },
            closed = closed(at, c[3]),
            sentences = byStage(at, c[4], racedAllowed = false) { it is Token.Quote },
        )
    }

    private sealed interface Token {
        val text: String

        data class Span(
            override val text: String,
        ) : Token

        data class Stage(
            override val text: String,
        ) : Token

        data class Quote(
            override val text: String,
        ) : Token

        data class Declared(
            override val text: String,
            val raced: Boolean = false,
        ) : Token
    }

    /** Backticked spans, `stage` markers, double-quoted quotations and `(not provoked: …)` groups, in order. */
    private fun tokens(cell: String): List<Token> {
        val out = mutableListOf<Token>()
        var i = 0
        while (i < cell.length) {
            when {
                cell.startsWith(DECLARATION, i) || cell.startsWith(RACED, i) -> {
                    val raced = cell.startsWith(RACED, i)
                    val end = closingParen(cell, i)
                    out += Token.Declared(cell.substring(i + (if (raced) RACED else DECLARATION).length, end).trim(), raced)
                    i = end + 1
                }

                cell[i] == '`' || cell[i] == '"' -> {
                    val end = cell.indexOf(cell[i], i + 1).takeIf { it > i } ?: error("unclosed ${cell[i]} in: $cell")
                    val text = cell.substring(i + 1, end)
                    out +=
                        when {
                            cell[i] == '"' -> Token.Quote(text)
                            cell.substring(0, i).endsWith("stage ") -> Token.Stage(text)
                            else -> Token.Span(text)
                        }
                    i = end + 1
                }

                else -> {
                    i++
                }
            }
        }
        return out
    }

    private fun closingParen(
        cell: String,
        open: Int,
    ): Int {
        var depth = 0
        for (j in open until cell.length) {
            if (cell[j] == '(') depth++
            if (cell[j] == ')') depth--
            if (depth == 0) return j
        }
        error("an unclosed '$DECLARATION' in: $cell")
    }

    /** The items [keep] selects, grouped under the `stage` marker before them; a declaration attaches to the item before it. */
    private fun byStage(
        at: Int,
        cell: String,
        racedAllowed: Boolean,
        keep: (Token) -> Boolean,
    ): Map<String?, List<Item>> {
        val out = linkedMapOf<String?, MutableList<Item>>()
        var stage: String? = null
        var last: Token? = null
        tokens(cell).forEach { token ->
            when {
                token is Token.Stage -> {
                    stage = token.text
                    out.getOrPut(stage) { mutableListOf() }
                }

                token is Token.Declared && token.raced && !racedAllowed -> {
                    error("stream table line $at: only a code may be marked not provoked every run: ${token.text.take(60)}")
                }

                token is Token.Declared && last?.let(keep) == true -> {
                    val items = out.getValue(stage)
                    items[items.lastIndex] = items.last().copy(declared = token.text, raced = token.raced)
                }

                token is Token.Declared -> {
                    error("stream table line $at: a declaration follows no item it can declare: ${token.text.take(60)}")
                }

                keep(token) -> {
                    out.getOrPut(stage) { mutableListOf() } += Item(token.text, null)
                }

                else -> {}
            }
            last = token
        }
        return out
    }

    private fun closed(
        at: Int,
        cell: String,
    ): Map<String?, Boolean> {
        val split = Regex("^(.+?) OPEN, (.+?) closed$").find(cell)
        return when {
            cell.startsWith("OPEN") -> mapOf(null to false)
            cell.startsWith("closed") -> mapOf(null to true)
            split != null -> stages(split.groupValues[1]).associateWith { false } + stages(split.groupValues[2]).associateWith { true }
            else -> error("stream table line $at: unreadable closed? cell '$cell'")
        }
    }

    private fun stages(list: String): List<String?> = list.split(Regex(",| and ")).map { it.trim() }.filter { it.isNotEmpty() }

    private fun payload(
        at: Int,
        cell: String,
    ): List<Member> {
        val out = mutableListOf<Member>()
        tokens(cell).forEach { token ->
            when (token) {
                is Token.Span -> {
                    out += MemberParser(token.text).member()
                }

                is Token.Declared -> {
                    require(out.isNotEmpty() && !token.raced) {
                        "stream table line $at: a declaration before any payload member, or a member marked not provoked every run"
                    }
                    out[out.lastIndex] = out.last().copy(declared = token.text)
                }

                else -> {
                    error("stream table line $at: the payload cell holds only backticked members: $token")
                }
            }
        }
        return grouped(at, out)
    }

    /** Members named by several spans become one member whose spans are its variants (see the grammar). */
    private fun grouped(
        at: Int,
        members: List<Member>,
    ): List<Member> =
        members.groupBy { it.name }.map { (name, spans) ->
            if (spans.size == 1) spans.single() else variantMember(at, name, spans)
        }

    private fun variantMember(
        at: Int,
        name: String,
        spans: List<Member>,
    ): Member {
        val keys =
            spans.map { span ->
                val disc = span.discriminator
                require(disc != null && !span.optional && span.values == null) {
                    "stream table line $at: '$name' is named by ${spans.size} spans, so each is a variant " +
                        "`$name{<key>{discriminator: value, …}}`; this one is not: $span"
                }
                require(!anyOptional(span.children.orEmpty())) {
                    "stream table line $at: a variant of '$name' names its members exactly, with no '?': $span"
                }
                disc
            }
        require(keys.map { it.name }.distinct().size == 1) { "stream table line $at: the variants of '$name' differ in discriminator" }
        val values = keys.map { it.values.orEmpty().single() }
        require(values.distinct().size == values.size) { "stream table line $at: two variants of '$name' share a value: $values" }
        return Member(name, optional = false, children = null, values = null, variants = spans)
    }

    private fun anyOptional(members: List<Member>): Boolean = members.any { it.optional || anyOptional(it.children.orEmpty()) }

    /** `name[?][{members}][?][: A | B]` — recursive. */
    private class MemberParser(
        private val s: String,
    ) {
        private var i = 0

        fun member(): Member {
            val m = next()
            require(i == s.length) { "trailing text after a payload member: '$s'" }
            return m
        }

        private fun next(): Member {
            skipSpaces()
            val start = i
            while (i < s.length && (s[i].isLetterOrDigit() || s[i] in "_<>-")) i++
            val name = s.substring(start, i)
            require(name.isNotEmpty()) { "a payload member with no name in '$s' at $start" }
            var optional = eat('?')
            var children: List<Member>? = null
            if (eat('{')) {
                val kids = mutableListOf(next())
                while (eat(',')) kids += next()
                require(eat('}')) { "an unclosed '{' in '$s'" }
                children = kids
            }
            optional = eat('?') || optional
            val values = if (eat(':')) valueList() else null
            return Member(name, optional, children, values)
        }

        private fun valueList(): List<String> {
            val start = i
            while (i < s.length && s[i] != ',' && s[i] != '}') i++
            return s
                .substring(start, i)
                .split("|")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
        }

        private fun eat(c: Char): Boolean {
            skipSpaces()
            if (i < s.length && s[i] == c) {
                i++
                return true
            }
            return false
        }

        private fun skipSpaces() {
            while (i < s.length && s[i] == ' ') i++
        }
    }

    // ------------------------------------------------------------------ the comparison

    /** Holds every row against the frames it describes; the report carries the failures and the counts. */
    fun compare(
        rows: List<Row>,
        frames: List<Observed>,
    ): Report {
        val report = Report()
        DashboardErrorReferenceTerminalTargets.classes(rows, frames, report)
        rows.forEach { row ->
            val mine = frames.filter { row.describes(it) }
            if (mine.isEmpty()) {
                report.failures += "${row.label()}: the row describes no frame the walk observed"
                return@forEach
            }
            members(row.label(), row.payload, mine.map { it.data }, report)
            DashboardErrorReferenceTerminalTargets.byVariant(row, mine, report)
            codes(row, mine, report)
            sentences(row, mine, report)
        }
        DashboardErrorReferenceTerminalTargets.errorTargetsAgainstStatus(frames, report)
        return report
    }

    private fun members(
        where: String,
        specs: List<Member>,
        objects: List<JsonNode>,
        report: Report,
    ) {
        specs.singleOrNull { it.wildcard }?.let { wildcard ->
            val values = objects.flatMap { o -> o.properties().map { it.value } }
            report.item(values.isNotEmpty(), wildcard.declared, "$where: member ${wildcard.name}")
            if (values.isNotEmpty()) value("$where.${wildcard.name}", wildcard, values, report)
            return
        }
        objects
            .flatMap { o -> o.properties().map { it.key } }
            .distinct()
            .filter { key -> specs.none { it.name == key } }
            .forEach { report.failures += "$where: member '$it' is on the wire and not in the cell" }
        specs.forEach { spec ->
            val present = objects.mapNotNull { o -> o.get(spec.name)?.takeUnless { it.isNull } }
            val absent = objects.size - present.size
            presence("$where: member ${spec.name}", spec, present.size, absent, report)
            // a member with variants is held value by value, against the frame that carried it, by byVariant
            if (present.isNotEmpty() && spec.variants == null) value("$where.${spec.name}", spec, present, report)
        }
    }

    private fun presence(
        what: String,
        spec: Member,
        present: Int,
        absent: Int,
        report: Report,
    ) {
        if (!spec.optional) {
            report.item(present > 0, spec.declared, what)
            if (present > 0 && absent > 0) report.failures += "$what: the cell marks it always present; $absent frame(s) lacked it"
            return
        }
        // `name?`: seen present is the member itself; seen absent is the `?` — the declaration covers that half
        report.item(present > 0, null, what)
        report.item(absent > 0, spec.declared, "$what (its absence, the '?')")
    }

    private fun value(
        where: String,
        spec: Member,
        nodes: List<JsonNode>,
        report: Report,
    ) {
        spec.children?.let { kids ->
            val objects = nodes.filter { it.isObject }
            if (objects.size != nodes.size) report.failures += "$where: the cell names members, the wire sent a non-object"
            members(where, kids, objects, report)
        } ?: nodes.filter { it.isObject && it.size() > 0 }.takeIf { it.isNotEmpty() }?.let {
            report.failures +=
                "$where: the wire sent an object with members ${it.first().properties().map { p -> p.key }}; the cell names none"
        }
        spec.values?.let { values ->
            val seen = nodes.map { it.asText() }.toSet()
            (seen - values.toSet()).forEach { report.failures += "$where: value '$it' is on the wire and not in the cell" }
            values.forEach { report.item(it in seen, null, "$where: value '$it'") }
        }
    }

    private fun stageOf(
        row: Row,
        frame: Observed,
    ): String? = if (row.codes.keys.any { it != null } || row.sentences.keys.any { it != null }) frame.data.path("stage").asText() else null

    private fun codeOf(frame: Observed): String? =
        (
            frame.data
                .path("error")
                .path("code")
                .takeIf { it.isTextual } ?: frame.data
                .path("reason")
                .path("code")
                .takeIf { it.isTextual }
        )?.asText()

    private fun messageOf(frame: Observed): String? =
        (
            frame.data
                .path("error")
                .path("message")
                .takeIf { it.isTextual }
                ?: frame.data
                    .path("reason")
                    .path("message")
                    .takeIf { it.isTextual }
        )?.asText()

    /** The (stage, code) pairs the frames of [row] carried — printed by the walk as evidence. */
    fun observedCodes(
        row: Row,
        frames: List<Observed>,
    ): Set<String> =
        frames
            .filter { row.describes(it) }
            .mapNotNull { f -> codeOf(f)?.let { code -> stageOf(row, f)?.let { "$it: $code" } ?: code } }
            .toSortedSet()

    private fun codes(
        row: Row,
        frames: List<Observed>,
        report: Report,
    ) {
        val seen = frames.mapNotNull { f -> codeOf(f)?.let { stageOf(row, f) to it } }.toSet()
        observedOutsideTheCell(row, seen, report)
        row.codes.forEach { (stage, items) ->
            items.forEach { item ->
                report.item(
                    (stage to item.text) in seen,
                    item.declared,
                    "${row.label()}: code ${item.text}${stage?.let { " at stage $it" } ?: ""}",
                    race = item.raced,
                )
            }
        }
    }

    /** An observed code at a stage the cell does not name, or outside a set the cell calls closed. */
    private fun observedOutsideTheCell(
        row: Row,
        seen: Set<Pair<String?, String>>,
        report: Report,
    ) {
        seen.forEach { (stage, code) ->
            val listed = row.codes[stage]
            val closed = row.closed[stage] ?: row.closed[null]
            when {
                row.codes.isNotEmpty() && listed == null && stage != null -> {
                    report.failures +=
                        "${row.label()}: stage '$stage' observed ($code); the codes cell names no such stage"
                }

                closed == true && listed.orEmpty().none { it.text == code } -> {
                    report.failures +=
                        "${row.label()}: '$code' observed${stage?.let { " at stage $it" } ?: ""} in a closed set that does not list it"
                }

                else -> {}
            }
        }
    }

    private fun sentences(
        row: Row,
        frames: List<Observed>,
        report: Report,
    ) {
        val seen = mutableSetOf<Pair<String?, String>>()
        frames.forEach { frame ->
            val message = messageOf(frame) ?: return@forEach
            val stage = stageOf(row, frame)
            val variants = row.sentences[stage] ?: row.sentences[null].orEmpty()
            val match = variants.firstOrNull { pattern(it.text).matches(message) }
            if (match == null) {
                report.failures +=
                    "${row.label()}: the wire's reason message \"$message\"${stage?.let { " (stage $it)" } ?: ""} matches no quoted variant"
            } else {
                seen += stage to match.text
            }
        }
        row.sentences.forEach { (stage, items) ->
            items.forEach { item ->
                report.item(
                    (stage to item.text) in seen,
                    item.declared,
                    "${row.label()}: variant \"${item.text}\"${stage?.let { " (stage $it)" } ?: ""}",
                )
            }
        }
    }

    /** A quoted variant as a pattern: literal text, each single-word `<placeholder>` any non-empty text. */
    private fun pattern(variant: String): Regex = Regex(PLACEHOLDER.split(variant).joinToString(".+") { Regex.escape(it) })

    // ------------------------------------------------------------------ the D5 scan

    /**
     * A copy of [node] with the nodes at [paths] removed — each path dot-separated from the root,
     * `*` standing for any array element or object key. The allowance is by FIELD: whatever is
     * left is scanned whole.
     */
    fun without(
        node: JsonNode,
        paths: List<String>,
    ): JsonNode {
        val copy = node.deepCopy<JsonNode>()
        paths.forEach { remove(copy, it.split(".")) }
        return copy
    }

    private fun remove(
        node: JsonNode,
        path: List<String>,
    ) {
        val head = path.first()
        val last = path.size == 1
        when (node) {
            is ObjectNode -> {
                removeMembers(node, path)
            }

            is ArrayNode -> {
                if (head != "*") return
                if (last) node.removeAll() else node.forEach { remove(it, path.drop(1)) }
            }

            else -> {}
        }
    }

    private fun removeMembers(
        node: ObjectNode,
        path: List<String>,
    ) {
        val head = path.first()
        val keys = if (head == "*") node.properties().map { it.key } else listOf(head)
        keys.forEach { key ->
            if (path.size == 1) node.remove(key) else node.get(key)?.let { remove(it, path.drop(1)) }
        }
    }

    /** Every path at which [a] and [b] differ — an absent member, an extra one, or a different value. */
    fun differences(
        a: JsonNode,
        b: JsonNode,
        path: String = "$",
    ): List<String> =
        when {
            a.isObject && b.isObject -> {
                (a.properties().map { it.key } + b.properties().map { it.key }).distinct().flatMap { key ->
                    val left = a.get(key)
                    val right = b.get(key)
                    when {
                        left == null -> listOf("$path.$key: only the second carries it ($right)")
                        right == null -> listOf("$path.$key: only the first carries it ($left)")
                        else -> differences(left, right, "$path.$key")
                    }
                }
            }

            a != b -> {
                listOf("$path: $a versus $b")
            }

            else -> {
                emptyList()
            }
        }

    /** Every field (by JSON path) whose name or text carries a needle; a needle is named by its label, never printed. */
    fun leaks(
        node: JsonNode,
        needles: Map<String, String>,
        path: String = "$",
    ): List<String> =
        when {
            node.isObject -> {
                node.properties().flatMap { (key, child) ->
                    needles.filter { key.contains(it.value) }.map { "$path.$key (its name): ${it.key}" } +
                        leaks(child, needles, "$path.$key")
                }
            }

            node.isArray -> {
                node.flatMapIndexed { i, child -> leaks(child, needles, "$path[$i]") }
            }

            else -> {
                needles.filter { node.asText().contains(it.value) }.map { "$path: ${it.key}" }
            }
        }
}
