package co.datapipelines.integration

import co.datapipelines.auth.AuthProperties
import co.datapipelines.auth.DirectoryReservationConflictException
import co.datapipelines.auth.LocalAdminSeeder
import co.datapipelines.auth.NamespaceKind
import co.datapipelines.auth.SecretHasher
import co.datapipelines.auth.UserRepository
import co.datapipelines.auth.VerifiedCredentialInput
import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.auth.business.VerifiedBusinessEnrollmentAttempt
import co.datapipelines.auth.business.VerifiedConfiguredSetupIntent
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessRoleNamespace
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.ValidityInterval
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.RowMapper
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.core.namedparam.SqlParameterSource
import java.sql.Connection
import java.sql.SQLException
import java.sql.Timestamp
import java.util.UUID

/**
 * Two replicas race, and the rule under test decides (#1292 A10). The first command is held inside its transaction by a
 * row lock of the test; the second is submitted with the revision that the first will commit and is seen waiting for it.
 * A stale revision therefore never decides a race, and each race runs a second time with the parts swapped.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class RaceBusinessMetadataContractTest {
    private val database: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_races_1292") }
    private val harness by lazy { BusinessMetadataContractHarness(database) }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate()
    }

    private fun conflict(reason: String) = ContractRefusal(BusinessError.CONFLICT, reason)

    /** Runs [leader] on one replica, and [follower], at the revision the leader commits, on the other. */
    private fun decide(
        biz: BusinessContractScenario,
        second: BusinessContractReplica,
        leader: Pair<BusinessAdminCommand, ContractSender>,
        follower: Pair<BusinessAdminCommand, ContractSender>,
    ): ContractRefusal {
        val revision = biz.revision()
        val principal = (leader.first as? BusinessAdminCommand.GrantAssignment)?.principalId ?: leader.second.caller
        val (won, lost) =
            harness.race(
                holdSql = "SELECT id FROM business_auth.principals WHERE id = '$principal' FOR UPDATE",
                first = { biz.send(leader.first, leader.second.copy(revision = revision)) },
                second = { biz.send(follower.first, follower.second.copy(revision = revision + 1), through = second) },
            )
        withClue(leader.first) { won.shouldBeInstanceOf<BusinessAdminOutcome.Applied>() }
        val firstGrant = leader.first as? BusinessAdminCommand.GrantAssignment
        val secondGrant = follower.first as? BusinessAdminCommand.GrantAssignment
        if (firstGrant != null && secondGrant != null && firstGrant.principalId == secondGrant.principalId) {
            biz.assignmentState(firstGrant.assignmentId) shouldBe "ACTIVE"
            biz.number("SELECT count(*) FROM business_auth.assignments WHERE id = '${secondGrant.assignmentId}'") shouldBe 0L
            biz.revision() shouldBe revision + 1
        }
        return withClue(follower.first) { biz.refusal(lost) }
    }

    /** Builds a fresh deployment for each order and checks the loser's reason in both. */
    private fun bothOrders(
        firstLoses: ContractRefusal,
        secondLoses: ContractRefusal,
        setUp: BusinessContractScenario.(
            UUID,
        ) -> Pair<Pair<BusinessAdminCommand, ContractSender>, Pair<BusinessAdminCommand, ContractSender>>,
    ) = listOf(false to secondLoses, true to firstLoses).forEach { (swapped, expected) ->
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val (one, other) = biz.setUp(biz.administrator())
            withClue("swapped=$swapped") {
                (if (swapped) decide(biz, second, other, one) else decide(biz, second, one, other)) shouldBe expected
            }
        }
    }

    private fun revokeGrant(assignmentId: UUID) = BusinessAdminCommand.RevokeAssignment(assignmentId, BusinessScope.BUSINESS, 2L, "left")

    @Test
    fun `two clients racing different standard or custom roles for one tenant commit exactly one grant`() {
        val expected = conflict("overlapping_active_assignment")
        listOf(BusinessRoleNamespace.STANDARD, BusinessRoleNamespace.CUSTOM).forEach { namespace ->
            bothOrders(expected, expected) { admin ->
                applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
                val tenant = tenant(admin)
                val person = human(admin)
                applied(membership(tenant, person), admin)
                val scope = BusinessScope.tenant(tenant)
                val first = grant(person, ordinaryRole(admin), scope)
                val otherRole = if (namespace == BusinessRoleNamespace.CUSTOM) customRole(admin) else ordinaryRole(admin)
                val second = grant(person, otherRole, scope, namespace)
                (first to ContractSender(admin, clientId = client(admin))) to (second to ContractSender(admin, clientId = client(admin)))
            }
        }
    }

    @Test
    fun `raw concurrent inserts wait and then reject the second interval with SQLSTATE 23P01`() {
        harness.reset()
        harness.openReplica().use { first ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            biz.applied(BusinessAdminCommand.SetMultiTenantMode(true), admin)
            val person = biz.human(admin)
            val scope = BusinessScope.tenant(biz.tenant(admin))
            val one = biz.grant(person, biz.ordinaryRole(admin), scope)
            val other = biz.grant(person, biz.ordinaryRole(admin), scope)
            val revision = biz.revision()
            val failure =
                harness
                    .raceAgainstInsert({ rawInsert(it, one) }) {
                        harness.runtimeConnection().use { peer -> runCatching { rawInsert(peer, other) }.exceptionOrNull() }
                    }.shouldBeInstanceOf<SQLException>()
            failure.sqlState shouldBe "23P01"
            failure.message?.contains("ex_business_assignments_tenant_interval") shouldBe true
            biz.assignmentState(one.assignmentId) shouldBe "ACTIVE"
            biz.number("SELECT count(*) FROM business_auth.assignments WHERE principal_id = '$person'") shouldBe 1L
            biz.revision() shouldBe revision
        }
    }

    private fun rawInsert(
        connection: Connection,
        command: BusinessAdminCommand.GrantAssignment,
    ) {
        connection
            .prepareStatement(
                """
            INSERT INTO business_auth.assignments
                (id, principal_id, principal_kind, role_namespace, role_id, standard_role_id, scope, tenant_id, provenance, valid_from)
            VALUES (?, ?, 'human', 'standard', ?, ?, 'tenant', ?, 'race', ?)
            """,
            ).use {
                it.setObject(1, command.assignmentId)
                it.setObject(2, command.principalId)
                it.setObject(3, command.roleId)
                it.setObject(4, command.roleId)
                it.setObject(5, command.targetScope.tenantId)
                it.setTimestamp(6, Timestamp.from(command.validity.validFrom))
                it.executeUpdate() shouldBe 1
            }
    }

    @Test
    fun `a setup proof confirms once whichever replica comes first`() {
        listOf(false, true).forEach { recovery ->
            listOf(false, true).forEach { swapped -> raceConfirmations(recovery, swapped) }
        }
    }

    private fun raceConfirmations(
        recovery: Boolean,
        swapped: Boolean,
    ) {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val target = UUID.randomUUID()
            if (recovery) {
                biz.administrator().also { biz.human(it) }
                harness.migrator.update("UPDATE business_auth.assignments SET valid_until = clock_timestamp()")
            }
            // The winner is held on the target's own row, which exists before either of them starts.
            harness.migrator.update("INSERT INTO business_auth.principals (id, kind, status) VALUES (?, 'human', 'ACTIVE')", target)
            val request = BusinessSetupIssueRequest(target, "op-1", if (recovery) "rev-2" else null, "ticket-race", "race")
            val issued = first.operators.run { if (recovery) issueRecoveryProof(request) else issueBootstrapProof(request) }
            val confirm = BusinessSetupConfirmRequest(issued.proofToken, target)
            val (leader, follower) = if (swapped) second to first else first to second

            val (won, lost) =
                harness.race(
                    holdSql = "SELECT id FROM business_auth.principals WHERE id = '$target' FOR UPDATE",
                    first = { leader.operators.confirmProof(confirm) },
                    second = { runCatching { follower.operators.confirmProof(confirm) }.exceptionOrNull() },
                )

            withClue("recovery=$recovery swapped=$swapped") {
                won.principalId shouldBe target
                (lost as? BusinessSetupException)?.code shouldBe "proof_expired_or_used"
                first.repositories.grants
                    .listUsableAdministrators()
                    .map { it.principalId } shouldBe listOf(target)
            }
        }
    }

    @Test
    fun `the last administrator stays when two holders of the assignment authority remove one each`() {
        val expected = conflict("last_admin_required")
        bothOrders(expected, expected) { admin ->
            val (_, secondGrant) = secondAdministrator(admin)
            val (one, other) = List(2) { assignmentManager(admin) }
            (revokeGrant(assignmentOf(admin)) to ContractSender(one)) to (revokeGrant(secondGrant) to ContractSender(other))
        }
    }

    /** Holds `assignments.manage` and nothing else, so removing an administrator does not remove this caller. */
    private fun BusinessContractScenario.assignmentManager(admin: UUID): UUID {
        val id = human(admin)
        approved(grant(id, standardRole(admin, BusinessSeedPins.ASSIGNMENTS_MANAGE_ID)), admin)
        return id
    }

    @Test
    fun `an administrator who was just removed can not remove the other`() {
        val expected = ContractRefusal(BusinessError.DENIED, "caller_not_authorized")
        bothOrders(expected, expected) { admin ->
            val (second, secondGrant) = secondAdministrator(admin)
            (revokeGrant(secondGrant) to ContractSender(admin)) to (revokeGrant(assignmentOf(admin)) to ContractSender(second))
        }
    }

    @Test
    fun `one issuer and subject belong to one person`() {
        listOf(false, true).forEach { swapped ->
            harness.reset()
            harness.onTwoReplicas { first, second ->
                val biz = BusinessContractScenario(harness, first)
                val admin = biz.administrator()
                val p1 = biz.human(admin)
                val p2 = biz.human(admin)
                val providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001")
                val attempt1 =
                    VerifiedBusinessEnrollmentAttempt(
                        attemptId = UUID.randomUUID(),
                        linkId = UUID.randomUUID(),
                        principalId = p1,
                        providerId = providerId,
                        providerRevision = 1L,
                        issuer = "https://idp.example",
                        subject = "shared",
                        verifiedEmail = "one@example.test",
                    )
                val attempt2 =
                    VerifiedBusinessEnrollmentAttempt(
                        attemptId = UUID.randomUUID(),
                        linkId = UUID.randomUUID(),
                        principalId = p2,
                        providerId = providerId,
                        providerRevision = 1L,
                        issuer = "https://idp.example",
                        subject = "shared",
                        verifiedEmail = "two@example.test",
                    )
                val (leader, follower) =
                    if (swapped) {
                        (second to attempt2) to (first to attempt1)
                    } else {
                        (first to attempt1) to
                            (second to attempt2)
                    }
                val (won, lost) =
                    harness.race(
                        holdSql = "SELECT singleton_key FROM business_auth.installation WHERE singleton_key = 1 FOR UPDATE",
                        first = { leader.first.enrollment.reservePending(leader.second) },
                        second = { runCatching { follower.first.enrollment.reservePending(follower.second) }.exceptionOrNull() },
                    )
                withClue("swapped=$swapped") {
                    won.principalId shouldBe leader.second.principalId
                    lost.shouldBeInstanceOf<BusinessSetupException>()
                    biz.number("SELECT count(*) FROM public.auth_identity_bindings WHERE subject = 'shared'") shouldBe 1L
                    biz.number("SELECT count(*) FROM business_auth.identity_links WHERE subject = 'shared'") shouldBe 1L
                }
            }
        }
    }

    @Test
    fun `cross-side email race between System provisioning and Business setup or enrollment leaves one durable owner`() {
        listOf(false, true).forEach { systemFirst ->
            raceSystemVsBusinessConfiguredSetup(systemFirst)
            raceSystemVsBusinessEnrollment(systemFirst)
        }
    }

    @Suppress("LongMethod") // one race in both orders, with the outcome of each order beside it
    private fun raceSystemVsBusinessConfiguredSetup(systemFirst: Boolean) {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val targetPrincipal = UUID.randomUUID()
            val systemEmail = "  Alice+Ops@Example.Test "
            val businessEmail = "alice+ops@example.test"
            val sysService = first.systemUserService(AuthProperties(bootstrapAdminEmail = systemEmail))
            val intent = VerifiedConfiguredSetupIntent(UUID.randomUUID(), "op-setup", "ev-setup", "configured_setup")

            val (systemOutcome, businessOutcome) =
                if (systemFirst) {
                    val (sysRes, bizErr) =
                        harness.race(
                            holdSql = holdUserInsert(businessEmail),
                            first = { sysService.provisionBootstrapActor() },
                            second = {
                                runCatching {
                                    second.operators.reserveConfiguredSetup(intent, targetPrincipal, businessEmail) {
                                        second.repositories.identity.insertPrincipal(targetPrincipal, "human")
                                        targetPrincipal
                                    }
                                }.exceptionOrNull()
                            },
                        )
                    sysRes to bizErr
                } else {
                    val (bizRes, sysErr) =
                        harness.race(
                            holdSql = holdPrincipalInsert(targetPrincipal),
                            first = {
                                second.operators.reserveConfiguredSetup(intent, targetPrincipal, businessEmail) {
                                    second.repositories.identity.insertPrincipal(targetPrincipal, "human")
                                    targetPrincipal
                                }
                            },
                            second = { runCatching { sysService.provisionBootstrapActor() }.exceptionOrNull() },
                        )
                    sysErr to bizRes
                }

            withClue("systemFirst=$systemFirst") {
                biz.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = '$businessEmail'") shouldBe 1L
                if (systemFirst) {
                    systemOutcome.shouldBeInstanceOf<co.datapipelines.auth.User>().email shouldBe businessEmail
                    businessOutcome.shouldBeInstanceOf<BusinessSetupException>()
                    biz.number("SELECT count(*) FROM business_auth.principals WHERE id = '$targetPrincipal'") shouldBe 0L
                    // Exact System bootstrap retry succeeds idempotently; distinct Business email succeeds.
                    sysService.provisionBootstrapActor().email shouldBe businessEmail
                    val distinct = UUID.randomUUID()
                    val distinctIntent = VerifiedConfiguredSetupIntent(UUID.randomUUID(), "op-setup", "ev-setup", "configured_setup")
                    second.operators
                        .reserveConfiguredSetup(distinctIntent, distinct, "distinct@example.test") {
                            second.repositories.identity.insertPrincipal(distinct, "human")
                            distinct
                        }.targetPrincipalId shouldBe distinct
                } else {
                    systemOutcome.shouldBeInstanceOf<DirectoryReservationConflictException>()
                    biz.number("SELECT count(*) FROM public.users WHERE email = '$businessEmail'") shouldBe 0L
                    biz.number("SELECT count(*) FROM business_auth.principals WHERE id = '$targetPrincipal'") shouldBe 1L
                    // Distinct System local account still succeeds; substituting a different email for targetPrincipal fails.
                    sysService.createLocalAccount("distinct-sys@example.test", "Distinct").email shouldBe "distinct-sys@example.test"
                    val subAttempt =
                        VerifiedBusinessEnrollmentAttempt(
                            attemptId = UUID.randomUUID(),
                            linkId = UUID.randomUUID(),
                            principalId = targetPrincipal,
                            providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001"),
                            providerRevision = 1L,
                            issuer = "https://idp.example",
                            subject = "sub-substitute",
                            verifiedEmail = "substituted@example.test",
                        )
                    runCatching { second.enrollment.reservePending(subAttempt) }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<BusinessSetupException>()
                }
            }
        }
    }

    /** Stops a System creation at its `users` row, after it reserved the address: a service row that never commits holds the email. */
    private fun holdUserInsert(email: String) =
        "INSERT INTO public.users (id, email, display_name, provider, provider_subject, kind) " +
            "VALUES (gen_random_uuid(), '$email', 'held', 'held', 'held', 'service') RETURNING id::text"

    /** Stops a configured setup at its principal row, after it reserved the address. */
    private fun holdPrincipalInsert(id: UUID) =
        "INSERT INTO business_auth.principals (id, kind, status, revision) VALUES ('$id', 'human', 'ACTIVE', 1) RETURNING id::text"

    private fun raceSystemVsBusinessEnrollment(systemFirst: Boolean) {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            val principal = biz.human(admin)
            val providerId = UUID.fromString("00000000-0000-4000-8000-00000000a001")
            val email = "race.user+tag@example.test"
            val cred = VerifiedCredentialInput(providerId, 1L, NamespaceKind.OIDC_ISSUER, "https://idp.example", "race-sub-1")
            val sysService = first.systemUserService()
            val attempt =
                VerifiedBusinessEnrollmentAttempt(
                    attemptId = UUID.randomUUID(),
                    linkId = UUID.randomUUID(),
                    principalId = principal,
                    providerId = providerId,
                    providerRevision = 1L,
                    issuer = "https://idp.example",
                    subject = "race-sub-1",
                    verifiedEmail = "RACE.USER+TAG@EXAMPLE.TEST",
                )

            if (systemFirst) {
                val (won, lost) =
                    harness.race(
                        holdSql = holdUserInsert(email),
                        first = { sysService.claimFederatedLogin(email, "Race", null, "idp-example", "race-sub-1", cred) },
                        second = { runCatching { second.enrollment.reservePending(attempt) }.exceptionOrNull() },
                    )
                won.created shouldBe true
                lost.shouldBeInstanceOf<BusinessSetupException>()
                biz.number("SELECT count(*) FROM public.users WHERE email = '$email'") shouldBe 1L
                biz.number("SELECT count(*) FROM business_auth.identity_links WHERE subject = 'race-sub-1'") shouldBe 0L
                // Disabled System account still blocks Business takeover on the same credential.
                sysService.deactivate(won.user.id, UUID.randomUUID())
                runCatching { second.enrollment.reservePending(attempt.copy(attemptId = UUID.randomUUID(), linkId = UUID.randomUUID())) }
                    .exceptionOrNull()
                    .shouldBeInstanceOf<BusinessSetupException>()
            } else {
                val (won, lost) =
                    harness.race(
                        holdSql = "SELECT id::text FROM business_auth.principals WHERE id = '$principal' FOR UPDATE",
                        first = { second.enrollment.reservePending(attempt) },
                        second = {
                            runCatching {
                                sysService.claimFederatedLogin(email, "Race", null, "idp-example", "race-sub-1", cred)
                            }.exceptionOrNull()
                        },
                    )
                won.principalId shouldBe principal
                lost.shouldBeInstanceOf<DirectoryReservationConflictException>()
                biz.number("SELECT count(*) FROM public.users WHERE email = '$email'") shouldBe 0L
                biz.number("SELECT count(*) FROM business_auth.identity_links WHERE subject = 'race-sub-1'") shouldBe 1L
                // Abort releases the never-active pending reservation cleanly, letting System claim on a new generation.
                second.enrollment.abortPending(won.attemptId, won.generation)
                sysService.claimFederatedLogin(email, "Race", null, "idp-example", "race-sub-1", cred).created shouldBe true
            }
        }
    }

    /**
     * #1337 D3: the seeder's read before its transaction is only a fast path. A System owner that commits after that read —
     * an OIDC first claim or an admin-created user — keeps its credential and the seed raises the generic conflict.
     */
    @Test
    fun `a credential seed that loses the address after its own read writes nothing on the winner`() {
        val winners =
            mapOf<String, (BusinessContractReplica) -> Unit>(
                "oidc first claim" to { replica ->
                    replica
                        .systemUserService()
                        .claimFederatedLogin(SEED_EMAIL, "Winner", null, "idp-example", "seed-winner", seedWinnerCredential)
                },
                "admin-created user" to { replica ->
                    val user = replica.systemUserService().createLocalAccount(SEED_EMAIL, "Winner")
                    replica.userRepository.setPassword(user.id, WINNER_HASH, mustChange = false)
                },
            )
        winners.forEach { (kind, win) ->
            harness.reset()
            harness.onTwoReplicas { first, second ->
                val biz = BusinessContractScenario(harness, first)
                val seededBefore = seededAudits(biz)
                val seeder = credentialSeeder(first, SEED_HASH) { win(second) }

                withClue(kind) {
                    runCatching { seeder.seedIfConfigured() }
                        .exceptionOrNull()
                        .shouldBeInstanceOf<DirectoryReservationConflictException>()
                    val expectedHash = if (kind == "admin-created user") WINNER_HASH else null
                    biz.text("SELECT coalesce(password_hash, 'none') FROM public.users WHERE email = ?", SEED_EMAIL) shouldBe
                        (expectedHash ?: "none")
                    biz.text("SELECT must_change_password::text FROM public.users WHERE email = ?", SEED_EMAIL) shouldBe "false"
                    biz.number("SELECT count(*) FROM public.users WHERE email = '$SEED_EMAIL'") shouldBe 1L
                    seededAudits(biz) shouldBe seededBefore
                }
            }
        }
    }

    /** #1337 D3: two seeders of the one bootstrap intent write the credential and its audit exactly once, the first one's. */
    @Test
    fun `two credential seeds of the same bootstrap intent write one password and one seed audit`() {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val seededBefore = seededAudits(biz)
            val winner = credentialSeeder(second, WINNER_HASH)
            val joiner = credentialSeeder(first, SEED_HASH) { winner.seedIfConfigured() }

            joiner.seedIfConfigured()

            biz.text("SELECT password_hash FROM public.users WHERE email = ?", SEED_EMAIL) shouldBe WINNER_HASH
            biz.text("SELECT must_change_password::text FROM public.users WHERE email = ?", SEED_EMAIL) shouldBe "true"
            biz.number("SELECT count(*) FROM public.auth_identities WHERE normalized_email = '$SEED_EMAIL'") shouldBe 1L
            seededAudits(biz) shouldBe seededBefore + 1
        }
    }

    private fun seededAudits(biz: BusinessContractScenario) =
        biz.number("SELECT count(*) FROM public.audit_log WHERE event = 'auth.password.seeded'")

    /**
     * A real [LocalAdminSeeder] on [replica] whose own reads, before its transaction, see the address free; [afterOwnRead]
     * then commits on its own connection, so it lands between the seeder's read and the seeder's transaction.
     */
    private fun credentialSeeder(
        replica: BusinessContractReplica,
        seedHash: String,
        afterOwnRead: () -> Unit = {},
    ): LocalAdminSeeder {
        var fired = false
        val reads =
            object : NamedParameterJdbcTemplate(replica.dataSource) {
                override fun <T : Any?> query(
                    sql: String,
                    paramSource: SqlParameterSource,
                    rowMapper: RowMapper<T>,
                ): MutableList<T> =
                    super.query(sql, paramSource, rowMapper).also {
                        // The seeder's last read before its transaction is the previously-seeded lookup.
                        if (!fired && "ORDER BY created_at" in sql) {
                            fired = true
                            afterOwnRead()
                        }
                    }
            }
        val properties =
            AuthProperties(
                bootstrapAdminEmail = SEED_EMAIL,
                local = AuthProperties.Local(enabled = true, bootstrapPasswordHash = seedHash),
            )
        return LocalAdminSeeder(
            userRepository = UserRepository(reads),
            userService = replica.systemUserService(properties),
            secretHasher = RefusingHasher,
            authProperties = properties,
            auditLogger = replica.auditLogger,
            transactionManager = replica.transactionManager,
        )
    }

    /** The seeds above are pre-computed hashes, so the seeder never hashes anything. */
    private object RefusingHasher : SecretHasher {
        override fun hash(raw: String): String = error("a pre-computed seed is never hashed")

        override fun verify(
            encodedHash: String,
            raw: String,
        ): Boolean = error("the seeder never verifies")
    }

    @Test
    fun `overlapping grants of one role to one person have one winner with and without a tenant`() {
        val expected = conflict("overlapping_active_assignment")
        listOf(false, true).forEach { inTenant ->
            bothOrders(expected, expected) { admin ->
                val person = human(admin)
                val roleId = ordinaryRole(admin)
                val scope = if (inTenant) BusinessScope.tenant(tenantWith(admin, person)) else BusinessScope.BUSINESS
                val start = now()
                val early = grant(person, roleId, scope, validity = ValidityInterval(start, start.plusSeconds(3_600)))
                val late = grant(person, roleId, scope, validity = ValidityInterval(start.plusSeconds(60), start.plusSeconds(7_200)))
                (early to ContractSender(admin)) to (late to ContractSender(admin))
            }
        }
    }

    private fun BusinessContractScenario.tenantWith(
        admin: UUID,
        person: UUID,
    ): UUID {
        applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
        return tenant(admin).also { applied(membership(it, person), admin) }
    }

    @Test
    fun `leaving multi tenant mode and new activity in a tenant exclude each other`() {
        bothOrders(
            firstLoses = conflict("non_default_tenants_have_active_access"),
            secondLoses = conflict("single_tenant_mode_active"),
        ) { admin ->
            val person = human(admin)
            applied(BusinessAdminCommand.SetMultiTenantMode(enabled = true), admin)
            val activity = membership(tenant(admin), person)
            (BusinessAdminCommand.SetMultiTenantMode(enabled = false) to ContractSender(admin)) to (activity to ContractSender(admin))
        }
    }

    @Test
    fun `an approval is worth nothing once its inputs changed`() {
        // Whatever commits first moves the revision the approval was given for.
        bothOrders(
            firstLoses = conflict("approval_revision_mismatch"),
            secondLoses = conflict("approval_revision_mismatch"),
        ) { admin ->
            val (one, other) =
                List(2) { grant(human(admin), BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID) }
            val firstApproval = approvalFor(one, admin, admin)
            val secondApproval = approvalFor(other, admin, admin)
            harness.migrator.update(
                "UPDATE business_auth.approvals SET expected_revisions_json = jsonb_build_object('authorization_revision', ?::bigint)",
                revision(),
            )
            (one to ContractSender(admin, approvalId = firstApproval)) to (other to ContractSender(admin, approvalId = secondApproval))
        }
    }

    @Test
    fun `an approval covers exactly the change it was given for`() {
        harness.reset()
        harness.onTwoReplicas { first, second ->
            val biz = BusinessContractScenario(harness, first)
            val admin = biz.administrator()
            val asked = biz.grant(biz.human(admin), BusinessSeedPins.BUSINESS_ADMIN_ROLE_ID)
            val changed = asked.copy(principalId = biz.human(admin))
            val person = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)
            val approvalId = biz.approvalFor(asked, admin, admin)

            val refusal =
                decide(
                    biz,
                    second,
                    leader = person to ContractSender(admin),
                    follower = changed to ContractSender(admin, approvalId = approvalId),
                )

            refusal shouldBe conflict("approval_digest_mismatch")
            biz.text("SELECT status FROM business_auth.approvals WHERE id = ?", approvalId) shouldBe "APPROVED"
        }
    }

    private companion object {
        const val SEED_EMAIL = "seed.admin@example.test"
        const val SEED_HASH = "{seed}loser-hash"
        const val WINNER_HASH = "{seed}winner-hash"
        val seedWinnerCredential =
            VerifiedCredentialInput(
                UUID.fromString("00000000-0000-4000-8000-00000000a001"),
                1L,
                NamespaceKind.OIDC_ISSUER,
                "https://idp.example",
                "seed-winner",
            )
    }
}
