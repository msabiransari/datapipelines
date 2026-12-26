package co.datapipelines.application.registry

import co.datapipelines.auth.ProviderMetadataHttpClient
import co.datapipelines.auth.business.BusinessClientAdmissionRow
import co.datapipelines.auth.business.BusinessProviderBindingRow
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ClientResolution
import co.datapipelines.authorization.EntryKind
import co.datapipelines.authorization.EntryResolution
import co.datapipelines.authorization.EntryTenantConstraint
import co.datapipelines.authorization.VerifiedEntryRequest
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/**
 * #1338: what an entry may never stand in for. A native entry is its exact return and carries no origin; an entry fixed
 * to a tenant neither outlives that membership nor restores it; two clients whose returns share one callback host share
 * nothing else. Every denial leaves the sign-in side untouched.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class EntryBoundaryIntegrationTest {
    private val rig = RegistryRig()
    private val biz = rig.biz

    @BeforeEach
    fun reset() = rig.reset()

    @AfterAll
    fun close() = rig.close()

    @Test
    fun `a native entry resolves its exact return with no origin and no other path of the same host`() {
        val world = EntryWorld(rig)
        val listed = rig.businessOver(rig.bed.authority, BusinessTrustedOrigins(nativeRedirect = setOf(NATIVE_ORIGIN)))
        val entries = EntryFixture(rig.system, listed)
        val command =
            ClientCreateCmd("native-entry", "Native entry", "native", redirects = listOf(EXACT, OTHER_PATH), audiences = listOf(AUDIENCE))
        val client =
            listed
                .createClient(world.operator, command)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val binding = world.binding(client.id, "native")

        // The System side takes no origin for a native pair, so none can be stored to resolve against later.
        val withOrigin =
            EntryApproveCommand(
                entries.providerRevision(world.superAdmin, world.provider.id),
                "business",
                "native",
                NATIVE_ORIGIN,
                EXACT,
                UUID.randomUUID().toString(),
            )
        rig.system
            .approveEntry(world.superAdmin, world.provider.id, withOrigin)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe "native_origin_forbidden"
        rig.count("public.auth_entry_approvals") shouldBe 0

        val approval = entries.approve(world.superAdmin, world.provider.id, origin = null, redirect = EXACT, kind = "native")
        val entry = entries.bind(world.operator, client.id, approval, binding.id, AUDIENCE)
        val person = biz.human(world.admin)
        admit(world, client.id, person, BusinessScope.BUSINESS)
        val before = effectCounts()

        val exact = EntryFixture.request(client.id, world.provider.id, AUDIENCE, origin = null, redirect = EXACT)
        val resolved =
            rig.clientRegistry
                .resolve(client.id, AUDIENCE, person, BusinessScope.BUSINESS, exact)
                .shouldBeInstanceOf<ClientResolution.Resolved>()
                .admission.entry
        (resolved?.pins?.entryId to resolved?.origin) shouldBe (entry.entryId to null)
        // The other path is registered to this very client; only the approved return is an entry.
        listOf(OTHER_PATH, "$EXACT/", "$EXACT?next=1").forEach { redirect ->
            withClue(redirect) { resolve(exact.copy(redirect = redirect), person, BusinessScope.BUSINESS) shouldBe NOT_APPROVED }
        }
        shouldThrow<IllegalArgumentException> { exact.copy(trustedOrigin = NATIVE_ORIGIN) }
        val asBrowser = exact.copy(kind = EntryKind.BROWSER, trustedOrigin = NATIVE_ORIGIN)
        resolve(asBrowser, person, BusinessScope.BUSINESS) shouldBe NOT_APPROVED
        effectCounts() shouldBe before
    }

    @Test
    fun `an entry fixed to a tenant ends with that membership, and no entry action restores it`() {
        val world = EntryWorld(rig)
        biz.multiTenant(world.admin)
        val tenant = biz.tenant(world.admin)
        val other = biz.tenant(world.admin)
        val fixed = world.pair("fixed", tenant)
        val chooser = rig.entries.bind(world.operator, fixed.client.id, fixed.approval, fixed.binding.id, AUDIENCE)
        val person = biz.human(world.admin)
        listOf(tenant, other).forEach { biz.member(world.admin, it, person) }
        admit(world, fixed.client.id, person, BusinessScope.tenant(tenant), BusinessScope.tenant(other))
        val throughFixed = world.request(fixed)
        val throughChooser = world.request(fixed, tenant = null)
        val before = effectCounts()

        resolve(throughFixed, person, BusinessScope.tenant(tenant)) shouldBe EntryWorld.RESOLVED
        resolve(throughFixed, person, BusinessScope.tenant(other)) shouldBe "entry_tenant_mismatch"
        resolve(throughChooser, person, BusinessScope.tenant(tenant)) shouldBe EntryWorld.RESOLVED
        effectCounts() shouldBe before

        val removed =
            BusinessAdminCommand.UpsertMembership(UUID.randomUUID(), tenant, person, BusinessMembershipStatus.REVOKED, biz.always())
        biz.applied(removed, world.admin)
        val ended = memberships(person)
        val after = effectCounts()

        fun assertOnlyThatMembershipEnded() {
            resolve(throughFixed, person, BusinessScope.tenant(tenant)) shouldBe MEMBERSHIP_INACTIVE
            resolve(throughFixed, person, BusinessScope.tenant(other)) shouldBe "entry_tenant_mismatch"
            memberships(person) shouldBe ended
        }
        assertOnlyThatMembershipEnded()
        resolve(throughChooser, person, BusinessScope.tenant(tenant)) shouldBe MEMBERSHIP_INACTIVE
        resolve(throughChooser, person, BusinessScope.tenant(other)) shouldBe EntryWorld.RESOLVED
        effectCounts() shouldBe after

        // Ending the fixed entry and binding it again renews the entry, never the membership.
        rig.entries.end(world.operator, fixed.entry).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        resolve(throughChooser, person, BusinessScope.tenant(other)) shouldBe EntryWorld.RESOLVED
        val renewed = rig.entries.bind(world.operator, fixed.client.id, fixed.approval, fixed.binding.id, AUDIENCE, tenant)
        renewed.entryId shouldNotBe fixed.entry.entryId
        assertOnlyThatMembershipEnded()

        // So does a withdrawn pair approved and bound again.
        rig.entries
            .withdraw(world.superAdmin, world.provider.id, fixed.approval)
            .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        listOf(renewed, chooser).forEach { rig.entries.end(world.operator, it).shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>() }
        val again = rig.entries.approve(world.superAdmin, world.provider.id, fixed.origin, fixed.redirect)
        rig.entries.bind(world.operator, fixed.client.id, again, fixed.binding.id, AUDIENCE, tenant)
        assertOnlyThatMembershipEnded()
    }

    @Test
    fun `an administration and a tenant client on one callback host share neither client, entry nor scope`() {
        val world = EntryWorld(rig)
        biz.multiTenant(world.admin)
        val tenant = biz.tenant(world.admin)
        val administration = world.onSharedHost("administration", tenant = null)
        val school = world.onSharedHost("tenant", tenant)
        val operatorPerson = biz.human(world.admin)
        admit(world, administration.client.id, operatorPerson, BusinessScope.BUSINESS)
        val member = biz.human(world.admin)
        biz.member(world.admin, tenant, member)
        // The member's own admission also covers the Business scope: what refuses that scope below is the fixed entry.
        admit(world, school.client.id, member, BusinessScope.tenant(tenant), BusinessScope.BUSINESS)
        val one = EntryFixture.request(administration.client.id, world.provider.id, AUDIENCE, SHARED_ORIGIN, administration.redirect)
        val two = EntryFixture.request(school.client.id, world.provider.id, AUDIENCE, SHARED_ORIGIN, school.redirect, tenant)
        val before = effectCounts() + rows()

        resolve(one, operatorPerson, BusinessScope.BUSINESS) shouldBe EntryWorld.RESOLVED
        resolve(two, member, BusinessScope.tenant(tenant)) shouldBe EntryWorld.RESOLVED

        // Each client through the other's return, and each entry through the other's client.
        resolve(one.copy(redirect = school.redirect), operatorPerson, BusinessScope.BUSINESS) shouldBe NOT_APPROVED
        resolve(two.copy(redirect = administration.redirect), member, BusinessScope.tenant(tenant)) shouldBe NOT_APPROVED
        rig.clientRegistry
            .resolve(administration.client.id, AUDIENCE, operatorPerson, BusinessScope.BUSINESS, two)
            .word() shouldBe "entry_mismatch"
        rig.clientRegistry
            .resolve(school.client.id, AUDIENCE, member, BusinessScope.tenant(tenant), one)
            .word() shouldBe "entry_mismatch"
        // Each person at the other's client, and each scope through the other's entry.
        resolve(one, member, BusinessScope.BUSINESS) shouldBe "client_not_admitted"
        resolve(two, operatorPerson, BusinessScope.tenant(tenant)) shouldBe "client_not_admitted"
        resolve(one, operatorPerson, BusinessScope.tenant(tenant)) shouldBe "admission_scope_not_active"
        resolve(one.copy(tenant = EntryTenantConstraint.Fixed(tenant)), operatorPerson, BusinessScope.BUSINESS) shouldBe NOT_APPROVED
        resolve(two, member, BusinessScope.BUSINESS) shouldBe "entry_tenant_mismatch"
        resolve(two.copy(tenant = EntryTenantConstraint.None), member, BusinessScope.tenant(tenant)) shouldBe NOT_APPROVED
        effectCounts() + rows() shouldBe before
    }

    @Test
    fun `a second registration joins the first one's application only by naming its sibling and covering its tenants`() {
        val world = EntryWorld(rig)
        biz.multiTenant(world.admin)
        val tenant = biz.tenant(world.admin)
        val first = world.onSharedHost("first", tenant)
        val second = world.client("second", SHARED_ORIGIN, "$SHARED_ORIGIN/second/cb")
        val binding = world.binding(second.id, "second")
        val approval = rig.entries.approve(world.superAdmin, world.provider.id, SHARED_ORIGIN, "$SHARED_ORIGIN/second/cb")
        val clientsOnly = rig.callers.holding(world.admin, BusinessSeedPins.CLIENTS_MANAGE_ID)
        val joining = rig.entries.bindCommand(clientsOnly, second.id, approval, binding.id, AUDIENCE, sibling = first.entry)
        val before = rows()

        fun refusal(command: ClientEntryBindCommand): Pair<Int, String?> {
            val refused =
                rig.business
                    .bindClientEntry(
                        clientsOnly,
                        second.id,
                        command,
                    ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            rows() shouldBe before
            return refused.status to refused.reason
        }
        // The caller holds clients.manage over the installation, but not the tenant the first registration is fixed to.
        refusal(joining) shouldBe (FORBIDDEN to BusinessEntryPlans.TENANT_NOT_COVERED)
        val stale = joining.copy(expectedSiblingRevision = first.entry.entryRevision + 1, idempotencyKey = UUID.randomUUID().toString())
        refusal(stale) shouldBe (CONFLICT to BusinessEntryPlans.REVISION_MISMATCH)
        val unknown = joining.copy(siblingEntryId = UUID.randomUUID(), idempotencyKey = UUID.randomUUID().toString())
        refusal(unknown) shouldBe (NOT_FOUND to BusinessEntryPlans.ENTRY_NOT_FOUND)

        // With no sibling named the same caller only founds the second client's own application.
        val founded = rig.entries.bind(clientsOnly, second.id, approval, binding.id, AUDIENCE)
        founded.appKey shouldBe second.id
        // Once there, even full coverage does not move it into the first one's application.
        rig.business
            .bindClientEntry(
                world.operator,
                second.id,
                rig.entries.bindCommand(world.operator, second.id, approval, binding.id, AUDIENCE, tenant, first.entry),
            ).shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe BusinessEntryPlans.GROUP_CONFLICT

        // Control: a caller covering the tenant joins a third registration through the named sibling.
        val third = world.client("third", SHARED_ORIGIN, "$SHARED_ORIGIN/third/cb")
        val thirdPair = rig.entries.approve(world.superAdmin, world.provider.id, SHARED_ORIGIN, "$SHARED_ORIGIN/third/cb")
        rig.entries
            .bind(world.operator, third.id, thirdPair, world.binding(third.id, "third").id, AUDIENCE, sibling = first.entry)
            .appKey shouldBe first.client.id
    }

    @Test
    fun `registering an interactive client registers no entry and grants none`() {
        val world = EntryWorld(rig)
        val before = rig.count("business_auth.clients")
        val client = world.client("inert", "https://inert.example.test", "https://inert.example.test/cb")
        world.binding(client.id, "inert")
        val person = biz.human(world.admin)
        admit(world, client.id, person, BusinessScope.BUSINESS)

        rig.count("business_auth.clients") shouldBe before + 1
        rows() shouldBe emptyList()
        rig.count("public.auth_entry_approvals") shouldBe 0
        val redirect = "https://inert.example.test/cb"
        val request = EntryFixture.request(client.id, world.provider.id, AUDIENCE, "https://inert.example.test", redirect)
        resolve(request, person, BusinessScope.BUSINESS) shouldBe NOT_APPROVED
        rig.clientRegistry.resolve(client.id, AUDIENCE, person, BusinessScope.BUSINESS).word() shouldBe "entry_selection_required"
    }

    @Test
    fun `invalid browser hosts and excessive ports are refused before any row, and IPv4 and DNS hosts are stored`() {
        val world = EntryWorld(rig)

        fun approve(
            origin: String?,
            redirect: String,
            kind: String = "browser",
            side: String = "business",
        ) = rig.system.approveEntry(
            world.superAdmin,
            world.provider.id,
            EntryApproveCommand(
                rig.entries.providerRevision(world.superAdmin, world.provider.id),
                side,
                kind,
                origin,
                redirect,
                UUID.randomUUID().toString(),
            ),
        )

        val dns = "https://dns.example.test"
        val refusals =
            listOf(
                approve("https://[2001:db8::1]", "$dns/cb") to "entry_origin_invalid",
                approve("https://[2001:db8::1]", "https://[2001:db8::1]/cb") to "entry_origin_invalid",
                approve(dns, "https://[2001:db8::1]/cb") to "entry_redirect_invalid",
                approve(dns, "https://dns.example.test./cb") to "entry_redirect_invalid",
                approve(null, "$dns:65536/cb", kind = "native") to "entry_redirect_invalid",
                approve("https://dns.example.test.", "https://dns.example.test./cb") to "entry_origin_invalid",
                approve("$dns:123456", "$dns:123456/cb") to "entry_origin_invalid",
            )
        refusals.forEachIndexed { index, (outcome, reason) ->
            withClue(index) {
                val refused = outcome.shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
                (refused.status to refused.reason) shouldBe (BAD_REQUEST to reason)
            }
        }
        rig.count("public.auth_entry_approvals") shouldBe 0

        listOf("https://203.0.113.5", dns, "$dns:8443").forEach { origin ->
            withClue(origin) {
                approve(origin, "$origin/cb").shouldBeInstanceOf<RegistryCommandOutcome.Applied<EntryApprovalView>>().value.origin shouldBe
                    origin
            }
        }
        rig.count("public.auth_entry_approvals", "state = 'ACTIVE'") shouldBe 3
    }

    @Test
    fun `native approvals persist exact IPv6 and trailing dot returns without a browser origin`() {
        val world = EntryWorld(rig)
        listOf("https://[2001:db8::1]:8443/cb", "https://app.example.test./cb").forEach { redirect ->
            val approval = rig.entries.approve(world.superAdmin, world.provider.id, origin = null, redirect = redirect, kind = "native")
            rig.count(
                "public.auth_entry_approvals",
                "approval_id = ? AND kind = 'native' AND origin IS NULL AND redirect = ? AND state = 'ACTIVE'",
                approval.approvalId,
                redirect,
            ) shouldBe 1
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["https://[2001:DB8::1]:8443", "https://App.example.test.:443"])
    fun `native entries require the configured origin at bind and the exact approved return at resolution`(origin: String) {
        val world = EntryWorld(rig)
        val redirect = "$origin/cb"
        val metadata = ProviderMetadataHttpClient(rig.mapper)
        val trusted = BusinessTrustedOrigins(nativeRedirect = setOf(metadata.canonicalizeOrigin(origin)))
        val listed = rig.businessOver(rig.bed.authority, trusted)
        val entries = EntryFixture(rig.system, listed)
        val command = ClientCreateCmd("native-exact", "Exact", "native", redirects = listOf(redirect), audiences = listOf(AUDIENCE))
        val client =
            listed
                .createClient(world.operator, command)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val binding = world.binding(client.id, "native")
        val approval = entries.approve(world.superAdmin, world.provider.id, origin = null, redirect = redirect, kind = "native")
        val request = EntryFixture.request(client.id, world.provider.id, AUDIENCE, origin = null, redirect = redirect)
        val before = rows()
        val bind = entries.bindCommand(world.operator, client.id, approval, binding.id, AUDIENCE)
        rig.business
            .bindClientEntry(world.operator, client.id, bind)
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe "entry_origin_mismatch"
        rows() shouldBe before
        world.registry
            .resolveEntry(request)
            .shouldBeInstanceOf<EntryResolution.Denied>()
            .reason shouldBe NOT_APPROVED

        val entry = entries.bind(world.operator, client.id, approval, binding.id, AUDIENCE)
        val pins =
            world.registry
                .resolveEntry(request)
                .shouldBeInstanceOf<EntryResolution.Resolved>()
                .entry.pins
        pins.entryId shouldBe entry.entryId
        pins.approvalId shouldBe approval.approvalId
        world.recheck(pins) shouldBe EntryWorld.RESOLVED
        val other = if (origin.endsWith(".:443")) "${origin.removeSuffix(".:443")}:443/cb" else "$redirect/"
        world.registry
            .resolveEntry(request.copy(redirect = other))
            .shouldBeInstanceOf<EntryResolution.Denied>()
            .reason shouldBe
            NOT_APPROVED
    }

    /**
     * #1338 r6 E11 (C2S-3): a native return on explicit port 0 is not the default-port origin. With only the default-port
     * origin configured, or with `:0` written by the operator (canonicalised to the default as production does, #1396), a
     * registered and approved `:0` return does not bind and nothing resolves. The control binds a default-port return.
     */
    @ParameterizedTest
    @ValueSource(strings = [NATIVE_ORIGIN, "$NATIVE_ORIGIN:0"])
    fun `a native return on explicit port 0 does not bind against the default-port origin`(configured: String) {
        val world = EntryWorld(rig)
        val metadata = ProviderMetadataHttpClient(rig.mapper)
        val trusted = BusinessTrustedOrigins(nativeRedirect = setOf(metadata.canonicalizeOrigin(configured)))
        val listed = rig.businessOver(rig.bed.authority, trusted)
        val entries = EntryFixture(rig.system, listed)
        val portZero = "$NATIVE_ORIGIN:0/cb"
        val command =
            ClientCreateCmd("native-port0", "Port 0", "native", redirects = listOf(portZero, EXACT), audiences = listOf(AUDIENCE))
        val client =
            listed
                .createClient(world.operator, command)
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<ClientProfileView>>()
                .value.client
        val binding = world.binding(client.id, "native")
        val approval = entries.approve(world.superAdmin, world.provider.id, origin = null, redirect = portZero, kind = "native")
        val before = rows()

        listed
            .bindClientEntry(world.operator, client.id, entries.bindCommand(world.operator, client.id, approval, binding.id, AUDIENCE))
            .shouldBeInstanceOf<RegistryCommandOutcome.Rejected>()
            .reason shouldBe "entry_origin_mismatch"
        rows() shouldBe before
        world.registry
            .resolveEntry(EntryFixture.request(client.id, world.provider.id, AUDIENCE, origin = null, redirect = portZero))
            .shouldBeInstanceOf<EntryResolution.Denied>()
            .reason shouldBe NOT_APPROVED

        val control = entries.approve(world.superAdmin, world.provider.id, origin = null, redirect = EXACT, kind = "native")
        entries.bind(world.operator, client.id, control, binding.id, AUDIENCE)
        world.registry
            .resolveEntry(EntryFixture.request(client.id, world.provider.id, AUDIENCE, origin = null, redirect = EXACT))
            .shouldBeInstanceOf<EntryResolution.Resolved>()
    }

    private data class Shared(
        val client: co.datapipelines.auth.business.BusinessClientRow,
        val redirect: String,
        val entry: ClientEntryView,
    )

    /** One browser client whose return lives on the shared callback host, approved and bound under [tenant]. */
    private fun EntryWorld.onSharedHost(
        code: String,
        tenant: UUID?,
    ): Shared {
        val redirect = "$SHARED_ORIGIN/$code/cb"
        val client = client(code, SHARED_ORIGIN, redirect)
        val binding: BusinessProviderBindingRow = binding(client.id, code)
        val approval = rig.entries.approve(superAdmin, provider.id, SHARED_ORIGIN, redirect)
        return Shared(client, redirect, rig.entries.bind(operator, client.id, approval, binding.id, AUDIENCE, tenant))
    }

    /** Admits [person] to [clientId] at each of [scopes]. */
    private fun admit(
        world: EntryWorld,
        clientId: UUID,
        person: UUID,
        vararg scopes: BusinessScope,
    ) {
        val admission =
            rig.business
                .createAdmission(world.operator, AdmissionCreateCmd(clientId, person, AUDIENCE))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<BusinessClientAdmissionRow>>()
                .value
        scopes.forEach { scope ->
            rig.business
                .createTenantBinding(world.operator, TenantBindingCreateCmd(admission.id, scope.kind.wire, scope.tenantId))
                .shouldBeInstanceOf<RegistryCommandOutcome.Applied<*>>()
        }
    }

    private fun resolve(
        request: VerifiedEntryRequest,
        person: UUID,
        scope: BusinessScope,
    ): String = rig.clientRegistry.resolve(request.clientId, AUDIENCE, person, scope, request).word()

    private fun ClientResolution.word(): String =
        when (this) {
            is ClientResolution.Resolved -> EntryWorld.RESOLVED
            is ClientResolution.Denied -> reason
            is ClientResolution.Unavailable -> "unavailable:$reason"
        }

    /** What a resolution must never create: reservations, users, admissions, sessions and success receipts. */
    private fun effectCounts(): List<String> =
        listOf(
            "public.auth_directory_inventory",
            "public.users",
            "business_auth.client_admissions",
            "business_auth.sessions",
            "business_auth.command_receipts",
            "public.write_admissions",
        ).map { "$it=${rig.count(it)}" }

    /** Every application and entry row, whole. */
    private fun rows(): List<String> =
        listOf("business_auth.applications", "business_auth.client_entries").flatMap { table ->
            rig.bed.migrator.queryForList("SELECT t::text FROM $table t ORDER BY 1", String::class.java).map {
                checkNotNull(it) { "the query selects only non-null values" }
            }
        }

    private fun memberships(person: UUID): List<String> =
        rig.bed.migrator
            .queryForList(
                "SELECT t::text FROM business_auth.memberships t WHERE principal_id = ? ORDER BY 1",
                String::class.java,
                person,
            ).map { checkNotNull(it) { "the query selects only non-null values" } }

    private companion object {
        const val AUDIENCE = EntryWorld.AUDIENCE
        const val NATIVE_ORIGIN = "https://app.example.test"
        const val EXACT = "$NATIVE_ORIGIN/callback"
        const val OTHER_PATH = "$NATIVE_ORIGIN/other"
        const val SHARED_ORIGIN = "https://callback.example.test"
        const val NOT_APPROVED = "entry_not_approved"
        const val MEMBERSHIP_INACTIVE = "membership_inactive"
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val CONFLICT = 409
    }
}
