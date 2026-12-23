package co.datapipelines.browser

import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The Business people a browser case signs in as (#1293 r5 W4), made through the production ports of a running
 * [BusinessBrowserApp]: the operator facade bootstraps the first administrator, and every other row goes through
 * `BusinessAdministration.apply` as that administrator.
 *
 * One row is written directly: the administrator's own session. A session for a person who holds a privileged
 * permission needs an approval from a second holder of the controlled approval authority, and the production runtime
 * has none (`BusinessControlledAuthority.FAIL_CLOSED`); the integration scenario supplies a test authority instead.
 * The authorizer reads exactly the columns written here (state, expiry, revisions and restore epoch).
 */
internal class BusinessBrowserSeed(
    private val host: BusinessBrowserApp,
) {
    private val operatorClient = UUID.randomUUID()

    /**
     * The first administrator, admitted on a client of its own, with a current session on it. The confirmation names
     * no issuer or subject: #1337 refuses those legacy fields on command setup (`legacy_identity_fields_forbidden`), and
     * the stub caller port answers for this administrator without a login identity.
     */
    fun administratorCaller(): StubCaller {
        val admin = UUID.randomUUID()
        val facade = host.bean(FACADE)
        val issued =
            BusinessTypes.call(
                FACADE,
                facade,
                "issueBootstrapProof",
                // target, operator, reviewer, evidence, reason, expected revision, correlation id
                BusinessTypes.make(
                    "auth.business.BusinessSetupIssueRequest",
                    admin,
                    OPERATOR,
                    null,
                    "ticket-w4",
                    "initial",
                    null,
                    UUID.randomUUID(),
                ),
            )
        val token = BusinessTypes.call("auth.business.BusinessSetupIssueResult", requireNotNull(issued), "getProofToken")
        val request =
            // token, target, issuer, subject, operator, evidence, expected revision, correlation id
            BusinessTypes.make(
                "auth.business.BusinessSetupConfirmRequest",
                token,
                admin,
                null,
                null,
                OPERATOR,
                null,
                null,
                UUID.randomUUID(),
            )
        val confirmed = requireNotNull(BusinessTypes.call(FACADE, facade, "confirmProof", request))
        val assignment = BusinessTypes.call("auth.business.BusinessSetupConfirmResult", confirmed, "getAssignmentId") as UUID
        val client = UUID.randomUUID()
        apply(admin, command("RegisterClient", client, "w4-${short(client)}", kind("BROWSER"), true))
        admit(admin, client, admin)
        val sid = UUID.randomUUID()
        host.execute(
            "INSERT INTO business_auth.sessions " +
                "(sid, client_id, subject_principal_id, selected_assignment_id, restore_epoch, expires_at) " +
                "SELECT ?, ?, ?, ?, restore_epoch, clock_timestamp() + INTERVAL '1 hour' FROM business_auth.installation",
            sid,
            client,
            admin,
            assignment,
        )
        return StubCaller(admin, client, sid, "ab".repeat(DIGEST_BYTES))
    }

    /** A person with no grant, admitted on [client], with a session the administrator created. */
    fun plainCaller(
        admin: UUID,
        client: UUID,
    ): StubCaller {
        val person = UUID.randomUUID()
        val human = BusinessTypes.constant("authorization.BusinessPrincipalKind", "HUMAN")
        apply(admin, command("CreatePrincipal", person, human, null))
        admit(admin, client, person)
        val sid = UUID.randomUUID()
        val expires = Instant.now().plus(Duration.ofHours(1))
        // sid, client, subject, actor, selected assignment, expiry
        apply(admin, command("CreateSession", sid, client, person, null, null, expires))
        return StubCaller(person, client, sid, "ef".repeat(DIGEST_BYTES))
    }

    private fun admit(
        admin: UUID,
        client: UUID,
        person: UUID,
    ) = apply(
        admin,
        command(
            "UpsertClientAdmission",
            UUID.randomUUID(),
            client,
            person,
            BusinessCallerPortStub.AUDIENCE,
            BusinessTypes.constant("authorization.BusinessClientAdmissionStatus", "ACTIVE"),
        ),
    )

    private fun apply(
        admin: UUID,
        command: Any,
    ) {
        val administration = requireNotNull(BusinessTypes.call(RUNTIME, host.bean(RUNTIME), "getAdministration"))
        val retry = "w4-${UUID.randomUUID()}"
        val proof =
            // caller, client, actor, retry id, correlation id, approval, verified proof digest
            BusinessTypes.make(
                "authorization.BusinessAdminProof",
                admin,
                operatorClient,
                null,
                retry,
                UUID.randomUUID(),
                null,
                BusinessTypes.digestOf(retry),
            )
        val revision = requireNotNull(host.query("SELECT authorization_revision FROM business_auth.installation").single()).toLong()
        val outcome = BusinessTypes.call("authorization.BusinessAdministration", administration, "apply", command, revision, proof)
        check(outcome?.javaClass?.simpleName == "Applied") { "$command was not applied: $outcome" }
    }

    private fun command(
        name: String,
        vararg args: Any?,
    ): Any = BusinessTypes.make("authorization.BusinessAdminCommand\$$name", *args)

    private fun kind(name: String): Any = BusinessTypes.constant("authorization.BusinessClientKind", name)

    private fun short(id: UUID) = id.toString().take(SHORT_CHARS)

    private companion object {
        const val FACADE = "application.business.BusinessOperatorFacade"
        const val RUNTIME = "application.business.BusinessMetadataRuntime"
        const val OPERATOR = "op-w4"
        const val DIGEST_BYTES = 32
        const val SHORT_CHARS = 8
    }
}
