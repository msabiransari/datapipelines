package co.datapipelines.pipeline

import co.datapipelines.pipeline.PipelineErrorCodes.Validation
import com.fasterxml.jackson.databind.JsonNode
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldHaveMaxLength
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import org.junit.jupiter.api.Test
import java.security.MessageDigest
import java.util.UUID

/**
 * Wire contract, canonical body projection, strict pre-scan and output/eligibility rules for
 * `settings.result` (pipeline-contract §5.4, §12.8, #1287).
 */
class ResultSettingsContractTest {
    private val deserializer = PipelineDeserializer()
    private val serializer = PipelineSerializer()
    private val mapper = PipelineJson.objectMapper()
    private val workspaceId = UUID.fromString("00000000-0000-0000-0000-000000001287")

    @Test
    fun `canonical projections match the A1 table and preserve distinct hashes for omitted vs explicit SHORT`() {
        val absentBody = canonicalJson(pipelineJson(resultJson = null))
        val emptyObjBody = canonicalJson(pipelineJson(resultJson = "{}"))
        val cacheFalseBody = canonicalJson(pipelineJson(resultJson = """{"cache":false}"""))
        val explicitShortBody = canonicalJson(pipelineJson(resultJson = """{"retention":"SHORT"}"""))
        val cacheFalseShortBody = canonicalJson(pipelineJson(resultJson = """{"cache":false,"retention":"SHORT"}"""))
        val cacheFalseLongBody = canonicalJson(pipelineJson(resultJson = """{"cache":false,"retention":"LONG"}"""))
        val cacheTrueBody = canonicalJson(pipelineJson(resultJson = """{"cache":true}"""))
        val cacheTrueShortBody = canonicalJson(pipelineJson(resultJson = """{"cache":true,"retention":"SHORT"}"""))
        val cacheTrueLongBody = canonicalJson(pipelineJson(resultJson = """{"cache":true,"retention":"LONG"}"""))
        val standardBody = canonicalJson(pipelineJson(resultJson = """{"retention":"STANDARD"}"""))
        val extendedBody = canonicalJson(pipelineJson(resultJson = """{"cache":true,"retention":"EXTENDED"}"""))

        // absent, {}, {"cache":false} all project to absent with identical body and hash
        emptyObjBody shouldBe absentBody
        cacheFalseBody shouldBe absentBody
        sha256(emptyObjBody) shouldBe sha256(absentBody)
        sha256(cacheFalseBody) shouldBe sha256(absentBody)
        mapper.readTree(absentBody).path("settings").has("result") shouldBe false

        // {"retention":"SHORT"} and {"cache":false,"retention":"SHORT"} project to {"retention":"SHORT"}
        cacheFalseShortBody shouldBe explicitShortBody
        sha256(cacheFalseShortBody) shouldBe sha256(explicitShortBody)
        resultTree(explicitShortBody) shouldBe mapper.readTree("""{"retention":"SHORT"}""")

        // explicit SHORT differs from absent
        explicitShortBody shouldNotBe absentBody
        sha256(explicitShortBody) shouldNotBe sha256(absentBody)

        // {"cache":false,"retention":"LONG"} -> {"retention":"LONG"}
        resultTree(cacheFalseLongBody) shouldBe mapper.readTree("""{"retention":"LONG"}""")

        // {"cache":true} stays {"cache":true} and differs from {"cache":true,"retention":"SHORT"}
        resultTree(cacheTrueBody) shouldBe mapper.readTree("""{"cache":true}""")
        resultTree(cacheTrueShortBody) shouldBe mapper.readTree("""{"cache":true,"retention":"SHORT"}""")
        cacheTrueBody shouldNotBe cacheTrueShortBody
        sha256(cacheTrueBody) shouldNotBe sha256(cacheTrueShortBody)

        // {"cache":true,"retention":"LONG"}, STANDARD, EXTENDED
        resultTree(cacheTrueLongBody) shouldBe mapper.readTree("""{"cache":true,"retention":"LONG"}""")
        resultTree(standardBody) shouldBe mapper.readTree("""{"retention":"STANDARD"}""")
        resultTree(extendedBody) shouldBe mapper.readTree("""{"cache":true,"retention":"EXTENDED"}""")

        // In-memory model also canonicalizes on serialization
        val inMemory = deserializer.readOrThrow(pipelineJson(resultJson = null)).copy(
            settings = PipelineSettings(result = ResultSettings(cache = false, retention = null)),
        )
        serializer.write(inMemory) shouldBe absentBody
        deserializer.readOrThrow(pipelineJson(resultJson = """{"cache":false}""")).settings.result.shouldBeNull()
    }

    @Test
    fun `unknown sibling outside settings_result stays lenient`() {
        val raw =
            """
            {
              "schema_version": 1,
              "name": "test/sibling_lenient",
              "display_name": "Sibling",
              "description": "d",
              "settings": {"tempdb": {"engine": "H2"}, "future_sibling": {"x": 1}, "result": {"retention": "SHORT"}},
              "parameters": {},
              "nodes": [
                {"id": "q", "description": "d", "type": "DQL", "source": "pg-prod",
                 "template": {"id": "test/t.sql", "version": 1}, "depends_on": []}
              ]
            }
            """.trimIndent()
        val parsed = deserializer.readOrThrow(raw)
        parsed.settings.result shouldBe ResultSettings(cache = null, retention = ResultRetentionProfile.SHORT)
    }

    @Test
    fun `raw tree pre-scan rejects nulls, wrong types, string booleans, wrong case and unknown nested properties without echoing values`() {
        val secretMarker = "SENSITIVE_RAW_VALUE_999"
        val cases =
            listOf(
                Triple("null", "settings.result", "null"),
                Triple("123", "settings.result", "type"),
                Triple("\"SHORT\"", "settings.result", "type"),
                Triple("[]", "settings.result", "type"),
                Triple("""{"cache":null}""", "settings.result.cache", "null"),
                Triple("""{"retention":null}""", "settings.result.retention", "null"),
                Triple("""{"cache":"true"}""", "settings.result.cache", "type"),
                Triple("""{"cache":"false"}""", "settings.result.cache", "type"),
                Triple("""{"cache":1}""", "settings.result.cache", "type"),
                Triple("""{"retention":300}""", "settings.result.retention", "type"),
                Triple("""{"retention":true}""", "settings.result.retention", "type"),
                Triple("""{"retention":"short"}""", "settings.result.retention", "unsupported_profile"),
                Triple("""{"retention":"Long"}""", "settings.result.retention", "unsupported_profile"),
                Triple("""{"retention":"$secretMarker"}""", "settings.result.retention", "unsupported_profile"),
                Triple("""{"ttl":300}""", "settings.result.ttl", "unknown_property"),
                Triple("""{"ttl_seconds":300}""", "settings.result.ttl_seconds", "unknown_property"),
                Triple("""{"key":"$secretMarker"}""", "settings.result.key", "unknown_property"),
                Triple("""{"strategy":"lru"}""", "settings.result.strategy", "unknown_property"),
            )
        cases.forEach { (resultJson, expectedPath, expectedReason) ->
            withClue("input=$resultJson") {
                val outcome = deserializer.read(pipelineJson(resultJson = resultJson))
                val rejected = outcome.shouldBeInstanceOf<DeserializationOutcome.Rejected>()
                val failure = rejected.result.failures.single()
                failure.code shouldBe Validation.RESULT_SETTINGS_INVALID
                failure.path shouldBe expectedPath
                failure.details["reason"] shouldBe expectedReason
                failure.message shouldNotContain secretMarker
                failure.details.values.joinToString() shouldNotContain secretMarker
            }
        }

        // Long untrusted nested key path is truncated (#333)
        val longKey = "bad_prop_" + "x".repeat(300)
        val longOutcome = deserializer.read(pipelineJson(resultJson = """{"$longKey": "$secretMarker"}"""))
        val longFailure = longOutcome.shouldBeInstanceOf<DeserializationOutcome.Rejected>().result.failures.single()
        longFailure.code shouldBe Validation.RESULT_SETTINGS_INVALID
        longFailure.details["reason"] shouldBe "unknown_property"
        longFailure.path.shouldHaveMaxLength(MAX_REFLECTED_PATH_LENGTH + 1)
        longFailure.message shouldNotContain secretMarker
        longFailure.message shouldNotContain longKey
    }

    @Test
    fun `SettingsRules refuses cache or explicit retention without caller output with no_caller_output precedence`() {
        val validator = testValidator()

        // Pure write-back (no caller output) + explicit retention -> no_caller_output
        val noCallerRetention =
            deserializer.readOrThrow(
                pipelineJson(
                    resultJson = """{"retention":"LONG"}""",
                    nodesJson =
                        """[{"id":"w","description":"d","type":"DQL","source":"pg-prod",
                            "template":{"id":"test/t.sql","version":1},
                            "output":{"target":"datasource","datasource":"pg-prod","table":"out","mode":"append"},
                            "depends_on":[]}]""",
                ),
            )
        val r1 = validator.validate(noCallerRetention, workspaceId)
        val f1 = r1.failures.single { it.code == Validation.RESULT_OUTPUT_INVALID }
        f1.path shouldBe "settings.result.retention"
        f1.details["reason"] shouldBe "no_caller_output"

        // DML without caller output + cache: true -> no_caller_output wins over ineligible_graph
        val noCallerDmlCache =
            deserializer.readOrThrow(
                pipelineJson(
                    resultJson = """{"cache":true}""",
                    nodesJson =
                        """[{"id":"m","description":"d","type":"DML","source":"pg-prod","operation":"update",
                            "template":{"id":"test/t.sql","version":1},
                            "output":{"target":"discard"},
                            "depends_on":[]}]""",
                ),
            )
        val r2 = validator.validate(noCallerDmlCache, workspaceId)
        val outputFailures = r2.failures.filter { it.code == Validation.RESULT_OUTPUT_INVALID }
        outputFailures.map { it.details["reason"] } shouldContainExactly listOf("no_caller_output")
    }

    @Test
    fun `SettingsRules emits ineligible_graph for cache=true on each of the four local exclusions only`() {
        val validator = testValidator()

        val dmlWithCaller =
            pipelineJson(
                resultJson = """{"cache":true}""",
                nodesJson =
                    """[
                      {"id":"m","description":"d","type":"DML","source":"pg-prod","operation":"update",
                       "template":{"id":"test/t.sql","version":1},"output":{"target":"discard"},"depends_on":[]},
                      {"id":"q","description":"d","type":"DQL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},"depends_on":["m"]}
                    ]""",
            )
        val ddlWithCaller =
            pipelineJson(
                resultJson = """{"cache":true}""",
                nodesJson =
                    """[
                      {"id":"d","description":"d","type":"DDL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},"depends_on":[]},
                      {"id":"q","description":"d","type":"DQL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},"depends_on":["d"]}
                    ]""",
            )
        val datasourceOutWithCaller =
            pipelineJson(
                resultJson = """{"cache":true}""",
                nodesJson =
                    """[
                      {"id":"w","description":"d","type":"DQL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},
                       "output":{"target":"datasource","datasource":"pg-prod","table":"out","mode":"append"},
                       "depends_on":[]},
                      {"id":"q","description":"d","type":"DQL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},"depends_on":["w"]}
                    ]""",
            )
        val deliveryWithCaller =
            pipelineJson(
                resultJson = """{"cache":true}""",
                nodesJson =
                    """[
                      {"id":"q","description":"d","type":"DQL","source":"pg-prod",
                       "template":{"id":"test/t.sql","version":1},
                       "delivery":{"feed":"orders","id":"d1"},"depends_on":[]}
                    ]""",
            )

        listOf(
            "DML" to dmlWithCaller,
            "DDL" to ddlWithCaller,
            "NodeOutput.Datasource" to datasourceOutWithCaller,
            "delivery" to deliveryWithCaller,
        ).forEach { (label, raw) ->
            withClue(label) {
                val result = validator.validate(deserializer.readOrThrow(raw), workspaceId)
                val f = result.failures.single { it.code == Validation.RESULT_OUTPUT_INVALID }
                f.path shouldBe "settings.result.cache"
                f.details["reason"] shouldBe "ineligible_graph"
            }
        }

        // Uncached explicit retention on a DML pipeline with caller output is ALLOWED
        val dmlUncachedLong = dmlWithCaller.replace("""{"cache":true}""", """{"retention":"LONG"}""")
        val rUncached = validator.validate(deserializer.readOrThrow(dmlUncachedLong), workspaceId)
        rUncached.failures.filter { it.code == Validation.RESULT_OUTPUT_INVALID }.shouldBeEmpty()

        // PIPELINE and SCRIPT alone do not emit ineligible_graph
        val pipelineNodeCache =
            deserializer.readOrThrow(
                pipelineJson(
                    resultJson = """{"cache":true}""",
                    nodesJson =
                        """[{"id":"child","description":"d","type":"PIPELINE",
                            "pipeline":{"name":"test/child","version":1},
                            "output":{"target":"caller"},"depends_on":[]}]""",
                ),
            )
        val rPipe = validator.validate(pipelineNodeCache, workspaceId)
        rPipe.failures.filter { it.code == Validation.RESULT_OUTPUT_INVALID }.shouldBeEmpty()

        val scriptNodeCache =
            deserializer.readOrThrow(
                pipelineJson(
                    resultJson = """{"cache":true}""",
                    nodesJson =
                        """[
                          {"id":"s","description":"d","type":"DQL","source":"pg-prod",
                           "template":{"id":"test/t.sql","version":1},
                           "output":{"target":"tempdb","table":"stg"},"depends_on":[]},
                          {"id":"tr","description":"d","type":"SCRIPT",
                           "template":{"id":"test/tr.jsonata","version":1},
                           "inputs":{"rows":"stg"},
                           "output":{"target":"caller"},"depends_on":["s"]}
                        ]""",
                ),
            )
        val rScript = validator.validate(scriptNodeCache, workspaceId)
        rScript.failures.filter { it.code == Validation.RESULT_OUTPUT_INVALID }.shouldBeEmpty()
    }

    private fun canonicalJson(raw: String): String = serializer.write(deserializer.readOrThrow(raw))

    private fun resultTree(canonical: String): JsonNode = mapper.readTree(canonical).path("settings").path("result")

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun pipelineJson(
        resultJson: String?,
        nodesJson: String =
            """[{"id":"q","description":"d","type":"DQL","source":"pg-prod",
                "template":{"id":"test/t.sql","version":1},"depends_on":[]}]""",
    ): String {
        val resultPart = if (resultJson == null) "" else ""","result":$resultJson"""
        return """
            {
              "schema_version": 1,
              "name": "test/result_contract",
              "display_name": "Result contract",
              "description": "d",
              "settings": {"tempdb": {"engine": "H2"}$resultPart},
              "parameters": {},
              "nodes": $nodesJson
            }
        """.trimIndent()
    }

    private fun testValidator(): PipelineValidator = Fixtures.validator()
}
