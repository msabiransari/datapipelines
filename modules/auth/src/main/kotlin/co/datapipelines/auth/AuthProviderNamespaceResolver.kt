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
 * Trusted provider-adapter evidence establishing a provider's identity namespace and subject rule.
 * Supplied only by reviewed server-side adapters, never from caller request bodies (#1337 §A.1).
 */
sealed interface ProviderNamespaceAdapterEvidence {
    /** Standard OIDC provider whose canonical identity space is `(oidc_issuer, issuer_uri, sub)`. */
    data class OidcContract(
        val contractVersion: String = DEFAULT_OIDC_RULE,
        val subjectScope: String = "public",
        val pairwiseByClientId: Boolean = false,
    ) : ProviderNamespaceAdapterEvidence

    /** Independent OAuth 2.0 provider whose canonical identity space is its immutable provider UUID. */
    data class IndependentOAuth2Contract(
        val contractVersion: String = DEFAULT_OAUTH2_RULE,
        val providerAdapterId: String = "oauth2:independent",
        val endpointsPinned: Set<String> = emptySet(),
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
        const val DEFAULT_OAUTH2_RULE = "oauth2:independent:v1"
    }
}

/** Supplies server-side adapter evidence for a proposed provider trust row (#1337 §A.1). */
fun interface ProviderNamespaceAdapter {
    fun evidenceFor(proposedTrust: AuthProviderRow): ProviderNamespaceAdapterEvidence

    companion object {
        /** Production default: standard OIDC issuer contract or independent OAuth 2.0 provider contract. */
        val DEFAULT: ProviderNamespaceAdapter =
            ProviderNamespaceAdapter { row ->
                when (row.protocol) {
                    AuthProviderRow.PROTOCOL_OIDC -> {
                        if (row.issuerUri.isNullOrBlank() || row.discoveryUri.isNullOrBlank() || row.jwksUri.isNullOrBlank()) {
                            ProviderNamespaceAdapterEvidence.Unclassified
                        } else {
                            ProviderNamespaceAdapterEvidence.OidcContract()
                        }
                    }

                    AuthProviderRow.PROTOCOL_OAUTH2 -> {
                        val authUri = row.authorizationUri?.takeIf { it.isNotBlank() }
                        val tokenUri = row.tokenUri?.takeIf { it.isNotBlank() }
                        val userInfoUri = row.userInfoUri?.takeIf { it.isNotBlank() }
                        val nameAttr = row.userNameAttribute?.takeIf { it.isNotBlank() }
                        if (authUri == null || tokenUri == null || userInfoUri == null || nameAttr == null) {
                            ProviderNamespaceAdapterEvidence.Unclassified
                        } else {
                            ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract(
                                endpointsPinned = setOf(authUri, tokenUri, userInfoUri),
                            )
                        }
                    }

                    else -> {
                        ProviderNamespaceAdapterEvidence.Unclassified
                    }
                }
            }
    }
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
                    evidenceRevision = "oidc:${contract.contractVersion}:rev:${proposed.revision}",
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
        val endpointsMatch =
            contract.endpointsPinned.isEmpty() ||
                (
                    proposed.authorizationUri in contract.endpointsPinned &&
                        proposed.tokenUri in contract.endpointsPinned &&
                        proposed.userInfoUri in contract.endpointsPinned
                )
        return when {
            proposed.protocol != AuthProviderRow.PROTOCOL_OAUTH2 || proposed.issuerUri != null -> {
                disputed("oauth2_protocol_mismatch", contract.contractVersion, proposed.revision)
            }

            !endpointsMatch -> {
                disputed("oauth2_endpoint_pin_mismatch", contract.contractVersion, proposed.revision)
            }

            current != null && contract.pairwiseByClientId && current.clientId != proposed.clientId -> {
                disputed("client_id_changes_subject_space", contract.contractVersion, proposed.revision)
            }

            else -> {
                NamespaceResolution.VerifiedNamespace(
                    namespaceKind = NamespaceKind.OAUTH2_PROVIDER,
                    namespaceValue = proposed.id.toString(),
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
