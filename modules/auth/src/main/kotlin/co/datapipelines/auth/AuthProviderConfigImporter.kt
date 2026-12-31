package co.datapipelines.auth

import com.fasterxml.jackson.databind.ObjectMapper
import org.slf4j.LoggerFactory
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

/**
 * One-time serialized startup import of `datapipelines.auth.oidc.providers` into
 * `public.auth_providers` with restart drift detection (#1293 §A.1, V77).
 */
class AuthProviderConfigImporter(
    private val repository: AuthProviderRepository,
    private val authProperties: AuthProperties,
    private val metadataHttpClient: ProviderMetadataHttpClient,
    private val secretSealer: SecretSealer?,
    private val objectMapper: ObjectMapper,
    transactionManager: PlatformTransactionManager,
    private val clock: () -> Instant = Instant::now,
    private val namespaceAdapter: ProviderNamespaceAdapter = ProviderNamespaceAdapter.DEFAULT,
) : SmartInitializingSingleton {
    private val log = LoggerFactory.getLogger(AuthProviderConfigImporter::class.java)
    private val tx = TransactionTemplate(transactionManager)

    data class ImportSummary(
        val importedCount: Int,
        val alreadyCompleted: Boolean,
        val driftDetected: Boolean,
        val configDigest: String,
    )

    override fun afterSingletonsInstantiated() {
        if (secretSealer == null) return
        importOnceOrCheckDrift()
    }

    fun importOnceOrCheckDrift(): ImportSummary {
        val enabledProviders = effectiveProviders()
        val digest = configDigest(enabledProviders)
        // Obtain remote discovery/JWKS metadata BEFORE acquiring the registry lock (#1337 §A.1),
        // then recheck the initialized state under the lock.
        val prepared = if (repository.isRegistryInitialized()) null else prepare(enabledProviders)
        return tx.execute {
            repository.ensureRegistryStateSeeded()
            val state = repository.lockRegistryStateForUpdate()
            if (state.initialized) {
                handleSubsequentBoot(state, digest)
            } else {
                // The marker only ever moves to initialized, so a set marker that reads unset here is a damaged registry.
                handleInitialImport(checkNotNull(prepared) { "The provider registry lost its import marker during startup" }, digest)
            }
        }
    }

    private fun prepare(providers: List<AuthProperties.Provider>): List<BuiltProvider> {
        // #1337 r17 X3 rule 1: the validated configuration cannot name a reserved provider, and the importer is still a
        // writer, so it inserts none (V78's trigger would refuse the row; nothing is fetched for it either).
        val importable =
            providers.filter { provider ->
                (provider.name !in UserService.RESERVED_PROVIDER_NAMES).also { allowed ->
                    if (!allowed) log.warn("OIDC provider '{}' not imported: the name is reserved", provider.name)
                }
            }
        if (importable.isEmpty()) return emptyList()
        val baseUrl = requireBaseUrl()
        val now = clock()
        return importable.map { buildProviderRow(it, baseUrl, now) }
    }

    private fun handleSubsequentBoot(
        state: AuthRegistryStateRow,
        currentDigest: String,
    ): ImportSummary {
        val drifted = state.configImportDigest != null && state.configImportDigest != currentDigest
        val summary = "config_digest:$currentDigest"
        if (drifted) {
            val isNewDrift = !state.configDriftDetected || state.configDriftSummary != summary
            repository.recordConfigDrift(detected = true, summary = summary)
            if (isNewDrift) {
                log.warn(
                    "Startup auth provider config differs from the one-time registry import; " +
                        "keeping persisted registry state without overwriting or resurrecting providers",
                )
                repository.appendAudit(
                    correlationId = UUID.randomUUID(),
                    actorUserId = null,
                    providerId = null,
                    action = "provider.config_drift",
                    outcome = "CONFLICT",
                    reasonCode = "config_drift_detected",
                    beforeRevision = state.registryRevision,
                    afterRevision = state.registryRevision,
                    details = mapOf("imported_digest" to state.configImportDigest, "current_digest" to currentDigest),
                )
            }
        } else if (state.configDriftDetected) {
            repository.recordConfigDrift(detected = false, summary = null)
        }
        return ImportSummary(
            importedCount = 0,
            alreadyCompleted = true,
            driftDetected = drifted,
            configDigest = currentDigest,
        )
    }

    private fun handleInitialImport(
        prepared: List<BuiltProvider>,
        digest: String,
    ): ImportSummary {
        if (prepared.isEmpty()) {
            if (!authProperties.local.enabled) {
                error(
                    "No OIDC providers configured. Set datapipelines.auth.oidc.providers in config, " +
                        "or enable local accounts (datapipelines.auth.local.enabled).",
                )
            }
            log.info("No OIDC providers configured; local password accounts are enabled (auth.md §5A)")
            repository.markConfigImported(digest)
            return ImportSummary(importedCount = 0, alreadyCompleted = false, driftDetected = false, configDigest = digest)
        }
        val now = clock()
        var imported = 0
        for (built in prepared.filter { it.row.registrationId !in UserService.RESERVED_PROVIDER_NAMES }) {
            if (repository.findProviderByRegistrationId(built.row.registrationId) != null) continue
            val inserted = repository.insertProvider(built.row)
            repository.insertProviderVersion(
                providerId = inserted.id,
                revision = inserted.revision,
                metadataDigest = built.metadataDigest,
                metadataMap = built.metadataMap,
                jwksDigest = built.jwksDigest,
                validatedAt = now,
                expiresAt = inserted.metadataExpiresAt,
            )
            val pinned = PinnedProviderMetadata(inserted.currentVersion, built.metadataDigest, built.metadataMap["issuer"] as String?)
            val evidence = namespaceAdapter.evidenceFor(inserted, pinned)
            val resolution = AuthProviderNamespaceResolver.resolveNamespace(null, inserted, evidence)
            val nsRow = repository.upsertProviderNamespace(AuthProviderNamespaceResolver.toNamespaceRow(inserted, resolution, now))
            repository.appendAudit(
                correlationId = UUID.randomUUID(),
                actorUserId = null,
                providerId = inserted.id,
                action = "provider.config_import",
                outcome = "ALLOWED",
                reasonCode = "config_imported",
                beforeRevision = null,
                afterRevision = inserted.revision,
                details =
                    mapOf(
                        "registration_id" to inserted.registrationId,
                        "protocol" to inserted.protocol,
                        "namespace_kind" to nsRow.namespaceKind.wire,
                        "namespace_state" to nsRow.state,
                    ),
            )
            imported++
        }
        repository.markConfigImported(digest)
        return ImportSummary(importedCount = imported, alreadyCompleted = false, driftDetected = false, configDigest = digest)
    }

    private data class BuiltProvider(
        val row: AuthProviderRow,
        val metadataMap: Map<String, Any?>,
        val metadataDigest: String,
        val jwksDigest: String?,
    )

    private fun buildProviderRow(
        p: AuthProperties.Provider,
        baseUrl: String,
        now: Instant,
    ): BuiltProvider {
        require(p.name.isNotBlank()) { "Each OIDC provider requires a non-blank 'name' (auth.md §11.1)" }
        val providerId = UUID.randomUUID()
        val callbackUri = "$baseUrl/login/oauth2/code/${p.name}"
        val sealer = checkNotNull(secretSealer) { "SecretSealer bean is required to import provider credentials" }
        val sealedSecret = p.clientSecret.takeIf { it.isNotEmpty() }?.let { sealer.seal(it, providerId.toString()) }
        val keyVersion = sealedSecret?.let { sealer.currentKeyVersion() }
        val credRef = "sealed:provider:$providerId:v1"
        return when (p.protocol) {
            AuthProperties.Provider.PROTOCOL_OIDC -> buildOidcRow(providerId, p, callbackUri, credRef, sealedSecret, keyVersion, now)

            AuthProperties.Provider.PROTOCOL_OAUTH2 -> buildOAuth2Row(providerId, p, callbackUri, credRef, sealedSecret, keyVersion, now)

            else -> throw IllegalArgumentException(
                "Provider '${p.name}': protocol '${p.protocol}' is not one of " +
                    "${AuthProperties.Provider.PROTOCOL_OIDC}, ${AuthProperties.Provider.PROTOCOL_OAUTH2}",
            )
        }
    }

    private fun canonicalOrigins(provider: AuthProperties.Provider): Set<String> =
        provider.approvedOrigins.mapTo(sortedSetOf()) { raw ->
            // URI accepts an empty port and the HTTP client treats zero as the scheme default.
            val uri = runCatching { URI(raw.trim()) }.getOrNull()
            require(uri != null && !uri.rawAuthority.orEmpty().endsWith(':') && (uri.port == -1 || uri.port in 1..MAX_PORT)) {
                "Provider '${provider.name}' requires approved-origins with no port or a port from 1 to $MAX_PORT"
            }
            metadataHttpClient.canonicalizeOrigin(raw)
        }

    private fun discover(
        provider: AuthProperties.Provider,
        discoveryUri: String,
        origins: Set<String>,
    ): PinnedOidcMetadata =
        try {
            metadataHttpClient.fetchOidcMetadata(provider.issuerUri, discoveryUri, origins)
        } catch (failure: ProviderMetadataException) {
            if (failure.reasonCode != "origin_not_allowlisted") throw failure
            throw ProviderMetadataException(
                failure.reasonCode,
                "${failure.message}. Provider '${provider.name}': " +
                    "add the origin to `approved-origins` of this entry (configuration.md §3.4)",
                failure,
            )
        }

    @Suppress("LongParameterList")
    private fun buildOidcRow(
        providerId: UUID,
        p: AuthProperties.Provider,
        callbackUri: String,
        credRef: String,
        sealedSecret: ByteArray?,
        keyVersion: Int?,
        now: Instant,
    ): BuiltProvider {
        require(p.issuerUri.isNotBlank()) { "OIDC provider '${p.name}' requires an 'issuer-uri'" }
        val issuerOrigin = metadataHttpClient.extractOrigin(p.issuerUri)
        val discoveryUri = metadataHttpClient.discoveryUriForIssuer(p.issuerUri)
        val origins = canonicalOrigins(p) + issuerOrigin
        val pinned = discover(p, discoveryUri, origins)
        val row =
            AuthProviderRow(
                id = providerId,
                registrationId = p.name,
                protocol = AuthProviderRow.PROTOCOL_OIDC,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = true,
                displayName = p.displayName?.takeIf { it.isNotBlank() } ?: p.name,
                issuerUri = pinned.issuerUri,
                discoveryUri = pinned.discoveryUri,
                jwksUri = pinned.jwksUri,
                authorizationUri = pinned.authorizationUri,
                tokenUri = pinned.tokenUri,
                userInfoUri = pinned.userInfoUri,
                userNameAttribute = "sub",
                emailsUri = null,
                scopes = listOf("openid", "profile", "email"),
                pictureHosts = p.pictureHosts,
                trustEmailWithoutVerifiedClaim = p.trustEmailWithoutVerifiedClaim,
                approvedRedirects = listOf(callbackUri),
                approvedOrigins = origins.sorted(),
                callbackUri = callbackUri,
                clientId = p.clientId,
                credentialRef = credRef,
                credentialVersion = 1,
                clientSecretSealed = sealedSecret,
                encryptionKeyVersion = keyVersion,
                ownerId = SYSTEM_IMPORT_ACTOR,
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = pinned.expiresAt,
                revokedAt = null,
                createdAt = now,
                updatedAt = now,
            )
        val meta =
            mapOf(
                "issuer" to pinned.issuerUri,
                "discovery_uri" to pinned.discoveryUri,
                "authorization_endpoint" to pinned.authorizationUri,
                "token_endpoint" to pinned.tokenUri,
                "jwks_uri" to pinned.jwksUri,
                "userinfo_endpoint" to pinned.userInfoUri,
            )
        return BuiltProvider(row, meta, pinned.metadataDigest, pinned.jwksDigest)
    }

    @Suppress("LongParameterList")
    private fun buildOAuth2Row(
        providerId: UUID,
        p: AuthProperties.Provider,
        callbackUri: String,
        credRef: String,
        sealedSecret: ByteArray?,
        keyVersion: Int?,
        now: Instant,
    ): BuiltProvider {
        val origins = validateAndCollectOAuth2Origins(p)
        val row =
            AuthProviderRow(
                id = providerId,
                registrationId = p.name,
                protocol = AuthProviderRow.PROTOCOL_OAUTH2,
                state = AuthProviderRow.STATE_ACTIVE,
                systemEnabled = true,
                displayName = p.displayName?.takeIf { it.isNotBlank() } ?: p.name,
                issuerUri = null,
                discoveryUri = null,
                jwksUri = null,
                authorizationUri = p.authorizationUri,
                tokenUri = p.tokenUri,
                userInfoUri = p.userInfoUri,
                userNameAttribute = p.userNameAttribute,
                emailsUri = p.emailsUri?.takeIf { it.isNotBlank() },
                scopes = p.scopes,
                pictureHosts = p.pictureHosts,
                trustEmailWithoutVerifiedClaim = p.trustEmailWithoutVerifiedClaim,
                approvedRedirects = listOf(callbackUri),
                approvedOrigins = origins,
                callbackUri = callbackUri,
                clientId = p.clientId,
                credentialRef = credRef,
                credentialVersion = 1,
                clientSecretSealed = sealedSecret,
                encryptionKeyVersion = keyVersion,
                ownerId = SYSTEM_IMPORT_ACTOR,
                currentVersion = 1L,
                revision = 1L,
                metadataExpiresAt = null,
                revokedAt = null,
                createdAt = now,
                updatedAt = now,
            )
        val meta = oauth2MetadataMap(p)
        return BuiltProvider(row, meta, sha256Hex(objectMapper.writeValueAsBytes(meta)), null)
    }

    private fun validateAndCollectOAuth2Origins(p: AuthProperties.Provider): List<String> {
        mapOf(
            "authorization-uri" to p.authorizationUri,
            "token-uri" to p.tokenUri,
            "user-info-uri" to p.userInfoUri,
            "user-name-attribute" to p.userNameAttribute,
        ).forEach { (key, value) -> require(value.isNotBlank()) { "OAuth 2.0 provider '${p.name}' requires '$key'" } }
        require(p.scopes.isNotEmpty()) { "OAuth 2.0 provider '${p.name}' requires 'scopes'" }
        require(p.scopes.none { it.equals("openid", ignoreCase = true) }) {
            "OAuth 2.0 provider '${p.name}' must not request the 'openid' scope (that is protocol: oidc)"
        }
        return buildSet {
            add(metadataHttpClient.extractOrigin(p.authorizationUri))
            add(metadataHttpClient.extractOrigin(p.tokenUri))
            add(metadataHttpClient.extractOrigin(p.userInfoUri))
            p.emailsUri?.takeIf { it.isNotBlank() }?.let { add(metadataHttpClient.extractOrigin(it)) }
        }.sorted()
    }

    private fun oauth2MetadataMap(p: AuthProperties.Provider): Map<String, Any?> =
        mapOf(
            "protocol" to "oauth2",
            "authorization_uri" to p.authorizationUri,
            "token_uri" to p.tokenUri,
            "user_info_uri" to p.userInfoUri,
            "emails_uri" to p.emailsUri,
        )

    private fun effectiveProviders(): List<AuthProperties.Provider> =
        authProperties.oidc.providers.filter { provider ->
            if (!provider.isEnabled) {
                log.warn(
                    "OIDC provider '{}' ignored: client-id is empty (set its client-id or remove the entry)",
                    provider.name.ifBlank { "<unnamed>" },
                )
                false
            } else {
                true
            }
        }

    private fun requireBaseUrl(): String {
        val configured = authProperties.baseUrl?.trim().orEmpty()
        check(configured.isNotEmpty()) {
            "datapipelines.auth.base-url must be set when OIDC providers are configured " +
                "(auth.md §5.2 / configuration.md §3.4): OIDC redirect URIs are built absolutely from it, " +
                "never from request headers."
        }
        return configured.trimEnd('/')
    }

    private fun configDigest(providers: List<AuthProperties.Provider>): String {
        val canonical =
            providers.sortedBy { it.name }.map { p ->
                linkedMapOf(
                    "name" to p.name,
                    "protocol" to p.protocol,
                    "client_id" to p.clientId,
                    "client_secret_sha256" to sha256Hex(p.clientSecret.toByteArray(Charsets.UTF_8)),
                    "issuer_uri" to p.issuerUri,
                    "authorization_uri" to p.authorizationUri,
                    "token_uri" to p.tokenUri,
                    "user_info_uri" to p.userInfoUri,
                    "user_name_attribute" to p.userNameAttribute,
                    "scopes" to p.scopes,
                    "emails_uri" to p.emailsUri,
                    "display_name" to p.displayName,
                    "trust_email_without_verified_claim" to p.trustEmailWithoutVerifiedClaim,
                    "picture_hosts" to p.pictureHosts,
                ).apply {
                    // Keep the original digest byte-for-byte for installations without extra origins.
                    if (p.approvedOrigins.isNotEmpty()) put("approved_origins", canonicalOrigins(p).toList())
                }
            }
        val payload =
            linkedMapOf(
                "base_url" to (authProperties.baseUrl?.trim()?.trimEnd('/') ?: ""),
                "providers" to canonical,
            )
        return sha256Hex(objectMapper.writeValueAsBytes(payload))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest
            .getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    companion object {
        private const val MAX_PORT = 65535
        const val SYSTEM_IMPORT_ACTOR = "system:config_import"
    }
}
