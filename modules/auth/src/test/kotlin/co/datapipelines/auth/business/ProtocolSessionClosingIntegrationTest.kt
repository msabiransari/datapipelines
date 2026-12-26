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
    private val subject = UUID.randomUUID()
    private val actor = UUID.randomUUID()
    private val assignment = UUID.randomUUID()

    @BeforeAll
    fun seed() {
        val keys =
            schema.migrator.queryForList(
                "SELECT conname FROM pg_constraint WHERE conrelid = 'business_auth.sessions'::regclass AND contype = 'f'",
                String::class.java,
            )
        keys.forEach { schema.migrator.execute("ALTER TABLE business_auth.sessions DROP CONSTRAINT $it") }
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
        schema.migrator.update("DELETE FROM business_auth.sessions")
    }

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

    private fun session(state: String): UUID {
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
            client,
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
        val ROLE: UUID = BusinessSeedConstants.ADMIN_ROLE_ID
        val SELECTED = setOf("ACTIVE", "ACTING", "PENDING_TRANSITION")
        val BOUND = SELECTED + setOf("NO_ACCESS", "CHOOSING")
        val LIVE = BOUND + "UNBOUND"
        val TERMINAL = setOf("ENDED", "EXPIRED")
    }
}
