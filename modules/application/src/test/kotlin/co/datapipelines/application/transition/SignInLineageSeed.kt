package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.oauth.FactorChangeOrigin
import co.datapipelines.auth.oauth.OauthRevocationRepository
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.SystemCeremonyRepository
import co.datapipelines.auth.oauth.SystemSignInClosing
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.util.UUID

/** One enrolled member's System sign-ins and what a browser client and its delegate derived from them (#1239, V81). */
internal class SignInLineageSeed(
    jdbc: NamedParameterJdbcTemplate,
) {
    private val owner = SharedPostgres.ownerJdbc
    private val ceremonies = SystemCeremonyRepository(jdbc)
    val revocations = OauthRevocationRepository(jdbc, OauthSide.SYSTEM)
    val closing = SystemSignInClosing(ceremonies, revocations)
    val member: UUID = SharedPostgres.insertHumanUser(owner, email = "lineage-${UUID.randomUUID()}@example.test")
    private val workspace = UUID.randomUUID()
    private val browser = client("serving_browser", "browser")
    private val delegate = client("serving_delegation", "delegation")
    private val entry = UUID.randomUUID()

    init {
        owner.update("DELETE FROM public.oauth_issuer_key_commands")
        owner.update("DELETE FROM public.oauth_revocations")
        owner.update(
            "INSERT INTO public.workspaces (id, name, display_name, created_by) VALUES (?, ?, 'Lineage', ?)",
            workspace,
            "lineage-${workspace.toString().take(SLUG_CHARS)}",
            member,
        )
        seedEntry()
    }

    fun signIn(epoch: Int = 1): UUID = SharedPostgres.openSignIn(owner, member, epoch)

    fun signOut(signIn: UUID): UUID = closing.signOut(requireNotNull(ceremonies.findForUpdate(signIn)))

    fun factorChanged(newEpoch: Int): UUID =
        requireNotNull(closing.factorChanged(member, newEpoch, FactorChangeOrigin.MEMBER)) { "the sign-in tables are installed" }

    fun codeChild(
        signIn: UUID,
        epoch: Int = 1,
    ): UUID =
        UUID.randomUUID().also { id ->
            owner.update(
                "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, ceremony_id, factor_epoch, created_at, " +
                    "expires_at) VALUES (?, 'code_child', ?, ?, ?, ?, now(), now() + INTERVAL '15 minutes')",
                id,
                browser,
                member,
                signIn,
                epoch,
            )
        }

    fun authority(signIn: UUID): UUID =
        UUID.randomUUID().also { id ->
            owner.update(
                "INSERT INTO public.oauth_system_origin_authorities (id, ceremony_id, member_id, client_id, entry_id, workspace_id, " +
                    "action, action_grant_id, pins_json, pins_digest, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?, " +
                    "'dashboard.execute', gen_random_uuid(), '{}'::jsonb, sha256('pins'), now(), now() + INTERVAL '15 minutes')",
                id,
                signIn,
                member,
                browser,
                entry,
                workspace,
            )
        }

    fun consent(
        signIn: UUID,
        authority: UUID,
        epoch: Int = 1,
    ): UUID =
        UUID.randomUUID().also { id ->
            owner.update(
                "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, ceremony_id, factor_epoch, authority_id, " +
                    "authorization_id, authorization_revision, backend_client_id, generation, created_at, expires_at) VALUES (?, " +
                    "'consent', ?, ?, ?, ?, ?, gen_random_uuid(), 1, ?, 0, now(), now() + INTERVAL '15 minutes')",
                id,
                browser,
                member,
                signIn,
                epoch,
                authority,
                delegate,
            )
        }

    fun familyState(id: UUID): String? =
        owner.queryForObject(
            "SELECT state || ':' || coalesce(close_cause, '-') FROM public.oauth_families WHERE id = ?",
            String::class.java,
            id,
        )

    fun authorityState(id: UUID): String? =
        owner.queryForObject(
            "SELECT state || ':' || coalesce(end_cause, '-') FROM public.oauth_system_origin_authorities WHERE id = ?",
            String::class.java,
            id,
        )

    fun receipt(id: UUID): Map<String, Any?> =
        owner.queryForMap("SELECT state, attempts, lease_id FROM public.oauth_revocations WHERE id = ?", id)

    /** Makes every waiting receipt due now, as its elapsed delay would. */
    fun expedite() {
        owner.update("UPDATE public.oauth_revocations SET next_attempt_at = clock_timestamp() - INTERVAL '1 second'")
    }

    private fun client(
        profile: String,
        kind: String,
    ): UUID =
        UUID.randomUUID().also { id ->
            val origin = ORIGIN.takeIf { kind == "browser" }
            val redirects = if (kind == "browser") "[\"$REDIRECT\"]" else "[]"
            owner.update(
                "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                    "owner_epoch) VALUES (?, ?, ?, 'Synthetic', ?, ?, CAST(? AS jsonb), ?, 1)",
                id,
                profile,
                kind,
                RESOURCE,
                origin,
                redirects,
                member,
            )
        }

    private fun seedEntry() {
        val provider = UUID.randomUUID()
        owner.update(
            "INSERT INTO public.auth_providers (id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, " +
                "discovery_uri, jwks_uri, client_id, credential_ref, owner_id, callback_uri) VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, " +
                "'Lineage', ?, 'https://idp.example.test/d', 'https://idp.example.test/k', 'client', 'ref', 'owner', ?)",
            provider,
            "lineage-${provider.toString().take(SLUG_CHARS)}",
            "https://idp.example.test/$provider",
            "https://dp.example.test/login/oauth2/code/lineage",
        )
        val approval = UUID.randomUUID()
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) VALUES (?, 'system', ?, 1, 'browser', ?, ?, ?)",
            approval,
            provider,
            ORIGIN,
            REDIRECT,
            member,
        )
        owner.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', 1, ?, 1, ?)",
            entry,
            browser,
            approval,
            provider,
            RESOURCE,
        )
    }

    private companion object {
        const val ORIGIN = "https://lineage.example.test"
        const val REDIRECT = "https://lineage.example.test/cb"
        const val RESOURCE = "https://dp.example.test/api/v1/data/lineage"
        const val SLUG_CHARS = 8
    }
}
