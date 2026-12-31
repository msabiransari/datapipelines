package co.datapipelines.auth

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class RegistryClientRegistrationRepositoryTest {
    private val now = Instant.parse("2026-10-01T12:00:00Z")

    private val sealer =
        object : SecretSealer {
            override fun seal(
                plaintext: String,
                aad: String,
            ): ByteArray = "$aad:$plaintext".toByteArray(Charsets.UTF_8)

            override fun open(
                sealed: ByteArray,
                aad: String,
            ): String {
                val decoded = sealed.toString(Charsets.UTF_8)
                require(decoded.startsWith("$aad:")) { "AAD mismatch" }
                return decoded.removePrefix("$aad:")
            }
        }

    @Test
    fun `exposes only active non-expired system-enabled providers and fails closed on AAD mismatch`() {
        val repo = mockk<AuthProviderRepository>()
        val activeId = UUID.randomUUID()
        val bizOnlyId = UUID.randomUUID()
        val expiredId = UUID.randomUUID()
        val badAadId = UUID.randomUUID()

        val activeRow = sampleRow(activeId, "google", systemEnabled = true, aad = activeId.toString())
        val bizOnlyRow = sampleRow(bizOnlyId, "biz-idp", systemEnabled = false, aad = bizOnlyId.toString())
        val expiredRow =
            sampleRow(expiredId, "expired-idp", systemEnabled = true, aad = expiredId.toString())
                .copy(metadataExpiresAt = now.minusSeconds(10))
        val badAadRow = sampleRow(badAadId, "tampered", systemEnabled = true, aad = "wrong-provider-id")

        every { repo.findProviderByRegistrationId("google") } returns activeRow
        every { repo.findProviderByRegistrationId("biz-idp") } returns bizOnlyRow
        every { repo.findProviderByRegistrationId("expired-idp") } returns expiredRow
        every { repo.findProviderByRegistrationId("tampered") } returns badAadRow
        every { repo.listActiveSystemProviders() } returns listOf(activeRow, expiredRow, badAadRow)
        every { repo.findProviderNamespace(any(), 1L) } answers { namespace(firstArg(), AuthProviderNamespaceRow.STATE_VERIFIED) }

        val registrations = RegistryClientRegistrationRepository(repo, sealer) { now }
        val resolved = registrations.findByRegistrationId("google")!!
        resolved.registrationId shouldBe "google"
        resolved.clientSecret shouldBe "secret-1"
        registrations.findByRegistrationId("biz-idp") shouldBe null
        registrations.findByRegistrationId("expired-idp") shouldBe null
        registrations.findByRegistrationId("tampered") shouldBe null
        registrations.listActiveRegistrations().map { it.registrationId } shouldBe listOf("google")
    }

    /**
     * #1337 r14 N2: every lookup a sign-in starts from answers for an unverified registration what it answers for a disabled
     * one. The namespace counts at the row's own revision only.
     */
    @Test
    fun `a registration without a verified namespace at its current revision is answered as a disabled one`() {
        val repo = mockk<AuthProviderRepository>()
        val states =
            mapOf(
                "verified" to AuthProviderNamespaceRow.STATE_VERIFIED,
                "quarantined" to AuthProviderNamespaceRow.STATE_QUARANTINED,
                "disputed" to AuthProviderNamespaceRow.STATE_DISPUTED,
                "missing" to null,
            )
        val rows = states.mapValues { (name, _) -> UUID.randomUUID().let { sampleRow(it, name, systemEnabled = true, it.toString()) } }
        val disabled = UUID.randomUUID().let { sampleRow(it, "disabled", systemEnabled = true, it.toString()) }.copy(state = "DISABLED")
        (rows + ("disabled" to disabled)).forEach { (name, row) ->
            every { repo.findProviderByRegistrationId(name) } returns row
            every { repo.findProviderById(row.id) } returns row
            every { repo.findProviderNamespace(row.id, 1L) } returns
                (if (name == "disabled") AuthProviderNamespaceRow.STATE_VERIFIED else states[name])?.let { namespace(row.id, it) }
        }
        every { repo.listActiveSystemProviders() } returns rows.values.toList()
        val registrations = RegistryClientRegistrationRepository(repo, sealer) { now }

        fun answers(name: String) =
            listOf(
                registrations.findByRegistrationId(name)?.registrationId,
                registrations.findActiveSystemProvider(name)?.registrationId,
                registrations.findActiveSystemProviderById((rows[name] ?: disabled).id)?.registrationId,
            )

        answers("disabled") shouldBe listOf(null, null, null)
        listOf("quarantined", "disputed", "missing").forEach { withClue(it) { answers(it) shouldBe answers("disabled") } }
        answers("verified") shouldBe List(3) { "verified" }
        registrations.listActiveRegistrations().map { it.registrationId } shouldBe listOf("verified")
    }

    private fun namespace(
        providerId: UUID,
        state: String,
    ) = AuthProviderNamespaceRow(
        providerId = providerId,
        providerRevision = 1L,
        namespaceKind = NamespaceKind.OIDC_ISSUER,
        namespaceValue = "https://idp.example",
        subjectRuleId = "oidc:sub:v1",
        evidenceRevision = "rev:1",
        state = state,
        createdAt = now,
        updatedAt = now,
    )

    private fun sampleRow(
        id: UUID,
        regId: String,
        systemEnabled: Boolean,
        aad: String,
    ): AuthProviderRow =
        AuthProviderRow(
            id = id,
            registrationId = regId,
            protocol = AuthProviderRow.PROTOCOL_OIDC,
            state = AuthProviderRow.STATE_ACTIVE,
            systemEnabled = systemEnabled,
            displayName = regId,
            issuerUri = "https://idp.example/$regId",
            discoveryUri = "https://idp.example/$regId/.well-known/openid-configuration",
            jwksUri = "https://idp.example/$regId/jwks",
            authorizationUri = "https://idp.example/$regId/authorize",
            tokenUri = "https://idp.example/$regId/token",
            userInfoUri = "https://idp.example/$regId/userinfo",
            userNameAttribute = "sub",
            emailsUri = null,
            scopes = listOf("openid", "email", "profile"),
            pictureHosts = emptyList(),
            trustEmailWithoutVerifiedClaim = false,
            approvedRedirects = listOf("https://dp.example/login/oauth2/code/$regId"),
            approvedOrigins = listOf("https://idp.example"),
            callbackUri = "https://dp.example/login/oauth2/code/$regId",
            clientId = "cid-$regId",
            credentialRef = "sealed:provider:$id:v1",
            credentialVersion = 1,
            clientSecretSealed = sealer.seal("secret-1", aad),
            encryptionKeyVersion = 1,
            ownerId = "admin",
            currentVersion = 1L,
            revision = 1L,
            metadataExpiresAt = now.plusSeconds(3600),
            revokedAt = null,
            createdAt = now,
            updatedAt = now,
        )
}
