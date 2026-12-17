package co.datapipelines.integration

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.test.context.TestPropertySource
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.DriverManager
import java.util.UUID

private const val PROMOTION_KEY = "r01-promo-server-key-0123456789abcdef"

/**
 * #1287 — a receiving deployment judges a promoted pipeline's retention by its OWN local policy: an unapproved LONG is
 * refused 409 over the real push route, and neither the pipeline nor an accepted audit row is stored. The same step with
 * no retention declared lands, so the refusal is the policy's and not a malformed step's.
 */
@TestPropertySource(
    properties = [
        "datapipelines.deployment.authoring-enabled=false",
        "datapipelines.deployment.promotion.server-key=$PROMOTION_KEY",
        "datapipelines.scheduler.enabled=false",
    ],
)
class ResultRetentionPromotionReceiverE2eTest : SharedOneProviderOidcE2eBase() {
    @LocalServerPort
    private var port: Int = 0

    private val mapper = ObjectMapper()
    private val http: HttpClient = HttpClient.newHttpClient()

    @Test
    fun `a promoted pipeline with unapproved LONG is refused 409 and stores nothing, the same one without it lands`() {
        // No clean here: a configured push acts as the System account this context seeded at boot, and every id is new.
        val (templateStatus, template) = push(PromotionEnvelopeV1Helper.fromLegacyStepFixture("/promotion-step/template-step.json"))
        withClue("the template step: $template") { templateStatus shouldBe 200 }
        val accepted = acceptedRows()

        val refusedStep = pipelineStep(retention = "LONG")
        val (status, refused) = push(refusedStep)

        withClue("the LONG step: $refused") { status shouldBe 409 }
        refused.path("error").path("code").asText() shouldBe "pipeline.import.result_policy_conflict"
        stored(refusedStep) shouldBe (0 to 0)
        acceptedRows() shouldBe accepted

        val controlStep = pipelineStep(retention = null)
        val (controlStatus, landed) = push(controlStep)
        withClue("the control step: $landed") { controlStatus shouldBe 200 }
        stored(controlStep) shouldBe (1 to 1)
        acceptedRows() shouldBe accepted + 1
    }

    /**
     * One release of a new pipeline reading the pushed template, carrying the hash the receiver itself computes: the
     * first push declares a wrong one, and the refusal names the right one.
     */
    private fun pipelineStep(retention: String?): ObjectNode {
        val base = PromotionEnvelopeV1Helper.fromLegacyStepFixture("/promotion-step/pipeline-step.json")
        val id = UUID.randomUUID().toString()
        val entry = base["entries"][0].deepCopy<ObjectNode>()
        entry.putArray("identity").add(id)
        entry.put("body_hash", "0".repeat(64))
        val payload = entry["payload"] as ObjectNode
        payload.put("id", id).put("name", "test/r01_${id.take(8)}").put("body_hash", "0".repeat(64))
        payload["nodes"].forEach { (it as ObjectNode).put("source", "tempdb") }
        if (retention != null) (payload["settings"] as ObjectNode).putObject("result").put("retention", retention)
        base.putArray("entries").add(entry)
        PromotionEnvelopeV1Helper.signStep(base)
        val (status, mismatch) = push(base)
        withClue("the hash probe: $mismatch") { status shouldBe 400 }
        val error = mismatch.path("error")
        error.path("code").asText() shouldBe "pipeline.import.hash_mismatch"
        val recomputed = error.path("details").path("recomputed_body_hash").asText()
        entry.put("body_hash", recomputed)
        payload.put("body_hash", recomputed)
        base.put("operation_id", UUID.randomUUID().toString())
        return PromotionEnvelopeV1Helper.signStep(base)
    }

    private fun push(step: JsonNode): Pair<Int, JsonNode> {
        val request =
            HttpRequest
                .newBuilder(URI.create("http://localhost:$port/api/v1/promotion/push"))
                .header("Content-Type", "application/json")
                .header("DP-Promotion-Key", PROMOTION_KEY)
                .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(step)))
                .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        return response.statusCode() to mapper.readTree(response.body())
    }

    /** The `pipelines` and `pipeline_versions` rows of [step]'s pipeline. */
    private fun stored(step: ObjectNode): Pair<Int, Int> {
        val id = step["entries"][0]["identity"][0].asText()
        return count("SELECT COUNT(*) FROM pipelines WHERE id = '$id'") to
            count("SELECT COUNT(*) FROM pipeline_versions WHERE pipeline_id = '$id'")
    }

    private fun acceptedRows(): Int = count("SELECT COUNT(*) FROM audit_log WHERE event = 'auth.promotion.accepted'")

    private fun count(sql: String): Int {
        val pg = SharedE2e.postgres
        return DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows ->
                    rows.next()
                    rows.getInt(1)
                }
            }
        }
    }

    companion object {
        /**
         * A receiver refuses to boot while the database holds drafts, and other suites leave theirs in the shared one,
         * so it is cleared BEFORE this context starts. The default per-method lifecycle is what makes that the order.
         */
        @BeforeAll
        @JvmStatic
        fun clearDraftsBeforeTheReceiverBoots() = E2eClean.beforeContext()
    }
}
