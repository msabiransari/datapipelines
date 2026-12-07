package co.datapipelines.datasources

/**
 * A positional value that identifies a person (#1135 r3 F3: the end user's id a picker's query binds) — bound by
 * [ReadOnlyStatementLease] as the same `setString` Spring's binder would choose for text, but never THROUGH that
 * binder: spring-jdbc's `StatementCreatorUtils` formats every argument into its TRACE line
 * ("Setting SQL statement parameter value: column index 1, parameter value [...]"), outside the application's keyed
 * redaction. [toString] carries no value, so a log line, an exception message or a debugger rendering that names the
 * argument cannot print it.
 */
class IdentityBind(
    val value: String,
) {
    override fun toString(): String = "IdentityBind(redacted)"

    override fun equals(other: Any?): Boolean = other is IdentityBind && other.value == value

    override fun hashCode(): Int = value.hashCode()
}
