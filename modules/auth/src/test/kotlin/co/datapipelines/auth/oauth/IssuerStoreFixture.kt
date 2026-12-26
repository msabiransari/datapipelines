package co.datapipelines.auth.oauth

import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.SharedPostgres
import co.datapipelines.auth.business.BusinessAuthSchema
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/** Seals reversibly and binds the context, so a value moved to another key or side does not open. */
internal object BoundSealer : SecretSealer {
    override fun seal(
        plaintext: String,
        aad: String,
    ): ByteArray = "$aad\n$plaintext".toByteArray()

    override fun open(
        sealed: ByteArray,
        aad: String,
    ): String {
        val text = String(sealed)
        check(text.startsWith("$aad\n")) { "sealed under another context" }
        return text.removePrefix("$aad\n")
    }
}

/**
 * One migrated scratch database for the issuer stores, read and written by the shipped runtime login (#1239, V81 and Business
 * V7): a browser client with its entry, a service client with its identity and key, and one member. Two foreign keys into the
 * write-admission tables are dropped here only; which decision or transition a row names is the application module's concern.
 */
internal class IssuerStoreFixture(
    database: String,
) {
    private val schema = BusinessAuthSchema.create(database)
    val owner = schema.migrator
    val jdbc = NamedParameterJdbcTemplate(schema.runtime)
    val transactions = TransactionTemplate(DataSourceTransactionManager(requireNotNull(schema.runtime.dataSource)))

    val member: UUID = SharedPostgres.insertHumanUser(owner, email = "issuer-member@example.test")
    val serviceUser: UUID = UUID.randomUUID()
    val workspace: UUID = UUID.randomUUID()
    val browser: UUID = client("serving_browser", "browser", ORIGIN, "[\"$REDIRECT\"]")
    val service: UUID = client("serving_service", "confidential", null, "[]")
    val entry: UUID = UUID.randomUUID()
    val admission: UUID = UUID.randomUUID()
    val serviceKey: RSAKey = RSAKeyGenerator(RSA_BITS).keyID("service-key").generate()

    val attempts = SystemAttemptRepository(jdbc)
    val codes = SystemCodeRepository(jdbc)
    val credentials = SystemCredentialRepository(jdbc)
    val grants = SystemGrantRepository(jdbc)
    val families = OauthFamilyRepository(jdbc, OauthSide.SYSTEM)
    val spentAssertions = OauthAssertionRepository(jdbc, OauthSide.SYSTEM)
    val keys = IssuerSigningKeyRepository(jdbc, OauthSide.SYSTEM)
    val issuer = IssuerSigningKeys(keys, IssuerKeyFactory(BoundSealer, OauthSide.SYSTEM))

    init {
        dropOutsideReferences()
        owner.update(
            "INSERT INTO public.workspaces (id, name, display_name, created_by) VALUES (?, 'issuer-stores', 'Stores', ?)",
            workspace,
            member,
        )
        owner.update("INSERT INTO public.workspace_members (workspace_id, user_id, role) VALUES (?, ?, 'author')", workspace, member)
        seedEntry()
        seedService()
        owner.update(
            "INSERT INTO public.oauth_system_admissions (id, client_id, subject_user_id, scope, workspace_id, role_ceiling) " +
                "VALUES (?, ?, ?, 'workspace', ?, 'author')",
            admission,
            browser,
            member,
            workspace,
        )
    }

    private fun dropOutsideReferences() {
        listOf("public", "business_auth").forEach { side ->
            listOf("oauth_revocation_targets" to "transition", "oauth_write_provenance" to "decision").forEach { (table, column) ->
                owner
                    .queryForList(
                        "SELECT conname FROM pg_constraint WHERE conrelid = '$side.$table'::regclass AND contype = 'f' " +
                            "AND conname LIKE '%_$column'",
                        String::class.java,
                    ).also { check(it.size == 1) { "$side.$table names one $column" } }
                    .forEach { owner.execute("ALTER TABLE $side.$table DROP CONSTRAINT $it") }
            }
        }
    }

    private fun client(
        profile: String,
        kind: String,
        origin: String?,
        redirects: String,
    ): UUID =
        UUID.randomUUID().also {
            owner.update(
                "INSERT INTO public.oauth_system_clients (id, profile, kind, label, resource, origin, redirects_json, owner_user_id, " +
                    "owner_epoch) VALUES (?, ?, ?, 'Synthetic', '$RESOURCE', ?, CAST(? AS jsonb), ?, 1)",
                it,
                profile,
                kind,
                origin,
                redirects,
                member,
            )
        }

    private fun seedEntry() {
        val approval = UUID.randomUUID()
        owner.update("UPDATE public.auth_providers SET system_enabled = TRUE WHERE id = ?", PROVIDER)
        val revision = owner.queryForObject("SELECT revision FROM public.auth_providers WHERE id = ?", Long::class.java, PROVIDER)
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id) VALUES (?, 'system', ?, ?, 'browser', '$ORIGIN', '$REDIRECT', ?)",
            approval,
            PROVIDER,
            revision,
            member,
        )
        owner.update(
            "INSERT INTO public.auth_system_entries (entry_id, client_id, client_revision, approval_id, approval_kind, " +
                "approval_revision, provider_id, provider_revision, audience) VALUES (?, ?, 1, ?, 'browser', 1, ?, ?, '$RESOURCE')",
            entry,
            browser,
            approval,
            PROVIDER,
            revision,
        )
    }

    private fun seedService() {
        owner.update(
            "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin, kind) " +
                "VALUES (?, 'issuer-service@example.test', 'Synthetic service', 'service', 'issuer-service', TRUE, FALSE, 'service')",
            serviceUser,
        )
        owner.update(
            "INSERT INTO public.oauth_system_services (id, client_id, user_id) VALUES (gen_random_uuid(), ?, ?)",
            service,
            serviceUser,
        )
        owner.update(
            "INSERT INTO public.oauth_system_service_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            service,
            serviceKey.keyID,
            serviceKey.toPublicJWK().toJSONString(),
        )
    }

    fun <T : Any> inTransaction(work: () -> T): T = requireNotNull(transactions.execute { work() })

    /** A live sign-in of the member. */
    fun signIn(epoch: Int = 1): SignInPin {
        val id = UUID.randomUUID()
        owner.update(
            "INSERT INTO public.oauth_system_ceremonies (id, member_id, origin, login_method, factor_epoch, created_at, expires_at) " +
                "VALUES (?, ?, 'https://dp.example', 'pwd', ?, now(), now() + INTERVAL '8 hours')",
            id,
            member,
            epoch,
        )
        return SignInPin(member, id, epoch)
    }

    /** A pending ordinary attempt behind a new locator. */
    fun attempt(ttlSeconds: Long = 600): Pair<String, NewSystemAttempt> {
        val locator = OpaqueSecrets.generate()
        val now = attempts.primaryNow()
        val attempt =
            NewSystemAttempt(
                id = UUID.randomUUID(),
                purpose = OauthPurpose.ORDINARY,
                locatorDigest = OpaqueSecrets.locatorDigest(locator),
                clientId = browser,
                clientIncarnation = 1,
                resource = RESOURCE,
                redirectUri = REDIRECT,
                origin = ORIGIN,
                stateSealed = "sealed".toByteArray(),
                encryptionKeyVersion = 1,
                codeChallenge = "c".repeat(CHALLENGE_CHARS),
                providerId = PROVIDER,
                entryId = entry,
                workspaceId = null,
                pinsJson = "{\"v\": 1}",
                authorizationEpoch = 1,
                createdAt = now,
                expiresAt = now.plusSeconds(ttlSeconds),
            )
        attempts.insert(attempt)
        return locator to attempt
    }

    /** A code issued to [signIn] from a completed attempt. */
    fun code(signIn: SignInPin): SystemCode {
        val (locator, _) = attempt()
        val challenge = UUID.randomUUID()
        check(attempts.bindLogin(OpaqueSecrets.locatorDigest(locator), challenge) && attempts.completeLogin(challenge, signIn))
        val stored = requireNotNull(attempts.findByLocator(OpaqueSecrets.locatorDigest(locator)))
        val id = UUID.randomUUID()
        val now = attempts.primaryNow()
        codes.insertOrdinary(
            NewSystemCode(
                id,
                OpaqueSecrets.codeDigest("$id"),
                stored,
                signIn,
                workspace,
                admission,
                "{}",
                now,
                now.plusSeconds(CODE_SECONDS),
            ),
        )
        return requireNotNull(codes.find(id))
    }

    /** A signer, created the way the first mint creates it. */
    fun signer(): IssuerKeyRow {
        if (keys.currentSigner() == null) inTransaction { keys.insertSigner(IssuerKeyFactory(BoundSealer, OauthSide.SYSTEM).prepare()) }
        return requireNotNull(keys.currentSigner()).key
    }

    /** The grant an exchange of a code of [signIn] leaves behind. */
    fun memberGrant(signIn: SignInPin): SystemGrantRow {
        val code = code(signIn)
        val family = UUID.randomUUID()
        val now = attempts.primaryNow()
        val end = now.plusSeconds(GRANT_SECONDS)
        grants.insertFamily(family, SystemGrantType.AUTHORIZATION_CODE, browser, member, signIn, now, end)
        check(codes.consume(code.id, family))
        val row =
            SystemGrantRow(
                id = UUID.randomUUID(),
                type = SystemGrantType.AUTHORIZATION_CODE,
                familyId = family,
                codeId = code.id,
                clientId = browser,
                clientIncarnation = 1,
                ownerUserId = member,
                ownerEpoch = 1,
                subjectUserId = member,
                audience = RESOURCE,
                scope = "workspace",
                workspaceId = workspace,
                role = "author",
                admissionId = admission,
                admissionRevision = 1,
                entry = GrantEntryPin(signIn, entry, PROVIDER),
                clientKid = null,
                signingKeyId = signer().id,
                pinsJson = "{}",
                authorizationEpoch = 1,
                issuedAt = now,
                expiresAt = end,
            )
        grants.insertGrant(row, listOf(authority(signIn)))
        return row
    }

    fun authorityKey(
        signIn: SignInPin,
        action: String = "dashboard.read",
    ) = OriginAuthorityKey(signIn, browser, entry, workspace, action, UUID.randomUUID(), "{}", OpaqueSecrets.codeDigest(action))

    fun authority(
        signIn: SignInPin,
        action: String = "dashboard.read",
    ): OriginAuthorityRow {
        val now = attempts.primaryNow()
        return inTransaction { grants.authorityFor(authorityKey(signIn, action), now, now.plusSeconds(GRANT_SECONDS)) }
    }

    /** Moves the row's life into the past by [interval], keeping its own length. */
    fun age(
        table: String,
        id: UUID,
        interval: String,
        created: String = "created_at",
    ) {
        owner
            .update(
                "UPDATE public.$table SET $created = $created - INTERVAL '$interval', " +
                    "expires_at = expires_at - INTERVAL '$interval' WHERE id = ?",
                id,
            ).also { check(it == 1) { "$table has the row to age" } }
    }

    fun count(
        table: String,
        where: String = "TRUE",
    ): Int = requireNotNull(owner.queryForObject("SELECT count(*) FROM $table WHERE $where", Int::class.java))

    companion object {
        const val ORIGIN = "https://app.example.test"
        const val REDIRECT = "https://app.example.test/cb"
        const val RESOURCE = "https://dp.example/api/system/v1/"
        val PROVIDER: UUID = BusinessAuthSchema.PROVIDER
        private const val RSA_BITS = 2048
        private const val CHALLENGE_CHARS = 43
        private const val CODE_SECONDS = 300L
        private const val GRANT_SECONDS = 900L
    }
}
