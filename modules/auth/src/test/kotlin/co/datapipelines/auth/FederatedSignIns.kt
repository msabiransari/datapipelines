package co.datapipelines.auth

import java.util.UUID

/**
 * A provider sign-in with a verified address, through the one shared-directory writer production uses (#1337): the
 * credential belongs to the namespace of a provider named [provider], whose registry row is seeded once.
 */
internal fun UserService.signInFederated(
    email: String,
    displayName: String,
    pictureUrl: String?,
    provider: String,
    providerSubject: String,
): UserService.Provisioned =
    claimFederatedLogin(
        email = email,
        displayName = displayName,
        pictureUrl = pictureUrl,
        provider = provider,
        providerSubject = providerSubject,
        credential =
            VerifiedCredentialInput(
                providerId = federatedProvider(provider),
                providerRevision = 1L,
                namespaceKind = NamespaceKind.OIDC_ISSUER,
                namespaceValue = "https://$provider.example",
                subject = providerSubject,
            ),
    )

private fun federatedProvider(name: String): UUID {
    val id = UUID.nameUUIDFromBytes("federated-sign-in:$name".toByteArray())
    val issuer = "https://$name.example"
    SharedPostgres.ownerJdbc.update(
        """
        INSERT INTO public.auth_providers (
            id, registration_id, protocol, state, system_enabled, display_name, issuer_uri, discovery_uri, jwks_uri,
            authorization_uri, token_uri, user_name_attribute, callback_uri, client_id, credential_ref, credential_version, owner_id
        ) VALUES (?, ?, 'oidc', 'ACTIVE', TRUE, ?, ?, ?, ?, ?, ?, 'sub', ?, 'client', ?, 1, 'test')
        ON CONFLICT DO NOTHING
        """.trimIndent(),
        id,
        "sign-in-$name",
        name,
        issuer,
        "$issuer/.well-known/openid-configuration",
        "$issuer/jwks",
        "$issuer/auth",
        "$issuer/token",
        "https://dp.example/login/oauth2/code/$name",
        "sealed:provider:$id:v1",
    )
    return id
}
