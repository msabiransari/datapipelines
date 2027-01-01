package co.datapipelines.authorization

import co.datapipelines.authorization.OauthContractFixtures.BACKEND
import co.datapipelines.authorization.OauthContractFixtures.CLIENT
import co.datapipelines.authorization.OauthContractFixtures.TENANT
import co.datapipelines.authorization.OauthContractFixtures.WORKSPACE
import co.datapipelines.authorization.OauthContractFixtures.action
import co.datapipelines.authorization.OauthContractFixtures.assertRefused
import co.datapipelines.authorization.OauthContractFixtures.clientPins
import co.datapipelines.authorization.OauthContractFixtures.consent
import co.datapipelines.authorization.OauthContractFixtures.mintAuthority
import co.datapipelines.authorization.OauthContractFixtures.selectors
import co.datapipelines.authorization.OauthContractFixtures.target
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The System side's pins, mint authorities and confirmations are whole or they do not exist (#1239 §A.1 and §A.2). */
class SystemOauthContractModelsTest {
    @Test
    fun `client and action pins are positive and name what they pin`() {
        assertRefused("Client pins must be positive") { clientPins.copy(incarnation = 0L) }
        assertRefused("Client pins must be positive") { clientPins.copy(ownerEpoch = 0L) }
        assertRefused("A client is registered for one resource") { clientPins.copy(resource = "") }
        val actionRule = "An action pin names an action at a positive revision"
        assertRefused(actionRule) { action.copy(action = " ") }
        assertRefused(actionRule) { action.copy(grantRevision = 0L) }
        assertEquals("", action.approvalPins)
    }

    @Test
    fun `a mint authority names a workspace with a role or neither`() {
        val workspace = mintAuthority()
        val system = workspace.copy(scope = SystemGrantScope.SYSTEM, workspaceId = null, role = null)
        assertEquals(null, system.role)

        val scopeRule = "A workspace authority names its workspace and role; a System authority names neither"
        assertRefused(scopeRule) { workspace.copy(workspaceId = null) }
        assertRefused(scopeRule) { workspace.copy(role = " ") }
        assertRefused(scopeRule) { workspace.copy(scope = SystemGrantScope.SYSTEM) }
        assertRefused(scopeRule) { system.copy(scope = SystemGrantScope.WORKSPACE) }
        assertRefused("An admission pin is positive") { workspace.copy(admissionRevision = 0L) }
        assertRefused("An action grant is listed once") { workspace.copy(actions = listOf(action, action.copy(grantRevision = 3L))) }
        assertRefused("A mint authority links fences") { workspace.copy(fenceTargets = emptySet()) }
    }

    @Test
    fun `selectors cover exactly their own operation`() {
        assertTrue(selectors.covers(target, action.action))
        val others =
            listOf(
                target.copy(workspaceId = TENANT),
                target.copy(workspaceId = null),
                target.copy(resourceId = CLIENT.toString()),
                target.copy(resourceVersion = 5),
                target.copy(resourceVersion = null),
                target.copy(channel = WriteChannel.REST),
                target.copy(operationId = "pipeline.cancel"),
                target.copy(operationId = null),
            )
        others.forEach { assertFalse(selectors.covers(it, action.action)) { "$it is covered" } }
        assertFalse(selectors.covers(target, "pipeline.delete"))
    }

    @Test
    fun `a selector is never blank and its version is positive`() {
        assertRefused("A selector is never blank") { selectors.copy(kid = " ") }
        assertRefused("A selector is never blank") { selectors.copy(operationId = "") }
        assertRefused("A selector is never blank") { selectors.copy(action = "") }
        assertRefused("A resource version is positive") { selectors.copy(version = 0) }
        assertEquals(WORKSPACE, selectors.workspaceId)
    }

    @Test
    fun `a confirmation joins the selected backend and another application for one action`() {
        val live = consent()
        assertEquals(BACKEND, live.backend.clientId)

        val backendRule = "The backend is the selected one"
        assertRefused(backendRule) { live.copy(backend = live.backend.copy(clientId = TENANT)) }
        assertRefused(backendRule) { live.copy(origin = live.origin.copy(clientId = BACKEND)) }

        val other = action.copy(action = "pipeline.delete")
        val actionRule = "Both halves approve the selected action"
        assertRefused(actionRule) { live.copy(origin = live.origin.copy(action = other)) }
        assertRefused(actionRule) { live.copy(backend = live.backend.copy(action = other)) }

        val revisionRule = "Confirmation revisions are positive"
        assertRefused(revisionRule) { live.copy(authorizationRevision = 0L) }
        assertRefused(revisionRule) { live.copy(originAuthorityRevision = 0L) }
        assertRefused(revisionRule) { live.copy(backendKeyRevision = 0L) }
        assertRefused("A confirmation names its resource") { live.copy(audience = " ") }
        assertRefused("Confirmation pins are positive") { live.origin.copy(incarnation = 0L) }
        assertRefused("Confirmation pins are positive") { live.backend.copy(admissionRevision = 0L) }
    }
}
