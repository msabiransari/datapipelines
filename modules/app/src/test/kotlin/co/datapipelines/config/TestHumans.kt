package co.datapipelines.config

import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID

/** The human-account fixture of this module's integration tests. */
internal object TestHumans {
    /**
     * Seeds one human user fixture paired with its shared-directory reservation in `public.auth_identities` (#1337).
     */
    @Suppress("LongParameterList") // the columns a fixture may choose
    fun insertHumanUser(
        jdbc: JdbcTemplate,
        id: UUID = UUID.randomUUID(),
        email: String,
        displayName: String = "Test User",
        provider: String = "oidc",
        providerSubject: String = "sub-$id",
        isActive: Boolean = true,
        isAdmin: Boolean = false,
    ): UUID {
        val normalized = email.trim().lowercase()
        val identityId = UUID.randomUUID()
        jdbc.update(
            """
            INSERT INTO public.auth_identities (
                id, normalized_email, side, local_account_id, state, ever_active, generation, revision
            ) VALUES (?, ?, 'system', ?, ?, TRUE, nextval('public.auth_directory_generation_seq'), 1)
            """.trimIndent(),
            identityId,
            normalized,
            id,
            if (isActive) "ACTIVE" else "DISABLED",
        )
        jdbc.update(
            """
            INSERT INTO public.users (
                id, email, display_name, provider, provider_subject, is_active, is_admin, kind,
                auth_identity_id, auth_identity_side
            ) VALUES (?, ?, ?, ?, ?, ?, ?, 'human', ?, 'system')
            """.trimIndent(),
            id,
            normalized,
            displayName,
            provider,
            providerSubject,
            isActive,
            isAdmin,
            identityId,
        )
        return id
    }
}
