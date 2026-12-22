package co.datapipelines.application.business

import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessDirectoryLookupResult
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessPrincipalStatus
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.ValidityInterval
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.util.UUID

/** Principals, links, clients and bindings are stored as the command gave them (#1292 A8, R2-D13). */
internal class BusinessIdentityIntegrationTest : BusinessPortSuite() {
    private val admin by lazy { administrator() }

    private fun link(
        principalId: UUID,
        subject: String = "sub-$principalId",
        sourceRevision: Long = 1L,
    ) = BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), principalId, ISSUER, subject, sourceRevision)

    private fun service(owner: UUID): UUID =
        UUID.randomUUID().also { biz.applied(BusinessAdminCommand.CreatePrincipal(it, BusinessPrincipalKind.SERVICE, owner), admin) }

    @Test
    fun `binding a service client twice returns the stored revision`() {
        val clientId = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.RegisterClient(clientId, "svc", BusinessClientKind.CONFIDENTIAL), admin)
        val first = service(admin)
        val second = service(admin)

        biz.applied(BusinessAdminCommand.BindServiceClient(clientId, first), admin)
        biz.applied(BusinessAdminCommand.BindServiceClient(clientId, second), admin)

        val mapping = requireNotNull(bed.runtime.directory.findServiceByClient(clientId))
        mapping.revision shouldBe 2L
        mapping.servicePrincipalId shouldBe second
        bed.runtime.directory.findServiceByClient(UUID.randomUUID()) shouldBe null
    }

    @Test
    fun `every stored field is the one the command carried`() {
        val user = biz.human(admin)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val grant = biz.grant(user, roleId).copy(sourceRevision = 7L)
        val link = link(user, sourceRevision = 7L)
        val verifiedLinkId =
            biz.stageVerifiedPendingLink(
                user,
                email = "fields-$user@example.test",
                subject = "sub-v-$user",
                sourceRevision = 7L,
            )
        val client = BusinessAdminCommand.RegisterClient(UUID.randomUUID(), "off", BusinessClientKind.NATIVE, enabled = false)
        val binding =
            BusinessAdminCommand.UpsertDatasourceBinding(
                UUID.randomUUID(),
                UUID.randomUUID(),
                "logical",
                "physical",
                active = false,
            )
        listOf(grant, link, client, binding).forEach { biz.applied(it, admin) }

        biz.count("business_auth.assignments", "id = '${grant.assignmentId}' AND source_revision = 7") shouldBe 1L
        biz.count("business_auth.identity_link_intents", "id = '${link.linkId}' AND source_revision = 7") shouldBe 1L
        biz.count("business_auth.identity_links", "id = '${link.linkId}'") shouldBe 0L
        biz.count("business_auth.identity_links", "id = '$verifiedLinkId' AND source_revision = 7") shouldBe 1L
        biz.count("business_auth.clients", "id = '${client.clientId}' AND NOT enabled") shouldBe 1L
        biz.count("business_auth.datasource_bindings", "logical_name = 'logical' AND status = 'DISABLED'") shouldBe 1L

        // Raw CreatePendingIdentityLink intent cannot activate without verified enrollment (#1337).
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(link.linkId, 7L), admin) shouldBe conflict("raw_link_intent_unverified")
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 6L), admin) shouldBe conflict("stale_source_revision")
        biz.applied(BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 7L), admin)
        biz.refused(grant.copy(assignmentId = UUID.randomUUID(), sourceRevision = 0L), admin) shouldBe invalid("source_revision_invalid")
    }

    @Test
    fun `an issuer and subject belong to one person for good`() {
        val first = biz.human(admin)
        val verifiedLinkId = biz.stageVerifiedPendingLink(first, email = "shared-person@example.test", subject = "shared")

        // A second Business enrollment on the same subject is refused by the shared directory.
        io.kotest.assertions.throwables
            .shouldThrow<co.datapipelines.auth.business.BusinessSetupException> {
                bed.enrollment.reservePending(
                    co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt(
                        attemptId = UUID.randomUUID(),
                        linkId = UUID.randomUUID(),
                        principalId = biz.human(admin),
                        providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001"),
                        providerRevision = 1L,
                        issuer = ISSUER,
                        subject = "shared",
                        verifiedEmail = "other-person@example.test",
                    ),
                )
            }
        biz.refused(link(service(admin), "svc"), admin) shouldBe conflict("principal_ineligible_for_link")
        biz.refused(link(UUID.randomUUID()), admin) shouldBe concealed("principal_not_found")
        biz.refused(link(first, " "), admin) shouldBe invalid("text_out_of_bounds")

        biz.applied(BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 2L), admin)
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 2L), admin) shouldBe conflict("identity_link_already_active")
        bed.runtime.directory
            .lookup(ISSUER, "shared")
            .shouldBeInstanceOf<BusinessDirectoryLookupResult.Found>()
            .principal.id shouldBe first

        biz.applied(BusinessAdminCommand.RevokeIdentityLink(verifiedLinkId, 3L, "left"), admin)
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(verifiedLinkId, 9L), admin) shouldBe
            conflict("revoked_link_cannot_be_reactivated")
        biz.refused(BusinessAdminCommand.ActivateIdentityLink(UUID.randomUUID(), 1L), admin) shouldBe concealed("identity_link_not_found")
        bed.runtime.directory.lookup(ISSUER, "nobody") shouldBe BusinessDirectoryLookupResult.NotFound
    }

    @Test
    fun `a service has an active human owner and a human has none`() {
        val create = { kind: BusinessPrincipalKind, owner: UUID? -> BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), kind, owner) }
        val service = service(admin)
        biz.refused(create(BusinessPrincipalKind.HUMAN, admin), admin) shouldBe invalid("human_owner_forbidden")
        biz.refused(create(BusinessPrincipalKind.SERVICE, null), admin) shouldBe invalid("service_owner_required")
        biz.refused(create(BusinessPrincipalKind.SERVICE, UUID.randomUUID()), admin) shouldBe concealed("service_owner_not_found")
        biz.refused(create(BusinessPrincipalKind.SERVICE, service), admin) shouldBe conflict("service_owner_inactive_or_non_human")
        bed.runtime.directory
            .findPrincipal(service)
            ?.ownerPrincipalId shouldBe admin
    }

    @Test
    fun `only a confidential client is bound and only to an active service`() {
        val browser = biz.client(admin)
        val confidential = UUID.randomUUID()
        biz.applied(BusinessAdminCommand.RegisterClient(confidential, "svc", BusinessClientKind.CONFIDENTIAL), admin)
        val bind = { client: UUID, principal: UUID -> BusinessAdminCommand.BindServiceClient(client, principal) }

        biz.refused(bind(browser, service(admin)), admin) shouldBe conflict("service_client_must_be_confidential")
        biz.refused(bind(UUID.randomUUID(), service(admin)), admin) shouldBe concealed("client_not_found")
        biz.refused(bind(confidential, UUID.randomUUID()), admin) shouldBe concealed("service_principal_not_found")
        biz.refused(bind(confidential, admin), admin) shouldBe conflict("service_principal_ineligible")
    }

    @Test
    fun `a client admission names a known client and principal`() {
        val clientId = biz.client(admin)
        val admit = { client: UUID, principal: UUID ->
            BusinessAdminCommand.UpsertClientAdmission(UUID.randomUUID(), client, principal, "aud", BusinessClientAdmissionStatus.ACTIVE)
        }
        biz.refused(admit(UUID.randomUUID(), admin), admin) shouldBe concealed("client_not_found")
        biz.refused(admit(clientId, UUID.randomUUID()), admin) shouldBe concealed("principal_not_found")
        biz.refused(BusinessAdminCommand.SetClientEnabled(UUID.randomUUID(), enabled = true, reason = "new"), admin) shouldBe
            concealed("client_not_found")
        biz.applied(BusinessAdminCommand.SetClientEnabled(clientId, enabled = true, reason = "again"), admin)
    }

    @Test
    fun `overlapping intervals conflict and adjacent ones do not`() {
        val user = biz.human(admin)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val from = biz.now()
        val middle = from.plusSeconds(3600)
        val first = biz.grant(user, roleId, validity = ValidityInterval(from, middle))
        biz.applied(first, admin)

        val later = biz.grant(user, roleId, validity = ValidityInterval(middle, null))
        val overlapping = later.copy(validity = ValidityInterval(middle.minusSeconds(1), null))
        biz.refused(overlapping, admin) shouldBe conflict("overlapping_active_assignment")
        biz.refused(later.copy(assignmentId = first.assignmentId), admin) shouldBe conflict("assignment_id_taken")
        biz.applied(later, admin)
    }

    @ParameterizedTest
    @ValueSource(strings = ["principal", "role", "tenant", "disabled"])
    fun `a grant names a known active principal a selected role and a known tenant`(missing: String) {
        val user = biz.human(admin)
        val roleId = biz.standardRole(admin, biz.ordinaryPermission(admin))
        val grant = biz.grant(user, roleId)
        val unknown = UUID.randomUUID()
        when (missing) {
            "principal" -> {
                biz.refused(grant.copy(principalId = unknown), admin) shouldBe concealed("principal_not_found")
            }

            "role" -> {
                biz.refused(grant.copy(roleId = unknown), admin) shouldBe conflict("role_version_not_assignable")
            }

            "tenant" -> {
                biz.refused(grant.copy(targetScope = BusinessScope.tenant(unknown)), admin) shouldBe
                    concealed("tenant_not_found")
            }

            else -> {
                biz.applied(BusinessAdminCommand.SetPrincipalStatus(user, BusinessPrincipalStatus.DISABLED, "left"), admin)
                biz.refused(grant, admin) shouldBe conflict("principal_not_active")
            }
        }
    }

    private companion object {
        const val ISSUER = "https://idp.example"
    }
}
