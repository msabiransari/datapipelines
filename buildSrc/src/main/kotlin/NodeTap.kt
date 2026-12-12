/** Node counts a skipped suite as zero skipped tests; the result line still carries its TAP directive. */
object NodeTap {
    private val resultLine = Regex("""^\s*(?:not )?ok\s+\d+(?:\s|$)""")
    private val directive = Regex("""(?:^|[^\\])(?:\\\\)*#\s*(?:SKIP|TODO)(?:\s|$)""", RegexOption.IGNORE_CASE)

    fun countSkippedOrTodoResults(output: String): Int {
        var yamlIndent: String? = null
        var count = 0
        for (line in output.lineSequence()) {
            when {
                yamlIndent != null -> if (line == "$yamlIndent...") yamlIndent = null
                line.trimStart() == "---" -> yamlIndent = line.takeWhile(Char::isWhitespace)
                hasSkippedOrTodoResult(line) -> count++
            }
        }
        return count
    }

    /** Return the first line after a result's diagnostics and whether its own YAML fields identify a suite. */
    fun diagnosticBlock(
        lines: List<String>,
        start: Int,
        resultIndent: Int,
    ): Pair<Int, Boolean> {
        val opening = lines.getOrNull(start).orEmpty()
        val indent = opening.takeWhile(Char::isWhitespace)
        if (indent.length <= resultIndent || opening != "$indent---") return start to false
        var index = start + 1
        var suite = false
        while (index < lines.size) {
            val line = lines[index++]
            if (line == "$indent...") break
            if (line == "${indent}type: 'suite'" || line == "${indent}type: \"suite\"" || line == "${indent}type: suite") suite = true
        }
        return index to suite
    }

    fun hasSkippedOrTodoResult(line: String): Boolean = resultLine.containsMatchIn(line) && directive.containsMatchIn(line)
}
