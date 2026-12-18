package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

class RegistryPortsTest {
    @Test
    fun `registry enums round trip wire values and reject unknown values`() {
        for (side in RegistrySide.entries) {
            assertEquals(side, RegistrySide.fromWire(side.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { RegistrySide.fromWire("unknown") }

        for (protocol in ProviderProtocol.entries) {
            assertEquals(protocol, ProviderProtocol.fromWire(protocol.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { ProviderProtocol.fromWire("saml") }

        for (state in RegistryEntryState.entries) {
            assertEquals(state, RegistryEntryState.fromWire(state.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { RegistryEntryState.fromWire("PENDING") }

        for (source in ServiceKeySource.entries) {
            assertEquals(source, ServiceKeySource.fromWire(source.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { ServiceKeySource.fromWire("secret") }

        for (state in ServiceKeyState.entries) {
            assertEquals(state, ServiceKeyState.fromWire(state.wire))
        }
        assertThrows(IllegalArgumentException::class.java) { ServiceKeyState.fromWire("REVOKED") }

        assertEquals(BusinessClientAdmissionStatus.DISABLED, BusinessClientAdmissionStatus.fromWire("DISABLED"))
    }

    @Test
    @Suppress("LongMethod")
    fun `registry revision vector and resolved records enforce positive revisions and non blank pins`() {
        val vector =
            RegistryRevisionVector(
                registryRevision = 3L,
                providerRevision = 2L,
                providerVersion = 1L,
                installationRevision = 4L,
                bindingRevision = 5L,
                clientRevision = 6L,
                serviceMappingRevision = 7L,
                serviceKeyRevision = 8L,
                admissionRevision = 9L,
                admissionScopeRevision = 10L,
            )
        assertEquals(10L, vector.admissionScopeRevision)
        assertThrows(IllegalArgumentException::class.java) { RegistryRevisionVector(registryRevision = 0L) }
        assertThrows(IllegalArgumentException::class.java) { RegistryRevisionVector(providerRevision = 0L) }

        val now = Instant.parse("2026-10-01T12:00:00Z")
        val providerId = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val principalId = UUID.randomUUID()
        val ownerId = UUID.randomUUID()
        val bindingId = UUID.randomUUID()
        val admissionId = UUID.randomUUID()
        val scopeId = UUID.randomUUID()
        val ns = "business:default"

        val resolvedProvider =
            ResolvedProvider(
                providerId = providerId,
                registrationId = "google",
                side = RegistrySide.SYSTEM,
                protocol = ProviderProtocol.OIDC,
                displayName = "Google",
                issuerUri = "https://idp.example/google",
                discoveryUri = "https://idp.example/google/.well-known/openid-configuration",
                jwksUri = "https://idp.example/google/jwks",
                authorizationUri = "https://idp.example/google/auth",
                tokenUri = "https://idp.example/google/token",
                userInfoUri = "https://idp.example/google/userinfo",
                userNameAttribute = "sub",
                emailsUri = null,
                scopes = listOf("openid", "email", "profile"),
                callbackUri = "https://app.example/login/oauth2/code/google",
                approvedRedirects = setOf("https://app.example/login/oauth2/code/google"),
                approvedOrigins = setOf("https://idp.example"),
                clientId = "client-1",
                credentialRef = "v1:sealed",
                credentialVersion = 1,
                ownerId = "system-admin",
                metadataDigest = "abc",
                jwksDigest = "def",
                metadataExpiresAt = now.plusSeconds(3600),
                allowedChannels = setOf(WriteChannel.SCREEN),
                revisions = vector,
                fenceTargets = setOf(WriteFenceTargets.upstreamAuthority(ns, providerId.toString())),
                evaluatedAt = now,
            )
        assertEquals(providerId, resolvedProvider.providerId)
        assertThrows(IllegalArgumentException::class.java) { resolvedProvider.copy(registrationId = " ") }
        assertThrows(IllegalArgumentException::class.java) { resolvedProvider.copy(callbackUri = "") }
        assertThrows(IllegalArgumentException::class.java) { resolvedProvider.copy(credentialVersion = 0) }
        assertThrows(IllegalArgumentException::class.java) { resolvedProvider.copy(fenceTargets = emptySet()) }

        val serviceKey =
            ResolvedServiceKey(
                id = UUID.randomUUID(),
                clientId = clientId,
                kid = "kid-1",
                keySource = ServiceKeySource.PUBLIC_JWK,
                publicKeyJwkJson = """{"kty":"OKP"}""",
                managedJwksUri = null,
                ownerPrincipalId = ownerId,
                validFrom = now,
                validUntil = now.plusSeconds(3600),
                revision = 1L,
            )
        assertEquals("kid-1", serviceKey.kid)
        assertThrows(IllegalArgumentException::class.java) { serviceKey.copy(kid = " ") }
        assertThrows(IllegalArgumentException::class.java) { serviceKey.copy(validUntil = now) }
        assertThrows(IllegalArgumentException::class.java) { serviceKey.copy(revision = 0L) }

        val admission =
            ResolvedClientAdmission(
                clientId = clientId,
                clientCode = "portal-spa",
                clientKind = BusinessClientKind.BROWSER,
                displayName = "Portal SPA",
                pkceMethod = "S256",
                tokenEndpointAuthMethod = "none",
                browserOrigin = "https://portal.example",
                audience = "https://api.example/business",
                approvedRedirects = setOf("https://portal.example/callback"),
                approvedAudiences = setOf("https://api.example/business"),
                principalId = principalId,
                principalKind = BusinessPrincipalKind.HUMAN,
                serviceOwnerPrincipalId = null,
                serviceKeys = listOf(serviceKey),
                providerBindingIds = setOf(bindingId),
                admissionId = admissionId,
                admissionScopeId = scopeId,
                scope = BusinessScope.BUSINESS,
                allowedChannels = setOf(WriteChannel.SCREEN, WriteChannel.REST),
                revisions = vector,
                fenceTargets = setOf(WriteFenceTargets.clientAdmission(ns, clientId, principalId, "https://api.example/business")),
                evaluatedAt = now,
            )
        assertEquals(clientId, admission.clientId)
        assertThrows(IllegalArgumentException::class.java) { admission.copy(clientCode = "") }
        assertThrows(IllegalArgumentException::class.java) { admission.copy(allowedChannels = emptySet()) }

        val digest = Digest32.of(ByteArray(32) { 7 })
        val caller =
            VerifiedBusinessBrowserCaller(
                subjectPrincipalId = principalId,
                clientId = clientId,
                audience = "https://api.example/business",
                sessionId = UUID.randomUUID(),
                actorPrincipalId = ownerId,
                scope = BusinessScope.BUSINESS,
                contextRevision = 1L,
                sessionRevision = 2L,
                pageContextDigest = digest,
            )
        assertEquals(principalId, caller.subjectPrincipalId)
        assertThrows(IllegalArgumentException::class.java) { caller.copy(audience = " ") }
        assertThrows(IllegalArgumentException::class.java) { caller.copy(contextRevision = 0L) }
        assertThrows(IllegalArgumentException::class.java) { caller.copy(actorPrincipalId = principalId) }

        assertEquals(resolvedProvider, ProviderResolution.Resolved(resolvedProvider).provider)
        assertEquals(BusinessError.DENIED, ProviderResolution.Denied(BusinessError.DENIED, "disabled").error)
        assertEquals("db_down", ProviderResolution.Unavailable("db_down").reason)
        assertEquals(admission, ClientResolution.Resolved(admission).admission)
        assertEquals(BusinessError.DENIED, ClientResolution.Denied(BusinessError.DENIED, "disabled").error)
        assertEquals("db_down", ClientResolution.Unavailable("db_down").reason)
        assertEquals(BusinessBrowserCallerOutcome.Absent, BusinessBrowserCallerOutcome.Absent)
        assertEquals(caller, BusinessBrowserCallerOutcome.Verified(caller).caller)
        assertEquals(BusinessError.UNAUTHENTICATED, BusinessBrowserCallerOutcome.Rejected(BusinessError.UNAUTHENTICATED, "bad").error)
    }

    @Test
    @Suppress("LongMethod")
    fun `narrow write fence targets and closure scopes isolate sibling authorities`() {
        val ns = "business:default"
        val providerId = UUID.randomUUID()
        val clientId = UUID.randomUUID()
        val admissionId = UUID.randomUUID()
        val principalId = UUID.randomUUID()
        val tenantA = UUID.randomUUID()
        val tenantB = UUID.randomUUID()

        val bindingTarget = WriteFenceTargets.providerBinding(ns, providerId, clientId, "https://api.example/a")
        val siblingBinding = WriteFenceTargets.providerBinding(ns, providerId, clientId, "https://api.example/b")
        assertEquals(FenceDimension.OPERATION_BINDING, bindingTarget.dimension)
        assertFalse(bindingTarget == siblingBinding)

        val keyTarget = WriteFenceTargets.serviceKey(ns, clientId, "kid-1")
        val admissionTarget = WriteFenceTargets.clientAdmission(ns, clientId, principalId, "https://api.example/a")
        val scopeTarget = WriteFenceTargets.admissionScope(ns, admissionId, BusinessScope.tenant(tenantA))
        val memberA = WriteFenceTargets.membership(ns, principalId, tenantA)
        val memberB = WriteFenceTargets.membership(ns, principalId, tenantB)
        assertFalse(memberA == memberB)

        assertEquals(
            setOf(bindingTarget),
            ClosureScope.Authority.providerBinding(ns, providerId, clientId, "https://api.example/a").fenceTargets(ns),
        )
        assertEquals(setOf(keyTarget), ClosureScope.Authority.serviceKey(ns, clientId, "kid-1").fenceTargets(ns))
        assertEquals(
            setOf(admissionTarget),
            ClosureScope.Authority.clientAdmission(ns, clientId, principalId, "https://api.example/a").fenceTargets(ns),
        )
        assertEquals(
            setOf(scopeTarget),
            ClosureScope.Authority.admissionScope(ns, admissionId, BusinessScope.tenant(tenantA)).fenceTargets(ns),
        )
        assertEquals(setOf(memberA), ClosureScope.Authority.membership(ns, principalId, tenantA).fenceTargets(ns))
        assertEquals("business", WriteFenceTargets.scopeKey(BusinessScope.BUSINESS))
        assertEquals("tenant:$tenantA", WriteFenceTargets.scopeKey(BusinessScope.tenant(tenantA)))

        val authority =
            WriteAuthorityContext(
                callerKind = WriteCallerKind.HUMAN,
                callerId = principalId.toString(),
                clientId = clientId.toString(),
                subjectId = principalId.toString(),
                subjectKind = WriteSubjectKind.HUMAN,
                acting = false,
                actorId = null,
                channel = WriteChannel.REST,
                audience = "https://api.example/a",
                scope = WriteScopeKind.TENANT,
                tenantId = tenantA.toString(),
                workspaceId = null,
                resourceWorkspaceId = "ws-1",
                datasourceId = "ds-1",
                operationId = "record.create",
                version = 1,
                resourceId = "rec-1",
                resourceVersion = 1,
                policyId = "pol-1",
                policyVersion = 1,
                roleId = "role-1",
                action = "create",
                grantRevision = 1L,
                sid = UUID.randomUUID(),
                sessionRevision = 1L,
                contextRevision = 1L,
            )
        val fullTargets =
            WriteFenceTargets.forBusinessAdmission(
                namespace = ns,
                authority = authority,
                upstreamAuthorityTargets = setOf(WriteFenceTargets.upstreamAuthority(ns, providerId.toString())),
                extraTargets = setOf(bindingTarget, keyTarget, scopeTarget),
            )
        assertTrue(fullTargets.contains(bindingTarget))
        assertTrue(fullTargets.contains(keyTarget))
        assertTrue(fullTargets.contains(admissionTarget))
        assertTrue(fullTargets.contains(scopeTarget))
        assertTrue(fullTargets.contains(memberA))
        assertTrue(fullTargets.contains(WriteFenceTargets.upstreamAuthority(ns, providerId.toString())))
        assertFalse(fullTargets.contains(memberB))

        val businessWide = authority.copy(scope = WriteScopeKind.BUSINESS, tenantId = null)
        val businessTargets = WriteFenceTargets.forBusinessAdmission(ns, businessWide)
        assertTrue(businessTargets.contains(admissionTarget))
        assertFalse(businessTargets.contains(memberA))
    }

    @Test
    fun `reserved admin auth routes reject unauthorized business publication`() {
        assertTrue(ReservedRoutes.isBusiness("GET", "/api/business/v1/admin/auth/clients"))
        assertFalse(ReservedRoutes.isBusiness("GET", "/api/system/v1/admin/auth/providers"))
        val operations = ContractJson.fixture("business.json").path("operations").map(CatalogCodec::decode)
        val record = operations.first { it.pin.id == "record.read" }
        val forbidden = record.copy(route = record.route.copy(template = "/api/business/v1/admin/v1/hijack"))
        assertEquals(
            listOf(ContractViolation("/operations/0/route", "purpose")),
            CatalogChecks.validate("business", listOf(forbidden)),
        )
    }
}
