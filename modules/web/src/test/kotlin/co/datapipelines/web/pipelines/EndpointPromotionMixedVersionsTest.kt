package co.datapipelines.web.pipelines

import co.datapipelines.application.endpoints.CurrentVersion
import co.datapipelines.application.endpoints.EndpointBodyContract
import co.datapipelines.application.endpoints.EndpointMethod
import co.datapipelines.application.endpoints.EndpointPinValidator
import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpoint
import co.datapipelines.application.endpoints.PublishedEndpointRepository
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.pipeline.PipelineRecord
import co.datapipelines.pipeline.PipelineRepository
import co.datapipelines.pipeline.PipelineVersionDetail
import co.datapipelines.pipeline.PipelineVersionStatus
import co.datapipelines.web.requestlimits.StrictRequestBodies
import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonInclude
import com.fasterxml.jackson.annotation.JsonProperty
import io.kotest.assertions.assertSoftly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.UUID

/**
 * #1153 — one build talking to its predecessor, in both directions (the brief's mixed-versions table; rest-api §18.1).
 *
 * "Predecessor" is the build before #1153 (`21c2572c0`, unchanged up to this lane's base): its capability object and
 * its endpoint entry are FROZEN below as test-local copies of `PromotionWire.kt` as they were there, so this suite keeps
 * meaning what it says after the live types move on. An import by a real predecessor build is not run: no such build is
 * on the test classpath, and these copies stand in for its wire.
 *
 * Writing uses the mapper the sender's target client writes with ([PipelineJson.objectMapper]); reading a batch as this
 * build uses [StrictRequestBodies.bind], the push route's binder.
 */
class EndpointPromotionMixedVersionsTest {
    private val writer = PipelineJson.objectMapper()

    @Test
    fun `this build's capabilities are exactly methods, exact pin and body modes`() {
        val written = writer.readTree(writer.writeValueAsString(EndpointPromotion.CAPABILITIES))

        written.fieldNames().asSequence().toSet() shouldBe setOf("methods", "exact_pin", "request_body_modes")
    }

    @Test
    fun `a predecessor reading this build's capabilities admits no method route`() {
        val legacy = writer.readValue(writer.writeValueAsString(EndpointPromotion.CAPABILITIES), LegacyCapabilities::class.java)

        assertSoftly {
            legacy.admits("POST", "none") shouldBe false
            legacy.admits("PUT", "none") shouldBe false
            legacy.admits("DELETE", "none") shouldBe false
        }
    }

    @Test
    fun `this build reading a predecessor's capabilities admits a method route whatever its grants promise says`() {
        listOf(true, false).forEach { grants ->
            val text =
                """{"methods":["POST","PUT","DELETE"],"exact_pin":true,"request_body_modes":["none","optional","required"],""" +
                    """"method_grants":$grants}"""

            writer.readValue(text, PromotionWire.EndpointCapabilities::class.java).admits("POST", "none") shouldBe true
        }
    }

    @Test
    fun `a predecessor reading this build's entries finds no key names and the method entry's pin as written`() {
        val entries = senderEntries()
        val batch = PromotionWire.Batch(sourceEnv = "dev", keyFingerprint = "f", workspace = "w", endpoints = entries)

        val legacy = writer.readValue(writer.writeValueAsString(batch), LegacyBatch::class.java)

        val (get, post) = legacy.endpoints.partition { it.method == null }.let { it.first.single() to it.second.single() }
        assertSoftly {
            get.path shouldBe "/lending/v1/home"
            get.bindings shouldBe emptyList()
            get.grants shouldBe null
            post.bindings shouldBe emptyList()
            post.grants shouldBe null
            post.method shouldBe "POST"
            post.pipelineVersion shouldBe 1
            post.pipelineBodyHash shouldBe "hash-1"
            post.requestBody shouldBe "none"
        }
    }

    @Test
    fun `this build reading a predecessor's batch keeps the declared members and drops the key names`() {
        val text =
            """
            {"source_env":"dev","key_fingerprint":"f","workspace":"w","endpoints":[
              {"path":"/lending/v1/home","pipeline":"lending_home","timeout_seconds":30,"description":"","bindings":["a"]},
              {"path":"/lending/v1/applications","pipeline":"lending_home","timeout_seconds":30,"description":"",
               "bindings":[],"method":"POST","pipeline_version":1,"pipeline_body_hash":"hash-1","request_body":"none",
               "grants":["a"]}
            ]}
            """.trimIndent()

        val batch = StrictRequestBodies.bind<PromotionWire.Batch>(StrictRequestBodies.MAPPER.readTree(text))

        batch.endpoints shouldBe
            listOf(
                PromotionWire.EndpointEntry(path = "/lending/v1/home", pipeline = "lending_home", timeoutSeconds = 30),
                PromotionWire.EndpointEntry(
                    path = "/lending/v1/applications",
                    pipeline = "lending_home",
                    timeoutSeconds = 30,
                    method = "POST",
                    pipelineVersion = 1,
                    pipelineBodyHash = "hash-1",
                    requestBody = "none",
                ),
            )
        // The receiver's method check accepts both: a method entry is judged on its method, pin and body mode only.
        EndpointPromotion(mockk(), mockk(), mockk(), mockk(), mockk()).refuseIfMethodUnsupported(batch.endpoints)
    }

    /** This build's sender over one GET API and one POST route of `lending_home`, to a capable receiver. */
    private fun senderEntries(): List<PromotionWire.EndpointEntry> {
        val endpoints = mockk<PublishedEndpointRepository>()
        val pipelines = mockk<PipelineRepository>()
        val pins = mockk<EndpointPinValidator>()
        val record =
            PipelineRecord(
                id = PIPELINE_ID,
                name = PIPELINE,
                displayName = PIPELINE,
                description = "",
                ownerId = ACTOR,
                currentVersion = 1,
                createdAt = Instant.EPOCH,
                updatedAt = Instant.EPOCH,
            )
        every { pipelines.findByName(WORKSPACE_ID, PIPELINE) } returns record
        every { pipelines.findVersionDetail(WORKSPACE_ID, PIPELINE_ID, 1) } returns
            PipelineVersionDetail(PIPELINE_ID, 1, PipelineVersionStatus.RELEASED, "hash-1", Instant.EPOCH, ACTOR)
        every { pins.bodyContract(WORKSPACE_ID, PIPELINE, 1) } returns EndpointBodyContract(EndpointBodyContract.Mode.NONE, emptyList())
        every { endpoints.findLegacy(WORKSPACE_ID) } returns emptyList()
        every { endpoints.findByWorkspace(WORKSPACE_ID) } returns
            listOf(published("/lending/v1/home", EndpointMethod.GET), published("/lending/v1/applications", EndpointMethod.POST))
        return EndpointPromotion(mockk(), mockk(), endpoints, pipelines, pins)
            .entriesFor(WORKSPACE_ID, listOf(PIPELINE), EndpointPromotion.CAPABILITIES)
    }

    private fun published(
        path: String,
        method: EndpointMethod,
    ) = PublishedEndpoint.of(
        id = UUID.randomUUID(),
        workspaceId = WORKSPACE_ID,
        pathPattern = path,
        isEnabled = true,
        createdBy = ACTOR,
        createdAt = Instant.EPOCH,
        updatedAt = Instant.EPOCH,
        current = CurrentVersion(1, PipelineVersionStatus.RELEASED, EndpointVersionBody(PIPELINE, 1, 30, "")),
        method = method,
    )

    /** FROZEN: the predecessor's `PromotionWire.EndpointCapabilities` (`21c2572c0`, `PromotionWire.kt:97-115`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LegacyCapabilities(
        @field:JsonProperty("methods") @get:JsonProperty("methods") @param:JsonProperty("methods")
        val methods: List<String> = emptyList(),
        @field:JsonProperty("exact_pin") @get:JsonProperty("exact_pin") @param:JsonProperty("exact_pin")
        val exactPin: Boolean = false,
        @field:JsonProperty("request_body_modes")
        @get:JsonProperty("request_body_modes")
        @param:JsonProperty("request_body_modes")
        val requestBodyModes: List<String> = emptyList(),
        @field:JsonProperty("method_grants") @get:JsonProperty("method_grants") @param:JsonProperty("method_grants")
        val methodGrants: Boolean = false,
    ) {
        fun admits(
            method: String,
            bodyMode: String,
        ): Boolean = exactPin && methodGrants && method in methods && bodyMode in requestBodyModes
    }

    /** FROZEN: the predecessor's `PromotionWire.EndpointEntry` (`21c2572c0`, `PromotionWire.kt:201-248`). */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LegacyEntry(
        @field:JsonProperty("path") @get:JsonProperty("path") @param:JsonProperty("path")
        val path: String,
        @field:JsonProperty("pipeline") @get:JsonProperty("pipeline") @param:JsonProperty("pipeline")
        val pipeline: String,
        @field:JsonProperty("timeout_seconds") @get:JsonProperty("timeout_seconds") @param:JsonProperty("timeout_seconds")
        val timeoutSeconds: Int? = null,
        @field:JsonProperty("description") @get:JsonProperty("description") @param:JsonProperty("description")
        val description: String = "",
        @field:JsonProperty("bindings") @get:JsonProperty("bindings") @param:JsonProperty("bindings")
        val bindings: List<String> = emptyList(),
        @field:JsonProperty("method") @get:JsonProperty("method") @param:JsonProperty("method")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val method: String? = null,
        @field:JsonProperty("pipeline_version") @get:JsonProperty("pipeline_version") @param:JsonProperty("pipeline_version")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineVersion: Int? = null,
        @field:JsonProperty("pipeline_body_hash")
        @get:JsonProperty("pipeline_body_hash")
        @param:JsonProperty("pipeline_body_hash")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val pipelineBodyHash: String? = null,
        @field:JsonProperty("request_body") @get:JsonProperty("request_body") @param:JsonProperty("request_body")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val requestBody: String? = null,
        @field:JsonProperty("grants") @get:JsonProperty("grants") @param:JsonProperty("grants")
        @JsonInclude(JsonInclude.Include.NON_NULL)
        val grants: List<String>? = null,
    )

    /** The predecessor's batch as far as this suite reads it: its endpoint entries; every other member ignored. */
    @JsonIgnoreProperties(ignoreUnknown = true)
    data class LegacyBatch(
        @field:JsonProperty("endpoints") @get:JsonProperty("endpoints") @param:JsonProperty("endpoints")
        val endpoints: List<LegacyEntry> = emptyList(),
    )

    private companion object {
        val WORKSPACE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-000000001153")
        val PIPELINE_ID: UUID = UUID.fromString("defa0000-0000-0000-0000-0000000011f1")
        val ACTOR: UUID = UUID.fromString("00000000-0000-0000-0000-0000000000aa")
        const val PIPELINE = "lending_home"
    }
}
