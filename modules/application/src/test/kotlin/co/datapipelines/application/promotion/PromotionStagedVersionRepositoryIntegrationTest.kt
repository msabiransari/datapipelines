package co.datapipelines.application.promotion

import co.datapipelines.application.SharedPostgres
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OverlayPinEntry
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.ReleaseVisibility
import co.datapipelines.dependencies.ScopedObjectKey
import com.fasterxml.jackson.databind.ObjectMapper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.springframework.dao.DataIntegrityViolationException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import java.time.Instant
import java.util.UUID

/** Real-PostgreSQL integration tests for [PromotionStagedVersionRepository] and [StagedVersionRecord] (#1291). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionStagedVersionRepositoryIntegrationTest {
    private val mapper = ObjectMapper()
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var receiveRepo: PromotionReceiveRepository
    private lateinit var stagedRepo: PromotionStagedVersionRepository

    private val wsA = UUID.fromString("00000000-0000-0000-0000-000000001001")
    private val wsB = UUID.fromString("00000000-0000-0000-0000-000000001002")
    private val opA = UUID.fromString("00000000-0000-0000-0000-000000002001")
    private val opB = UUID.fromString("00000000-0000-0000-0000-000000002002")
    private lateinit var actorId: UUID

    @BeforeAll
    fun connect() {
        jdbc = NamedParameterJdbcTemplate(SharedPostgres.dataSource())
        receiveRepo = PromotionReceiveRepository(jdbc)
        stagedRepo = PromotionStagedVersionRepository(jdbc)
    }

    @BeforeEach
    fun clean() {
        SharedPostgres.ownerJdbc.execute(
            "TRUNCATE promotion_staged_version, promotion_receipt, promotion_receive, promotion_send, workspaces, users CASCADE",
        )
        actorId =
            checkNotNull(
                jdbc.queryForObject(
                    "INSERT INTO users (email, display_name, provider, provider_subject) " +
                        "VALUES (:email, 'Peer', 'google', :sub) RETURNING id",
                    mapOf("email" to "peer-${UUID.randomUUID()}@example.com", "sub" to "sub-${UUID.randomUUID()}"),
                    UUID::class.java,
                ),
            )
        seedWorkspaceAndReceipt(wsA, "ws_a", opA)
        seedWorkspaceAndReceipt(wsB, "ws_b", opB)
    }

    private fun seedWorkspaceAndReceipt(
        ws: UUID,
        name: String,
        opId: UUID,
    ) {
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, :name, :name, :actor)",
            mapOf("id" to ws, "name" to name, "actor" to actorId),
        )
        receiveRepo.insertReceive(ws, opId, actorId, "peer-key-1", "prod-target", HASH_A)
        receiveRepo.insertReceipt(ws, opId, 1, FamilyKey.PIPELINE.wire, 1, HASH_A, """{"step":1}""".toByteArray())
    }

    private fun record(
        ws: UUID = wsA,
        opId: UUID = if (ws == wsA) opA else opB,
        family: FamilyKey = FamilyKey.PIPELINE,
        identity: LogicalObjectKey = LogicalObjectKey.of("pipe-alpha"),
        logicalName: String = "alpha",
        displayName: String = "Alpha",
        version: Int = 1,
        bytes: ByteArray = """{"name":"$logicalName","version":$version}""".toByteArray(),
        bodyHash: String = HASH_A,
    ): StagedVersionRecord =
        StagedVersionRecord(
            workspaceId = ws,
            family = family,
            canonicalIdentity = identity,
            logicalName = logicalName,
            displayName = displayName,
            version = version,
            portableBytes = bytes,
            bodyHash = bodyHash,
            formatVersion = 1,
            pinsJson = """[{"family":"template","version":1}]""",
            localRequirementsJson = """[{"kind":"datasource","name":"warehouse"}]""",
            impactFactsJson = """{"uncertain":true}""",
            sourceOperationId = opId,
            sourceStepId = 1,
            stagedAt = Instant.EPOCH,
        )

    @Test
    fun `A1a insertStaged round-trips all fields with DB clock and scopes findExact`() {
        val inserted = record(version = 2)
        stagedRepo.insertStaged(inserted)

        val found = stagedRepo.findExact(wsA, FamilyKey.PIPELINE, inserted.canonicalIdentity, 2).shouldNotBeNull()
        found.workspaceId shouldBe inserted.workspaceId
        found.family shouldBe inserted.family
        found.canonicalIdentity shouldBe inserted.canonicalIdentity
        found.logicalName shouldBe inserted.logicalName
        found.displayName shouldBe inserted.displayName
        found.version shouldBe inserted.version
        found.portableBytes.contentEquals(inserted.portableBytes).shouldBeTrue()
        found.bodyHash shouldBe inserted.bodyHash
        found.formatVersion shouldBe inserted.formatVersion
        mapper.readTree(found.pinsJson) shouldBe mapper.readTree(inserted.pinsJson)
        mapper.readTree(found.localRequirementsJson) shouldBe mapper.readTree(inserted.localRequirementsJson)
        mapper.readTree(found.impactFactsJson) shouldBe mapper.readTree(inserted.impactFactsJson)
        found.sourceOperationId shouldBe inserted.sourceOperationId
        found.sourceStepId shouldBe inserted.sourceStepId
        found.stagedAt shouldBeGreaterThan Instant.parse("2020-01-01T00:00:00Z")

        stagedRepo.findExact(wsA, FamilyKey.PIPELINE, inserted.canonicalIdentity, 3).shouldBeNull()
        stagedRepo.findExact(wsB, FamilyKey.PIPELINE, inserted.canonicalIdentity, 2).shouldBeNull()
    }

    @Test
    fun `A1b listing and lookup queries scope workspaces and order deterministically`() {
        val pipeId1 = LogicalObjectKey.of("id-a")
        val pipeId2 = LogicalObjectKey.of("id-b")
        val tplId = LogicalObjectKey.of("tpl-a")

        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.TEMPLATE, tplId, "tpl/a", "Tpl A", 2))
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, pipeId2, "pipe/b", "Pipe B", 1))
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, pipeId1, "pipe/a", "Pipe A", 3))
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, pipeId1, "pipe/a", "Pipe A", 1))
        stagedRepo.insertStaged(record(wsB, opB, FamilyKey.PIPELINE, pipeId1, "pipe/a", "Pipe A B", 2))

        stagedRepo.listByWorkspace(wsA).map { Triple(it.family, it.canonicalIdentity, it.version) } shouldContainExactly
            listOf(
                Triple(FamilyKey.PIPELINE, pipeId1, 1),
                Triple(FamilyKey.PIPELINE, pipeId1, 3),
                Triple(FamilyKey.PIPELINE, pipeId2, 1),
                Triple(FamilyKey.TEMPLATE, tplId, 2),
            )
        stagedRepo.listByFamily(wsA, FamilyKey.PIPELINE).map { it.canonicalIdentity to it.version } shouldContainExactly
            listOf(pipeId1 to 1, pipeId1 to 3, pipeId2 to 1)
        stagedRepo
            .listAllForFamily(FamilyKey.PIPELINE)
            .map { Triple(it.workspaceId, it.canonicalIdentity, it.version) } shouldContainExactly
            listOf(
                Triple(wsA, pipeId1, 1),
                Triple(wsA, pipeId1, 3),
                Triple(wsA, pipeId2, 1),
                Triple(wsB, pipeId1, 2),
            )
        stagedRepo.findByIdentity(wsA, FamilyKey.PIPELINE, pipeId1).map { it.version } shouldContainExactly listOf(1, 3)
        stagedRepo.findByName(wsA, FamilyKey.PIPELINE, "pipe/a").map { it.version } shouldContainExactly listOf(1, 3)
    }

    @Test
    fun `A1c existsAnyIdentity checks workspace, family and identity`() {
        val id = LogicalObjectKey.of("id-present")
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, id, "p/present", "Present", 1))

        stagedRepo.existsAnyIdentity(wsA, FamilyKey.PIPELINE, id).shouldBeTrue()
        stagedRepo.existsAnyIdentity(wsB, FamilyKey.PIPELINE, id).shouldBeFalse()
        stagedRepo.existsAnyIdentity(wsA, FamilyKey.DASHBOARD, id).shouldBeFalse()
        stagedRepo.existsAnyIdentity(wsA, FamilyKey.PIPELINE, LogicalObjectKey.of("id-absent")).shouldBeFalse()
    }

    @Test
    fun `A1d existsNameOwnedByOther returns holder only when another identity holds the name`() {
        val holder = LogicalObjectKey.of("holder-1")
        val other = LogicalObjectKey.of("holder-2")
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.DASHBOARD, holder, "sales_overview", "Sales", 1))

        stagedRepo.existsNameOwnedByOther(wsA, FamilyKey.DASHBOARD, "sales_overview", other) shouldBe holder
        stagedRepo.existsNameOwnedByOther(wsA, FamilyKey.DASHBOARD, "sales_overview", holder).shouldBeNull()
        stagedRepo.existsNameOwnedByOther(wsA, FamilyKey.DASHBOARD, "unclaimed_name", other).shouldBeNull()
    }

    @Test
    fun `A1e toOverlayPinEntries projects only the requested workspace as STAGED`() {
        val idA = LogicalObjectKey.of("pipe-1")
        val idB = LogicalObjectKey.of("pipe-2")
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, idA, "orders/daily", "Orders", 2, bodyHash = HASH_A))
        stagedRepo.insertStaged(record(wsB, opB, FamilyKey.PIPELINE, idB, "orders/other", "Other", 1, bodyHash = HASH_B))

        val entries = stagedRepo.toOverlayPinEntries(wsA)
        entries shouldContainExactly
            listOf(
                OverlayPinEntry(
                    family = FamilyKey.PIPELINE,
                    key = ScopedObjectKey(OwnerScope.Workspace(wsA), idA),
                    lookupKey = "orders/daily",
                    version = 2,
                    bodyHash = HASH_A,
                    visibility = ReleaseVisibility.STAGED,
                ),
            )
    }

    @Test
    fun `A1f duplicate primary key fails with DataIntegrityViolationException and preserves first row`() {
        val id = LogicalObjectKey.of("dup-id")
        val firstBytes = """{"first":true}""".toByteArray()
        val secondBytes = """{"first":false}""".toByteArray()
        stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, id, "dup", "Dup", 1, bytes = firstBytes))

        shouldThrow<DataIntegrityViolationException> {
            stagedRepo.insertStaged(record(wsA, opA, FamilyKey.PIPELINE, id, "dup", "Dup 2", 1, bytes = secondBytes))
        }

        val rows = stagedRepo.findByIdentity(wsA, FamilyKey.PIPELINE, id)
        rows.size shouldBe 1
        rows
            .single()
            .portableBytes
            .contentEquals(firstBytes)
            .shouldBeTrue()
    }

    @Test
    fun `A1g StagedVersionRecord equality compares key, hash and byte content`() {
        val base = record(displayName = "First Title", bytes = byteArrayOf(1, 2, 3))
        val sameDifferentDisplay = record(displayName = "Second Title", bytes = byteArrayOf(1, 2, 3))
        val differentBytes = record(displayName = "First Title", bytes = byteArrayOf(1, 2, 4))
        val differentHash = record(displayName = "First Title", bytes = byteArrayOf(1, 2, 3), bodyHash = HASH_B)

        (base == base).shouldBeTrue()
        base shouldBe sameDifferentDisplay
        base.hashCode() shouldBe sameDifferentDisplay.hashCode()
        base shouldNotBe differentBytes
        base shouldNotBe differentHash
        base.equals("not-a-record").shouldBeFalse()
    }

    private companion object {
        val HASH_A = "a".repeat(64)
        val HASH_B = "b".repeat(64)
    }
}
