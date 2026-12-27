package co.datapipelines.auth.oauth

import co.datapipelines.auth.AuthProviderRepository
import co.datapipelines.auth.AuthProviderRow
import co.datapipelines.auth.SecretSealer
import co.datapipelines.auth.clientRegistration
import co.datapipelines.auth.hasVerifiedNamespace
import co.datapipelines.auth.openClientSecret
import com.nimbusds.jwt.JWTParser
import org.springframework.security.oauth2.client.endpoint.OAuth2AccessTokenResponseClient
import org.springframework.security.oauth2.client.endpoint.OAuth2AuthorizationCodeGrantRequest
import org.springframework.security.oauth2.client.registration.ClientRegistration
import org.springframework.security.oauth2.core.OAuth2AuthorizationException
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationExchange
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationResponse
import org.springframework.security.oauth2.core.endpoint.PkceParameterNames
import org.springframework.security.oauth2.core.oidc.endpoint.OidcParameterNames
import org.springframework.security.oauth2.jwt.BadJwtException
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.security.oauth2.jwt.JwtDecoderFactory
import org.springframework.security.oauth2.jwt.JwtException
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID

/** What this server alone knows about one trip to a provider. All of it is random and none of it comes from the client. */
class UpstreamSecrets(
    val state: String,
    val nonce: String,
    val codeVerifier: String,
) {
    override fun toString(): String = "UpstreamSecrets([REDACTED])"
}

/** Whether a sign-in can leave for its provider. */
sealed interface UpstreamStart {
    /** [toString] keeps the location out of logs: it carries the state and the nonce. */
    class Ready(
        val location: String,
        val secrets: UpstreamSecrets,
    ) : UpstreamStart {
        override fun toString(): String = "Ready([REDACTED])"
    }

    data class Refused(
        val reason: String,
    ) : UpstreamStart

    data class Unavailable(
        val reason: String,
    ) : UpstreamStart
}

/** The provider's answer as it reached the callback; [issuer] is the RFC 9207 `iss` when the provider sends one. */
class UpstreamAnswer(
    val code: String,
    val issuer: String?,
) {
    override fun toString(): String = "UpstreamAnswer([REDACTED])"
}

/** Who the provider says signed in, once its token is verified. */
sealed interface UpstreamVerdict {
    class Verified(
        val issuer: String,
        val subject: String,
        val authenticatedAt: Instant,
        /** The `email` claim, only when the provider's token says `email_verified` with the JSON boolean true. */
        val verifiedEmail: String?,
        /** The `exp` of the verified ID token. */
        val assertionExpiresAt: Instant,
    ) : UpstreamVerdict {
        override fun toString(): String = "Verified(issuer=$issuer)"
    }

    data class Refused(
        val reason: String,
    ) : UpstreamVerdict

    data class Unavailable(
        val reason: String,
    ) : UpstreamVerdict
}

/** The upstream half of a Business sign-in (#1239 §A.2). Both calls run outside any metadata transaction. */
interface BusinessUpstream {
    fun begin(providerId: UUID): UpstreamStart

    fun verify(
        providerId: UUID,
        secrets: UpstreamSecrets,
        answer: UpstreamAnswer,
    ): UpstreamVerdict
}

/**
 * Signs a person in at a registered OIDC provider with its own state, nonce and PKCE verifier.
 *
 * The provider must be live, OIDC, and hold a verified identity namespace at its current revision before its client secret
 * leaves DP. Its answer counts only as an ID token of that issuer for this client that carries the nonce of this trip.
 */
class OidcBusinessUpstream(
    private val providers: AuthProviderRepository,
    private val sealer: SecretSealer,
    private val tokens: OAuth2AccessTokenResponseClient<OAuth2AuthorizationCodeGrantRequest>,
    private val decoders: JwtDecoderFactory<ClientRegistration>,
    private val endpoints: IssuerEndpoints,
) : BusinessUpstream {
    override fun begin(providerId: UUID): UpstreamStart =
        when (val read = registration(providerId)) {
            is Read.Usable -> {
                val secrets = UpstreamSecrets(OpaqueSecrets.generate(), OpaqueSecrets.generate(), OpaqueSecrets.generate())
                UpstreamStart.Ready(request(read.registration, secrets).authorizationRequestUri, secrets)
            }

            is Read.Refused -> {
                UpstreamStart.Refused(read.reason)
            }

            is Read.Unavailable -> {
                UpstreamStart.Unavailable(read.reason)
            }
        }

    override fun verify(
        providerId: UUID,
        secrets: UpstreamSecrets,
        answer: UpstreamAnswer,
    ): UpstreamVerdict =
        when (val read = registration(providerId)) {
            is Read.Usable -> verify(read, secrets, answer)
            is Read.Refused -> UpstreamVerdict.Refused(read.reason)
            is Read.Unavailable -> UpstreamVerdict.Unavailable(read.reason)
        }

    private fun verify(
        read: Read.Usable,
        secrets: UpstreamSecrets,
        answer: UpstreamAnswer,
    ): UpstreamVerdict {
        if (answer.issuer != null && answer.issuer != read.issuer) return UpstreamVerdict.Refused("issuer_mismatch")
        return try {
            judge(idToken(read.registration, secrets, answer.code), read.issuer, secrets.nonce)
        } catch (e: OAuth2AuthorizationException) {
            // Spring reports an unreachable or unreadable token endpoint under this one code; every other one is an answer.
            val code = e.error.errorCode
            if (code in PROVIDER_FAULTS) UpstreamVerdict.Unavailable("token_endpoint") else UpstreamVerdict.Refused("code_refused")
        } catch (_: BadJwtException) {
            UpstreamVerdict.Refused("id_token_invalid")
        } catch (_: JwtException) {
            UpstreamVerdict.Unavailable("provider_keys")
        }
    }

    private fun judge(
        token: Jwt?,
        issuer: String,
        nonce: String,
    ): UpstreamVerdict {
        val subject = token?.subject
        return when {
            token == null -> {
                UpstreamVerdict.Refused("id_token_missing")
            }

            !matches(token.getClaimAsString(OidcParameterNames.NONCE), nonce) -> {
                UpstreamVerdict.Refused("nonce_mismatch")
            }

            subject.isNullOrBlank() || subject.length > MAX_SUBJECT -> {
                UpstreamVerdict.Refused("subject_invalid")
            }

            else -> {
                UpstreamVerdict.Verified(
                    issuer = issuer,
                    subject = subject,
                    authenticatedAt = token.getClaimAsInstant(AUTH_TIME) ?: requireNotNull(token.issuedAt),
                    verifiedEmail = verifiedEmail(token),
                    assertionExpiresAt = requireNotNull(token.expiresAt) { "a verified ID token ends" },
                )
            }
        }
    }

    /**
     * Read from the token as it was signed. The decoder's claim converter turns `email_verified` into a boolean whatever its
     * JSON type was, so the converted claims cannot tell `true` from the string `"true"`.
     */
    private fun verifiedEmail(token: Jwt): String? {
        val claims = JWTParser.parse(token.tokenValue).jwtClaimsSet
        val address = claims.getClaim(EMAIL) as? String
        return address?.takeIf { claims.getClaim(EMAIL_VERIFIED) == true && it.isNotBlank() && it.length <= MAX_EMAIL }
    }

    private fun idToken(
        registration: ClientRegistration,
        secrets: UpstreamSecrets,
        code: String,
    ): Jwt? {
        val answered =
            OAuth2AuthorizationResponse
                .success(code)
                .redirectUri(callbackOf(registration))
                .state(secrets.state)
                .build()
        val exchange = OAuth2AuthorizationExchange(request(registration, secrets), answered)
        val response = tokens.getTokenResponse(OAuth2AuthorizationCodeGrantRequest(registration, exchange))
        val raw = response.additionalParameters[OidcParameterNames.ID_TOKEN] as? String ?: return null
        return decoders.createDecoder(registration).decode(raw)
    }

    private fun request(
        registration: ClientRegistration,
        secrets: UpstreamSecrets,
    ): OAuth2AuthorizationRequest =
        OAuth2AuthorizationRequest
            .authorizationCode()
            .authorizationUri(requireNotNull(registration.providerDetails.authorizationUri))
            .clientId(registration.clientId)
            .redirectUri(callbackOf(registration))
            .scopes(registration.scopes)
            .state(secrets.state)
            .attributes { it[PkceParameterNames.CODE_VERIFIER] = secrets.codeVerifier }
            .additionalParameters {
                it[OidcParameterNames.NONCE] = secrets.nonce
                it[PkceParameterNames.CODE_CHALLENGE] = challengeOf(secrets.codeVerifier)
                it[PkceParameterNames.CODE_CHALLENGE_METHOD] = "S256"
            }.build()

    /** The registration is named by provider and revision, so a decoder built for earlier keys is never used again. */
    private fun registration(providerId: UUID): Read {
        val row = providers.findProviderById(providerId) ?: return Read.Refused("provider_unknown")
        val issuer = row.issuerUri
        return when {
            issuer == null || !row.isEligibleForBusiness(providers.currentDbTime()) -> Read.Refused("provider_ineligible")
            row.authorizationUri == null || row.tokenUri == null || row.jwksUri == null -> Read.Unavailable("provider_incomplete")
            !providers.hasVerifiedNamespace(row) -> Read.Refused("namespace_unverified")
            else -> usable(row, issuer)
        }
    }

    private fun usable(
        row: AuthProviderRow,
        issuer: String,
    ): Read {
        val secret = row.openClientSecret(sealer) ?: return Read.Unavailable("provider_secret")
        val name = "business:${row.id}:${row.revision}"
        return Read.Usable(row.clientRegistration(secret, name, endpoints.businessCallback(row.registrationId)), issuer)
    }

    private sealed interface Read {
        class Usable(
            val registration: ClientRegistration,
            val issuer: String,
        ) : Read

        class Refused(
            val reason: String,
        ) : Read

        class Unavailable(
            val reason: String,
        ) : Read
    }

    private companion object {
        const val AUTH_TIME = "auth_time"
        const val EMAIL = "email"
        const val EMAIL_VERIFIED = "email_verified"
        const val MAX_SUBJECT = 512

        /** RFC 5321 allows no longer address; a longer claim is no address and the sign-in goes on without one. */
        const val MAX_EMAIL = 320
        val PROVIDER_FAULTS = setOf("invalid_token_response", "invalid_client", "server_error", "temporarily_unavailable")

        fun callbackOf(registration: ClientRegistration): String =
            requireNotNull(registration.redirectUri) { "a Business registration has its callback" }

        fun challengeOf(verifier: String): String =
            Base64
                .getUrlEncoder()
                .withoutPadding()
                .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

        fun matches(
            presented: String?,
            expected: String,
        ): Boolean = presented != null && MessageDigest.isEqual(presented.toByteArray(), expected.toByteArray())
    }
}
