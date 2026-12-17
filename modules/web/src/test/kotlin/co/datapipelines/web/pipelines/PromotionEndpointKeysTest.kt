package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.EndpointKeyCount
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPath
import co.datapipelines.application.endpoints.EndpointPromotionImport
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersion
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.BuiltInPromotableFamilies
import co.datapipelines.dependencies.FamilyKey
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
 * Sender: an API release's entry, written by [PromotionStepPayloads], carries the route (path and method, `GET`
 * included), the release's number and stored hash and its four hashed fields, and no member that names a key — neither
 * `bindings` nor `grants`. The entry is built by the API family's storage and codec from the version repository alone; every other
 * repository is a strict mock here, so a read of anything else would throw.
 *
 * Receiver: the API's step port reads the level-2 members and nothing else; an older sender's key members in an entry
 * reach no write. Who may call a promoted API is the receiver's own bindings (the two-server cases).
 */
class PromotionEndpointKeysTest {
    private val versions = mockk<PublishedEndpointVersionRepository>()
    private val pipelines = mockk<co.datapipelines.pipeline.PipelineRepository>(relaxed = true)
    private val importer = mockk<EndpointPromotionImport>(relaxed = true)
    private val payloads =
        PromotionStepPayloads(
            BuiltInPromotableFamilies.readOnlyRegistry(pipelines, mockk(), mockk(), mockk(), mockk(), versions),
        )

    @Test
    fun `the sender's entries for a GET API and a POST route carry the route and the release and no key member`() {
        stored("/lending/v1/home", EndpointMethod.GET, 2, "hash-get")
        stored("/lending/v1/applications", EndpointMethod.POST, 1, "hash-post")

        every { versions.hashOf(any()) } returns "recomputed"
        val get = payloads.stepEntryOf(WORKSPACE_ID, FamilyKey.API_ENDPOINT, release("/lending/v1/home", 2, "hash-get"), 1)
        val post = payloads.stepEntryOf(WORKSPACE_ID, FamilyKey.API_ENDPOINT, release("POST /lending/v1/applications", 1, "hash-post"), 1)
        val written =
            listOf(get, post).map { PipelineJson.objectMapper().readTree(PipelineJson.objectMapper().writeValueAsString(it)) }

        // FIRST the floor: both routes travel, each with what identifies it on the wire.
        withClue("the GET entry as written: ${written[0]}") {
            written[0].path("identity").map { it.asText() } shouldBe listOf("/lending/v1/home", "GET")
            written[0].path("payload").path("path").asText() shouldBe "/lending/v1/home"
            written[0].path("payload").path("method").asText() shouldBe "GET"
            written[0].path("version").asInt() shouldBe 2
            written[0].path("body_hash").asText() shouldBe "hash-get"
        }
        withClue("the POST entry as written: ${written[1]}") {
            written[1].path("identity").map { it.asText() } shouldBe listOf("/lending/v1/applications", "POST")
            written[1].path("payload").path("method").asText() shouldBe "POST"
            written[1].path("payload").path("pipeline").asText() shouldBe "lending_home"
            written[1].path("payload").path("pipeline_version").asInt() shouldBe 1
        }
        // THEN the property: no entry or payload carries a member that names a key.
        written.map { entry ->
            (entry.fieldNames().asSequence() + entry.path("payload").fieldNames().asSequence())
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
        val entry =
            PromotionStepShape.Entry(
                index = 0,
                key = co.datapipelines.dependencies.LogicalObjectKey(listOf("/lending/v1/home", "GET")),
                id = "/lending/v1/home",
                version = 1,
                bodyHash = "h1",
                wirePins = emptyList(),
                body = body,
            )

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

    private fun release(
        route: String,
        version: Int,
        hash: String,
    ) = PlannedRelease(route, version, hash, route, emptyList())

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
