package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CallerKind
import co.datapipelines.pages.ColumnFact
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.DescribeOutcome
import co.datapipelines.pages.DescribeRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialSqlDeadlines
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesSourceDescriptors
import co.datapipelines.pages.PagesType
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.ProjectedRows
import co.datapipelines.pages.ReadOutcome
import co.datapipelines.pages.ReadRequest
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RuntimeAsset
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.SourceReader
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.TemporaryReason
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.mockk.every
import io.mockk.mockk
import org.springframework.jdbc.core.JdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Real PostgreSQL content-store + controllable pipeline [SourceReader] rig for `PagesDeliveryServicePostgresTest`
 * proving `1353-r4.1` shared monotonic deadline cancellation, cumulative projected-byte budgeting (incl. lookahead
 * and optional bindings), and fragment target isolation across customer and preview delivery.
 */
@Suppress("TooManyFunctions")
internal class PagesDeliveryBudgetRig(
    private val tempDir: Path,
) : AutoCloseable {
    val presentation = PagesPresentations.productionDefault("USD")
    val env = EnrolledPeerRig(tempDir.also { Files.createDirectories(it) }).also { it.enroll() }
    val workspaceId: UUID = env.workspace
    val siteId: UUID = UUID.randomUUID()
    val customerOrigin = NormalizedOrigin.parse("https://budget.example.test")
    val fingerprint = PagesPresentationFingerprint("a".repeat(64))
    val runtimeAsset = RuntimeAsset("console.log('rt');".toByteArray(), "b".repeat(64))
    val recordService = RecordService()

    private val createdSchemas = mutableListOf<String>()
    private val createdRoles = mutableListOf<String>()
    private val pools = PagesContentStorePools(connectionLimit = 12, defaultDeadlineMs = 3_000L)
    val contentSchema: String
    val bindingId: UUID
    val shapeId: UUID
    val shapeDigest: String
    val continuity: WorkspaceContinuity
    val editorialService: EditorialRecordService
    val compilation: DesignCompilation
    val compatibility: DesignCompatibility
    val pipelineCalls = AtomicInteger(0)
    val pipelineRowsByBinding = linkedMapOf<String, List<Map<String, PagesValue?>>>()
    var pipelineDelayMs: Long = 0L
    var pipelineRowSqlSleepSeconds: Double = 0.0
    val clockOverride = AtomicLong(0L)

    init {
        val peer = env.Peer("bgt")
        val (tuple, readerLogin, writerLogin) = provisionAndRegisterStore(peer)
        contentSchema = tuple.target.server.schema
        bindingId = tuple.bindingId

        val mountDir = Files.createDirectories(tempDir.toRealPath().resolve("store-secrets-${UUID.randomUUID().toString().take(6)}"))
        writeSecret(mountDir, "r1", readerLogin)
        writeSecret(mountDir, "w1", writerLogin)
        val creds = ContentStoreCredentialAdapter(testEncryptor(), mountDir)
        val startup = EnrolledStartup(env.identity.installation, WitnessTarget(env.location, null), peer.registry)
        continuity = startup.continuity(env.fleet, env.jdbc, pools.asMarkerProbe())
        val stores =
            SiteContentStoreService(continuity, env.authority, env.transactions, env.jdbc, creds, pools, startup::verifiedRegistry)
        compatibility = DesignCompatibility(env.fleet, continuity, env.authority, contentStores = stores)
        val designWriter = DesignWriter(MetadataWriterGuard.NONE, env.transactions, env.jdbc, DesignFleetFence(env.jdbc, 4), compatibility)

        seedSite(designWriter)
        stores.attach(
            ContentStoreAttachRequest(
                workspaceId = workspaceId,
                siteId = siteId,
                expectedRevision = 1L,
                bindingId = bindingId,
                host = tuple.target.server.host,
                port = tuple.target.server.port,
                database = tuple.target.server.database,
                schema = contentSchema,
                readerSecretRef = "r1",
                writerSecretRef = "w1",
            ),
            env.fleet,
        )
        designWriter.site(workspaceId, {}) { db ->
            db.prepareStatement("UPDATE sites SET enabled = true, revision = revision + 1 WHERE id = ?").use { st ->
                st.setObject(1, siteId)
                st.executeUpdate()
            }
            2L
        }

        val pipeId = UUID.randomUUID()
        val pipeRecord =
            mockk<co.datapipelines.pipeline.PipelineRecord>(relaxed = true).also {
                every { it.id } returns pipeId
                every { it.name } returns "team/items"
            }
        val pipeVersion =
            mockk<co.datapipelines.pipeline.PipelineVersionDetail>(relaxed = true).also {
                every { it.status } returns co.datapipelines.pipeline.PipelineVersionStatus.RELEASED
                every { it.version } returns 1
                every { it.bodyHash } returns "e".repeat(64)
            }
        val pipelinesRepo =
            mockk<PipelineRepository>(relaxed = true).also {
                every { it.findByName(workspaceId, "team/items") } returns pipeRecord
                every { it.findVersionDetail(workspaceId, pipeId, 1) } returns pipeVersion
            }
        compilation = DesignCompilation(Pages.compiler(), pipelinesRepo, stubPipelineSourceReader(), DesignLimits(), presentation)
        editorialService =
            EditorialRecordService(
                continuity = continuity,
                authority = env.authority,
                transaction = env.transactions,
                jdbc = env.jdbc,
                contentStores = stores,
                sessionAuthority = stubSessionAuthority(),
                presentation = presentation,
                recordService = recordService,
                nanoClock = ::nowNanos,
            )
        val (sid, sdig) = seedItemShape()
        shapeId = sid
        shapeDigest = sdig
    }

    fun nowNanos(): Long = clockOverride.get().takeIf { it > 0L } ?: System.nanoTime()

    fun deliveryService(
        maxProjectedBytes: Long,
        deadlineMs: Long = 3_000L,
        maxResponseBytes: Long = 1_048_576L,
    ): PagesDeliveryService {
        val limits =
            PagesReadLimits(
                maxSourceBytes = 1_048_576L,
                maxProjectedBytes = maxProjectedBytes,
                maxRows = 100,
                parallelBindings = 1,
                deadlineMs = deadlineMs,
            )
        val coordinator =
            PagesReadCoordinator(
                reader = stubPipelineSourceReader(),
                admission = admittingHandle(),
                nanoClock = ::nowNanos,
            )
        return PagesDeliveryService(
            jdbc = env.jdbc,
            compilation = compilation,
            compatibility = compatibility,
            coordinator = coordinator,
            renderer = Pages.renderer(),
            presentation = presentation,
            fingerprint = fingerprint,
            runtimeAsset = runtimeAsset,
            maxResponseBytes = maxResponseBytes,
            readLimits = limits,
            continuity = continuity,
            nanoClock = ::nowNanos,
            editorialRecords = editorialService,
        )
    }

    fun previewSnapshot(
        pageId: UUID,
        bodyHash: String,
    ): PreviewSnapshot =
        PreviewSnapshot(
            handoffId = UUID.randomUUID(),
            installationId = env.identity.installation,
            workspaceId = workspaceId,
            siteId = siteId,
            pageId = pageId,
            pageVersion = 1,
            bodyHash = bodyHash,
            actorId = UUID.randomUUID(),
            sessionId = "sess-budget",
            channel = PagesChannel.UI,
            query = emptyMap(),
            positions = emptyMap(),
            detail = null,
            createdAtEpochSeconds = 1_700_000_000L,
            expiresAtEpochSeconds = 1_700_000_300L,
            recoveryGeneration = 1L,
        )

    fun seedPublishedRecord(
        recordType: String,
        slug: String,
        title: String,
    ) {
        val pin = RecordShapePin(shapeId, 1, "ItemShape", shapeDigest)
        ensureEditorMappingAndPublicGrant(recordType)
        val actor =
            ScopedActor(
                workspaceId = workspaceId,
                siteId = siteId,
                recordType = recordType,
                stableActor = "author-budget",
                channelActorRevision = "session",
                capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                interactiveHuman = true,
            )
        val created =
            editorialService.executeDirect(
                actor = actor,
                command = RecordCommand.Create(slug, pin, mapOf("title" to title), "idem-$recordType-$slug"),
            )
        editorialService.executeDirect(
            actor = actor,
            command = RecordCommand.Publish(created.id, created.editRevision),
        )
    }

    fun seedPage(
        name: String,
        route: String,
        designJson: String,
    ): Pair<UUID, String> {
        val pageId = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        val compiled =
            env.metadata.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    designJson.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        env.jdbc.update(
            "INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            pageId,
            workspaceId,
            name,
        )
        env.jdbc.update(
            """
            INSERT INTO page_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, ?::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            """.trimIndent(),
            workspaceId,
            pageId,
            compiled.design.canonical.toString(Charsets.UTF_8),
            compiled.design.digest,
            encodePinsJson(compiled.pins),
            actorId,
            actorId,
        )
        env.jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", pageId)
        env.jdbc.update(
            """
            INSERT INTO site_routes (workspace_id, site_id, page_id, exposed_version, route, skeleton, active)
            VALUES (?, ?, ?, 1, ?, ?, true)
            """.trimIndent(),
            workspaceId,
            siteId,
            pageId,
            route,
            route,
        )
        return pageId to compiled.design.digest
    }

    fun canonicalRowBytes(title: String): Long = EditorialValidation.canonicalRowBytes(mapOf("title" to PagesValue.Text(title)))

    fun holdContentTableLock(): Connection {
        val conn =
            DriverManager.getConnection(
                SharedPostgres.postgres.jdbcUrl,
                SharedPostgres.postgres.username,
                SharedPostgres.postgres.password,
            )
        conn.autoCommit = false
        conn.createStatement().use { it.execute("""LOCK TABLE "$contentSchema".published_content_records IN ACCESS EXCLUSIVE MODE""") }
        return conn
    }

    override fun close() {
        runCatching { pools.close() }
        runCatching { env.drop() }
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$it" CASCADE""") } }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
    }

    private fun stubPipelineSourceReader(): SourceReader =
        object : SourceReader {
            override fun describe(request: DescribeRequest): DescribeOutcome =
                DescribeOutcome.Described(
                    callerKind = CallerKind.SQL,
                    parameters = emptyList(),
                    evidence = emptySet(),
                    columns = listOf(ColumnFact("title_col", PagesType.STRING, nullable = false)),
                )

            override fun read(request: ReadRequest): ReadOutcome {
                pipelineCalls.incrementAndGet()
                val ctx = PagesActiveReadContext.currentContext()
                val bid = PagesActiveReadContext.currentBindingId() ?: "pipe"
                if (pipelineRowSqlSleepSeconds > 0.0) {
                    val timeoutOutcome = runSleepQuery(request.deadlineNanos, ctx)
                    if (timeoutOutcome != null) return timeoutOutcome
                }
                if (pipelineDelayMs > 0L) Thread.sleep(pipelineDelayMs)
                if (request.cancellation.cancelled() || nowNanos() >= request.deadlineNanos) {
                    ctx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                    return ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "Deadline expired")
                }
                val iter = pipelineRowsByBinding[bid].orEmpty().iterator()
                return ReadOutcome.Rows(
                    schema = listOf(ColumnFact("title_col", PagesType.STRING, nullable = false)),
                    rows =
                        object : ProjectedRows {
                            override fun next(): Map<String, PagesValue?>? {
                                if (!iter.hasNext()) return null
                                val row = iter.next()
                                val bytes = PagesSourceDescriptors.canonicalProjectedRowBytes(row)
                                if (ctx != null && !ctx.chargeProjectedBytes(bytes, bid)) {
                                    throw PagesStreamFailureException(
                                        ReadOutcome.ProjectedBytesExceeded("Projected bytes exceeded"),
                                        PagesWholeReadFailure.ProjectedBytesExceeded(bid),
                                    )
                                }
                                return row
                            }

                            override fun close() = Unit
                        },
                )
            }
        }

    private fun runSleepQuery(
        deadlineNanos: Long,
        ctx: PagesReadContext?,
    ): ReadOutcome? {
        val remMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - nowNanos()).coerceAtLeast(1L)
        return try {
            executeSleepStatement(remMs)
            null
        } catch (ex: java.sql.SQLException) {
            if (EditorialSqlDeadlines.isPgTimeout(ex)) {
                ctx?.recordWholeFailureAndCancel(PagesWholeReadFailure.DeadlineExpired)
                ReadOutcome.Temporary(TemporaryReason.BINDING_LOCAL, "SQL timeout")
            } else {
                throw ex
            }
        }
    }

    private fun executeSleepStatement(remMs: Long) {
        env.metadata.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use { st ->
                    st.execute("SELECT set_config('statement_timeout', '${remMs}ms', true)")
                    st.execute("SELECT pg_sleep($pipelineRowSqlSleepSeconds)")
                }
                conn.rollback()
            } finally {
                runCatching { conn.rollback() }
                runCatching { conn.autoCommit = true }
            }
        }
    }

    private fun admittingHandle(): PagesExecutionAdmission =
        PagesExecutionAdmission { scope ->
            PagesAdmissionAcquireResult.Admitted(
                object : PagesExecutionAdmissionHandle {
                    override val admissionId: String = "adm-${UUID.randomUUID()}"
                    override val deadlineNanos: Long = scope.deadlineNanos

                    override fun isCurrent(): Boolean = true

                    override fun close() = Unit
                },
            )
        }

    private fun seedSite(designWriter: DesignWriter) {
        designWriter.site(workspaceId, {}) { db ->
            db
                .prepareStatement(
                    """
                    INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json)
                    VALUES (?, ?, 'budget-site', false, 1, '{}'::jsonb, '{}'::jsonb)
                    """.trimIndent(),
                ).use { st ->
                    st.setObject(1, siteId)
                    st.setObject(2, workspaceId)
                    st.executeUpdate()
                }
            db.prepareStatement("INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?)").use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.setString(3, customerOrigin.authority)
                st.executeUpdate()
            }
            1L
        }
    }

    private fun seedItemShape(): Pair<UUID, String> {
        val sid = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        val raw =
            """
            {"name":"ItemShape","fields":[{"id":"title","label":"Title","type":"STRING","nullable":false}],
             "projections":{"public":["title"],"editor":["title"]}}
            """.trimIndent()
        val compiled =
            env.metadata.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(workspaceId, DesignKind.SHAPE, sid),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    raw.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        env.jdbc.update(
            "INSERT INTO shapes (id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'ItemShape', NULL, 1, 2)",
            sid,
            workspaceId,
        )
        env.jdbc.update(
            """
            INSERT INTO shape_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            """.trimIndent(),
            workspaceId,
            sid,
            compiled.design.canonical.toString(Charsets.UTF_8),
            compiled.design.digest,
            actorId,
            actorId,
        )
        env.jdbc.update("UPDATE shapes SET current_version = 1 WHERE id = ?", sid)
        return sid to compiled.design.digest
    }

    private fun ensureEditorMappingAndPublicGrant(recordType: String) {
        env.jdbc.update(
            """
            INSERT INTO site_editor_shapes (workspace_id, site_id, editor_type, shape_id, shape_version)
            VALUES (?, ?, ?, ?, 1) ON CONFLICT DO NOTHING
            """.trimIndent(),
            workspaceId,
            siteId,
            recordType,
            shapeId,
        )
        val exists =
            env.jdbc.queryForObject(
                """
                SELECT count(*) FROM site_exposure_grants
                 WHERE workspace_id = ? AND site_id = ? AND binding_id = ? AND sources_json->>'type' = ? AND enabled = true
                """.trimIndent(),
                Long::class.java,
                workspaceId,
                siteId,
                bindingId,
                recordType,
            ) ?: 0L
        if (exists == 0L) {
            env.jdbc.update(
                """
                INSERT INTO site_exposure_grants (
                    workspace_id, site_id, grant_id, sources_json, binding_id,
                    shape_id, shape_version, fields_json,
                    predicate_json, audience, enabled, revision
                ) VALUES (?, ?, ?, ?::jsonb, ?, ?, 1, '["title"]'::jsonb, '"published_records"'::jsonb, 'public', true, 1)
                """.trimIndent(),
                workspaceId,
                siteId,
                UUID.randomUUID(),
                """{"type":"$recordType"}""",
                bindingId,
                shapeId,
            )
        }
    }

    private fun encodePinsJson(pins: List<co.datapipelines.pages.DesignPin>): String =
        pins.joinToString(",", "[", "]") { p ->
            """{"family":"${p.family}","name":"${p.name}","version":${p.version},"released":${p.released},"digest":"${p.digest}"}"""
        }

    private fun stubSessionAuthority(): EditorialSessionAuthority =
        mockk<EditorialSessionAuthority>().also { auth ->
            every { auth.authorize(any(), any(), any(), any(), any()) } answers {
                val principal = firstArg<AuthenticatedPrincipal>()
                ScopedActor(
                    workspaceId = secondArg(),
                    siteId = thirdArg(),
                    recordType = arg(3),
                    stableActor = principal.userId.toString(),
                    channelActorRevision = "session",
                    capabilities = setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                    interactiveHuman = principal.authMethod == AuthMethod.OIDC,
                )
            }
        }

    private fun provisionAndRegisterStore(peer: EnrolledPeerRig.Peer): Triple<BindingTuple, StoreLogin, StoreLogin> {
        val suffix = "bgt_${UUID.randomUUID().toString().replace("-", "").take(6)}"
        val schema = "cs_$suffix"
        val migrator = "dp_mig_$suffix"
        val reader = "dp_rdr_$suffix"
        val writer = "dp_wtr_$suffix"
        val bid = UUID.randomUUID()
        createdSchemas += schema
        createdRoles += listOf(reader, writer, migrator)
        val admin: JdbcTemplate = SharedPostgres.ownerJdbc
        val dbName = SharedPostgres.postgres.databaseName
        admin.execute("""CREATE ROLE "$migrator" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$reader" LOGIN PASSWORD 'p'""")
        admin.execute("""CREATE ROLE "$writer" LOGIN PASSWORD 'p'""")
        admin.execute("""GRANT CREATE ON DATABASE "$dbName" TO "$migrator"""")
        admin.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migrator"""")
        val rawSql = TestRepoFiles.read("modules/pages-store/src/main/resources/content-store/v1/install.sql")
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(rawSql.toByteArray()))
        val sql =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", reader)
                .replace("\${writerRole}", writer)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bid.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, migrator, "p").use { c ->
            c.createStatement().use { it.execute(sql) }
        }
        val sysId =
            checkNotNull(admin.queryForObject("SELECT system_identifier::text FROM pg_catalog.pg_control_system()", String::class.java))
        val server = WitnessLocation.Postgres(SharedPostgres.postgres.host, SharedPostgres.postgres.firstMappedPort, dbName, schema)
        val tuple = BindingTuple(env.identity.installation, workspaceId, bid, PhysicalTarget(server, sysId))
        val nextPin =
            env.custodian.update(env.published) { cur ->
                EnrollmentRecord(
                    cur.generation + 1,
                    cur.installation,
                    cur.phase,
                    cur.mixedRouting,
                    cur.witness,
                    cur.bindings + (tuple to SettlementPackage.ORDINARY),
                    cur.history,
                )
            }
        env.published = nextPin
        peer.mount(Files.readAllBytes(env.operator), nextPin)
        return Triple(tuple, StoreLogin(reader, "p".toCharArray()), StoreLogin(writer, "p".toCharArray()))
    }

    private fun testEncryptor(): CredentialEncryptor =
        CredentialEncryptor(
            object : KeyProvider {
                override val name: String = "test"
                private val key = DataKey(1, ByteArray(32) { (it + 23).toByte() })

                override fun current(): DataKey = key

                override fun byVersion(version: Int): DataKey? = if (version == 1) key else null
            },
        )

    private fun writeSecret(
        dir: Path,
        name: String,
        login: StoreLogin,
    ) {
        login.useSecret { u, p ->
            Files.write(dir.resolve(name), WitnessCoordinates.encode(mapOf("username" to u, "password" to p)))
        }
    }

    fun dummyPrincipal(): AuthenticatedPrincipal =
        AuthenticatedPrincipal(
            userId = UUID.randomUUID(),
            email = "author@budget.test",
            displayName = "Budget Author",
            authMethod = AuthMethod.OIDC,
            workspaceName = "peers",
            workspace = WorkspaceContext(workspaceId, "ws", WorkspaceRole.AUTHOR, false),
            superAdmin = false,
            mfaEpoch = 1,
        )
}
