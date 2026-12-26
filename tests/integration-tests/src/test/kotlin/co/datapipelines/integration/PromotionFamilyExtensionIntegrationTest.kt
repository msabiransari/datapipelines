package co.datapipelines.integration

import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.auth.ApiKeyKind
import co.datapipelines.auth.AuthMethod
import co.datapipelines.auth.AuthenticatedPrincipal
import co.datapipelines.auth.KeyRole
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.SaveContext
import co.datapipelines.dependencies.SaveOutcome
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.web.api.ApiException
import co.datapipelines.web.pipelines.GenericPromotionStep
import co.datapipelines.web.pipelines.PromotionWire
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.context.ApplicationContext
import org.springframework.dao.DataAccessException
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.io.File
import java.sql.SQLException
import java.time.Duration
import java.time.Instant
import java.util.ServiceLoader
import java.util.UUID
import java.util.zip.ZipFile
import javax.sql.DataSource

/**
 * #1290 P01a A4, D1 and D3 — the booted application's promotion engine over PostgreSQL, signed in as the restricted runtime
 * login of V70, with each extension family found by `ServiceLoader` joined to its registry.
 *
 * The extension's two tables are made by the migration login and granted DML alone, then dropped; every read, walk and save goes
 * through the application's own `dataSource` and transaction manager. No type of an extension module is named. An object id of a
 * built-in family is global, so the source's built-in rows are taken away before the same objects are saved in the target
 * workspace of the one database.
 */
class PromotionFamilyExtensionIntegrationTest : SharedOneProviderNoSchedulerE2eBase() {
    @Autowired private lateinit var context: ApplicationContext

    private val mapper = ObjectMapper()
    private val dataSource by lazy { context.getBean("dataSource", DataSource::class.java) }
    private val jdbc by lazy { JdbcTemplate(dataSource) }
    private val migrator by lazy { login(MetadataLogins.MIGRATOR) }
    private val owner by lazy { login(SharedE2e.postgres.username) }
    private val registry by lazy { context.getBean(PromotableFamilyRegistry::class.java) }
    private val transactions by lazy {
        TransactionTemplate(context.getBean("metadataTransactionManager", PlatformTransactionManager::class.java))
    }

    @Test
    fun `an extension family travels through the application's engine and tables its runtime login cannot define`() {
        jdbc.queryForObject("SELECT current_user", String::class.java) shouldBe MetadataLogins.RUNTIME
        val refused = shouldThrow<DataAccessException> { jdbc.execute("CREATE TABLE forbidden_runtime_ddl (id INT)") }
        (refused.rootCause as SQLException).sqlState shouldBe INSUFFICIENT_PRIVILEGE

        for (spi in spis()) {
            val spec = spi.fixtureSpec()
            provisionTables(spec.tableName, spec.versionsTableName)
            try {
                val scene = Scene(spi)
                verifyListing(scene)
                verifyPlanning(scene)
                val steps = scene.engine.stepsOf(scene.planned())
                forgetBuiltIns(scene.source)
                verifyInstall(scene, steps)
                val step = steps.single { it.family == scene.family && it.entries.first().key == scene.key }
                verifyReplay(scene, step)
                verifyDrift(scene, step)
            } finally {
                dropTables(spec.tableName, spec.versionsTableName)
            }
        }
    }

    /** Two keys one delimiter would confuse are two rows, read from the registered storage and named by the family. */
    private fun verifyListing(scene: Scene) {
        val view = scene.engine.view()
        val keys = view.candidates(scene.family).map { LogicalObjectKey(it.keyComponents) }
        keys shouldContainExactlyInAnyOrder listOf(scene.key, scene.other)
        view.familyLabels[scene.family] shouldBe scene.typed.descriptor.label
        view.familyPluralLabels[scene.family] shouldBe scene.typed.descriptor.pluralLabel
    }

    /** The target's own datasource first; then the pinned pipeline before its pinning family, only up to the pinned release. */
    private fun verifyPlanning(scene: Scene) {
        val refused = shouldThrow<ApiException> { scene.planned() }
        refused.code shouldBe "pipeline.promotion.missing_datasources"
        refused.message shouldContain scene.warehouse
        grant(scene.warehouse, scene.target)

        val plan = scene.planned()

        plan.steps.map { it.family } shouldContainExactly listOf(FamilyKey.TEMPLATE, FamilyKey.PIPELINE, scene.family, scene.family)
        val pipeline = plan.steps[1].releases
        pipeline.map { it.id to it.version } shouldContainExactly (1..scene.pinned).map { scene.pipeline.toString() to it }
        plan.steps.drop(2).flatMap { step -> step.releases.flatMap { it.pins } }.toSet().single().let { pin ->
            listOf(pin.family, pin.id, pin.version, pin.bodyHash) shouldBe
                listOf(FamilyKey.PIPELINE, scene.pipeline.toString(), scene.pinned, pipeline.last().bodyHash)
        }
    }

    /** The family's releases one step each: a first install serves what it installs, a later release moves no pointer. */
    private fun verifyInstall(
        scene: Scene,
        steps: List<GenericPromotionStep>,
    ) {
        val sent =
            steps.flatMap { step ->
                if (step.family ==
                    scene.family
                ) {
                    step.entries.map { step.copy(entries = listOf(it)) }
                } else {
                    listOf(step)
                }
            }
        val receipts = sent.map { scene.engine.receiver.applyGenericStep(it, scene.peer) }

        val extensionObjects =
            receipts
                .filter { it.family == scene.family.wire }
                .flatMap { it.objects }
        withClue("$extensionObjects") {
            extensionObjects.groupBy({ LogicalObjectKey(it.identity).encode() }, {
                it.objectCreated to
                    it.outcomes.map { o ->
                        o.result
                    }
            }) shouldBe
                mapOf(
                    scene.key.encode() to listOf(true to listOf(PromotionWire.RESULT_ADDED), false to listOf(PromotionWire.RESULT_ADDED)),
                    scene.other.encode() to listOf(true to listOf(PromotionWire.RESULT_ADDED)),
                )
        }
        scene.storedRows().size shouldBe scene.spec.sampleRecords.size
        auditedWithin(steps.first().runId, sent.size)
    }

    private fun verifyReplay(
        scene: Scene,
        step: GenericPromotionStep,
    ) {
        scene.bridge.inserts.set(0)
        scene.bridge.prechecks.set(0)
        val before = scene.storedRows()

        val again =
            scene.engine.receiver
                .applyGenericStep(step, scene.peer)
                .objects
                .single()

        again.objectCreated shouldBe false
        again.outcomes.map { it.result }.toSet() shouldBe setOf(PromotionWire.RESULT_UNCHANGED)
        (scene.bridge.inserts.get() to scene.bridge.prechecks.get()) shouldBe (0 to 0)
        scene.storedRows() shouldBe before
    }

    /** The same number with another body, under that body's own valid hash. */
    private fun verifyDrift(
        scene: Scene,
        step: GenericPromotionStep,
    ) {
        val before = scene.storedRows()
        val first = step.entries.first()
        val changed = (mapper.readTree(first.payloadBytes) as ObjectNode).put("expression", "amount > 999")
        val definition = scene.typed.decode(mapper.writeValueAsBytes(changed), first.formatVersion)
        val drifted =
            first.copy(
                bodyHash = scene.typed.digest(definition, first.formatVersion),
                payloadBytes = scene.typed.encode(definition, first.formatVersion),
            )

        val refused =
            shouldThrow<ApiException> { scene.engine.receiver.applyGenericStep(step.copy(entries = listOf(drifted)), scene.peer) }

        refused.code shouldBe scene.typed.descriptor.conflictCode()
        scene.storedRows() shouldBe before
        scene.bridge.inserts.get() shouldBe 0
    }

    /** D1: each System family of the live registry reads a stored release and saves it again in a workspace that has none. */
    @Test
    fun `all eight System families read, encode and save a release through the live registry`() {
        val actor = newUser()
        val source = newWorkspace(actor).first
        val target = newWorkspace(actor).first
        listOf(source, target).forEach { grantParityDatasource(it, actor) }
        val entries = builtInEntries()
        entries.map { it.first } shouldContainExactly registry.portableKeys

        val read =
            entries.map { (key, entry) ->
                val family = typed(registry.requirePortable(key))
                val definition = decodeFixture(family, entry)
                save(family, source, definition, entry["body_hash"].asText(), actor).shouldBeInstanceOf<SaveOutcome.Added>()
                val identity = keyOf(family, source, definition)
                family to checkNotNull(family.storage).readReleased(OwnerScope.Workspace(source), identity, FIRST).shouldNotBeNull()
            }
        forgetBuiltIns(source)

        read.zip(entries).forEach { (pair, sent) ->
            val (family, definition) = pair
            withClue(sent.first) {
                val encoded = family.encode(definition, FORMAT)
                val decoded = family.decode(encoded, FORMAT)
                val hash = sent.second["body_hash"].asText()
                family.digest(decoded, FORMAT) shouldBe hash
                save(family, target, decoded, hash, actor).shouldBeInstanceOf<SaveOutcome.Added>().objectCreated shouldBe true
                save(family, target, decoded, hash, actor).shouldBeInstanceOf<SaveOutcome.Unchanged>().servingVersion shouldBe FIRST
                save(family, target, decoded, "f".repeat(HASH_LENGTH), actor).shouldBeInstanceOf<SaveOutcome.Conflict>().code shouldBe
                    family.descriptor.conflictCode()
            }
        }
        VERSION_TABLES.forEach { (table, parent) -> withClue(table) { releasedRows(table, parent, target) shouldBe FIRST } }
    }

    @Test
    fun `built bootJar ships product classes and excludes test-only promotion extension classes and services`() {
        val bootJarPath = System.getProperty("dp.bootJar.path")
        bootJarPath.shouldNotBeNull()
        val entryNames =
            ZipFile(File(bootJarPath)).use { zip ->
                zip
                    .entries()
                    .asSequence()
                    .map { it.name }
                    .toList()
            }

        entryNames.filter { it.startsWith("BOOT-INF/classes/co/datapipelines/") && it.endsWith(".class") }.shouldNotBeEmpty()
        entryNames.filter { it.startsWith("BOOT-INF/lib/") && it.contains("web-") }.shouldNotBeEmpty()
        entryNames.filter { name -> EXTENSION_MARKS.any(name::contains) } shouldBe emptyList()
    }

    /** One extension family between two workspaces: its records released on the source, pinning a pipeline released there. */
    private inner class Scene(
        spi: PromotableExtensionTestSpi,
    ) {
        val spec = spi.fixtureSpec()
        val family = spi.declaration().key
        val key = spec.ambiguousKeyPair.first
        val other = spec.ambiguousKeyPair.second
        val pinned = spec.sampleRecords.first().pinnedPipelineVersion
        val warehouse = "${spec.sampleRecords.first().localRequirement.name}_${UUID.randomUUID().toString().take(SUFFIX)}"
        private val actor = newUser()
        val source = newWorkspace(actor).first
        private val targetWorkspace = newWorkspace(actor)
        val target = targetWorkspace.first
        val bridge = PostgresExtensionStorageBridge(family, NamedParameterJdbcTemplate(dataSource), spec.tableName, spec.versionsTableName)
        val typed = typed(spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge)))
        val engine = ExtensionPromotionEngine(context, spi, typed, bridge, source, targetWorkspace, actor)
        val peer = peerOf(actor)
        private val pipelineName = "test/ext/${spec.sampleRecords.first().pinnedPipelineName}"
        val pipeline: UUID = UUID.randomUUID()

        init {
            listOf(source, target).forEach { grantParityDatasource(it, actor) }
            registerDatasource(warehouse, actor)
            grant(warehouse, source)
            releasePipelines()
            spec.sampleRecords.forEach { record ->
                val definition = typed.decode(pinnedTo(record.payloadBytes), record.formatVersion)
                save(typed, source, definition, typed.digest(definition, record.formatVersion), actor)
            }
            bridge.inserts.set(0)
            bridge.prechecks.set(0)
        }

        fun planned() = engine.plan(mapOf(family to listOf(key.encode(), other.encode())))

        /** Both tables' rows of the target, hash and payload included. */
        fun storedRows(): List<String?> =
            jdbc.queryForList(
                """SELECT row_to_json(v)::text || o.current_version FROM "${spec.versionsTableName}" v JOIN "${spec.tableName}" o""" +
                    " USING (workspace_id, encoded_key) WHERE workspace_id = ? ORDER BY encoded_key, version_number",
                String::class.java,
                target,
            )

        /** The template and three releases of the pipeline, each through its System family's own save. */
        private fun releasePipelines() {
            val template = builtInEntries().first().second
            val templates = typed(registry.requirePortable(FamilyKey.TEMPLATE))
            val body = templates.decode(mapper.writeValueAsBytes(template), FORMAT)
            save(templates, source, body, template["body_hash"].asText(), actor)
            val pipelines = typed(registry.requirePortable(FamilyKey.PIPELINE))
            val document = builtInEntries().single { it.first == FamilyKey.PIPELINE }.second
            for (version in 1..RELEASED_PIPELINES) {
                document.put("id", pipeline.toString()).put("name", pipelineName)
                document.put("version", version).put("description", "v$version")
                val hash = pipelines.digest(pipelines.decode(mapper.writeValueAsBytes(document), FORMAT), FORMAT)
                document.put("body_hash", hash)
                save(pipelines, source, pipelines.decode(mapper.writeValueAsBytes(document), FORMAT), hash, actor)
            }
        }

        /** A record names its pipeline, its hash and its datasource by placeholders: the released ones take their places. */
        private fun pinnedTo(payload: ByteArray): ByteArray {
            val sql = "SELECT body_hash FROM pipeline_versions WHERE pipeline_id = ? AND version = ?"
            val record = mapper.readTree(payload) as ObjectNode
            record.put("pipeline_name", pipelineName).put("datasource_name", warehouse)
            record.put("pipeline_body_hash", jdbc.queryForObject(sql, String::class.java, pipeline, pinned))
            return mapper.writeValueAsBytes(record)
        }
    }

    /** As the engine saves: the checks of an absent release before the transaction, the lock and the write inside it. */
    @Suppress("LongParameterList") // one save: what, where, under which hash, by whom
    private fun save(
        family: PromotableFamily<Any>,
        workspace: UUID,
        definition: Any,
        hash: String,
        actor: UUID,
    ): SaveOutcome {
        val scope = OwnerScope.Workspace(workspace)
        val storage = checkNotNull(family.storage)
        val key = keyOf(family, workspace, definition)
        val version = family.version(definition)
        val absent = storage.findStoredVersion(scope, key, version) == null
        val prepared = if (absent) storage.precheckAbsent(scope, listOf(definition), actor).single() else null
        return checkNotNull(
            transactions.execute {
                storage.lockForSave(scope, listOf(key))
                storage.saveRelease(SaveContext(scope, actor, prepared), definition, hash).also {
                    if (it is SaveOutcome.Added) storage.setPointerIfNone(scope, key, version)
                }
            },
        )
    }

    private fun keyOf(
        family: PromotableFamily<Any>,
        workspace: UUID,
        definition: Any,
    ): ScopedObjectKey = family.identity(OwnerScope.Workspace(workspace), definition)

    @Suppress("UNCHECKED_CAST")
    private fun typed(family: PromotableFamily<*>) = family as PromotableFamily<Any>

    /** The six captured releases and two independently hashed design bodies, in the registry’s rank order. */
    private fun builtInEntries(): List<Pair<FamilyKey, ObjectNode>> {
        val entries: JsonNode = mapper.readTree(checkNotNull(javaClass.getResource("/promotion-step/six-families.json")).readBytes())
        val originals =
            entries
                .fields()
                .asSequence()
                .map { (name, row) -> FamilyKey(name) to row as ObjectNode }
                .toMap()
        val byKey = originals + designEntries()
        byKey.keys shouldBe registry.portableKeys.toSet()
        return registry.portableKeys.map { it to byKey.getValue(it) }
    }

    private val shape
        get() =
            """
            {"name":"FaqEntry","fields":[
            {"id":"question","label":"Question","type":"STRING","nullable":false},
            {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
            "projections":{"public":["question","answer"],"editor":["question","answer"]}}
            """.trimIndent()

    private val page
        get() =
            """
            {"name":"About","site":"community","route":"/safe","title":"About us",
            "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
            "theme":{"preset":"light"},"access_policy":"public-directory",
            "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
            "parameters":{},"bindings":{}}
            """.trimIndent()

    private fun decodeFixture(
        family: PromotableFamily<Any>,
        entry: ObjectNode,
    ): Any {
        val body = entry.deepCopy()
        if (family.descriptor.key.wire in setOf("shape", "page")) body.remove("body_hash")
        return family.decode(mapper.writeValueAsBytes(body), FORMAT)
    }

    private fun designEntries() =
        mapOf(
            FamilyKey("shape") to design(shape, "a30b53e21431373d59245322cf11918a23f7b680bfe823e68ddf529842233258"),
            FamilyKey("page") to design(page, "64b203fc700cae85d5384bd1aa0422815c114c3ca431182838e3291e4ec210c0"),
        )

    private fun design(
        body: String,
        digest: String,
    ): ObjectNode {
        val item = mapper.readTree("""{"definition":$body,"version":1,"pins":[]}""") as ObjectNode
        return item.put("body_hash", digest)
    }

    // ---- rows of the shared server ------------------------------------------------------------------------

    private fun newUser(): UUID =
        UUID.randomUUID().also { id ->
            jdbc.update(
                "INSERT INTO users (id, email, display_name, provider, provider_subject, is_active, is_admin)" +
                    " VALUES (?, ?, 'Promotion peer', 'test', ?, TRUE, FALSE)",
                id,
                "$id@promotion.invalid",
                id.toString(),
            )
        }

    private fun newWorkspace(createdBy: UUID): Pair<UUID, String> {
        val id = UUID.randomUUID()
        val name = "w${id.toString().replace("-", "").take(SUFFIX)}"
        jdbc.update("INSERT INTO workspaces (id, name, display_name, created_by) VALUES (?, ?, ?, ?)", id, name, name, createdBy)
        return id to name
    }

    private fun registerDatasource(
        name: String,
        createdBy: UUID,
    ) {
        jdbc.update(
            "INSERT INTO datasources (name, display_name, dialect, jdbc_url, credential_kind, created_by)" +
                " VALUES (?, ?, 'H2', 'jdbc:h2:mem:promotion_family', 'none', ?) ON CONFLICT (name) DO NOTHING",
            name,
            name,
            createdBy,
        )
    }

    private fun grant(
        datasource: String,
        workspace: UUID,
    ) {
        jdbc.update(
            "INSERT INTO datasource_workspaces (datasource_name, workspace_id, granted_by)" +
                " SELECT ?, id, created_by FROM workspaces WHERE id = ?",
            datasource,
            workspace,
        )
    }

    /** The datasource the recorded pipeline reads. */
    private fun grantParityDatasource(
        workspace: UUID,
        actor: UUID,
    ) {
        registerDatasource(RECORDED_DATASOURCE, actor)
        grant(RECORDED_DATASOURCE, workspace)
    }

    /** The built-in objects of [workspace] leave the shared database, as they are absent from any other server's. */
    private fun forgetBuiltIns(workspace: UUID) {
        VERSION_TABLES.entries.reversed().forEach { (versions, parent) ->
            val (table, column) = parent
            owner.update("UPDATE $table SET current_version = NULL WHERE workspace_id = ?", workspace)
            owner.update("DELETE FROM $versions WHERE $column IN (SELECT id FROM $table WHERE workspace_id = ?)", workspace)
            owner.update("DELETE FROM $table WHERE workspace_id = ?", workspace)
        }
    }

    private fun releasedRows(
        versions: String,
        parent: Pair<String, String>,
        workspace: UUID,
    ): Int? {
        val (table, column) = parent
        return jdbc.queryForObject(
            "SELECT count(*) FROM $versions v JOIN $table o ON o.id = v.$column" +
                " WHERE o.workspace_id = ? AND v.status = 'RELEASED' AND o.current_version = v.version",
            Int::class.java,
            workspace,
        )
    }

    /** The audit writer batches: its rows are waited for, then counted exactly. */
    private fun auditedWithin(
        runId: String,
        expected: Int,
    ) {
        val sql = "SELECT count(*) FROM audit_log WHERE event = 'auth.promotion.accepted' AND details_json ->> 'operation_id' = ?"
        val end = Instant.now().plus(AUDIT_WAIT)
        var counted = 0
        while (counted < expected && Instant.now().isBefore(end)) {
            counted = jdbc.queryForObject(sql, Int::class.java, runId) ?: 0
            if (counted < expected) Thread.sleep(POLL_MS)
        }
        withClue("accepted rows of the run") { counted shouldBe expected }
    }

    // ---- the extension's own tables -----------------------------------------------------------------------

    private fun provisionTables(
        objects: String,
        versions: String,
    ) {
        dropTables(objects, versions)
        migrator.execute(
            """CREATE TABLE "${identifier(objects)}" (workspace_id UUID NOT NULL, encoded_key TEXT NOT NULL, name TEXT NOT NULL,
               display_name TEXT NOT NULL, current_version INT NULL, PRIMARY KEY (workspace_id, encoded_key))""",
        )
        migrator.execute(
            """CREATE TABLE "${identifier(versions)}" (workspace_id UUID NOT NULL, encoded_key TEXT NOT NULL, version_number INT NOT NULL,
               name TEXT NOT NULL, display_name TEXT NOT NULL, body_hash TEXT NOT NULL, payload_bytes BYTEA NOT NULL,
               released_at TIMESTAMPTZ NOT NULL DEFAULT now(), created_by UUID NOT NULL,
               PRIMARY KEY (workspace_id, encoded_key, version_number),
               FOREIGN KEY (workspace_id, encoded_key) REFERENCES "${identifier(objects)}" (workspace_id, encoded_key))""",
        )
        migrator.execute("""REVOKE ALL ON "${identifier(objects)}", "${identifier(versions)}" FROM ${MetadataLogins.RUNTIME}""")
        migrator.execute(
            """GRANT SELECT, INSERT, UPDATE, DELETE ON "${identifier(objects)}", "${identifier(versions)}" TO ${MetadataLogins.RUNTIME}""",
        )
    }

    private fun dropTables(
        objects: String,
        versions: String,
    ) {
        migrator.execute("""DROP TABLE IF EXISTS "${identifier(versions)}"""")
        migrator.execute("""DROP TABLE IF EXISTS "${identifier(objects)}"""")
    }

    private fun identifier(name: String): String {
        require(Regex("[a-z][a-z0-9_]{0,62}").matches(name)) { "invalid SQL table identifier: '$name'" }
        return name
    }

    private fun login(user: String) = JdbcTemplate(DriverManagerDataSource(SharedE2e.postgres.jdbcUrl, user, SharedE2e.postgres.password))

    private fun peerOf(actor: UUID) =
        AuthenticatedPrincipal(
            userId = actor,
            email = "peer@keys.invalid",
            displayName = "peer",
            authMethod = AuthMethod.PROMOTION,
            keyId = "PEER00000001",
            keyKind = ApiKeyKind.SERVER,
            keyRole = KeyRole.PROMOTION_RECEIVER,
        )

    private fun spis(): List<PromotableExtensionTestSpi> =
        ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList().also { it.shouldNotBeEmpty() }

    private companion object {
        const val FORMAT = 1
        const val FIRST = 1
        const val RELEASED_PIPELINES = 3
        const val SUFFIX = 12
        const val HASH_LENGTH = 64
        const val INSUFFICIENT_PRIVILEGE = "42501"
        const val RECORDED_DATASOURCE = "parity_ds"
        const val POLL_MS = 100L
        val AUDIT_WAIT: Duration = Duration.ofSeconds(20)
        val EXTENSION_MARKS = listOf("promotion-test-family", "promotionfixture", "services/co.datapipelines.dependencies.Promotable")

        /** Each family's version table, in rank order, with its object table and the column that names the object. */
        val VERSION_TABLES =
            linkedMapOf(
                "template_versions" to ("templates" to "template_id"),
                "parameter_set_versions" to ("parameter_sets" to "parameter_set_id"),
                "pipeline_versions" to ("pipelines" to "pipeline_id"),
                "visualization_versions" to ("visualizations" to "visualization_id"),
                "dashboard_versions" to ("dashboards" to "dashboard_id"),
                "published_endpoint_versions" to ("published_endpoints" to "endpoint_id"),
                "shape_versions" to ("shapes" to "object_id"),
                "page_versions" to ("pages" to "object_id"),
            )
    }
}
