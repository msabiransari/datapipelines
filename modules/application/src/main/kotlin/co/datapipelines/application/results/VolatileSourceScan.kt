package co.datapipelines.application.results

import co.datapipelines.pipeline.TemplateRef
import co.datapipelines.pipeline.TemplateType
import co.datapipelines.templates.TemplateRegistry

/**
 * Finds what a template's pinned closure reads that changes between two runs of the same pins (#1288): a clock, a
 * random source, a sequence.
 *
 * Comments and string literals are removed first, so a word in either is not a finding. What is left is matched by
 * NAME, not parsed: a function a database defines under another name is not seen, and that is why a pipeline that passes
 * still needs a reviewed policy before its result is shared. A bind (`:current_date`) is not a finding here — the
 * pipeline rule resolves what supplies the name.
 */
object VolatileSourceScan {
    /** Every distinct volatile name in [ref]'s closure, in first-seen order, lower-cased for SQL. */
    fun scan(
        registry: TemplateRegistry,
        ref: TemplateRef,
    ): List<String> = ImportClosure.resolvable(registry, ref).flatMap { namesIn(it.type, it.body) }.distinct()

    internal fun namesIn(
        type: TemplateType,
        body: String,
    ): List<String> =
        when (type) {
            TemplateType.SQL, TemplateType.HTML -> {
                val code = SQL_NOISE.replace(body, " ")
                val engine = ENGINE_CLOCK.findAll(TEMPLATE_COMMENT.replace(body, " "))
                (SQL_CALLS.findAll(code) + SQL_KEYWORDS.findAll(code) + engine).map { it.groupValues[1].lowercase() }
            }

            TemplateType.JSONATA -> {
                JSONATA_CALLS.findAll(SCRIPT_NOISE.replace(body, " ")).map { it.groupValues[1] }
            }

            TemplateType.JAVASCRIPT -> {
                JAVASCRIPT_CALLS.findAll(SCRIPT_NOISE.replace(body, " ")).map { it.groupValues[1].replace(WHITESPACE, "") }
            }
        }.distinct().toList()

    private val TEMPLATE_COMMENT = Regex("""<#--[\s\S]*?-->""")

    /** Template, block and line comments, then literals; a line comment ends at its line. */
    private val SQL_NOISE = Regex("""<#--[\s\S]*?-->|/\*[\s\S]*?\*/|--[^\n]*|'(?:[^']|'')*'|"(?:[^"]|"")*"""")

    private val SCRIPT_NOISE = Regex("""/\*[\s\S]*?\*/|//[^\n]*|'(?:[^'\\\n]|\\.)*'|"(?:[^"\\\n]|\\.)*"""")

    private val WHITESPACE = Regex("""\s+""")

    private val SQL_FUNCTIONS =
        listOf(
            "now",
            "clock_timestamp",
            "statement_timestamp",
            "transaction_timestamp",
            "timeofday",
            "getdate",
            "getutcdate",
            "sysdatetime",
            "sysutcdatetime",
            "curdate",
            "curtime",
            "unix_timestamp",
            "utc_date",
            "utc_time",
            "utc_timestamp",
            "today",
            "get_current_time",
            "get_current_timestamp",
            "random",
            "random_normal",
            "rand",
            "setseed",
            "newid",
            "newsequentialid",
            "uuid",
            "uuidv4",
            "uuidv7",
            "random_uuid",
            "gen_random_uuid",
            "gen_random_bytes",
            "uuid_generate_v1",
            "uuid_generate_v4",
            "nextval",
            "currval",
            "lastval",
            "setval",
            "txid_current",
            "pg_current_xact_id",
        )

    /** A call by name, schema-qualified or not; a name after `:` or `$` is not a SQL call. */
    private val SQL_CALLS =
        Regex("""(?<![\w:$])(${SQL_FUNCTIONS.sortedByDescending { it.length }.joinToString("|")})\s*\(""", RegexOption.IGNORE_CASE)

    /** The forms that take no parentheses. After `:`, `{`, `.` or `$` the word is a bind, an interpolation or a column. */
    private val SQL_KEYWORDS =
        Regex(
            """(?<![\w:.${'$'}{])(current_date|current_timestamp|current_time|localtimestamp|localtime|sysdate|systimestamp|""" +
                """tablesample)(?![\w}])""",
            RegexOption.IGNORE_CASE,
        )

    /** The rendering engine's own clock, `.now`, which runs inside a literal too; `t.now` is a column. */
    private val ENGINE_CLOCK = Regex("""(?<![\w)\]])(\.now)\b""")

    private val JSONATA_CALLS = Regex("""(\$(?:now|millis|random|shuffle))\b""")

    /** `Date()` and `new Date` read the clock; `new Date(value)` does not. */
    private val JAVASCRIPT_CALLS =
        Regex("""\b(Date\s*\.\s*now|Math\s*\.\s*random|Date(?=\s*\(\s*\))|(?<=\bnew\s)Date(?!\s*[(.\w]))""")
}
