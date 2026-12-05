package co.datapipelines.dependencies.wire

import co.datapipelines.dependencies.AccessMode
import co.datapipelines.dependencies.ConstraintKind
import co.datapipelines.dependencies.DiagnosticKind
import co.datapipelines.dependencies.FamilyKey
import co.datapipelines.dependencies.Lifecycle
import co.datapipelines.dependencies.LimitKind
import co.datapipelines.dependencies.OperationalKind
import co.datapipelines.dependencies.PromotionCapability
import co.datapipelines.dependencies.Relationship
import co.datapipelines.dependencies.ReleaseCapability
import co.datapipelines.dependencies.Resolution
import co.datapipelines.dependencies.ScheduleCondition
import co.datapipelines.dependencies.SelectorKind
import co.datapipelines.dependencies.VersionKind
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import org.junit.jupiter.api.Test
import java.util.UUID

/**
 * Section F / A47 contract half: the §11.1 schema and its goldens. Every golden validates; every schema enum equals a
 * B.1 vocabulary in both directions; every token, variant and value of those vocabularies appears in at least one golden
 * (the expected sets are DERIVED from the Kotlin types, so a new token without a golden is red by construction).
 */
class WireContractTest {
    @Test
    fun `the golden directory is on the classpath, non-empty, and every golden validates against its shape`() {
        WireFiles.data.keys.shouldNotBeEmpty()
        WireFiles.refusals.keys.shouldNotBeEmpty()
        val data = WireFiles.validator()
        val details = WireFiles.validator("error_details")
        WireFiles.data.forEach { (case, json) -> withClue(case) { data.validate(json).shouldBeEmpty() } }
        WireFiles.refusals.forEach { (case, json) -> withClue(case) { details.validate(json).shouldBeEmpty() } }
    }

    @Test
    fun `the schema is 2020-12, its id carries v1 and schema_version is the constant 1`() {
        WireFiles.schema.path("\$schema").asText() shouldBe "https://json-schema.org/draft/2020-12/schema"
        WireFiles.schema.path("\$id").asText() shouldBe DependencyWire.SCHEMA_ID
        DependencyWire.SCHEMA_ID shouldContain "/v1/"
        val version =
            WireFiles.schema
                .path("\$defs")
                .path("data")
                .path("properties")
                .path("schema_version")
        version.path("const").asInt() shouldBe DependencyWire.SCHEMA_VERSION
        WireFiles.data.values.forEach { it.path("schema_version").asInt() shouldBe DependencyWire.SCHEMA_VERSION }
    }

    @Test
    fun `every schema enum is a closed B_1 vocabulary, compared in both directions`() {
        val vocabularies =
            mapOf(
                "family" to FamilyKey.PRODUCTION.keys.map { it.wire },
                "version_kind" to VersionKind.entries.map { it.wire },
                "selector_kind" to SelectorKind.entries.map { it.wire },
                "resolution" to Resolution.entries.map { it.wire },
                "lifecycle" to Lifecycle.entries.map { it.wire },
                "schedule_condition" to ScheduleCondition.entries.map { it.wire },
                "release_capability" to ReleaseCapability.entries.map { it.wire },
                "promotion_capability" to PromotionCapability.entries.map { it.wire },
                "relationship" to Relationship.entries.map { it.wire },
                "access_mode" to AccessMode.entries.map { it.wire },
                "diagnostic_code" to DiagnosticKind.entries.map { it.wire },
                "request_field" to RequestField.entries.map { it.wire },
                "refusal_reason" to RefusalReason.entries.map { it.wire },
                "target_state" to TargetState.entries.map { it.wire },
            )
        val defs = WireFiles.schema.path("\$defs")
        val enumDefs =
            defs
                .properties()
                .filter { it.value.has("enum") }
                .map { it.key }
                .toSet()
        enumDefs shouldBe vocabularies.keys
        vocabularies.forEach { (def, tokens) -> withClue(def) { WireFiles.enumOf(def) shouldBe tokens.toSet() } }

        val constraintKinds =
            defs.path("constraint").path("oneOf").map {
                it
                    .path("properties")
                    .path("kind")
                    .path("const")
                    .asText()
            }
        constraintKinds.toSet() shouldBe ConstraintKind.entries.map { it.wire }.toSet()
        val operational =
            defs
                .properties()
                .map { it.key }
                .filter { it.startsWith("operational_") }
                .map { it.removePrefix("operational_") }
        operational.toSet() shouldBe OperationalKind.entries.map { it.family.wire }.toSet()
    }

    @Test
    fun `every token, variant and value is covered by at least one golden - counted, expected sets from the types`() {
        val c = Coverage(WireFiles.data.values)
        assertCovered("relationship", Relationship.entries.map { it.wire }, c.relationships)
        assertCovered("constraint kind", ConstraintKind.entries.map { it.wire }, c.constraintKinds)
        assertCovered("datasource access mode", AccessMode.entries.map { it.wire }, c.accessModes)
        assertCovered("resolution", Resolution.entries.map { it.wire }, c.resolutions)
        assertCovered("lifecycle", Lifecycle.entries.map { it.wire }, c.lifecycles)
        assertCovered("diagnostic code", DiagnosticKind.entries.map { it.wire }, c.diagnosticCodes)
        assertCovered("LIMIT kind (named with its maximum)", LimitKind.entries.map { it.wire }, c.limitKinds)
        assertCovered("acyclic", listOf("true", "false", "null"), c.acyclic)
        assertCovered("operational variant", OperationalKind.entries.map { it.family.wire }, c.operationalVariants)
        assertCovered("schedule condition", ScheduleCondition.entries.map { it.wire }, c.operationalValues("schedule", "condition"))
        listOf("api_endpoint" to "enabled", "datasource" to "readonly", "visualization" to "evidence_ready").forEach { (family, field) ->
            assertCovered("$family $field", listOf("true", "false"), c.operationalValues(family, field))
        }
        assertCovered("family", FamilyKey.PRODUCTION.keys.map { it.wire }, c.families)
        assertCovered("target state", TargetState.entries.map { it.wire }, c.targetStates)
        withClue("#888: at least one node carries no mark (target null)") { c.unmarkedNodes shouldBeGreaterThanOrEqual 1 }
        withClue("an INCOMPLETE_VIEW diagnostic names no node and no edge") { c.incompleteViewWithoutIds shouldBeGreaterThanOrEqual 1 }
    }

    @Test
    fun `every request-rule refusal reason has exactly one details golden naming its field`() {
        val byReason = WireFiles.refusals.values.groupBy { it.path("reason").asText() }
        byReason.keys shouldBe RefusalReason.entries.map { it.wire }.toSet()
        byReason.forEach { (reason, files) -> withClue(reason) { files.size shouldBe 1 } }
        WireFiles.refusals.values.forEach { (it.path("field").asText() in RequestField.entries.map(RequestField::wire)) shouldBe true }
        WireFiles.refusals.keys shouldBe RefusalReason.entries.map { WireFiles.REFUSAL_PREFIX + it.wire.replace('_', '-') }.toSet()
    }

    @Test
    fun `every golden edge is a section 6 row between its endpoint families, and every edge endpoint is a node`() {
        WireFiles.data.forEach { (case, json) ->
            val families = json.items("nodes").associate { it.path("node_id").asText() to FamilyKey(it.path("family").asText()) }
            json.items("roots").forEach { withClue("$case root") { families.containsKey(it.asText()) shouldBe true } }
            json.items("edges").forEach { edge ->
                val from = families.getValue(edge.path("from").asText())
                val to = families.getValue(edge.path("to").asText())
                withClue("$case ${edge.path("edge_id").asText()}") {
                    edge.path("relationship").asText() shouldBe Relationship.between(from, to)?.wire
                }
            }
        }
    }

    @Test
    fun `the request shape states the field rules a schema can state`() {
        val request = WireFiles.validator("request")
        val uuid = "7d2c0000-0000-4000-8000-000000000009"
        val accepted =
            listOf(
                mapOf("family" to "pipeline", "name" to "test_widget/report", "version" to "2"),
                mapOf("family" to "schedule", "id" to uuid),
                mapOf("family" to "datasource", "name" to "test_widget_warehouse"),
            )
        val refused =
            mapOf(
                "non-UUID schedule id" to mapOf("family" to "schedule", "id" to "nightly"),
                "upper-case UUID" to mapOf("family" to "schedule", "id" to uuid.uppercase()),
                "name with id" to mapOf("family" to "schedule", "id" to uuid, "name" to "x"),
                "version on a datasource" to mapOf("family" to "datasource", "name" to "w", "version" to "1"),
                "missing version" to mapOf("family" to "template", "name" to "test_widget/query"),
                "leading zero" to mapOf("family" to "pipeline", "name" to "test_widget/report", "version" to "02"),
                "current" to mapOf("family" to "pipeline", "name" to "test_widget/report", "version" to "current"),
                "201 characters" to mapOf("family" to "pipeline", "name" to "a".repeat(201), "version" to "1"),
                "unknown family" to mapOf("family" to "test_widget", "name" to "x", "version" to "1"),
                "unknown field" to mapOf("family" to "pipeline", "name" to "x", "version" to "1", "client_flag" to "1"),
            )
        accepted.forEach { withClue(it) { request.validate(WireFiles.mapper.valueToTree<JsonNode>(it)).shouldBeEmpty() } }
        refused.forEach { (case, value) ->
            withClue(case) { request.validate(WireFiles.mapper.valueToTree<JsonNode>(value)).shouldNotBeEmpty() }
        }
    }

    @Test
    fun `the request ceiling allows only API mutation method prefixes beyond the native path budget`() {
        val request = WireFiles.validator("request")
        val path = "/mix/v1/" + "a".repeat(64) + "/" + "b".repeat(64) + "/" + "c".repeat(62)
        path.length shouldBe 200
        for (prefix in listOf("", "POST ", "PUT ", "DELETE ")) {
            val value = mapOf("family" to "api_endpoint", "name" to prefix + path, "version" to "1")
            request.validate(WireFiles.mapper.valueToTree<JsonNode>(value)).shouldBeEmpty()
            request.validate(WireFiles.mapper.valueToTree<JsonNode>(value + ("name" to prefix + path + "x"))).shouldNotBeEmpty()
        }
        for (family in listOf("api_endpoint", "pipeline")) {
            for (prefix in listOf("GET ", "PATCH ", "post ")) {
                val value = mapOf("family" to family, "name" to prefix + path, "version" to "1")
                request.validate(WireFiles.mapper.valueToTree<JsonNode>(value)).shouldNotBeEmpty()
            }
        }
        val pipeline = mapOf("family" to "pipeline", "name" to "POST $path", "version" to "1")
        request.validate(WireFiles.mapper.valueToTree<JsonNode>(pipeline)).shouldNotBeEmpty()
        val longVersion = mapOf("family" to "api_endpoint", "name" to path, "version" to "1".repeat(201))
        request.validate(WireFiles.mapper.valueToTree<JsonNode>(longVersion)).shouldNotBeEmpty()
    }

    @Test
    fun `the data shape refuses an acyclic flag on an incomplete graph and an INCOMPLETE_VIEW naming a node`() {
        val data = WireFiles.validator()
        val incomplete = WireFiles.data.getValue("diagnostic-incomplete-view").deepCopy<JsonNode>()
        (incomplete as ObjectNode).put("acyclic", true)
        data.validate(incomplete).shouldNotBeEmpty()
        val named = WireFiles.data.getValue("diagnostic-incomplete-view").deepCopy<JsonNode>()
        (named.path("diagnostics").first() as ObjectNode).put("node_id", "n0")
        data.validate(named).shouldNotBeEmpty()
        val camel = WireFiles.data.getValue("acyclic-true").deepCopy<JsonNode>()
        (camel as ObjectNode).set<JsonNode>("observedAt", camel.remove("observed_at"))
        data.validate(camel).shouldNotBeEmpty()
    }

    @Test
    fun `unmet_names is optional, never empty, never null, never a duplicate, and only on a parameter_names constraint`() {
        val data = WireFiles.validator()
        val golden = WireFiles.data.getValue(UNMET_GOLDEN)
        val unmet = golden.items("edges").flatMap { it.items("constraints") }.filter { it.has("unmet_names") }
        withClue("the golden carries the property it exists for") { unmet.size shouldBe 1 }
        unmet.forEach { c ->
            val names = c.items("names").map { it.asText() }
            val missing = c.items("unmet_names").map { it.asText() }
            withClue("a subset of names, in names' order") { missing shouldBe names.filter { it in missing } }
        }
        val refused =
            mapOf<String, (ObjectNode) -> Unit>(
                "empty" to { it.putArray("unmet_names") },
                "null" to { it.putNull("unmet_names") },
                "duplicate" to { it.putArray("unmet_names").add("since").add("since") },
                "blank name" to { it.putArray("unmet_names").add("") },
                "64 characters" to { it.putArray("unmet_names").add("a".repeat(64)) },
            )
        refused.forEach { (case, edit) ->
            val changed = golden.deepCopy<JsonNode>()
            edit(constraintOf(changed, "parameter_names"))
            withClue("unmet_names $case") { data.validate(changed).shouldNotBeEmpty() }
        }
        val elsewhere = WireFiles.data.getValue("constraint-datasource-access-read").deepCopy<JsonNode>()
        constraintOf(elsewhere, "datasource_access").putArray("unmet_names").add("region")
        withClue("unmet_names on a datasource_access constraint") { data.validate(elsewhere).shouldNotBeEmpty() }
        val sixtyThree = golden.deepCopy<JsonNode>()
        constraintOf(sixtyThree, "parameter_names").putArray("unmet_names").add("a".repeat(63))
        withClue("63 characters is the native bound") { data.validate(sixtyThree).shouldBeEmpty() }
    }

    private fun constraintOf(
        payload: JsonNode,
        kind: String,
    ): ObjectNode =
        payload
            .items("edges")
            .flatMap { it.items("constraints") }
            .first { it.path("kind").asText() == kind } as ObjectNode

    @Test
    fun `every node carries entity_id - a string exactly when it resolved, one id per object - counted`() {
        var resolved = 0
        var unresolved = 0
        WireFiles.data.forEach { (case, json) ->
            val idByObject = mutableMapOf<Pair<String, String>, String>()
            json.items("nodes").forEach { node ->
                val family = node.path("family").asText()
                withClue("$case ${node.path("node_id").asText()}") {
                    node.has("entity_id") shouldBe true
                    val id = node.get("entity_id")
                    if (node.path("resolution").asText() == Resolution.RESOLVED.wire) {
                        resolved++
                        id.isTextual shouldBe true
                        id.asText() shouldBe expectedIdShape(family, node, id.asText())
                        val previous = idByObject.putIfAbsent(family to node.path("name").asText(), id.asText())
                        if (previous != null) previous shouldBe id.asText()
                    } else {
                        unresolved++
                        id.isNull shouldBe true
                    }
                }
            }
            withClue("$case: two objects share an entity_id") { idByObject.values.toSet().size shouldBe idByObject.size }
        }
        withClue("resolved nodes checked") { resolved shouldBeGreaterThanOrEqual MIN_RESOLVED_NODES }
        withClue("non-resolved nodes checked") { unresolved shouldBeGreaterThanOrEqual MIN_UNRESOLVED_NODES }
    }

    @Test
    fun `the node shape refuses an entity_id on an unresolved node and a null one on a resolved node`() {
        val data = WireFiles.validator()
        val golden = WireFiles.data.getValue("resolution-missing")
        val resolutions = golden.items("nodes").map { it.path("resolution").asText() }
        assertSoftly {
            mapOf(
                Resolution.MISSING to "7d2c0000-0000-4000-8000-000000000001",
                Resolution.RESOLVED to null,
            ).forEach { (resolution, value) ->
                val index = resolutions.indexOf(resolution.wire)
                val changed = golden.deepCopy<JsonNode>()
                (changed.path("nodes").get(index) as ObjectNode).put("entity_id", value)
                withClue("a ${resolution.wire} node given entity_id $value") {
                    val locations = data.validate(changed).map { it.instanceLocation.toString() }
                    withClue(locations) { ("/nodes/$index/entity_id" in locations) shouldBe true }
                }
            }
        }
    }

    /**
     * #888 (erratum (13), brief §A) — every rule of a node's `target`, stated in the schema: each RED twin is refused and
     * sits next to its accepted CONTROL, the same node with a legal value, so a twin is refused for its rule alone.
     */
    @Test
    fun `the target mark's shape, version rule, eligibility and family word are refused by the schema, each beside its control`() {
        val data = WireFiles.validator()
        val pipeline = onlyNode("target-same")
        val datasource = onlyNode("target-present")
        val mark = { state: String, version: Int? -> mapOf("state" to state, "version" to version) }
        val twins =
            listOf(
                Twin("no target member", pipeline, control = null) { it.remove("target") },
                Twin("a mark without state", pipeline, control = mark("same", 2)) { it.putObject("target").putNull("version") },
                Twin("a mark without version", pipeline, control = mark("same", 2)) { it.putObject("target").put("state", "same") },
                Twin("a mark with a third member", pipeline, control = mark("same", 2)) {
                    it.set<JsonNode>("target", WireFiles.mapper.valueToTree(mark("same", 2) + ("hash" to "abc")))
                },
                Twin("state gone", pipeline, control = mark("absent", null)) { it.setMark(mark("gone", null)) },
                Twin("same with a null version", pipeline, control = mark("same", 2)) { it.setMark(mark("same", null)) },
                Twin("absent with a version", pipeline, control = mark("absent", null)) { it.setMark(mark("absent", 3)) },
                Twin("present with a version", datasource, control = mark("present", null)) { it.setMark(mark("present", 1)) },
                Twin("behind at version 0", pipeline, control = mark("behind", 1)) { it.setMark(mark("behind", 0)) },
                Twin("ahead at version 1.5", pipeline, control = mark("ahead", 3)) {
                    it.set<JsonNode>("target", WireFiles.mapper.readTree("""{"state":"ahead","version":1.5}"""))
                },
                Twin("a mark on an unsupported node", unresolved(pipeline, "unsupported"), control = null) {
                    it.setMark(mark("absent", null))
                },
                Twin("a mark on a missing node", unresolved(pipeline, "missing"), control = null) { it.setMark(mark("absent", null)) },
                Twin("a mark on a schedule node", schedule(pipeline), control = null) { it.setMark(mark("unknown", null)) },
                Twin("a mark on a DRAFT pipeline", pipeline.with { it.put("lifecycle", "DRAFT") }, control = null) {
                    it.setMark(mark("same", 2))
                },
                Twin(
                    "a mark on a DISCARDED template",
                    pipeline.with {
                        it.put("family", "template")
                        it.put("lifecycle", "DISCARDED")
                    },
                    control = null,
                ) { it.setMark(mark("same", 2)) },
                Twin("a mark on a RESOLVED pipeline with a null lifecycle", pipeline.with { it.putNull("lifecycle") }, control = null) {
                    it.setMark(mark("same", 2))
                },
                Twin("present on a pipeline node", pipeline, control = mark("absent", null)) { it.setMark(mark("present", null)) },
                Twin("same on a datasource node", datasource, control = mark("present", null)) { it.setMark(mark("same", 1)) },
            )
        assertSoftly {
            twins.forEach { twin ->
                val control = twin.node.with { it.setMark(twin.control) }
                withClue("control of '${twin.case}'") { data.validate(payloadOf(control)).shouldBeEmpty() }
                val red = control.with(twin.edit)
                withClue("twin '${twin.case}'") { data.validate(payloadOf(red)).shouldNotBeEmpty() }
            }
        }
        withClue("every twin ran") { twins.size shouldBe TARGET_TWINS }
    }

    /** The single node of the target golden [golden]. */
    private fun onlyNode(golden: String): ObjectNode =
        WireFiles.data
            .getValue(golden)
            .items("nodes")
            .single() as ObjectNode

    private class Twin(
        val case: String,
        val node: ObjectNode,
        val control: Map<String, Any?>?,
        val edit: (ObjectNode) -> Unit,
    )

    private fun ObjectNode.setMark(mark: Map<String, Any?>?) {
        if (mark == null) putNull("target") else set<JsonNode>("target", WireFiles.mapper.valueToTree(mark))
    }

    private fun ObjectNode.with(edit: (ObjectNode) -> Unit): ObjectNode = deepCopy().also(edit)

    /** [node] made a legal unresolved node of [resolution]: no id and no fact, as `resolution-missing.json` shows one. */
    private fun unresolved(
        node: ObjectNode,
        resolution: String,
    ): ObjectNode =
        node.with {
            it.put("resolution", resolution)
            listOf("entity_id", "display_name", "subtype", "lifecycle", "operational", "current_version", "body_hash").forEach(it::putNull)
        }

    /** [node] made a legal RESOLVED schedule node: a revision, no lifecycle, its operational condition. */
    private fun schedule(node: ObjectNode): ObjectNode =
        node.with {
            it.put("family", "schedule")
            it.putNull("lifecycle")
            it.putNull("subtype")
            it.putObject("version").put("kind", "revision").put("number", 1)
            it.putObject("operational").put("condition", "enabled")
            it.putObject("capabilities").put("release", "NONE").put("promotion", "NONE")
        }

    /** A one-node `data` payload of [node], its root. */
    private fun payloadOf(node: ObjectNode): JsonNode =
        WireFiles.data.getValue("target-same").deepCopy<ObjectNode>().also {
            it.putArray("nodes").add(node)
            it.putArray("roots").add(node.path("node_id").asText())
        }

    /** A datasource's stable id is its flat global name (§5.1, deployment scope); every other family's is a lower-case UUID. */
    private fun expectedIdShape(
        family: String,
        node: JsonNode,
        id: String,
    ): String = if (family == FamilyKey.DATASOURCE.wire) node.path("name").asText() else UUID.fromString(id).toString()

    private fun assertCovered(
        what: String,
        expected: List<String>,
        counts: Map<String, Int>,
    ) {
        withClue("$what tokens outside the vocabulary") { (counts.keys - expected.toSet()).shouldBeEmpty() }
        expected.forEach { token -> withClue("$what '$token' appears in no golden") { (counts[token] ?: 0) shouldBeGreaterThanOrEqual 1 } }
    }

    private companion object {
        /** Non-vacuity floors of the entity_id scan: the corpus has 90 resolved and 2 non-resolved nodes (#890). */
        const val MIN_RESOLVED_NODES = 41
        const val MIN_UNRESOLVED_NODES = 2

        /** #892 (erratum (11)): the one golden carrying `unmet_names`. */
        const val UNMET_GOLDEN = "constraint-parameter-names-unmet"

        /** #888 §A: the twins of the target case — five of shape, five of the version rule, six of eligibility, two of family. */
        const val TARGET_TWINS = 18
    }
}

/** Token counts over the data goldens. */
private class Coverage(
    goldens: Collection<JsonNode>,
) {
    private val nodes = goldens.flatMap { it.items("nodes") }
    private val edges = goldens.flatMap { it.items("edges") }
    private val diagnostics = goldens.flatMap { it.items("diagnostics") }
    private val constraints = edges.flatMap { it.items("constraints") }

    val relationships = edges.tally { it.path("relationship").asText() }
    val constraintKinds = constraints.tally { it.path("kind").asText() }
    val accessModes = constraints.filter { it.has("mode") }.tally { it.path("mode").asText() }
    val resolutions = nodes.tally { it.path("resolution").asText() }
    val lifecycles = nodes.filter { !it.path("lifecycle").isNull }.tally { it.path("lifecycle").asText() }
    val diagnosticCodes = diagnostics.tally { it.path("code").asText() }
    val families = nodes.tally { it.path("family").asText() }
    val acyclic = goldens.tally { it.path("acyclic").let { a -> if (a.isNull) "null" else a.asText() } }
    val targetStates = nodes.filter { it.path("target").isObject }.tally { it.path("target").path("state").asText() }
    val unmarkedNodes = nodes.count { it.has("target") && it.path("target").isNull }
    val operationalVariants = nodes.filter { !it.path("operational").isNull }.tally { it.path("family").asText() }
    val limitKinds =
        diagnostics
            .filter { it.path("code").asText() == DiagnosticKind.LIMIT.wire }
            .mapNotNull { LIMIT_MESSAGE.matchEntire(it.path("message").asText())?.groupValues?.get(1) }
            .groupingBy { it }
            .eachCount()
    val incompleteViewWithoutIds =
        diagnostics.count {
            it.path("code").asText() == DiagnosticKind.INCOMPLETE_VIEW.wire && it.path("node_id").isNull && it.path("edge_id").isNull
        }

    fun operationalValues(
        family: String,
        field: String,
    ): Map<String, Int> =
        nodes
            .filter { it.path("family").asText() == family && !it.path("operational").isNull }
            .tally { it.path("operational").path(field).asText() }

    private fun <T> Iterable<T>.tally(key: (T) -> String): Map<String, Int> = groupingBy(key).eachCount()

    private companion object {
        /** The walker's LIMIT wording: the limit name and its maximum (§11.1 has no extra field for either). */
        val LIMIT_MESSAGE = Regex("""The ([a-z_]+) limit \([0-9]+\) was reached; the graph is incomplete\.""")
    }
}
