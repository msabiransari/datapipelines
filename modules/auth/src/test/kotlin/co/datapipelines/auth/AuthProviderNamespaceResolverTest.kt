package co.datapipelines.auth

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/** Which provider mappings own a credential space, and which changes would split one (#1337). */
class AuthProviderNamespaceResolverTest {
    private val now = Instant.parse("2026-12-01T00:00:00Z")
    private val oidc =
        AuthProviderRow(
            id = UUID.randomUUID(),
            registrationId = "corp",
            protocol = AuthProviderRow.PROTOCOL_OIDC,
            state = AuthProviderRow.STATE_ACTIVE,
            systemEnabled = true,
            displayName = "Corp",
            issuerUri = "https://idp.example",
            discoveryUri = "https://idp.example/.well-known/openid-configuration",
            jwksUri = "https://idp.example/jwks",
            authorizationUri = "https://idp.example/authorize",
            tokenUri = "https://idp.example/token",
            userInfoUri = "https://idp.example/userinfo",
            userNameAttribute = "sub",
            emailsUri = null,
            scopes = listOf("openid"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = false,
            approvedRedirects = emptyList(),
            approvedOrigins = emptyList(),
            callbackUri = "https://app.example/login/oauth2/code/corp",
            clientId = "client-1",
            credentialRef = "ref",
            credentialVersion = 1,
            clientSecretSealed = null,
            encryptionKeyVersion = null,
            ownerId = "test",
            currentVersion = 1L,
            revision = 3L,
            metadataExpiresAt = null,
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )
    private val oauth2 = oidc.copy(protocol = AuthProviderRow.PROTOCOL_OAUTH2, issuerUri = null, discoveryUri = null, jwksUri = null)
    private val github =
        oauth2.copy(
            authorizationUri = ReviewedProviderContracts.GITHUB_AUTHORIZATION_URI,
            tokenUri = ReviewedProviderContracts.GITHUB_TOKEN_URI,
            userInfoUri = ReviewedProviderContracts.GITHUB_USER_INFO_URI,
            userNameAttribute = ReviewedProviderContracts.GITHUB_SUBJECT_ATTRIBUTE,
        )
    private val alias =
        ProviderNamespaceAdapterEvidence.VerifiedOidcAliasContract(
            adapterId = "corp-alias",
            contractVersion = "v1",
            canonicalIssuerUri = "https://idp.example",
            expectedAuthorizationUri = "https://idp.example/authorize",
            expectedTokenUri = "https://idp.example/token",
            expectedUserInfoUri = "https://idp.example/userinfo",
            expectedUserNameAttribute = "sub",
            allowedClientIds = setOf("client-1"),
            trustPinDigest = "digest",
        )

    @Test
    fun `the production adapter answers only from the reviewed contracts pinned in code`() {
        val adapter = ProviderNamespaceAdapter.DEFAULT
        val pin = PinnedProviderMetadata(1L, "d".repeat(64), "https://idp.example")
        val oidcEvidence = adapter.evidenceFor(oidc, pin).shouldBeInstanceOf<ProviderNamespaceAdapterEvidence.OidcContract>()
        verified(oidc, oidcEvidence).evidenceRevision shouldBe "oidc:oidc:sub:v1:metadata:v1:${"d".repeat(64)}"
        // The pin proves the issuer, not that subjects are the same for every client.
        disputed(oidc.copy(clientId = "client-2"), oidcEvidence, current = oidc).reasonCode shouldBe "client_id_changes_subject_space"
        adapter.evidenceFor(github, null) shouldBe ReviewedProviderContracts.GITHUB
        verified(github, ReviewedProviderContracts.GITHUB).namespaceKind shouldBe NamespaceKind.OAUTH2_PROVIDER
        verified(github.copy(clientId = "client-2"), ReviewedProviderContracts.GITHUB, current = github).namespaceKind shouldBe
            NamespaceKind.OAUTH2_PROVIDER

        // No pin, or a row of an unreviewed provider, is no contract whatever the row looks like.
        adapter.evidenceFor(oidc, null) shouldBe ProviderNamespaceAdapterEvidence.Unclassified
        adapter.evidenceFor(oauth2, null) shouldBe ProviderNamespaceAdapterEvidence.Unclassified
        listOf(
            github.copy(userNameAttribute = "login"),
            github.copy(tokenUri = "https://github.example/token"),
            github.copy(authorizationUri = ReviewedProviderContracts.GITHUB_TOKEN_URI),
            oidc.copy(protocol = "saml"),
        ).forEach { adapter.evidenceFor(it, pin) shouldBe ProviderNamespaceAdapterEvidence.Unclassified }
        // A pin naming another issuer, or another version than the row names, disputes the provider.
        listOf(pin.copy(issuer = "https://else.example"), pin.copy(version = 2L)).forEach {
            adapter.evidenceFor(oidc, it) shouldBe ProviderNamespaceAdapterEvidence.DisputedEvidence("oidc_metadata_pin_mismatch")
        }
    }

    @Test
    fun `an unclassified or disputed mapping owns no namespace`() {
        val unclassified = disputed(oidc, ProviderNamespaceAdapterEvidence.Unclassified)
        unclassified.reasonCode shouldBe "unclassified_provider"
        val row = AuthProviderNamespaceResolver.toNamespaceRow(oidc, unclassified, now)
        row.isVerified shouldBe false
        row.state shouldBe AuthProviderNamespaceRow.STATE_QUARANTINED
        row.namespaceKind shouldBe NamespaceKind.UNCLASSIFIED

        val contested = disputed(oidc, ProviderNamespaceAdapterEvidence.DisputedEvidence("subject_reuse"))
        contested.reasonCode shouldBe "subject_reuse"
        contested.state shouldBe AuthProviderNamespaceRow.STATE_DISPUTED
    }

    @Test
    fun `a protocol, endpoint or client that breaks its contract is disputed`() {
        val oidcContract = ProviderNamespaceAdapterEvidence.OidcContract()
        disputed(oidc.copy(issuerUri = " "), oidcContract).reasonCode shouldBe "oidc_issuer_missing"
        disputed(oauth2, oidcContract).reasonCode shouldBe "oidc_issuer_missing"
        val oauth2Contract = ReviewedProviderContracts.GITHUB
        disputed(oidc, oauth2Contract).reasonCode shouldBe "oauth2_protocol_mismatch"
        disputed(oauth2, oauth2Contract).reasonCode shouldBe "oauth2_endpoint_pin_mismatch"

        val renamed = "client-2"
        val independentOidc = oidcContract.copy(pairwiseByClientId = false)
        verified(oidc.copy(clientId = renamed), independentOidc, current = oidc).namespaceValue shouldBe "https://idp.example"
        disputed(oidc.copy(clientId = renamed), oidcContract, current = oidc).reasonCode shouldBe "client_id_changes_subject_space"
        val pairwiseOAuth2 = ReviewedProviderContracts.GITHUB.copy(pairwiseByClientId = true)
        disputed(github.copy(clientId = renamed), pairwiseOAuth2, current = github).reasonCode shouldBe "client_id_changes_subject_space"
        verified(oidc, oidcContract, current = oidc).namespaceValue shouldBe "https://idp.example"
    }

    @Test
    fun `an alias shares the issuer's space only while every pin of its contract matches`() {
        val resolved = verified(oauth2, alias)
        resolved.namespaceKind shouldBe NamespaceKind.OIDC_ISSUER
        resolved.namespaceValue shouldBe "https://idp.example"
        val broken =
            listOf(
                oidc,
                oauth2.copy(authorizationUri = "https://else.example"),
                oauth2.copy(tokenUri = "https://else.example"),
                oauth2.copy(userInfoUri = "https://else.example"),
                oauth2.copy(userNameAttribute = "id"),
                oauth2.copy(clientId = "client-2"),
            )
        broken.forEach { disputed(it, alias).reasonCode shouldBe "alias_contract_pin_mismatch" }
        disputed(oauth2, alias.copy(trustPinDigest = "")).reasonCode shouldBe "alias_contract_pin_mismatch"
    }

    @Test
    fun `a change may commit when no subject is reserved or when it keeps the space and its rule`() {
        val proposed = verified(oidc, ProviderNamespaceAdapterEvidence.OidcContract())
        val current = AuthProviderNamespaceResolver.toNamespaceRow(oidc, proposed, now)
        val same = setOf(ReservedNamespace(NamespaceKind.OIDC_ISSUER, "https://idp.example"))
        val other = setOf(ReservedNamespace(NamespaceKind.OIDC_ISSUER, "https://old.example"))
        val dispute = disputed(oidc, ProviderNamespaceAdapterEvidence.Unclassified)

        AuthProviderNamespaceResolver.checkRevisionCompatibility(current, dispute, emptySet()).shouldBeNull()
        AuthProviderNamespaceResolver.checkRevisionCompatibility(current, proposed, same).shouldBeNull()
        AuthProviderNamespaceResolver.checkRevisionCompatibility(null, proposed, same).shouldBeNull()
        AuthProviderNamespaceResolver.checkRevisionCompatibility(current, dispute, same) shouldBe "unclassified_provider"
        val split = AuthProviderNamespaceResolver.NAMESPACE_SPLIT_FORBIDDEN
        AuthProviderNamespaceResolver.checkRevisionCompatibility(current, proposed, other) shouldBe split
        val otherRule = current.copy(subjectRuleId = "oidc:oid:v1")
        AuthProviderNamespaceResolver.checkRevisionCompatibility(otherRule, proposed, same) shouldBe split
    }

    @Test
    fun `every registration of the reviewed GitHub contract shares one namespace that names no registration (#1337 r11 D1)`() {
        val adapter = ProviderNamespaceAdapter.DEFAULT
        val first = github.copy(id = UUID.randomUUID(), registrationId = "github")
        val second = github.copy(id = UUID.randomUUID(), registrationId = "github-team", clientId = "client-2", revision = 1L)
        val spaces =
            listOf(first, second).map {
                val space = verified(it, adapter.evidenceFor(it, null))
                ReservedNamespace(space.namespaceKind, space.namespaceValue)
            }
        spaces.distinct() shouldBe listOf(ReservedNamespace(NamespaceKind.OAUTH2_PROVIDER, "github"))
        spaces.forEach {
            it.value shouldNotContain first.id.toString()
            it.value shouldNotContain second.id.toString()
            it.value shouldNotContain ReviewedProviderContracts.GITHUB_CONTRACT
        }
        // An OIDC provider keeps its issuer, and an unrelated OAuth 2.0 provider still has no contract.
        verified(oidc, ProviderNamespaceAdapterEvidence.OidcContract()).namespaceValue shouldBe "https://idp.example"
        adapter.evidenceFor(oauth2, null) shouldBe ProviderNamespaceAdapterEvidence.Unclassified
    }

    @Test
    fun `a GitHub row matches the contract with no emails endpoint or with GitHub's own and no other (#1337 r11 D2)`() {
        val adapter = ProviderNamespaceAdapter.DEFAULT
        adapter.evidenceFor(github, null) shouldBe ReviewedProviderContracts.GITHUB
        adapter.evidenceFor(github.copy(emailsUri = ReviewedProviderContracts.GITHUB_EMAILS_URI), null) shouldBe
            ReviewedProviderContracts.GITHUB
        listOf("https://api.github.com/user/emails/", "https://evil.example/user/emails", "https://api.github.com/emails").forEach {
            adapter.evidenceFor(github.copy(emailsUri = it), null) shouldBe ProviderNamespaceAdapterEvidence.Unclassified
        }
        // The resolver holds the same pin when it is handed the contract for a row that names another endpoint.
        disputed(github.copy(emailsUri = "https://evil.example/emails"), ReviewedProviderContracts.GITHUB).reasonCode shouldBe
            "oauth2_endpoint_pin_mismatch"
    }

    @Test
    fun `a trust edit that moves a registration holding subjects into or out of the GitHub contract is refused`() {
        val adapter = ProviderNamespaceAdapter.DEFAULT
        val inContract = verified(github, adapter.evidenceFor(github, null))
        val current = AuthProviderNamespaceResolver.toNamespaceRow(github, inContract, now)
        val reserved = setOf(ReservedNamespace(NamespaceKind.OAUTH2_PROVIDER, inContract.namespaceValue))
        // Out: the edited row no longer matches the contract (another emails endpoint, another subject attribute).
        listOf(github.copy(emailsUri = "https://evil.example/emails"), github.copy(userNameAttribute = "login")).forEach {
            val out = resolve(it, adapter.evidenceFor(it, null), github)
            AuthProviderNamespaceResolver.checkRevisionCompatibility(current, out, reserved) shouldBe "unclassified_provider"
        }
        // In: an OIDC registration holding issuer subjects that is edited into the GitHub contract would move them.
        val issuerSpace = setOf(ReservedNamespace(NamespaceKind.OIDC_ISSUER, "https://idp.example"))
        val oidcCurrent =
            AuthProviderNamespaceResolver.toNamespaceRow(oidc, verified(oidc, ProviderNamespaceAdapterEvidence.OidcContract()), now)
        AuthProviderNamespaceResolver.checkRevisionCompatibility(oidcCurrent, inContract, issuerSpace) shouldBe
            AuthProviderNamespaceResolver.NAMESPACE_SPLIT_FORBIDDEN
        // Staying in the contract keeps the space and may commit.
        val renamed = verified(github.copy(clientId = "client-2"), ReviewedProviderContracts.GITHUB, current = github)
        AuthProviderNamespaceResolver.checkRevisionCompatibility(current, renamed, reserved).shouldBeNull()
    }

    @Test
    fun `stored words are read back exactly and an unknown one is refused`() {
        LoginSide.entries.forEach { LoginSide.fromWire(it.wire) shouldBe it }
        NamespaceKind.entries.forEach { NamespaceKind.fromWire(it.wire) shouldBe it }
        DirectoryReservationState.entries.forEach { DirectoryReservationState.fromWire(it.wire) shouldBe it }
        shouldThrow<IllegalArgumentException> { LoginSide.fromWire("SYSTEM") }
        shouldThrow<IllegalArgumentException> { NamespaceKind.fromWire("issuer") }
        shouldThrow<IllegalArgumentException> { DirectoryReservationState.fromWire("pending") }
    }

    @Test
    fun `directory rows print no address and no subject`() {
        val identity =
            AuthIdentityRow(
                UUID.randomUUID(),
                "ada@example.test",
                LoginSide.SYSTEM,
                UUID.randomUUID(),
                DirectoryReservationState.ACTIVE,
                true,
                1L,
                1L,
                null,
                now,
                now,
                null,
            )
        val credential = VerifiedCredentialInput(oidc.id, 1L, NamespaceKind.OIDC_ISSUER, "https://idp.example", "sub-ada")
        val binding =
            AuthIdentityBindingRow(
                id = UUID.randomUUID(),
                identityId = identity.id,
                side = LoginSide.SYSTEM,
                localAccountId = identity.localAccountId,
                providerId = oidc.id,
                providerRevision = 1L,
                namespaceKind = credential.namespaceKind,
                namespaceValue = credential.namespaceValue,
                subject = credential.subject,
                state = DirectoryReservationState.ACTIVE,
                everActive = true,
                generation = 1L,
                revision = 1L,
                intentId = null,
                createdAt = now,
                updatedAt = now,
                revokedAt = null,
            )
        listOf(identity.toString(), credential.toString(), binding.toString()).forEach {
            it shouldNotContain "ada@example.test"
            it shouldNotContain "sub-ada"
            it shouldNotContain "idp.example"
        }
    }

    private fun resolve(
        proposed: AuthProviderRow,
        evidence: ProviderNamespaceAdapterEvidence,
        current: AuthProviderRow?,
    ) = AuthProviderNamespaceResolver.resolveNamespace(current, proposed, evidence)

    private fun disputed(
        proposed: AuthProviderRow,
        evidence: ProviderNamespaceAdapterEvidence,
        current: AuthProviderRow? = null,
    ) = resolve(proposed, evidence, current).shouldBeInstanceOf<NamespaceResolution.Disputed>()

    private fun verified(
        proposed: AuthProviderRow,
        evidence: ProviderNamespaceAdapterEvidence,
        current: AuthProviderRow? = null,
    ) = resolve(proposed, evidence, current).shouldBeInstanceOf<NamespaceResolution.VerifiedNamespace>()
}
