package co.datapipelines.auth

/**
 * The namespace adapter of this module's test application (#1337 r3 D2). Production answers only from the reviewed
 * contracts pinned in code; an OAuth 2.0 stub on a loopback address is a reviewed contract for these tests only. It lives
 * in test sources, and no main-source property, profile or bean condition selects it.
 */
object TestProviderContracts : ProviderNamespaceAdapter {
    private val LOOPBACK = Regex("^http://(localhost|127\\.0\\.0\\.1)(:\\d+)?/")

    override fun evidenceFor(
        proposedTrust: AuthProviderRow,
        pinned: PinnedProviderMetadata?,
    ): ProviderNamespaceAdapterEvidence {
        val endpoints = listOfNotNull(proposedTrust.authorizationUri, proposedTrust.tokenUri, proposedTrust.userInfoUri)
        val stub =
            proposedTrust.protocol == AuthProviderRow.PROTOCOL_OAUTH2 &&
                endpoints.size == ENDPOINTS &&
                endpoints.all { LOOPBACK.containsMatchIn(it) } &&
                !proposedTrust.userNameAttribute.isNullOrBlank()
        return if (stub) contractFor(proposedTrust) else ReviewedProviderContracts.evidenceFor(proposedTrust, pinned)
    }

    fun contractFor(row: AuthProviderRow) =
        ProviderNamespaceAdapterEvidence.IndependentOAuth2Contract(
            contractVersion = "oauth2:test-stub:v1",
            // One stub server is one fake identity service: its registrations share a namespace (r11 D1), another stub's do not.
            providerAdapterId = "test-stub:${java.net.URI(requireNotNull(row.userInfoUri)).authority}",
            authorizationUri = requireNotNull(row.authorizationUri),
            tokenUri = requireNotNull(row.tokenUri),
            userInfoUri = requireNotNull(row.userInfoUri),
            subjectAttribute = requireNotNull(row.userNameAttribute),
            emailsUri = row.emailsUri,
        )

    private const val ENDPOINTS = 3
}
