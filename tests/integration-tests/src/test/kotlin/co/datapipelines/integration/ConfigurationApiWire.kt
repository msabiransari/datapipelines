package co.datapipelines.integration

import co.datapipelines.integration.ConfigurationApiClient.Companion.tag
import co.datapipelines.integration.ConfigurationApiClient.Companion.window
import co.datapipelines.web.configuration.ActivitySetting
import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.yaml.snakeyaml.Yaml
import java.util.UUID

/** The independent payload for the editable fleet installation. All dynamic fields come from the primary or the sender. */
internal class ConfigurationApiWire(
    private val site: FleetInstallation,
    private val source: String,
) {
    private val key = ActivitySetting.KEY
    private val before = site.head()
    private val initial = site.readApiRevision(before.revision)
    private val version = initial["versions_json"][key].intValue()
    private val old = initial["values_json"][key].intValue()

    fun exercise(
        api: ConfigurationApiClient,
        server: FleetServer,
    ) {
        val reads = listOf("catalog" to catalog(), "values" to targets(identity(initial), initial))
        for ((route, expected) in reads) {
            val first = api.get(route)
            first.shouldRepresent("commands/$route.json", expected)
            first.headers().firstValue("ETag").orElse(null) shouldBe tag(before)
            site.reportHeartbeat(server)
            api
                .get(route)
                .headers()
                .firstValue("ETag")
                .orElse(null) shouldBe tag(before)
        }
        val proposal = window(7)
        val flags = listOf(tag(before))
        val changes =
            """[{"key":"$key","action":"set","before":{"version":$version,"value":$old},"after":{"version":$version,"value":7}}]"""
        val preview = identity(initial)
        preview.set<JsonNode>("changes", parsedJson(changes))
        preview
            .put("scope", "installation")
            .putArray("effects")
            .addObject()
            .put("key", key)
            .put("apply_mode", "next_request")
        site.unchangedBy { api.preview(proposal, flags).shouldRepresent("commands/preview.json", preview) }
        val operation = UUID.randomUUID().toString()
        val saved = api.save(proposal, flags, operation)
        val head = site.head()
        head shouldBe before.copy(revision = before.revision + 1)
        val revision = site.readApiRevision(head.revision)
        revision["values_json"][key].intValue() shouldBe 7
        revision["actor"].textValue() shouldBe FleetControls.ADMIN.toString()
        val receipt = identity(revision).put("operation_id", operation).put("saved_at", revision.time("saved_at").toInstant().toString())
        receipt.putArray("changed_keys").add(key)
        receipt.put("replayed", false)
        saved.shouldRepresent("commands/receipt.json", receipt)
        saved.headers().firstValue("ETag").orElse(null) shouldBe tag(head)
        verifyHistory(api, revision)
        server.ask("tick")
        server.awaitState("normal", head.revision)
        FleetServer.awaitTrue("wire sample at ${head.revision}") {
            site.reports().values.any { it["retired_at"].isNull && it.path("applied_revision").asLong() == head.revision }
        }
        val statusAnswer = api.get("status")
        statusAnswer.shouldRepresent("status/instances.json", status(revision))
        statusAnswer.answerJson["data"].shouldMatchRunningValuesCatalog(api.get("catalog").answerJson["data"])
    }

    private fun catalog(): ObjectNode {
        val shipped = Yaml().load<Map<String, List<Map<String, Any>>>>(source)
        val activity = shipped.getValue("settings").single { it["key"] == key && it["version"] == version }
        val descriptor = ObjectMapper().valueToTree<ObjectNode>(activity)
        descriptor.putArray("aliases").add(CONFIGURATION_ACTIVITY_ALIAS)
        descriptor.put("help_anchor", key)
        descriptor.put("ui_editable", true)
        val answer = identity(initial)
        val deployment = ObjectMapper().valueToTree<ObjectNode>(shipped.getValue("settings").first())
        deployment.put("help_anchor", "spring.datasource.url")
        deployment.put("ui_editable", false)
        answer.putArray("descriptors").add(deployment).add(descriptor)
        return answer
    }

    private fun verifyHistory(
        api: ConfigurationApiClient,
        revision: JsonNode,
    ) {
        val page = identity(revision)
        val entries = page.putArray("items")
        val rows =
            site.migrator.queryForList(
                """
                SELECT row_to_json(r)::text FROM (
                    SELECT r.generation, r.revision, r.saved_at, r.actor, r.action, a.changes_json AS changes
                    FROM public.system_config_revisions r JOIN public.system_config_audit a USING (generation, revision)
                    WHERE r.generation = ? AND a.outcome = 'success' ORDER BY revision DESC
                ) r
                """.trimIndent(),
                String::class.java,
                site.head().generation,
            )
        rows.size.toLong() shouldBe site.head().revision
        for (text in rows) {
            val row = parsedJson(checkNotNull(text)) as ObjectNode
            row.put("saved_at", row.time("saved_at").toInstant().toString())
            entries.add(row)
        }
        page.putNull("next_cursor")
        api.get("history").shouldRepresent("commands/history.json", page)
        val detail = targets(entries.first().deepCopy<ObjectNode>(), revision)
        detail.set<JsonNode>("versions", revision["versions_json"])
        api.get("history/${site.head().revision}").shouldRepresent("commands/history-detail.json", detail)
    }

    private fun status(revision: JsonNode): ObjectNode {
        val report = site.reports().values.single { it["retired_at"].isNull }
        val expected = identity(revision).put("poll_seconds", 5).put("serving_boot_id", report["boot_id"].textValue())
        val instance = expected.putArray("instances").addObject()
        for (field in listOf("generation", "instance_id", "boot_id", "applied_revision", "attempted_revision")) {
            instance.set<JsonNode>(field, report[field])
        }
        instance.put("observed_at", report.time("sampled_at").toInstant().toString())
        val reading = report["observations_json"][key]
        val setting = instance.putObject("settings").putObject(key)
        setting.put("status", "applied").putNull("reason_code").put("source", "database")
        setting.set<JsonNode>("actual", reading["actual"])
        setting.set<JsonNode>("startup_input", reading["startup_input"])
        reading["actual"].intValue() shouldBe 7
        val running = expected.putObject("running_values")
        running
            .putObject(key)
            .put("state", "value")
            .put("value", 7)
            .put("origin", "explicit")
        running.putObject("spring.datasource.url").put("state", "masked")
        return expected
    }

    private fun identity(row: JsonNode): ObjectNode =
        parsedJson("""{"generation":"${row["generation"].textValue()}","revision":${row["revision"].longValue()}}""") as ObjectNode

    private fun targets(
        data: ObjectNode,
        row: JsonNode,
    ): ObjectNode {
        data.set<JsonNode>("values", row["values_json"])
        val origin = row["origins_json"][key].deepCopy<ObjectNode>()
        origin.remove("initial_absent")
        data.putObject("origins").set<JsonNode>(key, origin)
        return data
    }
}

/** Compare JSON at wire precision and exercise the very same comparison on three independently damaged answers. */
private fun ConfigurationAnswer.shouldRepresent(
    resource: String,
    expected: ObjectNode,
) {
    shouldMatchResource(resource)
    val received = answerJson["data"] as ObjectNode
    val wanted = parsedJson(expected.toString())

    fun compare(candidate: ObjectNode) {
        withClue("expected $wanted, actual $candidate") { candidate.equals(wanted) shouldBe true }
    }
    withClue(resource) {
        compare(received)
        val wrong = received.deepCopy().put("generation", "00000000-0000-4000-8000-000000000000")
        val absent = received.deepCopy().putNull("revision")
        val fewer = received.deepCopy()
        val array =
            fewer
                .elements()
                .asSequence()
                .filterIsInstance<ArrayNode>()
                .firstOrNull()
        if (array == null) {
            (fewer["values"] as ObjectNode).remove(ActivitySetting.KEY)
        } else {
            array.remove(0)
        }
        for (damaged in listOf(wrong, absent, fewer)) {
            shouldThrow<AssertionError> { compare(damaged) }
        }
    }
}
