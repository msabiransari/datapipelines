package co.datapipelines.integration

import co.datapipelines.auth.business.BusinessSetupConfirmRequest
import co.datapipelines.auth.business.BusinessSetupException
import co.datapipelines.auth.business.BusinessSetupIssueRequest
import co.datapipelines.authorization.BusinessAdminCommand
import co.datapipelines.authorization.BusinessAdminOutcome
import co.datapipelines.authorization.BusinessAdminProof
import co.datapipelines.authorization.BusinessClientAdmissionStatus
import co.datapipelines.authorization.BusinessClientKind
import co.datapipelines.authorization.BusinessDomainOccupancy
import co.datapipelines.authorization.BusinessError
import co.datapipelines.authorization.BusinessMembershipStatus
import co.datapipelines.authorization.BusinessPrincipalKind
import co.datapipelines.authorization.BusinessScope
import co.datapipelines.authorization.BusinessSeedPins
import co.datapipelines.authorization.DomainOccupancyEvidence
import co.datapipelines.authorization.ValidityInterval
import co.datapipelines.authorization.WriteAdmissionOutcome
import co.datapipelines.authorization.WriteAuthorityContext
import co.datapipelines.authorization.WriteCloseOutcome
import co.datapipelines.authorization.WriteFenceTargets
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Live PostgreSQL, two-replica, F02, packaged `dp-admin`, schema hygiene, rollback rehearsal,
 * transport isolation, and benchmark contract suite for #1292 (A01a Business metadata).
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BusinessMetadataContractTest {
    private val harness = BusinessMetadataContractHarness()
    private val rollbackDb: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_rollback_1292") }
    private val cliDb: SharedE2e.SharedPostgresRef by lazy { SharedE2e.scratchDatabase("business_cli_1292") }

    @BeforeAll
    fun startDatabase() {
        harness.provisionAndMigrate(enableBusiness = true)
    }

    @BeforeEach
    fun resetDatabase() {
        harness.resetMutableData()
    }

    @Test
    fun `business_auth schema enforces hygiene, 5A_1 coverage, zero cross-schema FKs, and append-only audit`() {
        DriverManager.getConnection(harness.db.jdbcUrl, harness.db.username, harness.db.password).use { conn ->
            verifySchemaHygiene(conn)
            verifySection5aCoverage(conn)
        }
        verifyAuditAppendOnlyAcrossAllModules()
    }

    @Test
    fun `rollback rehearsal drops business_auth cleanly on an isolated copy leaving public Flyway history untouched`() {
        MetadataLogins.provision(rollbackDb.jdbcUrl, rollbackDb.username, rollbackDb.password)
        DpAdminCli.migrateWithSplitLogins(rollbackDb)
        harness.migrateBusiness(rollbackDb)

        DriverManager.getConnection(rollbackDb.jdbcUrl, MetadataLogins.MIGRATOR, rollbackDb.password).use { conn ->
            val publicBefore = queryList(conn, "SELECT version FROM public.flyway_schema_history ORDER BY installed_rank")
            conn.createStatement().use { it.execute("DROP SCHEMA business_auth CASCADE") }
            val publicAfter = queryList(conn, "SELECT version FROM public.flyway_schema_history ORDER BY installed_rank")
            publicAfter shouldBe publicBefore
            queryList(conn, "SELECT nspname FROM pg_namespace WHERE nspname = 'business_auth'").shouldBeEmpty()
        }
    }

    @Test
    fun `two replicas racing bootstrap confirmation consume the proof exactly once`() {
        val target = UUID.randomUUID()
        harness.openReplica().use { r1 ->
            harness.openReplica().use { r2 ->
                val issued =
                    r1.setupService.issueBootstrapProof(
                        BusinessSetupIssueRequest(target, "op-1", null, "boot-race", "initial"),
                    )
                val req = BusinessSetupConfirmRequest(issued.proofToken, target, "https://idp.example", "adm", "op-1")
                val outcomes =
                    raceTwo(
                        { runCatching { r1.setupService.confirmProof(req) } },
                        { runCatching { r2.setupService.confirmProof(req) } },
                    )
                outcomes.count { it.isSuccess } shouldBe 1
                outcomes.count { it.exceptionOrNull() is BusinessSetupException } shouldBe 1
                r1.grantRepo.listActiveBusinessAdminAssignments().size shouldBe 1
                harness.countActiveBusinessLocks() shouldBe 0
            }
        }
    }

    @Test
    fun `two admins racing to remove each other across two replicas leave at least one admin surviving`() {
        val admin1 = UUID.randomUUID()
        val admin2 = UUID.randomUUID()
        harness.openReplica().use { r1 ->
            harness.openReplica().use { r2 ->
                var rev = bootstrap(r1, admin1)
                rev = applyOk(r1, BusinessAdminCommand.CreatePrincipal(admin2, BusinessPrincipalKind.HUMAN), rev, admin1)
                val now = r1.installationRepo.currentDbTime()
                val assign2 = UUID.randomUUID()
                rev = applyOk(r1, adminGrantCmd(assign2, admin2, ValidityInterval(now.minusSeconds(5), null), "admin"), rev, admin1)
                val assign1 =
                    r1.grantRepo
                        .listActiveBusinessAdminAssignments()
                        .first { it.principalId == admin1 }
                        .id

                val rev2 = BusinessAdminCommand.RevokeAssignment(assign2, BusinessScope.BUSINESS, 2L, "r1")
                val rev1 = BusinessAdminCommand.RevokeAssignment(assign1, BusinessScope.BUSINESS, 2L, "r2")
                val outcomes =
                    raceTwo(
                        { r1.admin.apply(rev2, rev, proof(admin1)) },
                        { r2.admin.apply(rev1, rev, proof(admin2)) },
                    )
                outcomes.count { it is BusinessAdminOutcome.Applied } shouldBe 1
                outcomes.count { it is BusinessAdminOutcome.Rejected } shouldBe 1
                r1.grantRepo.listActiveBusinessAdminAssignments().size shouldBe 1
            }
        }
    }

    @Test
    fun `competing identity links and overlapping null-tenant assignments allow one winner across two replicas`() {
        val admin = UUID.randomUUID()
        val u1 = UUID.randomUUID()
        val u2 = UUID.randomUUID()
        harness.openReplica().use { r1 ->
            harness.openReplica().use { r2 ->
                var rev = bootstrap(r1, admin)
                rev = applyOk(r1, BusinessAdminCommand.CreatePrincipal(u1, BusinessPrincipalKind.HUMAN), rev, admin)
                rev = applyOk(r1, BusinessAdminCommand.CreatePrincipal(u2, BusinessPrincipalKind.HUMAN), rev, admin)
                val link1 = BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), u1, "https://idp.example", "shared-sub")
                val link2 = BusinessAdminCommand.CreatePendingIdentityLink(UUID.randomUUID(), u2, "https://idp.example", "shared-sub")
                val linkRace = raceTwo({ r1.admin.apply(link1, rev, proof(admin)) }, { r2.admin.apply(link2, rev, proof(admin)) })
                linkRace.count { it is BusinessAdminOutcome.Applied } shouldBe 1
                linkRace.count { it is BusinessAdminOutcome.Rejected } shouldBe 1

                rev = r1.installationRepo.findInstallation()!!.authorizationRevision
                val t0 = Instant.parse("2026-08-01T00:00:00Z")
                val t1 = Instant.parse("2026-08-02T00:00:00Z")
                val g1 = adminGrantCmd(UUID.randomUUID(), u1, ValidityInterval(t0, t1), "r1")
                val g2 = adminGrantCmd(UUID.randomUUID(), u1, ValidityInterval(t0.plusSeconds(60), t1.plusSeconds(60)), "r2")
                val grantRace = raceTwo({ r1.admin.apply(g1, rev, proof(admin)) }, { r2.admin.apply(g2, rev, proof(admin)) })
                grantRace.count { it is BusinessAdminOutcome.Applied } shouldBe 1
                grantRace.count { it is BusinessAdminOutcome.Rejected } shouldBe 1
            }
        }
    }

    @Test
    fun `concurrent mode switch vs new tenant activity serializes cleanly and F02 revocation isolates affected fences`() {
        val fx = F02Fixture()
        val resolver: (WriteAuthorityContext) -> Pair<UUID, UUID?>? = { ctx ->
            when (ctx.subjectId) {
                fx.uAffected.toString() -> fx.assignAffected to null
                fx.uUnaffected.toString() -> fx.assignUnaffected to null
                else -> null
            }
        }
        val emptyOcc = BusinessDomainOccupancy { DomainOccupancyEvidence.Empty }
        harness.openReplica(occupancy = emptyOcc, assignmentResolver = resolver).use { r1 ->
            harness.openReplica(occupancy = emptyOcc, assignmentResolver = resolver).use { r2 ->
                val rev = seedModeAndF02Fixture(r1, fx)
                val now = r1.installationRepo.currentDbTime()
                val membershipCmd =
                    BusinessAdminCommand.UpsertMembership(
                        UUID.randomUUID(),
                        fx.tenant2,
                        fx.uAffected,
                        BusinessMembershipStatus.ACTIVE,
                        ValidityInterval(now, null),
                    )
                val modeRace =
                    raceTwo(
                        { r1.admin.apply(BusinessAdminCommand.SetMultiTenantMode(false), rev, proof(fx.admin)) },
                        { r2.admin.apply(membershipCmd, rev, proof(fx.admin)) },
                    )
                modeRace.count { it is BusinessAdminOutcome.Applied } shouldBe 1
                modeRace.count { it is BusinessAdminOutcome.Rejected } shouldBe 1
                verifyF02FenceIsolation(r1, r2, fx)
            }
        }
    }

    @Test
    fun `packaged bootJar dp-admin enforces disabled gate, stdin-only proof, bootstrap, recovery, and redaction`() {
        MetadataLogins.provision(cliDb.jdbcUrl, cliDb.username, cliDb.password)
        DpAdminCli.migrateWithSplitLogins(cliDb)
        harness.migrateBusiness(cliDb)

        val admin1 = UUID.randomUUID()
        val admin2 = UUID.randomUUID()
        verifyDisabledAndArgvRefusal(admin1)
        val boot =
            runCli(
                true,
                null,
                "business-bootstrap",
                "--target",
                admin1.toString(),
                "--operator",
                "op-1",
                "--evidence",
                "ev-boot-cli",
                "--reason",
                "initial",
                "--revision",
                "1",
            )
        boot.exitCode shouldBe 0
        val token = boot.stdout.trim()
        boot.stderr shouldNotContain token

        val confirm =
            runCli(
                true,
                "$token\n",
                "business-confirm",
                "--target",
                admin1.toString(),
                "--revision",
                "1",
            )
        confirm.exitCode shouldBe 0
        confirm.stdout.trim() shouldBe "OK"
        confirm.stdout shouldNotContain token
        confirm.stderr shouldNotContain token

        verifyPackagedRecovery(admin2)
    }

    @Test
    fun `synthetic local business markers stay excluded from System promotion tables and 100-command benchmark stays bounded`() {
        val admin = UUID.randomUUID()
        val marker = "LOCAL_BIZ_MARKER_1292_SECRET"
        harness.openReplica(poolSize = 18).use { replica ->
            var rev = bootstrap(replica, admin)
            rev = applyOk(replica, BusinessAdminCommand.SetMultiTenantMode(true), rev, admin)
            rev = applyOk(replica, BusinessAdminCommand.CreateTenant(UUID.randomUUID(), "mk-tenant", marker), rev, admin)
            val cliCmd = BusinessAdminCommand.RegisterClient(UUID.randomUUID(), "mk-client", BusinessClientKind.BROWSER)
            rev = applyOk(replica, cliCmd, rev, admin)
            rev = applyOk(replica, BusinessAdminCommand.CreateCustomRole(UUID.randomUUID(), "custom.marker"), rev, admin)
            rev =
                applyOk(
                    replica,
                    BusinessAdminCommand.UpsertDatasourceBinding(UUID.randomUUID(), UUID.randomUUID(), marker, "pg_local"),
                    rev,
                    admin,
                )
            verifyNoSyntheticLeakInPromotionTables(marker)
            runMetadataBenchmark(replica, admin, rev)
        }
    }

    private fun verifySchemaHygiene(conn: Connection) {
        val tables =
            queryList(
                conn,
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'business_auth' AND table_type = 'BASE TABLE' ORDER BY 1",
            )
        tables.size shouldBe 30
        tables shouldContain "flyway_schema_history"
        queryList(conn, "SELECT trigger_name FROM information_schema.triggers WHERE trigger_schema = 'business_auth'").shouldBeEmpty()
        queryList(
            conn,
            "SELECT table_name || '.' || column_name FROM information_schema.columns " +
                "WHERE table_schema = 'business_auth' AND table_name <> 'flyway_schema_history' " +
                "AND data_type = 'timestamp without time zone'",
        ).shouldBeEmpty()
        queryList(
            conn,
            "SELECT table_name || '.' || column_name FROM information_schema.columns " +
                "WHERE table_schema = 'business_auth' AND ((data_type = 'jsonb') <> (column_name LIKE '%\\_json'))",
        ).shouldBeEmpty()
        queryList(
            conn,
            "SELECT c.conname FROM pg_constraint c " +
                "JOIN pg_class src ON src.oid = c.conrelid JOIN pg_namespace sn ON sn.oid = src.relnamespace " +
                "JOIN pg_class dst ON dst.oid = c.confrelid JOIN pg_namespace dn ON dn.oid = dst.relnamespace " +
                "WHERE sn.nspname = 'business_auth' AND c.contype = 'f' AND dn.nspname = 'public' " +
                "AND dst.relname IN ('users', 'workspace_members')",
        ).shouldBeEmpty()
        queryList(conn, "SELECT table_name FROM information_schema.tables WHERE table_schema = 'customer_auth'").shouldBeEmpty()
    }

    private fun verifySection5aCoverage(conn: Connection) {
        val tables =
            queryList(
                conn,
                "SELECT table_name FROM information_schema.tables " +
                    "WHERE table_schema = 'business_auth' AND table_type = 'BASE TABLE' AND table_name <> 'flyway_schema_history'",
            )
        val docText = File(harness.root, "docs/metadata-db.md").readText()
        val section5a = docText.substringAfter("## 5A.").substringBefore("\n## ")
        val documentedBusiness =
            Regex("""^\|\s*`business_auth\.([a-z_]+)`\s*\|""", RegexOption.MULTILINE)
                .findAll(section5a)
                .map { it.groupValues[1] }
                .toList()
        documentedBusiness shouldContainExactlyInAnyOrder tables
    }

    private fun verifyAuditAppendOnlyAcrossAllModules() {
        val forbidden = Regex("""(?i)\b(UPDATE|DELETE\s+FROM|TRUNCATE)\s+(?:ONLY\s+)?business_auth\.audit_events\b""")
        val offenders =
            File(harness.root, "modules")
                .walkTopDown()
                .filter { it.isFile && it.path.contains("/src/main/") && it.extension in setOf("kt", "sql") }
                .flatMap { f -> forbidden.findAll(f.readText()).map { "${f.name}: ${it.value}" }.toList() }
                .toList()
        offenders.shouldBeEmpty()
    }

    private fun verifyDisabledAndArgvRefusal(admin1: UUID) {
        val disabled =
            runCli(
                false,
                null,
                "business-bootstrap",
                "--target",
                admin1.toString(),
                "--operator",
                "op-1",
                "--evidence",
                "ev-disabled",
                "--reason",
                "test",
                "--revision",
                "1",
            )
        disabled.exitCode shouldBe 1
        disabled.stdout.trim() shouldBe ""

        val argvProof =
            runCli(
                true,
                null,
                "business-confirm",
                "--target",
                admin1.toString(),
                "--revision",
                "1",
                "--proof",
                "SYNTHETIC_PROOF_MARKER_1292",
            )
        argvProof.exitCode shouldBe 2
        argvProof.stderr shouldNotContain "SYNTHETIC_PROOF_MARKER_1292"
    }

    private fun verifyPackagedRecovery(admin2: UUID) {
        val baseArgs =
            arrayOf(
                "business-recover",
                "--target",
                admin2.toString(),
                "--operator",
                "op-1",
                "--reviewer",
                "rev-2",
                "--revision",
                "2",
            )
        val blocked = runCli(true, null, *baseArgs, "--evidence", "ev-rec-blocked", "--reason", "not_lost")
        blocked.exitCode shouldBe 1
        blocked.stdout.trim() shouldBe ""

        // Simulate total admin loss; verify packaged recovery restores administration without linking an identity.
        DriverManager.getConnection(cliDb.jdbcUrl, MetadataLogins.MIGRATOR, cliDb.password).use { conn ->
            conn.createStatement().use { it.executeUpdate("UPDATE business_auth.assignments SET status = 'REVOKED', revoked_at = NOW()") }
        }
        val rec = runCli(true, null, *baseArgs, "--evidence", "ev-rec-cli", "--reason", "break_glass")
        rec.exitCode shouldBe 0
        val recToken = rec.stdout.trim()
        val recConfirm = runCli(true, "$recToken\n", "business-confirm", "--target", admin2.toString(), "--revision", "2")
        recConfirm.exitCode shouldBe 0
        recConfirm.stdout.trim() shouldBe "OK"
        recConfirm.stdout shouldNotContain recToken
        recConfirm.stderr shouldNotContain recToken
        DriverManager.getConnection(cliDb.jdbcUrl, MetadataLogins.RUNTIME, cliDb.password).use { conn ->
            queryList(conn, "SELECT id::text FROM business_auth.identity_links").shouldBeEmpty()
        }
    }

    private fun runCli(
        businessEnabled: Boolean,
        stdinText: String?,
        vararg args: String,
    ): DpAdminCli.Result = harness.runPackagedDpAdmin(cliDb, businessEnabled, stdinText, *args)

    private data class F02Fixture(
        val admin: UUID = UUID.randomUUID(),
        val tenant2: UUID = UUID.randomUUID(),
        val uAffected: UUID = UUID.randomUUID(),
        val uUnaffected: UUID = UUID.randomUUID(),
        val clientId: UUID = UUID.randomUUID(),
        val assignAffected: UUID = UUID.randomUUID(),
        val assignUnaffected: UUID = UUID.randomUUID(),
    )

    private fun seedModeAndF02Fixture(
        r1: BusinessMetadataContractHarness.BusinessReplica,
        fx: F02Fixture,
    ): Long {
        var rev = bootstrap(r1, fx.admin)
        rev = applyOk(r1, BusinessAdminCommand.SetMultiTenantMode(true), rev, fx.admin)
        rev = applyOk(r1, BusinessAdminCommand.CreateTenant(fx.tenant2, "t2", "Tenant 2"), rev, fx.admin)
        rev = applyOk(r1, BusinessAdminCommand.CreatePrincipal(fx.uAffected, BusinessPrincipalKind.HUMAN), rev, fx.admin)
        rev = applyOk(r1, BusinessAdminCommand.CreatePrincipal(fx.uUnaffected, BusinessPrincipalKind.HUMAN), rev, fx.admin)
        rev = applyOk(r1, BusinessAdminCommand.RegisterClient(fx.clientId, "cli-f02", BusinessClientKind.BROWSER), rev, fx.admin)
        val adm1 =
            BusinessAdminCommand.UpsertClientAdmission(
                UUID.randomUUID(),
                fx.clientId,
                fx.uAffected,
                "aud",
                BusinessClientAdmissionStatus.ACTIVE,
            )
        val adm2 =
            BusinessAdminCommand.UpsertClientAdmission(
                UUID.randomUUID(),
                fx.clientId,
                fx.uUnaffected,
                "aud",
                BusinessClientAdmissionStatus.ACTIVE,
            )
        rev = applyOk(r1, adm1, rev, fx.admin)
        rev = applyOk(r1, adm2, rev, fx.admin)
        val now = r1.installationRepo.currentDbTime()
        val valid = ValidityInterval(now.minusSeconds(10), null)
        rev = applyOk(r1, adminGrantCmd(fx.assignAffected, fx.uAffected, valid, "admin"), rev, fx.admin)
        return applyOk(r1, adminGrantCmd(fx.assignUnaffected, fx.uUnaffected, valid, "admin"), rev, fx.admin)
    }

    private fun verifyF02FenceIsolation(
        r1: BusinessMetadataContractHarness.BusinessReplica,
        r2: BusinessMetadataContractHarness.BusinessReplica,
        fx: F02Fixture,
    ) {
        val now = r1.installationRepo.currentDbTime()
        val sidAff = UUID.randomUUID()
        val sidUnaff = UUID.randomUUID()
        var rev = r1.installationRepo.findInstallation()!!.authorizationRevision
        val s1 = BusinessAdminCommand.CreateSession(sidAff, fx.clientId, fx.uAffected, null, fx.assignAffected, now.plusSeconds(600))
        val s2 = BusinessAdminCommand.CreateSession(sidUnaff, fx.clientId, fx.uUnaffected, null, fx.assignUnaffected, now.plusSeconds(600))
        rev = applyOk(r1, s1, rev, fx.admin)
        applyOk(r1, s2, rev, fx.admin)

        val authAff = businessWriteAuthority(fx.uAffected, fx.clientId, sidAff)
        val authUnaff = businessWriteAuthority(fx.uUnaffected, fx.clientId, sidUnaff)
        val affFences = WriteFenceTargets.forAdmission("business", authAff).map(harness.digests::fenceKey)
        val unaffFences = WriteFenceTargets.forAdmission("business", authUnaff).map(harness.digests::fenceKey)
        r1.admissionStore.provisionFences(affFences + unaffFences)

        r1.admissionStore.admit(writeCommand(authAff, "aff-1", now)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
        val principalFence = harness.digests.fenceKey(WriteFenceTargets.principal("business", fx.uAffected.toString()))
        r1.admissionStore.close(UUID.randomUUID(), mapOf(principalFence to 1L)).shouldBeInstanceOf<WriteCloseOutcome.Closed>()

        r2.admissionStore.admit(writeCommand(authAff, "aff-2", now)).shouldBeInstanceOf<WriteAdmissionOutcome.Denied>()
        r2.admissionStore.admit(writeCommand(authUnaff, "unaff-1", now)).shouldBeInstanceOf<WriteAdmissionOutcome.Admitted>()
    }

    private fun verifyNoSyntheticLeakInPromotionTables(marker: String) {
        DriverManager.getConnection(harness.db.jdbcUrl, harness.db.username, harness.db.password).use { conn ->
            val leaked =
                queryList(
                    conn,
                    "SELECT canonical_identity FROM public.promotion_staged_version " +
                        "WHERE convert_from(portable_bytes, 'UTF8') LIKE '%$marker%' " +
                        "OR pins_json::text LIKE '%$marker%' OR local_requirements_json::text LIKE '%$marker%' " +
                        "UNION ALL SELECT operation_id::text FROM public.promotion_receipt " +
                        "WHERE convert_from(receipt_bytes, 'UTF8') LIKE '%$marker%' " +
                        "UNION ALL SELECT operation_id::text FROM public.promotion_send " +
                        "WHERE step_pushes_json::text LIKE '%$marker%' OR receipts_json::text LIKE '%$marker%'",
                )
            leaked.shouldBeEmpty()
        }
    }

    private fun runMetadataBenchmark(
        replica: BusinessMetadataContractHarness.BusinessReplica,
        admin: UUID,
        startRev: Long,
    ) {
        var rev = startRev
        val c1LatenciesMs = mutableListOf<Long>()
        repeat(50) { idx ->
            val start = System.nanoTime()
            val cmd = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)
            val res = replica.admin.apply(cmd, rev, proof(admin, retryId = "bench-c1-$idx"))
            c1LatenciesMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            if (res is BusinessAdminOutcome.Applied) rev = res.receipt.resultingRevision
        }
        val deniedLatenciesMs = mutableListOf<Long>()
        repeat(50) { idx ->
            val start = System.nanoTime()
            val cmd = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)
            val emptyProof =
                BusinessAdminProof(
                    callerPrincipalId = admin,
                    callerScope = BusinessScope.BUSINESS,
                    capabilities = emptySet(),
                    retryId = "bench-d-$idx",
                )
            val res = replica.admin.apply(cmd, rev, emptyProof)
            deniedLatenciesMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)
            res.shouldBeInstanceOf<BusinessAdminOutcome.Rejected>().error shouldBe BusinessError.DENIED
        }
        val c16LatenciesMs = runConcurrentBenchmark(replica, admin)
        val c1Sorted = c1LatenciesMs.sorted()
        val denySorted = deniedLatenciesMs.sorted()
        val c16Sorted = c16LatenciesMs.sorted()
        val c1P95 = c1Sorted[(c1Sorted.size * 95) / 100]
        val c16P95 = c16Sorted[(c16Sorted.size * 95) / 100]
        println(
            "BENCHMARK_1292 c1_apply_count=${c1Sorted.size} c1_med_ms=${c1Sorted[c1Sorted.size / 2]} c1_p95_ms=$c1P95 " +
                "c1_deny_count=${denySorted.size} c1_deny_med_ms=${denySorted[denySorted.size / 2]} " +
                "c16_count=${c16Sorted.size} c16_med_ms=${c16Sorted[c16Sorted.size / 2]} c16_p95_ms=$c16P95",
        )
        c1P95 shouldBeLessThan 2_000L
        c16P95 shouldBeLessThan 5_000L
    }

    private fun runConcurrentBenchmark(
        replica: BusinessMetadataContractHarness.BusinessReplica,
        admin: UUID,
    ): List<Long> {
        val pool = Executors.newFixedThreadPool(16)
        return try {
            val futures =
                (1..100).map { idx ->
                    pool.submit(
                        Callable {
                            val start = System.nanoTime()
                            val currentRev = replica.installationRepo.findInstallation()!!.authorizationRevision
                            val cmd = BusinessAdminCommand.CreatePrincipal(UUID.randomUUID(), BusinessPrincipalKind.HUMAN)
                            val res = replica.admin.apply(cmd, currentRev, proof(admin, retryId = "bench-c16-$idx"))
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) to res
                        },
                    )
                }
            val results = futures.map { it.get(30, TimeUnit.SECONDS) }
            results.count { it.second is BusinessAdminOutcome.Applied } shouldBeGreaterThanOrEqual 1
            results.map { it.first }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun bootstrap(
        replica: BusinessMetadataContractHarness.BusinessReplica,
        adminId: UUID,
    ): Long {
        val issued =
            replica.setupService.issueBootstrapProof(
                BusinessSetupIssueRequest(adminId, "op-1", null, "boot-$adminId", "initial"),
            )
        return replica.setupService
            .confirmProof(
                BusinessSetupConfirmRequest(issued.proofToken, adminId, "https://idp.example", "adm-$adminId", "op-1"),
            ).resultingRevision
    }

    private fun applyOk(
        replica: BusinessMetadataContractHarness.BusinessReplica,
        cmd: BusinessAdminCommand,
        rev: Long,
        callerId: UUID,
    ): Long =
        replica.admin
            .apply(cmd, rev, proof(callerId))
            .shouldBeInstanceOf<BusinessAdminOutcome.Applied>()
            .receipt
            .resultingRevision

    private fun proof(
        callerId: UUID,
        retryId: String = "retry-${UUID.randomUUID()}",
    ): BusinessAdminProof =
        BusinessAdminProof(
            callerPrincipalId = callerId,
            callerScope = BusinessScope.BUSINESS,
            capabilities = BusinessSeedPins.SEEDED_ADMIN_PERMISSIONS.values.toSet(),
            retryId = retryId,
        )
}
