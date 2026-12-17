package co.datapipelines.web.pipelines

/**
 * The tables a set of migrations leaves behind, read from their DDL alone (#1290 D2): every `CREATE TABLE` and every
 * `ALTER TABLE` that adds, drops or renames, in the order given, after comments are removed. A table outside `public`
 * keeps its schema in its key (`business_auth.permission_versions`).
 */
internal class SqlSchemaText private constructor(
    val tables: Map<String, Table>,
) {
    data class Table(
        val key: String,
        val path: String,
        val columns: Set<String>,
        val constraints: List<String>,
    ) {
        /** The version column this table carries, if any. */
        val versionColumn: String? get() = VERSION_COLUMNS.firstOrNull { it in columns }

        /** An authored version series: numbered, and either keyed by that number or carrying a release state or a body hash. */
        val isVersionShaped: Boolean
            get() = versionColumn != null && (keyedByVersion || hasReleaseState || "body_hash" in columns)

        /** `'DRAFT'` and `'RELEASED'` in one check: rows a person authors and releases. */
        val hasReleaseState: Boolean get() = constraints.any { "'DRAFT'" in it && "'RELEASED'" in it }

        private val keyedByVersion: Boolean
            get() =
                constraints.any { text ->
                    KEY_COLUMNS.findAll(text).any { key ->
                        key.groupValues[1].split(',').any { it.trim().trim('"') in VERSION_COLUMNS }
                    }
                }
    }

    companion object {
        val VERSION_COLUMNS: List<String> = listOf("version", "version_number")
        private val KEY_COLUMNS = Regex("""(?i)\b(?:PRIMARY\s+KEY|UNIQUE)\s*\(([^)]*)\)""")
        private const val IDENTIFIER = """((?:"[^"]+"|\w+)(?:\.(?:"[^"]+"|\w+))?)"""
        private val CREATE = Regex("""(?i)\bCREATE\s+(?:UNLOGGED\s+)?TABLE\s+(?:IF\s+NOT\s+EXISTS\s+)?$IDENTIFIER""")
        private val ALTER = Regex("""(?i)\bALTER\s+TABLE\s+(?:IF\s+EXISTS\s+)?(?:ONLY\s+)?$IDENTIFIER\s+""")
        private val DROP = Regex("""(?i)\bDROP\s+TABLE\s+(?:IF\s+EXISTS\s+)?$IDENTIFIER""")
        private val ADD = Regex("""(?is)^ADD\s+(?:COLUMN\s+)?(?:IF\s+NOT\s+EXISTS\s+)?(.*)$""")
        private val DROP_COLUMN = Regex("""(?i)^DROP\s+(?:COLUMN\s+)?(?:IF\s+EXISTS\s+)?"?(\w+)"?""")
        private val RENAME_COLUMN = Regex("""(?i)^RENAME\s+(?:COLUMN\s+)?"?(\w+)"?\s+TO\s+"?(\w+)"?""")
        private val RENAME_TABLE = Regex("""(?i)^RENAME\s+TO\s+"?(\w+)"?""")
        private val CONSTRAINT_WORDS = setOf("CONSTRAINT", "PRIMARY", "UNIQUE", "CHECK", "FOREIGN", "EXCLUDE", "LIKE")
        private val NOT_COLUMN_DROPS = setOf("CONSTRAINT")

        /** [files] in migration order: path to its SQL. */
        fun of(files: List<Pair<String, String>>): SqlSchemaText {
            val tables = LinkedHashMap<String, Table>()
            for ((path, sql) in files) {
                for (statement in splitTopLevel(withoutComments(sql), ';')) apply(path, statement, tables)
            }
            return SqlSchemaText(tables)
        }

        /** The tables one migration creates in DDL — what a deferral's `migrationPath` must prove. */
        fun createdBy(sql: String): Set<String> = CREATE.findAll(withoutComments(sql)).map { keyOf(it.groupValues[1]) }.toSet()

        fun keyOf(identifier: String): String = identifier.replace("\"", "").lowercase().removePrefix("public.")

        private fun apply(
            path: String,
            statement: String,
            tables: MutableMap<String, Table>,
        ) {
            CREATE.find(statement)?.let { match ->
                val key = keyOf(match.groupValues[1])
                tables.putIfAbsent(key, created(key, path, statement.substring(match.range.last + 1)))
            }
            ALTER.find(statement)?.let { match ->
                val key = keyOf(match.groupValues[1])
                for (action in splitTopLevel(statement.substring(match.range.last + 1), ',')) {
                    tables[key]?.let { altered(it, action.trim(), tables) }
                }
            }
            DROP.find(statement)?.let { tables.remove(keyOf(it.groupValues[1])) }
        }

        private fun created(
            key: String,
            path: String,
            rest: String,
        ): Table {
            val open = rest.indexOf('(')
            val items = if (open < 0) emptyList() else splitTopLevel(balanced(rest, open), ',').map(String::trim)
            val (constraints, columns) = items.filter(String::isNotEmpty).partition { firstWord(it).uppercase() in CONSTRAINT_WORDS }
            return Table(key, path, columns.map { firstWord(it).lowercase() }.toSet(), constraints + columns)
        }

        private fun altered(
            table: Table,
            action: String,
            tables: MutableMap<String, Table>,
        ) {
            val added = ADD.find(action)?.groupValues?.get(1)
            val renamed = RENAME_COLUMN.find(action)
            val dropped = DROP_COLUMN.find(action)?.groupValues?.get(1)
            val newName = RENAME_TABLE.find(action)?.groupValues?.get(1)
            when {
                added != null && firstWord(added).uppercase() in CONSTRAINT_WORDS -> {
                    tables[table.key] = table.copy(constraints = table.constraints + added)
                }

                added != null -> {
                    tables[table.key] =
                        table.copy(columns = table.columns + firstWord(added).lowercase(), constraints = table.constraints + added)
                }

                newName != null -> {
                    tables.remove(table.key)
                    val key = if ('.' in table.key) "${table.key.substringBefore('.')}.${newName.lowercase()}" else newName.lowercase()
                    tables[key] = table.copy(key = key)
                }

                renamed != null && renamed.groupValues[1].uppercase() != "CONSTRAINT" -> {
                    val (from, to) = renamed.destructured
                    tables[table.key] = table.copy(columns = table.columns - from.lowercase() + to.lowercase())
                }

                dropped != null && dropped.uppercase() !in NOT_COLUMN_DROPS -> {
                    tables[table.key] = table.copy(columns = table.columns - dropped.lowercase())
                }
            }
        }

        private fun firstWord(item: String): String = item.trim().takeWhile { !it.isWhitespace() && it != '(' }.trim('"')

        private fun balanced(
            text: String,
            open: Int,
        ): String {
            var depth = 0
            for (i in open until text.length) {
                if (text[i] == '(') depth++
                if (text[i] == ')' && --depth == 0) return text.substring(open + 1, i)
            }
            return text.substring(open + 1)
        }

        private fun splitTopLevel(
            text: String,
            separator: Char,
        ): List<String> {
            val parts = mutableListOf<String>()
            var depth = 0
            var quoted = false
            var from = 0
            text.forEachIndexed { i, c ->
                if (c == '\'') quoted = !quoted
                if (quoted) return@forEachIndexed
                if (c == '(') depth++
                if (c == ')') depth--
                if (c == separator && (depth <= 0 || separator == ';')) {
                    parts += text.substring(from, i)
                    from = i + 1
                }
            }
            return parts + text.substring(from)
        }

        /** Removes `--` and nested block comments, leaving text inside a string literal alone. */
        fun withoutComments(sql: String): String {
            val out = StringBuilder(sql.length)
            var i = 0
            while (i < sql.length) {
                val end = tokenEnd(sql, i)
                val comment = sql.startsWith("--", i) || sql.startsWith("/*", i)
                out.append(if (comment) " " else sql.substring(i, end))
                i = end
            }
            return out.toString()
        }

        /** Where the comment, the string literal or the single character at [i] ends; a line comment ends before its newline. */
        private fun tokenEnd(
            sql: String,
            i: Int,
        ): Int =
            when {
                sql.startsWith("--", i) -> sql.indexOf('\n', i).let { if (it < 0) sql.length else it }
                sql.startsWith("/*", i) -> blockEnd(sql, i)
                sql[i] == '\'' -> sql.indexOf('\'', i + 1).let { if (it < 0) sql.length else it + 1 }
                else -> i + 1
            }

        private fun blockEnd(
            sql: String,
            from: Int,
        ): Int {
            var depth = 0
            var i = from
            while (i < sql.length) {
                if (sql.startsWith("/*", i)) {
                    depth++
                    i += 2
                } else if (sql.startsWith("*/", i)) {
                    i += 2
                    if (--depth == 0) return i
                } else {
                    i++
                }
            }
            return sql.length
        }
    }
}
