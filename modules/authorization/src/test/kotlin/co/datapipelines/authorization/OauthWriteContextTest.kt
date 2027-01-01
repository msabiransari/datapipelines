package co.datapipelines.authorization

import co.datapipelines.authorization.OauthContractFixtures.ACTOR
import co.datapipelines.authorization.OauthContractFixtures.ADMISSION
import co.datapipelines.authorization.OauthContractFixtures.ASSIGNMENT
import co.datapipelines.authorization.OauthContractFixtures.BACKEND
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.GRANT
import co.datapipelines.authorization.OauthContractFixtures.LINEAGE_FENCE
import co.datapipelines.authorization.OauthContractFixtures.PERSON
import co.datapipelines.authorization.OauthContractFixtures.SID
import co.datapipelines.authorization.OauthContractFixtures.TENANT
import co.datapipelines.authorization.OauthContractFixtures.WORKSPACE
import co.datapipelines.authorization.OauthContractFixtures.assertRefused
import co.datapipelines.authorization.OauthContractFixtures.businessGrant
import co.datapipelines.authorization.OauthContractFixtures.member
import co.datapipelines.authorization.OauthContractFixtures.operation
import co.datapipelines.authorization.OauthContractFixtures.pin
import co.datapipelines.authorization.OauthContractFixtures.service
import co.datapipelines.authorization.OauthContractFixtures.signIn
import co.datapipelines.authorization.OauthContractFixtures.systemGrant
import co.datapipelines.authorization.OauthContractFixtures.use
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * The write context a verified grant yields (#1239 §A.4): who calls, for whom, where, and which fences a write links. A
 * backend is always itself and never the person, and an operation the grant was not verified for yields nothing.
 */
class OauthWriteContextTest {
    @Test
    fun `a person writes as themselves in the tenant of the selected assignment`() {
        val context = requireNotNull(businessGrant().contextFor(use))
        assertEquals(WriteCallerKind.HUMAN, context.callerKind)
        assertEquals(PERSON.toString(), context.callerId)
        assertEquals(WriteScopeKind.TENANT, context.scope)
        assertEquals(TENANT.toString(), context.tenantId)
        assertNull(context.workspaceId)
        assertEquals(listOf(SID, 4L, 5L), listOf(context.sid, context.sessionRevision, context.contextRevision))
        assertEquals(3L, context.grantRevision)
        assertEquals(OauthGrantReference(RegistrySide.BUSINESS, GRANT), context.oauthGrant)
    }

    @Test
    fun `an actor is the caller and the target stays the subject`() {
        val context = requireNotNull(businessGrant(actor = ACTOR).contextFor(use))
        assertTrue(context.acting)
        assertEquals(listOf(ACTOR.toString(), ACTOR.toString()), listOf(context.callerId, context.actorId))
        assertEquals(PERSON.toString(), context.subjectId)
    }

    @Test
    fun `a Business service has no session and may hold the whole Business`() {
        val grant = businessGrant(kind = BusinessPrincipalKind.SERVICE, scope = BusinessScope.BUSINESS)
        val context = requireNotNull(grant.contextFor(use))
        assertEquals(WriteCallerKind.SERVICE, context.callerKind)
        assertEquals(WriteSubjectKind.SERVICE, context.subjectKind)
        assertEquals(WriteScopeKind.BUSINESS, context.scope)
        assertNull(context.tenantId)
        assertNull(context.sid)
    }

    @Test
    fun `a backend is the caller for exactly the confirmed operation`() {
        val grant = businessGrant(delegation = pin)
        val context = requireNotNull(grant.contextFor(use))
        assertEquals(WriteCallerKind.DELEGATED, context.callerKind)
        assertEquals(BACKEND.toString(), context.callerId)
        assertEquals(PERSON.toString(), context.subjectId)

        val others =
            listOf(
                use.copy(operationId = "report.read"),
                use.copy(version = 3),
                use.copy(channel = WriteChannel.MCP),
                use.copy(action = "report.delete"),
                use.copy(resourceId = "report-2"),
            )
        others.forEach { assertNull(grant.contextFor(it)) }
        // A person's own grant is not confined to one operation; its role and policy bound it.
        others.forEach { assertNotNull(businessGrant().contextFor(it)) }
    }

    @Test
    fun `a Business write links its assignment, its admission, its membership and its sign-in`() {
        val grant = businessGrant()
        val fences = grant.fencesFor(requireNotNull(grant.contextFor(use)))
        val expected =
            setOf(
                WriteFenceTargets.grant("business", ASSIGNMENT.toString()),
                WriteFenceTargets.session("business", SID),
                WriteFenceTargets.clientAdmission("business", CLIENT, PERSON, grant.audience),
                WriteFenceTargets.membership("business", PERSON, TENANT),
                LINEAGE_FENCE,
            )
        assertEquals(expected, fences intersect expected)
    }

    @Test
    fun `a Business grant refuses a shape that hides whose it is`() {
        assertRefused("A Business grant is stored on the Business side") { businessGrant(side = RegistrySide.SYSTEM) }
        val signInRule = "A person's grant has a sign-in, a service's has none"
        assertRefused(signInRule) { businessGrant(lineage = null) }
        assertRefused(signInRule) { businessGrant(kind = BusinessPrincipalKind.SERVICE, lineage = signIn) }
        assertRefused("Only a person's own session acts") { businessGrant(actor = ACTOR, delegation = pin) }
        assertRefused("Only a person's own session acts") { businessGrant(kind = BusinessPrincipalKind.SERVICE, actor = ACTOR) }
        assertRefused("A verified grant links fences") { businessGrant(fences = emptySet()) }
    }

    @Test
    fun `a System service writes in its workspace under its admitted role`() {
        val context = requireNotNull(systemGrant().contextFor(operation))
        assertEquals(WriteCallerKind.SERVICE, context.callerKind)
        assertEquals(service.userId.toString(), context.callerId)
        assertEquals(listOf(WriteScopeKind.WORKSPACE, WORKSPACE.toString()), listOf(context.scope, context.workspaceId))
        assertEquals("author", context.roleId)
        assertNull(context.sid)
    }

    @Test
    fun `a System-scope service has no role and is bounded by its admission`() {
        val context = requireNotNull(systemGrant(scope = SystemGrantScope.SYSTEM).contextFor(operation))
        assertEquals(WriteScopeKind.SYSTEM, context.scope)
        assertNull(context.workspaceId)
        assertEquals(ADMISSION.toString(), context.roleId)
    }

    @Test
    fun `a member and the backend of a member are different callers`() {
        val own = requireNotNull(systemGrant(subject = member).contextFor(operation))
        assertEquals(WriteCallerKind.HUMAN, own.callerKind)
        assertEquals(listOf(SID, 4L, 9L), listOf(own.sid, own.sessionRevision, own.contextRevision))

        val delegation = SystemGrantDelegation(OauthContractFixtures.consent(), 1L)
        val delegated = requireNotNull(systemGrant(subject = member, delegation = delegation).contextFor(operation))
        assertEquals(WriteCallerKind.DELEGATED, delegated.callerKind)
        assertEquals(CLIENT.toString(), delegated.callerId)
        assertEquals(PERSON.toString(), delegated.subjectId)
    }

    @Test
    fun `a System grant yields nothing for another action or target`() {
        val grant = systemGrant()
        assertNull(grant.contextFor(operation.copy(action = "pipeline.delete")))
        assertNull(grant.contextFor(operation.copy(resourceVersion = 5)))
        assertNull(grant.contextFor(operation.copy(resourceWorkspaceId = TENANT)))
        assertNull(grant.contextFor(operation.copy(channel = WriteChannel.REST)))
        assertNull(grant.contextFor(operation.copy(operationId = "pipeline.cancel")))
    }

    @Test
    fun `a System write links its admission and its lineage`() {
        val grant = systemGrant()
        val fences = grant.fencesFor(requireNotNull(grant.contextFor(operation)))
        assertTrue(WriteFenceTargets.grant("system", ADMISSION.toString()) in fences)
        assertTrue(LINEAGE_FENCE in fences)
    }

    @Test
    fun `a System grant refuses a shape that hides whose it is`() {
        val delegation = SystemGrantDelegation(OauthContractFixtures.consent(), 1L)
        assertRefused("Only a member delegates") { systemGrant(delegation = delegation) }
        val own = "A grant is its own reference"
        assertRefused(own) { systemGrant(reference = OauthGrantReference(RegistrySide.BUSINESS, GRANT)) }
        assertRefused(own) { systemGrant(reference = OauthGrantReference(RegistrySide.SYSTEM, PERSON)) }
        assertRefused("A member's grant has a sign-in, a service's has none") { systemGrant(subject = member, session = null) }
        assertRefused("A verified grant links fences") { systemGrant(fences = emptySet()) }
    }
}
