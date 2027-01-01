package co.datapipelines.auth

import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.RowMapper
import java.util.UUID

/** One registered System OAuth client as stored on primary (V81, #1239). [incarnation] is its security identity. */
data class OauthSystemClientRow(
    val id: UUID,
    val profile: String,
    val kind: String,
    val label: String,
    val resource: String,
    val origin: String?,
    val redirects: Set<String>,
    val ownerUserId: UUID,
    val ownerEpoch: Long,
    val state: String,
    val incarnation: Long,
    val revision: Long,
)

/**
 * Primary-PostgreSQL reader of System OAuth client registrations (#1239, V81).
 *
 * It has no writer: #1333 owns the registration commands. Every statement is parameterized and reads primary, so a change
 * committed by one server is seen by the next read on every other one.
 */
class OauthSystemClientRepository(
    private val jdbc: JdbcTemplate,
) {
    fun find(id: UUID): OauthSystemClientRow? = select(id, "")

    /** The registration held in share mode, so a concurrent disable or edit commits before or after the caller. */
    fun findForShare(id: UUID): OauthSystemClientRow? = select(id, " FOR SHARE")

    private fun select(
        id: UUID,
        lock: String,
    ): OauthSystemClientRow? = jdbc.query("SELECT $COLUMNS FROM public.oauth_system_clients WHERE id = ?$lock", MAPPER, id).singleOrNull()

    private companion object {
        const val COLUMNS =
            "id, profile, kind, label, resource, origin, " +
                "ARRAY(SELECT jsonb_array_elements_text(redirects_json)) AS redirects, " +
                "owner_user_id, owner_epoch, state, incarnation, revision"

        val MAPPER =
            RowMapper { rs, _ ->
                OauthSystemClientRow(
                    id = rs.getObject("id", UUID::class.java),
                    profile = rs.getString("profile"),
                    kind = rs.getString("kind"),
                    label = rs.getString("label"),
                    resource = rs.getString("resource"),
                    origin = rs.getString("origin"),
                    redirects = (rs.getArray("redirects").array as Array<*>).mapTo(linkedSetOf()) { it.toString() },
                    ownerUserId = rs.getObject("owner_user_id", UUID::class.java),
                    ownerEpoch = rs.getLong("owner_epoch"),
                    state = rs.getString("state"),
                    incarnation = rs.getLong("incarnation"),
                    revision = rs.getLong("revision"),
                )
            }
    }
}
