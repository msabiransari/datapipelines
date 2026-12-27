package co.datapipelines.web.sse

import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.DirectoryReservationState
import co.datapipelines.auth.LiveSessionAuthority
import co.datapipelines.auth.LoginMethod
import co.datapipelines.auth.ManagementMfaMode
import co.datapipelines.auth.MfaRepository
import co.datapipelines.auth.PrincipalLiveness
import co.datapipelines.auth.User
import co.datapipelines.auth.UserKind
import co.datapipelines.auth.UserService
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.auth.WorkspaceService
import co.datapipelines.executor.ExecutionRecord
import co.datapipelines.executor.ExecutionRepository
import co.datapipelines.web.dashboards.runtime.RefreshStreamAuthority
import co.datapipelines.web.parameters.stream.ParameterEvaluationStreamAuthority
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import java.time.Instant
import java.util.UUID

/**
 * #1417, row R7 for the three open-stream authorities: a provider session without MFA keeps its stream only while MFA is
 * not required, and loses it at the next write once its account, directory identity or binding ends, or its factor was
 * reset. Each case is reported per authority, so a judge that lost the mode is named.
 */
class LocalSessionStreamAuthorityTest {
    private val userId = UUID.randomUUID()
    private val executionId = UUID.randomUUID()
    private val signIn = UUID.randomUUID()
    private val opening = WorkspaceContext(UUID.randomUUID(), "alpha", WorkspaceRole.AUTHOR)
    private val directory = StreamBindingDirectory(userId)
    private val mfa = mockk<MfaRepository>()
    private val liveness = mockk<PrincipalLiveness> { every { check(userId, null) } returns null }
    private val workspaces =
        mockk<WorkspaceService> {
            every { contextFor(any(), any()) } returns opening
            every { resolveForSession(any(), any()) } returns opening
        }
    private val users = mockk<UserService> { every { snapshot(userId) } returns user() }
    private val run = mockk<ExecutionRecord> { every { isOwnRunOf(userId, any()) } returns true }
    private val executions = mockk<ExecutionRepository> { every { findById(opening.id, executionId) } returns run }

    private val subscriber =
        AuthenticatedPrincipal(
            userId = userId,
            email = "member@example.test",
            displayName = "Member",
            authMethod = AuthMethod.OIDC,
            loginMethod = LoginMethod.OIDC,
            workspaceName = opening.name,
            workspace = opening,
            bindingPin = directory.pin,
            revocationEpoch = 0,
            ceremonyId = signIn,
        )

    private val authorities: Map<String, (AuthenticatedPrincipal) -> StreamVerdict> =
        mapOf(
            "execution" to
                { ExecutionStreamAuthority(executions, liveness, workspaces, users, mfa, directory.port).verdict(it, executionId) },
            "parameter evaluation" to {
                ParameterEvaluationStreamAuthority(liveness, workspaces, users, mfa, directory.port, System::currentTimeMillis).verdict(it)
            },
            "dashboard refresh" to {
                RefreshStreamAuthority(liveness, workspaces, users, mockk(), mfa, directory.port).access(it).verdict
            },
        )

    private class Case(
        val label: String,
        val expected: StreamVerdict,
        val mode: ManagementMfaMode = ManagementMfaMode.NOT_REQUIRED,
        val active: Boolean = true,
        val directoryLogin: Boolean = true,
        val factorEpoch: Int? = null,
        val binding: DirectoryReservationState = DirectoryReservationState.ACTIVE,
    )

    private val cases =
        listOf(
            Case("a live session where MFA is not required", StreamVerdict.ALLOWED),
            Case("the same session where MFA is required", StreamVerdict.REVOKED, mode = ManagementMfaMode.REQUIRED),
            Case("the account is deactivated", StreamVerdict.REVOKED, active = false),
            Case("the directory identity is disabled", StreamVerdict.REVOKED, directoryLogin = false),
            Case("the binding is reset", StreamVerdict.REVOKED, binding = DirectoryReservationState.REVOKED),
            Case("the factor was reset since", StreamVerdict.REVOKED, factorEpoch = 1),
        )

    @TestFactory
    fun `a session without MFA`(): List<DynamicTest> =
        authorities.flatMap { (name, verdict) ->
            cases.map { case ->
                DynamicTest.dynamicTest("$name stream - ${case.label}") {
                    given(case)
                    verdict(subscriber) shouldBe case.expected
                }
            }
        }

    private fun given(case: Case) {
        directory.answer(state = case.binding)
        every { mfa.mode } returns case.mode
        every { mfa.readLiveSessionAuthority(userId, signIn, any(), any()) } returns
            LiveSessionAuthority(
                userId = userId,
                isActive = case.active,
                isAdmin = false,
                kind = UserKind.HUMAN,
                factorStatus = null,
                factorEpoch = case.factorEpoch,
                holdsDirectoryLogin = case.directoryLogin,
                holdsSignIn = true,
                factorEverReset = case.factorEpoch != null,
            )
    }

    private fun user() =
        User(
            id = userId,
            email = "member@example.test",
            displayName = "Member",
            provider = "test",
            providerSubject = "member",
            isActive = true,
            isAdmin = false,
            createdAt = Instant.EPOCH,
            updatedAt = Instant.EPOCH,
        )
}
