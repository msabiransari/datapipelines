package co.datapipelines.application.oauth

import co.datapipelines.application.registry.BusinessRequestAuthorizerAdapter
import co.datapipelines.application.registry.RegistryRig
import co.datapipelines.auth.BusinessAuthRoutes
import co.datapipelines.auth.BusinessBrowserPrincipal
import co.datapipelines.auth.BusinessRequestAuthResult
import co.datapipelines.auth.BusinessRequestAuthorizer
import co.datapipelines.auth.Permission
import co.datapipelines.auth.oauth.BusinessOpenOutcome
import co.datapipelines.authorization.BrowserSessionVerdict
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessBrowserCallerPort
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.mock.web.MockHttpServletRequest
import java.util.UUID

/**
 * The landed request authorizer (#1293, #1331) over the issuer's own browser caller (#1239 §A.2): a real session reaches the
 * registry administration on every spelling of a path, and only with the page it was shown. #1295 registers this pair.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessRegistryCallerIntegrationTest {
    private val rig = RegistryRig()

    @AfterAll
    fun close() = rig.close()

    /** The authorizer of one replica, and every path its caller port was asked about. */
    private inner class Boundary(
        world: BusinessPeopleWorld,
    ) {
        val paths = mutableListOf<String>()
        private val port = world.replicaA.issuer.browserCallers
        private val authorizer =
            BusinessRequestAuthorizerAdapter(
                callerPort =
                    BusinessBrowserCallerPort { authorization, cookie, page, path, method ->
                        paths += path
                        port.resolve(authorization, cookie, page, path, method)
                    },
                installationRepo = rig.bed.repositories.installation,
                identityRepo = rig.bed.repositories.identity,
                grantRepo = rig.bed.repositories.grants,
            )

        fun authenticate(request: MockHttpServletRequest): BusinessRequestAuthResult = authorizer.authenticate(request)

        /** Both steps of the chain, as one answer: the verified caller, or the first refusal. */
        fun admit(
            request: MockHttpServletRequest,
            permission: Permission = Permission.BUSINESS_CLIENTS_MANAGE,
        ): BusinessRequestAuthResult =
            when (val caller = authenticate(request)) {
                is BusinessRequestAuthResult.Verified -> authorizer.authorize(caller.principal, permission, request)
                else -> caller
            }
    }

    @Test
    fun `one administrator reads the registry on every spelling of its path, and only with the current page`() {
        val world = BusinessPeopleWorld(rig)
        val opened = world.session(administrator(world))
        val stale = world.session(world.member()).pageProof
        val boundary = Boundary(world)
        val spellings =
            mapOf(
                "plain" to MockHttpServletRequest("GET", CLIENTS),
                "encoded" to MockHttpServletRequest("GET", encoded(CLIENTS)),
                "mounted" to MockHttpServletRequest("GET", "/dp$CLIENTS").apply { contextPath = "/dp" },
                "mounted and encoded" to MockHttpServletRequest("GET", "/dp${encoded(CLIENTS)}").apply { contextPath = "/dp" },
            )
        val callers =
            spellings.map { (spelling, request) ->
                withClue(spelling) {
                    boundary.admit(request.from(opened)).reason() shouldBe "page_context_missing"
                    request.page(stale)
                    boundary.admit(request).reason() shouldBe "page_context_stale"
                    request.page(opened.pageProof)
                    boundary.admit(request).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>().principal
                }
            }
        boundary.paths.toSet() shouldBe setOf(CLIENTS)
        callers.map(::identity).toSet().size shouldBe 1
        callers.first().subjectPrincipalId shouldBe opened.selected?.principalId
    }

    @Test
    fun `the shared page needs no page of its own and hands out the one the registry then takes`() {
        val world = BusinessPeopleWorld(rig)
        val opened = world.session(administrator(world))
        val boundary = Boundary(world)

        val page = MockHttpServletRequest("GET", BusinessAuthRoutes.SHARED_AUTH_INDEX).from(opened, bearer = false)
        val shown = boundary.admit(page, SHARED).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>().principal
        shown.pageContextDigestHex shouldBe opened.pageProof
        boundary
            .admit(MockHttpServletRequest("GET", CLIENTS).from(opened).page(shown.pageContextDigestHex))
            .shouldBeInstanceOf<BusinessRequestAuthResult.Verified>()

        // Decoded once this names a literal percent sign: it is another path, and not the shared page.
        val literal = MockHttpServletRequest("GET", "/admin/aut%2568").from(opened, bearer = false)
        val refused = boundary.admit(literal, SHARED).shouldBeInstanceOf<BusinessRequestAuthResult.Denied>()
        listOf(refused.status, refused.code, refused.reason()) shouldBe
            listOf(FORBIDDEN, BusinessRequestAuthorizer.CODE_NOT_ALLOWED, "business_permission_required")
        boundary.paths.last() shouldBe "/admin/aut%68"

        val asked = boundary.paths.size
        boundary.admit(MockHttpServletRequest("GET", "/admin/a%2Fb").from(opened), SHARED).reason() shouldBe "business_off_surface"
        boundary.paths.size shouldBe asked
    }

    @Test
    fun `the page of an earlier context no longer reads the registry`() {
        val world = BusinessPeopleWorld(rig)
        val opened = world.session(administrator(world))
        val boundary = Boundary(world)
        val request = MockHttpServletRequest("GET", CLIENTS).from(opened).page(opened.pageProof)
        boundary.admit(request).shouldBeInstanceOf<BusinessRequestAuthResult.Verified>()

        rig.bed.migrator.update("UPDATE business_auth.sessions SET context_revision = context_revision + 1 WHERE entry_id IS NOT NULL")

        val refused = boundary.admit(request).shouldBeInstanceOf<BusinessRequestAuthResult.Denied>()
        refused.status shouldBe CONFLICT
        refused.code shouldBe BusinessRequestAuthorizer.CODE_CONTEXT_CHANGED
        refused.reason() shouldBe "earlier_context"
    }

    @Test
    fun `a person who still has to choose administers nothing, and ending that person leaves a sibling's session`() {
        val world = BusinessPeopleWorld(rig)
        val boundary = Boundary(world)
        val undecided = world.member()
        administer(world, undecided)
        val sibling = world.session(administrator(world))
        val choosing = world.session(undecided)
        choosing.state shouldBe "CHOOSING"
        val request = MockHttpServletRequest("GET", CLIENTS).from(choosing).page(choosing.pageProof)
        boundary.admit(request).reason() shouldBe "nothing_selected"

        world.biz.applied(
            BusinessAdminCommand.SetPrincipalStatus(undecided.principalId, BusinessPrincipalStatus.DISABLED, "left"),
            world.entries.admin,
        )

        world.signInSessions("state = 'REVOKED' AND subject_principal_id = '${undecided.principalId}'") shouldBe 1
        world.verify(choosing).shouldBeInstanceOf<BrowserSessionVerdict.Denied>()
        boundary.admit(request).shouldBeInstanceOf<BusinessRequestAuthResult.Denied>().status shouldBe UNAUTHORIZED
        boundary
            .admit(MockHttpServletRequest("GET", CLIENTS).from(sibling).page(sibling.pageProof))
            .shouldBeInstanceOf<BusinessRequestAuthResult.Verified>()
    }

    // ------------------------------------------------------------------ helpers

    /** A linked person whose only assignment is the seeded administration. */
    private fun administrator(world: BusinessPeopleWorld): LinkedPerson = world.linked().also { administer(world, it) }

    private fun administer(
        world: BusinessPeopleWorld,
        person: LinkedPerson,
    ): UUID =
        world.biz.granted(
            world.entries.admin,
            world.biz.grant(person.principalId, BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID, BusinessScope.BUSINESS),
            approved = true,
        )

    private fun MockHttpServletRequest.from(
        opened: BusinessOpenOutcome.Opened,
        bearer: Boolean = true,
    ) = apply {
        addHeader("Cookie", "__Host-dpa-${opened.clientId}=${opened.locator}")
        if (bearer) addHeader("Authorization", "Bearer ${opened.sessionBearer}")
    }

    private fun MockHttpServletRequest.page(proof: String) =
        apply {
            removeHeader(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER)
            addHeader(BusinessRequestAuthorizer.PAGE_CONTEXT_HEADER, proof)
        }

    private fun BusinessRequestAuthResult.reason(): Any? = shouldBeInstanceOf<BusinessRequestAuthResult.Denied>().details["reason"]

    /** Everything a caller is, except the id of the one request. */
    private fun identity(principal: BusinessBrowserPrincipal) = principal.copy(correlationId = NO_REQUEST)

    private fun encoded(path: String) = path.map { if (it.isLetter()) "%%%02X".format(it.code) else "$it" }.joinToString("")

    private companion object {
        const val CLIENTS = "/api/business/v1/admin/auth/clients"
        const val UNAUTHORIZED = 401
        const val FORBIDDEN = 403
        const val CONFLICT = 409
        val SHARED = Permission.AUTH_PROVIDERS_MANAGE
        val NO_REQUEST: UUID = UUID(0, 0)
    }
}
