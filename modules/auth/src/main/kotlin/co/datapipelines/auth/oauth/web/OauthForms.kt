package co.datapipelines.auth.oauth.web

import co.datapipelines.auth.oauth.AuthorizeRequest
import co.datapipelines.auth.oauth.DelegationSelectors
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
    private const val TOKEN_EXCHANGE = "urn:ietf:params:oauth:grant-type:token-exchange"
    private const val ACCESS_TOKEN = "access_token"

    /** RFC 8693 §3: the one kind of token an exchange takes and returns. */
    const val ACCESS_TOKEN_TYPE = "urn:ietf:params:oauth:token-type:access_token"
    val GRANT_TYPES = listOf(AUTHORIZATION_CODE, CLIENT_CREDENTIALS, TOKEN_EXCHANGE)

    private const val CLIENT = "client_id"
    private const val REDIRECT = "redirect_uri"
    private const val RESOURCE = "resource"
    private const val SCOPE = "scope"
    private const val WORKSPACE = "workspace_id"
    private const val PROVIDER = "provider_id"
    private const val GRANT = "grant_type"
    private const val ASSERTION = "client_assertion"
    private const val ASSERTION_KIND = "client_assertion_type"
    private const val PURPOSE = "purpose"
    private const val PICKUP = "system_delegation_pickup"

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
    private val PICKUP_CODE = CODE + PURPOSE
    private val SERVICE = setOf(GRANT, ASSERTION_KIND, ASSERTION, RESOURCE, CLIENT, SCOPE, WORKSPACE)
    private val EXCHANGE = SERVICE + setOf("subject_token", "subject_token_type")
    private val REVOCATION = setOf("token", "token_type_hint", CLIENT, ASSERTION_KIND, ASSERTION)

    private const val BACKEND = "backend_id"
    private const val RESOURCE_ID = "resource_id"
    private const val OPERATION = "operation_id"
    private const val CHANNEL = "channel"
    private const val ACTION = "action"
    private val SELECTORS = setOf(WORKSPACE, BACKEND, "kid", RESOURCE_ID, OPERATION, "version", CHANNEL, ACTION)
    private val PICKUP_REQUEST = ORDINARY - setOf(SCOPE, PROVIDER) + SELECTORS + PURPOSE

    private const val MAX_NAME = 128
    private const val MAX_CHANNEL = 64
    private const val MAX_ACTION = 96
    private val VERSION = Regex("[1-9][0-9]{0,9}")

    /** Null is the bare return of a completed login: no parameter at all, so nothing in it names a request or a destination. */
    fun authorize(request: HttpServletRequest): AuthorizeRequest? {
        val pickup = request.getParameterValues(PURPOSE) != null
        val form = OauthForm.of(request, if (pickup) PICKUP_REQUEST else ORDINARY)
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
            pickup = if (pickup) selectors(form) else null,
        )
    }

    /** Every selector is required: a pickup never falls back to a wider confirmation than the one it names. */
    private fun selectors(form: OauthForm): DelegationSelectors {
        form.requireValue(PURPOSE, PICKUP)
        val version = form.required("version", OauthForm.MAX_ID)
        return DelegationSelectors(
            workspaceId = form.uuid(WORKSPACE) ?: refuseRequest(),
            backendId = form.uuid(BACKEND) ?: refuseRequest(),
            kid = form.required("kid", MAX_NAME),
            resourceId = form.uuid(RESOURCE_ID) ?: refuseRequest(),
            operationId = form.required(OPERATION, MAX_NAME),
            version = version.takeIf(VERSION::matches)?.toIntOrNull() ?: refuseRequest(),
            channel = form.required(CHANNEL, MAX_CHANNEL),
            action = form.required(ACTION, MAX_ACTION),
        )
    }

    fun token(request: HttpServletRequest): TokenRequest =
        when (request.getParameterValues(GRANT)?.singleOrNull()) {
            AUTHORIZATION_CODE -> if (request.getParameterValues(PURPOSE) == null) code(request) else pickup(request)
            CLIENT_CREDENTIALS -> service(request)
            TOKEN_EXCHANGE -> exchange(request)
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

    private fun pickup(request: HttpServletRequest): TokenRequest.Pickup {
        val form = OauthForm.of(request, PICKUP_CODE)
        form.requireValue(PURPOSE, PICKUP)
        return TokenRequest.Pickup(
            code = form.required("code", OauthForm.MAX_CODE),
            clientId = form.uuid(CLIENT, OauthError.INVALID_CLIENT) ?: refuseRequest(),
            redirectUri = form.required(REDIRECT, OauthForm.MAX_URI),
            resource = form.required(RESOURCE, OauthForm.MAX_URI),
            codeVerifier = form.required("code_verifier", OauthForm.MAX_CODE).also { if (!Pkce.isVerifier(it)) refuseRequest() },
            origin = originOf(request),
        )
    }

    private fun exchange(request: HttpServletRequest): TokenRequest.Exchange {
        val form = OauthForm.of(request, EXCHANGE)
        form.requireValue("subject_token_type", ACCESS_TOKEN_TYPE)
        return TokenRequest.Exchange(
            clientId = form.uuid(CLIENT, OauthError.INVALID_CLIENT),
            assertion = assertion(form) ?: refuseRequest(OauthError.INVALID_CLIENT),
            subjectToken = form.required("subject_token", OauthForm.MAX_TOKEN),
            resource = form.required(RESOURCE, OauthForm.MAX_URI),
            scope = form.optional(SCOPE, OauthForm.MAX_SCOPE),
            workspaceId = form.uuid(WORKSPACE),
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
