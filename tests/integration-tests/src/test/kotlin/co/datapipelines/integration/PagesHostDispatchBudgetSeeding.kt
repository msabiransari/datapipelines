package co.datapipelines.integration

import co.datapipelines.application.pages.DesignCompilation
import co.datapipelines.application.pages.DesignWriter
import co.datapipelines.application.pages.EditorialRecordService
import co.datapipelines.application.pages.SiteContentStoreService
import co.datapipelines.pages.BodyOrigin
import co.datapipelines.pages.CompileResult
import co.datapipelines.pages.ContentStoreAttachRequest
import co.datapipelines.pages.ContentStoreCredentials
import co.datapipelines.pages.DesignAddress
import co.datapipelines.pages.DesignKind
import co.datapipelines.pages.DesignOperation
import co.datapipelines.pages.EditorialCapability
import co.datapipelines.pages.PagesCapabilities
import co.datapipelines.pages.RecordCommand
import co.datapipelines.pages.RecordShapePin
import co.datapipelines.pages.ScopedActor
import co.datapipelines.pages.StoreLogin
import co.datapipelines.pages.StoreRole
import co.datapipelines.pages.witness.BindingTuple
import co.datapipelines.pages.witness.DirectoryTransitionWriter
import co.datapipelines.pages.witness.DirectoryWitness
import co.datapipelines.pages.witness.EnrollmentPhase
import co.datapipelines.pages.witness.EnrollmentRecord
import co.datapipelines.pages.witness.RegistryCustodian
import co.datapipelines.pages.witness.RegistryPin
import co.datapipelines.pages.witness.SettlementPackage
import co.datapipelines.pages.witness.WitnessCoordinates
import co.datapipelines.pages.witness.WitnessIdentity
import co.datapipelines.pages.witness.WitnessLocation
import co.datapipelines.pipeline.CreateLifecycle
import co.datapipelines.pipeline.NewPipeline
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.WriteSurface
import org.springframework.context.ApplicationContext
import org.springframework.jdbc.core.ConnectionCallback
import org.springframework.jdbc.core.JdbcOperations
import org.testcontainers.postgresql.PostgreSQLContainer
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.HexFormat
import java.util.UUID
import javax.sql.DataSource
import kotlin.reflect.full.primaryConstructor

/**
 * Witness, PostgreSQL content-store, shape, grant, and page seeding helpers for
 * [PagesHostDispatchBudgetSupport].
 */
internal object PagesHostDispatchBudgetSeeding {
    fun inMemoryCredentials(logins: () -> Map<String, StoreLogin>): ContentStoreCredentials =
        object : ContentStoreCredentials {
            override fun resolve(
                role: StoreRole,
                reference: String,
            ): StoreLogin {
                val template = requireNotNull(logins()[reference]) { "Unknown test secret ref $reference" }
                return template.useSecret { u, p -> StoreLogin(u, p.toCharArray()) }
            }

            override fun encrypt(
                workspaceId: UUID,
                bindingId: UUID,
                credentialGeneration: Long,
                role: StoreRole,
                login: StoreLogin,
            ): ByteArray = login.useSecret { u, p -> WitnessCoordinates.encode(mapOf("username" to u, "password" to p)) }

            override fun decrypt(
                workspaceId: UUID,
                bindingId: UUID,
                credentialGeneration: Long,
                role: StoreRole,
                envelope: ByteArray,
            ): StoreLogin {
                val doc = WitnessCoordinates.document(envelope)
                return StoreLogin(doc["username"] as String, (doc["password"] as String).toCharArray())
            }
        }

    fun provisionEnrolledWitness(
        installationId: UUID,
        witnessDir: Path,
        enrollFile: Path,
        tuple: BindingTuple,
        moreTuples: List<BindingTuple> = emptyList(),
    ): Pair<String, AutoCloseable> {
        Files.createFile(witnessDir.resolve("writer.lock"))
        val witnessId = UUID.randomUUID()
        val identity = WitnessIdentity(installationId, witnessId)
        val location = WitnessLocation.Directory(witnessDir)
        val custodian = RegistryCustodian(enrollFile)
        val virgin =
            custodian.first(
                EnrollmentRecord(1L, installationId, EnrollmentPhase.ENROLLING, false, location, emptyMap(), emptyList()),
            )
        val active =
            custodian.update(virgin) { cur ->
                EnrollmentRecord(2L, cur.installation, EnrollmentPhase.ACTIVE, true, cur.witness, emptyMap(), emptyList())
            }
        val withStore =
            custodian.update(active) { cur ->
                EnrollmentRecord(
                    3L,
                    cur.installation,
                    EnrollmentPhase.ACTIVE,
                    true,
                    cur.witness,
                    (listOf(tuple) + moreTuples).associateWith { SettlementPackage.ORDINARY },
                    emptyList(),
                )
            }
        provisionWitnessSeedAndReceipt(witnessDir, enrollFile, installationId, witnessId, location, virgin, active, withStore)
        Files.setPosixFilePermissions(witnessDir, PosixFilePermissions.fromString("rwxr-xr-x"))
        val writer = startWitnessWriter(location, identity)
        val targetJson = WitnessCoordinates.encode(WitnessCoordinates.fields(location)).toString(Charsets.UTF_8)
        return targetJson to writer
    }

    @Suppress("LongParameterList")
    private fun provisionWitnessSeedAndReceipt(
        witnessDir: Path,
        enrollFile: Path,
        installationId: UUID,
        witnessId: UUID,
        location: WitnessLocation.Directory,
        virgin: RegistryPin,
        active: RegistryPin,
        withStore: RegistryPin,
    ) {
        val attempt =
            mapOf(
                "format" to 1L,
                "installation_id" to installationId.toString(),
                "attempt_id" to UUID.randomUUID().toString(),
                "predecessor_digest" to null,
            )
        val reqs =
            mapOf(
                "required_ids" to emptyList<String>(),
                "schema_floors" to emptyMap<String, Long>(),
                "writer_floors" to emptyMap<String, Long>(),
                "active_pins" to emptyList<String>(),
                "rollback_pins" to emptyList<String>(),
            )
        val seedBytes =
            WitnessCoordinates.encode(
                attempt +
                    mapOf(
                        "witness_id" to witnessId.toString(),
                        "predecessor_sequence" to null,
                        "predecessor_fence" to null,
                        "epoch" to 1L,
                        "admission_generation" to 1L,
                        "before_generation" to virgin.generation,
                        "before_digest" to virgin.digest,
                        "after_generation" to active.generation,
                        "after_digest" to active.digest,
                        "seed" to (attempt + reqs),
                    ),
            )
        DirectoryWitness(witnessDir, WitnessIdentity(installationId, witnessId)).provision(1L, seedBytes)
        val receiptBytes =
            WitnessCoordinates.encode(
                mapOf(
                    "format" to 1L,
                    "installation_id" to installationId.toString(),
                    "witness_id" to witnessId.toString(),
                    "witness_target" to WitnessCoordinates.fields(location),
                    "epoch" to 1L,
                    "admission" to 1L,
                    "generation" to withStore.generation,
                    "digest" to withStore.digest,
                ),
            )
        Files.write(enrollFile.resolveSibling("${enrollFile.fileName}.admission"), receiptBytes)
    }

    private fun startWitnessWriter(
        location: WitnessLocation.Directory,
        identity: WitnessIdentity,
    ): DirectoryTransitionWriter {
        val writer = DirectoryTransitionWriter(location, identity, System.getProperty("user.name"))
        Thread(
            {
                while (true) {
                    if (runCatching { writer.serveOne() }.isFailure) break
                }
            },
            "dp-r41-witness-writer",
        ).apply {
            isDaemon = true
            start()
        }
        return writer
    }

    @Suppress("LongParameterList")
    fun seedWorkspaceSiteAndStore(
        jdbc: JdbcOperations,
        designWriter: DesignWriter,
        stores: SiteContentStoreService,
        supported: PagesCapabilities,
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
        postgres: PostgreSQLContainer,
        databaseName: String,
        schema: String,
        customerHost: String,
        secretRefs: Pair<String, String> = "r1" to "w1",
    ) {
        jdbc.update(
            """
            INSERT INTO workspaces (id, name, display_name, is_personal, is_deleted, deactivated_at)
            VALUES (?, ?, 'HTTP Budget WS', false, false, NULL)
            """.trimIndent(),
            workspaceId,
            "ws-$schema",
        )
        designWriter.site(workspaceId, {}) { db ->
            db
                .prepareStatement(
                    """
                    INSERT INTO sites (id, workspace_id, name, enabled, revision, policies_json, branding_json)
                    VALUES (?, ?, 'http-budget', false, 1, '{}'::jsonb, '{}'::jsonb)
                    """.trimIndent(),
                ).use { st ->
                    st.setObject(1, siteId)
                    st.setObject(2, workspaceId)
                    st.executeUpdate()
                }
            db.prepareStatement("INSERT INTO site_origins (workspace_id, site_id, authority) VALUES (?, ?, ?)").use { st ->
                st.setObject(1, workspaceId)
                st.setObject(2, siteId)
                st.setString(3, customerHost)
                st.executeUpdate()
            }
            1L
        }
        stores.attach(
            ContentStoreAttachRequest(
                workspaceId = workspaceId,
                siteId = siteId,
                expectedRevision = 1L,
                bindingId = bindingId,
                host = postgres.host,
                port = postgres.firstMappedPort,
                database = databaseName,
                schema = schema,
                readerSecretRef = secretRefs.first,
                writerSecretRef = secretRefs.second,
            ),
            supported,
        )
        designWriter.site(workspaceId, {}) { db ->
            db.prepareStatement("UPDATE sites SET enabled = true, revision = revision + 1 WHERE id = ?").use { st ->
                st.setObject(1, siteId)
                st.executeUpdate()
            }
            2L
        }
    }

    @Suppress("LongParameterList")
    fun seedShapeAndGrants(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
    ): RecordShapePin {
        val shapeId = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        val shapeJson =
            """{"name":"HttpItem","fields":[{"id":"title","label":"Title","type":"STRING","nullable":false}],""" +
                """"projections":{"public":["title"],"editor":["title"]}}"""
        val compiledShape =
            dataSource.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(workspaceId, DesignKind.SHAPE, shapeId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    shapeJson.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        insertReleasedShape(jdbc, workspaceId, shapeId, actorId, compiledShape)
        insertRecordGrants(jdbc, workspaceId, siteId, bindingId, shapeId)
        return RecordShapePin(shapeId, 1, "HttpItem", compiledShape.design.digest)
    }

    private fun insertReleasedShape(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        shapeId: UUID,
        actorId: UUID,
        compiledShape: CompileResult.Compiled,
    ) {
        jdbc.update(
            "INSERT INTO shapes (id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, 'HttpItem', NULL, 1, 2)",
            shapeId,
            workspaceId,
        )
        jdbc.update(
            """
            INSERT INTO shape_versions (
                workspace_id, object_id, version, status, schema_format,
                body_json, body_hash, pins_json, requirements_json,
                created_by, created_at, released_at, released_by
            ) VALUES (?, ?, 1, 'RELEASED', 1, ?::jsonb, ?, '[]'::jsonb, '[]'::jsonb, ?, now(), now(), ?)
            """.trimIndent(),
            workspaceId,
            shapeId,
            compiledShape.design.canonical.toString(Charsets.UTF_8),
            compiledShape.design.digest,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE shapes SET current_version = 1 WHERE id = ?", shapeId)
    }

    private fun insertRecordGrants(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        bindingId: UUID,
        shapeId: UUID,
    ) {
        for (recType in listOf(
            "alpha",
            "beta-fit",
            "beta-over",
            "alpha-over",
            "prefix-bytes-fit",
            "prefix-bytes-over",
            "prefix-rows-fit",
            "prefix-rows-over",
        )) {
            jdbc.update(
                """
                INSERT INTO site_editor_shapes (workspace_id, site_id, editor_type, shape_id, shape_version)
                VALUES (?, ?, ?, ?, 1) ON CONFLICT DO NOTHING
                """.trimIndent(),
                workspaceId,
                siteId,
                recType,
                shapeId,
            )
            jdbc.update(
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
                """{"type":"$recType"}""",
                bindingId,
                shapeId,
            )
        }
    }

    @Suppress("LongParameterList")
    fun publishRecord(
        editorial: EditorialRecordService,
        workspaceId: UUID,
        siteId: UUID,
        pin: RecordShapePin,
        recType: String,
        slug: String,
        title: String,
    ) {
        val actor =
            ScopedActor(
                workspaceId,
                siteId,
                recType,
                "http-author",
                "session",
                setOf(EditorialCapability.READ, EditorialCapability.EDIT, EditorialCapability.PUBLISH),
                interactiveHuman = true,
            )
        val created = editorial.executeDirect(actor, RecordCommand.Create(slug, pin, mapOf("title" to title), "idem-$recType-$slug"))
        editorial.executeDirect(actor, RecordCommand.Publish(created.id, created.editRevision))
    }

    @Suppress("LongParameterList")
    fun seedTwoRecPage(
        dataSource: DataSource,
        jdbc: JdbcOperations,
        compilation: DesignCompilation,
        workspaceId: UUID,
        siteId: UUID,
        name: String,
        route: String,
        secondRecordType: String,
        pipelineFirst: Boolean? = null,
    ): Pair<UUID, String> {
        val pageJson =
            if (pipelineFirst == null) {
                twoRecPageJson(name, route, secondRecordType)
            } else {
                mixedPageJson(name, route, secondRecordType, pipelineFirst)
            }
        val pageId = UUID.randomUUID()
        val actorId = UUID.randomUUID()
        val compiled =
            dataSource.connection.use { conn ->
                compilation.compile(
                    conn,
                    DesignAddress(workspaceId, DesignKind.PAGE, pageId),
                    DesignOperation.VALIDATE,
                    BodyOrigin.SUBMITTED,
                    pageJson.toByteArray(Charsets.UTF_8),
                ) as CompileResult.Compiled
            }
        insertReleasedPageAndRoute(jdbc, workspaceId, siteId, pageId, actorId, name, route, compiled)
        return pageId to compiled.design.digest
    }

    @Suppress("LongParameterList")
    private fun insertReleasedPageAndRoute(
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        pageId: UUID,
        actorId: UUID,
        name: String,
        route: String,
        compiled: CompileResult.Compiled,
    ) {
        val pinsJson =
            compiled.pins.joinToString(",", "[", "]") { p ->
                """{"family":"${p.family}","name":"${p.name}","version":${p.version},"released":${p.released},"digest":"${p.digest}"}"""
            }
        jdbc.update(
            "INSERT INTO pages (id, workspace_id, name, current_version, revision, next_version) VALUES (?, ?, ?, NULL, 1, 2)",
            pageId,
            workspaceId,
            name,
        )
        jdbc.update(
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
            pinsJson,
            actorId,
            actorId,
        )
        jdbc.update("UPDATE pages SET current_version = 1 WHERE id = ?", pageId)
        jdbc.update(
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
    }

    private fun mixedPageJson(
        name: String,
        route: String,
        source: String,
        pipelineFirst: Boolean,
    ): String {
        val pipeline =
            """"pipeline":"budget/items@1","shape":"HttpItem@1/public","cardinality":"many","required":false,""" +
                """"inputs":{},"fields":{"title":"title_col"},""" +
                """"paging":{"size":1,"offset_input":"start_row","limit_input":"fetch_rows","order":["item_id"]}"""
        val record =
            if (pipelineFirst) {
                """"type":"$source","records":"HttpItem@1/public","cardinality":"many","required":false,"paging":{"size":1}"""
            } else {
                """"type":"$source","records":"HttpItem@1/public","cardinality":"many","required":false"""
            }
        val a = if (pipelineFirst) pipeline else record
        val b = if (pipelineFirst) record else pipeline
        return twoRecPageJson(name, route, source).substringBeforeLast("\"a_rec\":{") + """"a_rec":{$a},"b_rec":{$b}}}"""
    }

    private fun twoRecPageJson(
        name: String,
        route: String,
        secondRecordType: String,
    ): String =
        """
        {"name":"$name","site":"http-budget","route":"$route","title":"$name",
         "metadata":{"description":"HTTP budget","index":true},"layout":"single-column@1",
         "theme":{"preset":"light"},"access_policy":"public-directory",
         "slots":{"main":[
           {"id":"hdr","component":"heading@1","props":{"text":"HTTP Static Header"}},
           {"id":"list_a","component":"table@1","binding":"a_rec",
            "props":{"caption":"A","columns":[{"field":"title","label":"Title"}]}},
           {"id":"list_b","component":"table@1","binding":"b_rec",
            "props":{"caption":"B","columns":[{"field":"title","label":"Title"}]}}]},
         "parameters":{},
         "bindings":{
           "a_rec":{"type":"alpha","records":"HttpItem@1/public","cardinality":"many","required":true},
           "b_rec":{"type":"$secondRecordType","records":"HttpItem@1/public","cardinality":"many","required":false,"paging":{"size":1}}}}
        """.trimIndent()

    @Suppress("LongParameterList")
    fun provisionContentStoreSchema(
        postgres: PostgreSQLContainer,
        databaseName: String,
        jdbcUrl: String,
        rawSql: String,
        schema: String,
        migRole: String,
        rdrRole: String,
        wtrRole: String,
        workspaceId: UUID,
        bindingId: UUID,
        password: String = "p",
    ) {
        DriverManager.getConnection(jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("""CREATE ROLE "$migRole" LOGIN PASSWORD '$password'""")
                st.execute("""CREATE ROLE "$rdrRole" LOGIN PASSWORD '$password'""")
                st.execute("""CREATE ROLE "$wtrRole" LOGIN PASSWORD '$password'""")
                st.execute("""GRANT CREATE ON DATABASE "$databaseName" TO "$migRole"""")
                st.execute("""GRANT EXECUTE ON FUNCTION pg_catalog.pg_control_system() TO "$migRole"""")
            }
        }
        val sum = sha256Hex(rawSql.toByteArray(Charsets.UTF_8))
        val sql =
            rawSql
                .replace("\${contentSchema}", schema)
                .replace("\${readerRole}", rdrRole)
                .replace("\${writerRole}", wtrRole)
                .replace("\${workspaceId}", workspaceId.toString())
                .replace("\${bindingId}", bindingId.toString())
                .replace("\${schemaChecksum}", sum)
        DriverManager.getConnection(jdbcUrl, migRole, password).use { conn ->
            conn.createStatement().use { it.execute(sql) }
        }
    }

    fun querySystemIdentifier(postgres: PostgreSQLContainer): String =
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.executeQuery("SELECT system_identifier::text FROM pg_catalog.pg_control_system()").use { rs ->
                    check(rs.next())
                    rs.getString(1)
                }
            }
        }

    fun sha256Hex(bytes: ByteArray): String = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
}

internal object HttpBudgetSource {
    fun createTable(
        postgres: PostgreSQLContainer,
        budgetDb: String,
        alpha: String,
    ) {
        val itemUrl = "jdbc:postgresql://${postgres.host}:${postgres.firstMappedPort}/${budgetDb}_items"
        DriverManager.getConnection(postgres.jdbcUrl, postgres.username, postgres.password).use { db ->
            db.createStatement().use { it.execute("""CREATE DATABASE "${budgetDb}_items"""") }
        }
        DriverManager.getConnection(itemUrl, postgres.username, postgres.password).use { conn ->
            conn.createStatement().use { st ->
                st.execute("CREATE TABLE budget_items(item_id INT PRIMARY KEY, title_col TEXT NOT NULL)")
                st.execute("INSERT INTO budget_items VALUES (1, '$alpha')")
            }
        }
    }

    @Suppress("LongParameterList")
    fun seedMixedSource(
        context: ApplicationContext,
        jdbc: JdbcOperations,
        workspaceId: UUID,
        siteId: UUID,
        shapeId: UUID,
        postgres: PostgreSQLContainer,
        customerUrl: String,
    ) {
        val actorId = UUID.randomUUID()
        val dsName = "http_pg_" + actorId.toString().take(8)
        jdbc.execute(
            ConnectionCallback { conn ->
                SharedE2e.insertHumanUser(
                    connection = conn,
                    id = actorId,
                    email = "budget-${actorId.toString().take(8)}@example.invalid",
                    displayName = "Budget Reader",
                    provider = "test",
                    providerSubject = actorId.toString(),
                    isActive = true,
                    isAdmin = true,
                )
            },
        )

        val incarnation = registerSource(context, jdbc, workspaceId, actorId, dsName, postgres, customerUrl)
        seedReleasedPipeline(context, jdbc, workspaceId, actorId, dsName)
        jdbc.update(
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
            """{"$dsName":"$incarnation"}""",
            shapeId,
        )
    }

    // Match PagesSourceTestRig's runtime-only datasource boundary without introducing a module edge.
    @Suppress("LongParameterList")
    private fun registerSource(
        context: ApplicationContext,
        jdbc: JdbcOperations,
        workspaceId: UUID,
        actorId: UUID,
        dsName: String,
        postgres: PostgreSQLContainer,
        customerUrl: String,
    ): UUID {
        val type = Class.forName("co.datapipelines.datasources.Datasource")
        val constructor = requireNotNull(type.kotlin.primaryConstructor)
        val dialect = Class.forName("co.datapipelines.typesystem.Dialect").enumConstants.single { (it as Enum<*>).name == "POSTGRES" }
        val args =
            mapOf(
                "name" to dsName,
                "displayName" to "HTTP budget",
                "dialect" to dialect,
                "jdbcUrl" to customerUrl,
                "username" to postgres.username,
                "secret" to postgres.password,
                "isReadonly" to true,
                "ownerWorkspaceId" to workspaceId,
            )
        val datasource = constructor.callBy(constructor.parameters.filter { it.name in args }.associateWith { args[it.name] })
        val api = Class.forName("co.datapipelines.datasources.DatasourceRegistry")
        api.getMethod("save", type, UUID::class.java).invoke(context.getBean(api), datasource, actorId)
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by) VALUES (?, ?, ?) ON CONFLICT DO NOTHING",
            dsName,
            workspaceId,
            actorId,
        )
        val facts = jdbc.queryForMap("SELECT incarnation_id, generation FROM datasources WHERE name = ?", dsName)
        val owner =
            org.springframework.jdbc.core.JdbcTemplate(
                org.springframework.jdbc.datasource.DriverManagerDataSource(
                    customerUrl.removeSuffix("_items"),
                    postgres.username,
                    postgres.password,
                ),
            )
        owner.update(
            "INSERT INTO public.pages_source_certifications (incarnation_id, generation, evidence_ref) VALUES (?, ?, ?)",
            facts["incarnation_id"],
            facts["generation"],
            "budget-http",
        )
        return facts["incarnation_id"] as UUID
    }

    private fun seedReleasedPipeline(
        context: ApplicationContext,
        jdbc: JdbcOperations,
        workspaceId: UUID,
        actorId: UUID,
        dsName: String,
    ) {
        val tplId = "budget/items-query"
        val id = UUID.randomUUID()
        val sql = "SELECT item_id, title_col FROM budget_items ORDER BY item_id OFFSET :start_row LIMIT :fetch_rows"
        jdbc.update(
            "INSERT INTO templates (id, name, display_name, description, current_version, workspace_id, created_by) " +
                "VALUES (?, ?, 'Items', '', 1, ?, ?)",
            id,
            tplId,
            workspaceId,
            actorId,
        )
        jdbc.update(
            """
            INSERT INTO template_versions (template_id, version, engine, dialect, is_library, imports_json,
                body, body_hash, status, created_by, released_by, released_at)
            VALUES (?, 1, 'freemarker', 'POSTGRES', FALSE, '[]'::jsonb, ?, ?, 'RELEASED', ?, ?, NOW())
            """.trimIndent(),
            id,
            sql,
            PagesHostDispatchBudgetSeeding.sha256Hex(sql.toByteArray()),
            actorId,
            actorId,
        )
        val pipeName = "budget/items"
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
        context.getBean(PipelineRepository::class.java).create(
            workspaceId = workspaceId,
            pipeline = NewPipeline(UUID.randomUUID(), pipeName, "Items Paged", "Items paged", actorId),
            bodyJson = pipeBodyJson,
            createdBy = actorId,
            lifecycle = CreateLifecycle.RELEASED,
            via = WriteSurface.SESSION,
        )
    }
}
