package co.datapipelines.mcp

import co.datapipelines.application.lens.PromoterLens
import co.datapipelines.application.templates.TemplateUsage
import io.modelcontextprotocol.spec.McpSchema

/**
 * `templates_used_by` (mcp-server.md §6.2.21). Permission: `template.read` (040 D7 — it returns
 * no customer row data, only which pipelines reference which template version, which any
 * workspace reader may already see by reading the pipelines themselves).
 *
 * The reverse arrow of a node's `{id, version}` pin: which pipelines pin THIS template version
 * in their **working version** right now (040 D1 question 1 — the draft when one exists, else
 * the latest released, so a draft that just adopted the pin is counted). The answer names the
 * pipeline, the node id and the carrying pipeline version — something an author can go and
 * change, not just a count. "Is it safe to delete the template?" is a DIFFERENT question (any
 * pipeline version ever); its answer is the server's own `template.in_use` delete refusal, not
 * this tool.
 */
class TemplatesUsedByTool(
    private val usage: TemplateUsage,
    /** 178 — both lenses: a hidden template is not-found, hidden pinning pipelines drop out of the answer. */
    private val lens: PromoterLens,
) : McpTool {
    override val definition: McpSchema.Tool =
        McpTools.tool(
            name = "templates_used_by",
            description =
                "Which pipelines, parameter sets, visualizations and dashboards pin a given template version " +
                    "in their working version (the " +
                    "draft when unreleased edits exist, else the latest released). Returns one reference per node — " +
                    "pipeline name and id, node id, and the pipeline version carrying the pin — plus the distinct " +
                    "pipeline count, and one row per pinning parameter set (#194: set name and id, the parameter, " +
                    "the set version carrying the pin), and one row per pinning visualization (#320: its `transform.template` " +
                    "pin — visualization name and id, the visualization version carrying the pin and its status). " +
                    "Dashboard lookup pins add dashboard_references with name, id, version and status when any are visible. Use it " +
                    "before editing or retiring a template version to see who you would affect. It does not answer " +
                    "'is it safe to delete' (that scan includes historical pipeline versions and lives in the " +
                    "delete refusal), and it never changes anything." +
                    " A promoter's key sees only RELEASED templates newer than the promotion target's (the promoter " +
                    "lens); every other template resolves as not-found, and pinning pipelines, sets, visualizations or dashboards it " +
                    "cannot see are left out of the answer.",
            schema =
                """
                {
                  "type": "object",
                  "required": ["id", "version"],
                  "properties": {
                    "id": {"type": "string", "description": "Template id."},
                    "version": {"type": "integer", "description": "The pinned version to look for."}
                  },
                  "additionalProperties": false
                }
                """.trimIndent(),
        )

    override fun call(
        args: McpArguments,
        ctx: McpToolContext,
    ): Any {
        val workspaceId = ctx.principal.requireWorkspace().id
        val id = args.requiredString("id")
        // Never clamped (the McpArguments.version rule): an off-by-one version must refuse,
        // not silently answer for a neighbouring version.
        val version = args.version() ?: throw McpArguments.invalidParams("Missing required argument 'version'.")
        val view = lens.viewFor(ctx.principal)
        val used = usage.usedBy(workspaceId, view, id, version)
        return mapOf(
            "template" to mapOf("id" to used.templateId, "version" to used.version),
            "scan" to "working_version",
            "pipeline_count" to used.pipelineCount,
            "references" to
                used.pipelineReferences.map {
                    mapOf(
                        "pipeline" to it.pipelineName,
                        "pipeline_id" to it.pipelineId.toString(),
                        "node_id" to it.nodeId,
                        "pipeline_version" to it.pipelineVersion,
                        "pipeline_version_status" to it.versionStatus.name,
                    )
                },
            // #194 lane D — parameter sets pin templates too; a set-only pin is a real
            // reference and shows here (the record's §8.4).
            "parameter_set_references" to
                used.parameterSetReferences.map {
                    mapOf(
                        "parameter_set" to it.setName,
                        "parameter_set_id" to it.setId.toString(),
                        "parameter" to it.parameter,
                        "set_version" to it.setVersion,
                        "set_version_status" to it.versionStatus.name,
                    )
                },
            // #320 — a visualization pins a script template too; a visualization-only pin is a real reference.
            "visualization_references" to
                used.visualizationReferences.map {
                    mapOf(
                        "visualization" to it.name,
                        "visualization_id" to it.artifactId.toString(),
                        "visualization_version" to it.version,
                        "visualization_version_status" to it.status.name,
                    )
                },
        ) + dashboardReferences(used)
    }

    private fun dashboardReferences(used: TemplateUsage.Combined): Map<String, Any> =
        if (used.dashboardReferences.isEmpty()) {
            emptyMap()
        } else {
            mapOf(
                "dashboard_references" to
                    used.dashboardReferences.map {
                        mapOf(
                            "dashboard" to it.name,
                            "dashboard_id" to it.artifactId.toString(),
                            "dashboard_version" to it.version,
                            "dashboard_version_status" to it.status.name,
                        )
                    },
            )
        }
}
