package co.datapipelines.integration

import co.datapipelines.auth.oauth.NewSystemConsentFamily
import co.datapipelines.auth.oauth.SignInPin
import co.datapipelines.auth.oauth.SystemConsentFamilyRepository
import co.datapipelines.authorization.LockedSystemConsent
import co.datapipelines.authorization.SystemDelegationParty
import co.datapipelines.authorization.SystemDelegationSelectors
import co.datapipelines.authorization.SystemSubject
import co.datapipelines.authorization.WriteChannel
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.restassured.response.Response
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * One delegation backend of a live installation, and one operation [person] confirmed it may do for them (#1239 §A.2). The
 * person must already hold a token of their application: minting it created the authority the confirmation rests on. The
 * confirmation itself is what #1333 will record; everything after it is the shipped pickup and exchange.
 */
internal class OauthLiveDelegation(
    private val installation: OauthLiveInstallation,
    private val person: LivePerson,
    /** Without its key the backend is not registered for delegation; [register] supplies it. */
    registered: Boolean = true,
) {
    val backend = OauthLiveService()
    private val resourceId = UUID.randomUUID()
    private val selectors =
        SystemDelegationSelectors(
            installation.workspace,
            backend.id,
            OauthLiveService.KID,
            resourceId,
            OPERATION,
            VERSION,
            WriteChannel.REST,
            OauthLiveInstallation.WRITE,
        )

    init {
        installation.client("serving_delegation", "delegation", null, "[]", backend.id)
        installation.admission(backend.id, person.id)
        if (registered) register()
        confirm()
    }

    fun register() {
        installation.owner.update(
            "INSERT INTO public.oauth_system_delegation_keys (id, client_id, kid, public_jwk_json, valid_from, valid_until) " +
                "VALUES (gen_random_uuid(), ?, ?, CAST(? AS jsonb), now() - INTERVAL '1 hour', now() + INTERVAL '1 day')",
            backend.id,
            OauthLiveService.KID,
            backend.publicJwk(),
        )
    }

    /** The pickup of exactly this confirmation, by the person's own application. */
    fun authorize(port: Int): Response =
        person.at.via(port).authorize(
            person.browser.cookies,
            mapOf(
                "purpose" to PURPOSE,
                "workspace_id" to selectors.workspaceId.toString(),
                "backend_id" to selectors.backendId.toString(),
                "kid" to selectors.kid,
                "resource_id" to selectors.resourceId.toString(),
                "operation_id" to selectors.operationId,
                "version" to selectors.version.toString(),
                "channel" to selectors.channel.wire,
                "action" to selectors.action,
            ),
        )

    fun code(port: Int): String {
        val answer = authorize(port)
        answer.statusCode shouldBe OauthAnswers.FOUND
        return OauthLiveClient.returned(answer.header("Location"))["code"].shouldNotBeNull()
    }

    fun redeem(
        port: Int,
        code: String,
    ): Response = person.at.via(port).redeem(code, PURPOSE)

    /** A picked-up subject token, which only [backend] can exchange. */
    fun subject(port: Int): String {
        val answer = redeem(port, code(port))
        answer.statusCode shouldBe OauthAnswers.OK
        return answer.jsonPath().getString("subject_token").shouldNotBeNull()
    }

    fun exchange(
        port: Int,
        subject: String,
        assertion: String = backend.assertion(),
    ): Response = backend.exchange(port, person.address, subject, assertion)

    /** Records what the person confirmed, as the owning registry will, and opens the family of the confirmation. */
    private fun confirm() {
        val authority =
            installation.owner.queryForMap(
                "SELECT a.id, a.revision, a.ceremony_id, c.factor_epoch, c.revocation_epoch " +
                    "FROM public.oauth_system_origin_authorities a " +
                    "JOIN public.oauth_system_ceremonies c ON c.id = a.ceremony_id " +
                    "WHERE a.member_id = ? AND a.client_id = ? AND a.action = ? AND a.state = 'LIVE'",
                person.id,
                person.client,
                OauthLiveInstallation.WRITE,
            )
        val pin =
            SignInPin(
                person.id,
                authority["ceremony_id"] as UUID,
                authority["factor_epoch"] as Int?,
                authority["revocation_epoch"] as Int?,
            )
        val consent =
            LockedSystemConsent(
                authorizationId = UUID.randomUUID(),
                authorizationRevision = 1,
                familyId = UUID.randomUUID(),
                member = SystemSubject.Member(pin.memberId, pin.ceremonyId, pin.factorEpoch, pin.revocationEpoch),
                selectors = selectors,
                audience = OauthLiveClient.RESOURCE,
                originAuthorityId = authority["id"] as UUID,
                originAuthorityRevision = authority["revision"] as Long,
                origin = party(person.client),
                backend = party(backend.id),
                backendKeyRevision = 1,
                expiresAt = Instant.now().plusSeconds(CONSENT_SECONDS).truncatedTo(ChronoUnit.MICROS),
            )
        val family =
            NewSystemConsentFamily(
                id = consent.familyId,
                authorizationId = consent.authorizationId,
                authorizationRevision = consent.authorizationRevision,
                authorityId = consent.originAuthorityId,
                authorityRevision = consent.originAuthorityRevision,
                originClientId = consent.origin.clientId,
                backendClientId = consent.backend.clientId,
                signIn = pin,
                expiresAt = consent.expiresAt,
            )
        check(SystemConsentFamilyRepository(NamedParameterJdbcTemplate(installation.owner)).open(family)) { "the family opens" }
        installation.script.systemConsents.live[consent.authorizationId] = consent
    }

    private fun party(client: UUID): SystemDelegationParty {
        val admission = installation.script.admissions.getValue(client to person.id)
        return SystemDelegationParty(
            clientId = client,
            incarnation = 1,
            admissionId = admission.id,
            admissionRevision = 1,
            action = admission.actions.single { it.action == OauthLiveInstallation.WRITE },
        )
    }

    private companion object {
        const val PURPOSE = "system_delegation_pickup"
        const val OPERATION = "dashboard.op"
        const val VERSION = 3
        const val CONSENT_SECONDS = 3600L
    }
}
