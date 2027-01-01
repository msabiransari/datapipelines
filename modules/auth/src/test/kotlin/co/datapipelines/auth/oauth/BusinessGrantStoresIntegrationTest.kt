package co.datapipelines.auth.oauth

import co.datapipelines.auth.business.BusinessAuthSchema
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.util.UUID

/**
 * What Business OAuth reads and writes around one grant (#1239 §A.2 to §A.4), under the runtime login. The foreign keys of
 * the two grant tables are dropped here only: which session, entry or signer a row names is the application module's concern.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessGrantStoresIntegrationTest {
    private val schema by lazy { BusinessAuthSchema.create("business_grant_stores_1239") }
    private val owner get() = schema.migrator
    private val jdbc by lazy { NamedParameterJdbcTemplate(schema.runtime) }
    private val transactions by lazy { TransactionTemplate(DataSourceTransactionManager(requireNotNull(schema.runtime.dataSource))) }
    private val grants by lazy { BusinessOauthGrantRepository(jdbc) }
    private val credentials by lazy { BusinessCredentialRepository(jdbc) }
    private val families by lazy { OauthFamilyRepository(jdbc, OauthSide.BUSINESS) }

    private val human = UUID.randomUUID()
    private val service = UUID.randomUUID()
    private val client = UUID.randomUUID()
    private lateinit var tenant: UUID

    @BeforeAll
    fun seed() {
        listOf(
            "business_auth.oauth_grants",
            "business_auth.oauth_families",
            "business_auth.assignments",
            "business_auth.assignment_hold_members",
            "business_auth.client_entries",
            "public.auth_entry_approvals",
        ).forEach { table ->
            owner
                .queryForList("SELECT conname FROM pg_constraint WHERE conrelid = '$table'::regclass AND contype = 'f'", String::class.java)
                .forEach { owner.execute("ALTER TABLE $table DROP CONSTRAINT $it") }
        }
        owner.update("INSERT INTO business_auth.principals (id, kind) VALUES (?, 'human')", human)
        owner.update(
            "INSERT INTO business_auth.principals (id, kind, owner_principal_id, owner_kind) VALUES (?, 'service', ?, 'human')",
            service,
            human,
        )
        owner.update(
            "INSERT INTO business_auth.clients (id, code, kind, display_name, token_endpoint_auth_method) " +
                "VALUES (?, 'stores', 'confidential', 'Stores', 'private_key_jwt')",
            client,
        )
        tenant = requireNotNull(owner.queryForObject("SELECT default_tenant_id FROM business_auth.installation", UUID::class.java))
    }

    @Test
    fun `a client is live only while it is active`() {
        val found = credentials.findClient(client).shouldNotBeNull()
        found shouldBe BusinessClientProfile(client, "confidential", null, live = true, revision = 1)
        owner.update("UPDATE business_auth.clients SET enabled = FALSE, state = 'DISABLED' WHERE id = ?", client)
        credentials.findClient(client)?.live shouldBe false
        owner.update("UPDATE business_auth.clients SET enabled = TRUE, state = 'ACTIVE' WHERE id = ?", client)
        credentials.findClient(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `a client reaches only the exact audiences still approved for it`() {
        val audience = "https://api.example.test/approved"
        credentials.approvesAudience(client, audience) shouldBe false
        owner.update(
            "INSERT INTO business_auth.client_audiences (id, client_id, audience) VALUES (gen_random_uuid(), ?, ?)",
            client,
            audience,
        )
        credentials.approvesAudience(client, audience) shouldBe true
        credentials.approvesAudience(client, "$audience/") shouldBe false
        credentials.approvesAudience(UUID.randomUUID(), audience) shouldBe false
        owner.update("UPDATE business_auth.client_audiences SET state = 'DISABLED', disabled_at = now() WHERE client_id = ?", client)
        credentials.approvesAudience(client, audience) shouldBe false
    }

    @Test
    fun `the entries of a return are only those approved for exactly it`() {
        val origin = "https://app.example.test"
        val tenant = UUID.randomUUID()
        val open = entry(origin, "$origin/cb")
        val fixed = entry(origin, "$origin/cb", tenant = tenant)
        entry(origin, "$origin/cb", approval = "WITHDRAWN")
        entry(origin, "$origin/cb", status = "ENDED")
        entry(null, "$origin/cb")

        fun choices(
            kind: String = "browser",
            from: String? = origin,
            redirect: String = "$origin/cb",
            audience: String = ENTRY_AUDIENCE,
        ) = credentials.approvedEntries(client, audience, kind, from, redirect).toSet()
        choices() shouldBe setOf(BusinessEntryChoice(open, null), BusinessEntryChoice(fixed, tenant))
        choices(kind = "native", from = null).size shouldBe 1
        listOf(
            choices(from = "https://other.example.test"),
            choices(redirect = "$origin/other"),
            choices(audience = "https://x.example"),
        ) shouldBe
            List(3) { emptySet<BusinessEntryChoice>() }
        credentials.approvedEntries(UUID.randomUUID(), ENTRY_AUDIENCE, "browser", origin, "$origin/cb") shouldBe emptyList()
    }

    /** One entry of the client with its approval; returns the provider it is approved for. */
    private fun entry(
        origin: String?,
        redirect: String,
        tenant: UUID? = null,
        approval: String = "ACTIVE",
        status: String = "ACTIVE",
    ): UUID {
        val provider = UUID.randomUUID()
        val approvalId = UUID.randomUUID()
        val kind = if (origin == null) "native" else "browser"
        owner.update(
            "INSERT INTO public.auth_entry_approvals (approval_id, side, provider_id, provider_revision, kind, origin, redirect, " +
                "actor_user_id, state, ended_at) VALUES (?, 'business', ?, 1, ?, ?, ?, ?, ?, " +
                "CASE WHEN ? = 'ACTIVE' THEN NULL ELSE now() END)",
            approvalId,
            provider,
            kind,
            origin,
            redirect,
            human,
            approval,
            approval,
        )
        owner.update(
            "INSERT INTO business_auth.client_entries (entry_id, installation_id, app_key, client_id, client_kind, client_revision, " +
                "provider_binding_id, provider_binding_revision, approval_id, approval_revision, provider_id, provider_revision, " +
                "audience, fixed_tenant_id, status, ended_at) VALUES (gen_random_uuid(), gen_random_uuid(), gen_random_uuid(), ?, ?, 1, " +
                "gen_random_uuid(), 1, ?, 1, ?, 1, ?, ?, ?, CASE WHEN ? = 'ACTIVE' THEN NULL ELSE now() END)",
            client,
            kind,
            approvalId,
            provider,
            ENTRY_AUDIENCE,
            tenant,
            status,
            status,
        )
        return provider
    }

    @Test
    fun `every tenant a person holds or is held in is named once`() {
        val person = UUID.randomUUID()
        val tenants = List(3) { UUID.randomUUID() }.sortedBy { it.toString() }
        assignment(person, tenants[0], "ACTIVE")
        assignment(person, tenants[0], "DISABLED")
        assignment(person, tenants[1], "DISABLED")
        owner.update(
            "INSERT INTO business_auth.assignment_hold_members (assignment_id, principal_id, tenant_id, phase) " +
                "VALUES (gen_random_uuid(), ?, ?, 'active')",
            person,
            tenants[2],
        )
        credentials.namedTenants(person, 10) shouldBe listOf(tenants[0], tenants[2])
        credentials.namedTenants(person, 1) shouldBe listOf(tenants[0])
        credentials.namedTenants(UUID.randomUUID(), 10) shouldBe emptyList()
    }

    private fun assignment(
        person: UUID,
        tenant: UUID,
        status: String,
    ) = owner.update(
        "INSERT INTO business_auth.assignments (id, principal_id, principal_kind, role_namespace, role_id, standard_role_id, scope, " +
            "tenant_id, provenance, valid_from, status) " +
            "SELECT gen_random_uuid(), ?, 'human', 'standard', r, r, 'tenant', ?, 'test', now(), ? FROM gen_random_uuid() r",
        person,
        tenant,
        status,
    )

    @Test
    fun `only a stored public key inside its time is usable and a managed one is never found`() {
        key("live", "now() - INTERVAL '1 hour'", "now() + INTERVAL '1 hour'")
        key("over", "now() - INTERVAL '2 hours'", "now() - INTERVAL '1 hour'")
        key("early", "now() + INTERVAL '1 hour'", "now() + INTERVAL '2 hours'")
        key("retired", "now() - INTERVAL '1 hour'", "now() + INTERVAL '1 hour'")
        owner.update("UPDATE business_auth.service_keys SET state = 'RETIRED', retired_at = now(), revision = 2 WHERE kid = 'retired'")
        owner.update(
            "INSERT INTO business_auth.service_keys (id, client_id, kid, key_source, managed_jwks_uri, managed_jwks_digest, " +
                "owner_principal_id, valid_from, valid_until) VALUES (gen_random_uuid(), ?, 'managed', 'managed_jwks', " +
                "'https://keys.example.test/jwks', repeat('a', 64), ?, now() - INTERVAL '1 hour', now() + INTERVAL '1 hour')",
            client,
            human,
        )
        listOf("live", "over", "early", "retired").associateWith { credentials.findServiceKey(client, it)?.usable } shouldBe
            mapOf("live" to true, "over" to false, "early" to false, "retired" to false)
        credentials.findServiceKey(client, "managed").shouldBeNull()
        credentials.findServiceKey(UUID.randomUUID(), "live").shouldBeNull()
        val held = requireNotNull(transactions.execute { credentials.findServiceKeyForShare(client, "retired") })
        held.revision shouldBe 2
    }

    private fun key(
        kid: String,
        from: String,
        until: String,
    ) = owner.update(
        "INSERT INTO business_auth.service_keys (id, client_id, kid, key_source, public_key_jwk_json, owner_principal_id, " +
            "valid_from, valid_until) VALUES (gen_random_uuid(), ?, ?, 'public_jwk', '{\"kty\":\"RSA\"}'::jsonb, ?, $from, $until)",
        client,
        kid,
        human,
    )

    @Test
    fun `candidates are the assignments that hold now, bounded and in one order`() {
        val business = assignment(null)
        val inTenant = assignment(tenant)
        assignment(null, from = "now() + INTERVAL '1 hour'")
        assignment(null, from = "now() - INTERVAL '2 hours'", until = "now() - INTERVAL '1 hour'")
        assignment(null).also { owner.update("UPDATE business_auth.assignments SET status = 'DISABLED' WHERE id = ?", it) }
        val expected = listOf(BusinessCandidateRow(business, null), BusinessCandidateRow(inTenant, tenant))
        credentials.currentAssignments(service, 10) shouldContainExactly expected
        credentials.currentAssignments(service, 1) shouldContainExactly expected.take(1)
        credentials.currentAssignments(human, 10) shouldBe emptyList()
    }

    private fun assignment(
        tenantId: UUID?,
        from: String = "now() - INTERVAL '1 minute'",
        until: String = "NULL",
    ): UUID =
        UUID.randomUUID().also {
            owner.update(
                "INSERT INTO business_auth.assignments (id, principal_id, principal_kind, role_namespace, role_id, standard_role_id, " +
                    "scope, tenant_id, provenance, valid_from, valid_until) " +
                    "VALUES (?, ?, 'service', 'standard', '$ADMIN_ROLE', '$ADMIN_ROLE', ?, ?, 'test', $from, $until)",
                it,
                service,
                if (tenantId == null) "business" else "tenant",
                tenantId,
            )
        }

    @Test
    fun `a role is named by its reserved code`() {
        val stored = owner.queryForObject("SELECT code FROM business_auth.role_codes WHERE role_id = '$ADMIN_ROLE'", String::class.java)
        credentials.roleCode(UUID.fromString(ADMIN_ROLE)) shouldBe stored
        credentials.roleCode(UUID.randomUUID()).shouldBeNull()
    }

    @Test
    fun `every kind of grant reads back exactly as it was written`() {
        val signIn = BusinessGrantSignInPin(UUID.randomUUID(), 2, 3, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        val subject = BusinessGrantDelegationPin(UUID.randomUUID(), 4, UUID.randomUUID(), 5, null)
        val rows =
            listOf(
                grant(BusinessGrantType.CLIENT_CREDENTIALS).copy(subjectPrincipalId = service, clientKid = "live"),
                grant(BusinessGrantType.AUTHORIZATION_CODE).copy(codeId = UUID.randomUUID(), signIn = signIn, tenantId = null),
                grant(BusinessGrantType.SESSION).copy(signIn = signIn, actorPrincipalId = UUID.randomUUID()),
                grant(BusinessGrantType.DELEGATION_SUBJECT).copy(signIn = signIn, delegation = subject),
                grant(BusinessGrantType.TOKEN_EXCHANGE)
                    .copy(signIn = signIn, delegation = subject.copy(parentGrantId = UUID.randomUUID()), clientKid = "backend"),
            )
        rows.map { it.type } shouldContainExactly BusinessGrantType.entries
        rows.forEach { row ->
            grants.insertGrant(row)
            val stored = grants.find(row.id).shouldNotBeNull()
            stored.row shouldBe row
            stored.row.service shouldBe (row.type == BusinessGrantType.CLIENT_CREDENTIALS)
            stored.row.type.delegated shouldBe (row.delegation != null)
            listOf(stored.active, stored.usable, stored.familyOpen) shouldBe listOf(true, true, true)
            requireNotNull(transactions.execute { grants.findForShare(row.id) }).revision shouldBe stored.revision
        }
        grants.find(UUID.randomUUID()).shouldBeNull()
        shouldThrow<IllegalArgumentException> { BusinessGrantType.fromWire("password") }
    }

    @Test
    fun `a service grant with a session and a person's grant without one are both refused by the store`() {
        val signIn = BusinessGrantSignInPin(UUID.randomUUID(), 1, 1, UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())
        listOf(
            grant(BusinessGrantType.CLIENT_CREDENTIALS).copy(clientKid = "live", signIn = signIn),
            grant(BusinessGrantType.SESSION),
        ).forEach { row -> shouldThrow<DataIntegrityViolationException> { grants.insertGrant(row) } }
    }

    @Test
    fun `a grant past its end is active but not usable and a closed family shows`() {
        val row = grant(BusinessGrantType.CLIENT_CREDENTIALS).copy(clientKid = "live")
        grants.insertGrant(row)
        owner.update(
            "UPDATE business_auth.oauth_grants SET issued_at = issued_at - INTERVAL '1 hour', " +
                "expires_at = expires_at - INTERVAL '1 hour' WHERE id = ?",
            row.id,
        )
        owner.update(
            "UPDATE business_auth.oauth_families SET state = 'CLOSED', closed_at = now(), close_cause = 'token_revoked', revision = 2 " +
                "WHERE id = ?",
            row.familyId,
        )
        val stored = grants.find(row.id).shouldNotBeNull()
        listOf(stored.active, stored.usable, stored.familyOpen) shouldBe listOf(true, false, false)
        stored.familyRevision shouldBe 2
        families.findFamily(row.familyId)?.open shouldBe false
    }

    @Test
    fun `the family of a code joins one session once and never after it ended`() {
        val now = grants.primaryNow()
        val open = NewCodeFamily(UUID.randomUUID(), client, null, null, now, now.plusSeconds(60))
        val ended = open.copy(id = UUID.randomUUID())
        listOf(open, ended).forEach(grants::insertCodeFamily)
        owner.update(
            "UPDATE business_auth.oauth_families SET state = 'CLOSED', closed_at = now(), close_cause = 'code_replayed' WHERE id = ?",
            ended.id,
        )
        val end = now.plusSeconds(3600)
        grants.bindSession(open.id, UUID.randomUUID(), human, end) shouldBe true
        grants.bindSession(open.id, UUID.randomUUID(), human, end) shouldBe false
        grants.bindSession(ended.id, UUID.randomUUID(), human, end) shouldBe false
        val family = families.findFamily(open.id).shouldNotBeNull()
        family.kind shouldBe OauthTargetKind.CODE_CHILD
        family.subjectId shouldBe human
    }

    /** The common columns of a grant of [type], with an open family of its own kind. */
    private fun grant(type: BusinessGrantType): BusinessOauthGrantRow {
        val now = grants.primaryNow()
        val family = UUID.randomUUID()
        when (type.familyKind) {
            OauthTargetKind.SERVICE -> grants.insertServiceFamily(family, client, service, now, now.plusSeconds(LIFE))
            OauthTargetKind.CODE_CHILD -> grants.insertCodeFamily(NewCodeFamily(family, client, human, null, now, now.plusSeconds(LIFE)))
            else -> consentFamily(family)
        }
        return BusinessOauthGrantRow(
            id = UUID.randomUUID(),
            type = type,
            familyId = family,
            codeId = null,
            clientId = client,
            clientRevision = 1,
            subjectPrincipalId = human,
            actorPrincipalId = null,
            audience = "https://dp.example/resources/business",
            tenantId = tenant,
            roleCode = "reader",
            assignmentId = UUID.randomUUID(),
            assignmentRevision = 1,
            signIn = null,
            delegation = null,
            clientKid = null,
            signingKeyId = UUID.randomUUID(),
            pinsJson = "{\"v\": 1}",
            authorizationEpoch = 1,
            restoreEpoch = 1,
            issuedAt = now,
            expiresAt = now.plusSeconds(LIFE),
        )
    }

    private fun consentFamily(id: UUID) =
        owner.update(
            "INSERT INTO business_auth.oauth_families (id, kind, client_id, subject_principal_id, session_id, authorization_id, " +
                "authorization_revision, delegation_client_id, delegation_key_id, operation_grant_id, created_at, expires_at) " +
                "VALUES (?, 'consent', ?, ?, gen_random_uuid(), gen_random_uuid(), 1, gen_random_uuid(), gen_random_uuid(), " +
                "gen_random_uuid(), now(), now() + INTERVAL '15 minutes')",
            id,
            client,
            human,
        )

    private companion object {
        const val ADMIN_ROLE = "00000000-0000-4000-8000-00000000b100"
        const val LIFE = 900L
        const val ENTRY_AUDIENCE = "https://api.example.test/entry"
    }
}
