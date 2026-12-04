package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointKeyCount
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersion
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineVersionStatus
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1153, level 2 (promotion-tree-walk D5, R9; Security 1 and 5) — nothing about API keys travels in a promotion step.
 *
 * Sender: an API release's entry, written by [EndpointPromotion.entryOf], carries the route (path and method, `GET`
 * included), the release's number and stored hash and its four hashed fields, and no member that names a key — neither
 * `bindings` nor `grants`. The entry is built from the version repository alone; the receiver's key count, the
 * collaborator's third part, is never asked by the sender (it is a strict mock here, so a read would throw).
 *
 * Receiver: the API's step port reads the level-2 members and nothing else; an older sender's key members in an entry
 * reach no write. Who may call a promoted API is the receiver's own bindings (the two-server cases).
 */
class PromotionEndpointKeysTest {
    private val versions = mockk<PublishedEndpointVersionRepository>()
    private val importer = mockk<EndpointPromotionImport>(relaxed = true)
    private val promotion = EndpointPromotion(versions, importer, mockk<EndpointKeyCount>())

    @Test
    fun `the sender's entries for a GET API and a POST route carry the route and the release and no key member`() {
        stored("/lending/v1/home", EndpointMethod.GET, 2, "hash-get")
        stored("/lending/v1/applications", EndpointMethod.POST, 1, "hash-post")

        val get = checkNotNull(promotion.entryOf(WORKSPACE_ID, "/lending/v1/home", 2)) { "the GET release is RELEASED" }
        val post = checkNotNull(promotion.entryOf(WORKSPACE_ID, "POST /lending/v1/applications", 1)) { "the POST release is RELEASED" }
        val written =
            listOf(get, post).map { PipelineJson.objectMapper().readTree(PipelineJson.objectMapper().writeValueAsString(it)) }

        // FIRST the floor: both routes travel, each with what identifies it on the wire.
        withClue("the GET entry as written: ${written[0]}") {
            written[0].path("path").asText() shouldBe "/lending/v1/home"
            written[0].path("method").asText() shouldBe "GET"
            written[0].path("version").asInt() shouldBe 2
            written[0].path("body_hash").asText() shouldBe "hash-get"
        }
        withClue("the POST entry as written: ${written[1]}") {
            written[1].path("method").asText() shouldBe "POST"
            written[1].path("pipeline").asText() shouldBe "lending_home"
            written[1].path("pipeline_version").asInt() shouldBe 1
        }
        // THEN the property: no entry carries a member that names a key.
        written.map { entry ->
            entry
                .fieldNames()
                .asSequence()
                .filter { it in KEY_MEMBERS }
                .toList()
        } shouldBe
            listOf(emptyList(), emptyList())
    }

    @Test
    fun `an older sender's key members in an API entry are read by no row and reach no write`() {
        val body =
            PipelineJson.objectMapper().readTree(
                """
                {"path": "/lending/v1/home", "method": "GET", "version": 1, "body_hash": "h1", "pipeline": "lending_home",
                 "pipeline_version": 1, "timeout_seconds": 30, "description": "",
                 "bindings": [{"key": "k1", "prefix": "/lending"}], "grants": [{"key": "k2"}], "callable_keys": 99}
                """.trimIndent(),
            ) as ObjectNode
        every { importer.parse("/lending/v1/home") } returns EndpointPath.parse("/lending/v1/home").getOrThrow()
        val port = EndpointStepPort(importer, mockk<EndpointKeyCount>())
        val entry = PromotionStepShape.Entry(0, "/lending/v1/home", 1, emptyList(), body)

        val item = port.read(WORKSPACE_ID, entry)
        port.land(WORKSPACE_ID, item, ACTOR)

        val landed = slot<EndpointPromotionImport.Release>()
        verify(exactly = 1) { importer.land(WORKSPACE_ID, any(), capture(landed), ACTOR) }
        withClue("the release the import stores is the route, the number, the hash and the four fields - nothing else") {
            landed.captured shouldBe
                EndpointPromotionImport.Release(
                    EndpointMethod.GET,
                    "/lending/v1/home",
                    1,
                    "h1",
                    EndpointVersionBody("lending_home", 1, 30, ""),
                )
        }
    }

    private fun stored(
        path: String,
        method: EndpointMethod,
        version: Int,
        hash: String,
    ) {
        val endpointId = UUID.randomUUID()
        every { versions.findByPath(WORKSPACE_ID, path, version, method) } returns
            (
                PublishedEndpointVersionRepository.EntityRead(endpointId, version, enabled = true) to
                    PublishedEndpointVersion(
                        endpointId = endpointId,
                        version = version,
                        status = PipelineVersionStatus.RELEASED,
                        body = EndpointVersionBody("lending_home", 1, 30, ""),
                        bodyHash = hash,
                        createdAt = Instant.EPOCH,
                        createdBy = ACTOR,
                        releasedAt = Instant.EPOCH,
                        releasedBy = ACTOR,
                    )
            )
    }

    private companion object {
        val WORKSPACE_ID: UUID = UUID.randomUUID()
        val ACTOR: UUID = UUID.randomUUID()
        val KEY_MEMBERS = setOf("bindings", "grants", "keys", "key_ids")
    }
}
