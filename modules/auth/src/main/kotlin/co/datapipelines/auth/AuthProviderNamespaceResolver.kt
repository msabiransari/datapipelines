package co.datapipelines.auth

import java.time.Instant
import java.util.UUID

/** Canonical identity namespace kind stored in `public.auth_provider_namespaces` (#1337, V78). */
enum class NamespaceKind(
    val wire: String,
) {
    OIDC_ISSUER("oidc_issuer"),
    OAUTH2_PROVIDER("oauth2_provider"),
    UNCLASSIFIED("unclassified"),
    ;

    companion object {
        fun fromWire(value: String): NamespaceKind =
            entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("Unknown namespace kind '$value'")
    }
}

/** Persisted row of `public.auth_provider_namespaces` keyed by `(provider_id, provider_revision)` (#1337, V78). */
data class AuthProviderNamespaceRow(
    val providerId: UUID,
    val providerRevision: Long,
    val namespaceKind: NamespaceKind,
    val namespaceValue: String,
    val subjectRuleId: String,
    val evidenceRevision: String,
    val state: String,
    val createdAt: Instant,
    val updatedAt: Instant,
) {
    val isVerified: Boolean
        get() = state == STATE_VERIFIED && namespaceKind != NamespaceKind.UNCLASSIFIED

    companion object {
        const val STATE_VERIFIED = "VERIFIED"
        const val STATE_DISPUTED = "DISPUTED"
        const val STATE_QUARANTINED = "QUARANTINED"
    }
}

/** One credential space in which at least one subject is reserved, whatever the binding's state. */
data class ReservedNamespace(
    val kind: NamespaceKind,
    val value: String,
)

/**
 * The validated metadata pin of one provider version (the #1293 `public.auth_provider_versions` row): its version number,
 * the digest of the metadata that was validated, and the issuer that metadata named. Null issuer for OAuth 2.0.
 */
data class PinnedProviderMetadata(
    val version: Long,
    val metadataDigest: String,
    val issuer: String?,
)

/**
 * Trusted provider-adapter evidence establishing a provider's identity namespace and subject rule.
 * Supplied only by reviewed server-side adapters, never from caller request bodies (#1337 §A.1).
 */
sealed interface ProviderNamespaceAdapterEvidence {
    /**
     * Standard OIDC provider whose canonical identity space is `(oidc_issuer, issuer_uri, sub)`. [metadataPin] names the
     * validated discovery metadata (version and digest) the issuer was read from; the evidence revision carries it.
     *
     * OIDC Core allows a pairwise `sub`, one that differs per client, and the pinned metadata does not say which kind the
     * provider issues. So the contract claims nothing about it by default: a changed client ID is treated as a changed
     * subject space (#1337 r4 E7). Only evidence that the subjects do not depend on the client may set
     * [pairwiseByClientId] to false.
     */
    data class OidcContract(
        val contractVersion: String = DEFAULT_OIDC_RULE,
        val subjectScope: String = SCOPE_PER_CLIENT,
        val pairwiseByClientId: Boolean = true,
        val metadataPin: String? = null,
    ) : ProviderNamespaceAdapterEvidence

    /**
     * A reviewed provider-specific OAuth 2.0 contract (#1337 r3 D2): the service's subjects form their own space, but only
     * for exactly these endpoints and this subject attribute. The space is the identity service's, not one registration's:
     * every registration that matches the contract shares the namespace value [providerAdapterId] (#1337 r11 D1), so a second
     * registration of the same service can never mint the same person a second credential.
     *
     * [emailsUri] is the one endpoint whose answer is email evidence for this contract (#1337 r11 D2): a row that names no
     * emails endpoint gets no email evidence, and a row that names any other does not match the contract.
     */
    data class IndependentOAuth2Contract(
        val contractVersion: String,
        val providerAdapterId: String,
        val authorizationUri: String,
        val tokenUri: String,
        val userInfoUri: String,
        val subjectAttribute: String,
        val emailsUri: String? = null,
        val subjectScope: String = "provider_local",
        val pairwiseByClientId: Boolean = false,
    ) : ProviderNamespaceAdapterEvidence

    /**
     * Reviewed provider-specific alias contract proving an OAuth 2.0 registration shares an OIDC issuer's
     * exact canonical `sub` space for pinned endpoints, client IDs and trust digest.
     */
    data class VerifiedOidcAliasContract(
        val adapterId: String,
        val contractVersion: String,
        val canonicalIssuerUri: String,
        val expectedAuthorizationUri: String,
        val expectedTokenUri: String,
        val expectedUserInfoUri: String,
        val expectedUserNameAttribute: String,
        val allowedClientIds: Set<String> = emptySet(),
        val subjectScope: String = "public",
        val trustPinDigest: String,
    ) : ProviderNamespaceAdapterEvidence

    /** Contested or incompatible mapping; keeps the provider quarantined and refuses trust splits. */
    data class DisputedEvidence(
        val reasonCode: String,
        val contractVersion: String = "disputed:v1",
    ) : ProviderNamespaceAdapterEvidence

    /** Unclassified provider lacking any reviewed contract; stays quarantined. */
    data object Unclassified : ProviderNamespaceAdapterEvidence

    companion object {
        const val DEFAULT_OIDC_RULE = "oidc:sub:v1"

        /** The subjects are known to be stable for one client only. */
        const val SCOPE_PER_CLIENT = "per_client"
    }
}

/**
 * Supplies server-side adapter evidence for a proposed provider trust row and the metadata pin it was validated under
 * (#1337 §A.1). The row says what is configured; only a reviewed contract says what its subjects mean.
 */
fun interface ProviderNamespaceAdapter {
    fun evidenceFor(
        proposedTrust: AuthProviderRow,
        pinned: PinnedProviderMetadata?,
    ): ProviderNamespaceAdapterEvidence

    companion object {
        /** Production adapter: the reviewed contracts shipped in [ReviewedProviderContracts], and nothing else. */
        val DEFAULT: ProviderNamespaceAdapter = ReviewedProviderContracts
    }
}

/**
 * The reviewed provider contracts pinned in code (#1337 r3 D2). Nothing in a request or the configuration can add one.
 *
 * - OIDC: the issuer of the provider's validated, pinned discovery metadata (the version row the provider names), with
 *   `sub` as the subject. A provider without that pin, or whose pin names another issuer, has no contract. The pin holds no
 *   evidence that subjects are independent of the client, so the client ID can not change while a credential is reserved.
 * - OAuth 2.0: GitHub, the one OAuth 2.0 provider the product documents (`docs/auth.md` §5.1), for its exact three
 *   endpoints, the subject attribute `id`, which does not depend on the client, and either no emails endpoint or exactly
 *   GitHub's. Every other OAuth 2.0 entry, and every alias, is [Unclassified] here.
 */
object ReviewedProviderContracts : ProviderNamespaceAdapter {
    const val GITHUB_CONTRACT = "oauth2:github:v1"
    const val GITHUB_AUTHORIZATION_URI = "https://github.com/login/oauth/authorize"
    const val GITHUB_TOKEN_URI = "https://github.com/login/oauth/access_token"
    const val GITHUB_USER_INFO_URI = "https://api.github.com/user"
    const val GITHUB_SUBJECT_ATTRIBUTE = "id"
    const val GITHUB_EMAILS_URI = "https://api.github.com/user/emails"

    val GITHUB: ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract =
        ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract(
            contractVersion = GITHUB_CONTRACT,
            providerAdapterId = "github",
            authorizationUri = GITHUB_AUTHORIZATION_URI,
            tokenUri = GITHUB_TOKEN_URI,
            userInfoUri = GITHUB_USER_INFO_URI,
            subjectAttribute = GITHUB_SUBJECT_ATTRIBUTE,
            emailsUri = GITHUB_EMAILS_URI,
        )

    override fun evidenceFor(
        proposedTrust: AuthProviderRow,
        pinned: PinnedProviderMetadata?,
    ): ProviderNamespaceAdapterEvidence =
        when (proposedTrust.protocol) {
            AuthProviderRow.PROTOCOL_OIDC -> oidcEvidence(proposedTrust, pinned)
            AuthProviderRow.PROTOCOL_OAUTH2 -> if (matchesGitHub(proposedTrust)) GITHUB else ProviderNamespaceAdapterEvidence.Unclassified
            else -> ProviderNamespaceAdapterEvidence.Unclassified
        }

    private fun oidcEvidence(
        row: AuthProviderRow,
        pinned: PinnedProviderMetadata?,
    ): ProviderNamespaceAdapterEvidence =
        when {
            pinned == null || pinned.issuer.isNullOrBlank() || row.issuerUri.isNullOrBlank() -> {
                ProviderNamespaceAdapterEvidence.Unclassified
            }

            pinned.issuer != row.issuerUri || pinned.version != row.currentVersion -> {
                ProviderNamespaceAdapterEvidence.DisputedEvidence("oidc_metadata_pin_mismatch")
            }

            else -> {
                ProviderNamespaceAdapterEvidence.OidcContract(metadataPin = "v${pinned.version}:${pinned.metadataDigest}")
            }
        }

    private fun matchesGitHub(row: AuthProviderRow): Boolean =
        row.issuerUri == null &&
            row.authorizationUri == GITHUB_AUTHORIZATION_URI &&
            row.tokenUri == GITHUB_TOKEN_URI &&
            row.userInfoUri == GITHUB_USER_INFO_URI &&
            row.userNameAttribute == GITHUB_SUBJECT_ATTRIBUTE &&
            (row.emailsUri == null || row.emailsUri == GITHUB_EMAILS_URI)
}

/** Result of resolving a provider's canonical identity namespace under trust pins (#1337 §A.1). */
sealed interface NamespaceResolution {
    data class VerifiedNamespace(
        val namespaceKind: NamespaceKind,
        val namespaceValue: String,
        val subjectRuleId: String,
        val evidenceRevision: String,
        val subjectScope: String,
        val pairwiseByClientId: Boolean,
    ) : NamespaceResolution

    data class Disputed(
        val reasonCode: String,
        val subjectRuleId: String,
        val evidenceRevision: String,
        val state: String = AuthProviderNamespaceRow.STATE_DISPUTED,
    ) : NamespaceResolution
}

/**
 * Resolves the canonical shared identity namespace for a provider revision from trusted server-side
 * adapter evidence (#1337 §A.1). Never compares emails, labels, URLs or sample subject strings.
 */
object AuthProviderNamespaceResolver {
    const val NAMESPACE_SPLIT_FORBIDDEN = "namespace_split_forbidden"

    fun resolveNamespace(
        current: AuthProviderRow?,
        proposedTrust: AuthProviderRow,
        adapterEvidence: ProviderNamespaceAdapterEvidence,
    ): NamespaceResolution =
        when (adapterEvidence) {
            is ProviderNamespaceAdapterEvidence.OidcContract -> {
                resolveOidc(current, proposedTrust, adapterEvidence)
            }

            is ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract -> {
                resolveIndependentOAuth2(current, proposedTrust, adapterEvidence)
            }

            is ProviderNamespaceAdapterEvidence.VerifiedOidcAliasContract -> {
                resolveOidcAlias(proposedTrust, adapterEvidence)
            }

            is ProviderNamespaceAdapterEvidence.DisputedEvidence -> {
                NamespaceResolution.Disputed(
                    reasonCode = adapterEvidence.reasonCode,
                    subjectRuleId = adapterEvidence.contractVersion,
                    evidenceRevision = "disputed:${adapterEvidence.contractVersion}:rev:${proposedTrust.revision}",
                    state = AuthProviderNamespaceRow.STATE_DISPUTED,
                )
            }

            ProviderNamespaceAdapterEvidence.Unclassified -> {
                NamespaceResolution.Disputed(
                    reasonCode = "unclassified_provider",
                    subjectRuleId = "unclassified:v1",
                    evidenceRevision = "unclassified:rev:${proposedTrust.revision}",
                    state = AuthProviderNamespaceRow.STATE_QUARANTINED,
                )
            }
        }

    fun toNamespaceRow(
        provider: AuthProviderRow,
        resolution: NamespaceResolution,
        now: Instant,
    ): AuthProviderNamespaceRow =
        when (resolution) {
            is NamespaceResolution.VerifiedNamespace -> {
                AuthProviderNamespaceRow(
                    providerId = provider.id,
                    providerRevision = provider.revision,
                    namespaceKind = resolution.namespaceKind,
                    namespaceValue = resolution.namespaceValue,
                    subjectRuleId = resolution.subjectRuleId,
                    evidenceRevision = resolution.evidenceRevision,
                    state = AuthProviderNamespaceRow.STATE_VERIFIED,
                    createdAt = now,
                    updatedAt = now,
                )
            }

            is NamespaceResolution.Disputed -> {
                AuthProviderNamespaceRow(
                    providerId = provider.id,
                    providerRevision = provider.revision,
                    namespaceKind = NamespaceKind.UNCLASSIFIED,
                    namespaceValue = "",
                    subjectRuleId = resolution.subjectRuleId,
                    evidenceRevision = resolution.evidenceRevision,
                    state = resolution.state,
                    createdAt = now,
                    updatedAt = now,
                )
            }
        }

    /**
     * Compares the [proposed] mapping with every credential space already [reserved] under this provider, tombstones
     * included. Returns the refusal reason when the change would dispute or split them, null when it may commit.
     */
    fun checkRevisionCompatibility(
        currentNamespace: AuthProviderNamespaceRow?,
        proposed: NamespaceResolution,
        reserved: Set<ReservedNamespace>,
    ): String? {
        if (reserved.isEmpty()) return null
        return when (proposed) {
            is NamespaceResolution.Disputed -> {
                proposed.reasonCode
            }

            is NamespaceResolution.VerifiedNamespace -> {
                val sameSpace = reserved.all { it == ReservedNamespace(proposed.namespaceKind, proposed.namespaceValue) }
                val sameRule = currentNamespace?.isVerified != true || currentNamespace.subjectRuleId == proposed.subjectRuleId
                if (sameSpace && sameRule) null else NAMESPACE_SPLIT_FORBIDDEN
            }
        }
    }

    private fun resolveOidc(
        current: AuthProviderRow?,
        proposed: AuthProviderRow,
        contract: ProviderNamespaceAdapterEvidence.OidcContract,
    ): NamespaceResolution {
        val issuer = proposed.issuerUri?.trim().orEmpty()
        return when {
            proposed.protocol != AuthProviderRow.PROTOCOL_OIDC || issuer.isEmpty() -> {
                disputed("oidc_issuer_missing", contract.contractVersion, proposed.revision)
            }

            current != null && contract.pairwiseByClientId && current.clientId != proposed.clientId -> {
                disputed("client_id_changes_subject_space", contract.contractVersion, proposed.revision)
            }

            else -> {
                NamespaceResolution.VerifiedNamespace(
                    namespaceKind = NamespaceKind.OIDC_ISSUER,
                    namespaceValue = issuer,
                    subjectRuleId = contract.contractVersion,
                    evidenceRevision =
                        contract.metadataPin?.let { "oidc:${contract.contractVersion}:metadata:$it" }
                            ?: "oidc:${contract.contractVersion}:rev:${proposed.revision}",
                    subjectScope = contract.subjectScope,
                    pairwiseByClientId = contract.pairwiseByClientId,
                )
            }
        }
    }

    private fun resolveIndependentOAuth2(
        current: AuthProviderRow?,
        proposed: AuthProviderRow,
        contract: ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract,
    ): NamespaceResolution {
        val pinsMatch =
            proposed.authorizationUri == contract.authorizationUri &&
                proposed.tokenUri == contract.tokenUri &&
                proposed.userInfoUri == contract.userInfoUri &&
                proposed.userNameAttribute == contract.subjectAttribute &&
                (proposed.emailsUri == null || proposed.emailsUri == contract.emailsUri)
        return when {
            proposed.protocol != AuthProviderRow.PROTOCOL_OAUTH2 || proposed.issuerUri != null -> {
                disputed("oauth2_protocol_mismatch", contract.contractVersion, proposed.revision)
            }

            !pinsMatch -> {
                disputed("oauth2_endpoint_pin_mismatch", contract.contractVersion, proposed.revision)
            }

            current != null && contract.pairwiseByClientId && current.clientId != proposed.clientId -> {
                disputed("client_id_changes_subject_space", contract.contractVersion, proposed.revision)
            }

            else -> {
                NamespaceResolution.VerifiedNamespace(
                    namespaceKind = NamespaceKind.OAUTH2_PROVIDER,
                    namespaceValue = contract.providerAdapterId,
                    subjectRuleId = contract.contractVersion,
                    evidenceRevision = "oauth2:${contract.providerAdapterId}:${contract.contractVersion}:rev:${proposed.revision}",
                    subjectScope = contract.subjectScope,
                    pairwiseByClientId = contract.pairwiseByClientId,
                )
            }
        }
    }

    private fun resolveOidcAlias(
        proposed: AuthProviderRow,
        contract: ProviderNamespaceAdapterEvidence.VerifiedOidcAliasContract,
    ): NamespaceResolution {
        val pinsMatch =
            proposed.protocol == AuthProviderRow.PROTOCOL_OAUTH2 &&
                contract.canonicalIssuerUri.isNotBlank() &&
                contract.trustPinDigest.isNotBlank() &&
                proposed.authorizationUri == contract.expectedAuthorizationUri &&
                proposed.tokenUri == contract.expectedTokenUri &&
                proposed.userInfoUri == contract.expectedUserInfoUri &&
                proposed.userNameAttribute == contract.expectedUserNameAttribute &&
                (contract.allowedClientIds.isEmpty() || proposed.clientId in contract.allowedClientIds)
        val ruleId = "${contract.adapterId}:${contract.contractVersion}"
        return if (!pinsMatch) {
            disputed("alias_contract_pin_mismatch", ruleId, proposed.revision)
        } else {
            NamespaceResolution.VerifiedNamespace(
                namespaceKind = NamespaceKind.OIDC_ISSUER,
                namespaceValue = contract.canonicalIssuerUri.trim(),
                subjectRuleId = ruleId,
                evidenceRevision = "alias:${contract.adapterId}:${contract.trustPinDigest}:rev:${proposed.revision}",
                subjectScope = contract.subjectScope,
                pairwiseByClientId = false,
            )
        }
    }

    private fun disputed(
        reason: String,
        ruleId: String,
        revision: Long,
    ): NamespaceResolution.Disputed =
        NamespaceResolution.Disputed(
            reasonCode = reason,
            subjectRuleId = ruleId,
            evidenceRevision = "disputed:$ruleId:rev:$revision",
        )
}
