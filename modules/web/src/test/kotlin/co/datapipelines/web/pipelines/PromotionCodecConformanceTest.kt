package co.datapipelines.web.pipelines

import co.datapipelines.application.promotion.PromotionPayloadJson
import co.datapipelines.application.promotion.StandardVersionedAdapter
import co.datapipelines.auth.PromotionProperties
import co.datapipelines.dependencies.CodecLimits
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.LogicalObjectKey
import co.datapipelines.dependencies.OwnerScope
import co.datapipelines.dependencies.PromotableExtensionTestSpi
import co.datapipelines.dependencies.PromotableFamily
import co.datapipelines.dependencies.PromotableFamilyRegistry
import co.datapipelines.dependencies.ScopedObjectKey
import co.datapipelines.pipeline.PipelineJson
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.TestRepoFiles
import co.datapipelines.web.parity.ParityContent
import co.datapipelines.web.parity.ParityDeployment
import co.datapipelines.web.parity.ParityScenario
import co.datapipelines.web.parity.ParityScene
import co.datapipelines.web.parity.ParityTarget
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldMatch
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.ServiceLoader

/**
 * One admission contract for every format-1 codec (#1290 P01a A1): the six System families as the application assembles them,
 * and each extension family found by `ServiceLoader`. The payloads are entries a real sender pushed, and the two recorded step
 * files, so the expected digests are stored hashes and none is computed by the codec under test.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PromotionCodecConformanceTest {
    private val scene = ParityScene(legacy = true).also { ParityScenario(it).press(ParityScenario.EVERYTHING) }
    private val registry = scene.source.bean<PromotableFamilyRegistry>()
    private val payloads: List<Payload> = pushed(scene.target.steps) + recorded() + extensions() + designs()

    /** One valid payload of [family] and the hash it was stored under. */
    private class Payload(
        val family: PromotableFamily<Any>,
        val json: ObjectNode,
        val hash: String,
    ) {
        val key get() = family.descriptor.key
        val text: String get() = json.toString()
    }

    @AfterAll
    fun close() = scene.close()

    @Test
    fun `every portable family of the product and of the test classpath is covered`() {
        val extensions = spis().map { it.declaration().key }

        payloads.map { it.key }.distinct() shouldContainExactlyInAnyOrder registry.portableKeys + extensions
        extensions.size shouldBe 1
    }

    @Test
    fun `a payload survives decode and encode member for member and has the digest it was stored under`() {
        eachPayload { payload ->
            val definition = payload.decode()
            val encoded = payload.family.encode(definition, FORMAT)

            PromotionPayloadJson.read(encoded) shouldBe payload.json
            payload.family.encode(payload.family.decode(encoded, FORMAT), FORMAT).decodeToString() shouldBe encoded.decodeToString()
            payload.family.digest(definition, FORMAT) shouldBe payload.hash
        }
    }

    /** A release the source stores with `3.10` in a fixture, read and encoded by its family: no member of it is read as a double. */
    @Test
    fun `a fixture's exact decimal is kept, in the payload and in the digest`() {
        val template = payloads.first { it.key == FamilyKey.TEMPLATE }.family
        val scope = OwnerScope.Workspace(ParityScene.SOURCE)
        for (name in listOf("fraction.jsonata", "body.jsonata")) {
            val key = ScopedObjectKey(scope, LogicalObjectKey.of("${ParityScene.ROOT}/$name"))
            val stored = checkNotNull(checkNotNull(template.storage).readReleased(scope, key, 1))
            val encoded = template.encode(stored, FORMAT)

            val hash = PromotionPayloadJson.read(encoded)["body_hash"].asText()
            withClue(name) { template.digest(template.decode(encoded, FORMAT), FORMAT) shouldBe hash }
            if (name.startsWith("fraction")) encoded.decodeToString() shouldContain "3.10"
        }
    }

    @Test
    fun `a sidecar travels and is outside the digest`() {
        val pipelinePayload = payloads.first { it.key == FamilyKey.PIPELINE && it.json.path("caller_output").size() > 0 }
        val without = pipelinePayload.json.deepCopy().apply { remove("caller_output") }
        val definition = pipelinePayload.decode(without.toString())
        pipelinePayload.family.digest(definition, FORMAT) shouldBe pipelinePayload.hash

        // #1291 A4: template citations (`implements`) are omitted on the promotion codec and refused if supplied.
        val templatePayloads = payloads.filter { it.key == FamilyKey.TEMPLATE }
        templatePayloads.forEach { tpl ->
            tpl.json.has("implements") shouldBe false
            tpl.refuses(
                tpl.json
                    .deepCopy()
                    .apply { putArray("implements").add("local-citation") }
                    .toString(),
            ) shouldContain "implements"
        }
    }

    @Test
    fun `an undeclared member is refused at the top and inside each family's nested objects`() {
        eachPayload { payload ->
            payload.refuses(
                payload.json
                    .deepCopy()
                    .put(EXTRA, 1)
                    .toString(),
            ) shouldContain EXTRA
        }
        for ((family, pointer) in NESTED) {
            val payload = payloads.first { it.key == family && it.json.at(pointer) is ObjectNode }
            val changed = payload.json.deepCopy()
            (changed.at(pointer) as ObjectNode).put(EXTRA, 1)
            withClue("$family at $pointer") { payload.refuses(changed.toString()) }
        }
    }

    @Test
    fun `ambiguous JSON is refused - a duplicate key, content after the root, another root, a wrong scalar`() {
        eachPayload { payload ->
            payload.refuses("""{"version":${payload.json["version"]},""" + payload.text.drop(1))
            payload.refuses(payload.text + " {}")
            payload.refuses("[]")
            payload.refuses("[${payload.text}]")
            payload.refuses("")
            payload.refuses(
                payload.json
                    .deepCopy()
                    .put("version", payload.json["version"].asText())
                    .toString(),
            )
            payload.refuses(
                payload.json
                    .deepCopy()
                    .put("version", 0)
                    .toString(),
            )
        }
    }

    @Test
    fun `an unsupported format is refused to encode, to decode and to digest`() {
        eachPayload { payload ->
            val definition = payload.decode()
            val unsupported = if (payload.key.wire == "page") 3 else 2
            for (format in listOf(0, unsupported)) {
                shouldThrow<IllegalArgumentException> { payload.family.encode(definition, format) }
                shouldThrow<IllegalArgumentException> { payload.family.decode(payload.text.encodeToByteArray(), format) }
                shouldThrow<IllegalArgumentException> { payload.family.digest(definition, format) }
            }
        }
    }

    @Test
    fun `the byte and depth limits are refused by the admission pass, before a member is judged`() {
        val nested = """{"a":""".repeat(NESTING) + "1" + "}".repeat(NESTING)
        nested.length shouldBeLessThan SMALL_PAYLOAD
        eachPayload { payload ->
            payload.refuses(payload.text, CodecLimits(maxBytes = payload.text.encodeToByteArray().size - 1)) shouldContain "bytes"
            val refusal = payload.refuses(nested, CodecLimits(maxDepth = MAX_DEPTH))
            if (payload.key in registry.portableKeys) refusal shouldContain "depth"
        }
    }

    @Test
    fun `a body under another hash is refused by the receiver with nothing stored, and stored under its own`() {
        ParityDeployment("fresh", PromotionProperties(serverKey = ParityScene.KEY), authoring = false).use { receiver ->
            ParityContent(receiver).apply {
                people()
                workspace(ParityScene.TARGET, ParityScene.WORKSPACE)
                datasource(ParityScene.TARGET)
            }
            ParityTarget { receiver }.use { target ->
                for (step in scene.target.steps) {
                    val before = stored(receiver)

                    val refused = shouldThrow<DatapipelinesException> { target.apply(underAnotherHash(step)) }

                    withClue(refused.message) { refused.code shouldMatch HASH_REFUSAL }
                    stored(receiver) shouldBe before
                    target.apply(step)
                }
            }
        }
    }

    private fun underAnotherHash(step: JsonNode): JsonNode {
        val wrong = step.deepCopy<JsonNode>() as ObjectNode
        wrong.put(
            "operation_id",
            java.util.UUID
                .randomUUID()
                .toString(),
        )
        wrong.put("step_id", 1)
        wrong.path("entries").forEach { entry ->
            val obj = entry as ObjectNode
            obj.put("body_hash", "f".repeat(64))
            (obj["payload"] as? ObjectNode)?.put("body_hash", "f".repeat(64))
        }
        val forPlan = wrong.deepCopy()
        forPlan.remove("plan_sha256")
        forPlan.remove("payload_sha256")
        val planArr = PromotionWireParser.EXACT_STRICT_MAPPER.createArrayNode().add(forPlan)
        wrong.put(
            "plan_sha256",
            co.datapipelines.application.promotion.PromotionCanonicalJson
                .sha256Hex(planArr),
        )
        val forPayload = wrong.deepCopy()
        forPayload.remove("payload_sha256")
        wrong.put(
            "payload_sha256",
            co.datapipelines.application.promotion.PromotionCanonicalJson
                .sha256Hex(forPayload),
        )
        return wrong
    }

    private fun eachPayload(check: (Payload) -> Unit) = payloads.forEach { withClue("${it.key.wire} ${it.text.take(CLUE)}") { check(it) } }

    private fun Payload.decode(json: String = text): Any = family.decode(json.encodeToByteArray(), FORMAT)

    /** The refusal's message, with every cause's: no refusal may be anything but an argument's. */
    private fun Payload.refuses(
        json: String,
        limits: CodecLimits = CodecLimits.DEFAULT,
    ): String {
        val refused = shouldThrow<IllegalArgumentException> { family.decode(json.encodeToByteArray(), FORMAT, limits) }
        return generateSequence<Throwable>(refused) { it.cause }.joinToString { it.message.orEmpty() }
    }

    private fun stored(server: ParityDeployment): List<Int> =
        (ARMS.values + listOf("shape_versions", "page_versions")).map { table ->
            checkNotNull(server.jdbc.jdbcTemplate.queryForObject("SELECT count(*) FROM $table", Int::class.java))
        }

    @Suppress("UNCHECKED_CAST")
    private fun pushed(steps: List<JsonNode>): List<Payload> =
        steps.flatMap { step ->
            val familyWire = step.path("family").asText()
            val family = registry.portable.single { it.descriptor.key.wire == familyWire }
            step.path("entries").map { entry ->
                Payload(
                    family as PromotableFamily<Any>,
                    PromotionPayloadJson.read(PromotionWireParser.EXACT_STRICT_MAPPER.writeValueAsBytes(entry["payload"])),
                    entry["body_hash"].asText(),
                )
            }
        }

    private fun recorded(): List<Payload> =
        listOf("template-step.json" to FamilyKey.TEMPLATE, "pipeline-step.json" to FamilyKey.PIPELINE).flatMap { (file, key) ->
            val step = MAPPER.readTree(TestRepoFiles.read("tests/integration-tests/src/test/resources/promotion-step/$file"))
            val family = registry.portable.single { it.descriptor.key == key }
            (step[if (key == FamilyKey.TEMPLATE) "templates" else "pipelines"] as ArrayNode).map { payloadOf(family, it) }
        }

    /** The body alone: [STEP_MEMBERS] are the step's and the old wire's, read by no receiver. */
    @Suppress("UNCHECKED_CAST")
    private fun payloadOf(
        family: PromotableFamily<*>,
        entry: JsonNode,
    ) = Payload(family as PromotableFamily<Any>, exact(entry).apply { remove(STEP_MEMBERS) }, entry["body_hash"].asText())

    private fun exact(entry: JsonNode) = PromotionPayloadJson.read(MAPPER.writeValueAsBytes(entry))

    @Suppress("UNCHECKED_CAST")
    private fun extensions(): List<Payload> =
        spis().flatMap { spi ->
            val bridge = InMemoryExtensionBridge(spi.declaration().key)
            val family = spi.createFamily(StandardVersionedAdapter.factoryForBridge(bridge)) as PromotableFamily<Any>
            spi.fixtureSpec().sampleRecords.map {
                Payload(family, PromotionPayloadJson.read(it.payloadBytes), it.expectedBodyHash)
            }
        }

    private val shape get() =
        """
        {"name":"FaqEntry","fields":[
        {"id":"question","label":"Question","type":"STRING","nullable":false},
        {"id":"answer","label":"Answer","type":"STRING","nullable":false}],
        "projections":{"public":["question","answer"],"editor":["question","answer"]}}
        """.trimIndent()

    private val page get() =
        """
        {"name":"About","site":"community","route":"/safe","title":"About us",
        "metadata":{"description":"Who we are","index":true},"layout":"single-column@1",
        "theme":{"preset":"light"},"access_policy":"public-directory",
        "slots":{"main":[{"id":"intro","component":"heading@1","props":{"text":"Welcome"}}]},
        "parameters":{},"bindings":{}}
        """.trimIndent()

    private fun designs(): List<Payload> =
        listOf(
            design("shape", shape, "a30b53e21431373d59245322cf11918a23f7b680bfe823e68ddf529842233258"),
            design("page", page, "64b203fc700cae85d5384bd1aa0422815c114c3ca431182838e3291e4ec210c0"),
        )

    @Suppress("UNCHECKED_CAST")
    private fun design(
        wire: String,
        definition: String,
        hash: String,
    ): Payload {
        val family = registry.portable.single { it.descriptor.key.wire == wire }
        val body = """{"version":1,"definition":$definition,"pins":[]}"""
        return Payload(family as PromotableFamily<Any>, PromotionPayloadJson.read(body.toByteArray()), hash)
    }

    private fun spis(): List<PromotableExtensionTestSpi> = ServiceLoader.load(PromotableExtensionTestSpi::class.java).toList()

    private companion object {
        val MAPPER = PipelineJson.objectMapper()
        const val FORMAT = 1
        val STEP_MEMBERS = listOf("pins", "created_at", "updated_at", "current_version", "status")

        /** Each receiver's own refusal of a hash that is not its content's. */
        val HASH_REFUSAL = Regex(".*\\.(hash_mismatch|conflict)")
        const val EXTRA = "unexpected_extra"
        const val NESTING = 80
        const val SMALL_PAYLOAD = 600
        const val MAX_DEPTH = 4
        const val CLUE = 120

        /** The push body's arms in rank order, each with the version table it fills. */
        val ARMS =
            linkedMapOf(
                "templates" to "template_versions",
                "parameter_sets" to "parameter_set_versions",
                "pipelines" to "pipeline_versions",
                "visualizations" to "visualization_versions",
                "dashboards" to "dashboard_versions",
                "endpoints" to "published_endpoint_versions",
            )

        val NESTED =
            listOf(
                FamilyKey("shape") to "/definition",
                FamilyKey("page") to "/definition",
                FamilyKey.TEMPLATE to "/imports/0",
                FamilyKey.TEMPLATE to "/contract",
                FamilyKey.TEMPLATE to "/tests/0",
                FamilyKey.PARAMETER_SET to "/parameters/0",
                FamilyKey.PARAMETER_SET to "/parameters/0/source",
                FamilyKey.PIPELINE to "/nodes/0",
                FamilyKey.PIPELINE to "/nodes/0/template",
                FamilyKey.PIPELINE to "/caller_output/0",
                FamilyKey.VISUALIZATION to "/renderer",
                FamilyKey.DASHBOARD to "/sources/0",
                FamilyKey.DASHBOARD to "/layout/grid/0",
            )
    }
}
