package co.datapipelines.pipeline

import co.datapipelines.pipeline.release.PipelineDependencySource
import co.datapipelines.pipeline.release.ReadProgress
import co.datapipelines.pipeline.release.ReleaseFamily
import co.datapipelines.pipeline.release.ReleaseNodeIdentity
import co.datapipelines.pipeline.release.ReleaseNodeStatus
import co.datapipelines.pipeline.release.ReleasePin
import co.datapipelines.pipeline.release.StoredReleaseRow
import co.datapipelines.typesystem.DatapipelinesException
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/**
 * #523 (promotion-tree-walk R7.4, O13, R10) — [PipelineRepository]'s promotion-step statements and its stored-release
 * reads against the shipped schema ([SharedPostgres]): a step writes the registry row with NO pointer, then RELEASED
 * version rows at their exact numbers (a taken number answers null), then the pointer once; the grouped read names each
 * object by its highest RELEASED number with the pointer word, and the per-object read lists its releases ascending.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PipelineRepositoryStepIntegrationTest {
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var repository: PipelineRepository
    private lateinit var owner: UUID

    private val serializer = PipelineSerializer()

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.pooledDataSource())
    }

    @BeforeEach
    fun setUp() {
        repository = PipelineRepository(jdbc)
        SharedPostgres.ownerJdbc.execute("TRUNCATE pipelines, users CASCADE")
        jdbc.jdbcTemplate.execute(
            "INSERT INTO workspaces (id, name, display_name) VALUES ('$WORKSPACE_ID', 'default', 'Default')",
        )
        owner =
            checkNotNull(
                jdbc.queryForObject(
                    "INSERT INTO users (email, display_name, provider, provider_subject) " +
                        "VALUES ('owner@example.com', 'Owner', 'google', 'sub-1') RETURNING id",
                    emptyMap<String, Any>(),
                    UUID::class.java,
                ),
            )
    }

    @Test
    fun `a step writes the row without a pointer, versions at their exact numbers, then the pointer once`() {
        val body = Fixtures.pipeline("acme/step")
        val row = NewPipeline.from(body, owner)
        val json = serializer.write(body)
        val releasedAt = Instant.parse("2026-11-30T10:15:30Z")

        repository.createStepPipeline(WORKSPACE_ID, row)
        pointerOf(row.id).shouldBeNull()

        val first = repository.insertStepVersion(WORKSPACE_ID, row.id, 1, json, "hash-1", releasedAt, owner, null)
        first.shouldNotBeNull().status shouldBe PipelineVersionStatus.RELEASED
        first.releasedAt shouldBe releasedAt
        repository.insertStepVersion(WORKSPACE_ID, row.id, 3, json, "hash-3", null, owner, null).shouldNotBeNull()
        repository.insertStepVersion(WORKSPACE_ID, row.id, 1, json, "hash-other", null, owner, null).shouldBeNull()
        pointerOf(row.id).shouldBeNull()

        repository.setStepPointer(WORKSPACE_ID, row.id, 3, "Step", "the served release") shouldBe true
        repository.setStepPointer(WORKSPACE_ID, row.id, 1, "Other", "") shouldBe false
        pointerOf(row.id) shouldBe 3

        repository.findReleasedVersions(WORKSPACE_ID, row.id).map { it.version to it.bodyHash } shouldContainExactly
            listOf(1 to "hash-1", 3 to "hash-3")
        repository.findStoredReleases(WORKSPACE_ID).single().let {
            it.id shouldBe row.id.toString()
            it.name shouldBe "acme/step"
            it.displayName shouldBe "Step"
            it.newestVersion shouldBe 3
            it.newestHash shouldBe "hash-3"
            it.pointer shouldBe StoredReleaseRow.POINTER_RELEASE
            it.currentVersion shouldBe 3
        }
    }

    @Test
    fun `a step's new row under a name another pipeline holds is duplicate_name, and writes nothing`() {
        val held = Fixtures.pipeline("acme/held")
        released(held)

        val thrown = shouldThrow<DatapipelinesException> { repository.createStepPipeline(WORKSPACE_ID, NewPipeline.from(held, owner)) }

        thrown.code shouldBe PipelineErrorCodes.Validation.DUPLICATE_NAME
        count("pipelines") shouldBe 1
    }

    @Test
    fun `only a pipeline without a pointer takes the step's name`() {
        val pointerless = Fixtures.pipeline("acme/old_name")
        val row = NewPipeline.from(pointerless, owner)
        repository.createStepPipeline(WORKSPACE_ID, row)
        val served = Fixtures.pipeline("acme/served")
        val record = released(served)

        repository.renameStepPipeline(WORKSPACE_ID, row.id, "acme/new_name") shouldBe true
        repository.renameStepPipeline(WORKSPACE_ID, record.id, "acme/renamed") shouldBe false

        nameOf(row.id) shouldBe "acme/new_name"
        nameOf(record.id) shouldBe "acme/served"
    }

    @Test
    fun `the grouped read - the pointer word for a release, another version and none, and no row without a release`() {
        val body = Fixtures.pipeline("acme/a")
        val json = serializer.write(body)
        val released = stepRow("acme/a")
        val other = stepRow("acme/b")
        val none = stepRow("acme/c")
        val unreleased = stepRow("acme/d")
        listOf(released, other, none).forEach { repository.insertStepVersion(WORKSPACE_ID, it, 1, json, "h-$it", null, owner, null) }
        repository.setStepPointer(WORKSPACE_ID, released, 1, "A", "")
        jdbc.update(
            "INSERT INTO pipeline_versions (pipeline_id, version, body_json, body_hash, status, created_by) " +
                "VALUES (:id, 2, CAST(:body AS jsonb), 'draft', 'DRAFT', :owner)",
            mapOf("id" to other, "body" to json, "owner" to owner),
        )
        jdbc.update("UPDATE pipelines SET current_version = 2 WHERE id = :id", mapOf("id" to other))

        val rows = repository.findStoredReleases(WORKSPACE_ID).associateBy { it.id }

        rows.keys shouldBe setOf(released.toString(), other.toString(), none.toString())
        rows.getValue(released.toString()).pointer shouldBe StoredReleaseRow.POINTER_RELEASE
        rows.getValue(other.toString()).let {
            it.pointer shouldBe StoredReleaseRow.POINTER_OTHER
            it.currentVersion.shouldBeNull()
            it.newestVersion shouldBe 1
        }
        rows.getValue(none.toString()).pointer shouldBe StoredReleaseRow.POINTER_NONE
        repository.findReleasedVersions(WORKSPACE_ID, unreleased).shouldBeEmpty()
        repository.findStoredReleases(UUID.randomUUID()).shouldBeEmpty()
    }

    @Test
    fun `the version batch counts all requested keys and checks the deadline around the returned body`() {
        val body = Fixtures.pipeline("acme/metered")
        val record = released(body)
        val events = mutableListOf<String>()
        val progress =
            object : ReadProgress {
                override fun unit() {
                    events += "unit"
                }

                override fun check() {
                    events += "check"
                }
            }

        val row = repository.findVersionNodesByName(WORKSPACE_ID, listOf(body.name to 1, body.name to 2), progress).single()

        row.pipelineId shouldBe record.id
        row.version shouldBe 1
        row.bodyJson.shouldNotBeNull().let { PipelineDeserializer().readOrThrow(it) } shouldBe body
        events shouldContainExactly listOf("unit", "unit", "check", "unit", "check", "check")
    }

    @Test
    fun `the dependency source reads exact template pins until the pipeline version is discarded`() {
        val body = Fixtures.pipeline("acme/dependency")
        val record = released(body)
        val source = PipelineDependencySource(repository)
        val root = PipelineDependencySource.identity(WORKSPACE_ID, body.name, 1)
        val ref = body.nodes.single().template
        val pin = ReleasePin(ReleaseNodeIdentity(WORKSPACE_ID, ReleaseFamily.TEMPLATE, ref.id, ref.version), ref.id, "nodes[0].template")

        val live = source.resolve(root).shouldNotBeNull()
        live.entityUuid shouldBe record.id
        live.status shouldBe ReleaseNodeStatus.RELEASED
        live.currentVersion shouldBe 1
        live.pins shouldContainExactly listOf(pin)
        source.resolve(root.copy(version = 2)).shouldBeNull()

        repository.discardVersion(WORKSPACE_ID, record.id, record.name, 1, owner, draftEligible = true).shouldNotBeNull()
        val discarded = source.resolve(root).shouldNotBeNull()
        discarded.status shouldBe ReleaseNodeStatus.DISCARDED
        discarded.currentVersion.shouldBeNull()
        discarded.pins.shouldBeEmpty()
    }

    private fun released(body: Pipeline): PipelineRecord =
        repository.create(
            WORKSPACE_ID,
            NewPipeline.from(body, owner),
            serializer.write(body),
            owner,
            CreateLifecycle.RELEASED,
            WriteSurface.SESSION,
        )

    private fun stepRow(name: String): UUID {
        val row = NewPipeline.from(Fixtures.pipeline(name), owner)
        repository.createStepPipeline(WORKSPACE_ID, row)
        return row.id
    }

    private fun nameOf(id: UUID): String =
        checkNotNull(
            jdbc.queryForList("SELECT name FROM pipelines WHERE id = :id", mapOf("id" to id), String::class.java).single(),
        ) { "pipelines.name is NOT NULL" }

    private fun pointerOf(id: UUID): Int? =
        jdbc.queryForList("SELECT current_version FROM pipelines WHERE id = :id", mapOf("id" to id), Int::class.javaObjectType).single()

    private fun count(table: String): Int = checkNotNull(jdbc.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM $table", Int::class.java))

    private companion object {
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000000001")
    }
}
