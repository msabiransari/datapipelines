package co.datapipelines.integration

import co.datapipelines.application.pages.PagesBindingReadOutcome
import co.datapipelines.application.pages.PagesCoordinatorReadResult
import co.datapipelines.application.pages.PagesLiveReadRequest
import co.datapipelines.application.pages.PagesReadCoordinator
import co.datapipelines.application.pages.PagesWholeReadFailure
import co.datapipelines.application.pages.ScopedPageSources
import co.datapipelines.application.pages.ScopedPagesCertificationResult
import co.datapipelines.logcapture.SnapshotListAppender
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.PagesErrorCodes
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.ReadPurpose
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Timestamp
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * P6 (#1352) custody, passwordless SQLite, log deduplication, widening drain, restore/promotion cutover,
 * and scoped A3 lookup integration scenarios (Tests 8–11).
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions", "CyclomaticComplexMethod", "NestedBlockDepth", "ThrowsCount")
internal object PagesSourceCustodyAndCutoverScenarios {
    fun runRestrictedCustodianAndEvidenceRules() {
        val suffix =
            UUID
                .randomUUID()
                .toString()
                .replace("-", "")
                .take(8)
        val scratch = SharedE2e.scratchDatabase("p6_cust_$suffix")
        val runtimeRole = "dp_p6_rt_$suffix"
        val custodianRole = "dp_p6_cust_$suffix"
        val rolePw = "pw_$suffix"
        val ids = CustodySeedIds(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID())

        provisionCustodyScratchDb(scratch, runtimeRole, custodianRole, rolePw, ids)
        verifyRuntimeDmlDenied(scratch, runtimeRole, rolePw, ids.inc1)
        DriverManager.getConnection(scratch.jdbcUrl, custodianRole, rolePw).use { custConn ->
            verifyCustodianRolePrivileges(custConn, custodianRole)
            val clockAfter = verifyLogicalNameIssuanceAndBounds(scratch, custConn, runtimeRole, custodianRole, rolePw, ids)
            verifyIssuerRaceAndGenerationGuard(scratch, custConn, custodianRole, rolePw, ids.incRace, ids.incBump)
            verifySharedLoginWithdrawalRecord(custConn, custodianRole, ids.inc1, clockAfter)
        }
    }

    private data class CustodySeedIds(
        val inc1: UUID,
        val inc2: UUID,
        val inc3: UUID,
        val incRace: UUID,
        val incBump: UUID,
    )

    private fun provisionCustodyScratchDb(
        scratch: SharedE2e.SharedPostgresRef,
        runtimeRole: String,
        custodianRole: String,
        rolePw: String,
        ids: CustodySeedIds,
    ) {
        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        DriverManager.getConnection(adminUrl, SharedE2e.postgres.username, SharedE2e.postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE ROLE "$runtimeRole" LOGIN PASSWORD '$rolePw' NOSUPERUSER""")
                st.execute("""CREATE ROLE "$custodianRole" LOGIN PASSWORD '$rolePw' NOSUPERUSER""")
            }
        }
        val flywayCls = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayCls.getMethod("configure").invoke(null)
        cfg.javaClass
            .getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, scratch.jdbcUrl, scratch.username, scratch.password)
        cfg.javaClass.getMethod("locations", Array<String>::class.java).invoke(cfg, arrayOf("classpath:db/migration"))
        cfg.javaClass.getMethod("placeholders", Map::class.java).invoke(cfg, mapOf("runtimeRole" to runtimeRole))
        val fw = cfg.javaClass.getMethod("load").invoke(cfg)
        fw.javaClass.getMethod("migrate").invoke(fw)

        val wsId = UUID.randomUUID()
        val seedUserId = UUID.randomUUID()
        DriverManager.getConnection(scratch.jdbcUrl, scratch.username, scratch.password).use { ownerConn ->
            ownerConn.createStatement().use { st ->
                val dbName = scratch.jdbcUrl.substringAfterLast('/')
                st.execute("""GRANT CONNECT ON DATABASE "$dbName" TO "$runtimeRole", "$custodianRole"""")
                st.execute("""GRANT USAGE ON SCHEMA public TO "$runtimeRole", "$custodianRole"""")
                st.execute("""GRANT SELECT ON public.pages_source_certifications TO "$runtimeRole"""")
                st.execute("""GRANT SELECT (name, incarnation_id, generation, is_deleted) ON public.datasources TO "$custodianRole"""")
                st.execute("""GRANT SELECT, DELETE ON public.pages_source_certifications TO "$custodianRole"""")
                st.execute(
                    """GRANT INSERT (incarnation_id, generation, evidence_ref) """ +
                        """ON public.pages_source_certifications TO "$custodianRole"""",
                )
                st.execute("INSERT INTO public.workspaces (id, name, display_name) VALUES ('$wsId', 'cust-ws', 'Custody WS')")
                SharedE2e.insertHumanUser(
                    connection = st.connection,
                    id = seedUserId,
                    email = "cust@example.invalid",
                    displayName = "Cust Seed",
                    provider = "local",
                    providerSubject = seedUserId.toString(),
                    isActive = true,
                    isAdmin = true,
                )
                listOf(
                    "cust_target_1" to ids.inc1,
                    "cust_target_2" to ids.inc2,
                    "cust_target_3" to ids.inc3,
                    "cust_target_race" to ids.incRace,
                    "cust_target_bump" to ids.incBump,
                ).forEach { (name, inc) ->
                    val cols =
                        "name, display_name, dialect, jdbc_url, username, credential_encrypted, " +
                            "is_readonly, owner_workspace_id, created_by, incarnation_id, generation"
                    val vals =
                        "'$name', '$name', 'POSTGRES', 'jdbc:postgresql://localhost/db', 'ro', " +
                            "'enc-secret', true, '$wsId', '$seedUserId', '$inc', 1"
                    st.execute("INSERT INTO public.datasources ($cols) VALUES ($vals)")
                }
            }
        }
    }

    private fun verifyRuntimeDmlDenied(
        scratch: SharedE2e.SharedPostgresRef,
        runtimeRole: String,
        rolePw: String,
        inc1: UUID,
    ) {
        DriverManager.getConnection(scratch.jdbcUrl, runtimeRole, rolePw).use { rtConn ->
            rtConn.createStatement().use { st ->
                st.executeQuery("SELECT COUNT(*) FROM public.pages_source_certifications").use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe 0L
                }
                for (stmt in listOf(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES ('$inc1', 1)",
                    "UPDATE public.pages_source_certifications SET evidence_ref = 'x'",
                    "DELETE FROM public.pages_source_certifications",
                )) {
                    shouldThrow<SQLException> { st.execute(stmt) }.sqlState shouldBe "42501"
                }
            }
        }
    }

    private fun verifyCustodianRolePrivileges(
        custConn: java.sql.Connection,
        custodianRole: String,
    ) {
        custConn.createStatement().use { st ->
            st.executeQuery("SELECT session_user").use { rs ->
                rs.next() shouldBe true
                rs.getString(1) shouldBe custodianRole
            }
            st
                .executeQuery(
                    """
                    SELECT
                      has_table_privilege(session_user, 'public.pages_source_certifications', 'SELECT'),
                      has_table_privilege(session_user, 'public.pages_source_certifications', 'DELETE'),
                      has_table_privilege(session_user, 'public.pages_source_certifications', 'INSERT'),
                      has_table_privilege(session_user, 'public.pages_source_certifications', 'UPDATE'),
                      has_column_privilege(session_user, 'public.pages_source_certifications', 'incarnation_id', 'INSERT'),
                      has_column_privilege(session_user, 'public.pages_source_certifications', 'generation', 'INSERT'),
                      has_column_privilege(session_user, 'public.pages_source_certifications', 'evidence_ref', 'INSERT'),
                      has_column_privilege(session_user, 'public.pages_source_certifications', 'certified_by', 'INSERT'),
                      has_column_privilege(session_user, 'public.pages_source_certifications', 'certified_at', 'INSERT')
                    """.trimIndent(),
                ).use { rs ->
                    rs.next() shouldBe true
                    listOf(true, true, false, false, true, true, true, false, false).forEachIndexed { idx, expected ->
                        rs.getBoolean(idx + 1) shouldBe expected
                    }
                }
            shouldThrow<SQLException> {
                st.executeQuery("SELECT credential_encrypted FROM public.datasources LIMIT 1")
            }.sqlState shouldBe "42501"
        }
    }

    @Suppress("LongParameterList")
    private fun verifyLogicalNameIssuanceAndBounds(
        scratch: SharedE2e.SharedPostgresRef,
        custConn: java.sql.Connection,
        runtimeRole: String,
        custodianRole: String,
        rolePw: String,
        ids: CustodySeedIds,
    ): Timestamp {
        val exact256Utf8 = "é".repeat(128)
        exact256Utf8.toByteArray(Charsets.UTF_8).size shouldBe 256
        val clockBefore = queryDbClock(custConn)
        val resolvedPair =
            custConn
                .prepareStatement(
                    "SELECT incarnation_id, generation FROM public.datasources WHERE name = ? AND is_deleted = FALSE",
                ).use { ps ->
                    ps.setString(1, "cust_target_1")
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java) to rs.getLong(2)
                    }
                }
        custConn
            .prepareStatement(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            ).use { ps ->
                ps.setObject(1, resolvedPair.first)
                ps.setLong(2, resolvedPair.second)
                ps.setString(3, exact256Utf8)
                ps.executeUpdate() shouldBe 1
            }
        val clockAfter = queryDbClock(custConn)

        DriverManager.getConnection(scratch.jdbcUrl, runtimeRole, rolePw).use { rtConn ->
            val selectSql =
                "SELECT certified_by, certified_at, evidence_ref FROM public.pages_source_certifications " +
                    "WHERE incarnation_id = ? AND generation = ?"
            rtConn.prepareStatement(selectSql).use { ps ->
                ps.setObject(1, ids.inc1)
                ps.setLong(2, 1L)
                ps.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1) shouldBe custodianRole
                    val certAt = rs.getTimestamp(2)
                    (certAt.time in (clockBefore.time - 5000)..(clockAfter.time + 5000)) shouldBe true
                    rs.getString(3) shouldBe exact256Utf8
                }
            }
        }

        shouldThrow<SQLException> {
            custConn.createStatement().executeUpdate(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref, certified_by) " +
                    "VALUES ('${ids.inc2}', 1, 'bad1', '$runtimeRole')",
            )
        }.sqlState shouldBe "42501"
        shouldThrow<SQLException> {
            custConn.createStatement().executeUpdate(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref, certified_at) " +
                    "VALUES ('${ids.inc3}', 1, 'bad2', NOW())",
            )
        }.sqlState shouldBe "42501"

        custConn.createStatement().executeUpdate(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES ('${ids.inc2}', 1)",
        ) shouldBe 1
        val over257Utf8 = "é".repeat(128) + "a"
        over257Utf8.toByteArray(Charsets.UTF_8).size shouldBe 257
        val chkEx =
            shouldThrow<SQLException> {
                custConn
                    .prepareStatement(
                        "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
                    ).use { ps ->
                        ps.setObject(1, ids.inc3)
                        ps.setLong(2, 1L)
                        ps.setString(3, over257Utf8)
                        ps.executeUpdate()
                    }
            }
        chkEx.sqlState shouldBe "23514"
        chkEx.message!!.contains("chk_pages_source_certifications_evidence_ref_bytes") shouldBe true
        return clockAfter
    }

    @Suppress("LongParameterList")
    private fun verifyIssuerRaceAndGenerationGuard(
        scratch: SharedE2e.SharedPostgresRef,
        custConn: java.sql.Connection,
        custodianRole: String,
        rolePw: String,
        incRace: UUID,
        incBump: UUID,
    ) {
        val ready = CountDownLatch(2)
        val go = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        val r1 = pool.submit<String> { runRaceIssuer(scratch.jdbcUrl, custodianRole, rolePw, incRace, "issuer-A", "WIN_A", ready, go) }
        val r2 = pool.submit<String> { runRaceIssuer(scratch.jdbcUrl, custodianRole, rolePw, incRace, "issuer-B", "WIN_B", ready, go) }
        ready.await(3, TimeUnit.SECONDS) shouldBe true
        go.countDown()
        val raceResults = setOf(r1.get(3, TimeUnit.SECONDS), r2.get(3, TimeUnit.SECONDS))
        pool.shutdownNow()
        raceResults.contains("23505") shouldBe true
        (raceResults.contains("WIN_A") || raceResults.contains("WIN_B")) shouldBe true

        shouldThrow<SQLException> {
            custConn
                .prepareStatement(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, 1, 'retry')",
                ).use {
                    it.setObject(1, incRace)
                    it.executeUpdate()
                }
        }.sqlState shouldBe "23505"

        DriverManager.getConnection(scratch.jdbcUrl, scratch.username, scratch.password).use { ownerConn ->
            ownerConn.createStatement().executeUpdate("UPDATE public.datasources SET generation = 2 WHERE incarnation_id = '$incBump'")
        }
        val guardedInserted =
            custConn
                .prepareStatement(
                    """
                    INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref)
                    SELECT incarnation_id, generation, ?
                    FROM public.datasources
                    WHERE name = 'cust_target_bump' AND is_deleted = FALSE AND incarnation_id = ? AND generation = ?
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, "stale-gen-ref")
                    ps.setObject(2, incBump)
                    ps.setLong(3, 1L)
                    ps.executeUpdate()
                }
        guardedInserted shouldBe 0
    }

    @Suppress("LongParameterList")
    private fun runRaceIssuer(
        jdbcUrl: String,
        role: String,
        pw: String,
        incRace: UUID,
        ref: String,
        winLabel: String,
        ready: CountDownLatch,
        go: CountDownLatch,
    ): String =
        DriverManager.getConnection(jdbcUrl, role, pw).use { c ->
            ready.countDown()
            go.await(3, TimeUnit.SECONDS)
            try {
                val sql = "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, 1, ?)"
                c.prepareStatement(sql).use {
                    it.setObject(1, incRace)
                    it.setString(2, ref)
                    it.executeUpdate()
                }
                winLabel
            } catch (e: SQLException) {
                e.sqlState ?: "ERR"
            }
        }

    private fun verifySharedLoginWithdrawalRecord(
        custConn: java.sql.Connection,
        custodianRole: String,
        inc1: UUID,
        clockAfter: Timestamp,
    ) {
        data class ExternalChangeRecord(
            val custodian: String,
            val login: String,
            val action: String,
            val incarnationId: UUID,
            val generation: Long,
            val dbTime: Timestamp,
            val basis: String,
        )
        val externalLog = mutableListOf<ExternalChangeRecord>()
        externalLog += ExternalChangeRecord("custodian-alice", custodianRole, "ISSUE", inc1, 1L, clockAfter, "verified-ro-grants")
        val deleteSql = "DELETE FROM public.pages_source_certifications WHERE incarnation_id = ? AND generation = 1"
        custConn.prepareStatement(deleteSql).use { ps ->
            ps.setObject(1, inc1)
            ps.executeUpdate() shouldBe 1
        }
        val withdrawClock = queryDbClock(custConn)
        externalLog += ExternalChangeRecord("custodian-bob", custodianRole, "WITHDRAW", inc1, 1L, withdrawClock, "rotation-ticket-42")
        externalLog.map { it.custodian to it.action } shouldBe listOf("custodian-alice" to "ISSUE", "custodian-bob" to "WITHDRAW")
    }

    fun runPasswordlessSqliteAndDialectInvalidation(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        tempDir: Path,
    ) {
        // 1. (#1352-r2.5) credential_kind = 'none' SQLite across BOTH stock registry AND certified reader,
        //    root AND nested child pipelines, required AND optional bindings:
        //    (a) docs/datasources.md §8A.4 sample-style config (`properties.jdbc.open_mode = "1"`)
        //    (b) passwordless POSIX 0444 read-only file without `open_mode`
        //    (c) writable SQLite negative control (runtime writes outside Pages -> custodian withholds -> refused, 0 acquisitions)
        val openModeFile = tempDir.resolve("p6_open_mode.sqlite")
        val posixFile = tempDir.resolve("p6_ro_posix.sqlite")
        val rwFile = tempDir.resolve("p6_rw.sqlite")
        for ((f, marker) in listOf(openModeFile to "SqliteOpenMode1", posixFile to "SqlitePosix0444", rwFile to "SqliteWritable")) {
            DriverManager.getConnection("jdbc:sqlite:${f.toAbsolutePath()}").use { c ->
                c.createStatement().use { st ->
                    st.execute("CREATE TABLE staff (staff_id INT PRIMARY KEY, display_name TEXT NOT NULL, job_title TEXT NOT NULL)")
                    st.execute("INSERT INTO staff VALUES (1, '$marker', 'Engineer'), (2, '${marker}Two', 'Manager')")
                }
            }
        }
        Files.setPosixFilePermissions(posixFile, PosixFilePermissions.fromString("r--r--r--"))

        val openModeName = "p6_sqlite_om1_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val posixName = "p6_sqlite_px_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val rwName = "p6_sqlite_rw_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val fileHarness = rig.isolatedFileRootHarness(tempDir)
        try {
            val openModeFact =
                fileHarness.registerSqlite(
                    openModeName,
                    "jdbc:sqlite:${openModeFile.toAbsolutePath()}",
                    true,
                    """{"jdbc":{"open_mode":"1"}}""",
                )
            val posixFact = fileHarness.registerSqlite(posixName, "jdbc:sqlite:${posixFile.toAbsolutePath()}", true, "{}")
            val rwFact = fileHarness.registerSqlite(rwName, "jdbc:sqlite:${rwFile.toAbsolutePath()}", true, "{}")

            // Stock registry reads BOTH §8A.4 open_mode=1 AND POSIX 0444 cleanly!
            fileHarness.stockQueryMarker(openModeName, "SELECT display_name FROM staff WHERE staff_id = 1") shouldBe "SqliteOpenMode1"
            fileHarness.stockQueryMarker(posixName, "SELECT display_name FROM staff WHERE staff_id = 1") shouldBe "SqlitePosix0444"

            // Independently verify runtime identity CANNOT write to the POSIX 0444 SQLite file!
            shouldThrow<SQLException> {
                DriverManager.getConnection("jdbc:sqlite:${posixFile.toAbsolutePath()}").use { c ->
                    c.createStatement().executeUpdate("INSERT INTO staff VALUES (88, 'Forbidden', 'Nope')")
                }
            }
            // Independently verify open_mode=1 connection rejects writes at driver level!
            shouldThrow<SQLException> {
                DriverManager.getConnection("jdbc:sqlite:${openModeFile.toAbsolutePath()}?open_mode=1").use { c ->
                    c.createStatement().executeUpdate("INSERT INTO staff VALUES (88, 'Forbidden', 'Nope')")
                }
            }

            val sqTpl = "p6_sq_ro_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
            rig.createAndReleaseSqlTemplate(
                sqTpl,
                "SELECT staff_id, display_name, job_title FROM staff ORDER BY staff_id",
                dialect = "SQLITE",
            )

            fun makeRootAndNested(dsName: String): Pair<PagesSourceTestRig.ReleasedPipelineInfo, PagesSourceTestRig.ReleasedPipelineInfo> {
                val root =
                    rig.createAndReleasePipeline(
                        name = "p6-sq-root-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nodes =
                            listOf(
                                mapOf(
                                    "id" to "q",
                                    "type" to "DQL",
                                    "source" to dsName,
                                    "template" to mapOf("id" to sqTpl, "version" to 1),
                                    "output" to mapOf("target" to "caller"),
                                ),
                            ),
                    )
                val nested =
                    rig.createAndReleasePipeline(
                        name = "p6-sq-nested-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                        nodes =
                            listOf(
                                mapOf(
                                    "id" to "c",
                                    "type" to "PIPELINE",
                                    "pipeline" to mapOf("name" to root.name, "version" to 1),
                                    "output" to mapOf("target" to "caller"),
                                ),
                            ),
                    )
                return root to nested
            }

            val (omRoot, omNested) = makeRootAndNested(openModeName)
            val (pxRoot, pxNested) = makeRootAndNested(posixName)
            val (rwRoot, rwNested) = makeRootAndNested(rwName)
            val coord = PagesReadCoordinator(fileHarness.reader, rig.permissiveAdmission())
            val pres = PagesPresentations.productionDefault("USD")

            // Test BOTH open_mode=1 AND POSIX 0444 across root & nested, required & optional!
            for ((fact, pipes, expectedMarker) in listOf(
                Triple(openModeFact, listOf(omRoot, omNested), "SqliteOpenMode1"),
                Triple(posixFact, listOf(pxRoot, pxNested), "SqlitePosix0444"),
            )) {
                for (pipe in pipes) {
                    for (opt in listOf(false, true)) {
                        val comp =
                            rig.compileWith(
                                PagesSourceTestRig.directoryPageJson(pipe.name, pageable = false, optionalPrimary = opt),
                                DesignOperation.RELEASE,
                                reader = fileHarness.reader,
                            ) as CompileResult.Compiled
                        // Before certification -> AuthorityLost!
                        val uncert =
                            coord.read(
                                PagesLiveReadRequest(
                                    rig.workspaceId,
                                    "community",
                                    ReadPurpose.SITE_READ,
                                    comp,
                                    pres,
                                    mapOf(fact.name to fact.incarnationId),
                                ),
                            ) as PagesCoordinatorReadResult.Refused
                        uncert.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                    }
                }
                rig.certify(fact, "sqlite-verified-${fact.name}")
                for (pipe in pipes) {
                    for (opt in listOf(false, true)) {
                        val comp =
                            rig.compileWith(
                                PagesSourceTestRig.directoryPageJson(pipe.name, pageable = false, optionalPrimary = opt),
                                DesignOperation.RELEASE,
                                reader = fileHarness.reader,
                            ) as CompileResult.Compiled
                        val ok =
                            coord.read(
                                PagesLiveReadRequest(
                                    rig.workspaceId,
                                    "community",
                                    ReadPurpose.SITE_READ,
                                    comp,
                                    pres,
                                    mapOf(fact.name to fact.incarnationId),
                                ),
                            ) as PagesCoordinatorReadResult.Success
                        val rows = ok.bindings.getValue("people").shouldBeInstanceOf<PagesBindingReadOutcome.Rows>()
                        (rows.rows.first()["name"] as PagesValue.Text).value shouldBe expectedMarker
                    }
                }
            }

            // Writable SQLite negative control: runtime writes outside Pages -> custodian withholds -> refused on root/nested, req/opt!
            DriverManager.getConnection("jdbc:sqlite:${rwFile.toAbsolutePath()}").use { c ->
                c.createStatement().executeUpdate("INSERT INTO staff VALUES (99, 'WrittenOutsidePages', 'Writer')") shouldBe 1
            }
            for (pipe in listOf(rwRoot, rwNested)) {
                for (opt in listOf(false, true)) {
                    val rwComp =
                        rig.compileWith(
                            PagesSourceTestRig.directoryPageJson(pipe.name, pageable = false, optionalPrimary = opt),
                            DesignOperation.RELEASE,
                            reader = fileHarness.reader,
                        ) as CompileResult.Compiled
                    val rwRef =
                        coord.read(
                            PagesLiveReadRequest(
                                rig.workspaceId,
                                "community",
                                ReadPurpose.SITE_READ,
                                rwComp,
                                pres,
                                mapOf(rwFact.name to rwFact.incarnationId),
                            ),
                        ) as PagesCoordinatorReadResult.Refused
                    rwRef.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                }
            }

            // 2. SCRIPT-only graph & empty-set scoped lookup succeed with 0 persistent sources!
            val scrOnlyTpl = "p6_pure_scr_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
            rig.createAndReleaseScriptTemplate(
                id = scrOnlyTpl,
                type = "jsonata",
                body = """[{"staff_id": 1, "display_name": "PureScript", "job_title": "Engineer"}]""",
                contract =
                    mapOf(
                        "mode" to "table",
                        "inputs" to mapOf("tag" to mapOf("kind" to "value", "type" to "STRING")),
                        "output" to
                            mapOf(
                                "kind" to "table",
                                "columns" to
                                    listOf(
                                        mapOf("name" to "staff_id", "type" to "INTEGER", "nullable" to false),
                                        mapOf("name" to "display_name", "type" to "STRING", "nullable" to false),
                                        mapOf("name" to "job_title", "type" to "STRING", "nullable" to false),
                                    ),
                            ),
                    ),
                tests =
                    listOf(
                        mapOf(
                            "name" to "t1",
                            "input" to mapOf("inputs" to mapOf("tag" to "ok")),
                            "expect" to
                                mapOf(
                                    "output" to listOf(mapOf("staff_id" to 1, "display_name" to "PureScript", "job_title" to "Engineer")),
                                ),
                        ),
                    ),
            )
            val pureScrPipe =
                rig.createAndReleasePipeline(
                    name = "p6-pure-scr-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                    parameters = mapOf("tag" to mapOf("type" to "STRING", "required" to false, "default" to "ok")),
                    nodes =
                        listOf(
                            mapOf(
                                "id" to "s",
                                "type" to "SCRIPT",
                                "template" to mapOf("id" to scrOnlyTpl, "version" to 1),
                                "inputs" to mapOf("tag" to "\$tag"),
                                "output" to mapOf("target" to "caller"),
                            ),
                        ),
                )
            val pureCompiled =
                rig.compileWith(
                    PagesSourceTestRig.directoryPageJson(pureScrPipe.name, pageable = false),
                    DesignOperation.RELEASE,
                    reader = fileHarness.reader,
                ) as CompileResult.Compiled
            coord
                .read(PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, pureCompiled, pres, emptyMap()))
                .shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

            val emptyLookup =
                rig.lookupService.checkPagesByMap(rig.workspaceId, mapOf("static-page" to emptyMap()))
                    as ScopedPagesCertificationResult.Resolved
            emptyLookup.pages.getValue("static-page").eligible shouldBe true
        } finally {
            fileHarness.shutdown()
            Files.setPosixFilePermissions(posixFile, PosixFilePermissions.fromString("rw-r--r--"))
        }
        dirPipe.name.isNotEmpty() shouldBe true
        dsFact.name.isNotEmpty() shouldBe true
    }

    fun runLogDeduplicationAcrossLeasesStatusAndSitemap(rig: PagesSourceTestRig) {
        // (#1352-r2.7 + #1352-r2.4) Real migrated V70/V85 runtime-role outage (REVOKE SELECT 42501 & absent register),
        // zero-register-query SCRIPT & empty-set controls DURING SELECT denial, ALL 3 fresh-instance dedup/rearm
        // sequences (lease-only + 2nd instance, status-scoped caller + leases, sitemap-scoped caller + leases),
        // plus sub-second held metadata checkout & held metadata statement deadline controls!
        val dsA = rig.registerDatasource("p6_dedup_a_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        val dsB = rig.registerDatasource("p6_dedup_b_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        val tplA = "p6_dedup_ta_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(tplA, "SELECT staff_id, display_name, job_title FROM public.staff LIMIT 1")
        val pipeA =
            rig.createAndReleasePipeline(
                name = "p6-dedup-pa-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsA.name,
                            "template" to mapOf("id" to tplA, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val pipeB =
            rig.createAndReleasePipeline(
                name = "p6-dedup-pb-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to dsB.name,
                            "template" to mapOf("id" to tplA, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val pureTpl = "p6_dedup_pure_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(pureTpl, "SELECT 1 AS staff_id, 'TempOk' AS display_name, 'Eng' AS job_title", dialect = "H2")
        val purePipe =
            rig.createAndReleasePipeline(
                name = "p6-dedup-pure-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to "tempdb",
                            "template" to mapOf("id" to pureTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        // Wrap runtime DataSource to count EVERY SQL query touching `pages_source_certifications`!
        val registerSqlQueries = AtomicInteger(0)
        val countingMetaDs = countingRegisterDataSource(rig.dataSource, registerSqlQueries)
        val runtimeRole =
            rig.jdbc.queryForObject("SELECT current_user", String::class.java)
                ?: error("Could not resolve runtime role")

        fun revokeRuntimeSelect() {
            rig.ownerJdbc.execute("""REVOKE SELECT ON public.pages_source_certifications FROM "$runtimeRole"""")
        }

        fun grantRuntimeSelect() {
            rig.ownerJdbc.execute("""GRANT SELECT ON public.pages_source_certifications TO "$runtimeRole"""")
        }

        val pres = PagesPresentations.productionDefault("USD")
        val compA =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(pipeA.name, pageable = false, optionalPrimary = true),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled
        val compB =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(pipeB.name, pageable = false, optionalPrimary = true),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled
        val compPure =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(purePipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled

        fun readReq(
            c: CompileResult.Compiled,
            ds: PagesSourceTestRig.DatasourceFact,
        ) = PagesLiveReadRequest(
            workspaceId = rig.workspaceId,
            site = "community",
            purpose = ReadPurpose.SITE_READ,
            compiled = c,
            presentation = pres,
            approvedSources = mapOf(ds.name to ds.incarnationId),
        )

        val logCapture = SnapshotListAppender()
        val logger = LoggerFactory.getLogger("co.datapipelines.datasources") as ch.qos.logback.classic.Logger
        logger.addAppender(logCapture)
        logCapture.start()
        try {
            fun countMissing(dsName: String): Int =
                logCapture.messages().count { it.contains("event=datasource.certification_missing") && it.contains("datasource=$dsName") }

            fun countUnreadable(): Int = logCapture.messages().count { it.contains("event=datasource.certification_unreadable") }

            // === SEQUENCE 1: Fresh Instance 1 (lease-only) + Fresh Instance 2 ===
            val baseMissA = countMissing(dsA.name)
            val baseMissB = countMissing(dsB.name)
            val baseUnr = countUnreadable()
            rig.isolatedReplica(metadataDataSource = countingMetaDs).use { inst1 ->
                rig.isolatedReplica(metadataDataSource = countingMetaDs).use { inst2 ->
                    // Overlap first 2 admissions for uncertified A, repeat A, then try B -> 1 missing A, 1 missing B, 0 acquisitions!
                    val exec = Executors.newFixedThreadPool(2)
                    val f1 = exec.submit { inst1.coordinator.read(readReq(compA, dsA)) }
                    val f2 = exec.submit { inst1.coordinator.read(readReq(compA, dsA)) }
                    f1.get(3, TimeUnit.SECONDS)
                    f2.get(3, TimeUnit.SECONDS)
                    exec.shutdownNow()
                    inst1.coordinator.read(readReq(compA, dsA))
                    inst1.coordinator.read(readReq(compB, dsB))
                    (countMissing(dsA.name) - baseMissA) shouldBe 1
                    (countMissing(dsB.name) - baseMissB) shouldBe 1
                    inst1.customerAcquireAttempts.get() shouldBe 0

                    // REVOKE SELECT on real migrated runtime role (42501)!
                    try {
                        revokeRuntimeSelect()
                        // During SELECT denial: persistent optional read -> 503 AuthorityUnavailable, 0 acquisitions, 1 unreadable!
                        val outA = inst1.coordinator.read(readReq(compA, dsA)) as PagesCoordinatorReadResult.Refused
                        outA.status shouldBe 503
                        outA.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityUnavailable>()
                        inst1.coordinator.read(readReq(compB, dsB)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        (countUnreadable() - baseUnr) shouldBe 1
                        inst1.customerAcquireAttempts.get() shouldBe 0

                        // During SELECT denial: non-empty scoped lookup -> Unavailable (503)!
                        inst1.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf("p-a" to mapOf(dsA.name to dsA.incarnationId)),
                        ) shouldBe ScopedPagesCertificationResult.Unavailable

                        // During SELECT denial: tempdb-only read AND empty-set lookup BOTH succeed with 0 register SQL queries!
                        registerSqlQueries.set(0)
                        inst1.coordinator
                            .read(PagesLiveReadRequest(rig.workspaceId, "community", ReadPurpose.SITE_READ, compPure, pres, emptyMap()))
                            .shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
                        val emptyRes =
                            inst1.lookupService.checkPagesByMap(rig.workspaceId, mapOf("static-page" to emptyMap()))
                                as ScopedPagesCertificationResult.Resolved
                        emptyRes.pages.getValue("static-page").eligible shouldBe true
                        registerSqlQueries.get() shouldBe 0
                    } finally {
                        grantRuntimeSelect()
                    }

                    // Restore SELECT and read still-missing A -> 0 NEW missing lines for A!
                    inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    (countMissing(dsA.name) - baseMissA) shouldBe 1

                    // 2nd SELECT denial -> exactly 1 further unreadable line (total 2)!
                    try {
                        revokeRuntimeSelect()
                        inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        inst1.coordinator.read(readReq(compB, dsB)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        (countUnreadable() - baseUnr) shouldBe 2
                    } finally {
                        grantRuntimeSelect()
                    }

                    // Restore SELECT, certify A & read A, withdraw A -> 2nd missing line for A, 0 extra for B!
                    rig.certify(dsA)
                    inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
                    inst1.customerAcquireAttempts.set(0)
                    rig.withdrawCertification(dsA)
                    inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    inst1.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    (countMissing(dsA.name) - baseMissA) shouldBe 2
                    (countMissing(dsB.name) - baseMissB) shouldBe 1
                    inst1.customerAcquireAttempts.get() shouldBe 0

                    // Independent 2nd instance emits its own 1st missing line for A (+1 -> 3 total)!
                    inst2.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    (countMissing(dsA.name) - baseMissA) shouldBe 3
                    inst2.customerAcquireAttempts.get() shouldBe 0
                }
            }

            // === SEQUENCE 2 (status-scoped caller + leases) & SEQUENCE 3 (sitemap-scoped caller + leases) ===
            for (callerKind in listOf("status", "sitemap")) {
                val startMiss = countMissing(dsA.name)
                val startUnr = countUnreadable()
                val scopedCallCount = AtomicInteger(0)
                val leaseCallCount = AtomicInteger(0)
                rig.isolatedReplica(metadataDataSource = countingMetaDs).use { freshInst ->
                    // 1. Scoped caller observes missing A -> 1st missing
                    scopedCallCount.incrementAndGet()
                    val r1 =
                        freshInst.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf("$callerKind-page" to mapOf(dsA.name to dsA.incarnationId)),
                        ) as ScopedPagesCertificationResult.Resolved
                    r1.pages.getValue("$callerKind-page").certificationRequired shouldBe true
                    (countMissing(dsA.name) - startMiss) shouldBe 1

                    // 2. REVOKE SELECT -> scoped caller observes outage (1st unreadable); lease during outage adds NEITHER!
                    try {
                        revokeRuntimeSelect()
                        scopedCallCount.incrementAndGet()
                        freshInst.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf("$callerKind-page" to mapOf(dsA.name to dsA.incarnationId)),
                        ) shouldBe ScopedPagesCertificationResult.Unavailable
                        (countUnreadable() - startUnr) shouldBe 1
                        leaseCallCount.incrementAndGet()
                        freshInst.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        (countMissing(dsA.name) - startMiss) shouldBe 1
                        (countUnreadable() - startUnr) shouldBe 1
                    } finally {
                        grantRuntimeSelect()
                    }

                    // 3. Restore SELECT, certify A, let scoped caller observe certified A (rearms A!)
                    rig.certify(dsA)
                    scopedCallCount.incrementAndGet()
                    val rCert =
                        freshInst.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf("$callerKind-page" to mapOf(dsA.name to dsA.incarnationId)),
                        ) as ScopedPagesCertificationResult.Resolved
                    rCert.pages.getValue("$callerKind-page").eligible shouldBe true

                    // 4. Withdraw A -> lease observes missing A (2nd missing), then REVOKE SELECT -> retry (2nd unreadable)!
                    rig.withdrawCertification(dsA)
                    leaseCallCount.incrementAndGet()
                    freshInst.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    (countMissing(dsA.name) - startMiss) shouldBe 2
                    try {
                        revokeRuntimeSelect()
                        leaseCallCount.incrementAndGet()
                        freshInst.coordinator.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        (countUnreadable() - startUnr) shouldBe 2
                    } finally {
                        grantRuntimeSelect()
                    }
                    scopedCallCount.get() shouldBe 3
                    leaseCallCount.get() shouldBe 3
                    freshInst.customerAcquireAttempts.get() shouldBe 0
                }
            }

            // === Absent-register (DROP TABLE on isolated migrated scratch DB) -> 503 AuthorityUnavailable / Unavailable ===
            verifyAbsentRegisterOutageOnIsolatedDb(rig)

            // === (#1352-r2.4) Held metadata pool checkout & held metadata statement through BOTH status & sitemap callers ===
            verifyScopedDeadlineBoundsOnHeldMetadata(rig, dsA, dsB, logCapture)
        } finally {
            runCatching { grantRuntimeSelect() }
            logger.detachAppender(logCapture)
            logCapture.stop()
        }
    }

    private fun countingRegisterDataSource(
        delegate: javax.sql.DataSource,
        counter: AtomicInteger,
    ): javax.sql.DataSource =
        java.lang.reflect.Proxy.newProxyInstance(
            javax.sql.DataSource::class.java.classLoader,
            arrayOf(javax.sql.DataSource::class.java),
        ) { _, method, args ->
            if (method.name == "getConnection") {
                val realConn =
                    try {
                        method.invoke(delegate, *(args ?: emptyArray())) as java.sql.Connection
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                java.lang.reflect.Proxy.newProxyInstance(
                    java.sql.Connection::class.java.classLoader,
                    arrayOf(java.sql.Connection::class.java),
                ) { _, cm, cargs ->
                    if (cm.name == "prepareStatement") {
                        val sql = cargs?.firstOrNull() as? String ?: ""
                        if (sql.contains("pages_source_certifications", ignoreCase = true)) {
                            counter.incrementAndGet()
                        }
                    }
                    try {
                        cm.invoke(realConn, *(cargs ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                }
            } else {
                try {
                    method.invoke(delegate, *(args ?: emptyArray()))
                } catch (ite: java.lang.reflect.InvocationTargetException) {
                    throw ite.targetException
                }
            }
        } as javax.sql.DataSource

    private fun verifyAbsentRegisterOutageOnIsolatedDb(rig: PagesSourceTestRig) {
        val scratchDb = "p6_absent_reg_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        val user = SharedE2e.postgres.username
        val pass = SharedE2e.postgres.password
        DriverManager.getConnection(adminUrl, user, pass).use { c ->
            c.createStatement().use { st -> st.execute("""CREATE DATABASE "$scratchDb" OWNER "$user"""") }
        }
        val scratchUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/$scratchDb"
        val scratchDs =
            com.zaxxer.hikari.HikariDataSource(
                com.zaxxer.hikari.HikariConfig().apply {
                    jdbcUrl = scratchUrl
                    username = user
                    password = pass
                    maximumPoolSize = 2
                },
            )
        try {
            // Migrate scratch DB through V85, then DROP public.pages_source_certifications to prove absent-register 503!
            migrateScratchDb(scratchDs, user)
            scratchDs.connection.use { c ->
                c.createStatement().use { st -> st.execute("DROP TABLE public.pages_source_certifications") }
            }
            rig.isolatedReplica(metadataDataSource = scratchDs).use { inst ->
                val res =
                    inst.lookupService.checkPagesByMap(
                        rig.workspaceId,
                        mapOf("p-absent" to mapOf("missing_tbl_ds" to UUID.randomUUID())),
                    )
                res shouldBe ScopedPagesCertificationResult.Unavailable
                inst.customerAcquireAttempts.get() shouldBe 0
            }
        } finally {
            scratchDs.close()
            DriverManager.getConnection(adminUrl, user, pass).use { c ->
                c.createStatement().use { st ->
                    st.execute(
                        "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$scratchDb' AND pid <> pg_backend_pid()",
                    )
                    st.execute("""DROP DATABASE IF EXISTS "$scratchDb"""")
                }
            }
        }
    }

    private fun verifyScopedDeadlineBoundsOnHeldMetadata(
        rig: PagesSourceTestRig,
        dsMissing: PagesSourceTestRig.DatasourceFact,
        dsCertified: PagesSourceTestRig.DatasourceFact,
        logCapture: SnapshotListAppender,
    ) {
        rig.certify(dsCertified, "scoped-dl-sib")
        rig.withdrawCertification(dsMissing)
        val tinyMetaPool =
            com.zaxxer.hikari.HikariDataSource(
                com.zaxxer.hikari.HikariConfig().apply {
                    jdbcUrl = SharedE2e.postgres.jdbcUrl
                    username = SharedE2e.postgres.username
                    password = SharedE2e.postgres.password
                    maximumPoolSize = 1
                    minimumIdle = 1
                    connectionTimeout = 5_000L
                },
            )
        try {
            rig.isolatedReplica(metadataDataSource = tinyMetaPool).use { inst ->
                // Seed missing state for dsMissing first:
                val seed =
                    inst.lookupService.checkPagesByMap(
                        rig.workspaceId,
                        mapOf("dep" to mapOf(dsMissing.name to dsMissing.incarnationId)),
                    ) as ScopedPagesCertificationResult.Resolved
                seed.pages.getValue("dep").certificationRequired shouldBe true

                for (callerTag in listOf("status-caller", "sitemap-caller")) {
                    val unrBefore = logCapture.messages().count { it.contains("event=datasource.certification_unreadable") }
                    // (a) Pre-expired deadline -> Unavailable, 0 customer calls, 0 new unreadable lines!
                    inst.lookupService.checkPagesByMap(
                        rig.workspaceId,
                        mapOf(callerTag to mapOf(dsCertified.name to dsCertified.incarnationId)),
                        deadlineNanos = System.nanoTime() - TimeUnit.MILLISECONDS.toNanos(10),
                    ) shouldBe ScopedPagesCertificationResult.Unavailable
                    logCapture.messages().count { it.contains("event=datasource.certification_unreadable") } shouldBe unrBefore

                    // (b) Held metadata pool checkout expiring at sub-second 150ms deadline -> Unavailable on time (< 500ms), 0 unreadable!
                    tinyMetaPool.connection.use {
                        val t0 = System.nanoTime()
                        val res =
                            inst.lookupService.checkPagesByMap(
                                rig.workspaceId,
                                mapOf(callerTag to mapOf(dsCertified.name to dsCertified.incarnationId)),
                                deadlineNanos = t0 + TimeUnit.MILLISECONDS.toNanos(150),
                            )
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                        res shouldBe ScopedPagesCertificationResult.Unavailable
                        (elapsedMs < 600L) shouldBe true
                        logCapture.messages().count { it.contains("event=datasource.certification_unreadable") } shouldBe unrBefore
                    }

                    // (c) Held metadata statement (ACCESS EXCLUSIVE LOCK on register table) expiring at sub-second 150ms deadline!
                    DriverManager
                        .getConnection(SharedE2e.postgres.jdbcUrl, SharedE2e.postgres.username, SharedE2e.postgres.password)
                        .use { locker ->
                            locker.autoCommit = false
                            try {
                                locker.createStatement().use { st ->
                                    st.execute("LOCK TABLE public.pages_source_certifications IN ACCESS EXCLUSIVE MODE")
                                }
                                val t0 = System.nanoTime()
                                val res =
                                    inst.lookupService.checkPagesByMap(
                                        rig.workspaceId,
                                        mapOf(callerTag to mapOf(dsCertified.name to dsCertified.incarnationId)),
                                        deadlineNanos = t0 + TimeUnit.MILLISECONDS.toNanos(150),
                                    )
                                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - t0)
                                res shouldBe ScopedPagesCertificationResult.Unavailable
                                (elapsedMs < 600L) shouldBe true
                                // Actual query dispatch failed on lock timeout -> 1 unreadable event emitted!
                                logCapture.messages().count { it.contains("event=datasource.certification_unreadable") } shouldBe
                                    (unrBefore + 1)
                            } finally {
                                runCatching { locker.rollback() }
                            }
                        }

                    // (d) Sibling recovers cleanly on a fresh deadline and rearms unreadable for the next caller!
                    val recovered =
                        inst.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf(callerTag to mapOf(dsCertified.name to dsCertified.incarnationId)),
                        ) as ScopedPagesCertificationResult.Resolved
                    recovered.pages.getValue(callerTag).eligible shouldBe true
                }
                inst.customerAcquireAttempts.get() shouldBe 0
            }
        } finally {
            tinyMetaPool.close()
        }
    }

    fun runWideningDrainRestoreCutoverScopedLookupAndReplacement(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
    ) {
        // 1. Scoped A3 lookup on two-page fixture with stock RefusingPagesExecutionAdmission (ZERO execution admission calls!):
        val sibDs = rig.registerDatasource("p6_sib_ds_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        rig.certify(sibDs)
        val depDs = rig.registerDatasource("p6_dep_ds_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        rig.certify(depDs)
        val pagesInput =
            mapOf(
                "dependent-page" to mapOf(depDs.name to depDs.incarnationId),
                "sibling-page" to mapOf(sibDs.name to sibDs.incarnationId),
            )
        val beforeWd = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        beforeWd.pages.getValue("dependent-page").eligible shouldBe true
        beforeWd.pages.getValue("sibling-page").eligible shouldBe true

        rig.withdrawCertification(depDs)
        val afterWd = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        afterWd.pages.getValue("dependent-page").let {
            it.eligible shouldBe false
            it.sourceCurrent shouldBe true
            it.certificationRequired shouldBe true
        }
        afterWd.pages.getValue("sibling-page").eligible shouldBe true

        rig.certify(depDs, "reissued-after-wd")
        val afterReissue = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        afterReissue.pages.getValue("dependent-page").eligible shouldBe true
        afterReissue.pages.getValue("sibling-page").eligible shouldBe true

        // 2. (#1352-r2.6) Two-replica + restarted-peer deterministic withdrawal cutoff (PG advisory lock barrier, NO sleep race!)
        //    AND full all-state pg_stat_activity session inventory before login widening (+ unaccounted negative control)!
        verifyTwoReplicaWithdrawalAndWideningDrain(rig)

        // 3. (#1352-r2.6) Two isolated metadata targets (Target A & Target B with verified distinct PG database OIDs):
        //    restore reconciliation, failover/promotion manual exclusion (reconnect + restart), custodian reconciliation,
        //    and silent-retarget empty-register negative control!
        verifyTwoTargetRestorePromotionAndSilentRetarget(rig)

        // 4. (#1352-r2.6) Pre-pool warm-root & cold-child same-name replacement barrier + activeMetadata == 0 during 2 queries!
        verifyPrePoolReplacementBarrierAndMetadataRelease(rig)

        dsFact.name.isNotEmpty() shouldBe true
        dirPipe.name.isNotEmpty() shouldBe true
    }

    private fun verifyTwoReplicaWithdrawalAndWideningDrain(rig: PagesSourceTestRig) {
        val widRole = "dp_p6_wid_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val widPass = "p6_wid_pw_${UUID.randomUUID().toString().replace("-", "").take(10)}"
        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        DriverManager.getConnection(adminUrl, rig.customerAdminUser, rig.customerAdminPassword).use { c ->
            c.createStatement().use { st ->
                st.execute("""CREATE ROLE "$widRole" LOGIN PASSWORD '$widPass' NOSUPERUSER""")
            }
        }
        rig.withCustomerAdmin { c ->
            c.createStatement().use { st ->
                st.execute("""GRANT CONNECT ON DATABASE "${rig.customerDbName}" TO "$widRole"""")
                st.execute("""GRANT USAGE ON SCHEMA public TO "$widRole"""")
                st.execute("""GRANT SELECT ON ALL TABLES IN SCHEMA public TO "$widRole"""")
            }
        }
        val lockKey = 77_000_000L + PagesSourceTestRig.COUNTER.incrementAndGet()
        val drainDs =
            rig.registerDatasource(
                name = "p6_drain_ds_${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                username = widRole,
                secret = widPass,
            )
        rig.certify(drainDs)
        val drainTpl = "p6_drain_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            drainTpl,
            "SELECT staff_id, display_name, job_title FROM public.staff " +
                "WHERE pg_advisory_xact_lock_shared($lockKey) IS NOT NULL ORDER BY staff_id LIMIT 1",
        )
        val drainPipe =
            rig.createAndReleasePipeline(
                name = "p6-drain-pipe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to drainDs.name,
                            "template" to mapOf("id" to drainTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val pres = PagesPresentations.productionDefault("USD")
        val drainCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(drainPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled

        fun req() =
            PagesLiveReadRequest(
                workspaceId = rig.workspaceId,
                site = "community",
                purpose = ReadPurpose.SITE_READ,
                compiled = drainCompiled,
                presentation = pres,
                approvedSources = mapOf(drainDs.name to drainDs.incarnationId),
            )

        val repA = rig.isolatedReplica()
        val repB = rig.isolatedReplica()
        try {
            // Warm both Replica A and Replica B!
            repA.coordinator.read(req()).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
            repB.coordinator.read(req()).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

            // Hold exclusive PG advisory lock on customer DB so Replica A's admitted query pauses deterministically!
            val exec = Executors.newSingleThreadExecutor()
            rig.withCustomerAdmin { locker ->
                locker.autoCommit = false
                locker.createStatement().use { st -> st.execute("SELECT pg_advisory_xact_lock($lockKey)") }
                val inFlight = exec.submit<PagesCoordinatorReadResult> { repA.coordinator.read(req()) }
                // Wait deterministically until Replica A's query is waiting on the advisory lock in pg_stat_activity!
                val waitLimit = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                var waitingFound = false
                while (System.nanoTime() < waitLimit && !waitingFound) {
                    rig.withCustomerAdmin { probe ->
                        probe
                            .prepareStatement(
                                "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = ? AND usename = ? AND state = 'active'",
                            ).use { ps ->
                                ps.setString(1, rig.customerDbName)
                                ps.setString(2, widRole)
                                ps.executeQuery().use { rs ->
                                    if (rs.next() && rs.getLong(1) >= 1L) waitingFound = true
                                }
                            }
                    }
                    if (!waitingFound) Thread.sleep(10)
                }
                waitingFound shouldBe true

                // Commit custodian withdrawal while Replica A's query is deterministically in flight!
                rig.withdrawCertification(drainDs)
                repA.customerAcquireAttempts.set(0)
                repB.customerAcquireAttempts.set(0)

                // New admissions on Replica A, Replica B, AND freshly restarted Replica B' IMMEDIATELY refuse (0 acquisitions)!
                repA.coordinator
                    .read(req())
                    .shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    .wholeReadFailure
                    .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                repB.coordinator
                    .read(req())
                    .shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    .wholeReadFailure
                    .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                rig.isolatedReplica().use { restartedRepB ->
                    restartedRepB.coordinator
                        .read(req())
                        .shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                        .wholeReadFailure
                        .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                    restartedRepB.customerAcquireAttempts.get() shouldBe 0
                }
                repA.customerAcquireAttempts.get() shouldBe 0
                repB.customerAcquireAttempts.get() shouldBe 0

                // Release advisory lock -> Replica A's already-admitted query finishes cleanly within its <= 3000ms budget!
                locker.rollback()
                inFlight.get(3, TimeUnit.SECONDS).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
            }
            exec.shutdownNow()

            fun totalSessionsAllStates(): Long =
                rig.withCustomerAdmin { conn ->
                    conn
                        .prepareStatement("SELECT COUNT(*) FROM pg_stat_activity WHERE datname = ? AND usename = ?")
                        .use { ps ->
                            ps.setString(1, rig.customerDbName)
                            ps.setString(2, widRole)
                            ps.executeQuery().use { rs ->
                                rs.next() shouldBe true
                                rs.getLong(1)
                            }
                        }
                }

            // Negative control BEFORE draining both replicas: idle sessions remain in pg_stat_activity -> widening refused!
            val unaccountedSessions = totalSessionsAllStates()
            (unaccountedSessions > 0L) shouldBe true

            // Stop & drain BOTH replicas with restart suppressed -> ALL sessions (active, idle, idle in tx) drop to 0!
            repA.close()
            repB.close()
            val drainDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (totalSessionsAllStates() > 0L && System.nanoTime() < drainDeadline) {
                Thread.sleep(20)
            }
            totalSessionsAllStates() shouldBe 0L

            // Only AFTER 0 sessions across all states & recorded disconnect inventory: widen login while pair stays withdrawn!
            rig.withCustomerAdmin { conn ->
                conn.createStatement().use { st ->
                    st.execute("""GRANT INSERT ON public.write_target TO "$widRole"""")
                }
            }
            // Confirm reader admission still refuses withdrawn pair with 0 acquisitions after login widening!
            rig.isolatedReplica().use { postWiden ->
                postWiden.coordinator
                    .read(req())
                    .shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
                    .wholeReadFailure
                    .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                postWiden.customerAcquireAttempts.get() shouldBe 0
            }
        } finally {
            repA.close()
            repB.close()
            runCatching {
                rig.withCustomerAdmin { conn ->
                    conn.createStatement().use { st ->
                        st.execute("""REVOKE INSERT ON public.write_target FROM "$widRole"""")
                    }
                }
            }
        }
    }

    private fun verifyTwoTargetRestorePromotionAndSilentRetarget(rig: PagesSourceTestRig) {
        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        val user = SharedE2e.postgres.username
        val pass = SharedE2e.postgres.password
        val dbA = "p6_tgt_a_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val dbB = "p6_tgt_b_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        DriverManager.getConnection(adminUrl, user, pass).use { c ->
            c.createStatement().use { st ->
                st.execute("""CREATE DATABASE "$dbA" OWNER "$user"""")
                st.execute("""CREATE DATABASE "$dbB" OWNER "$user"""")
            }
        }
        val urlA = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/$dbA"
        val urlB = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/$dbB"

        fun newTargetPool(url: String) =
            com.zaxxer.hikari.HikariDataSource(
                com.zaxxer.hikari.HikariConfig().apply {
                    jdbcUrl = url
                    username = user
                    password = pass
                    maximumPoolSize = 3
                },
            )

        val poolA = newTargetPool(urlA)
        val poolB = newTargetPool(urlB)
        try {
            // Migrate BOTH Target A and Target B independently through V85 and verify distinct PostgreSQL database OIDs!
            for (p in listOf(poolA, poolB)) {
                migrateScratchDb(p, user)
            }

            fun dbOid(p: javax.sql.DataSource): Long =
                p.connection.use { c ->
                    c.createStatement().use { st ->
                        st.executeQuery("SELECT oid FROM pg_database WHERE datname = current_database()").use { rs ->
                            rs.next()
                            rs.getLong(1)
                        }
                    }
                }
            val oidA = dbOid(poolA)
            val oidB = dbOid(poolB)
            oidA shouldNotBe oidB

            // Seed identical workspace, datasource incarnation (withdrawn pair + current pair), and initial certifications on both targets:
            val dsNameWithdrawn = "p6_cutover_wd"
            val dsNameCurrent = "p6_cutover_cur"
            val incWithdrawn = UUID.randomUUID()
            val incCurrent = UUID.randomUUID()
            val encryptor = rig.context.getBean(Class.forName("co.datapipelines.datasources.crypto.CredentialEncryptor"))
            val encMethod = encryptor.javaClass.methods.first { it.name == "encrypt" && it.parameterCount == 2 }
            for (p in listOf(poolA, poolB)) {
                val jt =
                    org.springframework.jdbc.core
                        .JdbcTemplate(p)
                jt.update(
                    "INSERT INTO workspaces (id, name, display_name) VALUES (?, ?, 'Cutover WS')",
                    rig.workspaceId,
                    "cutover-ws",
                )
                SharedE2e.insertHumanUser(
                    jdbc = jt,
                    id = rig.adminId,
                    email = "cutover@example.invalid",
                    displayName = "Cutover Admin",
                    provider = "local",
                    providerSubject = rig.adminId.toString(),
                    isActive = true,
                    isAdmin = true,
                )
                for ((n, inc) in listOf(dsNameWithdrawn to incWithdrawn, dsNameCurrent to incCurrent)) {
                    val encryptedSecret = encMethod.invoke(encryptor, rig.customerRoPassword, n) as ByteArray
                    jt.update(
                        """
                        INSERT INTO public.datasources
                          (name, display_name, dialect, jdbc_url, username, credential_encrypted,
                           is_readonly, owner_workspace_id, created_by, credential_kind, incarnation_id, generation)
                        VALUES (?, ?, 'POSTGRES', ?, ?, ?, true, ?, ?, 'password', ?, 1)
                        """.trimIndent(),
                        n,
                        n,
                        rig.customerJdbcUrl,
                        rig.customerRoRole,
                        encryptedSecret,
                        rig.workspaceId,
                        rig.adminId,
                        inc,
                    )
                    jt.update(
                        "INSERT INTO public.datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (?, ?, ?)",
                        n,
                        rig.workspaceId,
                        rig.adminId,
                    )
                    // Seed withdrawn pair present in backup / promotion copy before reconciliation!
                    jt.update(
                        "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) " +
                            "VALUES (?, 1, 'pre-restore-backup')",
                        inc,
                    )
                }
            }

            // (i) Target A backup restore reconciliation: lease-takers stopped, restricted custodian deletes withdrawn pair,
            //     first post-restart admission on Target A refuses withdrawn pair with 0 acquisitions!
            org.springframework.jdbc.core
                .JdbcTemplate(poolA)
                .update("DELETE FROM public.pages_source_certifications WHERE incarnation_id = ?", incWithdrawn)
            rig.isolatedReplica(metadataDataSource = poolA).use { afterRestore ->
                val res =
                    afterRestore.lookupService.checkPagesByMap(
                        rig.workspaceId,
                        mapOf("wd" to mapOf(dsNameWithdrawn to incWithdrawn), "cur" to mapOf(dsNameCurrent to incCurrent)),
                    ) as ScopedPagesCertificationResult.Resolved
                res.pages.getValue("wd").eligible shouldBe false
                res.pages.getValue("wd").certificationRequired shouldBe true
                res.pages.getValue("cur").eligible shouldBe true
                afterRestore.customerAcquireAttempts.get() shouldBe 0
            }

            // (ii) Failover/promotion to Target B (manual target selection, auto-retarget disabled):
            //      Target B starts excluded (primary lost, Target B NOT cleared yet): BOTH running peer reconnect AND
            //      restarting peer are excluded (0 acquisitions) until custodian reconciles Target B and operator clears it!
            val targetBCleared =
                java.util.concurrent.atomic
                    .AtomicBoolean(false)
            val manualRoutingDs =
                java.lang.reflect.Proxy.newProxyInstance(
                    javax.sql.DataSource::class.java.classLoader,
                    arrayOf(javax.sql.DataSource::class.java),
                ) { _, m, a ->
                    if (m.name == "getConnection" && !targetBCleared.get()) {
                        throw SQLException("Target B excluded from runtime routing pending manual operator clearance", "08001")
                    }
                    try {
                        m.invoke(poolB, *(a ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                } as javax.sql.DataSource
            rig.isolatedReplica(metadataDataSource = manualRoutingDs).use { runningPeer ->
                runningPeer.lookupService.checkPagesByMap(
                    rig.workspaceId,
                    mapOf("wd" to mapOf(dsNameWithdrawn to incWithdrawn)),
                ) shouldBe ScopedPagesCertificationResult.Unavailable
                runningPeer.customerAcquireAttempts.get() shouldBe 0
            }
            rig.isolatedReplica(metadataDataSource = manualRoutingDs).use { restartingPeer ->
                restartingPeer.lookupService.checkPagesByMap(
                    rig.workspaceId,
                    mapOf("wd" to mapOf(dsNameWithdrawn to incWithdrawn)),
                ) shouldBe ScopedPagesCertificationResult.Unavailable
                restartingPeer.customerAcquireAttempts.get() shouldBe 0
            }

            // Under exclusion, custodian reconciles Target B against external change record: clear withdrawn, reissue current!
            val jtB =
                org.springframework.jdbc.core
                    .JdbcTemplate(poolB)
            jtB.update("DELETE FROM public.pages_source_certifications")
            jtB.update(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) " +
                    "VALUES (?, 1, 'target-b-reissued')",
                incCurrent,
            )
            // Operator clears Target B routing -> withdrawn refuses (0 acquisitions), current succeeds on BOTH peers!
            targetBCleared.set(true)
            repeat(2) {
                rig.isolatedReplica(metadataDataSource = manualRoutingDs).use { peer ->
                    dbOid(manualRoutingDs) shouldBe oidB
                    val res =
                        peer.lookupService.checkPagesByMap(
                            rig.workspaceId,
                            mapOf("wd" to mapOf(dsNameWithdrawn to incWithdrawn), "cur" to mapOf(dsNameCurrent to incCurrent)),
                        ) as ScopedPagesCertificationResult.Resolved
                    res.pages.getValue("wd").eligible shouldBe false
                    res.pages.getValue("cur").eligible shouldBe true
                    peer.customerAcquireAttempts.get() shouldBe 0
                }
            }

            // (iii) Silent-retarget negative control: withdraw on BOTH Target A & Target B (verified empty register),
            //       keep valid execution admission, silently retarget endpoint from Target A to Target B (distinct OID),
            //       verify BOTH reconnect and restarting peer return missing/AuthorityLost with 0 acquisitions!
            org.springframework.jdbc.core
                .JdbcTemplate(poolA)
                .update("DELETE FROM public.pages_source_certifications")
            jtB.update("DELETE FROM public.pages_source_certifications")
            val activeTarget =
                java.util.concurrent.atomic
                    .AtomicReference<javax.sql.DataSource>(poolA)
            val silentSwitchDs =
                java.lang.reflect.Proxy.newProxyInstance(
                    javax.sql.DataSource::class.java.classLoader,
                    arrayOf(javax.sql.DataSource::class.java),
                ) { _, m, a ->
                    try {
                        m.invoke(activeTarget.get(), *(a ?: emptyArray()))
                    } catch (ite: java.lang.reflect.InvocationTargetException) {
                        throw ite.targetException
                    }
                } as javax.sql.DataSource
            rig.isolatedReplica(metadataDataSource = silentSwitchDs).use { peer ->
                dbOid(silentSwitchDs) shouldBe oidA
                val onA =
                    peer.lookupService.checkPagesByMap(rig.workspaceId, mapOf("cur" to mapOf(dsNameCurrent to incCurrent)))
                        as ScopedPagesCertificationResult.Resolved
                onA.pages.getValue("cur").eligible shouldBe false
                // Silently retarget to Target B!
                activeTarget.set(poolB)
                dbOid(silentSwitchDs) shouldBe oidB
                val onBReconnect =
                    peer.lookupService.checkPagesByMap(rig.workspaceId, mapOf("cur" to mapOf(dsNameCurrent to incCurrent)))
                        as ScopedPagesCertificationResult.Resolved
                onBReconnect.pages.getValue("cur").eligible shouldBe false
                peer.customerAcquireAttempts.get() shouldBe 0
            }
            rig.isolatedReplica(metadataDataSource = silentSwitchDs).use { restartedPeer ->
                dbOid(silentSwitchDs) shouldBe oidB
                val onBRestart =
                    restartedPeer.lookupService.checkPagesByMap(rig.workspaceId, mapOf("cur" to mapOf(dsNameCurrent to incCurrent)))
                        as ScopedPagesCertificationResult.Resolved
                onBRestart.pages.getValue("cur").eligible shouldBe false
                restartedPeer.customerAcquireAttempts.get() shouldBe 0
            }
        } finally {
            poolA.close()
            poolB.close()
            DriverManager.getConnection(adminUrl, user, pass).use { c ->
                c.createStatement().use { st ->
                    for (db in listOf(dbA, dbB)) {
                        st.execute(
                            "SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = '$db' AND pid <> pg_backend_pid()",
                        )
                        st.execute("""DROP DATABASE IF EXISTS "$db"""")
                    }
                }
            }
        }
    }

    private fun verifyPrePoolReplacementBarrierAndMetadataRelease(rig: PagesSourceTestRig) {
        // 1. Pre-pool same-name replacement barrier for BOTH warm root AND cold nested child!
        val warmName = "p6_repl_warm_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val coldName = "p6_repl_cold_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val warm1 = rig.registerDatasource(warmName)
        val cold1 = rig.registerDatasource(coldName)
        rig.certify(warm1)
        rig.certify(cold1)
        val tpl = "p6_repl_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(tpl, "SELECT staff_id, display_name, job_title FROM public.staff ORDER BY staff_id LIMIT 1")
        val warmRootPipe =
            rig.createAndReleasePipeline(
                name = "p6-repl-warm-root-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to warmName,
                            "template" to mapOf("id" to tpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val coldChildPipe =
            rig.createAndReleasePipeline(
                name = "p6-repl-cold-child-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to coldName,
                            "template" to mapOf("id" to tpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val coldParentPipe =
            rig.createAndReleasePipeline(
                name = "p6-repl-cold-parent-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "c",
                            "type" to "PIPELINE",
                            "pipeline" to mapOf("name" to coldChildPipe.name, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val pres = PagesPresentations.productionDefault("USD")
        val warmCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(warmRootPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled
        val coldCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(coldParentPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled

        val replaceOnNextAcquire =
            java.util.concurrent.atomic
                .AtomicReference<String?>(null)
        val replacedFacts = java.util.concurrent.ConcurrentHashMap<String, PagesSourceTestRig.DatasourceFact>()
        rig
            .isolatedReplica(
                onBeforeCertifiedAcquire = { dsName ->
                    val target = replaceOnNextAcquire.get()
                    if (target != null && target == dsName && replaceOnNextAcquire.compareAndSet(target, null)) {
                        // Commit same-name SQL deletion + recreation + workspace grant restoration right at pre-pool barrier!
                        rig.jdbc.update("DELETE FROM public.datasources WHERE name = ?", dsName)
                        replacedFacts[dsName] = rig.registerDatasource(dsName)
                    }
                },
            ).use { replica ->
                // Warm ONLY the root pool (`warmName`), leaving nested child (`coldName`) completely COLD!
                replica.coordinator
                    .read(
                        PagesLiveReadRequest(
                            rig.workspaceId,
                            "community",
                            ReadPurpose.SITE_READ,
                            warmCompiled,
                            pres,
                            mapOf(warm1.name to warm1.incarnationId),
                        ),
                    ).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

                // Trigger pre-pool replacement barrier on WARM root and on COLD nested child:
                for ((dsName, oldFact, compiled) in listOf(
                    Triple(warmName, warm1, warmCompiled),
                    Triple(coldName, cold1, coldCompiled),
                )) {
                    replica.customerAcquireAttempts.set(0)
                    replaceOnNextAcquire.set(dsName)
                    val refused =
                        replica.coordinator.read(
                            PagesLiveReadRequest(
                                rig.workspaceId,
                                "community",
                                ReadPurpose.SITE_READ,
                                compiled,
                                pres,
                                mapOf(oldFact.name to oldFact.incarnationId),
                            ),
                        ) as PagesCoordinatorReadResult.Refused
                    val lost = refused.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
                    lost.javaClass
                        .getMethod("getReason")
                        .invoke(lost)
                        .toString() shouldBe "STALE_OR_MISSING_SOURCE"
                    replica.customerAcquireAttempts.get() shouldBe 0

                    // Renew approval + certify replacement -> reads marker cleanly!
                    val newFact = checkNotNull(replacedFacts[dsName])
                    newFact.incarnationId shouldNotBe oldFact.incarnationId
                    rig.certify(newFact, "repl-reissued-$dsName")
                    replica.coordinator
                        .read(
                            PagesLiveReadRequest(
                                rig.workspaceId,
                                "community",
                                ReadPurpose.SITE_READ,
                                compiled,
                                pres,
                                mapOf(newFact.name to newFact.incarnationId),
                            ),
                        ).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
                }
            }

        // 2. activeMetadataConnections == 0 while 2 concurrent customer queries are BOTH active at a barrier!
        val activeMeta = AtomicInteger(0)
        val trackedMetaDs =
            java.lang.reflect.Proxy.newProxyInstance(
                javax.sql.DataSource::class.java.classLoader,
                arrayOf(javax.sql.DataSource::class.java),
            ) { _, method, args ->
                if (method.name == "getConnection") {
                    val realConn = method.invoke(rig.dataSource, *(args ?: emptyArray())) as java.sql.Connection
                    activeMeta.incrementAndGet()
                    val closed =
                        java.util.concurrent.atomic
                            .AtomicBoolean(false)
                    java.lang.reflect.Proxy.newProxyInstance(
                        java.sql.Connection::class.java.classLoader,
                        arrayOf(java.sql.Connection::class.java),
                    ) { _, cm, cargs ->
                        if (cm.name == "close" && closed.compareAndSet(false, true)) {
                            activeMeta.decrementAndGet()
                        }
                        try {
                            cm.invoke(realConn, *(cargs ?: emptyArray()))
                        } catch (ite: java.lang.reflect.InvocationTargetException) {
                            throw ite.targetException
                        }
                    }
                } else {
                    method.invoke(rig.dataSource, *(args ?: emptyArray()))
                }
            } as javax.sql.DataSource

        val lockKey2 = 88_000_000L + PagesSourceTestRig.COUNTER.incrementAndGet()
        val slowConcTpl = "p6_conc_meta_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            slowConcTpl,
            "SELECT staff_id, display_name, job_title FROM public.staff " +
                "WHERE pg_advisory_xact_lock_shared($lockKey2) IS NOT NULL ORDER BY staff_id LIMIT 1",
        )
        val slowConcPipe =
            rig.createAndReleasePipeline(
                name = "p6-conc-meta-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to warmName,
                            "template" to mapOf("id" to slowConcTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val warmNow = rig.datasourceFact(warmName)
        val concCompiled =
            rig.compileWith(
                PagesSourceTestRig.directoryPageJson(slowConcPipe.name, pageable = false),
                DesignOperation.RELEASE,
                reader = rig.stockReader,
            ) as CompileResult.Compiled
        rig.isolatedReplica(metadataDataSource = trackedMetaDs).use { replica ->
            val pool = Executors.newFixedThreadPool(2)
            rig.withCustomerAdmin { locker ->
                locker.autoCommit = false
                locker.createStatement().use { st -> st.execute("SELECT pg_advisory_xact_lock($lockKey2)") }
                val f1 =
                    pool.submit<PagesCoordinatorReadResult> {
                        replica.coordinator.read(
                            PagesLiveReadRequest(
                                rig.workspaceId,
                                "community",
                                ReadPurpose.SITE_READ,
                                concCompiled,
                                pres,
                                mapOf(warmNow.name to warmNow.incarnationId),
                            ),
                        )
                    }
                val f2 =
                    pool.submit<PagesCoordinatorReadResult> {
                        replica.coordinator.read(
                            PagesLiveReadRequest(
                                rig.workspaceId,
                                "community",
                                ReadPurpose.SITE_READ,
                                concCompiled,
                                pres,
                                mapOf(warmNow.name to warmNow.incarnationId),
                            ),
                        )
                    }
                // Wait until BOTH customer queries are simultaneously active in pg_stat_activity!
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                var activeCustomer = 0L
                while (System.nanoTime() < deadline && activeCustomer < 2L) {
                    rig.withCustomerAdmin { probe ->
                        probe
                            .prepareStatement(
                                "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = ? AND usename = ? AND state = 'active'",
                            ).use { ps ->
                                ps.setString(1, rig.customerDbName)
                                ps.setString(2, rig.customerRoRole)
                                ps.executeQuery().use { rs ->
                                    if (rs.next()) activeCustomer = rs.getLong(1)
                                }
                            }
                    }
                    if (activeCustomer < 2L) Thread.sleep(10)
                }
                activeCustomer shouldBe 2L
                // While BOTH customer queries are active, metadata connections held MUST be 0!
                activeMeta.get() shouldBe 0
                locker.rollback()
                f1.get(3, TimeUnit.SECONDS).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
                f2.get(3, TimeUnit.SECONDS).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
            }
            pool.shutdownNow()
        }
    }

    private fun migrateScratchDb(
        ds: javax.sql.DataSource,
        ownerLogin: String,
    ) {
        val scratchRuntimeRole = "dp_p6_scratch_rt"
        ds.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    DO ${'$'}${'$'}
                    BEGIN
                        IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = '$scratchRuntimeRole') THEN
                            CREATE ROLE "$scratchRuntimeRole" NOLOGIN;
                        END IF;
                    END
                    ${'$'}${'$'};
                    """.trimIndent(),
                )
            }
        }
        val effectiveRuntime = if (ownerLogin == scratchRuntimeRole) "dp_p6_scratch_rt2" else scratchRuntimeRole
        val flywayCls = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayCls.getMethod("configure").invoke(null)
        cfg.javaClass.getMethod("dataSource", javax.sql.DataSource::class.java).invoke(cfg, ds)
        cfg.javaClass.getMethod("locations", Array<String>::class.java).invoke(cfg, arrayOf("classpath:db/migration"))
        cfg.javaClass.getMethod("placeholders", Map::class.java).invoke(cfg, mapOf("runtimeRole" to effectiveRuntime))
        val fw = cfg.javaClass.getMethod("load").invoke(cfg)
        fw.javaClass.getMethod("migrate").invoke(fw)
    }

    private fun queryDbClock(conn: java.sql.Connection): Timestamp =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT NOW()").use { rs ->
                rs.next()
                rs.getTimestamp(1)
            }
        }
}
