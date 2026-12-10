package co.datapipelines.web.dashboards.runtime

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.Permission
import co.datapipelines.visualization.DashboardEndUserText
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.web.api.ApiException

/**
 * The end user's id on the dashboard runtime (#1124; design record U1–U4, U7): the `DP-End-User-Id` header a host's
 * relay sets from its own sign-in record. Read on the parameters and refresh routes only; the configuration and abort
 * routes ignore it, so a relay sends the same header on all four.
 *
 * ## The order (D2, D1, D5)
 * The route's authentication, permission and visibility checks have run before [decide]. Then: a caller that may not
 * name an end user and sent the header is refused 403 `caller_may_not_send` BEFORE the value is read, so a malformed
 * value from such a caller is the same 403; then the value's form (1 to 256 characters, each visible ASCII `!`–`~`,
 * the header once) is judged, 400 otherwise; then a dashboard that reads the end user without one is 400
 * `dashboard.end_user.missing`. A dashboard that does not read the end user ignores a well-formed header (U8).
 *
 * ## Never echoed (D7)
 * No refusal carries the value — not its message, not its `details` — and [EndUserId.toString] prints no value, so a
 * log line that formats one by accident prints nothing of it.
 */
object EndUserHeader {
    /** The header's name, chosen by the owner (record D16). */
    const val NAME = "DP-End-User-Id"

    /** The longest value accepted (record U2). */
    const val MAX_LENGTH = 256

    /** `details.reason` values of `dashboard.end_user.refused`. */
    const val REASON_EMPTY = "empty"
    const val REASON_TOO_LONG = "too_long"
    const val REASON_BAD_CHARACTER = "bad_character"
    const val REASON_REPEATED = "repeated"
    const val REASON_CALLER = "caller_may_not_send"

    private const val FIRST_VISIBLE = '!'
    private const val LAST_VISIBLE = '~'

    /** What the header's occurrences say: nothing, one well-formed id, or the reason it is refused. */
    sealed interface Parsed {
        data object Absent : Parsed

        data class Present(
            val id: EndUserId,
        ) : Parsed

        data class Malformed(
            val reason: String,
        ) : Parsed
    }

    /**
     * Pure: every occurrence of the header as the request carried it (the container's list, in order). Two or more
     * occurrences are `repeated` whatever they hold; one is judged by U2's bound. Nothing here retains the input.
     */
    fun parse(values: List<String>): Parsed =
        when {
            values.isEmpty() -> Parsed.Absent
            values.size > 1 -> Parsed.Malformed(REASON_REPEATED)
            else -> parseOne(values.single())
        }

    private fun parseOne(value: String): Parsed =
        when {
            value.isEmpty() -> Parsed.Malformed(REASON_EMPTY)
            value.length > MAX_LENGTH -> Parsed.Malformed(REASON_TOO_LONG)
            value.any { it !in FIRST_VISIBLE..LAST_VISIBLE } -> Parsed.Malformed(REASON_BAD_CHARACTER)
            else -> Parsed.Present(EndUserId(value))
        }

    /**
     * D2 — who may name an end user: a caller authenticated by a key of kind `dashboard` (the host's relay). ONE
     * function, because lane #1133 adds the holder of `dashboard.view_as` here.
     */
    fun mayNameEndUser(principal: AuthenticatedPrincipal): Boolean = principal.isDashboardKey || mayViewAs(principal)

    /** View as is a first-party member operation, independent of the dashboard key's relay authority. */
    fun mayViewAs(principal: AuthenticatedPrincipal): Boolean =
        principal.authMethod == AuthMethod.OIDC && principal.keyId == null && principal.holds(Permission.DASHBOARD_VIEW_AS)

    /**
     * The runtime's whole decision for one parameters or refresh request on a dashboard version that [readsEndUser]
     * or not: the id to pass to the pinned pipelines, null when the version does not read the end user. Throws the
     * catalogued refusals in the order of the class KDoc.
     */
    fun decide(
        principal: AuthenticatedPrincipal,
        values: List<String>,
        readsEndUser: Boolean,
    ): EndUserId? = admit(principal, values, readsEndUser).takeIf { readsEndUser }

    /** The admitted identity, including on a plain board where it is available to the start audit only. */
    internal fun admit(
        principal: AuthenticatedPrincipal,
        values: List<String>,
        readsEndUser: Boolean,
    ): EndUserId? {
        // The caller is judged first: its value is never parsed (null here), so its form cannot change the answer.
        val parsed = if (values.isNotEmpty() && !mayNameEndUser(principal)) null else parse(values)
        val refusal =
            when {
                parsed == null -> {
                    refused(REASON_CALLER)
                }

                parsed is Parsed.Malformed -> {
                    refused(parsed.reason)
                }

                readsEndUser && parsed is Parsed.Absent -> {
                    ApiException(DashboardErrorCodes.END_USER_MISSING, DashboardEndUserText.MISSING)
                }

                else -> {
                    null
                }
            }
        if (refusal != null) throw refusal
        return (parsed as? Parsed.Present)?.id
    }

    /** The tool already holds dashboard.view_as; use the same value rules as the runtime header. */
    internal fun toolArgument(
        value: Any?,
        required: Boolean,
    ): EndUserId? =
        when (
            val parsed =
                if (value ==
                    null
                ) {
                    Parsed.Absent
                } else {
                    (value as? String)?.let(::parseOne) ?: Parsed.Malformed(REASON_BAD_CHARACTER)
                }
        ) {
            is Parsed.Present -> parsed.id
            is Parsed.Malformed -> throw refused(parsed.reason)
            Parsed.Absent -> if (required) throw ApiException(DashboardErrorCodes.END_USER_MISSING, DashboardEndUserText.MISSING) else null
        }

    private fun refused(reason: String): ApiException =
        ApiException(
            DashboardErrorCodes.END_USER_REFUSED,
            if (reason == REASON_CALLER) {
                "This caller may not send $NAME. A bound dashboard key or a session with dashboard.view_as may name an end user."
            } else {
                "The $NAME header must be sent once, 1 to $MAX_LENGTH visible ASCII characters (! to ~)."
            },
            mapOf("reason" to reason),
        )
}

/**
 * One end user's id as the host sent it: opaque, never interpreted. [toString] prints no value (D7), so the id can
 * travel through the runtime without a log line or an exception message ever carrying it by accident.
 */
@JvmInline
value class EndUserId(
    val value: String,
) {
    override fun toString(): String = "EndUserId(redacted)"
}
