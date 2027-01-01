package co.datapipelines.application.pages

import co.datapipelines.application.SharedPostgres
import co.datapipelines.application.TestRepoFiles
import co.datapipelines.application.endpoints.ReadOnlyPipelineRule
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.WorkspaceContext
import co.datapipelines.auth.WorkspaceRole
import co.datapipelines.datasources.Datasource
import co.datapipelines.datasources.DatasourceGrantRepository
import co.datapipelines.datasources.DatasourceProperties
import co.datapipelines.datasources.DatasourceRepository
import co.datapipelines.datasources.DefaultDatasourceRegistry
import co.datapipelines.datasources.crypto.CredentialEncryptor
import co.datapipelines.datasources.crypto.DataKey
import co.datapipelines.datasources.crypto.KeyProvider
import co.datapipelines.events.EventEmitter
import co.datapipelines.executor.CancellationFlags
import co.datapipelines.executor.CancellationRegistry
import co.datapipelines.executor.ExecutionProgress
import co.datapipelines.executor.ExecutionSlots
import co.datapipelines.executor.ExecutorConfig
import co.datapipelines.executor.ExecutorDispatcher
import co.datapipelines.executor.PipelineExecutor
import co.datapipelines.executor.ResultStore
import co.datapipelines.executor.ResultUrlFactory
import co.datapipelines.executor.UnrecordedPipelineRunner
import co.datapipelines.executor.WritebackRunner
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignLimits
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.EditorialShape
import co.datapipelines.pages.EditorialValidation
import co.datapipelines.pages.NormalizedOrigin
import co.datapipelines.pages.Pages
import co.datapipelines.pages.PagesChannel
import co.datapipelines.pages.PagesPresentationFingerprint
import co.datapipelines.pages.PagesPresentations
import co.datapipelines.pages.PagesValue
import co.datapipelines.pages.PreviewSnapshot
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordService
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.RuntimeAsset
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.WorkspaceContinuity
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.PhysicalTarget
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pages.witness.WitnessTarget
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineResolver
import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.templates.TemplateDraft
import co.datapipelines.templates.TemplateDryRendererImpl
import co.datapipelines.templates.TemplateRepository
import co.datapipelines.templates.WorkspaceTemplateEngines
import co.datapipelines.typesystem.Dialect
import co.datapipelines.typesystem.guard.MetadataWriterGuard
import io.mockk.every
import io.mockk.mockk
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.Connection
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.reflect.jvm.kotlinFunction

/**
 * Real PostgreSQL content-store and DQL pipeline rig for `PagesDeliveryServicePostgresTest`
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
    val itemShape: EditorialShape
    val shapeId: UUID
    val shapeDigest: String
    val continuity: WorkspaceContinuity
    val editorialService: EditorialRecordService
    val compilation: DesignCompilation
    val compatibility: DesignCompatibility
    val pipelineCalls = AtomicInteger(0)
    private val customerDb = "budget_" + UUID.randomUUID().toString().replace("-", "")
    private val customerUrl = SharedPostgres.postgres.jdbcUrl.substringBeforeLast('/') + "/$customerDb"
    private val customerUser = SharedPostgres.postgres.username
    private val customerPassword = SharedPostgres.postgres.password

    // Match the application's pooled metadata checkout across both halves of the partial-deadline controls.
    private val deliveryPool =
        com.zaxxer.hikari.HikariDataSource(
            com.zaxxer.hikari.HikariConfig().apply {
                dataSource = env.metadata
                maximumPoolSize = 8
                minimumIdle = 0
            },
        )
    private val deliveryJdbc = JdbcTemplate(deliveryPool)
    private val deliveryTransactions =
        org.springframework.transaction.support.TransactionTemplate(
            org.springframework.jdbc.datasource
                .DataSourceTransactionManager(deliveryPool),
        )
    private val namedJdbc = NamedParameterJdbcTemplate(deliveryPool)
    private val datasourceRepo = DatasourceRepository(namedJdbc)
    private val grantRepo = DatasourceGrantRepository(namedJdbc)
    private val registry = DefaultDatasourceRegistry(repository = datasourceRepo, encryptor = testEncryptor())
    private val pipelineRepo = PipelineRepository(namedJdbc)
    private val templateRepo = TemplateRepository(namedJdbc)
    private val engines = WorkspaceTemplateEngines(templateRepo, cacheSize = 32, renderTimeoutMs = 2000L, maxOutputChars = 65536L)
    private val config = ExecutorConfig(maxParallelNodes = 2, executionTimeoutSeconds = 30)
    private val dispatcher = ExecutorDispatcher.forConfig(config, maxThreads = 2)
    private val admission = admittingHandle()
    private val reader: PagesSourceReader
    private val actorId = UUID.randomUUID()
    private val dsName = "budget_pg_" + actorId.toString().take(8)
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
        continuity = startup.continuity(env.fleet, deliveryJdbc, pools.asMarkerProbe())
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

        seedPipeline()
        reader =
            BudgetPipelineEngine.reader(
                pipelineRepo,
                templateRepo,
                datasourceRepo,
                engines,
                registry,
                dispatcher,
                config,
                admission,
                pipelineCalls,
            )
        val coordinator = PagesReadCoordinator(reader, admission)
        compilation = DesignCompilation(Pages.compiler(), pipelineRepo, reader, DesignLimits(), presentation, coordinator)
        editorialService =
            EditorialRecordService(
                continuity = continuity,
                authority = env.authority,
                transaction = deliveryTransactions,
                jdbc = deliveryJdbc,
                contentStores = stores,
                sessionAuthority = stubSessionAuthority(),
                presentation = presentation,
                recordService = recordService,
                nanoClock = ::nowNanos,
            )
        itemShape = seedItemShape()
        shapeId = itemShape.pin.shapeId
        shapeDigest = itemShape.pin.digest
        val facts = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        env.jdbc.update(
            """
            INSERT INTO site_exposure_grants(
                workspace_id, site_id, grant_id, sources_json, binding_id,
                shape_id, shape_version, fields_json, pipeline_pin_json,
                predicate_json, audience, enabled, revision
            ) VALUES (?, ?, ?, ?::jsonb, NULL, ?, 1, '["title"]'::jsonb, NULL, '{}'::jsonb, 'public', true, 1)
            """.trimIndent(),
            workspaceId,
            siteId,
            UUID.randomUUID(),
            """{"$dsName":"${facts.incarnationId}"}""",
            shapeId,
        )
    }

    fun nowNanos(): Long = clockOverride.get().takeIf { it > 0L } ?: System.nanoTime()

    fun deliveryService(
        maxProjectedBytes: Long,
        deadlineMs: Long = 3_000L,
        maxResponseBytes: Long = 1_048_576L,
        maxSourceBytes: Long = 1_048_576L,
        maxRows: Int = 100,
    ): PagesDeliveryService {
        val limits =
            PagesReadLimits(
                maxSourceBytes = maxSourceBytes,
                maxProjectedBytes = maxProjectedBytes,
                maxRows = maxRows,
                parallelBindings = 1,
                deadlineMs = deadlineMs,
            )
        val coordinator =
            PagesReadCoordinator(
                reader = reader,
                admission = admission,
                nanoClock = ::nowNanos,
            )
        return PagesDeliveryService(
            jdbc = deliveryJdbc,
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

    fun holdMetadataLock(table: String): Connection =
        requireNotNull(env.owner.dataSource).connection.apply {
            autoCommit = false
            createStatement().use { it.execute("LOCK TABLE $table IN ACCESS EXCLUSIVE MODE") }
        }

    fun openContentReader(): Connection = DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, customerUser, customerPassword)

    fun holdMarkerLock(): Connection =
        DriverManager.getConnection(SharedPostgres.postgres.jdbcUrl, customerUser, customerPassword).apply {
            autoCommit = false
            createStatement().use { it.execute("""LOCK TABLE "$contentSchema".content_store_state IN ACCESS EXCLUSIVE MODE""") }
        }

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
        dispatcher.close()
        engines.close()
        registry.shutdown()
        deliveryPool.close()
        SharedPostgres.ownerJdbc.execute("""DROP DATABASE IF EXISTS "$customerDb" WITH (FORCE)""")
        runCatching { pools.close() }
        runCatching { env.drop() }
        val admin = SharedPostgres.ownerJdbc
        createdSchemas.asReversed().forEach { runCatching { admin.execute("""DROP SCHEMA IF EXISTS "$it" CASCADE""") } }
        createdRoles.asReversed().forEach { role ->
            runCatching { admin.execute("""DROP OWNED BY "$role" CASCADE""") }
            runCatching { admin.execute("""DROP ROLE IF EXISTS "$role"""") }
        }
    }

    fun replacePipelineTitle(title: String) {
        DriverManager.getConnection(customerUrl, customerUser, customerPassword).use { db ->
            db.prepareStatement("UPDATE budget_items SET title_col = ? WHERE item_id = 1").use { st ->
                st.setString(1, title)
                check(st.executeUpdate() == 1)
            }
        }
    }

    fun holdPipelineLock(): Connection =
        DriverManager.getConnection(customerUrl, customerUser, customerPassword).apply {
            autoCommit = false
            createStatement().use { it.execute("LOCK TABLE budget_items IN ACCESS EXCLUSIVE MODE") }
        }

    private fun seedPipeline() {
        SharedPostgres.ownerJdbc.execute("""CREATE DATABASE "$customerDb"""")
        DriverManager.getConnection(customerUrl, customerUser, customerPassword).use { db ->
            db.createStatement().use { statement ->
                statement.execute("CREATE TABLE budget_items(item_id INT PRIMARY KEY, title_col TEXT NOT NULL)")
                statement.execute("INSERT INTO budget_items VALUES (1, 'PipelineItemValue12')")
            }
        }
        SharedPostgres.insertHumanUser(
            jdbc = env.jdbc,
            id = actorId,
            email = "budget-${actorId.toString().take(8)}@example.invalid",
            displayName = "Budget Reader",
            provider = "test",
            providerSubject = actorId.toString(),
            isActive = true,
            isAdmin = true,
        )

        registry.save(
            Datasource(
                name = dsName,
                displayName = "Budget Reader PG",
                dialect = Dialect.POSTGRES,
                jdbcUrl = customerUrl,
                username = customerUser,
                secret = customerPassword,
                isReadonly = true,
                ownerWorkspaceId = workspaceId,
                properties = DatasourceProperties(hikari = mapOf("maximumPoolSize" to 2, "connectionTimeout" to 1000)),
            ),
            actorId,
        )
        grantRepo.grant(dsName, workspaceId, actorId)
        val dsFacts = datasourceRepo.findVisibleGraphFacts(setOf(dsName), workspaceId).single()
        env.owner.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            dsFacts.incarnationId,
            dsFacts.generation,
            "budget-reader-cert",
        )
        BudgetPipelineEngine.releasePipeline(workspaceId, actorId, dsName, templateRepo, pipelineRepo)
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

    private fun seedItemShape(): EditorialShape {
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
        val pin = RecordShapePin(sid, 1, "ItemShape", compiled.design.digest)
        return EditorialValidation.decodeShape(pin, compiled.design.canonical, presentation)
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

private object BudgetPipelineEngine {
    fun releasePipeline(
        workspaceId: UUID,
        actorId: UUID,
        dsName: String,
        templateRepo: TemplateRepository,
        pipelineRepo: PipelineRepository,
    ) {
        val tplId = "team/items-query"
        templateRepo.create(
            workspaceId = workspaceId,
            draft =
                TemplateDraft(
                    id = tplId,
                    displayName = "Items",
                    description = "Items query",
                    dialect = Dialect.POSTGRES,
                    body = "SELECT item_id, title_col FROM budget_items ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows",
                ),
            createdBy = actorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
        val pipeName = "team/items"
        val pipeBodyJson =
            """
            {
              "schema_version": 1,
              "name": "$pipeName",
              "display_name": "Items Paged",
              "description": "Items paged query",
              "settings": {},
              "parameters": {
                "start_row": {"type": "INTEGER", "required": true},
                "fetch_rows": {"type": "INTEGER", "required": true}
              },
              "nodes": [
                {
                  "id": "q",
                  "type": "DQL",
                  "description": "Read items",
                  "source": "$dsName",
                  "template": {"id": "$tplId", "version": 1},
                  "depends_on": [],
                  "output": {"target": "caller"}
                }
              ]
            }
            """.trimIndent()
        pipelineRepo.create(
            workspaceId = workspaceId,
            pipeline = NewPipeline(UUID.randomUUID(), pipeName, "Items Paged", "Items paged", actorId),
            bodyJson = pipeBodyJson,
            createdBy = actorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
    }

    @Suppress("LongParameterList")
    fun reader(
        pipelineRepo: PipelineRepository,
        templateRepo: TemplateRepository,
        datasourceRepo: DatasourceRepository,
        engines: WorkspaceTemplateEngines,
        registry: DefaultDatasourceRegistry,
        dispatcher: ExecutorDispatcher,
        config: ExecutorConfig,
        admission: PagesExecutionAdmission,
        pipelineCalls: AtomicInteger,
    ): PagesSourceReader {
        val dryRenderer = TemplateDryRendererImpl(engines)
        val resolver = PipelineResolver { _, _, _ -> null }
        val graphAdmission =
            PagesGraphAdmission(
                pipelines = pipelineRepo,
                templates = templateRepo,
                datasources = datasourceRepo,
                dryRenderer = dryRenderer,
                readOnlyRule = ReadOnlyPipelineRule(resolver, maxCompositionDepth = 5),
                maxCompositionDepth = 5,
            )
        val stagingCls = Class.forName("co.datapipelines.staging.Staging")
        val noopStaging =
            java.lang.reflect.Proxy.newProxyInstance(stagingCls.classLoader, arrayOf(stagingCls)) { _, m, _ ->
                when (m.name) {
                    "close" -> Unit
                    "toString" -> "NoopStaging"
                    else -> null
                }
            }
        val stagingFactoryCls = Class.forName("co.datapipelines.staging.StagingFactory")
        val stagingFactory =
            java.lang.reflect.Proxy.newProxyInstance(stagingFactoryCls.classLoader, arrayOf(stagingFactoryCls)) { _, m, _ ->
                if (m.name == "create") noopStaging else null
            }
        val slots = ExecutionSlots(maxPerUser = 4, maxPerInstance = 4)
        val resultStore = mockk<ResultStore>(relaxed = true)
        val writeback = mockk<WritebackRunner>(relaxed = true)
        val cancelReg = mockk<CancellationRegistry>(relaxed = true)
        val cancelFlags = mockk<CancellationFlags>(relaxed = true)
        val urls = ResultUrlFactory { "/r/$it" }
        val factoryFn =
            Class
                .forName("co.datapipelines.executor.PipelineExecutorKt")
                .methods
                .first { it.name == "pipelineExecutor" && !it.name.contains("default") }
                .kotlinFunction!!
        lateinit var subRunner: UnrecordedPipelineRunner

        fun execFor(ws: UUID): PipelineExecutor =
            factoryFn.callBy(
                mapOf(
                    factoryFn.parameters.first { it.name == "templateEngine" } to engines.engineFor(ws),
                    factoryFn.parameters.first { it.name == "datasourceRegistry" } to registry,
                    factoryFn.parameters.first { it.name == "stagingFactory" } to stagingFactory,
                    factoryFn.parameters.first { it.name == "writebackRunner" } to writeback,
                    factoryFn.parameters.first { it.name == "resultStore" } to resultStore,
                    factoryFn.parameters.first { it.name == "eventEmitter" } to EventEmitter.NONE,
                    factoryFn.parameters.first { it.name == "cancellationRegistry" } to cancelReg,
                    factoryFn.parameters.first { it.name == "cancellationFlags" } to cancelFlags,
                    factoryFn.parameters.first { it.name == "executionSlots" } to slots,
                    factoryFn.parameters.first { it.name == "dispatcher" } to dispatcher,
                    factoryFn.parameters.first { it.name == "config" } to config,
                    factoryFn.parameters.first { it.name == "resultUrls" } to urls,
                    factoryFn.parameters.first { it.name == "progress" } to ExecutionProgress.NONE,
                    factoryFn.parameters.first { it.name == "unrecordedSubPipelineRunner" } to subRunner,
                ),
            ) as PipelineExecutor
        subRunner = UnrecordedPipelineRunner(pipelineRepo, maxCompositionDepth = 5, executorFactory = ::execFor)
        return PagesSourceReader(
            graphAdmission = graphAdmission,
            executorFactory = ::execFor,
            subPipelineRunner = subRunner,
            admission = admission,
            datasourceRegistry = registry,
            onExecutionStarted = { pipelineCalls.incrementAndGet() },
        )
    }
}
