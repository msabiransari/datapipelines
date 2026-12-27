package co.datapipelines.application.authority

import co.datapipelines.application.admission.AdmissionSamples
import co.datapipelines.application.business.BusinessTransitionAdapters
import co.datapipelines.application.registry.RegistryTransitionTargetResolver
import co.datapipelines.application.transition.OauthClosing
import co.datapipelines.auth.oauth.OauthSide
import co.datapipelines.authorization.LiveAuthorityVerdict
import co.datapipelines.authorization.LiveWriteAuthority
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteScopeKind
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.util.UUID

/** Each write asks the side its scope belongs to, and a side that is not bound admits nothing (#1239 §A.4). */
class SystemWriteRoutingTest {
    private val registry = mockk<RegistryTransitionTargetResolver> { every { isBusy() } returns false }
    private val adapters = AuthorityTransitionAdapters(registry, mockk(), mockk())
    private val system = answering("system")
    private val business = answering("business")
    private val oauth = answering("oauth")
    private val unbound = LiveAuthorityVerdict.Unavailable(AuthorityTransitionAdapters.NOT_OWNED)

    @Test
    fun `System writes need no Business and Business writes never reach the System adapter`() {
        disclosure(WORKSPACE) shouldBe unbound
        adapters.bindSystemWrites(system)
        disclosure(WORKSPACE) shouldBe LiveAuthorityVerdict.Denied("system")
        disclosure(INSTANCE) shouldBe LiveAuthorityVerdict.Denied("system")
        disclosure(TENANT) shouldBe unbound
        bindBusiness()
        disclosure(TENANT) shouldBe LiveAuthorityVerdict.Denied("business")
        disclosure(WORKSPACE) shouldBe LiveAuthorityVerdict.Denied("system")
        shouldThrow<IllegalStateException> { adapters.bindSystemWrites(system) }
    }

    @Test
    fun `the Business OAuth authority wraps the bound one, once, and never answers for System`() {
        withoutBusiness { adapters.bindBusinessWrites { oauth } }
        adapters.bindSystemWrites(system)
        bindBusiness()
        adapters.bindBusinessWrites { ordinary -> oauth.also { ordinary shouldBe business } }
        disclosure(TENANT) shouldBe LiveAuthorityVerdict.Denied("oauth")
        disclosure(TENANT.copy(scope = WriteScopeKind.BUSINESS, tenantId = null)) shouldBe LiveAuthorityVerdict.Denied("oauth")
        disclosure(WORKSPACE) shouldBe LiveAuthorityVerdict.Denied("system")
        disclosure(INSTANCE) shouldBe LiveAuthorityVerdict.Denied("system")
        shouldThrow<IllegalStateException> { adapters.bindBusinessWrites { oauth } }
    }

    @Test
    fun `Business records the closes it owns and never those of a System OAuth closure`() {
        bindBusiness()
        val transition = UUID.randomUUID()
        OauthClosing.of(OauthSide.SYSTEM) { adapters.liveAuthority.invalidateOnClose(transition, emptyMap()) }
        verify(exactly = 0) { business.invalidateOnClose(any(), any()) }
        OauthClosing.of(OauthSide.BUSINESS) { adapters.liveAuthority.invalidateOnClose(transition, emptyMap()) }
        adapters.liveAuthority.invalidateOnClose(transition, emptyMap())
        verify(exactly = 2) { business.invalidateOnClose(transition, emptyMap()) }
    }

    /** Nothing to wrap yet, and a refused binding leaves the place free. */
    private fun withoutBusiness(bind: () -> Unit) {
        shouldThrow<IllegalStateException>(bind)
        disclosure(TENANT) shouldBe unbound
    }

    private fun bindBusiness() = adapters.bindBusiness(mockk<BusinessTransitionAdapters> { every { liveAuthority } returns business })

    private fun disclosure(authority: WriteAuthorityContext): LiveAuthorityVerdict {
        val decision = UUID.randomUUID()
        return adapters.liveAuthority.requireDisclosureAllowed(authority, decision)
    }

    private companion object {
        val TENANT = AdmissionSamples.authority()
        val WORKSPACE =
            TENANT.copy(
                scope = WriteScopeKind.WORKSPACE,
                tenantId = null,
                workspaceId = AdmissionSamples.workspaceId.toString(),
            )
        val INSTANCE = TENANT.copy(scope = WriteScopeKind.SYSTEM, tenantId = null)

        fun answering(name: String) =
            mockk<LiveWriteAuthority>(relaxed = true) {
                every { requireDisclosureAllowed(any(), any()) } returns LiveAuthorityVerdict.Denied(name)
            }
    }
}
