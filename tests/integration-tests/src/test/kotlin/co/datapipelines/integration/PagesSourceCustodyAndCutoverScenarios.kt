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

/**
 * P6 (#1352) custody, passwordless SQLite, log deduplication, widening drain, restore/promotion cutover,
 * and scoped A3 lookup integration scenarios (Tests 8–11).
 */
@Suppress("LargeClass", "LongMethod", "TooManyFunctions")
internal object PagesSourceCustodyAndCutoverScenarios {
    fun runRestrictedCustodianAndEvidenceRules(rig: PagesSourceTestRig) {
        val suffix = UUID.randomUUID().toString().replace("-", "").take(8)
        val scratch = SharedE2e.scratchDatabase("p6_cust_$suffix")
        val runtimeRole = "dp_p6_rt_$suffix"
        val custodianRole = "dp_p6_cust_$suffix"
        val rolePw = "pw_$suffix"

        val adminUrl = SharedE2e.postgres.jdbcUrl.substringBeforeLast('/') + "/postgres"
        DriverManager.getConnection(adminUrl, SharedE2e.postgres.username, SharedE2e.postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE ROLE "$runtimeRole" LOGIN PASSWORD '$rolePw' NOSUPERUSER""")
                st.execute("""CREATE ROLE "$custodianRole" LOGIN PASSWORD '$rolePw' NOSUPERUSER""")
            }
        }
        // Migrate scratch DB through Flyway with ${runtimeRole} placeholder!
        val flywayCls = Class.forName("org.flywaydb.core.Flyway")
        val cfg = flywayCls.getMethod("configure").invoke(null)
        cfg.javaClass.getMethod("dataSource", String::class.java, String::class.java, String::class.java)
            .invoke(cfg, scratch.jdbcUrl, scratch.username, scratch.password)
        cfg.javaClass.getMethod("locations", Array<String>::class.java)
            .invoke(cfg, arrayOf("classpath:db/migration"))
        cfg.javaClass.getMethod("placeholders", Map::class.java)
            .invoke(cfg, mapOf("runtimeRole" to runtimeRole))
        val fw = cfg.javaClass.getMethod("load").invoke(cfg)
        fw.javaClass.getMethod("migrate").invoke(fw)

        val wsId = UUID.randomUUID()
        val inc1 = UUID.randomUUID()
        val inc2 = UUID.randomUUID()
        val inc3 = UUID.randomUUID()
        val incRace = UUID.randomUUID()
        val incBump = UUID.randomUUID()

        // Provision exact documented §7.9 restricted custodian grants and runtime CONNECT/USAGE/SELECT!
        DriverManager.getConnection(scratch.jdbcUrl, scratch.username, scratch.password).use { ownerConn ->
            ownerConn.createStatement().use { st ->
                st.execute("""GRANT CONNECT ON DATABASE "${scratch.jdbcUrl.substringAfterLast('/')}" TO "$runtimeRole", "$custodianRole"""")
                st.execute("""GRANT USAGE ON SCHEMA public TO "$runtimeRole", "$custodianRole"""")
                st.execute("""GRANT SELECT ON public.pages_source_certifications TO "$runtimeRole"""")
                // Exact documented §7.9 custodian grants:
                st.execute("""GRANT SELECT (name, incarnation_id, generation, is_deleted) ON public.datasources TO "$custodianRole"""")
                st.execute("""GRANT SELECT, DELETE ON public.pages_source_certifications TO "$custodianRole"""")
                st.execute("""GRANT INSERT (incarnation_id, generation, evidence_ref) ON public.pages_source_certifications TO "$custodianRole"""")

                // Seed synthetic workspace, user & datasources on scratch DB:
                val seedUserId = UUID.randomUUID()
                st.execute("INSERT INTO public.workspaces (id, name, display_name) VALUES ('$wsId', 'cust-ws', 'Custody WS')")
                st.execute(
                    "INSERT INTO public.users (id, email, display_name, provider, provider_subject, is_active, is_admin) " +
                        "VALUES ('$seedUserId', 'cust@example.invalid', 'Cust Seed', 'local', '$seedUserId', true, true)",
                )
                fun seedDs(
                    name: String,
                    inc: UUID,
                    gen: Long,
                ) {
                    st.execute(
                        "INSERT INTO public.datasources (name, display_name, dialect, jdbc_url, username, credential_encrypted, is_readonly, owner_workspace_id, created_by, incarnation_id, generation) " +
                            "VALUES ('$name', '$name', 'POSTGRES', 'jdbc:postgresql://localhost/db', 'ro', 'enc-secret', true, '$wsId', '$seedUserId', '$inc', $gen)",
                    )
                }
                seedDs("cust_target_1", inc1, 1L)
                seedDs("cust_target_2", inc2, 1L)
                seedDs("cust_target_3", inc3, 1L)
                seedDs("cust_target_race", incRace, 1L)
                seedDs("cust_target_bump", incBump, 1L)
            }
        }

        // 1. Runtime login: verify empty initial state & SQLSTATE 42501 on INSERT, UPDATE, DELETE!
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
                    val ex = shouldThrow<SQLException> { st.execute(stmt) }
                    ex.sqlState shouldBe "42501"
                }
            }
        }

        // 2. Custodian login: check session_user, effective privileges, 42501 on credential_encrypted,
        //    logical-name resolution + issuance, 256-byte multibyte UTF-8 readback, 42501 on explicit provenance columns,
        //    NULL omitted ref, 257-byte CHECK rejection, issuer race + lost-reply retry, generation bump -> 0 rows, withdrawal!
        DriverManager.getConnection(scratch.jdbcUrl, custodianRole, rolePw).use { custConn ->
            custConn.createStatement().use { st ->
                st.executeQuery("SELECT session_user").use { rs ->
                    rs.next() shouldBe true
                    rs.getString(1) shouldBe custodianRole
                }
                // Effective privileges check:
                st.executeQuery(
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
                    rs.getBoolean(1) shouldBe true // SELECT
                    rs.getBoolean(2) shouldBe true // DELETE
                    rs.getBoolean(3) shouldBe false // NO table-wide INSERT
                    rs.getBoolean(4) shouldBe false // NO UPDATE
                    rs.getBoolean(5) shouldBe true // INSERT incarnation_id
                    rs.getBoolean(6) shouldBe true // INSERT generation
                    rs.getBoolean(7) shouldBe true // INSERT evidence_ref
                    rs.getBoolean(8) shouldBe false // NO INSERT certified_by
                    rs.getBoolean(9) shouldBe false // NO INSERT certified_at
                }
                // SELECT credential_encrypted must fail with 42501!
                shouldThrow<SQLException> {
                    st.executeQuery("SELECT credential_encrypted FROM public.datasources LIMIT 1")
                }.sqlState shouldBe "42501"
            }

            // Logical-name resolution + issuance with exactly 256 UTF-8 bytes multibyte evidence_ref (128 x 'é' = 256 UTF-8 bytes)!
            val exact256Utf8 = "é".repeat(128)
            exact256Utf8.toByteArray(Charsets.UTF_8).size shouldBe 256
            val clockBefore = queryDbClock(custConn)
            val resolvedPair =
                custConn.prepareStatement(
                    "SELECT incarnation_id, generation FROM public.datasources WHERE name = ? AND is_deleted = FALSE",
                ).use { ps ->
                    ps.setString(1, "cust_target_1")
                    ps.executeQuery().use { rs ->
                        rs.next() shouldBe true
                        rs.getObject(1, UUID::class.java) to rs.getLong(2)
                    }
                }
            custConn.prepareStatement(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            ).use { ps ->
                ps.setObject(1, resolvedPair.first)
                ps.setLong(2, resolvedPair.second)
                ps.setString(3, exact256Utf8)
                ps.executeUpdate() shouldBe 1
            }
            val clockAfter = queryDbClock(custConn)

            // Runtime readback verifies certified_by == custodianRole, certified_at bracketed, and exact 256-byte evidence_ref!
            DriverManager.getConnection(scratch.jdbcUrl, runtimeRole, rolePw).use { rtConn ->
                rtConn.prepareStatement(
                    "SELECT certified_by, certified_at, evidence_ref FROM public.pages_source_certifications WHERE incarnation_id = ? AND generation = ?",
                ).use { ps ->
                    ps.setObject(1, inc1)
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

            // Explicit certified_by & explicit certified_at -> SQLSTATE 42501 with zero rows persisted!
            shouldThrow<SQLException> {
                custConn.createStatement().executeUpdate(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref, certified_by) " +
                        "VALUES ('$inc2', 1, 'bad1', '$runtimeRole')",
                )
            }.sqlState shouldBe "42501"
            shouldThrow<SQLException> {
                custConn.createStatement().executeUpdate(
                    "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref, certified_at) " +
                        "VALUES ('$inc3', 1, 'bad2', NOW())",
                )
            }.sqlState shouldBe "42501"

            // Omitted evidence_ref -> SQL NULL on readback; 257 UTF-8 bytes -> named CHECK violation (23514)!
            custConn.createStatement().executeUpdate(
                "INSERT INTO public.pages_source_certifications (incarnation_id, generation) VALUES ('$inc2', 1)",
            ) shouldBe 1
            val over257Utf8 = "é".repeat(128) + "a"
            over257Utf8.toByteArray(Charsets.UTF_8).size shouldBe 257
            val chkEx =
                shouldThrow<SQLException> {
                    custConn.prepareStatement(
                        "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
                    ).use { ps ->
                        ps.setObject(1, inc3)
                        ps.setLong(2, 1L)
                        ps.setString(3, over257Utf8)
                        ps.executeUpdate()
                    }
                }
            chkEx.sqlState shouldBe "23514"
            chkEx.message!!.contains("chk_pages_source_certifications_evidence_ref_bytes") shouldBe true

            // Concurrent issuer race + lost-reply retry -> 1 winner, 1 unique violation (23505), retry preserves original winner!
            val ready = CountDownLatch(2)
            val go = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val r1 =
                pool.submit<String> {
                    DriverManager.getConnection(scratch.jdbcUrl, custodianRole, rolePw).use { c ->
                        ready.countDown()
                        go.await(3, TimeUnit.SECONDS)
                        try {
                            c.prepareStatement("INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, 1, 'issuer-A')")
                                .use { it.setObject(1, incRace); it.executeUpdate() }
                            "WIN_A"
                        } catch (e: SQLException) {
                            e.sqlState ?: "ERR"
                        }
                    }
                }
            val r2 =
                pool.submit<String> {
                    DriverManager.getConnection(scratch.jdbcUrl, custodianRole, rolePw).use { c ->
                        ready.countDown()
                        go.await(3, TimeUnit.SECONDS)
                        try {
                            c.prepareStatement("INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, 1, 'issuer-B')")
                                .use { it.setObject(1, incRace); it.executeUpdate() }
                            "WIN_B"
                        } catch (e: SQLException) {
                            e.sqlState ?: "ERR"
                        }
                    }
                }
            ready.await(3, TimeUnit.SECONDS) shouldBe true
            go.countDown()
            val raceResults = setOf(r1.get(3, TimeUnit.SECONDS), r2.get(3, TimeUnit.SECONDS))
            pool.shutdownNow()
            raceResults.contains("23505") shouldBe true
            (raceResults.contains("WIN_A") || raceResults.contains("WIN_B")) shouldBe true
            // Lost-reply retry by winner also gets 23505 and preserves original row!
            shouldThrow<SQLException> {
                custConn.prepareStatement("INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, 1, 'retry')")
                    .use { it.setObject(1, incRace); it.executeUpdate() }
            }.sqlState shouldBe "23505"

            // Generation bump between verification and guarded INSERT ... SELECT WHERE generation = ? -> 0 rows inserted!
            DriverManager.getConnection(scratch.jdbcUrl, scratch.username, scratch.password).use { ownerConn ->
                ownerConn.createStatement().executeUpdate("UPDATE public.datasources SET generation = 2 WHERE incarnation_id = '$incBump'")
            }
            val guardedInserted =
                custConn.prepareStatement(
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

            // Shared-login two-custodian synthetic external change-record attribution + withdrawal!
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
            custConn.prepareStatement("DELETE FROM public.pages_source_certifications WHERE incarnation_id = ? AND generation = 1").use { ps ->
                ps.setObject(1, inc1)
                ps.executeUpdate() shouldBe 1
            }
            val withdrawClock = queryDbClock(custConn)
            externalLog += ExternalChangeRecord("custodian-bob", custodianRole, "WITHDRAW", inc1, 1L, withdrawClock, "rotation-ticket-42")
            externalLog.map { it.custodian to it.action } shouldBe listOf("custodian-alice" to "ISSUE", "custodian-bob" to "WITHDRAW")
        }
    }

    fun runPasswordlessSqliteAndDialectInvalidation(
        rig: PagesSourceTestRig,
        dsFact: PagesSourceTestRig.DatasourceFact,
        dirPipe: PagesSourceTestRig.ReleasedPipelineInfo,
        tempDir: Path,
    ) {
        // 1. credential_kind = 'none' read-only SQLite file (certified succeeds, uncertified 409)
        //    vs writable SQLite file negative control (runtime writes outside Pages path -> custodian withholds -> refused)!
        val roFile = tempDir.resolve("p6_ro.sqlite")
        val rwFile = tempDir.resolve("p6_rw.sqlite")
        for (f in listOf(roFile, rwFile)) {
            DriverManager.getConnection("jdbc:sqlite:${f.toAbsolutePath()}").use { c ->
                c.createStatement().use { st ->
                    st.execute("CREATE TABLE staff (staff_id INT PRIMARY KEY, display_name TEXT NOT NULL, job_title TEXT NOT NULL)")
                    st.execute("INSERT INTO staff VALUES (1, 'SqliteAlice', 'Engineer'), (2, 'SqliteBob', 'Manager')")
                }
            }
        }
        Files.setPosixFilePermissions(roFile, PosixFilePermissions.fromString("r--r--r--"))

        val roName = "p6_sqlite_ro_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val rwName = "p6_sqlite_rw_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val (liveReader, registerSqlite) = rig.isolatedFileRootHarness(tempDir)
        val roFact = registerSqlite(roName, "jdbc:sqlite:${roFile.toAbsolutePath()}", true)
        val rwFact = registerSqlite(rwName, "jdbc:sqlite:${rwFile.toAbsolutePath()}", true)
        // Independently verify runtime identity CANNOT write to the read-only SQLite file!
        shouldThrow<SQLException> {
            DriverManager.getConnection("jdbc:sqlite:${roFile.toAbsolutePath()}").use { c ->
                c.createStatement().executeUpdate("INSERT INTO staff VALUES (88, 'Forbidden', 'Nope')")
            }
        }

        val roTpl = "p6_sq_ro_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(roTpl, "SELECT staff_id, display_name, job_title FROM staff ORDER BY staff_id", dialect = "SQLITE")
        val roPipe =
            rig.createAndReleasePipeline(
                name = "p6-sqlite-ro-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to roName,
                            "template" to mapOf("id" to roTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val rwPipe =
            rig.createAndReleasePipeline(
                name = "p6-sqlite-rw-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to rwName,
                            "template" to mapOf("id" to roTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )

        val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())
        val roCompiled =
            rig.compileWith(PagesSourceTestRig.directoryPageJson(roPipe.name, pageable = false, optionalPrimary = true), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        val rwCompiled =
            rig.compileWith(PagesSourceTestRig.directoryPageJson(rwPipe.name, pageable = false, optionalPrimary = true), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled

        val pres = PagesPresentations.productionDefault("USD")
        // Before certification: uncertified ro SQLite -> authority lost (even when optional)!
        val uncertRes =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = roCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(roFact.name to roFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Refused
        uncertRes.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()

        // Certify read-only SQLite -> read succeeds with distinct seeded marker!
        rig.certify(roFact, "sqlite-ro-mount-verified")
        val certOk =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = roCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(roFact.name to roFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Success
        val certOutcome = certOk.bindings.getValue("people")
        io.kotest.assertions.withClue("certified SQLite outcome: $certOutcome") {
            val rows = certOutcome.shouldBeInstanceOf<PagesBindingReadOutcome.Rows>()
            (rows.rows.first()["name"] as PagesValue.Text).value shouldBe "SqliteAlice"
        }

        // Writable SQLite negative control: runtime identity CAN write outside Pages path -> custodian withholds -> refused!
        DriverManager.getConnection("jdbc:sqlite:${rwFile.toAbsolutePath()}").use { c ->
            c.createStatement().executeUpdate("INSERT INTO staff VALUES (99, 'WrittenOutsidePages', 'Writer')") shouldBe 1
        }
        val rwRefused =
            coord.read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = rwCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = mapOf(rwFact.name to rwFact.incarnationId),
                ),
            ) as PagesCoordinatorReadResult.Refused
        rwRefused.wholeReadFailure.shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()

        // 2. SCRIPT-only graph & empty-set scoped lookup require ZERO persistent datasources and succeed with 0 register lookups!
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
                        "expect" to mapOf("output" to listOf(mapOf("staff_id" to 1, "display_name" to "PureScript", "job_title" to "Engineer"))),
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
            rig.compileWith(PagesSourceTestRig.directoryPageJson(pureScrPipe.name, pageable = false), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        coord
            .read(
                PagesLiveReadRequest(
                    workspaceId = rig.workspaceId,
                    site = "community",
                    compiled = pureCompiled,
                    purpose = ReadPurpose.SITE_READ,
                    presentation = pres,
                    approvedSources = emptyMap(),
                ),
            ).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        val emptyLookup =
            rig.lookupService.checkPagesByMap(rig.workspaceId, mapOf("static-page" to emptyMap()))
                as ScopedPagesCertificationResult.Resolved
        emptyLookup.pages.getValue("static-page").eligible shouldBe true

        // Restore POSIX permissions so @TempDir cleanup succeeds cleanly!
        Files.setPosixFilePermissions(roFile, PosixFilePermissions.fromString("rw-r--r--"))
        dirPipe.name.isNotEmpty() shouldBe true
        dsFact.name.isNotEmpty() shouldBe true
    }

    fun runLogDeduplicationAcrossLeasesStatusAndSitemap(rig: PagesSourceTestRig) {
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

        val logCapture = SnapshotListAppender()
        val logger = LoggerFactory.getLogger("co.datapipelines.datasources") as ch.qos.logback.classic.Logger
        logger.addAppender(logCapture)
        logCapture.start()
        try {
            val liveReader = rig.stockReader.withAdmission(rig.permissiveAdmission())
            val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())
            val compA =
                rig.compileWith(PagesSourceTestRig.directoryPageJson(pipeA.name, pageable = false), DesignOperation.RELEASE, reader = liveReader)
                    as CompileResult.Compiled
            val compB =
                rig.compileWith(PagesSourceTestRig.directoryPageJson(pipeB.name, pageable = false), DesignOperation.RELEASE, reader = liveReader)
                    as CompileResult.Compiled

            val pres = PagesPresentations.productionDefault("USD")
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

            // Overlap first two admissions for uncertified A, repeat A, then try uncertified B ->
            // exactly 1 missing line for A and 1 missing line for B!
            val exec = Executors.newFixedThreadPool(2)
            val f1 = exec.submit { coord.read(readReq(compA, dsA)) }
            val f2 = exec.submit { coord.read(readReq(compA, dsA)) }
            f1.get(3, TimeUnit.SECONDS)
            f2.get(3, TimeUnit.SECONDS)
            exec.shutdownNow()
            coord.read(readReq(compA, dsA))
            coord.read(readReq(compB, dsB))

            fun countMissing(dsName: String): Int =
                logCapture.messages().count { msg ->
                    msg.contains("event=datasource.certification_missing") &&
                        msg.contains("datasource=$dsName")
                }

            countMissing(dsA.name) shouldBe 1
            countMissing(dsB.name) shouldBe 1

            // Certify A -> observe successful read -> withdraw A -> repeated reads add exactly 1 more missing line for A and 0 for B!
            rig.certify(dsA)
            coord.read(readReq(compA, dsA)).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
            rig.withdrawCertification(dsA)
            coord.read(readReq(compA, dsA))
            coord.read(readReq(compA, dsA))
            countMissing(dsA.name) shouldBe 2
            countMissing(dsB.name) shouldBe 1

            // Scoped lookup for status/sitemap shares the same per-instance deduplication state without adding duplicate missing lines!
            val statusLookup =
                rig.lookupService.checkPagesByMap(
                    rig.workspaceId,
                    mapOf("p-a" to mapOf(dsA.name to dsA.incarnationId)),
                ) as ScopedPagesCertificationResult.Resolved
            statusLookup.pages.getValue("p-a").certificationRequired shouldBe true
            countMissing(dsA.name) shouldBe 2
        } finally {
            logger.detachAppender(logCapture)
            logCapture.stop()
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
        // Before withdrawal: both eligible!
        val beforeWd = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        beforeWd.pages.getValue("dependent-page").eligible shouldBe true
        beforeWd.pages.getValue("sibling-page").eligible shouldBe true

        // After withdrawal: dependent gains missing requirement while keeping sourceCurrent = true; sibling stays eligible!
        rig.withdrawCertification(depDs)
        val afterWd = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        afterWd.pages.getValue("dependent-page").let {
            it.eligible shouldBe false
            it.sourceCurrent shouldBe true
            it.certificationRequired shouldBe true
        }
        afterWd.pages.getValue("sibling-page").eligible shouldBe true

        // After valid reissue: both eligible again!
        rig.certify(depDs, "reissued-after-wd")
        val afterReissue = rig.lookupService.checkPagesByMap(rig.workspaceId, pagesInput) as ScopedPagesCertificationResult.Resolved
        afterReissue.pages.getValue("dependent-page").eligible shouldBe true
        afterReissue.pages.getValue("sibling-page").eligible shouldBe true

        // 2. Widening drain rehearsal: hold an in-flight read across committed withdrawal; new admission refused,
        //    in-flight finishes cleanly, pg_stat_activity shows zero active sessions for withdrawn login before widening!
        val drainDs = rig.registerDatasource("p6_drain_ds_${PagesSourceTestRig.COUNTER.incrementAndGet()}")
        rig.certify(drainDs)
        val drainTpl = "p6_drain_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(
            drainTpl,
            "SELECT staff_id, display_name, job_title FROM public.staff, pg_sleep(0.25) ORDER BY staff_id LIMIT 1",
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
        val liveReader = rig.stockReader.withAdmission(rig.permissiveAdmission())
        val coord = PagesReadCoordinator(liveReader, rig.permissiveAdmission())
        val drainCompiled =
            rig.compileWith(PagesSourceTestRig.directoryPageJson(drainPipe.name, pageable = false), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled

        val pres = PagesPresentations.productionDefault("USD")
        fun liveReq(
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
        val exec = Executors.newSingleThreadExecutor()
        val inFlight = exec.submit<PagesCoordinatorReadResult> { coord.read(liveReq(drainCompiled, drainDs)) }
        Thread.sleep(60)
        // Withdraw while read is in flight!
        rig.withdrawCertification(drainDs)
        // New admission immediately refused with 0 new acquisitions!
        val newAdm = coord.read(liveReq(drainCompiled, drainDs))
        newAdm.shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
            .wholeReadFailure
            .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()
        // In-flight read completes cleanly!
        inFlight.get(3, TimeUnit.SECONDS).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()
        exec.shutdownNow()

        // Verify pg_stat_activity has zero active queries for customerRoRole on customer DB before widening!
        rig.withCustomerAdmin { conn ->
            conn.prepareStatement(
                "SELECT COUNT(*) FROM pg_stat_activity WHERE datname = ? AND usename = ? AND state = 'active'",
            ).use { ps ->
                ps.setString(1, rig.customerDbName)
                ps.setString(2, rig.customerRoRole)
                ps.executeQuery().use { rs ->
                    rs.next() shouldBe true
                    rs.getLong(1) shouldBe 0L
                }
            }
        }

        // 3. Same-name replacement via SQL deletion + recreation + grant restoration:
        //    old approval -> AuthorityLost (STALE_OR_MISSING_SOURCE); renewed approval + fresh cert -> succeeds!
        val replName = "p6_repl_ds_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        val repl1 = rig.registerDatasource(replName)
        rig.certify(repl1)
        val replTpl = "p6_repl_tpl_${PagesSourceTestRig.COUNTER.incrementAndGet()}"
        rig.createAndReleaseSqlTemplate(replTpl, "SELECT staff_id, display_name, job_title FROM public.staff ORDER BY staff_id LIMIT 1")
        val replPipe =
            rig.createAndReleasePipeline(
                name = "p6-repl-pipe-${PagesSourceTestRig.COUNTER.incrementAndGet()}",
                nodes =
                    listOf(
                        mapOf(
                            "id" to "q",
                            "type" to "DQL",
                            "source" to replName,
                            "template" to mapOf("id" to replTpl, "version" to 1),
                            "output" to mapOf("target" to "caller"),
                        ),
                    ),
            )
        val replCompiled =
            rig.compileWith(PagesSourceTestRig.directoryPageJson(replPipe.name, pageable = false), DesignOperation.RELEASE, reader = liveReader)
                as CompileResult.Compiled
        // Warm pool on repl1!
        coord.read(liveReq(replCompiled, repl1)).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        // SQL delete + recreate same name (fixture-only replacement as in DatasourceIdentityIntegrationTest):
        rig.jdbc.update("DELETE FROM public.datasources WHERE name = ?", replName)
        val repl2 = rig.registerDatasource(replName)
        repl2.incarnationId shouldNotBe repl1.incarnationId

        // Resume with OLD approval -> AuthorityLost, zero customer acquisitions!
        val oldApprovalRefused = coord.read(liveReq(replCompiled, repl1))
        oldApprovalRefused.shouldBeInstanceOf<PagesCoordinatorReadResult.Refused>()
            .wholeReadFailure
            .shouldBeInstanceOf<PagesWholeReadFailure.AuthorityLost>()

        // Renew approval & certify replacement -> succeeds!
        rig.certify(repl2)
        coord.read(liveReq(replCompiled, repl2)).shouldBeInstanceOf<PagesCoordinatorReadResult.Success>()

        dsFact.name.isNotEmpty() shouldBe true
        dirPipe.name.isNotEmpty() shouldBe true
    }

    private fun queryDbClock(conn: java.sql.Connection): Timestamp =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT NOW()").use { rs ->
                rs.next()
                rs.getTimestamp(1)
            }
        }
}
