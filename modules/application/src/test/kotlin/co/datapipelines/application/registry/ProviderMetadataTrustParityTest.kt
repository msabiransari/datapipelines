package co.datapipelines.application.registry

import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.PinnedOidcEndpoints
import co.datapipelines.auth.oidcEndpointsMatch
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1411 R10 (D6): holds [oidcEndpointsMatch] equal to [replacesEntryTrust] across the four OIDC discovery
 * endpoints (`authorizationUri`, `tokenUri`, `jwksUri`, `userInfoUri`); the fifth address (`issuerUri`) is
 * refused earlier by `ProviderMetadataHttpClient` (`issuer_mismatch`, covered in R3).
 */
class ProviderMetadataTrustParityTest {
    private val now = Instant.parse("2026-12-26T12:00:00Z")

    private fun baseRow(userInfoUri: String? = "https://idp.example/userinfo"): AuthProviderRow =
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
            authorizationUri = "https://idp.example/auth",
            tokenUri = "https://idp.example/token",
            userInfoUri = userInfoUri,
            userNameAttribute = "sub",
            emailsUri = null,
            scopes = listOf("openid"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = false,
            approvedRedirects = listOf("https://dp.example/login/oauth2/code/corp"),
            approvedOrigins = listOf("https://idp.example"),
            callbackUri = "https://dp.example/login/oauth2/code/corp",
            clientId = "dp-client",
            credentialRef = "sealed:provider:v1",
            credentialVersion = 1,
            clientSecretSealed = null,
            encryptionKeyVersion = null,
            ownerId = "test",
            currentVersion = 1L,
            revision = 1L,
            metadataExpiresAt = now.plusSeconds(3600),
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )

    private fun AuthProviderRow.endpoints() = PinnedOidcEndpoints(authorizationUri, tokenUri, jwksUri, userInfoUri)

    @Test
    fun `R10 - equal rows accept and each of the four endpoint changes makes replacesEntryTrust true and D6 refuse`() {
        val base = baseRow()
        replacesEntryTrust(base, base) shouldBe false
        oidcEndpointsMatch(base.endpoints(), base.endpoints()) shouldBe true

        val baseNoUserInfo = baseRow(userInfoUri = null)
        replacesEntryTrust(baseNoUserInfo, baseNoUserInfo) shouldBe false
        oidcEndpointsMatch(baseNoUserInfo.endpoints(), baseNoUserInfo.endpoints()) shouldBe true

        val variants =
            listOf(
                "authorizationUri" to base.copy(authorizationUri = "https://idp.example/auth2"),
                "tokenUri" to base.copy(tokenUri = "https://idp.example/token2"),
                "jwksUri" to base.copy(jwksUri = "https://idp.example/jwks2"),
                "userInfoUri changed" to base.copy(userInfoUri = "https://idp.example/userinfo2"),
                "userInfoUri removed" to base.copy(userInfoUri = null),
            )
        variants.forEach { (field, candidate) ->
            withClue(field) {
                replacesEntryTrust(base, candidate) shouldBe true
                oidcEndpointsMatch(base.endpoints(), candidate.endpoints()) shouldBe false
            }
        }

        withClue("userInfoUri added where stored null") {
            val added = baseNoUserInfo.copy(userInfoUri = "https://idp.example/userinfo")
            replacesEntryTrust(baseNoUserInfo, added) shouldBe true
            oidcEndpointsMatch(baseNoUserInfo.endpoints(), added.endpoints()) shouldBe false
        }
    }
}
