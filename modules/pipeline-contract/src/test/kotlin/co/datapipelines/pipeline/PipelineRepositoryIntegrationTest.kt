package co.datapipelines.pipeline

import co.datapipelines.pipeline.WriteSurface
import co.datapipelines.pipeline.inverse.InverseRequest
import co.datapipelines.pipeline.inverse.InverseScope
import co.datapipelines.pipeline.inverse.InverseSql
import co.datapipelines.typesystem.DatapipelinesException
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * [PipelineRepository] against a real Postgres running the **shipped** schema.
 *
 * ## Why the migration is executed rather than run through Flyway
 *
 * module-structure §3.1 rule 2: "The Flyway dependency (`flyway-core` +
 * `flyway-database-postgresql`) and every migration script under
 * `src/main/resources/db/migration/` live in `app` only. Domain modules read and write
 * tables; they never create or alter them." Adding Flyway here — even as a test dependency —
 * would put a schema-creation tool in a module the rule says must not have one.
 *
 * So the test reads `app`'s real migrations off disk and executes them in version order. They
 * are the same files the application migrates with: change the DDL and this test runs the new
 * DDL, or fails because a file moved. What it deliberately does *not* prove is that Flyway can
 * apply them (checksums, transactional wrapping, the advisory lock) — that belongs to `app`'s
 * own suite, where the dependency lives.
 *
 * ## Container lifetime
 *
 * The module's ONE shared container ([SharedPostgres]), truncated before each test. Per
 * the shared-test-container discipline the project already follows: each spec cleans the
 * tables it touches, in FK order, rather than dropping the schema.
 *
 * `LargeClass` is suppressed: this suite is the repository's contract in one place — CRUD,
 * concurrency, and the version lifecycle (V6) read against the SAME shipped schema and
 * fixtures; splitting it would scatter one table's invariants across files, the exact
 * argument `PipelineRepository` itself makes.
 */
@Suppress("LargeClass")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelineRepositoryIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var repository: PipelineRepository
    private lateinit var owner: UUID

    private val serializer = PipelineSerializer()

    /**
     * Binds the JDBC template to the module's shared, already-migrated container — the
     * migrations are applied once per JVM by [SharedPostgres], not per class.
     *
     * **Pooled** (round 062): every statement this template runs is a fixture write or a
     * read whose outcome does not depend on which physical connection carried it, and the
     * unpooled source charged each one a fresh connect + authentication handshake. The two
     * concurrency tests below do NOT use this template — they build their own repositories on
     * [dataSource], which is unpooled precisely so their two writers race.
     */
    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.pooledDataSource())
    }

    @BeforeEach
    fun setUp() {
        repository = PipelineRepository(jdbc)
        // pipeline_versions cascades from pipelines; users is the FK parent of both.
        // The CASCADE also reaches workspaces (created_by), so the V4-seeded `default`
        // workspace the repository pins is re-seeded after every truncate.
        SharedPostgres.ownerJdbc.execute("TRUNCATE pipelines, users CASCADE")
        jdbc.jdbcTemplate.execute(
            "INSERT INTO workspaces (id, name, display_name)" +
                " VALUES ('defa0000-0000-0000-0000-000000000001', 'default', 'Default')",
        )
        owner = insertUser()
    }

    @Test
    fun `create inserts the pipeline and version 1 together, returning what the database stored`() {
        val body = Fixtures.pipeline()

        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        record.currentVersion shouldBe 1
        record.name shouldBe "test/monthly_revenue"
        // Server-generated, not asserted from a hand-built object (metadata-db §6.1).
        record.createdAt shouldNotBe null
        repository.findVersionBody(WORKSPACE_ID, record.id, 1) shouldNotBe null
    }

    @Test
    fun `the DRAFT create lands version 1 as a draft with a null pointer, and the RELEASED create does not`() {
        // The two halves of D55 asserted against the DATABASE, side by side: the authoring create
        // and the import create differ in exactly two stored facts, and both are read back from
        // the row rather than from what the caller passed.
        val body = Fixtures.pipeline()
        val drafted =
            repository.create(
                WORKSPACE_ID,
                NewPipeline.from(body, owner),
                serializer.write(body),
                owner,
                CreateLifecycle.DRAFT,
                WriteSurface.SESSION,
            )
        val released =
            repository.create(
                WORKSPACE_ID,
                NewPipeline.from(Fixtures.pipeline(name = "test/imported"), owner),
                serializer.write(Fixtures.pipeline(name = "test/imported")),
                owner,
                CreateLifecycle.RELEASED,
                WriteSurface.SESSION,
            )

        withClue("authoring: version 1 is a DRAFT and nothing is released") {
            drafted.currentVersion.shouldBeNull()
            val detail = checkNotNull(repository.findDraftDetail(WORKSPACE_ID, drafted.id))
            detail.version shouldBe 1
            detail.status shouldBe PipelineVersionStatus.DRAFT
            withClue("stamped like any other draft write, so the 409 details are honest from the start") {
                detail.updatedBy shouldBe owner
                detail.updatedAt shouldNotBe null
                detail.releasedAt.shouldBeNull()
                detail.releasedBy.shouldBeNull()
            }
            repository.findCurrentVersionDetail(WORKSPACE_ID, drafted.id).shouldBeNull()
            withClue("a never-released pipeline has no released body to read") {
                repository.findLatestBody(WORKSPACE_ID, drafted.id).shouldBeNull()
            }
        }
        withClue("the import path: version 1 is RELEASED and the pointer names it") {
            released.currentVersion shouldBe 1
            repository.findDraftDetail(WORKSPACE_ID, released.id).shouldBeNull()
            checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, released.id)).status shouldBe
                PipelineVersionStatus.RELEASED
        }
    }

    @Test
    fun `appendReleasedVersion onto a never-released pipeline allocates past the draft and sets the pointer`() {
        // D60/D55: allocation is max(version) + 1 — never pointer arithmetic (the NULL
        // pointer of a never-released pipeline once made `current_version + 1` compute NULL,
        // the defect the old COALESCE fixed) — and the FIRST import onto a current-less
        // entity sets the pointer.
        val body = Fixtures.pipeline()
        val record =
            repository.create(
                WORKSPACE_ID,
                NewPipeline.from(body, owner),
                serializer.write(body),
                owner,
                CreateLifecycle.DRAFT,
                WriteSurface.SESSION,
            )

        val appended = checkNotNull(repository.appendReleasedVersion(WORKSPACE_ID, record.id, body, serializer.write(body), owner))

        withClue("allocation read the MAX (the draft's 1), not the NULL pointer") {
            appended.currentVersion shouldBe 2
        }
        repository.listVersions(WORKSPACE_ID, record.id).map { it.version } shouldContainExactly listOf(2, 1)
    }

    @Test
    fun `the stored body round-trips through the deserializer`() {
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        val stored = PipelineDeserializer().readOrThrow(checkNotNull(repository.findLatestBody(WORKSPACE_ID, record.id)))

        stored shouldBe body
    }

    @Test
    fun `appendReleasedVersion appends a new RELEASED version and bumps current_version`() {
        // The version-less import path (versioning §9.2: allocate-next-local). The PUT path
        // goes through createDraft/writeDraft — see the lifecycle tests below.
        val v1 = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(v1, owner), serializer.write(v1), owner)
        val v2 =
            v1.copy(
                displayName = "Monthly Revenue v2",
                nodes = v1.nodes + Fixtures.node(id = "extra", output = NodeOutput.Tempdb("stg_extra")),
            )

        val updated = checkNotNull(repository.appendReleasedVersion(WORKSPACE_ID, record.id, v2, serializer.write(v2), owner))

        withClue("D60: a subsequent import never moves the existing pointer — the human switches") {
            updated.currentVersion shouldBe 1
            // …and index metadata rides the pointer, not the number: the row still describes v1.
            updated.displayName shouldBe "Monthly Revenue"
        }
        repository.listVersions(WORKSPACE_ID, record.id).map { it.version } shouldContainExactly listOf(2, 1)
        withClue("the manual switch is what moves the pointer onto the imported release") {
            checkNotNull(repository.switchCurrent(WORKSPACE_ID, record.id, 2, draftEligible = true))
            repository.findById(WORKSPACE_ID, record.id)?.currentVersion shouldBe 2
        }
        repository.listVersions(WORKSPACE_ID, record.id).map { it.status } shouldContainExactly
            listOf(PipelineVersionStatus.RELEASED, PipelineVersionStatus.RELEASED)
        // Version 1's body is untouched — RELEASED rows are never UPDATEd (§3.1).
        PipelineDeserializer().readOrThrow(checkNotNull(repository.findVersionBody(WORKSPACE_ID, record.id, 1))) shouldBe v1
        PipelineDeserializer().readOrThrow(checkNotNull(repository.findVersionBody(WORKSPACE_ID, record.id, 2))) shouldBe v2
    }

    @Test
    fun `appendReleasedVersion sets updated_at, because this schema has no triggers`() {
        // metadata-db §2: every UPDATE on pipelines sets updated_at in its own SET clause.
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        val updated = checkNotNull(repository.appendReleasedVersion(WORKSPACE_ID, record.id, body, serializer.write(body), owner))

        // Strictly greater, not `>=`. A repository method that forgot `updated_at = NOW()`
        // leaves the INSERT default in place, which satisfies `>=` — so the old assertion could
        // not fail, and the rule metadata-db §2 calls "a bug in the repository method" was
        // untested. NOW() is transaction-start time and these are two separate statements.
        (updated.updatedAt > record.updatedAt) shouldBe true
        updated.createdAt shouldBe record.createdAt
    }

    @Test
    fun `appendReleasedVersion on an unknown id returns null and writes nothing`() {
        val body = Fixtures.pipeline()

        repository.appendReleasedVersion(WORKSPACE_ID, UUID.randomUUID(), body, serializer.write(body), owner).shouldBeNull()

        countRows("pipeline_versions") shouldBe 0
    }

    // -------------------------------------------------------------------------------------
    // 067 — the pipeline tree: one level per request, folders derived from name prefixes
    // -------------------------------------------------------------------------------------

    @Test
    fun `listFolder returns ONE level - the root's folders with counts and its flat leaves`() {
        seed(
            "nyc/mobility/revenue_by_borough",
            "nyc/mobility/mobility_briefing",
            "nyc/weather/rain_vs_dry",
            "trade/fx/imports_in_partner_currency",
            "legacy_flat_name",
        )

        val root = repository.listFolder(WORKSPACE_ID, prefix = null)

        // Folders are the FIRST segment of every multi-segment name, counted over the whole
        // subtree beneath them — never a subtree of rows.
        root.folders.map { it.path to it.pipelineCount } shouldContainExactly listOf("nyc" to 3, "trade" to 1)
        root.folders.map { it.segment } shouldContainExactly listOf("nyc", "trade")
        // A flat legacy name has no first-segment-plus-remainder, so it is a root LEAF.
        root.pipelines.map { it.name } shouldContainExactly listOf("legacy_flat_name")
        root.total shouldBe 1
        root.hasMore shouldBe false
        root.foldersTruncated shouldBe false

        // …and one level down is exactly that folder's children — never the root's, never the
        // grandchildren's rows.
        val nyc = repository.listFolder(WORKSPACE_ID, prefix = "nyc")
        nyc.folders.map { it.path to it.pipelineCount } shouldContainExactly listOf("nyc/mobility" to 2, "nyc/weather" to 1)
        nyc.pipelines.shouldBeEmpty()

        val mobility = repository.listFolder(WORKSPACE_ID, prefix = "nyc/mobility")
        mobility.folders.shouldBeEmpty()
        mobility.pipelines.map { it.name } shouldContainExactly
            listOf("nyc/mobility/mobility_briefing", "nyc/mobility/revenue_by_borough")
        mobility.total shouldBe 2
    }

    @Test
    fun `a pipeline named exactly like another's folder prefix is a leaf beside that folder, neither shadowing the other`() {
        // §4.3: folders have no identity, so `a/b` (a pipeline) and `a/b/c` (a pipeline under a
        // virtual folder `a/b`) coexist. The level must show BOTH — a leaf `b` and a folder `b`.
        seed("a/b", "a/b/c", "a/b/d")

        val level = repository.listFolder(WORKSPACE_ID, prefix = "a")

        level.folders.map { it.segment to it.pipelineCount } shouldContainExactly listOf("b" to 2)
        level.pipelines.map { it.name } shouldContainExactly listOf("a/b")
        // And the folder's own level is the two children, with the leaf `a/b` absent from it.
        repository.listFolder(WORKSPACE_ID, prefix = "a/b").pipelines.map { it.name } shouldContainExactly listOf("a/b/c", "a/b/d")
    }

    @Test
    fun `an empty folder is unrepresentable - a soft-deleted subtree takes its folder with it`() {
        seed("nyc/mobility/only_one")
        val record = checkNotNull(repository.findByName(WORKSPACE_ID, "nyc/mobility/only_one"))

        repository.listFolder(WORKSPACE_ID).folders.map { it.path } shouldContainExactly listOf("nyc")

        discardOnlyRelease(record)

        repository.listFolder(WORKSPACE_ID).folders.shouldBeEmpty()
    }

    @Test
    fun `a prefix's own LIKE metacharacters scope to it, not to everything`() {
        // The prefix is bound AND escaped: a folder literally named `100%_off` must not match
        // every name in the workspace.
        seed("100%_off/report", "other/report")

        val level = repository.listFolder(WORKSPACE_ID, prefix = "100%_off")

        level.pipelines.map { it.name } shouldContainExactly listOf("100%_off/report")
    }

    @Test
    fun `a level pages its leaves with a truthful total and an honest hasMore`() {
        seed(*(1..5).map { "nyc/mobility/p$it" }.toTypedArray())

        val first = repository.listFolder(WORKSPACE_ID, prefix = "nyc/mobility", offset = 0, limit = 2)
        val last = repository.listFolder(WORKSPACE_ID, prefix = "nyc/mobility", offset = 4, limit = 2)

        first.pipelines.map { it.name } shouldContainExactly listOf("nyc/mobility/p1", "nyc/mobility/p2")
        first.total shouldBe 5
        first.hasMore shouldBe true
        last.pipelines.map { it.name } shouldContainExactly listOf("nyc/mobility/p5")
        last.total shouldBe 5
        last.hasMore shouldBe false
    }

    @Test
    fun `another workspace's tree is invisible`() {
        seed("nyc/mobility/mine")
        val otherWorkspace = insertWorkspace("other")
        jdbc.jdbcTemplate.update(
            "INSERT INTO pipelines (name, display_name, description, owner_id, current_version, workspace_id)" +
                " VALUES ('nyc/mobility/theirs', 'Theirs', 'd', '" + owner + "', 1, '" + otherWorkspace + "')",
        )

        repository.listFolder(WORKSPACE_ID, prefix = "nyc/mobility").pipelines.map { it.name } shouldContainExactly
            listOf("nyc/mobility/mine")
    }

    /**
     * 101's replacement for the old `softDelete` in these tests: discard the entity's ONLY
     * release through the real verb (development posture, no pins), which lands the entity
     * at DISCARDED with a NULL pointer — the derived state every former is_deleted
     * assertion meant.
     */
    private fun discardOnlyRelease(record: PipelineRecord) {
        checkNotNull(
            repository.discardVersion(
                WORKSPACE_ID,
                record.id,
                record.name,
                checkNotNull(record.currentVersion),
                owner,
                draftEligible = true,
            ),
        )
    }

    private fun seed(vararg names: String) {
        names.forEach { name ->
            val body = Fixtures.pipeline(name = name)
            repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)
        }
    }

    private fun insertWorkspace(name: String): UUID {
        val id = UUID.randomUUID()
        jdbc.jdbcTemplate.update(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('" + id + "', '" + name + "', '" + name + "')",
        )
        return id
    }

    @Test
    fun `findById and findByName both skip soft-deleted pipelines`() {
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        repository.findById(WORKSPACE_ID, record.id) shouldBe record
        repository.findByName(WORKSPACE_ID, "test/monthly_revenue") shouldBe record

        discardOnlyRelease(record)

        repository.findById(WORKSPACE_ID, record.id).shouldBeNull()
        repository.findByName(WORKSPACE_ID, "test/monthly_revenue").shouldBeNull()
        // The row survives (DISCARDED, restore-able), so the name stays taken (D59).
        countRows("pipelines") shouldBe 1
    }

    @Test
    fun `findAll filters by owner and lists live pipelines only`() {
        val other = insertUser(email = "other@example.com", subject = "sub-2")
        val a = Fixtures.pipeline(name = "pipeline_a")
        val b = Fixtures.pipeline(name = "pipeline_b")
        val c = Fixtures.pipeline(name = "pipeline_c")
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(a, owner), serializer.write(a), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(b, other), serializer.write(b), other)
        val deleted = repository.createReleased(WORKSPACE_ID, NewPipeline.from(c, owner), serializer.write(c), owner)
        discardOnlyRelease(deleted)

        repository.findAll(WORKSPACE_ID).map { it.name } shouldContainExactly listOf("pipeline_b", "pipeline_a")
        repository.findAll(WORKSPACE_ID, owner).map { it.name } shouldContainExactly listOf("pipeline_a")
    }

    @Test
    fun `findAll paginates with limit and offset at the SQL level`() {
        val a = Fixtures.pipeline(name = "pipeline_a")
        val b = Fixtures.pipeline(name = "pipeline_b")
        val c = Fixtures.pipeline(name = "pipeline_c")
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(a, owner), serializer.write(a), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(b, owner), serializer.write(b), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(c, owner), serializer.write(c), owner)

        repository.findAll(WORKSPACE_ID, null, limit = 2, offset = 0).map { it.name } shouldContainExactly
            listOf("pipeline_c", "pipeline_b")
        repository.findAll(WORKSPACE_ID, null, limit = 2, offset = 2).map { it.name } shouldContainExactly listOf("pipeline_a")
        repository.findAll(WORKSPACE_ID, null, limit = 1, offset = 1).map { it.name } shouldContainExactly listOf("pipeline_b")
        repository.findAll(WORKSPACE_ID, null, limit = 5, offset = 0).size shouldBe 3
    }

    @Test
    fun `findAllByDatasource returns only pipelines whose current body references the datasource`() {
        val bodyPg = Fixtures.pipeline(name = "pg_pipeline", nodes = listOf(Fixtures.node(source = "pg-prod")))
        val bodyMysql = Fixtures.pipeline(name = "mysql_pipeline", nodes = listOf(Fixtures.node(source = "mysql-prod")))
        val outputNode =
            Fixtures.node(
                source = "tempdb",
                output = NodeOutput.Datasource("pg-warehouse", "cache", WriteMode.REPLACE),
            )
        val bodyOutput =
            Fixtures.pipeline(
                name = "output_ds",
                nodes = listOf(outputNode),
            )
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(bodyPg, owner), serializer.write(bodyPg), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(bodyMysql, owner), serializer.write(bodyMysql), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(bodyOutput, owner), serializer.write(bodyOutput), owner)

        repository.findAllByDatasource(WORKSPACE_ID, "pg-prod").map { it.name } shouldContainExactly listOf("pg_pipeline")
        repository.findAllByDatasource(WORKSPACE_ID, "mysql-prod").map { it.name } shouldContainExactly listOf("mysql_pipeline")
        repository.findAllByDatasource(WORKSPACE_ID, "pg-warehouse").map { it.name } shouldContainExactly listOf("output_ds")
        repository.findAllByDatasource(WORKSPACE_ID, "nonexistent") shouldContainExactly emptyList()
    }

    /**
     * 061/T79 — the delete-guard miss, reproduced mechanically then closed.
     *
     * A pipeline released at v1 against `pg-retired`, then released at v2 without it. v1 is
     * immutable and still executable by explicit version, so its reference is live — but the
     * listing scan joins `current_version` only and reports NOTHING, which is what let a
     * delete succeed and that version's next execution fail at connect.
     *
     * The two assertions are the whole finding: the same fixture, the old scan blind and the
     * new one seeing it, with the version the operator has to go and edit.
     */
    @Test
    fun `a datasource referenced ONLY by a historical version is invisible to the listing scan and visible to the any-version scan`() {
        val v1 = Fixtures.pipeline(name = "retiring", nodes = listOf(Fixtures.node(id = "extract", source = "pg-retired")))
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(v1, owner), serializer.write(v1), owner)
        val releasedHash = checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, record.id)).bodyHash
        val v2 = v1.copy(nodes = listOf(Fixtures.node(id = "extract", source = "pg-current")))
        val draft =
            checkNotNull(repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v2), releasedHash, owner, WriteSurface.SESSION))
        checkNotNull(
            repository.releaseDraft(WORKSPACE_ID, record.id, v2.name, v2.displayName, v2.description, draft.bodyHash, owner),
        )

        // RED on the current join: the guard that shipped saw nothing here and allowed the delete.
        repository.findAllByDatasource(WORKSPACE_ID, "pg-retired") shouldContainExactly emptyList()

        // GREEN on the any-version scan: the reference, the node, and the version carrying it.
        val refs = repository.findAnyVersionDatasourceRefs(WORKSPACE_ID, "pg-retired")
        refs.map { it.pipelineName to it.pipelineVersion to it.nodeId } shouldContainExactly
            listOf("retiring" to 1 to "extract")
        refs.single().versionStatus shouldBe PipelineVersionStatus.RELEASED
    }

    /**
     * The any-version scan sees the two node shapes the listing scan knows — a node's `source`
     * and a node's `output.datasource` — across every stored version, and excludes soft-deleted
     * pipelines for the same reason the template scan does: they can no longer execute, so
     * their references are inert.
     */
    @Test
    fun `the any-version datasource scan covers source and output, every version, live pipelines only`() {
        val reader = Fixtures.pipeline(name = "reader", nodes = listOf(Fixtures.node(id = "n1", source = "pg-prod")))
        val writer =
            Fixtures.pipeline(
                name = "writer",
                nodes =
                    listOf(
                        Fixtures.node(
                            id = "n1",
                            source = "tempdb",
                            output = NodeOutput.Datasource("pg-prod", "cache", WriteMode.REPLACE),
                        ),
                    ),
            )
        val gone = Fixtures.pipeline(name = "gone", nodes = listOf(Fixtures.node(id = "n1", source = "pg-prod")))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(reader, owner), serializer.write(reader), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(writer, owner), serializer.write(writer), owner)
        val goneRecord = repository.createReleased(WORKSPACE_ID, NewPipeline.from(gone, owner), serializer.write(gone), owner)
        discardOnlyRelease(goneRecord)

        repository.findAnyVersionDatasourceRefs(WORKSPACE_ID, "pg-prod").map { it.pipelineName } shouldContainExactly
            listOf("reader", "writer")
        // `tempdb` is the reserved literal, not a datasource — it can never match one by name. #877: the scan is the
        // inverse arm, which follows the outgoing extraction's rule (`DatasourceEdges.ofPipeline` never emits `tempdb`),
        // so the reserved literal is no reference in either direction (it was a textual match before).
        repository.findAnyVersionDatasourceRefs(WORKSPACE_ID, "tempdb") shouldContainExactly emptyList()
        repository.findAnyVersionDatasourceRefs(WORKSPACE_ID, "never-used") shouldContainExactly emptyList()
    }

    @Test
    fun `findAllByDatasource respects limit and offset`() {
        val a = Fixtures.pipeline(name = "a", nodes = listOf(Fixtures.node(source = "pg-prod")))
        val b = Fixtures.pipeline(name = "b", nodes = listOf(Fixtures.node(source = "pg-prod")))
        val c = Fixtures.pipeline(name = "c", nodes = listOf(Fixtures.node(source = "pg-prod")))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(a, owner), serializer.write(a), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(b, owner), serializer.write(b), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(c, owner), serializer.write(c), owner)

        repository.findAllByDatasource(WORKSPACE_ID, "pg-prod", limit = 2, offset = 0).map { it.name } shouldContainExactly listOf("c", "b")
        repository.findAllByDatasource(WORKSPACE_ID, "pg-prod", limit = 2, offset = 2).map { it.name } shouldContainExactly listOf("a")
    }

    @Test
    fun `findAllByDatasource with owner filter scopes to that owner`() {
        val other = insertUser(email = "other@example.com", subject = "sub-2")
        val mine = Fixtures.pipeline(name = "mine", nodes = listOf(Fixtures.node(source = "pg-prod")))
        val theirs = Fixtures.pipeline(name = "theirs", nodes = listOf(Fixtures.node(source = "pg-prod")))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(mine, owner), serializer.write(mine), owner)
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(theirs, other), serializer.write(theirs), other)

        repository.findAllByDatasource(WORKSPACE_ID, "pg-prod", ownerId = owner).map { it.name } shouldContainExactly listOf("mine")
        repository.findAllByDatasource(WORKSPACE_ID, "pg-prod").map { it.name } shouldContainExactly listOf("theirs", "mine")
    }

    @Test
    fun `countAll returns the number of live pipelines`() {
        repository.countAll(WORKSPACE_ID) shouldBe 0

        repository.createReleased(
            WORKSPACE_ID,
            NewPipeline.from(Fixtures.pipeline(name = "a"), owner),
            serializer.write(Fixtures.pipeline(name = "a")),
            owner,
        )
        repository.countAll(WORKSPACE_ID) shouldBe 1

        repository.createReleased(
            WORKSPACE_ID,
            NewPipeline.from(Fixtures.pipeline(name = "b"), owner),
            serializer.write(Fixtures.pipeline(name = "b")),
            owner,
        )
        repository.countAll(WORKSPACE_ID) shouldBe 2

        val bodyC = Fixtures.pipeline(name = "c")
        val deleted = repository.createReleased(WORKSPACE_ID, NewPipeline.from(bodyC, owner), serializer.write(bodyC), owner)
        discardOnlyRelease(deleted)
        repository.countAll(WORKSPACE_ID) shouldBe 2
    }

    @Test
    fun `an unknown version body reads as null, not as an exception`() {
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        repository.findVersionBody(WORKSPACE_ID, record.id, 99).shouldBeNull()
        repository.findLatestBody(WORKSPACE_ID, UUID.randomUUID()).shouldBeNull()
        repository.listVersions(WORKSPACE_ID, UUID.randomUUID()) shouldContainExactly emptyList()
    }

    @Test
    fun `creating a second pipeline with a taken name raises duplicate_name`() {
        val body = Fixtures.pipeline()
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        val thrown =
            shouldThrow<DatapipelinesException> {
                repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)
            }

        thrown.code shouldBe PipelineErrorCodes.Validation.DUPLICATE_NAME
        thrown.details["name"] shouldBe "test/monthly_revenue"
        // Nothing partially written: the CTE is one statement.
        countRows("pipelines") shouldBe 1
        countRows("pipeline_versions") shouldBe 1
    }

    @Test
    fun `an import never renames a pointed entity, and a pointer-moving import onto a taken name raises duplicate_name`() {
        val taken = Fixtures.pipeline(name = "already_taken")
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(taken, owner), serializer.write(taken), owner)
        val mine = Fixtures.pipeline(name = "mine")
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(mine, owner), serializer.write(mine), owner)
        val renamed = mine.copy(name = "already_taken")

        // D60: with the pointer set (current = 1), the import inserts the version and leaves
        // BOTH the name and the pointer alone — the metadata rides the pointer, not the
        // number, so the would-be rename is not even attempted.
        val appended = checkNotNull(repository.appendReleasedVersion(WORKSPACE_ID, record.id, renamed, serializer.write(renamed), owner))
        appended.name shouldBe "mine"
        appended.currentVersion shouldBe 1

        // The duplicate-name constraint still fires where the name IS written: a never-released
        // entity (pointer NULL) adopts the imported name — onto a taken name, the constraint is
        // the authority, and atomicity holds: no orphan version row behind the refusal.
        val fresh = Fixtures.pipeline(name = "fresh")
        val freshRecord =
            repository.create(
                WORKSPACE_ID,
                NewPipeline.from(fresh, owner),
                serializer.write(fresh),
                owner,
                CreateLifecycle.DRAFT,
                WriteSurface.SESSION,
            )
        val thrown =
            shouldThrow<DatapipelinesException> {
                repository.appendReleasedVersion(
                    WORKSPACE_ID,
                    freshRecord.id,
                    renamed,
                    serializer.write(renamed),
                    owner,
                )
            }
        thrown.code shouldBe PipelineErrorCodes.Validation.DUPLICATE_NAME
        repository.listVersions(WORKSPACE_ID, freshRecord.id).size shouldBe 1
    }

    @Test
    fun `a discarded pipeline's name stays taken - names are unique forever (D59)`() {
        // V1 declares `name TEXT NOT NULL UNIQUE` — a plain constraint, not a partial index on
        // `is_deleted = FALSE`. §12.1 and metadata-db §4.4 now agree that this is deliberate:
        // execution history references the name, so a deleted pipeline's name is not reusable
        // until the row is hard-deleted.
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)
        discardOnlyRelease(record)

        val thrown =
            shouldThrow<DatapipelinesException> {
                repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)
            }

        thrown.code shouldBe PipelineErrorCodes.Validation.DUPLICATE_NAME
    }

    @Test
    fun `a primary-key collision is NOT reported as a duplicate name`() {
        // §11.3's import path re-uses a pipeline id deliberately. Mapping every duplicate-key
        // violation to duplicate_name would tell the caller to rename something that is fine.
        val body = Fixtures.pipeline()
        val id = UUID.randomUUID()
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner, id), serializer.write(body), owner)
        val sameIdDifferentName = NewPipeline.from(Fixtures.pipeline(name = "other_name"), owner, id)

        val thrown =
            shouldThrow<DuplicateKeyException> {
                repository.createReleased(WORKSPACE_ID, sameIdDifferentName, serializer.write(body), owner)
            }

        thrown.mostSpecificCause.message?.contains("pipelines_pkey") shouldBe true
    }

    @Test
    fun `two concurrent creates of the same name - one wins, the other gets duplicate_name`() {
        // The whole reason the constraint is the authority and not a read-then-write pre-check:
        // both threads pass any SELECT-first check, and one still violates. This test is what
        // proves the loser gets a 409-shaped catalog error rather than a raw
        // DuplicateKeyException surfacing as a 500.
        val body = Fixtures.pipeline()
        val bodyJson = serializer.write(body)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        try {
            val attempts =
                (1..2).map {
                    // Separate repository instances on separate DataSources: same connection
                    // would serialise the two statements and prove nothing.
                    val isolated = PipelineRepository(NamedParameterJdbcTemplate(dataSource()))
                    pool.submit<Throwable?> {
                        start.await()
                        runCatching { isolated.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), bodyJson, owner) }
                            .exceptionOrNull()
                    }
                }
            start.countDown()
            val outcomes = attempts.map { it.get(CONCURRENCY_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

            outcomes.count { it == null } shouldBe 1
            val loser = outcomes.filterNotNull().single()
            loser.shouldBeInstanceOf<DatapipelinesException>()
            loser.code shouldBe PipelineErrorCodes.Validation.DUPLICATE_NAME
            countRows("pipelines") shouldBe 1
            countRows("pipeline_versions") shouldBe 1
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `the body is stored as JSONB and is queryable as such`() {
        // metadata-db §2: JSON columns are JSONB, bound as String and CAST in SQL. If the
        // parameter were bound as text into a text column this operator would fail.
        val body = Fixtures.pipeline()
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)

        val nameFromJsonb =
            jdbc.queryForObject(
                "SELECT body_json ->> 'name' FROM pipeline_versions WHERE pipeline_id = :id AND version = 1",
                mapOf("id" to record.id),
                String::class.java,
            )

        nameFromJsonb shouldBe "test/monthly_revenue"
    }

    // =============================================================================================
    // The draft/release lifecycle (versioning §3–§5, V6) — the §13 floor.
    // =============================================================================================

    /**
     * Serializes [base] with a different description. §5.1 since 039: a draft-create whose
     * body is IDENTICAL to the released one is a no-op, so every test that wants a draft
     * must genuinely differ.
     */
    private fun changedBody(
        base: Pipeline,
        description: String,
    ): String = serializer.write(base.copy(description = description))

    /** Creates v1 and returns (record, v1 body, v1's stored detail) — the base every lifecycle test starts from. */
    private fun createdPipeline(name: String = "test/monthly_revenue"): Triple<PipelineRecord, Pipeline, PipelineVersionDetail> {
        val body = Fixtures.pipeline(name = name)
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(body, owner), serializer.write(body), owner)
        val detail = checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, record.id))
        return Triple(record, body, detail)
    }

    @Test
    fun `createDraft copies the released version to a draft and leaves the released row untouched`() {
        val (record, v1, v1Detail) = createdPipeline()
        val v2 = v1.copy(displayName = "Draft name")

        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v2), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )

        draft.version shouldBe 2
        draft.status shouldBe PipelineVersionStatus.DRAFT
        // The pre-allocated number and the DB-computed hash are what the protocol echoes back.
        draft.bodyHash shouldNotBe v1Detail.bodyHash
        draft.updatedBy shouldBe owner
        draft.updatedAt shouldNotBe null
        // §3.4: current_version does NOT move while a draft exists.
        repository.findById(WORKSPACE_ID, record.id)?.currentVersion shouldBe 1
        // §3.1: the RELEASED row is never UPDATEd — its lifecycle fields are untouched.
        val releasedAfter = checkNotNull(repository.findVersionDetail(WORKSPACE_ID, record.id, 1))
        releasedAfter.bodyHash shouldBe v1Detail.bodyHash
        releasedAfter.updatedBy shouldBe null
        releasedAfter.updatedAt shouldBe null
        countRows("pipeline_versions") shouldBe 2
    }

    @Test
    fun `a no-op createDraft - body identical to released - creates no draft and returns the RELEASED state`() {
        val (record, v1, v1Detail) = createdPipeline()

        val noop =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v1), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )

        // The no-op signal (versioning §5.1): the current RELEASED state, not a draft.
        noop.version shouldBe 1
        noop.status shouldBe PipelineVersionStatus.RELEASED
        noop.bodyHash shouldBe v1Detail.bodyHash
        // No draft row, no burned number: the table still holds exactly v1, and the next
        // REAL change allocates v2 — the number was never consumed by the no-op.
        countRows("pipeline_versions") shouldBe 1
        repository.findDraftDetail(WORKSPACE_ID, record.id) shouldBe null
        val v2 = v1.copy(displayName = "A real change")
        checkNotNull(
            repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v2), v1Detail.bodyHash, owner, WriteSurface.SESSION),
        ).version shouldBe
            2
    }

    @Test
    fun `a no-op createDraft with a stale hash still writes nothing - the no-op arm carries the guard`() {
        val (record, v1, v1Detail) = createdPipeline()

        // Identical body but a wrong precondition: D3 (no last-write-wins) outranks
        // tidiness — the write must not be absorbed as a no-op through the stale path.
        repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v1), "deadbeef", owner, WriteSurface.SESSION).shouldBeNull()
        countRows("pipeline_versions") shouldBe 1
        repository.findById(WORKSPACE_ID, record.id)?.currentVersion shouldBe 1
        v1Detail.bodyHash shouldNotBe "deadbeef"
    }

    @Test
    fun `identical content while a draft exists is a stale base, not a no-op`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(
                    WORKSPACE_ID,
                    record.id,
                    changedBody(v1, "someone's draft"),
                    v1Detail.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                ),
            )

        // The caller based on the released row and PUT the released body back unchanged
        // while a draft exists: the truthful answer is 409-with-the-draft's-state (null
        // here), never "RELEASED, no draft" — the draft owns the working state.
        repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v1), v1Detail.bodyHash, owner, WriteSurface.SESSION).shouldBeNull()
        checkNotNull(repository.findDraftDetail(WORKSPACE_ID, record.id)).bodyHash shouldBe draft.bodyHash
    }

    @Test
    fun `a draft edited back to its released parent is left alone - never auto-discarded`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )

        // Reverting the draft's content to exactly the released body: the draft row STAYS
        // (written in place, §5.2) — silently deleting it would destroy its number and
        // updated_by history. Discard is the explicit path.
        val reverted =
            checkNotNull(repository.writeDraft(WORKSPACE_ID, record.id, serializer.write(v1), draft.bodyHash, owner, WriteSurface.SESSION))

        reverted.status shouldBe PipelineVersionStatus.DRAFT
        checkNotNull(repository.findDraftDetail(WORKSPACE_ID, record.id)).version shouldBe draft.version
    }

    @Test
    fun `writeDraft overwrites the draft in place - no new row`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(
                    WORKSPACE_ID,
                    record.id,
                    serializer.write(v1.copy(description = "first")),
                    v1Detail.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                ),
            )

        val rewritten =
            checkNotNull(
                repository.writeDraft(
                    WORKSPACE_ID,
                    record.id,
                    serializer.write(v1.copy(description = "second")),
                    draft.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                ),
            )

        rewritten.version shouldBe draft.version
        countRows("pipeline_versions") shouldBe 2
        val bodyAfter =
            PipelineDeserializer().readOrThrow(
                checkNotNull(repository.findVersionBody(WORKSPACE_ID, record.id, 2)),
            )
        bodyAfter.description shouldBe "second"
    }

    @Test
    fun `every mutation with a stale hash writes nothing - the precondition is load-bearing`() {
        val (record, v1, v1Detail) = createdPipeline()
        // The draft body must DIFFER from the released one — since the no-op rule (§5.1)
        // an identical body would not open a draft at all.
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        val stale = "deadbeef"

        repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v1), stale, owner, WriteSurface.SESSION).shouldBeNull()
        repository.writeDraft(WORKSPACE_ID, record.id, serializer.write(v1), stale, owner, WriteSurface.SESSION).shouldBeNull()
        repository.releaseDraft(WORKSPACE_ID, record.id, v1.name, v1.displayName, v1.description, stale, owner).shouldBeNull()
        repository.purgeDraft(WORKSPACE_ID, record.id, stale, draftEligible = true).shouldBeNull()

        countRows("pipeline_versions") shouldBe 2
        repository.findById(WORKSPACE_ID, record.id)?.currentVersion shouldBe 1
        checkNotNull(repository.findDraftDetail(WORKSPACE_ID, record.id)).bodyHash shouldBe draft.bodyHash
    }

    @Test
    fun `releaseDraft flips the draft, bumps the pointer, and rides the metadata`() {
        val (record, v1, v1Detail) = createdPipeline()
        val v2 = v1.copy(name = "test/monthly_revenue", displayName = "The Draft Name", description = "The draft description")
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, serializer.write(v2), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )

        val released =
            checkNotNull(
                repository.releaseDraft(
                    WORKSPACE_ID,
                    record.id,
                    v2.name,
                    v2.displayName,
                    v2.description,
                    draft.bodyHash,
                    owner,
                ),
            )

        released.version.version shouldBe 2
        released.version.status shouldBe PipelineVersionStatus.RELEASED
        released.record.currentVersion shouldBe 2
        // §3.5: metadata rides the release — the index row adopts the released body's values.
        released.record.displayName shouldBe "The Draft Name"
        released.record.description shouldBe "The draft description"
        // §8: released_at is DB-generated and now set, by the actor who released.
        released.version.releasedAt shouldNotBe null
        released.version.releasedBy shouldBe owner
        repository.findDraftDetail(WORKSPACE_ID, record.id) shouldBe null
        repository.listVersions(WORKSPACE_ID, record.id).map { it.status } shouldContainExactly
            listOf(PipelineVersionStatus.RELEASED, PipelineVersionStatus.RELEASED)
    }

    // ---- #328 B: the flip records the caller output (D1, in the same statement) -------------------

    /**
     * Inserts an execution row with the D1 inputs under test: [status], [startedAt] (default the
     * clock), [parentExecutionId] (root when null) and [resultSchemaJson] (the D2 array).
     */
    private fun insertExecutionRow(
        pipelineId: UUID,
        version: Int,
        status: String = "SUCCESS",
        startedAt: String? = null,
        parentExecutionId: UUID? = null,
        resultSchemaJson: String? = null,
    ): UUID =
        checkNotNull(
            jdbc.queryForObject(
                """
                INSERT INTO pipeline_executions
                    (pipeline_id, pipeline_version, status, executed_by, triggered_via, root_execution_id,
                     started_at, parent_execution_id, result_schema_json)
                VALUES (:pipelineId, :version, :status, :actor, 'REST', gen_random_uuid(),
                        COALESCE(CAST(:startedAt AS timestamptz), NOW()), :parentExecutionId,
                        CAST(:resultSchemaJson AS jsonb))
                RETURNING execution_id
                """.trimIndent(),
                mapOf(
                    "pipelineId" to pipelineId,
                    "version" to version,
                    "status" to status,
                    "actor" to owner,
                    "startedAt" to startedAt,
                    "parentExecutionId" to parentExecutionId,
                    "resultSchemaJson" to resultSchemaJson,
                ),
                UUID::class.java,
            ),
        )

    /** Releases a draft of [body] and answers the released row's caller-output record (null when none). */
    private fun releasedCallerOutputOf(
        record: PipelineRecord,
        v1Detail: PipelineVersionDetail,
        body: Pipeline,
    ): String? {
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(body, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        val released =
            checkNotNull(
                repository.releaseDraft(WORKSPACE_ID, record.id, "test/monthly_revenue", "M", "d", draft.bodyHash, owner),
            )
        return repository.findVersionDetail(WORKSPACE_ID, record.id, released.version.version)?.callerOutputJson
    }

    @Test
    fun `the flip records the caller output of the latest SUCCESS root execution after the last draft write`() {
        val (record, v1, v1Detail) = createdPipeline()
        // The v2 draft exists first (the FK requires it); the stale run carries a started_at
        // BEFORE the draft write, the fresh one AFTER it (explicit timestamps — the D1
        // predicate is a timestamp comparison, so the fixtures pin both sides of it).
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        insertExecutionRow(
            record.id,
            draft.version,
            startedAt = "2020-01-01T00:00:00Z",
            resultSchemaJson = """[{"name":"old","type":"STRING","nullable":true}]""",
        )
        insertExecutionRow(
            record.id,
            draft.version,
            startedAt = "2030-01-01T00:00:00Z",
            resultSchemaJson = """[{"name":"month","type":"DATE","nullable":false}]""",
        )

        val flipped =
            checkNotNull(
                repository.releaseDraft(WORKSPACE_ID, record.id, "test/monthly_revenue", "M", "d", draft.bodyHash, owner),
            )
        val stored = flipped.version.callerOutputJson.shouldNotBeNull()
        // Non-vacuity: the record is the FRESH execution's schema, element by element.
        val array = ObjectMapper().readTree(stored)
        array.size() shouldBe 1
        array[0].get("name").asText() shouldBe "month"
        array[0].get("type").asText() shouldBe "DATE"
        array[0].get("nullable").asBoolean() shouldBe false
        repository.findVersionDetail(WORKSPACE_ID, record.id, flipped.version.version)?.callerOutputJson shouldBe stored
    }

    @Test
    fun `a never-executed draft releases with a NULL record - never refused`() {
        val (record, v1, v1Detail) = createdPipeline()
        releasedCallerOutputOf(record, v1Detail, v1).shouldBeNull()
    }

    @Test
    fun `an execution started before a later draft write is ignored - the ordering rule`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        // Started LONG before the draft write (whose updated_at is NOW): ignored at release.
        insertExecutionRow(
            record.id,
            draft.version,
            startedAt = "2020-01-01T00:00:00Z",
            resultSchemaJson = """[{"name":"stale","type":"STRING","nullable":true}]""",
        )
        repository.releaseDraft(WORKSPACE_ID, record.id, "test/monthly_revenue", "M", "d", draft.bodyHash, owner)
        repository.findVersionDetail(WORKSPACE_ID, record.id, draft.version)?.callerOutputJson.shouldBeNull()
    }

    @Test
    fun `a FAILED execution after the last draft write is ignored`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        insertExecutionRow(
            record.id,
            draft.version,
            status = "FAILED",
            resultSchemaJson = """[{"name":"x","type":"STRING","nullable":true}]""",
        )
        repository.releaseDraft(WORKSPACE_ID, record.id, "test/monthly_revenue", "M", "d", draft.bodyHash, owner)
        repository.findVersionDetail(WORKSPACE_ID, record.id, draft.version)?.callerOutputJson.shouldBeNull()
    }

    @Test
    fun `a child execution never qualifies - the root's own run is the record`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        val root =
            insertExecutionRow(
                record.id,
                draft.version,
                startedAt = "2030-01-01T00:00:00Z",
                resultSchemaJson = """[{"name":"root","type":"STRING","nullable":true}]""",
            )
        // The child ran LAST and carries the newest started_at, but it is a child: never a candidate.
        insertExecutionRow(
            record.id,
            draft.version,
            startedAt = "2030-01-02T00:00:00Z",
            parentExecutionId = root,
            resultSchemaJson = """[{"name":"child","type":"STRING","nullable":true}]""",
        )
        repository.releaseDraft(WORKSPACE_ID, record.id, "test/monthly_revenue", "M", "d", draft.bodyHash, owner)

        val stored = repository.findVersionDetail(WORKSPACE_ID, record.id, draft.version)?.callerOutputJson.shouldNotBeNull()
        ObjectMapper().readTree(stored)[0].get("name").asText() shouldBe "root"
    }

    @Test
    fun `purging a never-executed draft hard-deletes it and returns the number to the pool`() {
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )

        val outcome = checkNotNull(repository.purgeDraft(WORKSPACE_ID, record.id, draft.bodyHash, draftEligible = true))

        outcome.shouldBeInstanceOf<PurgeOutcome.VersionPurged>()
        outcome.executionsDeleted shouldBe 0
        countRows("pipeline_versions") shouldBe 1
        // The number returns to the pool: a new (genuinely different) draft re-allocates v2.
        checkNotNull(
            repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft again"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
        ).version shouldBe 2
    }

    @Test
    fun `purging an executed draft deletes it WITH its executions - the tombstone is withdrawn`() {
        // 101 (§3.1/§5.4): development runs of a thing that never shipped are not history.
        val (record, v1, v1Detail) = createdPipeline()
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        insertExecution(record.id, draft.version)

        val outcome = checkNotNull(repository.purgeDraft(WORKSPACE_ID, record.id, draft.bodyHash, draftEligible = true))

        outcome.shouldBeInstanceOf<PurgeOutcome.VersionPurged>()
        outcome.executionsDeleted shouldBe 1
        countRows("pipeline_versions") shouldBe 1
        countRows("pipeline_executions") shouldBe 0
        // The executions went with the row, so the number is free again: a new draft re-allocates v2.
        checkNotNull(
            repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft three"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
        ).version shouldBe 2
    }

    @Test
    fun `a second DRAFT row violates the one-draft partial unique index`() {
        val (record, v1, v1Detail) = createdPipeline()
        repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION)

        // Raw SQL, bypassing the repository's guard entirely: the INDEX is the authority.
        val thrown =
            shouldThrow<DuplicateKeyException> {
                jdbc.update(
                    """
                    INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by)
                    VALUES (:id, 99, CAST('{}' AS jsonb), 'x', 'DRAFT', :actor)
                    """.trimIndent(),
                    mapOf("id" to record.id, "actor" to owner),
                )
            }
        thrown.mostSpecificCause.message?.contains("uq_pipeline_versions_one_draft") shouldBe true
    }

    @Test
    fun `two concurrent first-writes - exactly one draft, the loser carries the winner's hash`() {
        // B1: the partial unique index is what makes copy-on-write race-safe. Two writers that
        // both saw "released" both insert; one wins; the loser's violation surfaces as
        // pipeline.version.conflict pointing at the WINNER's draft hash (§3.3).
        val (record, v1, v1Detail) = createdPipeline()
        // DIFFERS from the released body: since the no-op rule (§5.1) an identical body
        // would suppress both inserts and prove nothing about the race.
        val bodyJson = serializer.write(v1.copy(description = "concurrent draft"))
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)

        try {
            // Each attempt records BOTH outcomes: the detail on success, the error on failure.
            // A loser is legal in two shapes, both 409 material at the service layer: the
            // index/PK violation (true interleaving — both computed v2 from one snapshot) or
            // the suppressed insert (serialized — it saw the winner's draft, wrote nothing).
            data class Attempt(
                val detail: PipelineVersionDetail?,
                val error: Throwable?,
            )

            val attempts =
                (1..2).map {
                    val isolated = PipelineRepository(NamedParameterJdbcTemplate(dataSource()))
                    pool.submit<Attempt> {
                        start.await()
                        var detail: PipelineVersionDetail? = null
                        var error: Throwable? = null
                        try {
                            detail = isolated.createDraft(WORKSPACE_ID, record.id, bodyJson, v1Detail.bodyHash, owner, WriteSurface.SESSION)
                        } catch (t: Throwable) {
                            error = t
                        }
                        Attempt(detail, error)
                    }
                }
            start.countDown()
            val outcomes = attempts.map { it.get(CONCURRENCY_TIMEOUT_SECONDS, TimeUnit.SECONDS) }

            // Exactly one winner; exactly one draft; the released row untouched.
            outcomes.count { it.detail != null } shouldBe 1
            val winnerDetail = outcomes.single { it.detail != null }.detail
            val loser = outcomes.single { it.detail == null }
            if (loser.error != null) {
                val conflict = loser.error.shouldBeInstanceOf<DatapipelinesException>()
                conflict.code shouldBe PipelineErrorCodes.Versioning.VERSION_CONFLICT
                conflict.details["current_body_hash"] shouldBe winnerDetail?.bodyHash
                conflict.details["current_status"] shouldBe "DRAFT"
            } else {
                // Serialized loser: the guard passed but the NOT EXISTS suppressed the insert —
                // null return, zero rows written, which the service maps to the same 409.
                countRows("pipeline_versions") shouldBe 2
            }
            val liveDraft = checkNotNull(repository.findDraftDetail(WORKSPACE_ID, record.id))
            liveDraft.bodyHash shouldBe winnerDetail?.bodyHash
            liveDraft.version shouldBe 2
            countRows("pipeline_versions") shouldBe 2
        } finally {
            pool.shutdownNow()
        }
    }

    /**
     * The race the test above may or may not win, forced: a raw connection holds the WINNER's
     * draft row in an uncommitted transaction; the repository's first-write on another
     * connection reads no committed draft, computes the same version number and blocks on the
     * primary key until the holder commits — then its INSERT fails, and [mappingDraftRace]
     * must turn that into `pipeline.version.conflict` carrying the winner's hash. Synchronised
     * on the LOCK (Postgres reports the waiting backend), never on time: the branch runs on a
     * 2-vCPU runner exactly as on a 96-thread box. T263 (2026-09-14): the racing test above
     * serialises on CI every time, so this catch block was covered here and never there —
     * 2512/2675 lines against a floor of 94%.
     */
    @Test
    fun `a first-write that loses the draft race maps to version_conflict with the winner's hash - deterministically`() {
        val (record, v1, v1Detail) = createdPipeline()
        val winnerJson = serializer.write(v1.copy(description = "the winner's draft"))
        val loserJson = serializer.write(v1.copy(description = "the loser's draft"))
        val holder = dataSource().connection
        holder.autoCommit = false
        val pool = Executors.newSingleThreadExecutor()
        try {
            val winnerHash = holdUncommittedDraft(holder, record.id, winnerJson)
            val loser =
                pool.submit<Throwable?> {
                    runCatching {
                        PipelineRepository(NamedParameterJdbcTemplate(dataSource()))
                            .createDraft(WORKSPACE_ID, record.id, loserJson, v1Detail.bodyHash, owner, WriteSurface.SESSION)
                    }.exceptionOrNull()
                }
            awaitLockWaiter(loser)
            holder.commit()
            val conflict = loser.get(CONCURRENCY_TIMEOUT_SECONDS, TimeUnit.SECONDS).shouldBeInstanceOf<DatapipelinesException>()
            conflict.code shouldBe PipelineErrorCodes.Versioning.VERSION_CONFLICT
            conflict.details["current_body_hash"] shouldBe winnerHash
            conflict.details["current_status"] shouldBe "DRAFT"
            countRows("pipeline_versions") shouldBe 2
        } finally {
            pool.shutdownNow()
            runCatching { holder.rollback() }
            holder.close()
        }
    }

    /** Inserts the winner's DRAFT (version 2) on [holder] WITHOUT committing; returns its stored hash. */
    private fun holdUncommittedDraft(
        holder: java.sql.Connection,
        pipelineId: UUID,
        bodyJson: String,
    ): String {
        holder
            .prepareStatement(
                """
                INSERT INTO pipeline_versions
                    (pipeline_id, version, body_json, body_hash, status, created_by, updated_by, updated_at, created_via, updated_via)
                VALUES (?, 2, CAST(? AS jsonb), encode(sha256(convert_to(CAST(? AS jsonb)::text, 'UTF8')), 'hex'),
                        'DRAFT', ?, ?, NOW(), 'session', 'session')
                """.trimIndent(),
            ).use { ps ->
                ps.setObject(1, pipelineId)
                ps.setString(2, bodyJson)
                ps.setString(3, bodyJson)
                ps.setObject(4, owner)
                ps.setObject(5, owner)
                ps.executeUpdate()
            }
        return holder.prepareStatement("SELECT body_hash FROM pipeline_versions WHERE pipeline_id = ? AND version = 2").use { ps ->
            ps.setObject(1, pipelineId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.getString(1)
            }
        }
    }

    /**
     * Waits until Postgres reports a backend blocked on a lock in this database — the loser,
     * queued behind the holder. Polled from its OWN connection: inside an open transaction
     * `pg_stat_activity` is a snapshot frozen for the transaction's life, so a poll on the
     * holder's connection never sees the loser arrive (measured: a 30 s wait with the loser
     * blocked the whole time and the view reporting nothing). A loser that finishes BEFORE
     * blocking is the diagnosis, not a timeout: its outcome is reported.
     */
    private fun awaitLockWaiter(loser: java.util.concurrent.Future<Throwable?>) {
        val deadline = System.currentTimeMillis() + CONCURRENCY_TIMEOUT_SECONDS * 1000
        dataSource().connection.use { watcher ->
            while (lockWaiters(watcher) == 0) {
                if (loser.isDone) throw AssertionError("the loser finished before blocking on the winner's row: ${loser.get()}")
                if (System.currentTimeMillis() > deadline) throw AssertionError("the loser never blocked on the winner's row")
                Thread.sleep(LOCK_POLL_MILLIS)
            }
        }
    }

    /** Backends in this database currently waiting on a lock, read on [watcher] — a fresh snapshot per call outside any transaction. */
    private fun lockWaiters(watcher: java.sql.Connection): Int =
        watcher.createStatement().use { st ->
            st
                .executeQuery("SELECT COUNT(*) FROM pg_stat_activity WHERE datname = current_database() AND wait_event_type = 'Lock'")
                .use { rs ->
                    rs.next()
                    rs.getInt(1)
                }
        }

    @Test
    fun `the draft service takes the write branch, checks names early, and maps stale bases to conflicts`() {
        val service = PipelineDraftService(repository, AuthoringGuard(true))
        val other = Fixtures.pipeline(name = "other_name")
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(other, owner), serializer.write(other), owner)
        val (record, v1, v1Detail) = createdPipeline()

        // First write: copy-on-write branch (§5.1) with the released row's hash.
        val draftOne = v1.copy(description = "draft one")
        val first =
            service.write(
                WORKSPACE_ID,
                record.id,
                draftOne,
                serializer.write(draftOne),
                v1Detail.bodyHash,
                owner,
                WriteSurface.SESSION,
            )
        first.version.status shouldBe PipelineVersionStatus.DRAFT
        first.version.version shouldBe 2

        // Second write: in-place branch (§5.2) with the DRAFT's hash.
        val draftTwo = v1.copy(description = "draft two")
        val second =
            service.write(
                WORKSPACE_ID,
                record.id,
                draftTwo,
                serializer.write(draftTwo),
                first.version.bodyHash,
                owner,
                WriteSurface.SESSION,
            )
        second.version.version shouldBe 2
        countRows("pipeline_versions") shouldBe 3 // v1 + one draft… + the other pipeline's v1

        // #1158 case 2: a body naming a name ANOTHER pipeline holds is the same name-change refusal as any other name —
        // never `duplicate_name`: a pipeline is never renamed, so which pipeline holds the asked name does not matter.
        val renamed = v1.copy(name = "other_name")
        val thrown =
            shouldThrow<PipelineValidationException> {
                service.write(
                    WORKSPACE_ID,
                    record.id,
                    renamed,
                    serializer.write(renamed),
                    second.version.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                )
            }
        thrown.result.failures shouldContainExactly listOf(draftWriteRenameFailure(stored = v1.name, asked = "other_name"))

        // A stale base is a 409 carrying the current draft's state (§4.2).
        val stale =
            shouldThrow<DatapipelinesException> {
                service.write(WORKSPACE_ID, record.id, v1, serializer.write(v1), v1Detail.bodyHash, owner, WriteSurface.SESSION)
            }
        stale.code shouldBe PipelineErrorCodes.Versioning.VERSION_CONFLICT
        stale.details["current_body_hash"] shouldBe second.version.bodyHash
        stale.details["current_status"] shouldBe "DRAFT"

        // Unknown pipeline: not-found, not a conflict.
        val notFound =
            shouldThrow<DatapipelinesException> {
                service.write(WORKSPACE_ID, UUID.randomUUID(), v1, serializer.write(v1), v1Detail.bodyHash, owner, WriteSurface.SESSION)
            }
        notFound.code shouldBe PipelineErrorCodes.Execution.NOT_FOUND
    }

    /** The draft write's name-change refusal (#1158, F1) for [stored] and [asked], as the one failure it carries. */
    private fun draftWriteRenameFailure(
        stored: String,
        asked: String,
    ) = ValidationFailure(
        code = PipelineErrorCodes.Validation.NAME_INVALID,
        path = "name",
        message = "A pipeline is never renamed: this one is '$stored', the document names '$asked'.",
        details = mapOf("value" to asked, "reason" to PipelineNameGrammar.REASON_IMMUTABLE),
    )

    /** What a refused write must leave as it was: the registry row, the draft and every version row. */
    private fun pipelineState(id: UUID) =
        Triple(
            repository.findById(WORKSPACE_ID, id),
            repository.findDraftDetail(WORKSPACE_ID, id),
            repository.listVersions(WORKSPACE_ID, id),
        )

    @Test
    fun `1158 case 1 - a draft write naming a free other name is refused as immutable, before the hash, and nothing moves`() {
        val service = PipelineDraftService(repository, AuthoringGuard(true))
        val (record, v1, v1Detail) = createdPipeline()
        val draft = v1.copy(description = "a draft before the rename attempt")
        val written = service.write(WORKSPACE_ID, record.id, draft, serializer.write(draft), v1Detail.bodyHash, owner, WriteSurface.SESSION)
        val before = pipelineState(record.id)
        val renamed = v1.copy(name = "test/free_other_name")

        val fresh =
            shouldThrow<PipelineValidationException> {
                service.write(
                    WORKSPACE_ID,
                    record.id,
                    renamed,
                    serializer.write(renamed),
                    written.version.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                )
            }
        // The name is judged before the hash, as the parameter set's write judges it: a stale base gets the same answer.
        val stale =
            shouldThrow<PipelineValidationException> {
                service.write(WORKSPACE_ID, record.id, renamed, serializer.write(renamed), "not-the-hash", owner, WriteSurface.SESSION)
            }

        val expected = draftWriteRenameFailure(stored = v1.name, asked = "test/free_other_name")
        fresh.result.failures shouldContainExactly listOf(expected)
        stale.result.failures shouldContainExactly listOf(expected)
        fresh.code shouldBe PipelineErrorCodes.Validation.NAME_INVALID
        pipelineState(record.id) shouldBe before
    }

    @Test
    fun `1158 case 3 - a draft write with the stored name and another display name and description is accepted`() {
        val service = PipelineDraftService(repository, AuthoringGuard(true))
        val (record, v1, v1Detail) = createdPipeline()
        val edited = v1.copy(displayName = "Another display name", description = "Another description")

        val written =
            service.write(
                WORKSPACE_ID,
                record.id,
                edited,
                serializer.write(edited),
                v1Detail.bodyHash,
                owner,
                WriteSurface.SESSION,
            )

        written.version.status shouldBe PipelineVersionStatus.DRAFT
        val stored = checkNotNull(repository.findVersionBody(WORKSPACE_ID, record.id, written.version.version))
        val body = ObjectMapper().readTree(stored)
        body["name"].asText() shouldBe v1.name
        body["display_name"].asText() shouldBe "Another display name"
        body["description"].asText() shouldBe "Another description"
    }

    @Test
    fun `the draft service answers a no-op write with the current released state`() {
        val service = PipelineDraftService(repository, AuthoringGuard(true))
        val (record, v1, v1Detail) = createdPipeline()

        val written = service.write(WORKSPACE_ID, record.id, v1, serializer.write(v1), v1Detail.bodyHash, owner, WriteSurface.SESSION)

        // §5.1's no-op: RELEASED state, no draft, the STORED body — nothing burned.
        written.version.status shouldBe PipelineVersionStatus.RELEASED
        written.version.version shouldBe 1
        written.bodyJson shouldBe checkNotNull(repository.findVersionBody(WORKSPACE_ID, record.id, 1))
        repository.findDraftDetail(WORKSPACE_ID, record.id) shouldBe null
    }

    @Test
    fun `the draft service refuses writes when authoring is disabled - and imports create no draft`() {
        // C2: the write path fails closed on a receiver. C3: promotion imports RELEASED
        // versions and must be the ONE writer a receiver accepts — draft creation hangs
        // off the WRITE path only. If it were ever attached to "a released row was
        // written" (any import statement below), every import on an authoring-disabled
        // server would create the drafts this rule forbids — and this test goes red.
        val disabled = PipelineDraftService(repository, AuthoringGuard(false))
        val (record, v1, v1Detail) = createdPipeline()

        val refused =
            shouldThrow<DatapipelinesException> {
                disabled.write(
                    WORKSPACE_ID,
                    record.id,
                    v1.copy(description = "edit"),
                    changedBody(v1, "edit"),
                    v1Detail.bodyHash,
                    owner,
                    WriteSurface.SESSION,
                )
            }
        refused.code shouldBe PipelineErrorCodes.Versioning.AUTHORING_DISABLED
        refused.details["config_key"] shouldBe AuthoringGuard.CONFIG_KEY

        // Every import path lands RELEASED rows directly — none opens a draft.
        val promoted = Fixtures.pipeline(name = "promoted_pipeline")
        checkNotNull(
            repository.importPipelineVersion(
                WORKSPACE_ID,
                NewPipeline.from(promoted, owner, id = UUID.randomUUID()),
                version = 4,
                bodyJson = serializer.write(promoted),
                bodyHash = "hash-4",
                releasedAt = Instant.EPOCH,
                actor = owner,
            ),
        )
        checkNotNull(
            repository.insertReleasedVersion(
                WORKSPACE_ID,
                record.id,
                version = 3,
                name = v1.name,
                displayName = v1.displayName,
                description = v1.description,
                bodyJson = serializer.write(v1),
                bodyHash = "hash-3",
                releasedAt = Instant.EPOCH,
                actor = owner,
            ),
        )
        val versionless = v1.copy(description = "versionless import")
        checkNotNull(repository.appendReleasedVersion(WORKSPACE_ID, record.id, versionless, serializer.write(versionless), owner))

        jdbc.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM pipeline_versions WHERE status = 'DRAFT'", Int::class.java) shouldBe 0
        repository.findDraftDetail(WORKSPACE_ID, record.id) shouldBe null
    }

    @Test
    fun `findAllDraftPipelineNames names every draft across workspaces - the boot check's evidence`() {
        val (record, v1, v1Detail) = createdPipeline()
        repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION)

        repository.findAllDraftPipelineNames() shouldContainExactly listOf("test/monthly_revenue")
    }

    @Test
    fun `computeBodyHash agrees with the stored hash of a written row`() {
        // The one-expression rule, mechanically: what the repository would hash a body AS is
        // what the database stored for that body.
        val (record, v1, v1Detail) = createdPipeline()
        v1Detail.bodyHash shouldBe repository.computeBodyHash(serializer.write(v1))
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, record.id, changedBody(v1, "draft"), v1Detail.bodyHash, owner, WriteSurface.SESSION),
            )
        draft.bodyHash shouldBe repository.computeBodyHash(serializer.write(v1.copy(description = "draft")))
    }

    @Test
    fun `importPipelineVersion creates a new pipeline at the exact source version`() {
        // §9.2 row 1: absent target — insert as RELEASED at the payload's number, released_at
        // from source, current_version following it. The id is the cross-env identity (D5).
        val body = Fixtures.pipeline(name = "promoted_pipeline")
        val record =
            repository.importPipelineVersion(
                WORKSPACE_ID,
                NewPipeline.from(body, owner, id = UUID.randomUUID()),
                version = 3,
                bodyJson = serializer.write(body),
                bodyHash = "declared-hash",
                releasedAt = Instant.parse("2026-08-31T14:03:11Z"),
                actor = owner,
            )

        record.currentVersion shouldBe 3
        repository.listVersions(WORKSPACE_ID, record.id).map { it.version } shouldContainExactly listOf(3)
        val detail = checkNotNull(repository.findVersionDetail(WORKSPACE_ID, record.id, 3))
        detail.status shouldBe PipelineVersionStatus.RELEASED
        detail.bodyHash shouldBe "declared-hash"
        detail.releasedAt shouldBe Instant.parse("2026-08-31T14:03:11Z")
        detail.releasedBy shouldBe owner
    }

    /**
     * #328 F (D5) — a pushed release's record lands on the imported row through BOTH §9.2
     * insert paths, and reads back through the detail read the save-time resolver uses.
     */
    @Test
    fun `a preserved import stores the pushed caller_output record on the imported release`() {
        val recordJson = """[{"name":"month","type":"DATE","nullable":false}]"""
        val body = Fixtures.pipeline(name = "pushed_pipeline")
        val record =
            repository.importPipelineVersion(
                WORKSPACE_ID,
                NewPipeline.from(body, owner, id = UUID.randomUUID()),
                version = 4,
                bodyJson = serializer.write(body),
                bodyHash = "declared-hash",
                releasedAt = Instant.EPOCH,
                actor = owner,
                callerOutputJson = recordJson,
            )
        // JSONB normalizes the stored text — compare parsed, element by element.
        val storedV4 = checkNotNull(repository.findVersionDetail(WORKSPACE_ID, record.id, 4)).callerOutputJson.shouldNotBeNull()
        ObjectMapper().readTree(storedV4) shouldBe ObjectMapper().readTree(recordJson)

        val v5 = body.copy(description = "v5 body")
        repository.insertReleasedVersion(
            WORKSPACE_ID,
            record.id,
            5,
            v5.name,
            v5.displayName,
            v5.description,
            serializer.write(v5),
            "hash-v5",
            Instant.EPOCH,
            owner,
            recordJson,
        )
        val storedV5 = checkNotNull(repository.findVersionDetail(WORKSPACE_ID, record.id, 5)).callerOutputJson.shouldNotBeNull()
        ObjectMapper().readTree(storedV5) shouldBe ObjectMapper().readTree(recordJson)
    }

    @Test
    fun `insertReleasedVersion fills gaps and rides metadata only when newest`() {
        // §9.2 rows on an EXISTING pipeline. The true gap shape: the target sits at v3
        // (a preserved import that jumped), and a v2 arriving afterwards must NOT move
        // current_version or the index metadata — "gaps below current_version are expected
        // and harmless" (§9.2).
        val v3 = Fixtures.pipeline(name = "target_pipeline")
        val record =
            repository.importPipelineVersion(
                WORKSPACE_ID,
                NewPipeline.from(v3, owner),
                version = 3,
                bodyJson = serializer.write(v3),
                bodyHash = "hash-v3",
                releasedAt = Instant.EPOCH,
                actor = owner,
            )
        record.currentVersion shouldBe 3

        val v2 = v3.copy(description = "v2 body")
        repository.insertReleasedVersion(
            WORKSPACE_ID,
            record.id,
            2,
            v2.name,
            v2.displayName,
            v2.description,
            serializer.write(v2),
            "hash-v2",
            Instant.EPOCH,
            owner,
        )
        repository.findById(WORKSPACE_ID, record.id)?.currentVersion shouldBe 3
        repository.findById(WORKSPACE_ID, record.id)?.description shouldBe v3.description

        // A same-number re-import writes nothing and answers null (the sequential case);
        // the caller re-reads and classifies per §9.2's conflict rows.
        val reinserted =
            repository.insertReleasedVersion(
                WORKSPACE_ID,
                record.id,
                3,
                v2.name,
                v2.displayName,
                v2.description,
                serializer.write(v3),
                "hash-v3",
                Instant.EPOCH,
                owner,
            )
        reinserted.shouldBeNull()
        val versionsAfter = repository.listVersions(WORKSPACE_ID, record.id).map { it.version }
        versionsAfter shouldContainExactly listOf(3, 2)
    }

    @Test
    fun `findDrafts returns the badge map and releasedAtFor returns both stamps and gaps`() {
        val withDraft = Fixtures.pipeline(name = "has_draft")
        val record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(withDraft, owner), serializer.write(withDraft), owner)
        val releasedHash = checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, record.id)).bodyHash
        repository.createDraft(
            WORKSPACE_ID,
            record.id,
            serializer.write(withDraft.copy(description = "draft")),
            releasedHash,
            owner,
            WriteSurface.SESSION,
        )
        val plain = Fixtures.pipeline(name = "no_draft")
        val plainRecord = repository.createReleased(WORKSPACE_ID, NewPipeline.from(plain, owner), serializer.write(plain), owner)

        val drafts = repository.findDrafts(WORKSPACE_ID, listOf(record.id, plainRecord.id))
        drafts.keys shouldContainExactly setOf(record.id)
        drafts[record.id]?.version shouldBe 2

        // §8's derivation input: released_at present for the released v1, absent for the draft v2.
        val stamps =
            repository.releasedAtFor(
                WORKSPACE_ID,
                listOf(record.id to 1, record.id to 2, plainRecord.id to 1),
            )
        stamps[record.id to 1] shouldNotBe null
        stamps[record.id to 2] shouldBe null
        stamps[plainRecord.id to 1] shouldNotBe null
        val emptyStamps = repository.releasedAtFor(WORKSPACE_ID, emptyList())
        emptyStamps shouldBe emptyMap()
    }

    // ---------------------------------------------------------------------------------------------
    // The template reverse scan (040) — the two questions are different queries, and each
    // test below fails if they are conflated.
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `the working-version scan sees a draft that just adopted a pin - a current_version-only scan misses it`() {
        // p1: v1 RELEASED pins t@1; a DRAFT v2 adopts t@2. p2 stays on t@1 released.
        val p1 = Fixtures.pipeline(name = "p1", nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 1))))
        val p1Record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(p1, owner), serializer.write(p1), owner)
        val p2 = Fixtures.pipeline(name = "p2", nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 1))))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(p2, owner), serializer.write(p2), owner)
        val releasedHash = checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, p1Record.id)).bodyHash
        val draftBody = p1.copy(nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 2))))
        checkNotNull(
            repository.createDraft(WORKSPACE_ID, p1Record.id, serializer.write(draftBody), releasedHash, owner, WriteSurface.SESSION),
        )

        // Direction 1: the working scan reports the draft's adoption of t@2.
        val pinsOfTwo = repository.findWorkingVersionTemplatePins(WORKSPACE_ID, "test/t.sql", 2)
        pinsOfTwo.map { it.pipelineName to it.pipelineVersion to it.versionStatus } shouldContainExactly
            listOf("p1" to 2 to PipelineVersionStatus.DRAFT)
        pinsOfTwo.single().nodeId shouldBe "fetch"

        // Direction 2: the datasource scan's shape (join on current_version only) does NOT see
        // the draft — mechanically proven with the old join, not asserted in prose. This is the
        // under-report a released-only used-by answer would ship.
        currentVersionOnlyPins("test/t.sql", 2) shouldBe emptyList()

        // The draft owns p1's working state, so p1 no longer counts as using t@1 — p2 still does.
        val pinsOfOne = repository.findWorkingVersionTemplatePins(WORKSPACE_ID, "test/t.sql", 1)
        pinsOfOne.map { it.pipelineName } shouldContainExactly listOf("p2")
    }

    @Test
    fun `the any-version scan sees historical pins the working scan reports as gone`() {
        // p1 moves from t@1 (v1) to t@2 (v2, released) — v1's pin is historical but still real.
        val p1 = Fixtures.pipeline(name = "p1", nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 1))))
        val p1Record = repository.createReleased(WORKSPACE_ID, NewPipeline.from(p1, owner), serializer.write(p1), owner)
        val releasedHash = checkNotNull(repository.findCurrentVersionDetail(WORKSPACE_ID, p1Record.id)).bodyHash
        val v2Body = p1.copy(nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 2))))
        val draft =
            checkNotNull(
                repository.createDraft(WORKSPACE_ID, p1Record.id, serializer.write(v2Body), releasedHash, owner, WriteSurface.SESSION),
            )
        checkNotNull(
            repository.releaseDraft(WORKSPACE_ID, p1Record.id, v2Body.name, v2Body.displayName, v2Body.description, draft.bodyHash, owner),
        )

        // The working scan says nobody uses t@1 anymore…
        repository.findWorkingVersionTemplatePins(WORKSPACE_ID, "test/t.sql", 1) shouldBe emptyList()

        // …but the any-version scan reports both pins, historical one included, each with its
        // own pinned version and the status of the pipeline version carrying it.
        val anyPins = repository.findAnyVersionTemplatePins(WORKSPACE_ID, "test/t.sql")
        anyPins.map { it.pipelineVersion to it.versionStatus to it.pinnedVersion } shouldContainExactly
            listOf(2 to PipelineVersionStatus.RELEASED to 2, 1 to PipelineVersionStatus.RELEASED to 1)
    }

    @Test
    fun `the inverse template-pin pages walk a repeated pin by keyset - limit + 1 rows, every occurrence once`() {
        // #877 §B: p1 pins t@1 from two nodes of ONE version, p2 from one — three occurrences, the page unit.
        val pin = TemplateRef("test/t.sql", 1)
        val twice =
            Fixtures.pipeline(
                name = "p1",
                nodes = listOf(Fixtures.node(id = "fetch", template = pin), Fixtures.node(id = "load", template = pin)),
            )
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(twice, owner), serializer.write(twice), owner)
        val once = Fixtures.pipeline(name = "p2", nodes = listOf(Fixtures.node(id = "fetch", template = pin)))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(once, owner), serializer.write(once), owner)
        val request = InverseRequest(WORKSPACE_ID, "test/t.sql", 1, InverseScope.LIVE, null, 1)

        repository.findTemplatePinOccurrences(request) shouldHaveSize 2
        val paged = InverseSql.exhaust(1) { after -> repository.findTemplatePinOccurrences(request.copy(after = after)) }
        val whole = repository.findTemplatePinOccurrences(request.copy(limit = InverseSql.EXHAUST_PAGE))
        paged shouldContainExactly whole
        paged.map { it.dependentName to it.sourcePath } shouldContainExactlyInAnyOrder
            listOf("p1" to "nodes[0].template", "p1" to "nodes[1].template", "p2" to "nodes[0].template")
        paged.filter { it.dependentName == "p1" }.map { it.elementId } shouldContainExactly listOf("fetch", "load")
    }

    @Test
    fun `per-version in-use counts use the working version and count pipelines, not nodes`() {
        // p1 has TWO nodes pinning t@1 (one caller, one tempdb) — one pipeline, not two uses.
        val p1 =
            Fixtures.pipeline(
                name = "p1",
                nodes =
                    listOf(
                        Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 1)),
                        Fixtures.node(id = "again", template = TemplateRef("test/t.sql", 1), output = NodeOutput.Tempdb("stg_again")),
                    ),
            )
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(p1, owner), serializer.write(p1), owner)
        val p2 = Fixtures.pipeline(name = "p2", nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 1))))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(p2, owner), serializer.write(p2), owner)
        val p3 = Fixtures.pipeline(name = "p3", nodes = listOf(Fixtures.node(id = "fetch", template = TemplateRef("test/t.sql", 2))))
        repository.createReleased(WORKSPACE_ID, NewPipeline.from(p3, owner), serializer.write(p3), owner)

        repository.countWorkingTemplatePinsByPinnedVersion(WORKSPACE_ID, "test/t.sql") shouldBe mapOf(1 to 2, 2 to 1)

        // Entities whose every version is discarded drop out of the working scan (and the counts).
        val p3Record = checkNotNull(repository.findByName(WORKSPACE_ID, "p3"))
        discardOnlyRelease(p3Record)
        repository.countWorkingTemplatePinsByPinnedVersion(WORKSPACE_ID, "test/t.sql") shouldBe mapOf(1 to 2)
        repository.findWorkingVersionTemplatePins(WORKSPACE_ID, "test/t.sql", 2) shouldBe emptyList()
        // …and the any-version scan agrees: a discarded entity can no longer be edited or
        // executed, so its stored pins are inert and excluded there too (the documented choice).
        repository
            .findAnyVersionTemplatePins(WORKSPACE_ID, "test/t.sql")
            .map { it.pipelineName } shouldContainExactly listOf("p1", "p1", "p2")
    }

    /** The datasource reverse-scan's own join shape (current_version only), so the tests prove the miss mechanically. */
    private fun currentVersionOnlyPins(
        templateId: String,
        version: Int,
    ): List<String> =
        jdbc.query(
            """
            SELECT p.name
              FROM pipelines p
              JOIN pipeline_versions v ON v.pipeline_id = p.id AND v.version = p.current_version
             WHERE EXISTS (SELECT 1 FROM pipeline_versions lv
                            WHERE lv.pipeline_id = p.id AND lv.status IN ('DRAFT','RELEASED'))
               AND p.workspace_id = :workspaceId
               AND v.body_json @> jsonb_build_object('nodes', jsonb_build_array(
                      jsonb_build_object('template', jsonb_build_object('id', :templateId, 'version', :version))))
            """.trimIndent(),
            mapOf("workspaceId" to WORKSPACE_ID, "templateId" to templateId, "version" to version),
        ) { rs, _ -> rs.getString("name") }

    /** A minimal execution row referencing (pipeline_id, version) — the FK that makes discard a flip. */
    private fun insertExecution(
        pipelineId: UUID,
        version: Int,
    ): UUID =
        checkNotNull(
            jdbc.queryForObject(
                """
                INSERT INTO pipeline_executions
                    (pipeline_id, pipeline_version, status, executed_by, triggered_via, root_execution_id)
                VALUES (:pipelineId, :version, 'SUCCESS', :actor, 'REST', gen_random_uuid())
                RETURNING execution_id
                """.trimIndent(),
                mapOf("pipelineId" to pipelineId, "version" to version, "actor" to owner),
                UUID::class.java,
            ),
        )

    private fun insertUser(
        email: String = "owner@example.com",
        subject: String = "sub-1",
    ): UUID =
        checkNotNull(
            jdbc.queryForObject(
                """
                INSERT INTO users (email, display_name, provider, provider_subject)
                VALUES (:email, 'Owner', 'google', :subject)
                RETURNING id
                """.trimIndent(),
                mapOf("email" to email, "subject" to subject),
                UUID::class.java,
            ),
        )

    /**
     * A fresh **unpooled** `DataSource` on the shared container — used by the two concurrency
     * tests and by nothing else.
     *
     * `DriverManagerDataSource` hands out a new physical connection per `getConnection()`, so
     * two instances give the concurrency test two genuinely independent sessions — a shared
     * pooled connection would serialise the two inserts and prove nothing. This is why
     * [SharedPostgres] keeps both sources: see `SharedPostgres.pooledDataSource`.
     */
    private fun dataSource(): DriverManagerDataSource = SharedPostgres.dataSource()

    private fun countRows(table: String): Int =
        checkNotNull(jdbc.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java))

    private companion object {
        /**
         * The V4-seeded `default` workspace — setUp re-inserts this row after every truncate,
         * so every repository call below is scoped to it.
         */
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")

        /** Generous: the assertion is about the outcome, not about how fast Postgres is. */
        const val CONCURRENCY_TIMEOUT_SECONDS = 30L
        const val LOCK_POLL_MILLIS = 20L
    }
}

/**
 * The RELEASED create — what every fixture in this suite means (it exercises the released-version
 * branches: copy-on-write, the pointer, the promotion/import paths).
 *
 * Written as an explicitly named extension rather than a default argument on the repository: on the
 * PRODUCTION signature `lifecycle` is required precisely so a new create path cannot land RELEASED
 * by forgetting (D55), and a default here would have handed that back through the test source.
 * The DRAFT create has its own cases, which name [CreateLifecycle.DRAFT] at the call.
 */
private fun PipelineRepository.createReleased(
    workspaceId: java.util.UUID,
    pipeline: NewPipeline,
    bodyJson: String,
    createdBy: java.util.UUID,
): PipelineRecord = create(workspaceId, pipeline, bodyJson, createdBy, CreateLifecycle.RELEASED, WriteSurface.SESSION)
