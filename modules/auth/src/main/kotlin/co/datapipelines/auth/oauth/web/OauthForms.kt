package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.OauthError
import co.datapipelines.auth.oauth.Pkce
import co.datapipelines.auth.oauth.RevokeRequest
import co.datapipelines.auth.oauth.TokenRequest
import jakarta.servlet.http.HttpServletRequest
import org.springframework.http.HttpHeaders

/** Reads the closed request forms of the F01 catalog. It checks shape only; whether anything named exists is the backend's. */
internal object OauthForms {
    private const val ASSERTION_TYPE = "urn:ietf:params:oauth:client-assertion-type:jwt-bearer"
    private const val AUTHORIZATION_CODE = "authorization_code"
    private const val CLIENT_CREDENTIALS = "client_credentials"
    private const val ACCESS_TOKEN = "access_token"

    private const val CLIENT = "client_id"
    private const val REDIRECT = "redirect_uri"
    private const val RESOURCE = "resource"
    private const val SCOPE = "scope"
    private const val WORKSPACE = "workspace_id"
    private const val PROVIDER = "provider_id"
    private const val GRANT = "grant_type"
    private const val ASSERTION = "client_assertion"
    private const val ASSERTION_KIND = "client_assertion_type"

    private val ORDINARY =
        setOf(
            "response_type",
            CLIENT,
            REDIRECT,
            "state",
            "code_challenge_method",
            "code_challenge",
            RESOURCE,
            SCOPE,
            WORKSPACE,
            PROVIDER,
        )
    private val CODE = setOf(GRANT, "code", CLIENT, REDIRECT, RESOURCE, "code_verifier")
    private val SERVICE = setOf(GRANT, ASSERTION_KIND, ASSERTION, RESOURCE, CLIENT, SCOPE, WORKSPACE)
    private val REVOCATION = setOf("token", "token_type_hint", CLIENT, ASSERTION_KIND, ASSERTION)

    /** Null is the bare return of a completed login: no parameter at all, so nothing in it names a request or a destination. */
    fun authorize(request: HttpServletRequest): AuthorizeRequest? {
        val form = OauthForm.of(request, ORDINARY)
        if (form.isEmpty) return if (request.queryString.isNullOrEmpty()) null else refuseRequest()
        form.requireValue("response_type", "code", OauthError.UNSUPPORTED_RESPONSE_TYPE)
        form.requireValue("code_challenge_method", "S256")
        return AuthorizeRequest(
            clientId = form.uuid(CLIENT) ?: refuseRequest(),
            redirectUri = form.required(REDIRECT, OauthForm.MAX_URI),
            state = form.required("state", OauthForm.MAX_STATE),
            codeChallenge = form.required("code_challenge", OauthForm.MAX_CODE).also { if (!Pkce.isChallenge(it)) refuseRequest() },
            resource = form.required(RESOURCE, OauthForm.MAX_URI),
            scope = form.optional(SCOPE, OauthForm.MAX_SCOPE),
            workspaceId = form.uuid(WORKSPACE),
            providerId = form.uuid(PROVIDER),
        )
    }

    fun token(request: HttpServletRequest): TokenRequest =
        when (request.getParameterValues(GRANT)?.singleOrNull()) {
            AUTHORIZATION_CODE -> code(request)
            CLIENT_CREDENTIALS -> service(request)
            null, "" -> refuseRequest()
            else -> refuseRequest(OauthError.UNSUPPORTED_GRANT_TYPE)
        }

    private fun code(request: HttpServletRequest): TokenRequest.Code {
        val form = OauthForm.of(request, CODE)
        return TokenRequest.Code(
            code = form.required("code", OauthForm.MAX_CODE),
            clientId = form.uuid(CLIENT, OauthError.INVALID_CLIENT) ?: refuseRequest(),
            redirectUri = form.required(REDIRECT, OauthForm.MAX_URI),
            resource = form.required(RESOURCE, OauthForm.MAX_URI),
            codeVerifier = form.required("code_verifier", OauthForm.MAX_CODE).also { if (!Pkce.isVerifier(it)) refuseRequest() },
            origin = originOf(request),
        )
    }

    private fun service(request: HttpServletRequest): TokenRequest.ClientCredentials {
        val form = OauthForm.of(request, SERVICE)
        return TokenRequest.ClientCredentials(
            clientId = form.uuid(CLIENT, OauthError.INVALID_CLIENT),
            assertion = assertion(form) ?: refuseRequest(OauthError.INVALID_CLIENT),
            resource = form.required(RESOURCE, OauthForm.MAX_URI),
            scope = form.optional(SCOPE, OauthForm.MAX_SCOPE),
            workspaceId = form.uuid(WORKSPACE),
        )
    }

    fun revoke(request: HttpServletRequest): RevokeRequest {
        val form = OauthForm.of(request, REVOCATION)
        val hint = form.optional("token_type_hint", OauthForm.MAX_ID)
        if (hint != null && hint != ACCESS_TOKEN) refuseRequest(OauthError.UNSUPPORTED_TOKEN_TYPE)
        val assertion = assertion(form)
        val clientId = form.uuid(CLIENT, OauthError.INVALID_CLIENT)
        if (clientId == null && assertion == null) refuseRequest(OauthError.INVALID_CLIENT)
        return RevokeRequest(form.required("token", OauthForm.MAX_TOKEN), clientId, assertion)
    }

    /** Both halves of `private_key_jwt`, or neither. */
    private fun assertion(form: OauthForm): String? {
        val kind = form.optional(ASSERTION_KIND, OauthForm.MAX_ID)
        val assertion = form.optional(ASSERTION, OauthForm.MAX_TOKEN)
        if ((kind == null) != (assertion == null)) refuseRequest()
        if (kind != null && kind != ASSERTION_TYPE) refuseRequest(OauthError.INVALID_CLIENT)
        return assertion
    }

    /** The one `Origin` of the request; several are no origin at all, and never a match. */
    fun originOf(request: HttpServletRequest): String? {
        val sent = origins(request)
        if (sent.size > 1) refuseRequest()
        return sent.singleOrNull()
    }

    fun origins(request: HttpServletRequest): List<String> = request.getHeaders(HttpHeaders.ORIGIN)?.toList().orEmpty()
}
