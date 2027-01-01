package co.datapipelines.auth.business

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.UUID

/**
 * Every command that ends Business sessions also ends the sessions the OAuth protocol opens, in each state they can be
 * used in (#1239, Business V7), and records when they ended. The rows keep every CHECK of the shipped table; the foreign
 * keys are dropped in this scratch database only, because the entry and proof a session names are not under test.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProtocolSessionClosingIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("protocol_session_closing") }
    private val identities by lazy { BusinessMetadataConfiguration().businessIdentityRepository(schema.runtime) }
    private val client = UUID.randomUUID()
    private val otherClient = UUID.randomUUID()
    private val subject = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val assignment = UUID.randomUUID()

    @BeforeAll
    fun seed() {
        (DEPENDENTS + "sessions").forEach { table ->
            schema.migrator
                .queryForList(
                    "SELECT conname FROM pg_constraint WHERE conrelid = 'business_auth.$table'::regclass AND contype = 'f'",
                    String::class.java,
                ).forEach { schema.migrator.execute("ALTER TABLE business_auth.$table DROP CONSTRAINT $it") }
        }
        listOf(subject, actor).forEach {
            schema.migrator.update("INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')", it)
        }
        schema.migrator.update(
            """
            INSERT INTO business_auth.assignments (id, principal_id, principal_kind, role_namespace, role_id, standard_role_id, scope,
                tenant_id, provenance, valid_from)
            SELECT ?, ?, 'human', 'standard', '$ROLE', '$ROLE', 'tenant', default_tenant_id, 'test', now()
              FROM business_auth.installation
            """,
            assignment,
            subject,
        )
    }

    @BeforeEach
    fun empty() {
        (DEPENDENTS + "sessions").forEach { schema.migrator.update("DELETE FROM business_auth.$it") }
    }

    @Test
    fun `closing a session closes every credential issued from it and none of another session`() {
        val closed = session("ACTIVE")
        val sibling = session("ACTIVE", otherClient)
        listOf(closed to client, sibling to otherClient).forEach { (sid, owner) -> dependentsOf(sid, owner) }

        identities.endSessionsOfClient(client) shouldBe 1

        liveDependents(client, closed) shouldBe NOTHING_LIVE
        liveDependents(otherClient, sibling) shouldBe NOTHING_LIVE.mapValues { 1 }
        schema.runtime.queryForObject(
            "SELECT close_cause FROM business_auth.oauth_families WHERE session_id = ?",
            String::class.java,
            closed,
        ) shouldBe "session_closed"
    }

    @Test
    fun `ending the last admission closes an opening grant nobody has used yet`() {
        dependentsOf(session("ACTIVE"), client)
        identities.endSessionsOfPrincipalOnClient(actor, client) shouldBe 0
        openings(client) shouldBe 1
        identities.endSessionsWithoutActiveAdmission(subject, client) shouldBe 1
        openings(client) shouldBe 0
    }

    private fun dependentsOf(
        sid: UUID,
        owner: UUID,
    ) {
        val family = UUID.randomUUID()
        val run = { sql: String, arguments: List<Any> -> schema.migrator.update(sql, *arguments.toTypedArray()) shouldBe 1 }
        run(
            "INSERT INTO business_auth.session_bearers (id, session_id, client_id, bearer_digest, session_revision, context_revision, " +
                "restore_epoch, created_at, expires_at) VALUES (gen_random_uuid(), ?, ?, sha256(?::text::bytea), 1, 1, 1, now(), " +
                "now() + INTERVAL '15 minutes')",
            listOf(sid, owner, sid),
        )
        run(
            "INSERT INTO business_auth.page_proofs (id, session_id, client_id, context_revision, proof_digest, proof_sealed, " +
                "encryption_key_version, created_at) VALUES (gen_random_uuid(), ?, ?, 1, sha256(?::text::bytea), " +
                "'sealed'::bytea, 1, now())",
            listOf(sid, owner, sid),
        )
        run(
            "INSERT INTO business_auth.opening_grants (id, grant_digest, code_id, family_id, browser_digest, client_id, origin, " +
                "audience, " +
                "principal_id, restore_epoch, created_at, expires_at) VALUES (gen_random_uuid(), " +
                "sha256(?::text::bytea), gen_random_uuid(), " +
                "?, sha256('b'), ?, 'https://client.example', 'https://dp.example', ?, 1, now(), now() + INTERVAL '60 seconds')",
            listOf(sid, family, owner, subject),
        )
        run(
            "INSERT INTO business_auth.oauth_families (id, kind, client_id, subject_principal_id, session_id, created_at, expires_at) " +
                "VALUES (?, 'code_child', ?, ?, ?, now(), now() + INTERVAL '15 minutes')",
            listOf(family, owner, subject, sid),
        )
        run(
            """
            INSERT INTO business_auth.oauth_grants (id, grant_type, family_id, client_id, client_revision, subject_principal_id,
                principal_type, audience, scope, role_code, assignment_id, assignment_revision, session_id, session_revision,
                context_revision, entry_id, provider_binding_id, identity_link_id, signing_key_id, pins_json, authorization_epoch,
                restore_epoch, issued_at, expires_at)
            VALUES (gen_random_uuid(), 'session', ?, ?, 1, ?, 'human', 'https://dp.example/api', 'business', 'admin', ?, 1, ?, 1, 1,
                gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), '{}'::jsonb, 1, 1, now(),
                now() + INTERVAL '15 minutes')
            """,
            listOf(family, owner, subject, assignment, sid),
        )
    }

    private fun liveDependents(
        owner: UUID,
        sid: UUID,
    ): Map<String, Int?> =
        mapOf(
            "session_bearers" to dependent("session_bearers WHERE session_id = ? AND state = 'LIVE'", sid),
            "page_proofs" to dependent("page_proofs WHERE session_id = ? AND state = 'LIVE'", sid),
            "opening_grants" to openings(owner),
            "oauth_families" to dependent("oauth_families WHERE session_id = ? AND state = 'OPEN'", sid),
            "oauth_grants" to dependent("oauth_grants WHERE session_id = ? AND state = 'ACTIVE'", sid),
        )

    private fun openings(owner: UUID): Int? = dependent("opening_grants WHERE client_id = ? AND state = 'ISSUED'", owner)

    private fun dependent(
        from: String,
        id: UUID,
    ): Int? = schema.runtime.queryForObject("SELECT count(*) FROM business_auth.$from", Int::class.java, id)

    @Test
    fun `each closing command ends every live protocol session it covers and leaves the terminal ones alone`() {
        val tenant =
            requireNotNull(
                schema.runtime.queryForObject("SELECT default_tenant_id FROM business_auth.installation", UUID::class.java),
            )
        val commands: Map<String, Pair<Set<String>, () -> Int>> =
            mapOf(
                "principal" to (BOUND to { identities.endSessionsOfPrincipal(subject) }),
                "actor" to (setOf("ACTING") to { identities.endSessionsOfPrincipal(actor) }),
                "assignment" to (SELECTED to { identities.endSessionsOfAssignment(assignment) }),
                "client" to (LIVE to { identities.endSessionsOfClient(client) }),
                "principal on client" to (BOUND to { identities.endSessionsOfPrincipalOnClient(subject, client) }),
                "last admission" to (BOUND to { identities.endSessionsWithoutActiveAdmission(subject, client) }),
                "principal in tenant" to (SELECTED to { identities.endSessionsOfPrincipalInTenant(subject, tenant) }),
                "tenant" to (SELECTED to { identities.endSessionsInTenant(tenant) }),
                "role" to (SELECTED to { identities.endSessionsOfRole("standard", ROLE) }),
                "every session" to (LIVE to { identities.revokeAllActiveSessions() }),
            )
        commands.forEach { (name, command) ->
            empty()
            val sessions = (LIVE + TERMINAL).associateWith(::session)
            withClue(name) {
                command.second() shouldBe command.first.size
                sessions.filter { (state, sid) -> stateOf(sid) != state }.keys shouldBe command.first
                command.first.forEach { stateOf(sessions.getValue(it)) shouldBe "REVOKED" }
                count("state = 'REVOKED' AND ended_at IS NOT NULL AND session_revision = 2") shouldBe command.first.size
            }
        }
    }

    @Test
    fun `an administrative session is still closed and carries no protocol end time`() {
        val sid = UUID.randomUUID()
        schema.migrator.update(
            "INSERT INTO business_auth.sessions (sid, client_id, subject_principal_id, restore_epoch, state, expires_at) " +
                "VALUES (?, ?, ?, 1, 'ACTIVE', clock_timestamp() + INTERVAL '1 hour')",
            sid,
            client,
            subject,
        )
        identities.endSessionsOfClient(client) shouldBe 1
        stateOf(sid) shouldBe "REVOKED"
        count("ended_at IS NOT NULL") shouldBe 0
    }

    private fun session(
        state: String,
        owner: UUID = client,
    ): UUID {
        val sid = UUID.randomUUID()
        val bound = state != "UNBOUND"
        val selected = state in SELECTED
        schema.migrator.update(
            """
            INSERT INTO business_auth.sessions (sid, client_id, subject_principal_id, actor_principal_id, actor_kind,
                selected_assignment_id, restore_epoch, state, created_at, expires_at, protocol, entry_id, identity_link_id,
                evidence_proof_id, pins_json, last_activity_at, ended_at)
            VALUES (?, ?, ?, ?, ?, ?, 1, ?, now(), now() + INTERVAL '1 hour', TRUE, ?, ?, ?, '{}'::jsonb, now(),
                CASE WHEN ? THEN now() END)
            """,
            sid,
            owner,
            subject.takeIf { bound },
            actor.takeIf { state == "ACTING" },
            "human".takeIf { state == "ACTING" },
            assignment.takeIf { selected },
            state,
            UUID.randomUUID(),
            UUID.randomUUID().takeIf { bound },
            UUID.randomUUID().takeIf { !bound },
            state in TERMINAL,
        )
        return sid
    }

    private fun stateOf(sid: UUID): String? =
        schema.runtime.queryForObject("SELECT state FROM business_auth.sessions WHERE sid = ?", String::class.java, sid)

    private fun count(where: String): Int? =
        schema.runtime.queryForObject("SELECT count(*) FROM business_auth.sessions WHERE $where", Int::class.java)

    private companion object {
        val DEPENDENTS = listOf("session_bearers", "page_proofs", "opening_grants", "oauth_grants", "oauth_families")
        val NOTHING_LIVE = DEPENDENTS.associateWith { 0 }
        val ROLE: UUID = BusinessSeedConstants.ADMIN_ROLE_ID
        val SELECTED = setOf("ACTIVE", "ACTING", "PENDING_TRANSITION")
        val BOUND = SELECTED + setOf("NO_ACCESS", "CHOOSING")
        val LIVE = BOUND + "UNBOUND"
        val TERMINAL = setOf("ENDED", "EXPIRED")
    }
}
