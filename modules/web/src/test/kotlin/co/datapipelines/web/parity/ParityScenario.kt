package co.datapipelines.web.parity

import co.datapipelines.application.endpoints.EndpointVersionBody
import co.datapipelines.application.endpoints.PublishedEndpointVersionRepository
import co.datapipelines.application.promotion.PromotionCanonicalJson
import co.datapipelines.typesystem.DatapipelinesException
import co.datapipelines.web.parity.ParityScene.Companion.ROOT
import co.datapipelines.web.pipelines.PromotionInventoryService
import co.datapipelines.web.pipelines.PromotionWireParser
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import java.time.Instant
import java.time.OffsetDateTime
import java.util.UUID

/** One press's ticked names. */
internal data class Ticked(
    val templates: List<String> = emptyList(),
    val parameterSets: List<String> = emptyList(),
    val pipelines: List<String> = emptyList(),
    val visualizations: List<String> = emptyList(),
    val dashboards: List<String> = emptyList(),
    val endpoints: List<String> = emptyList(),
)

/**
 * Everything a promotion of [ParityScene] shows its user, its peer and its database, as one JSON document: inventories,
 * listings, refusals, the pushed bodies, the stored rows, the audit. Run on the base commit it is the expectation; run on the
 * candidate it is the observation (#1290 A2). Values that differ between two runs of ONE commit — the press's run id, the
 * server's own clock, a created route's row id — are the only ones replaced.
 */
internal class ParityScenario(
    private val scene: ParityScene,
) {
    val document = ParityTarget.MAPPER.createObjectNode()
    private val target = scene.destination

    fun run(): ObjectNode {
        record("source_inventory", inventory(scene.source))
        record("target_inventory_before", inventory(target))
        record("listing_before", listing())
        refusedPresses()
        record("press", press(EVERYTHING))
        record("press_lookup", press(Ticked(dashboards = listOf("$ROOT/people_board"))))
        record("pushed_steps", scene.target.steps.toList())
        record("target_inventory_after", inventory(target))
        record("listing_after", listing())
        val steps = scene.target.steps.map { it.deepCopy<ObjectNode>() }
        record("stored", stored())
        record("exact_replayed_steps", steps.map(::pushedExact))
        record("replayed_steps", steps.map(::pushed))
        record("stored_after_replay_equal", stored() == document["stored"])
        refusedSteps(steps)
        record("stored_after_refusals_equal", stored() == document["stored"])
        record("audit", audit())
        return document
    }

    /** Presses that end before [EVERYTHING]: refused while planned, by the target's own check, or by a target taking no push. */
    private fun refusedPresses() {
        record("press_cycle", press(Ticked(templates = listOf("$ROOT/loop_a.ftl"))))
        record("press_historical_pin_name", press(Ticked(pipelines = listOf("$ROOT/of_renamed"))))
        record("press_not_listed", press(Ticked(templates = listOf("$ROOT/nowhere.sql"))))
        scene.target.refusePushes = true
        record("press_lake_table", press(Ticked(pipelines = listOf("$ROOT/lake"))))
        record("press_lensed", press(Ticked(dashboards = listOf("$ROOT/board")), lensed = true))
        scene.target.refusePushes = false
        record("press_unrunnable_set", press(Ticked(parameterSets = listOf("$ROOT/unrunnable"))))
        record("press_exact_fraction", press(Ticked(templates = listOf("$ROOT/fraction.jsonata"))))
        record("stored_after_stopped_press", stored())
        target.jdbc.update("DELETE FROM datasource_workspaces", emptyMap<String, Any>())
        record("press_missing_datasource", press(Ticked(pipelines = listOf("$ROOT/orders"))))
        ParityContent(target).grant(ParityScene.TARGET)
        scene.target.steps.clear()
    }

    /** Each family's own refusals over steps it has already taken: another hash, stored content that drifted, a taken name. */
    private fun refusedSteps(steps: List<ObjectNode>) {
        for ((family, table) in VERSION_TABLES) {
            val step = steps.first { it.path("family").asText() == family }
            record(
                "refused_hash_mismatch_$family",
                pushed(
                    step.alteredEntries { entry ->
                        entry.put("body_hash", WRONG_HASH)
                        (entry["payload"] as? ObjectNode)?.put("body_hash", WRONG_HASH)
                    },
                ),
            )
            recordConflictRefusal(family, table, step)
            if (family in ID_FAMILIES) {
                recordIdentityRefusals(family, step)
            }
        }
        val route = steps.first { it.path("family").asText() == "api_endpoint" }
        val body = EndpointVersionBody("$ROOT/orders", 1, TOO_LONG, "parity")
        val hash = target.bean<PublishedEndpointVersionRepository>().hashOf(body)
        val slow =
            route.alteredEntries { entry ->
                (entry["identity"] as ArrayNode).set(0, "/parity/v1/slow")
                entry.put("body_hash", hash)
                (entry["payload"] as? ObjectNode)?.apply {
                    put("path", "/parity/v1/slow")
                    put("timeout_seconds", TOO_LONG)
                    put("body_hash", hash)
                }
            }
        record("refused_timeout_api_endpoint", pushed(slow))
    }

    private fun recordConflictRefusal(
        family: String,
        table: String,
        step: ObjectNode,
    ) {
        val originalStagedHashes =
            target.jdbc.query(
                "SELECT canonical_identity, version, body_hash FROM promotion_staged_version WHERE family = :family",
                mapOf("family" to family),
            ) { rs, _ -> Triple(rs.getString("canonical_identity"), rs.getInt("version"), rs.getString("body_hash")) }
        if (originalStagedHashes.isNotEmpty()) {
            target.jdbc.update(
                "UPDATE promotion_staged_version SET body_hash = '$WRONG_HASH' WHERE family = :family",
                mapOf("family" to family),
            )
        }
        target.jdbc.update("UPDATE $table SET body_hash = '$WRONG_HASH' || '-' || body_hash", emptyMap<String, Any>())
        record("refused_conflict_$family", pushed(step))
        target.jdbc.update(
            "UPDATE $table SET body_hash = substr(body_hash, ${WRONG_HASH.length + 2})",
            emptyMap<String, Any>(),
        )
        originalStagedHashes.forEach { (idKey, ver, origHash) ->
            target.jdbc.update(
                "UPDATE promotion_staged_version SET body_hash = :hash " +
                    "WHERE family = :family AND canonical_identity = :idKey AND version = :ver",
                mapOf("hash" to origHash, "family" to family, "idKey" to idKey, "ver" to ver),
            )
        }
    }

    private fun recordIdentityRefusals(
        family: String,
        step: ObjectNode,
    ) {
        val other = UUID.nameUUIDFromBytes("other-$family".toByteArray()).toString()
        record(
            "refused_taken_name_$family",
            pushed(
                step.alteredEntries { entry ->
                    (entry["identity"] as ArrayNode).set(0, other)
                    (entry["payload"] as? ObjectNode)?.put("id", other)
                },
            ),
        )
        record(
            "refused_rename_$family",
            pushed(
                step.alteredEntries { entry ->
                    (entry["payload"] as? ObjectNode)?.put("name", "$ROOT/another")
                },
            ),
        )
    }

    private fun ObjectNode.alteredEntries(change: (ObjectNode) -> Unit): ObjectNode =
        deepCopy().also { step -> (step["entries"] as ArrayNode).forEach { change(it as ObjectNode) } }

    /** Exact-same operation_id + step_id + payload_sha256 replay: returns original receipt verbatim, zero new audits. */
    private fun pushedExact(step: JsonNode): JsonNode =
        answering {
            scene.target.apply(step)
        }

    /** New-operation push with freshly recomputed plan_sha256 and payload_sha256. */
    private fun pushed(step: JsonNode): JsonNode =
        answering {
            val fresh = (step.deepCopy<JsonNode>() as ObjectNode)
            fresh.put("operation_id", UUID.randomUUID().toString())
            fresh.put("step_id", 1)
            rehashEnvelope(fresh)
            scene.target.apply(fresh)
        }

    private fun rehashEnvelope(step: ObjectNode) {
        val forPlan = step.deepCopy()
        forPlan.remove("plan_sha256")
        forPlan.remove("payload_sha256")
        val planArr = PromotionWireParser.EXACT_STRICT_MAPPER.createArrayNode().add(forPlan)
        step.put("plan_sha256", PromotionCanonicalJson.sha256Hex(planArr))
        val forPayload = step.deepCopy()
        forPayload.remove("payload_sha256")
        step.put("payload_sha256", PromotionCanonicalJson.sha256Hex(forPayload))
    }

    fun press(
        ticked: Ticked,
        lensed: Boolean = false,
    ): JsonNode =
        answering {
            val run =
                scene.service.promote(
                    ParityScene.SOURCE,
                    ParityScene.WORKSPACE,
                    ParityContent.ACTOR,
                    lensed,
                    ticked.templates,
                    ticked.parameterSets,
                    ticked.pipelines,
                    ticked.visualizations,
                    ticked.dashboards,
                    ticked.endpoints,
                )
            ParityTarget.MAPPER.valueToTree(run.asTree())
        }

    private fun answering(call: () -> JsonNode): JsonNode =
        try {
            call()
        } catch (e: DatapipelinesException) {
            ParityTarget.MAPPER.createObjectNode().set("refusal", ParityTarget.refusal(e))
        }

    private fun inventory(server: ParityDeployment) = server.bean<PromotionInventoryService>().inventoryOf(ParityScene.WORKSPACE)

    /** The promotion page's listing: the members both commits' plan has. */
    private fun listing(): Map<String, Any?> {
        val plan = scene.service.plan(ParityScene.SOURCE, ParityScene.WORKSPACE)
        return linkedMapOf(
            "deployment" to plan.targetDeployment,
            "authoring" to plan.targetAuthoringEnabled,
            "envelope_version" to plan.targetEnvelopeVersion,
            "workspace" to plan.workspace,
            "examined" to plan.examined,
            "templates" to plan.promotableTemplates,
            "parameter_sets" to plan.promotableParameterSets,
            "pipelines" to plan.promotable,
            "visualizations" to plan.promotableVisualizations,
            "dashboards" to plan.promotableDashboards,
            "endpoints" to plan.promotableEndpoints,
        )
    }

    private fun stored(): JsonNode {
        val names =
            target
                .rows("SELECT id, name FROM templates")
                .map(ParityTarget.MAPPER::readTree)
                .associate { it["id"].asText() to it["name"].asText() }
        val tables =
            (OBJECT_TABLES + VERSION_TABLES.values + "template_implements" + "promotion_staged_version").associateWith { table ->
                target
                    .rows("SELECT * FROM $table")
                    .map { row -> comparable(table, ParityTarget.MAPPER.readTree(names.entries.fold(row, ::named)) as ObjectNode) }
                    .sortedBy { it.toString() }
            }
        return ParityTarget.MAPPER.valueToTree(tables)
    }

    /** A template's row id is the target's own: its name stands in for it. */
    private fun named(
        row: String,
        template: Map.Entry<String, String>,
    ) = row.replace(template.key, template.value)

    /** [row] without the target's clock and a route's minted id; a release time is kept when it is the source's. */
    private fun comparable(
        table: String,
        row: ObjectNode,
    ): ObjectNode {
        row.remove(SERVER_CLOCK)
        if (table.startsWith("published_endpoint")) row.remove(listOf("id", "endpoint_id"))
        if (table == "promotion_staged_version") row.remove(listOf("source_operation_id", "staged_at"))
        val released = row.path("released_at").asText(null)?.let { OffsetDateTime.parse(it).toInstant() } ?: return row
        val source = released == Instant.parse(ParityContent.RELEASED_AT)
        return row.put("released_at", if (source) ParityContent.RELEASED_AT else "<target clock>")
    }

    private fun audit(): List<JsonNode> =
        target
            .rows("SELECT event, user_id, key_id, details_json FROM audit_log WHERE event LIKE 'auth.promotion%' ORDER BY id")
            .map(ParityTarget.MAPPER::readTree)

    private fun record(
        name: String,
        value: Any,
    ) {
        document.set<JsonNode>(name, withoutRunIds(ParityTarget.MAPPER.valueToTree(value)))
    }

    private fun withoutRunIds(node: JsonNode): JsonNode {
        (node as? ObjectNode)?.let {
            if (it.has("run_id")) it.put("run_id", "<run>")
            if (it.has("operation_id")) it.put("operation_id", "<op>")
            if (it.has("plan_sha256")) it.put("plan_sha256", "<plan_sha>")
            if (it.has("payload_sha256")) it.put("payload_sha256", "<payload_sha>")
        }
        (node as? ObjectNode)?.let { row -> SERVER_CLOCK.filter(row::has).forEach { row.put(it, "<clock>") } }
        node.forEach(::withoutRunIds)
        return node
    }

    companion object {
        val EVERYTHING =
            Ticked(
                templates = listOf("a.ftl", "b.ftl", "read.sql", "shape.jsonata", "body.jsonata").map { "$ROOT/$it" },
                parameterSets = listOf("$ROOT/region"),
                pipelines = listOf("$ROOT/orders", "$ROOT/parent"),
                visualizations = listOf("$ROOT/bars", "$ROOT/scaled"),
                dashboards = listOf("$ROOT/board"),
                endpoints = listOf("/parity/v1/orders", "POST /parity/v1/orders"),
            )

        /** The push body's families with the version table each one fills. */
        private val VERSION_TABLES =
            linkedMapOf(
                "template" to "template_versions",
                "parameter_set" to "parameter_set_versions",
                "pipeline" to "pipeline_versions",
                "visualization" to "visualization_versions",
                "dashboard" to "dashboard_versions",
                "api_endpoint" to "published_endpoint_versions",
            )
        private val OBJECT_TABLES =
            listOf("templates", "parameter_sets", "pipelines", "visualizations", "dashboards", "published_endpoints")
        private val ID_FAMILIES = setOf("parameter_set", "pipeline", "visualization", "dashboard")
        private val SERVER_CLOCK = listOf("created_at", "updated_at")
        private val WRONG_HASH = "f".repeat(64)
        private const val TOO_LONG = 100_000
    }
}
