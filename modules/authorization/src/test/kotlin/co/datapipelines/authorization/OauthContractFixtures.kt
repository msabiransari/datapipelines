package co.datapipelines.authorization

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import java.time.Instant
import java.util.UUID

/** Synthetic values the OAuth contract tests share; every id names its own part. */
internal object OauthContractFixtures {
    val NOW: Instant = Instant.parse("2026-12-01T00:00:00Z")
    val LATER: Instant = NOW.plusSeconds(600)
    val PERSON = id(1)
    val ACTOR = id(2)
    val CLIENT = id(3)
    val BACKEND = id(4)
    val TENANT = id(5)
    val WORKSPACE = id(6)
    val RESOURCE = id(7)
    val ASSIGNMENT = id(8)
    val ROLE = id(9)
    val SID = id(10)
    val ADMISSION = id(11)
    val GRANT = id(12)
    const val AUDIENCE = "https://dp.example/api/business/v1/"
    const val SYSTEM_AUDIENCE = "https://dp.example/api/system/v1/"
    val LINEAGE_FENCE = WriteFenceTargets.identityLink("business", id(20), id(21))

    fun id(number: Int): UUID = UUID(0L, number.toLong())

    fun assertRefused(
        message: String,
        build: () -> Any?,
    ) = assertEquals(message, assertThrows(IllegalArgumentException::class.java) { build() }.message)

    val signIn = BusinessSignInLineage(id(20), 1L, id(22), 1L, id(21), 1L, id(23))

    val selection = BusinessSelection(PERSON, ASSIGNMENT, 3L, ROLE, "reader", 1, BusinessScope(BusinessScopeKind.TENANT, TENANT))

    fun session(state: BusinessSessionState = BusinessSessionState.ACTIVE) =
        VerifiedBusinessSession(
            sid = SID,
            clientId = CLIENT,
            audience = AUDIENCE,
            origin = "https://app.example",
            state = state,
            subjectPrincipalId = PERSON.takeUnless { state == BusinessSessionState.UNBOUND },
            actorPrincipalId = ACTOR.takeIf { state == BusinessSessionState.ACTING },
            lineage = signIn.takeUnless { state == BusinessSessionState.UNBOUND },
            selection = selection.takeIf { state == BusinessSessionState.ACTIVE || state == BusinessSessionState.ACTING },
            sessionRevision = 4L,
            contextRevision = 5L,
            expiresAt = LATER,
            verifiedAt = NOW,
        )

    val use =
        BusinessOperationUse(
            operationId = "report.write",
            version = 2,
            action = "report.change",
            resourceId = "report-1",
            resourceVersion = 7,
            channel = WriteChannel.REST,
            resourceWorkspaceId = WORKSPACE,
            datasourceId = "warehouse",
            policyId = "policy-1",
            policyVersion = 6,
        )

    val pin = BusinessDelegationPin(id(30), BACKEND, id(31), 2L, use.delegated)

    fun businessGrant(
        kind: BusinessPrincipalKind = BusinessPrincipalKind.HUMAN,
        actor: UUID? = null,
        delegation: BusinessDelegationPin? = null,
        side: RegistrySide = RegistrySide.BUSINESS,
        scope: BusinessScope = selection.scope,
        lineage: BusinessSignInLineage? = signIn.takeIf { kind == BusinessPrincipalKind.HUMAN },
        fences: Set<FenceTarget> = setOf(LINEAGE_FENCE),
    ) = VerifiedBusinessGrant(
        reference = OauthGrantReference(side, GRANT),
        clientId = CLIENT,
        audience = AUDIENCE,
        subjectPrincipalId = PERSON,
        subjectKind = kind,
        actorPrincipalId = actor,
        selection = selection.copy(scope = scope),
        session = BusinessGrantSession(SID, 4L, 5L).takeIf { kind == BusinessPrincipalKind.HUMAN },
        lineage = lineage,
        delegation = delegation,
        fenceTargets = fences,
        expiresAt = LATER,
        verifiedAt = NOW,
    )

    val action = SystemActionPin("pipeline.run", id(40), 2L, null)
    val member = SystemSubject.Member(PERSON, id(41), 3)
    val service = SystemSubject.Service(id(42), 1L, "kid-1", 1L)
    val clientPins = SystemClientPins(CLIENT, "serving_service", "service", SYSTEM_AUDIENCE, 1L, id(43), 1L)

    val selectors =
        SystemDelegationSelectors(WORKSPACE, BACKEND, "kid-2", RESOURCE, "pipeline.execute", 4, WriteChannel.MCP, action.action)

    val target = SystemUseTarget(WORKSPACE, RESOURCE.toString(), 4, WriteChannel.MCP, "pipeline.execute")

    val operation =
        SystemOperation(
            operationId = "pipeline.execute",
            version = 1,
            action = action.action,
            resourceId = RESOURCE.toString(),
            resourceVersion = 4,
            channel = WriteChannel.MCP,
            resourceWorkspaceId = WORKSPACE,
            datasourceId = "warehouse",
            policyId = "policy-2",
            policyVersion = 1,
        )

    fun consent() =
        LockedSystemConsent(
            authorizationId = id(50),
            authorizationRevision = 1L,
            familyId = id(51),
            member = member,
            selectors = selectors,
            audience = SYSTEM_AUDIENCE,
            originAuthorityId = id(52),
            originAuthorityRevision = 1L,
            origin = SystemDelegationParty(CLIENT, 1L, id(53), 1L, action),
            backend = SystemDelegationParty(BACKEND, 1L, id(54), 1L, action),
            backendKeyRevision = 1L,
            expiresAt = LATER,
        )

    fun mintAuthority() =
        SystemMintAuthority(
            client = clientPins,
            subject = service,
            scope = SystemGrantScope.WORKSPACE,
            workspaceId = WORKSPACE,
            role = "author",
            admissionId = ADMISSION,
            admissionRevision = 1L,
            actions = listOf(action),
            expiresAt = null,
            fenceTargets = setOf(LINEAGE_FENCE),
        )

    fun systemGrant(
        subject: SystemSubject = service,
        scope: SystemGrantScope = SystemGrantScope.WORKSPACE,
        delegation: SystemGrantDelegation? = null,
        reference: OauthGrantReference = OauthGrantReference(RegistrySide.SYSTEM, GRANT),
        session: SystemGrantSession? = SystemGrantSession(SID, 4L, id(52), 9L).takeIf { subject is SystemSubject.Member },
        fences: Set<FenceTarget> = setOf(LINEAGE_FENCE),
    ) = VerifiedSystemGrant(
        reference = reference,
        lineage =
            SystemGrantLineage(
                grantId = GRANT,
                client = clientPins,
                subject = subject,
                scope = scope,
                workspaceId = WORKSPACE.takeIf { scope == SystemGrantScope.WORKSPACE },
                role = "author".takeIf { scope == SystemGrantScope.WORKSPACE },
                admissionId = ADMISSION,
                admissionRevision = 1L,
                actions = listOf(action),
                expiresAt = LATER,
            ),
        action = action,
        target = target,
        grantRevision = 2L,
        session = session,
        fenceTargets = fences,
        verifiedAt = NOW,
        delegation = delegation,
    )
}
