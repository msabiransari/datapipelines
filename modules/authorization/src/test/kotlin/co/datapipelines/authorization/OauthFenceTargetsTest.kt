package co.datapipelines.authorization

import co.datapipelines.authorization.ClosureScope.Authority
import co.datapipelines.authorization.OauthContractFixtures.AUDIENCE
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.PERSON
import co.datapipelines.authorization.OauthContractFixtures.TENANT
import co.datapipelines.authorization.OauthContractFixtures.id
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test

/**
 * A withdrawal stops a write only when it closes the very fence the write linked (#1239 §A.4). Each narrow closure is
 * compared with the fence an admission links for the same thing, and no closure reaches the fence of another one.
 */
class OauthFenceTargetsTest {
    private val provider = id(20)
    private val link = id(21)
    private val scope = BusinessScope(BusinessScopeKind.TENANT, TENANT)

    /** Each narrow closure next to the fence an admission links for it. */
    private val pairs: List<Pair<Authority, FenceTarget>> =
        listOf(
            Authority.identityLink(NS, provider, link) to WriteFenceTargets.identityLink(NS, provider, link),
            Authority.delegatedOperation(NS, CLIENT, id(31)) to WriteFenceTargets.delegatedOperation(NS, CLIENT, id(31)),
            Authority.serviceKey(NS, CLIENT, "kid-1") to WriteFenceTargets.serviceKey(NS, CLIENT, "kid-1"),
            Authority.providerBinding(NS, provider, CLIENT, AUDIENCE) to WriteFenceTargets.providerBinding(NS, provider, CLIENT, AUDIENCE),
            Authority.clientAdmission(NS, CLIENT, PERSON, AUDIENCE) to WriteFenceTargets.clientAdmission(NS, CLIENT, PERSON, AUDIENCE),
            Authority.admissionScope(NS, id(11), scope) to WriteFenceTargets.admissionScope(NS, id(11), scope),
            Authority.clientAudience(NS, CLIENT, AUDIENCE) to WriteFenceTargets.clientAudience(NS, CLIENT, AUDIENCE),
            Authority.clientRedirect(NS, CLIENT, DIGEST) to WriteFenceTargets.clientRedirect(NS, CLIENT, DIGEST),
            Authority.membership(NS, PERSON, TENANT) to WriteFenceTargets.membership(NS, PERSON, TENANT),
            Authority.entryBinding(NS, id(23)) to WriteFenceTargets.entryBinding(NS, id(23).toString()),
            Authority.entryApproval(id(24)) to WriteFenceTargets.entryApproval(id(24).toString()),
        )

    @Test
    fun `every narrow closure closes exactly the fence an admission links for it`() {
        pairs.forEach { (closure, fence) -> assertEquals(setOf(fence), closure.fenceTargets(NS)) }
    }

    @Test
    fun `no narrow closure reaches the fence of another`() {
        assertEquals(pairs.size, pairs.flatMap { it.first.fenceTargets(NS) }.toSet().size)
        assertEquals(pairs.size, pairs.map { it.first.closed() }.toSet().size)
    }

    @Test
    fun `ending one identity link leaves the other link and the other provider alone`() {
        val closed = Authority.identityLink(NS, provider, link).fenceTargets(NS).single()
        assertNotEquals(closed, WriteFenceTargets.identityLink(NS, provider, id(25)))
        assertNotEquals(closed, WriteFenceTargets.identityLink(NS, id(26), link))
        assertNotEquals(closed, WriteFenceTargets.identityLink("system", provider, link))
        assertEquals(
            AuthorityKind.BINDING,
            Authority.identityLink(NS, provider, link).kind,
        )
    }

    @Test
    fun `a Business scope and a tenant scope of one admission have separate fences`() {
        assertEquals("business", WriteFenceTargets.scopeKey(BusinessScope.BUSINESS))
        assertEquals("tenant:$TENANT", WriteFenceTargets.scopeKey(scope))
    }

    private companion object {
        const val NS = "business"
        val DIGEST = "ab".repeat(32)
    }
}
