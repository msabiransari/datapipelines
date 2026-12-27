package co.datapipelines.application.transition

import co.datapipelines.application.SharedPostgres
import co.datapipelines.auth.oauth.OauthOrigin
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.auth.oauth.OauthTargetKind
import co.datapipelines.auth.oauth.OauthTrigger
import co.datapipelines.authorization.Digest32
import java.security.MessageDigest
import java.util.UUID

/** One System service client with an open family, one live grant and the issuer key that signed it (#1239, V81). */
internal class OauthClosureSeed {
    private val jdbc = SharedPostgres.ownerJdbc
    val clientId: UUID = UUID.randomUUID()
    val subjectId: UUID = UUID.randomUUID()
    val familyId: UUID = UUID.randomUUID()
    val grantId: UUID = UUID.randomUUID()
    private val keyId = UUID.randomUUID()
    val kid = "system-$keyId"

    init {
        jdbc.update("DELETE FROM public.oauth_grants")
        jdbc.update("DELETE FROM public.oauth_signing_keys")
        val owner = SharedPostgres.insertHumanUser(jdbc, email = "oauth-owner-$clientId@example.test")
        jdbc.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, ?, 'Synthetic service', 'service', ?, TRUE, FALSE, 'service')",
            subjectId,
            "oauth-service-$subjectId@example.test",
            "oauth-service-$subjectId",
        )
        jdbc.update(
            "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, owner_user_id, owner_epoch) " +
                "VALUES (?, 'mcp_service', 'confidential', 'Synthetic', '$RESOURCE', ?, 1)",
            clientId,
            owner,
        )
        val admission = UUID.randomUUID()
        jdbc.update(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope) VALUES (?, ?, ?, 'system')",
            admission,
            clientId,
            subjectId,
        )
        seedKey()
        seedFamily(owner, admission)
    }

    private fun seedKey() {
        jdbc.update(
            """
            INSERT INTO public.oauth_signing_keys (id, kid, jwt_type, state, public_jwk_json, private_key_sealed,
                encryption_key_version, authorization_epoch, created_at)
            VALUES (?, ?, 'dp-system+jwt', 'SIGNING', jsonb_build_object('kty', 'RSA', 'kid', ?::text), '\x01'::bytea, 1, 1, now())
            """.trimIndent(),
            keyId,
            kid,
            kid,
        )
    }

    private fun seedFamily(
        owner: UUID,
        admission: UUID,
    ) {
        jdbc.update(
            "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, created_at, expires_at) " +
                "VALUES (?, 'service', ?, ?, now(), now() + INTERVAL '15 minutes')",
            familyId,
            clientId,
            subjectId,
        )
        jdbc.update(
            """
            INSERT INTO public.oauth_grants (id, grant_type, family_id, client_id, client_incarnation, owner_user_id, owner_epoch,
                subject_user_id, principal_type, audience, scope, admission_id, admission_revision, client_kid, signing_key_id,
                pins_json, authorization_epoch, issued_at, expires_at)
            VALUES (?, 'client_credentials', ?, ?, 1, ?, 1, ?, 'service', '$RESOURCE', 'system', ?, 1, 'client-key', ?,
                '{}'::jsonb, 1, now(), now() + INTERVAL '15 minutes')
            """.trimIndent(),
            grantId,
            familyId,
            clientId,
            owner,
            subjectId,
            admission,
            keyId,
        )
    }

    /** Another open service family of the same client and subject, with no grant. */
    fun anotherFamily(): UUID =
        UUID.randomUUID().also { id ->
            jdbc.update(
                "INSERT INTO public.oauth_families (id, kind, client_id, subject_user_id, created_at, expires_at) " +
                    "VALUES (?, 'service', ?, ?, now(), now() + INTERVAL '15 minutes')",
                id,
                clientId,
                subjectId,
            )
        }

    /** The authenticated client's own revocation of its family; [cause] separates one command from another. */
    fun revoke(
        cause: String,
        trigger: OauthTrigger = OauthTrigger.TOKEN_REVOKE,
        origin: String = "client",
        clientId: UUID = this.clientId,
        familyId: UUID = this.familyId,
        revision: Long = 1,
        finalBatch: Boolean = true,
    ) = OauthClosureCommand(
        side = OauthSide.SYSTEM,
        namespace = "system",
        trigger = trigger,
        commandKey = digest("key:$cause"),
        originDigest = digest("origin:$origin"),
        origin = OauthOrigin("client", clientId = clientId, subjectId = subjectId),
        correlationId = "corr-$cause",
        targets = listOf(OauthClosureTarget(OauthTargetKind.SERVICE, familyId.toString(), revision)),
        finalBatch = finalBatch,
    )

    fun retireKey(cause: String) =
        OauthClosureCommand(
            side = OauthSide.SYSTEM,
            namespace = "system",
            trigger = OauthTrigger.SIGNING_KEY_RETIREMENT,
            commandKey = digest("key:$cause"),
            originDigest = digest("origin:host"),
            origin = OauthOrigin("host", operatorRef = "operator-1"),
            correlationId = "corr-$cause",
            targets = listOf(OauthClosureTarget(OauthTargetKind.SIGNING_KEY, kid, 1)),
        )

    fun family(): Map<String, Any?> =
        jdbc.queryForMap("SELECT state, close_cause, revision FROM public.oauth_families WHERE id = ?", familyId)

    fun grantState(): String? = jdbc.queryForObject("SELECT state FROM public.oauth_grants WHERE id = ?", String::class.java, grantId)

    fun receiptState(id: UUID): String? =
        jdbc.queryForObject("SELECT state FROM public.oauth_revocations WHERE id = ?", String::class.java, id)

    companion object {
        const val RESOURCE = "https://dp.example.test/api/v1/data/w"

        fun digest(text: String): Digest32 = Digest32.of(MessageDigest.getInstance("SHA-256").digest(text.toByteArray()))
    }
}
