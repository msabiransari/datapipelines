package co.datapipelines.authorization

import com.fasterxml.jackson.databind.JsonNode
import com.networknt.schema.Error

internal object CatalogCodec {
    private val ordering = compareBy(ContractViolation::pointer, ContractViolation::code)
    private val versions = mapOf("schema_version" to ContractVersion.CATALOG, "writer_contract_version" to ContractVersion.WRITER)
    private val safePointer = Regex("^(?:/(?:[a-z_]+|[0-9]+))*$")

    fun validate(root: JsonNode): ContractViolation? {
        val versionErrors =
            versions.mapNotNull { (field, value) ->
                if (root.path(field).isIntegralNumber && root.path(field).canConvertToInt() && root.path(field).asInt() == value) {
                    null
                } else {
                    ContractViolation("/$field", "version")
                }
            }
        val structural = ContractJson.schema("catalog.schema.json").validate(root).map(::schemaIssue)
        val errors = versionErrors + structural.filterNot { it.pointer.removePrefix("/") in versions }
        return if (errors.isEmpty()) {
            semanticIssues(root).minWithOrNull(ordering)
        } else {
            errors.minWithOrNull(ordering)
        }
    }

    private fun schemaIssue(error: Error): ContractViolation {
        val location = error.instanceLocation.toString()
        val requiredField = error.property?.takeIf { error.keyword == "required" && safePointer.matches("/$it") }
        val pointer = (location + requiredField?.let { "/$it" }.orEmpty()).takeIf(safePointer::matches).orEmpty().ifEmpty { "/" }
        return ContractViolation(pointer, codeAt(pointer))
    }

    private fun codeAt(pointer: String): String =
        when (pointer.substringAfterLast('/')) {
            "resource_id", "resource_version", "parent_id", "parent_version" -> "pin"
            "policy_id", "policy_version", "policy_kind", "action" -> "policy"
            "workspace_id", "scope" -> "scope"
            "pre_role", "internal_edge", "purpose" -> "purpose"
            "caller_kinds", "channels" -> "channel"
            else -> "schema"
        }

    private fun semanticIssues(root: JsonNode): List<ContractViolation> =
        buildList {
            val nodes = root.path("operations").toList()
            nodes.forEachIndexed { index, node ->
                val at = "/operations/$index"
                if (node.has("parent_id") != node.has("parent_version")) {
                    add(ContractViolation("$at/" + if (node.has("parent_id")) "parent_version" else "parent_id", "pin"))
                }
                if (node.path("internal_edge").asText() == "none" && node.has("parent_id")) {
                    add(ContractViolation("$at/parent_id", "pin"))
                }
                if (node.path("internal_edge").asText() != "none" && !node.has("parent_id")) {
                    add(ContractViolation("$at/parent_id", "pin"))
                }
                projections.forEach { field ->
                    if (!ContractJson.isProjection(node.path(field))) add(ContractViolation("$at/$field", "schema"))
                }
                if (node.path("access").asText() == "write" && node.path("retry").asText() == "read") {
                    add(ContractViolation("$at/retry", "schema"))
                }
            }
            addAll(CatalogChecks.validate(root.path("mode").asText(), nodes.map(::decode)))
        }

    fun decode(node: JsonNode) =
        OperationContract(
            pin = node.pin("operation_id", "version"),
            route = OperationRoute(node.text("method"), node.text("route"), node.strings("aliases")),
            resource =
                ResourceContract(
                    node.pin("resource_id", "resource_version"),
                    node.text("audience"),
                    node.nullableText("resource_workspace_id"),
                ),
            policy =
                PolicyContract(
                    kind = node.text("policy_kind"),
                    pin = node.pin("policy_id", "policy_version"),
                    action = node.text("action"),
                    scope = node.text("scope"),
                    workspaceId = node.nullableText("workspace_id"),
                    callerKinds = node.strings("caller_kinds").toSet(),
                    channels = node.strings("channels").toSet(),
                ),
            purpose =
                OperationPurpose(
                    node.text("purpose"),
                    node.text("pre_role"),
                    node.text("internal_edge"),
                    node.path("parent_id").takeIf(JsonNode::isTextual)?.let { node.pin("parent_id", "parent_version") },
                ),
            access = node.text("access"),
        )

    private fun JsonNode.pin(
        id: String,
        version: String,
    ) = VersionPin(text(id), path(version).asInt())

    private fun JsonNode.text(field: String): String = path(field).asText()

    private fun JsonNode.nullableText(field: String): String? = path(field).takeIf(JsonNode::isTextual)?.asText()

    private fun JsonNode.strings(field: String): List<String> = path(field).map { it.asText() }

    private val projections = listOf("input_schema", "output_schema")
}
