package co.datapipelines.auth

import org.slf4j.LoggerFactory
import org.springframework.core.ParameterizedTypeReference
import org.springframework.http.MediaType
import org.springframework.http.RequestEntity
import org.springframework.security.oauth2.client.http.OAuth2ErrorResponseErrorHandler
import org.springframework.security.oauth2.client.userinfo.DefaultOAuth2UserService
import org.springframework.security.oauth2.client.userinfo.OAuth2UserRequest
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService
import org.springframework.security.oauth2.core.OAuth2AccessToken
import org.springframework.security.oauth2.core.OAuth2AuthenticationException
import org.springframework.security.oauth2.core.OAuth2Error
import org.springframework.security.oauth2.core.user.DefaultOAuth2User
import org.springframework.security.oauth2.core.user.OAuth2User
import org.springframework.web.client.RestClientException
import org.springframework.web.client.RestClientResponseException
import org.springframework.web.client.RestOperations

/**
 * The identity of an OAuth 2.0 (non-OIDC) login (auth.md §5.5, #655). Spring calls this
 * service only for a registration WITHOUT the `openid` scope — `protocol: oauth2` entries
 * ([OidcConfig]); OIDC registrations go through Spring's own OIDC user service and never
 * reach it.
 *
 * It reads the user-info endpoint (through Spring's [DefaultOAuth2UserService]) and returns a
 * principal whose attributes carry the OIDC-shaped keys [OidcSuccessHandler] reads, so the
 * provisioning, allowlist, identity-link and session code stays ONE path for both protocols:
 *
 * | Attribute | From |
 * |---|---|
 * | `sub` | the entry's `user-name-attribute` value, as a string (GitHub: the numeric `id`) |
 * | `name` | user-info `name`, else `login` (GitHub's `name` is nullable) |
 * | `picture` | user-info `picture`, else `avatar_url` |
 * | `email`, `email_verified` | with `emails-uri`: that endpoint's PRIMARY row and its `verified` flag; else as user-info returned them |
 *
 * With a provider registry row (#1337 r11 D2) the emails endpoint is the ROW's, the one the reviewed contract pinned: a row
 * without one gives no `email` at all, and a configured `emails-uri` that disagrees with the row gives none either.
 *
 * With `emails-uri` the user-info `email` is DISCARDED: GitHub's is the public profile
 * address, neither verified nor necessarily the account's — provisioning is keyed on email
 * (§4.2), so trusting it would let anyone who types a victim's address into their public
 * profile take the victim's row. No primary row → no `email` (the handler's `missing_email`);
 * a primary row that is not `verified: true` → `email_verified: false` (`email_not_verified`).
 *
 * The access token lives only inside [OAuth2UserRequest]: it is sent as the bearer of the two
 * reads and is never stored, logged or returned ([NoStoreAuthorizedClientRepository]). A
 * failed or malformed emails read is an [OAuth2AuthenticationException] with
 * [INVALID_EMAILS_RESPONSE] — the login failure handler audits and redirects it.
 */
class OAuth2IdentityUserService(
    private val authProperties: AuthProperties,
    private val restOperations: RestOperations = OidcConfig.boundedRestTemplate(authProperties),
    private val delegate: OAuth2UserService<OAuth2UserRequest, OAuth2User> =
        DefaultOAuth2UserService().apply {
            setRestOperations(OidcConfig.boundedRestTemplate(authProperties).apply { errorHandler = OAuth2ErrorResponseErrorHandler() })
        },
    private val providerRepository: AuthProviderRepository? = null,
) : OAuth2UserService<OAuth2UserRequest, OAuth2User> {
    private val log = LoggerFactory.getLogger(OAuth2IdentityUserService::class.java)

    override fun loadUser(userRequest: OAuth2UserRequest): OAuth2User {
        val registration = userRequest.clientRegistration
        requireVerifiedNamespace(registration.registrationId)
        val nameAttribute = registration.providerDetails.userInfoEndpoint.userNameAttributeName
        val loaded =
            try {
                delegate.loadUser(userRequest)
            } catch (e: IllegalArgumentException) {
                // DefaultOAuth2User refuses attributes without the configured subject attribute
                // with an IllegalArgumentException — outside Spring's authentication-failure path
                // it would surface as a 500. It is a malformed user-info answer.
                throw failure(INVALID_USER_INFO_RESPONSE, "user-info has no '$nameAttribute' attribute", e)
            }
        // Security 7 types the delegate's answer as nullable; DefaultOAuth2UserService returns a user or throws.
        val user = checkNotNull(loaded) { "the user-info delegate returned no user" }
        val attributes = LinkedHashMap<String, Any?>(user.attributes)
        attributes["sub"] = attributes[nameAttribute]?.toString()
            ?: throw failure(INVALID_USER_INFO_RESPONSE, "user-info '$nameAttribute' is null", null)
        if (attributes["name"] == null) attributes["name"] = attributes["login"]
        if (attributes["picture"] == null) attributes["picture"] = attributes["avatar_url"]

        val evidence = emailEvidence(registration.registrationId)
        if (evidence != EmailEvidence.UserInfo) {
            attributes.remove("email")
            attributes.remove("email_verified")
        }
        if (evidence is EmailEvidence.Endpoint) {
            primaryEmail(evidence.uri, userRequest.accessToken)?.let { (email, verified) ->
                attributes["email"] = email
                attributes["email_verified"] = verified
            }
        }
        val present = attributes.entries.mapNotNull { (key, value) -> value?.let { key to it } }.toMap()
        // The delegate refuses a registration without a user-name attribute before it loads a user.
        val subjectAttribute = checkNotNull(nameAttribute) { "the registration names no user-name attribute" }
        return DefaultOAuth2User(user.authorities, present, subjectAttribute)
    }

    /**
     * With a registry, the access token goes to the user-info and emails endpoints only while the registration's identity
     * namespace is verified at its current revision (#1337 r14 N2). The error is the one Spring gives for a registration
     * that is not available, so neither the public answer nor the audit row says why.
     */
    private fun requireVerifiedNamespace(registrationId: String) {
        val repository = providerRepository ?: return
        val row = repository.findProviderByRegistrationId(registrationId)
        if (row != null && repository.hasVerifiedNamespace(row)) return
        log.warn(UNVERIFIED_SIGN_IN_REFUSED, registrationId)
        throw OAuth2AuthenticationException(OAuth2Error(REGISTRATION_UNAVAILABLE))
    }

    /**
     * Where this sign-in's email evidence comes from (#1337 r11 D2). With a registry row, only the row's emails endpoint:
     * a row that names none gives no evidence, and a configured endpoint that disagrees with the row gives none either
     * (fail closed; the log line names the registration, never an address). Without a registry row (slice and unit
     * wiring), the configured endpoint as before, else the user-info answer.
     */
    private fun emailEvidence(registrationId: String): EmailEvidence {
        val configured = authProperties.oidcProvider(registrationId)?.emailsUri?.takeIf { it.isNotBlank() }
        val row = providerRepository?.findProviderByRegistrationId(registrationId)
        val registered = row?.emailsUri?.takeIf { it.isNotBlank() }
        return when {
            row == null -> {
                configured?.let { EmailEvidence.Endpoint(it) } ?: EmailEvidence.UserInfo
            }

            configured != null && configured != registered -> {
                log.warn("event=auth.oauth2.emails_uri_mismatch registration_id={} outcome=no_email_evidence", registrationId)
                EmailEvidence.None
            }

            registered == null -> {
                EmailEvidence.None
            }

            else -> {
                EmailEvidence.Endpoint(registered)
            }
        }
    }

    private sealed interface EmailEvidence {
        /** The user-info answer's own `email` and `email_verified` (no registry row and no configured endpoint). */
        data object UserInfo : EmailEvidence

        /** No email evidence at all: the first claim is refused as `missing_email`. */
        data object None : EmailEvidence

        /** The primary row of this emails endpoint. */
        data class Endpoint(
            val uri: String,
        ) : EmailEvidence
    }

    /** The primary row of the emails endpoint as (address, verified), or null when there is none. */
    private fun primaryEmail(
        emailsUri: String,
        accessToken: OAuth2AccessToken,
    ): Pair<String, Boolean>? {
        val primary = primaryRow(emailRows(emailsUri, accessToken)) ?: return null
        val email =
            (primary["email"] as? String)?.takeIf { it.isNotBlank() }
                ?: throw failure(INVALID_EMAILS_RESPONSE, "primary emails row has no address", null)
        // Fail closed: only a JSON `true` verifies; anything else is unverified.
        return email to (primary["verified"] == true)
    }

    /** The emails endpoint's rows; a failed, non-2xx, unreadable or empty answer is the named error. */
    private fun emailRows(
        emailsUri: String,
        accessToken: OAuth2AccessToken,
    ): List<Any?> {
        val request =
            RequestEntity
                .get(emailsUri)
                .headers { it.setBearerAuth(accessToken.tokenValue) }
                .accept(MediaType.APPLICATION_JSON)
                .build()
        return exchange(request) ?: throw failure(INVALID_EMAILS_RESPONSE, "emails endpoint answered no body", null)
    }

    /** One emails read; each description names what failed, never the token. */
    private fun exchange(request: RequestEntity<Void>): List<Any?>? =
        try {
            restOperations.exchange(request, ROWS).body
        } catch (e: RestClientResponseException) {
            throw failure(INVALID_EMAILS_RESPONSE, "emails endpoint answered HTTP ${e.statusCode.value()}", e)
        } catch (e: RestClientException) {
            // Timeouts, refused connections and unreadable bodies (an object, not a list).
            throw failure(INVALID_EMAILS_RESPONSE, "emails endpoint read failed (${e.javaClass.simpleName})", e)
        }

    /** The single row flagged `primary: true`, or null; a non-object row or two primaries are malformed. */
    private fun primaryRow(rows: List<Any?>): Map<*, *>? {
        val primaries =
            rows
                .map { row -> row as? Map<*, *> ?: throw failure(INVALID_EMAILS_RESPONSE, "emails row is not an object", null) }
                .filter { it["primary"] == true }
        if (primaries.size > 1) throw failure(INVALID_EMAILS_RESPONSE, "emails endpoint names ${primaries.size} primary rows", null)
        return primaries.singleOrNull()
    }

    private fun failure(
        code: String,
        description: String,
        cause: Throwable?,
    ): OAuth2AuthenticationException {
        val error = OAuth2Error(code, description, null)
        return if (cause == null) OAuth2AuthenticationException(error) else OAuth2AuthenticationException(error, cause)
    }

    companion object {
        /** The error code of a failed, non-2xx or malformed emails read (auth.md §5.5). */
        const val INVALID_EMAILS_RESPONSE = "invalid_emails_response"

        /** Spring's own code for a malformed user-info answer, reused for the missing subject. */
        const val INVALID_USER_INFO_RESPONSE = "invalid_user_info_response"

        /** Spring's own code for a callback whose registration is not available (`OAuth2LoginAuthenticationFilter`). */
        const val REGISTRATION_UNAVAILABLE = "client_registration_not_found"

        private val ROWS = object : ParameterizedTypeReference<List<Any?>>() {}
    }
}
