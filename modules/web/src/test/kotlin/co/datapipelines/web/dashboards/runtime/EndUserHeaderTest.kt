package co.datapipelines.web.dashboards.runtime

import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.visualization.DashboardEndUserText
import co.datapipelines.visualization.DashboardErrorCodes
import co.datapipelines.web.api.ApiErrorCatalog
import co.datapipelines.web.api.ApiException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.http.HttpStatus
import java.util.UUID

/**
 * #1124 D1, D2, D5 — [EndUserHeader]: the pure parse over every reason, who may send it, the order of the three
 * refusals, and that no refusal or printed id carries the value.
 */
class EndUserHeaderTest {
    @Test
    fun `one visible-ASCII value of 1 to 256 characters is the id`() {
        listOf("u", "user-42", "!~", "a".repeat(EndUserHeader.MAX_LENGTH), "550e8400-e29b-41d4-a716-446655440000").forEach { value ->
            withClue(value) {
                val parsed = EndUserHeader.parse(listOf(value)).shouldBeInstanceOf<EndUserHeader.Parsed.Present>()
                parsed.id.value shouldBe value
            }
        }
    }

    @Test
    fun `no occurrence is absent`() {
        EndUserHeader.parse(emptyList()) shouldBe EndUserHeader.Parsed.Absent
    }

    @Test
    fun `every malformed shape has its reason`() {
        mapOf(
            listOf("") to "empty",
            listOf("a".repeat(EndUserHeader.MAX_LENGTH + 1)) to "too_long",
            listOf("has space") to "bad_character",
            listOf("tab\there") to "bad_character",
            listOf("dé") to "bad_character",
            listOf("x\u007F") to "bad_character",
            listOf("a", "b") to "repeated",
            listOf("same", "same") to "repeated",
        ).forEach { (values, reason) ->
            withClue(values.toString().take(40)) { EndUserHeader.parse(values) shouldBe EndUserHeader.Parsed.Malformed(reason) }
        }
    }

    @Test
    fun `a bound dashboard key or a privileged interactive member may name an end user`() {
        EndUserHeader.mayNameEndUser(key(ApiKeyKind.DASHBOARD)) shouldBe true
        ApiKeyKind.entries.filter { it != ApiKeyKind.DASHBOARD }.forEach { kind ->
            withClue(kind) { EndUserHeader.mayNameEndUser(key(kind)) shouldBe false }
        }
        val roles =
            mapOf(
                WorkspaceRole.VIEWER to false,
                WorkspaceRole.AUTHOR to true,
                WorkspaceRole.PROMOTER to false,
                WorkspaceRole.WORKSPACE_ADMIN to true,
            )
        roles.keys.associateWith { EndUserHeader.mayNameEndUser(session(it)) } shouldBe roles
        EndUserHeader.mayNameEndUser(session(superAdmin = true)) shouldBe true
    }

    @Test
    fun `a caller that may not send it is refused 403 before the value is read, malformed or not`() {
        listOf(listOf(MARKER), listOf(""), listOf("bad value $MARKER"), listOf(MARKER, MARKER)).forEach { values ->
            val error = shouldThrow<ApiException> { EndUserHeader.decide(session(), values, readsEndUser = true) }
            error.code shouldBe DashboardErrorCodes.END_USER_REFUSED
            error.details shouldBe mapOf("reason" to "caller_may_not_send")
            ApiErrorCatalog.statusFor(error.code, error.details) shouldBe HttpStatus.FORBIDDEN
            noEcho(error)
        }
    }

    @Test
    fun `a dashboard key's malformed value is 400 with its reason, whether or not the version reads the end user`() {
        listOf(true, false).forEach { reads ->
            val error = shouldThrow<ApiException> { EndUserHeader.decide(key(ApiKeyKind.DASHBOARD), listOf("bad $MARKER"), reads) }
            error.code shouldBe DashboardErrorCodes.END_USER_REFUSED
            error.details shouldBe mapOf("reason" to "bad_character")
            ApiErrorCatalog.statusFor(error.code, error.details) shouldBe HttpStatus.BAD_REQUEST
            noEcho(error)
        }
    }

    @Test
    fun `a version that reads the end user without the header is missing - for a key and for a session alike`() {
        listOf(key(ApiKeyKind.DASHBOARD), session()).forEach { principal ->
            val error = shouldThrow<ApiException> { EndUserHeader.decide(principal, emptyList(), readsEndUser = true) }
            error.code shouldBe DashboardErrorCodes.END_USER_MISSING
            error.message shouldBe DashboardEndUserText.MISSING
            ApiErrorCatalog.userMessageFor(error.code) shouldBe DashboardEndUserText.MISSING
        }
    }

    @Test
    fun `the id passes when the version reads it, and is ignored when it does not`() {
        EndUserHeader.decide(key(ApiKeyKind.DASHBOARD), listOf(MARKER), readsEndUser = true)?.value shouldBe MARKER
        EndUserHeader.decide(key(ApiKeyKind.DASHBOARD), listOf(MARKER), readsEndUser = false) shouldBe null
        EndUserHeader.decide(session(), emptyList(), readsEndUser = false) shouldBe null
    }

    @Test
    fun `a printed id carries no value`() {
        EndUserId(MARKER).toString() shouldNotContain MARKER
        EndUserHeader.Parsed.Present(EndUserId(MARKER)).toString() shouldNotContain MARKER
    }

    private fun noEcho(error: ApiException) {
        (error.message ?: "") shouldNotContain MARKER
        error.details.toString() shouldNotContain MARKER
    }

    private fun session(
        role: WorkspaceRole = WorkspaceRole.VIEWER,
        superAdmin: Boolean = false,
    ) = AuthenticatedPrincipal(
        UUID.randomUUID(),
        "member@example.test",
        "Member",
        AuthMethod.OIDC,
        workspace = WorkspaceContext(UUID.randomUUID(), "example", role, superAdmin = superAdmin),
        superAdmin = superAdmin,
    )

    private fun key(kind: ApiKeyKind) =
        AuthenticatedPrincipal(UUID.randomUUID(), "key@example.test", "Key", AuthMethod.API_KEY, keyId = "k1", keyKind = kind)

    private companion object {
        const val MARKER = "end-user-marker-7f3a"
    }
}
