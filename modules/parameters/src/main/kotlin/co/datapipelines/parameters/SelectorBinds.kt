package co.datapipelines.parameters

import co.datapipelines.templates.DialectBindLexer
import co.datapipelines.typesystem.Dialect

/**
 * The selector runner's `:name` → `?` translation (record §6.2, P29), read by [DialectBindLexer] — the same reader
 * the save-time and runtime classification of `:end_user_id` uses (#1135 r3 F1), so a statement binds exactly the names
 * the classification saw, in the datasource's dialect: what sits inside a quoted string, a quoted name or a comment of
 * that dialect is never a bind and never becomes a `?` (MySQL `#` comments and backslash escapes, Postgres `E'…'`,
 * dollar quotes and nested comments, SQL Server and SQLite `[…]` names, Oracle `q'…'` literals). Before #1135 r3 this
 * delegated to Spring's `NamedParameterUtils`, whose dialect blind spots `dag`'s `NamedParameterTranslationTest` pins for
 * pipeline SQL; a selector no longer shares them. Spring's other spellings (`&name`, `:{name}`) are not binds here, as
 * they never were to the save-time bind rule (`SqlBindScanner`). On top of the reading, the three things a selector
 * needs:
 *
 *  - **List expansion.** A `MULTI` parent binds as its list: one `?` per member (`?, ?, ?`), its values flattened in
 *    order. Each member is its own placeholder: a value never becomes SQL text.
 *  - **The empty list.** An empty list binds as ONE placeholder holding `NULL` (`IN (?)` ⇒ `IN (NULL)`, which matches
 *    no row) — still a placeholder, never a literal, and no engine sees `IN ()`.
 *  - **The `in_list` slices (P29).** A `<name>__<k>` reference whose `<name>` is a bound list is a
 *    slice of that list: the list is dealt IN ORDER across the `N` slices the SQL names (`N` = the
 *    highest `k` referenced), `ceil(size / N)` members each — which is at most the macro's `chunk`
 *    whenever the macro emits `ceil(size / chunk)` slices, as it must to cover the list. The runner
 *    binds the slices the rendered SQL hands it and nothing else; an empty slice binds `NULL` like
 *    an empty list.
 *
 * Every EXPANDED placeholder is counted against `max-binds-per-statement` (P29 — SQL Server's
 * 2,100 floor): the count is the flattened value array's length. A `:name` with no value in the
 * binds is refused, never bound as null — the executor's `sql_parameter_missing` rule. A statement that carries a bare
 * `?`, or ends inside a quote or a block comment, is refused before any value is placed. On POSTGRES a doubled `??`
 * (`??`, `??|`, `??&`, the JSON key operators in the PostgreSQL JDBC driver's escape) is not a bare `?`: it passes
 * through as written and takes no position (#1135 r4 F1).
 */
internal object SelectorBinds {
    /** What [translate] produced. */
    sealed interface Translation {
        /** The positional SQL and its values, `sql`'s `?` count == `values.size`. */
        data class Translated(
            val sql: String,
            val values: List<Any?>,
        ) : Translation

        /** [name] is referenced by the SQL and has no value. */
        data class Missing(
            val name: String,
        ) : Translation

        /** [count] expanded placeholders, over the statement cap [max]. */
        data class TooManyBinds(
            val count: Int,
            val max: Int,
        ) : Translation

        /** The statement carries a bare `?` (a selector binds `:name` only) or ends inside a quote or comment; [detail] says which. */
        data class Refused(
            val detail: String,
        ) : Translation
    }

    /** `<name>__<digits>` — a slice reference ([SLICE_BIND]'s grammar), split into its list and its 1-based index. */
    private val SLICE = Regex("^([a-z_][a-z0-9_]*)__([0-9]+)$")

    @Suppress("ReturnCount") // one early answer per refusal; the translation is the fall-through
    fun translate(
        sql: String,
        dialect: Dialect,
        binds: Map<String, Any?>,
        maxBinds: Int,
    ): Translation {
        val scan = DialectBindLexer.scan(sql, dialect)
        if (scan.placeholders.isNotEmpty()) {
            return Translation.Refused("a bare ? placeholder — a selector binds its values by :name only")
        }
        if (!scan.complete) {
            return Translation.Refused("the statement ends inside a quoted string, a quoted name or a block comment")
        }
        val referenced = scan.binds.map { it.name }.distinct()
        val slices = sliceCounts(referenced, binds)
        val missing = referenced.firstOrNull { it !in binds && sliceOf(it, binds, slices) == null }
        if (missing != null) return Translation.Missing(missing)
        val positional = StringBuilder(sql.length)
        val values = ArrayList<Any?>()
        var copied = 0
        scan.binds.forEach { bind ->
            val members = flatten(valueOf(bind.name, binds, slices))
            positional.append(sql, copied, bind.start).append(List(members.size) { "?" }.joinToString(", "))
            values.addAll(members)
            copied = bind.end
        }
        positional.append(sql, copied, sql.length)
        if (values.size > maxBinds) return Translation.TooManyBinds(values.size, maxBinds)
        return Translation.Translated(positional.toString(), values)
    }

    /** The value [name] binds: its own (an empty list as `[NULL]`), or the slice it names. */
    private fun valueOf(
        name: String,
        binds: Map<String, Any?>,
        slices: Map<String, Int>,
    ): Any? {
        val value = if (name in binds) binds[name] else sliceOf(name, binds, slices)
        return if (value is List<*> && value.isEmpty()) EMPTY_LIST_BINDS else value
    }

    /** For each bound list referenced through slices, how many slices the SQL names (the highest index). */
    private fun sliceCounts(
        referenced: List<String>,
        binds: Map<String, Any?>,
    ): Map<String, Int> =
        referenced
            .filter { it !in binds }
            .mapNotNull { name -> SLICE.matchEntire(name)?.destructured?.let { (base, k) -> base to k.toIntOrNull() } }
            .filter { (base, k) -> binds[base] is List<*> && k != null && k >= 1 }
            .groupBy({ it.first }, { it.second!! })
            .mapValues { (_, indexes) -> indexes.max() }

    /** The slice [name] names, or null when it is not a slice of a bound list. */
    private fun sliceOf(
        name: String,
        binds: Map<String, Any?>,
        slices: Map<String, Int>,
    ): List<Any?>? {
        val (base, k) = SLICE.matchEntire(name)?.destructured ?: return null
        val list = binds[base] as? List<*>
        val count = slices[base] ?: 0
        val index = k.toIntOrNull()?.takeIf { it in 1..count }
        if (list == null || index == null) return null
        val per = (list.size + count - 1) / count
        return list.drop((index - 1) * per).take(per)
    }

    /** One placeholder per list member; an empty list is one `NULL` placeholder; a scalar is itself. */
    private fun flatten(value: Any?): List<Any?> =
        when (value) {
            is Iterable<*> -> value.toList()
            else -> listOf(value)
        }

    /** `IN (?)` bound `NULL` — no row matches, and no engine sees `IN ()`. */
    private val EMPTY_LIST_BINDS: List<Any?> = listOf(null)
}
