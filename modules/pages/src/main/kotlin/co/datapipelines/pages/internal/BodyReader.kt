package co.datapipelines.pages.internal

import co.datapipelines.pages.DesignIssue
import co.datapipelines.pages.PagesErrorCodes

/** Collects the issues of one compile in body order. */
internal class Issues(
    private val structuralCode: String,
) {
    private val found = mutableListOf<DesignIssue>()

    val all: List<DesignIssue> get() = found.toList()

    /**
     * True once a platform reservation was hit: a reserved route or a reserved selector. Those rules hold for every
     * origin, so a stored body that breaks one is invalid (400) rather than incompatible (409).
     */
    var reservation: Boolean = false
        private set

    val empty: Boolean get() = found.isEmpty()

    /** A structural issue under the body's invalid-design code. */
    fun invalid(
        path: String,
        message: String,
        instance: String? = null,
    ) {
        found += DesignIssue(path, structuralCode, message, instance)
    }

    /** A route that intersects a platform reservation, under the invalid-design code. */
    fun reservedRoute(
        path: String,
        message: String,
    ) {
        reservation = true
        invalid(path, message)
    }

    /** A source or destination selector the server owns (page.reserved_selector). */
    fun reservedSelector(
        path: String,
        message: String,
        instance: String? = null,
    ) {
        reservation = true
        coded(path, PagesErrorCodes.PAGE_RESERVED_SELECTOR, message, instance)
    }

    /** An issue with its own §7 [code]. */
    fun coded(
        path: String,
        code: String,
        message: String,
        instance: String? = null,
    ) {
        found += DesignIssue(path, code, message, instance)
    }
}

/** The identifier grammar of fields, slots, parameters, bindings and instances (behavior record §4). */
internal val IDENTIFIER = Regex("[a-z][a-z0-9_]{0,63}")

/** One route or slug segment, and the grammar of site, policy and record-type names. */
internal val SLUG = Regex("[a-z0-9]++(?:-[a-z0-9]++)*+")

internal fun String.codePointLength(): Int = codePointCount(0, length)

/**
 * A JSON number with a whole value that fits a Long. The canonical form writes 200 as `2E+2`, which the decoder
 * reads back as a decimal, so a stored body's integers arrive in either spelling; a fraction never does.
 */
internal fun integral(raw: Any?): Long? =
    when (raw) {
        is Long -> {
            raw
        }

        is java.math.BigInteger -> {
            raw.takeIf { it.bitLength() < Long.SIZE_BITS }?.toLong()
        }

        is java.math.BigDecimal -> {
            raw.takeIf { it.signum() == 0 || it.stripTrailingZeros().scale() <= 0 }?.let {
                runCatching { it.longValueExact() }.getOrNull()
            }
        }

        else -> {
            null
        }
    }

/**
 * Reads one decoded JSON object of the closed contract at [path]. Every accessor records an issue for a missing or
 * mistyped member and returns null; [closed] reports unknown members. [instance] tags issues inside a component.
 */
internal class ObjectReader(
    val members: Map<String, Any?>,
    val path: String,
    private val issues: Issues,
    private val instance: String? = null,
) {
    /** Reports every member outside [required] and [optional], and every missing required one. */
    fun closed(
        required: Set<String>,
        optional: Set<String> = emptySet(),
    ) {
        members.keys.filter { it !in required && it !in optional }.forEach {
            issues.invalid(at(it), "Unknown member '$it'", instance)
        }
        required.filter { it !in members }.forEach { issues.invalid(at(it), "Missing member '$it'", instance) }
    }

    fun has(key: String): Boolean = key in members

    fun at(key: String): String = "$path/$key"

    fun string(key: String): String? = typed(key, "a string") { it as? String }

    fun boolean(key: String): Boolean? = typed(key, "true or false") { it as? Boolean }

    fun integer(key: String): Long? = typed(key, "an integer") { integral(it) }

    fun array(key: String): List<Any?>? = typed(key, "an array") { it as? List<*> }

    fun obj(key: String): ObjectReader? = typed(key, "an object") { value -> asObject(value, at(key)) }

    /** A text member of 1..[max] code points. */
    fun text(
        key: String,
        max: Int,
    ): String? =
        string(key)?.also { text ->
            if (text.isEmpty() || text.codePointLength() > max) issue(key, "Must be 1 to $max characters")
        }

    /** A member matching [grammar]. */
    fun matching(
        key: String,
        grammar: Regex,
        what: String,
    ): String? = string(key)?.also { if (!grammar.matches(it)) issue(key, "Must be $what") }

    /** A route member that intersects a platform reservation. */
    fun reservedRoute(
        key: String,
        message: String,
    ) = issues.reservedRoute(at(key), message)

    /** An issue at this object itself. */
    fun here(message: String) = issues.invalid(path, message, instance)

    fun issue(
        key: String,
        message: String,
    ) = issues.invalid(at(key), message, instance)

    fun child(
        value: Any?,
        childPath: String,
    ): ObjectReader? =
        asObject(value, childPath) ?: run {
            issues.invalid(childPath, "Must be an object", instance)
            null
        }

    private fun asObject(
        value: Any?,
        childPath: String,
    ): ObjectReader? {
        val map = value as? Map<*, *> ?: return null
        @Suppress("UNCHECKED_CAST")
        return ObjectReader(map as Map<String, Any?>, childPath, issues, instance)
    }

    private fun <T> typed(
        key: String,
        what: String,
        convert: (Any?) -> T?,
    ): T? {
        if (key !in members) return null
        val value = convert(members[key])
        if (value == null) issue(key, "Must be $what")
        return value
    }

    fun withInstance(id: String?): ObjectReader = ObjectReader(members, path, issues, id)
}
