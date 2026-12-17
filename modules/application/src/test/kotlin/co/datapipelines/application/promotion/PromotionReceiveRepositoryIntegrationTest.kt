package co.datapipelines.application.promotion

import co.datapipelines.application.SharedPostgres
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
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
import org.springframework.jdbc.datasource.DataSourceTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource

/** Real-PostgreSQL integration tests for [PromotionReceiveRepository] and [PromotionReceiptRecord] (#1291). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionReceiveRepositoryIntegrationTest {
    private lateinit var dataSource: DataSource
    private lateinit var jdbc: NamedParameterJdbcTemplate
    private lateinit var transactions: TransactionTemplate
    private lateinit var repo: PromotionReceiveRepository

    private val wsA = UUID.fromString("00000000-0000-0000-0000-000000003001")
    private val wsB = UUID.fromString("00000000-0000-0000-0000-000000003002")
    private lateinit var actorId: UUID

    @BeforeAll
    fun connect() {
        dataSource = SharedPostgres.dataSource()
        jdbc = NamedParameterJdbcTemplate(dataSource)
        transactions = TransactionTemplate(DataSourceTransactionManager(dataSource))
        repo = PromotionReceiveRepository(jdbc)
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
                    mapOf("email" to "recv-${UUID.randomUUID()}@example.com", "sub" to "sub-${UUID.randomUUID()}"),
                    UUID::class.java,
                ),
            )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_recv_a', 'A', :actor)",
            mapOf("id" to wsA, "actor" to actorId),
        )
        jdbc.update(
            "INSERT INTO workspaces (id, name, display_name, created_by) VALUES (:id, 'ws_recv_b', 'B', :actor)",
            mapOf("id" to wsB, "actor" to actorId),
        )
    }

    @Test
    fun `A2a insertReceive with defaults round-trips and scopes findReceive to workspace`() {
        val opId = UUID.randomUUID()
        repo.insertReceive(wsA, opId, actorId, "peer-key-a", "staging-east", HASH_A)

        val found = repo.findReceive(wsA, opId).shouldNotBeNull()
        found.workspaceId shouldBe wsA
        found.operationId shouldBe opId
        found.peerActorId shouldBe actorId
        found.peerKeyId shouldBe "peer-key-a"
        found.targetDeployment shouldBe "staging-east"
        found.planSha256 shouldBe HASH_A
        found.nextExpectedStep shouldBe 1
        found.stoppedStep.shouldBeNull()
        found.stoppedPayloadSha256.shouldBeNull()
        found.createdAt shouldBeGreaterThan Instant.parse("2020-01-01T00:00:00Z")

        repo.findReceive(wsB, opId).shouldBeNull()
    }

    @Test
    fun `A2b findReceiveForUpdate locks the row until its transaction ends`() {
        val opId = UUID.randomUUID()
        repo.insertReceive(wsA, opId, actorId, "peer-key-lock", "prod-west", HASH_A)

        val locked =
            transactions.execute {
                val row = repo.findReceiveForUpdate(wsA, opId).shouldNotBeNull()
                val secondFailure = shouldThrow<SQLException> { selectForUpdateNoWait(wsA, opId) }
                secondFailure.sqlState shouldBe "55P03"
                row
            }
        locked.shouldNotBeNull()
        locked.operationId shouldBe opId

        selectForUpdateNoWait(wsA, opId) shouldBe opId
    }

    @Test
    fun `A2c advanceNextStep updates only the named operation`() {
        val op1 = UUID.randomUUID()
        val op2 = UUID.randomUUID()
        repo.insertReceive(wsA, op1, actorId, "peer-key-1", "prod", HASH_A)
        repo.insertReceive(wsA, op2, actorId, "peer-key-1", "prod", HASH_B)

        repo.advanceNextStep(wsA, op1, 3)

        repo.findReceive(wsA, op1).shouldNotBeNull().nextExpectedStep shouldBe 3
        repo.findReceive(wsA, op2).shouldNotBeNull().nextExpectedStep shouldBe 1
    }

    @Test
    fun `A2d markStopped records stopped step and payload digest`() {
        val opId = UUID.randomUUID()
        repo.insertReceive(wsA, opId, actorId, "peer-key-stop", "prod", HASH_A)
        repo.advanceNextStep(wsA, opId, 2)

        repo.markStopped(wsA, opId, 2, HASH_B)

        val found = repo.findReceive(wsA, opId).shouldNotBeNull()
        found.stoppedStep shouldBe 2
        found.stoppedPayloadSha256 shouldBe HASH_B
    }

    @Test
    fun `A2e insertReceipt round-trips and rejects duplicate step preserving first bytes`() {
        val opId = UUID.randomUUID()
        repo.insertReceive(wsA, opId, actorId, "peer-key-rcpt", "prod", HASH_A)
        val firstBytes = """{"status":"accepted","step":1}""".toByteArray()
        val secondBytes = """{"status":"accepted","step":99}""".toByteArray()

        repo.insertReceipt(wsA, opId, 1, "pipeline", 1, HASH_A, firstBytes)

        val found = repo.findReceipt(wsA, opId, 1).shouldNotBeNull()
        found.workspaceId shouldBe wsA
        found.operationId shouldBe opId
        found.stepId shouldBe 1
        found.family shouldBe "pipeline"
        found.formatVersion shouldBe 1
        found.payloadSha256 shouldBe HASH_A
        found.receiptBytes.contentEquals(firstBytes).shouldBeTrue()
        found.committedAt shouldBeGreaterThan Instant.parse("2020-01-01T00:00:00Z")

        repo.findReceipt(wsA, opId, 99).shouldBeNull()

        shouldThrow<DataIntegrityViolationException> {
            repo.insertReceipt(wsA, opId, 1, "pipeline", 1, HASH_B, secondBytes)
        }
        repo
            .findReceipt(wsA, opId, 1)
            .shouldNotBeNull()
            .receiptBytes
            .contentEquals(firstBytes)
            .shouldBeTrue()
    }

    @Test
    fun `A2f PromotionReceiptRecord equality compares bytes by content and committedAt`() {
        val opId = UUID.randomUUID()
        val at = Instant.parse("2026-12-01T10:00:00Z")
        val a = PromotionReceiptRecord(wsA, opId, 1, "pipeline", 1, HASH_A, byteArrayOf(7, 8, 9), at)
        val b = PromotionReceiptRecord(wsA, opId, 1, "pipeline", 1, HASH_A, byteArrayOf(7, 8, 9), at)
        val diffBytes = PromotionReceiptRecord(wsA, opId, 1, "pipeline", 1, HASH_A, byteArrayOf(7, 8, 0), at)
        val diffTime = PromotionReceiptRecord(wsA, opId, 1, "pipeline", 1, HASH_A, byteArrayOf(7, 8, 9), at.plusSeconds(1))

        (a == a).shouldBeTrue()
        a shouldBe b
        a.hashCode() shouldBe b.hashCode()
        a shouldNotBe diffBytes
        a shouldNotBe diffTime
        a.equals("other").shouldBeFalse()
    }

    private fun selectForUpdateNoWait(
        ws: UUID,
        opId: UUID,
    ): UUID =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                queryForUpdateNoWait(conn, ws, opId)
            } finally {
                conn.rollback()
            }
        }

    private fun queryForUpdateNoWait(
        conn: java.sql.Connection,
        ws: UUID,
        opId: UUID,
    ): UUID {
        val sql =
            "SELECT operation_id FROM public.promotion_receive " +
                "WHERE workspace_id = ? AND operation_id = ? FOR UPDATE NOWAIT"
        return conn.prepareStatement(sql).use { stmt ->
            stmt.setObject(1, ws)
            stmt.setObject(2, opId)
            stmt.executeQuery().use { rs ->
                check(rs.next()) { "expected receive row to exist" }
                rs.getObject(1, UUID::class.java)
            }
        }
    }

    private companion object {
        val HASH_A = "a".repeat(64)
        val HASH_B = "b".repeat(64)
    }
}
